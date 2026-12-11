package com.lagradost

import android.content.Context
import android.os.SystemClock
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

private const val HICINE_HELP_ORIGIN = "https://hicine.help"
private const val HICINE_SBS_API = "https://api.hicine.sbs"
private const val HICINE_SBS_STORAGE = "https://storage.hicine.sbs"
private const val HICINE_PLACEHOLDER = "https://placehold.co/400x600.png?text=HiCine"
private const val HICINE_DEFAULT_SUBDL_KEY = ""

private fun rethrowIfCancellationHi(t: Throwable) {
    var cur: Throwable? = t
    while (cur != null) {
        if (cur.javaClass.name.endsWith("CancellationException")) {
            throw t
        }
        cur = cur.cause
    }
}

/**
 * IPv4-first + DoH (1.1.1.1 / 8.8.8.8) DNS resolver for HiCine on Android 7-15.
 */
private object HiCineDns {
    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private const val TTL_MS = 300_000L

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    val ipv4SystemFirst: Dns = Dns { hostname -> lookup(hostname, preferDohFirst = false) }
    val dohFirst: Dns = Dns { hostname -> lookup(hostname, preferDohFirst = true) }

    private fun isIpLiteral(host: String): Boolean =
        host.all { it.isDigit() || it == '.' } || host.contains(':')

    private fun isUsableIpv4(addr: InetAddress): Boolean =
        addr is Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress

    private fun lookup(hostname: String, preferDohFirst: Boolean): List<InetAddress> {
        if (isIpLiteral(hostname)) return Dns.SYSTEM.lookup(hostname)
        val now = System.currentTimeMillis()
        if (!preferDohFirst) {
            cache[hostname]?.let { (ts, list) ->
                if (now - ts < TTL_MS && list.isNotEmpty()) return list
            }
        }
        if (preferDohFirst) {
            val doh = queryDoh(hostname)
            if (doh.isNotEmpty()) {
                cache[hostname] = now to doh
                return doh
            }
        }
        val sysAll = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull().orEmpty()
        val sysV4 = sysAll.filter { isUsableIpv4(it) }
        if (sysV4.isNotEmpty() && !preferDohFirst) {
            cache[hostname] = now to sysV4
            return sysV4
        }
        if (!preferDohFirst) {
            val doh = queryDoh(hostname)
            if (doh.isNotEmpty()) {
                cache[hostname] = now to doh
                return doh
            }
        }
        if (sysV4.isNotEmpty()) return sysV4
        if (sysAll.isNotEmpty()) return sysAll
        throw UnknownHostException("DNS failed: $hostname")
    }

    private fun queryDoh(hostname: String): List<InetAddress> {
        val encoded = URLEncoder.encode(hostname, "UTF-8")
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$encoded&type=A",
            "https://8.8.8.8/resolve?name=$encoded&type=A",
            "https://dns.google/resolve?name=$encoded&type=A"
        )
        for (ep in endpoints) {
            val addrs = runCatching {
                val req = Request.Builder().url(ep).header("Accept", "application/dns-json").build()
                dohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList<InetAddress>()
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val ans = json.optJSONArray("Answer") ?: return@use emptyList<InetAddress>()
                    val out = ArrayList<InetAddress>(ans.length())
                    for (i in 0 until ans.length()) {
                        val item = ans.optJSONObject(i) ?: continue
                        if (item.optInt("type", 0) != 1) continue
                        val ip = item.optString("data").trim()
                        if (ip.isEmpty()) continue
                        val addr = InetAddress.getByName(ip)
                        if (isUsableIpv4(addr)) out.add(addr)
                    }
                    out
                }
            }.getOrNull().orEmpty()
            if (addrs.isNotEmpty()) return addrs
        }
        return emptyList()
    }
}

class HiCineProvider : MainAPI() {
    override var mainUrl = HICINE_HELP_ORIGIN
    override var name = "HiCine"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val ua =
        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val tmdbHosts = listOf(
        "https://tmdb-proxy.silentmist3590.workers.dev/3",
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3"
    )

    @Volatile
    private var tmdbPrefer = 0

    private val tmdbKeys = listOf(
        "e716f19ab4d25edc5247239a8f3494f8",
        "c3d997893bf55c01f39f821b53781547",
        "439c478a771f35c05022f9feabcca01c"
    )

    private val httpClients: List<OkHttpClient> by lazy {
        val primary = app.baseClient.newBuilder()
            .dns(HiCineDns.ipv4SystemFirst)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val dohHttp11 = app.baseClient.newBuilder()
            .dns(HiCineDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .apply { applyPermissiveSsl(this) }
            .build()

        val pureDoh = OkHttpClient.Builder()
            .dns(HiCineDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .apply { applyPermissiveSsl(this) }
            .build()

        listOf(primary, dohHttp11, pureDoh)
    }

    private val noRedirectClients: List<OkHttpClient> by lazy {
        httpClients.map { c ->
            c.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(7, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun applyPermissiveSsl(builder: OkHttpClient.Builder) {
        runCatching {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
            builder.sslSocketFactory(sc.socketFactory, tm)
            builder.hostnameVerifier(HostnameVerifier { _, _ -> true })
        }
    }

    private val titleCache = ConcurrentHashMap<String, JSONObject>()

    override val mainPage = mainPageOf(
        "home:trending" to "Trending",
        "home:movies" to "Latest Movies",
        "home:newEps" to "Latest Episodes",
        "browse:type=movie&industry=hollywood" to "Hollywood Movies",
        "browse:type=series&industry=hollywood" to "Hollywood Series",
        "browse:type=movie&industry=bollywood" to "Bollywood Movies",
        "browse:type=series&industry=bollywood" to "Bollywood Series",
        "browse:type=anime" to "Anime"
    )

    // =========================================================================
    // HTTP Helpers
    // =========================================================================

    private fun httpGetRaw(
        url: String,
        headers: Map<String, String> = emptyMap(),
        redirect: Boolean = true
    ): Pair<Int, Pair<String, Map<String, String>>>? {
        val pool = if (redirect) httpClients else noRedirectClients
        for (client in pool) {
            val res = runCatching {
                val rb = Request.Builder().url(url).get()
                if (!headers.containsKey("User-Agent")) rb.header("User-Agent", ua)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { resp ->
                    val hdrMap = HashMap<String, String>()
                    for (i in 0 until resp.headers.size) {
                        hdrMap[resp.headers.name(i).lowercase()] = resp.headers.value(i)
                    }
                    val loc = resp.header("Location")
                    if (!loc.isNullOrBlank()) hdrMap["location"] = loc
                    val body = if (redirect) (resp.body?.string() ?: "") else ""
                    resp.code to (body to hdrMap)
                }
            }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun httpGetText(url: String, headers: Map<String, String> = emptyMap()): String? {
        val res = httpGetRaw(url, headers, redirect = true) ?: return null
        return if (res.first in 200..299) res.second.first else null
    }

    private fun httpGetJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject? {
        val txt = httpGetText(
            url,
            mapOf(
                "User-Agent" to ua,
                "Referer" to "$HICINE_HELP_ORIGIN/",
                "Accept" to "application/json, text/plain, */*"
            ) + headers
        )?.trim() ?: return null
        if (!txt.startsWith("{")) return null
        return runCatching { JSONObject(txt) }.getOrNull()
    }

    /**
     * @return 1 nếu HTTP 2xx và không phải HTML; -1 nếu trả về trang HTML; 0 nếu lỗi mạng/non-2xx.
     */
    private fun httpHeadStatus(url: String, referer: String = ""): Int {
        for (client in httpClients.take(2)) {
            val status = runCatching {
                val rb = Request.Builder().url(url).head().header("User-Agent", ua)
                if (referer.isNotBlank()) rb.header("Referer", referer)
                client.newCall(rb.build()).execute().use { resp ->
                    val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                    when {
                        ct.contains("text/html") || ct.contains("application/xhtml") -> -1
                        resp.code in 200..299 -> 1
                        else -> 0
                    }
                }
            }.getOrNull()
            if (status != null && status != 0) return status
        }
        return 0
    }

    private fun resolveRedirectLocation(url: String, referer: String = "$HICINE_HELP_ORIGIN/"): String? {
        for (client in noRedirectClients) {
            val loc = runCatching {
                val rb = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", ua)
                    .header("Referer", referer)
                client.newCall(rb.build()).execute().use { resp ->
                    if (resp.code in 300..399) {
                        val rawLoc = resp.header("Location")?.trim()
                        if (!rawLoc.isNullOrBlank()) {
                            return@use if (rawLoc.startsWith("http", ignoreCase = true)) {
                                rawLoc
                            } else {
                                URI(url).resolve(rawLoc).toString()
                            }
                        }
                    }
                    val fin = resp.request.url.toString()
                    if (resp.code in 200..299 && fin != url) fin else null
                }
            }.getOrNull()
            if (!loc.isNullOrBlank()) return loc
        }
        return null
    }

    // =========================================================================
    // Text / Parsing Helpers
    // =========================================================================

    private fun cleanTitle(raw: String?): String {
        var s = raw.orEmpty()
            .replace("&amp;", "&")
            .replace("&#038;", "&")
            .replace("&#8217;", "'")
            .replace("&#8211;", "-")
            .replace("&#8220;", "\"")
            .replace("&#8221;", "\"")
            .replace("&quot;", "\"")
            .replace(Regex("<[^>]+>"), " ")
            .trim()
        s = s.replace(Regex("""^(?:DownloadI?|Watch)\s+""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""^\[\s*18\+\s*]\s*""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""\s*\|\s*VegaMovieZ.*$""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""\s*\(\s*(?:19|20)\d{2}\s*\)\s*$"""), "")
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    private fun normalizeTitleForMatch(raw: String?): String {
        return cleanTitle(raw)
            .lowercase()
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
    }

    private fun extractYear(vararg fields: String?): Int? {
        for (f in fields) {
            if (f.isNullOrBlank()) continue
            val m = Regex("""\b((?:19|20)\d{2})\b""").find(f)
            val y = m?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (y != null && y in 1920..2035) return y
        }
        return null
    }

    private fun fixPoster(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isBlank() || s == "null") return null
        return when {
            s.startsWith("//") -> "https:$s"
            s.startsWith("/") -> "$HICINE_SBS_STORAGE$s"
            s.startsWith("http://") -> "https://${s.removePrefix("http://")}"
            else -> s
        }
    }

    private fun extractQualityLabel(text: String?): String {
        val s = text.orEmpty()
        val m = Regex("""\b(2160p|1440p|1080p|720p|480p|360p|4k)\b""", RegexOption.IGNORE_CASE).find(s)
            ?: return ""
        val q = m.groupValues[1].lowercase()
        return if (q == "4k") "2160p" else q
    }

    private fun qualityValue(label: String): Int {
        return when (label.lowercase()) {
            "2160p", "4k" -> Qualities.P2160.value
            "1440p" -> Qualities.P1440.value
            "1080p" -> Qualities.P1080.value
            "720p" -> Qualities.P720.value
            "480p" -> Qualities.P480.value
            "360p" -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun qualityRank(label: String): Int {
        return when (label.lowercase()) {
            "2160p", "4k" -> 5
            "1440p" -> 4
            "1080p" -> 3
            "720p" -> 2
            "480p" -> 1
            "360p" -> 0
            else -> 1
        }
    }

    private fun extractSizeLabel(text: String?): String {
        val m = Regex("""([\d.]+)\s*(GB|MB)""", RegexOption.IGNORE_CASE).find(text.orEmpty()) ?: return ""
        return "${m.groupValues[1]}${m.groupValues[2].uppercase()}"
    }

    private fun extractLangLabel(text: String?): String {
        val s = text.orEmpty().lowercase()
        val langs = listOf(
            "hindi", "punjabi", "urdu", "tamil", "telugu", "marathi",
            "kannada", "malayalam", "bengali", "gujarati", "english",
            "korean", "japanese", "chinese", "spanish", "arabic"
        )
        val found = langs.filter { s.contains(it) }
        return found.joinToString("-") { it.replaceFirstChar { c -> c.uppercaseChar() } }
    }

    private fun langTier(langLabel: String): Int {
        val l = langLabel.lowercase()
        return when {
            l.isBlank() -> 3
            l.contains("hindi") -> 0
            l.contains("punjabi") || l.contains("urdu") -> 1
            l.contains("english") -> 4
            else -> 2
        }
    }

    private fun extractQueryParam(url: String, key: String): String? {
        val qi = url.indexOf('?')
        if (qi < 0) return null
        val qs = url.substring(qi + 1).substringBefore('#')
        for (pair in qs.split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val decodedK = runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)
            if (decodedK == key) {
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                return runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            }
        }
        return null
    }

    private fun toHelpSearchResponse(obj: JSONObject): SearchResponse? {
        val id = obj.optString("id", "").trim()
        if (id.isBlank()) return null
        val rawTitle = obj.optString("title", "").ifBlank { obj.optString("full", "") }
        val title = cleanTitle(rawTitle).ifBlank { return null }
        val full = obj.optString("full", "")
        val kind = obj.optString("kind", "movie").lowercase()
        val isAnime = full.contains("anime", ignoreCase = true)
        val tvType = when {
            kind == "series" && isAnime -> TvType.Anime
            kind == "series" -> TvType.TvSeries
            else -> TvType.Movie
        }
        val year = obj.optInt("year", 0).takeIf { it > 1900 }
            ?: extractYear(full, rawTitle)
        val poster = fixPoster(obj.optString("poster", "")) ?: HICINE_PLACEHOLDER
        val url = "$HICINE_HELP_ORIGIN/title/$id"

        return when (tvType) {
            TvType.Anime -> newAnimeSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
            }
            TvType.TvSeries -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            else -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun toLegacySbsSearchResponse(obj: JSONObject, forcedCol: String? = null): SearchResponse? {
        val recId = obj.opt("record_id")?.toString()?.trim().orEmpty()
        if (recId.isBlank()) return null
        val rawTitle = obj.optString("title", "").trim()
        val title = cleanTitle(rawTitle).ifBlank { return null }
        val cats = obj.optString("categories", "").lowercase()
        val col = forcedCol ?: when {
            cats.contains("anime") -> "anime"
            cats.contains("bollywood") && cats.contains("series") -> "bollywood_series"
            cats.contains("bollywood") -> "bollywood_movies"
            cats.contains("series") || cats.contains("k-drama") -> "hollywood_series"
            else -> "hollywood_movies"
        }
        val isSeries = col.contains("series") || col == "anime"
        val tvType = when {
            col == "anime" -> TvType.Anime
            isSeries -> TvType.TvSeries
            else -> TvType.Movie
        }
        val poster = fixPoster(obj.optString("featured_image").ifBlank { obj.optString("poster") })
            ?: HICINE_PLACEHOLDER
        val year = extractYear(rawTitle, obj.optString("date"))
        val url = "$HICINE_SBS_API/api/$col/$recId"

        return when (tvType) {
            TvType.Anime -> newAnimeSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
            }
            TvType.TvSeries -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            else -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    // =========================================================================
    // MainPage & Search
    // =========================================================================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val spec = request.data
        val items = ArrayList<SearchResponse>()
        var hasNext = false

        if (spec.startsWith("home:")) {
            if (page > 1) {
                return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
            }
            val key = spec.removePrefix("home:")
            val homeJson = httpGetJson("$HICINE_HELP_ORIGIN/hapi/home")
            val arr = homeJson?.optJSONArray(key)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { toHelpSearchResponse(it) }?.let(items::add)
                }
            }
        } else if (spec.startsWith("browse:")) {
            val query = spec.removePrefix("browse:")
            val browseJson = httpGetJson("$HICINE_HELP_ORIGIN/hapi/browse?$query&page=$page")
            if (browseJson != null) {
                val arr = browseJson.optJSONArray("items")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { toHelpSearchResponse(it) }?.let(items::add)
                    }
                }
                hasNext = browseJson.optBoolean("hasMore", false)
            }
        }

        // Fallback sang api.hicine.sbs nếu hicine.help không trả về dữ liệu
        if (items.isEmpty()) {
            val limit = 20
            val offset = (page - 1) * limit
            val fallbackCol = when {
                spec.contains("anime") -> "anime"
                spec.contains("bollywood") && spec.contains("series") -> "bollywood_series"
                spec.contains("bollywood") -> "bollywood_movies"
                spec.contains("series") || spec == "home:newEps" -> "hollywood_series"
                spec == "home:trending" -> "trending-paginated"
                else -> "hollywood_movies"
            }
            val url = "$HICINE_SBS_API/api/$fallbackCol?offset=$offset&limit=$limit"
            val json = httpGetJson(url, mapOf("Referer" to "https://www.hicine.sbs/"))
            val arr = json?.optJSONArray("data")
            if (arr != null) {
                val forced = if (fallbackCol == "trending-paginated") null else fallbackCol
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { toLegacySbsSearchResponse(it, forced) }?.let(items::add)
                }
                hasNext = arr.length() >= limit
            }
        }

        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()

        val helpJson = httpGetJson("$HICINE_HELP_ORIGIN/hapi/search?q=$encoded&page=1")
        val helpArr = helpJson?.optJSONArray("items")
        if (helpArr != null) {
            for (i in 0 until helpArr.length()) {
                val obj = helpArr.optJSONObject(i) ?: continue
                val sr = toHelpSearchResponse(obj) ?: continue
                val itemYear = obj.optInt("year", 0).takeIf { it > 1900 }
                    ?: extractYear(obj.optString("full"), obj.optString("title"))
                    ?: 0
                val key = "${sr.name.lowercase()}|${sr.type}|$itemYear"
                if (seen.add(key)) out.add(sr)
            }
        }

        if (out.isEmpty()) {
            val raw = httpGetText(
                "$HICINE_SBS_API/api/search/$encoded",
                mapOf("Referer" to "https://www.hicine.sbs/", "Accept" to "application/json")
            )?.trim()
            val arr = when {
                raw?.startsWith("[") == true -> runCatching { JSONArray(raw) }.getOrNull()
                raw?.startsWith("{") == true -> runCatching { JSONObject(raw).optJSONArray("results") ?: JSONObject(raw).optJSONArray("data") }.getOrNull()
                else -> null
            }
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val sr = toLegacySbsSearchResponse(obj) ?: continue
                    val itemYear = extractYear(obj.optString("title"), obj.optString("date")) ?: 0
                    val key = "${sr.name.lowercase()}|${sr.type}|$itemYear"
                    if (seen.add(key)) out.add(sr)
                }
            }
        }

        return out
    }

    // =========================================================================
    // Ref Parsing (Hỗ trợ cả hicine.help v2 lẫn legacy bs/api/... & api.hicine.sbs)
    // =========================================================================

    private data class HiCineRef(
        val isHelpV2: Boolean,
        val helpId: String = "",
        val legacyUrl: String = "",
        val kind: String = "movie",
        val season: Int = 0,
        val episode: Int = 0,
        val imdbHint: String = "",
        val titleHint: String = ""
    )

    private fun repairLegacyApiUrl(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("bs/api/", ignoreCase = true)) {
            s = "$HICINE_SBS_API/${s.substring(3)}"
        } else if (s.startsWith("/api/", ignoreCase = true)) {
            s = "$HICINE_SBS_API$s"
        } else if (s.startsWith("api/", ignoreCase = true)) {
            s = "$HICINE_SBS_API/$s"
        }
        return s
    }

    private fun parseHiCineRef(rawData: String): HiCineRef? {
        val raw = rawData.trim()
        if (raw.isBlank()) return null

        // Format mới: hicine:v2:<id>|||<kind>|||<season>|||<ep>|||<imdb>|||<title>
        if (raw.startsWith("hicine:v2:")) {
            val parts = raw.removePrefix("hicine:v2:").split("|||")
            val id = parts.getOrNull(0)?.trim().orEmpty()
            if (id.isNotBlank()) {
                return HiCineRef(
                    isHelpV2 = true,
                    helpId = id,
                    kind = parts.getOrNull(1)?.ifBlank { "movie" } ?: "movie",
                    season = parts.getOrNull(2)?.toIntOrNull() ?: 0,
                    episode = parts.getOrNull(3)?.toIntOrNull() ?: 0,
                    imdbHint = parts.getOrNull(4)?.trim().orEmpty(),
                    titleHint = parts.getOrNull(5)?.trim().orEmpty()
                )
            }
        }

        // URL hicine.help/title/<id> hoặc /hapi/t?c=<id>
        Regex("""hicine\.help/(?:title/|hapi/t\?c=)([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(raw)?.let { m ->
            val id = m.groupValues[1]
            return HiCineRef(isHelpV2 = true, helpId = id)
        }

        // Legacy pipe format: (https://api.hicine.sbs/api/...|bs/api/...)|||season|||ep
        val pipeParts = raw.split("|||")
        val repairedUrl = repairLegacyApiUrl(pipeParts[0])
        if (repairedUrl.contains("/api/", ignoreCase = true)) {
            val urlSeasonEp = Regex("""/season/(\d+)/episode/(\d+)""", RegexOption.IGNORE_CASE).find(repairedUrl)
            val baseApiUrl = repairedUrl.replace(Regex("""/season/\d+/episode/\d+.*$""", RegexOption.IGNORE_CASE), "")
            val s = pipeParts.getOrNull(1)?.toIntOrNull()
                ?: urlSeasonEp?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 0
            val e = pipeParts.getOrNull(2)?.toIntOrNull()
                ?: urlSeasonEp?.groupValues?.getOrNull(2)?.toIntOrNull()
                ?: 0
            val isSeries = baseApiUrl.contains("series", ignoreCase = true) ||
                baseApiUrl.contains("anime", ignoreCase = true) ||
                s > 0 || e > 0
            return HiCineRef(
                isHelpV2 = false,
                legacyUrl = baseApiUrl,
                kind = if (isSeries) "series" else "movie",
                season = s,
                episode = e
            )
        }

        return null
    }

    // =========================================================================
    // Load Detail
    // =========================================================================

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseHiCineRef(url) ?: return null
        if (ref.isHelpV2) {
            return loadFromHelp(ref.helpId, url)
        }
        return loadFromLegacySbs(ref.legacyUrl, url)
    }

    private suspend fun loadFromHelp(helpId: String, originalUrl: String): LoadResponse? {
        val detail = titleCache[helpId] ?: httpGetJson("$HICINE_HELP_ORIGIN/hapi/t?c=${URLEncoder.encode(helpId, "UTF-8")}")
            ?.also { titleCache[helpId] = it }
            ?: return null

        val rawTitle = detail.optString("title", "").ifBlank { detail.optString("full", "") }
        val title = cleanTitle(rawTitle).ifBlank { "HiCine Title" }
        val full = detail.optString("full", "")
        val kind = detail.optString("kind", "movie").lowercase()
        val year = detail.optInt("year", 0).takeIf { it > 1900 } ?: extractYear(full, rawTitle)
        val imdb = detail.optString("imdb", "").trim().takeIf { it.startsWith("tt") }.orEmpty()
        val plot = detail.optString("plot", "").trim()
            .ifBlank { detail.optJSONObject("meta")?.optString("description", "").orEmpty() }
            .takeIf { it.isNotBlank() }

        val meta = detail.optJSONObject("meta")
        val poster = fixPoster(
            meta?.optString("poster").orEmpty()
                .ifBlank { detail.optString("poster", "") }
        ) ?: if (imdb.isNotBlank()) "https://images.metahub.space/poster/medium/$imdb/img" else HICINE_PLACEHOLDER
        val backdrop = fixPoster(meta?.optString("background").orEmpty()) ?: poster

        val genres = ArrayList<String>()
        meta?.optJSONArray("genres")?.let { gArr ->
            for (i in 0 until gArr.length()) {
                gArr.optString(i, "").trim().takeIf { it.isNotBlank() }?.let(genres::add)
            }
        }

        val groupsArr = detail.optJSONArray("groups") ?: JSONArray()
        val safeTitleHint = title.replace("|||", " ")

        if (kind == "movie") {
            val dataRef = "hicine:v2:$helpId|||movie|||0|||0|||$imdb|||$safeTitleHint"
            return newMovieLoadResponse(title, originalUrl, TvType.Movie, dataRef) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                if (genres.isNotEmpty()) this.tags = genres
            }
        }

        // Series / Anime: chọn 1 group đại diện cho mỗi season rồi gọi song song /hapi/g
        val seasonReps = LinkedHashMap<Int, Pair<String, Int>>() // season -> (k, score)
        for (i in 0 until groupsArr.length()) {
            val gObj = groupsArr.optJSONObject(i) ?: continue
            val k = gObj.optString("k", "").trim()
            if (k.isBlank()) continue
            val sNum = gObj.optInt("season", 1).coerceAtLeast(1)
            val head = gObj.optString("head", "")
            val qScore = qualityRank(gObj.optString("quality", "")) + if (head.contains("hindi", ignoreCase = true)) 10 else 0
            val existing = seasonReps[sNum]
            if (existing == null || qScore > existing.second) {
                seasonReps[sNum] = k to qScore
            }
        }

        val episodes = seasonReps.entries.toList().amap { (sNum, pair) ->
            val gJson = httpGetJson("$HICINE_HELP_ORIGIN/hapi/g?k=${URLEncoder.encode(pair.first, "UTF-8")}")
            val itemsArr = gJson?.optJSONArray("items") ?: JSONArray()
            val list = ArrayList<Episode>(itemsArr.length())
            val seenEp = HashSet<Int>()
            for (j in 0 until itemsArr.length()) {
                val epObj = itemsArr.optJSONObject(j) ?: continue
                val epNum = epObj.optInt("ep", j + 1).coerceAtLeast(1)
                if (!seenEp.add(epNum)) continue
                val epData = "hicine:v2:$helpId|||series|||$sNum|||$epNum|||$imdb|||$safeTitleHint"
                list.add(
                    newEpisode(epData) {
                        this.name = "Episode $epNum"
                        this.season = sNum
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                )
            }
            list
        }.flatten().sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

        if (episodes.isEmpty()) {
            // Fallback sang Movie nếu series chưa có tập riêng
            val dataRef = "hicine:v2:$helpId|||movie|||0|||0|||$imdb|||$safeTitleHint"
            return newMovieLoadResponse(title, originalUrl, TvType.Movie, dataRef) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                if (genres.isNotEmpty()) this.tags = genres
            }
        }

        val tvType = if (full.contains("anime", ignoreCase = true)) TvType.Anime else TvType.TvSeries
        return newTvSeriesLoadResponse(title, originalUrl, tvType, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            if (genres.isNotEmpty()) this.tags = genres
        }
    }

    private suspend fun loadFromLegacySbs(apiUrl: String, originalUrl: String): LoadResponse? {
        val det = httpGetJson(apiUrl, mapOf("Referer" to "https://www.hicine.sbs/")) ?: return null
        val title = cleanTitle(det.optString("title", "")).ifBlank { "HiCine Title" }
        val poster = fixPoster(det.optString("featured_image").ifBlank { det.optString("poster") }) ?: HICINE_PLACEHOLDER
        val year = extractYear(det.optString("title"), det.optString("date"))
        val plot = det.optString("content", "").ifBlank { det.optString("excerpt", "") }
            .replace(Regex("<[^>]+>"), " ").trim().takeIf { it.isNotBlank() }

        val episodes = ArrayList<Episode>()
        for (s in 1..20) {
            val seasonText = det.optString("season_$s", "").trim()
            if (seasonText.isBlank() || seasonText == "null") continue
            for (line in seasonText.split(Regex("""\r?\n"""))) {
                val m = Regex("""episode\s*(\d+)""", RegexOption.IGNORE_CASE).find(line) ?: continue
                val epNum = m.groupValues[1].toIntOrNull() ?: continue
                episodes.add(
                    newEpisode("$apiUrl|||$s|||$epNum") {
                        this.name = "Episode $epNum"
                        this.season = s
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                )
            }
        }

        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, originalUrl, TvType.Movie, "$apiUrl|||0|||0") {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
            }
        } else {
            val tvType = if (apiUrl.contains("anime", ignoreCase = true)) TvType.Anime else TvType.TvSeries
            newTvSeriesLoadResponse(title, originalUrl, tvType, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
            }
        }
    }

    // =========================================================================
    // TMDB Match & Subtitles (OpenSubtitles + SubDL)
    // =========================================================================

    private data class TmdbMatch(
        val tmdbId: Int,
        val imdbId: String,
        val title: String
    )

    private fun tmdbGet(path: String): JSONObject? {
        val sep = if (path.contains("?")) "&" else "?"
        for (i in tmdbHosts.indices) {
            val idx = (tmdbPrefer + i) % tmdbHosts.size
            val host = tmdbHosts[idx]
            for (key in tmdbKeys) {
                val body = httpGetText("$host$path${sep}api_key=$key", mapOf("Accept" to "application/json"))
                    ?.trim() ?: continue
                if (!body.startsWith("{")) continue
                val json = runCatching { JSONObject(body) }.getOrNull() ?: continue
                if (!json.has("status_code")) {
                    tmdbPrefer = idx
                    return json
                }
            }
        }
        return null
    }

    private fun resolveTmdbAndImdb(
        titleHint: String,
        yearHint: Int?,
        imdbHint: String,
        isTv: Boolean
    ): TmdbMatch? {
        var imdbId = imdbHint.trim().takeIf { it.startsWith("tt") }.orEmpty()
        var tmdbId = 0
        var resolvedTitle = cleanTitle(titleHint)
        val kind = if (isTv) "tv" else "movie"

        if (imdbId.isNotBlank()) {
            val found = tmdbGet("/find/$imdbId?external_source=imdb_id")
            val arr = found?.optJSONArray(if (isTv) "tv_results" else "movie_results")
                ?: found?.optJSONArray("movie_results")
                ?: found?.optJSONArray("tv_results")
            val first = arr?.optJSONObject(0)
            if (first != null) {
                tmdbId = first.optInt("id", 0)
                val t = first.optString(if (isTv) "name" else "title", "").trim()
                if (t.isNotBlank()) resolvedTitle = t
            }
        }

        if (tmdbId <= 0 && resolvedTitle.isNotBlank()) {
            val enc = URLEncoder.encode(resolvedTitle, "UTF-8")
            val searchJson = tmdbGet("/search/$kind?query=$enc&include_adult=false")
            val results = searchJson?.optJSONArray("results")
            if (results != null && results.length() > 0) {
                var hit: JSONObject? = null
                if (yearHint != null) {
                    for (i in 0 until results.length()) {
                        val o = results.optJSONObject(i) ?: continue
                        val d = o.optString(if (isTv) "first_air_date" else "release_date", "")
                        if (d.startsWith(yearHint.toString())) {
                            hit = o
                            break
                        }
                    }
                }
                if (hit == null) hit = results.optJSONObject(0)
                if (hit != null) {
                    tmdbId = hit.optInt("id", 0)
                    val t = hit.optString(if (isTv) "name" else "title", "").trim()
                    if (t.isNotBlank()) resolvedTitle = t
                }
            }
        }

        if (tmdbId > 0 && imdbId.isBlank()) {
            val ext = tmdbGet("/$kind/$tmdbId/external_ids")
            val exImdb = ext?.optString("imdb_id", "")?.trim().orEmpty()
            if (exImdb.startsWith("tt")) imdbId = exImdb
        }

        return if (tmdbId > 0 || imdbId.isNotBlank()) {
            TmdbMatch(tmdbId, imdbId, resolvedTitle)
        } else {
            null
        }
    }

    private data class SubCandidate(
        val label: String,
        val url: String
    )

    private fun appendSubExtFragment(url: String, formatHint: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".ass") || lower.contains(".ssa")) {
            return url
        }
        val cleanExt = when (formatHint.lowercase()) {
            "vtt", "webvtt" -> "vtt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            else -> "srt"
        }
        return "$url#file.$cleanExt"
    }

    private object HiCineSubdlZipProxy {
        data class Entry(val zipUrl: String, val isTv: Boolean, val season: Int?, val episode: Int?, val ua: String)

        private var serverSocket: ServerSocket? = null
        private var port: Int = -1
        private val seq = AtomicInteger(0)
        private val entries = ConcurrentHashMap<String, Entry>()
        private val cache = ConcurrentHashMap<String, Pair<String, ByteArray>>()

        @Synchronized
        fun ensureStarted(): Int {
            if (port > 0 && serverSocket?.isClosed == false) return port
            return runCatching {
                val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                port = ss.localPort
                Thread {
                    while (!ss.isClosed) {
                        try {
                            val client = ss.accept()
                            Thread { handleClient(client) }.apply { isDaemon = true }.start()
                        } catch (_: Exception) {
                            if (ss.isClosed) break
                        }
                    }
                }.apply { isDaemon = true }.start()
                port
            }.getOrDefault(-1)
        }

        fun register(zipUrl: String, isTv: Boolean, season: Int?, episode: Int?, ua: String): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            if (entries.size > 150) entries.clear()
            val tok = seq.incrementAndGet().toString()
            entries[tok] = Entry(zipUrl, isTv, season, episode, ua)
            return "http://127.0.0.1:$p/subdl/$tok.srt"
        }

        private fun handleClient(socket: Socket) {
            try {
                socket.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val reqLine = reader.readLine() ?: return
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val parts = reqLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val rawPath = parts.getOrNull(1) ?: ""
                val tok = Regex("""/subdl/(\d+)\.srt""").find(rawPath)?.groupValues?.getOrNull(1)
                val entry = tok?.let { entries[it] }
                val out = socket.getOutputStream()
                if (tok == null || entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val resolved = cache[tok] ?: fetchAndUnzip(entry)?.also { res ->
                    if (cache.size >= 12) cache.clear()
                    cache[tok] = res
                }
                if (resolved == null) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val (mime, bytes) = resolved
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(bytes)
                out.flush()
            } catch (_: Exception) {
            } finally {
                try { socket.close() } catch (_: Exception) { }
            }
        }

        private fun fetchAndUnzip(entry: Entry): Pair<String, ByteArray>? {
            var current = entry.zipUrl
            var bytes: ByteArray? = null
            for (hop in 0..3) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(current).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 10_000
                        readTimeout = 12_000
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", entry.ua)
                        setRequestProperty("Referer", "https://subdl.com/")
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")?.trim()
                        if (!loc.isNullOrBlank()) {
                            current = if (loc.startsWith("http", true)) loc else URL(URL(current), loc).toString()
                            continue
                        }
                    }
                    if (code in 200..299) bytes = conn.inputStream.use { it.readBytes() }
                    break
                } catch (_: Exception) {
                    break
                } finally {
                    conn?.disconnect()
                }
            }
            val raw = bytes ?: return null
            if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte()) {
                val exts = listOf(".srt", ".vtt", ".ass", ".ssa")
                val collected = ArrayList<Pair<String, ByteArray>>()
                ZipInputStream(ByteArrayInputStream(raw)).use { zis ->
                    var ze = zis.nextEntry
                    while (ze != null) {
                        val n = ze.name ?: ""
                        val l = n.lowercase()
                        if (!ze.isDirectory && !l.contains("__macosx/") && exts.any { l.endsWith(it) }) {
                            val d = zis.readBytes()
                            if (d.isNotEmpty()) collected.add(n to d)
                        }
                        zis.closeEntry()
                        ze = zis.nextEntry
                    }
                }
                if (collected.isEmpty()) return null
                val s2 = entry.season?.toString()?.padStart(2, '0')
                val e2 = entry.episode?.toString()?.padStart(2, '0')
                val best = collected.sortedWith(
                    compareBy<Pair<String, ByteArray>>(
                        {
                            if (!entry.isTv || s2 == null || e2 == null) 0
                            else {
                                val fn = it.first.lowercase()
                                val match = fn.contains("s${s2}e${e2}") || fn.contains("s${entry.season}e${e2}") ||
                                    fn.contains("${entry.season}x${e2}") || fn.contains("ep${e2}") || fn.contains("e${e2}")
                                if (match) 0 else 1
                            }
                        },
                        { if (it.first.lowercase().endsWith(".srt")) 0 else 1 }
                    )
                ).first()
                val mime = if (best.first.lowercase().endsWith(".vtt")) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
                return mime to best.second
            }
            val head = raw.take(150).toByteArray().toString(Charsets.UTF_8).trimStart()
            if (head.startsWith("<")) return null
            val mime = if (head.contains("WEBVTT", true)) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
            return mime to raw
        }
    }

    private fun resolveSubdlKey(): String {
        val ctx = HiCineSubtitleStore.getAppContext() ?: CommonActivity.activity?.applicationContext
        val saved = ctx?.let {
            runCatching {
                it.getSharedPreferences(HiCineSubtitleStore.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(HiCineSubtitleStore.KEY_SUBDL_API, "")?.trim().orEmpty()
            }.getOrDefault("")
        }.orEmpty()
        return saved.ifBlank { HICINE_DEFAULT_SUBDL_KEY }
    }

    private suspend fun fetchSubtitles(
        match: TmdbMatch?,
        titleHint: String,
        yearHint: Int?,
        isTv: Boolean,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        val imdbId = match?.imdbId.orEmpty()
        val tmdbId = match?.tmdbId ?: 0
        val cleanTitle = match?.title?.ifBlank { cleanTitle(titleHint) } ?: cleanTitle(titleHint)
        val subdlKey = resolveSubdlKey()

        val allCands = listOf(0, 1, 2).amap { mode ->
            val list = ArrayList<SubCandidate>()
            when (mode) {
                0 -> {
                    // OpenSubtitles REST
                    if (imdbId.startsWith("tt")) {
                        val cleanId = imdbId.removePrefix("tt").trimStart('0').ifEmpty { imdbId.removePrefix("tt") }
                        val osHdr = mapOf("User-Agent" to "trailers.to-UA", "X-User-Agent" to "trailers.to-UA")
                        for ((code, lbl) in listOf("vie" to "Vietnamese", "eng" to "English")) {
                            runCatching {
                                val u = if (isTv && season > 0 && episode > 0) {
                                    "https://rest.opensubtitles.org/search/episode-$episode/imdbid-$cleanId/season-$season/sublanguageid-$code"
                                } else {
                                    "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$code"
                                }
                                val body = httpGetText(u, osHdr)?.trim().orEmpty()
                                if (!body.startsWith("[")) return@runCatching
                                val arr = JSONArray(body)
                                var added = 0
                                for (i in 0 until arr.length()) {
                                    if (added >= 3) break
                                    val o = arr.optJSONObject(i) ?: continue
                                    val raw = o.optString("SubDownloadLink", "").trim()
                                    if (!raw.startsWith("http")) continue
                                    val direct = raw.replace("/filead/", "/subencoding-utf8/filead/")
                                        .replace("/file/", "/subencoding-utf8/file/")
                                        .removeSuffix(".gz")
                                    val fmt = o.optString("SubFormat", "srt")
                                    val rel = o.optString("MovieReleaseName", "").trim().take(24)
                                    val name = if (rel.isNotBlank()) "$lbl • OpenSubtitles ($rel)" else "$lbl • OpenSubtitles"
                                    list.add(SubCandidate(name, appendSubExtFragment(direct, fmt)))
                                    added++
                                }
                            }
                        }
                    }
                }
                1 -> {
                    // OpenSubtitles Stremio V3
                    if (imdbId.startsWith("tt")) {
                        runCatching {
                            val u = if (isTv && season > 0 && episode > 0) {
                                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
                            } else {
                                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
                            }
                            val body = httpGetText(u, mapOf("User-Agent" to ua))?.trim().orEmpty()
                            if (!body.startsWith("{")) return@runCatching
                            val arr = JSONObject(body).optJSONArray("subtitles") ?: return@runCatching
                            var vi = 0
                            var en = 0
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                val su = o.optString("url", "").trim()
                                if (!su.startsWith("http")) continue
                                val l = o.optString("lang", "").lowercase()
                                val rel = o.optString("releaseGroup", "").trim().take(24)
                                when {
                                    (l == "vie" || l == "vi") && vi < 3 -> {
                                        val lbl = if (rel.isNotBlank()) "Vietnamese • OS-V3 ($rel)" else "Vietnamese • OS-V3"
                                        list.add(SubCandidate(lbl, appendSubExtFragment(su, "srt")))
                                        vi++
                                    }
                                    (l == "eng" || l == "en") && en < 3 -> {
                                        val lbl = if (rel.isNotBlank()) "English • OS-V3 ($rel)" else "English • OS-V3"
                                        list.add(SubCandidate(lbl, appendSubExtFragment(su, "srt")))
                                        en++
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    // SubDL (API key nếu có, hoặc scrape trang subdl.com miễn phí)
                    runCatching {
                        if (subdlKey.isNotBlank() && (imdbId.startsWith("tt") || tmdbId > 0)) {
                            val idParam = if (imdbId.startsWith("tt")) "imdb_id=$imdbId" else "tmdb_id=$tmdbId"
                            val apiUrl = if (isTv && season > 0 && episode > 0) {
                                "https://api.subdl.com/api/v1/subtitles?api_key=${URLEncoder.encode(subdlKey, "UTF-8")}&$idParam&type=tv&season_number=$season&episode_number=$episode&languages=VI,EN"
                            } else {
                                "https://api.subdl.com/api/v1/subtitles?api_key=${URLEncoder.encode(subdlKey, "UTF-8")}&$idParam&type=movie&languages=VI,EN"
                            }
                            val j = httpGetJson(apiUrl)
                            val subs = j?.optJSONArray("subtitles")
                            if (subs != null) {
                                var vi = 0
                                var en = 0
                                for (i in 0 until subs.length()) {
                                    val o = subs.optJSONObject(i) ?: continue
                                    val l = o.optString("language", "").lowercase()
                                    val isVi = l.contains("vietnam") || l == "vi" || l == "vie"
                                    val isEn = l.contains("english") || l == "en" || l == "eng"
                                    if ((isVi && vi >= 3) || (isEn && en >= 3) || (!isVi && !isEn)) continue
                                    val rp = o.optString("url", "").trim()
                                    if (rp.isBlank()) continue
                                    val fullZip = when {
                                        rp.startsWith("http", true) -> rp
                                        rp.startsWith("/") -> "https://dl.subdl.com$rp"
                                        else -> "https://dl.subdl.com/$rp"
                                    }
                                    val px = HiCineSubdlZipProxy.register(
                                        fullZip,
                                        isTv,
                                        season.takeIf { it > 0 },
                                        episode.takeIf { it > 0 },
                                        ua
                                    ) ?: continue
                                    if (isVi) {
                                        vi++
                                        list.add(SubCandidate("Vietnamese • SubDL #$vi", px))
                                    } else {
                                        en++
                                        list.add(SubCandidate("English • SubDL #$en", px))
                                    }
                                }
                            }
                        }

                        if (list.isEmpty()) {
                            val searchQueries = listOfNotNull(
                                imdbId.takeIf { it.startsWith("tt") },
                                if (cleanTitle.isNotBlank() && yearHint != null) "$cleanTitle $yearHint" else null,
                                cleanTitle.takeIf { it.isNotBlank() }
                            ).distinct()
                            var pageBase: String? = null
                            for (sq in searchQueries) {
                                val html = httpGetText("https://subdl.com/search/${URLEncoder.encode(sq, "UTF-8")}") ?: continue
                                val cands = Regex("href=\"(https://subdl\\.com/subtitle/sd[^\"'\\s]+|/subtitle/sd[^\"'\\s]+)\"")
                                    .findAll(html)
                                    .map { m ->
                                        val u = m.groupValues[1]
                                        if (u.startsWith("http")) u else "https://subdl.com$u"
                                    }.distinct().toList()
                                if (cands.isNotEmpty()) {
                                    pageBase = cands.firstOrNull { isTv && it.contains("/tv/") }
                                        ?: cands.firstOrNull { !isTv && !it.contains("/tv/") }
                                        ?: cands.first()
                                    break
                                }
                            }
                            if (!pageBase.isNullOrBlank()) {
                                val base = pageBase.trimEnd('/')
                                for ((langPath, langName) in listOf("vietnamese" to "Vietnamese", "english" to "English")) {
                                    val html = httpGetText("$base/$langPath") ?: continue
                                    val dlLinks = Regex("href=\"(https://dl\\.subdl\\.com/subtitle/[^\"'\\s]+)\"")
                                        .findAll(html).map { it.groupValues[1] }.distinct().take(2).toList()
                                    for ((idx, dl) in dlLinks.withIndex()) {
                                        val px = HiCineSubdlZipProxy.register(
                                            dl,
                                            isTv,
                                            season.takeIf { it > 0 },
                                            episode.takeIf { it > 0 },
                                            ua
                                        ) ?: continue
                                        list.add(SubCandidate("$langName • SubDL #${idx + 1}", px))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            list
        }.flatten()

        val seenUrls = HashSet<String>()
        var count = 0
        for (c in allCands) {
            if (!seenUrls.add(c.url)) continue
            subtitleCallback.invoke(SubtitleFile(c.label, c.url))
            count++
        }
        return count
    }

    // =========================================================================
    // Link Resolution: hicine.help (/hapi) + Legacy Worker Fallback
    // =========================================================================

    private data class HelpGroupSpec(
        val k: String,
        val quality: String,
        val size: String,
        val langLabel: String,
        val season: Int,
        val head: String
    )

    private fun findBestHelpIdBySearch(titleHint: String, yearHint: Int?, isTv: Boolean): String? {
        val clean = cleanTitle(titleHint)
        if (clean.isBlank()) return null
        val json = httpGetJson("$HICINE_HELP_ORIGIN/hapi/search?q=${URLEncoder.encode(clean, "UTF-8")}&page=1")
            ?: return null
        val items = json.optJSONArray("items") ?: return null
        val targetNorm = normalizeTitleForMatch(clean)
        val wantKind = if (isTv) "series" else "movie"

        var bestId: String? = null
        var bestScore = -1
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isBlank()) continue
            val itemTitleNorm = normalizeTitleForMatch(o.optString("title", ""))
            val itemKind = o.optString("kind", "").lowercase()
            val itemYear = o.optInt("year", 0).takeIf { it > 1900 }
                ?: extractYear(o.optString("full", ""))

            var score = 0
            if (itemTitleNorm == targetNorm) score += 100
            else if (itemTitleNorm.contains(targetNorm) || targetNorm.contains(itemTitleNorm)) score += 60
            else {
                val targetWords = targetNorm.split(' ').filter { it.length >= 2 }.toSet()
                val itemWords = itemTitleNorm.split(' ').filter { it.length >= 2 }.toSet()
                val overlap = targetWords.intersect(itemWords).size
                if (overlap == 0) continue
                score += overlap * 15
            }
            if (itemKind == wantKind) score += 30
            if (yearHint != null && itemYear != null) {
                if (itemYear == yearHint) score += 40
                else if (kotlin.math.abs(itemYear - yearHint) <= 1) score += 10
                else score -= 30
            }
            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }
        return if (bestScore >= 50) bestId else null
    }

    private fun canonicalCdnDedupeKey(url: String): String {
        val clean = url.substringBefore('#')
        val uri = runCatching { URI(clean) }.getOrNull() ?: return clean
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        if (host.contains("r2.dev") || host.contains("r2.cloudflarestorage.com")) {
            return "r2:$host$path"
        }
        if (host.contains("pixeldrain.")) {
            return "pixel:${path.substringAfterLast('/')}"
        }
        return clean
    }

    private fun convertPixelDrainDirect(url: String): String {
        val m = Regex("""^https?://(pixeldrain\.[a-z]+)/(?:u|api/file)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(url) ?: return url
        return "https://${m.groupValues[1]}/api/file/${m.groupValues[2]}"
    }

    private data class HelpHostTask(
        val group: HelpGroupSpec,
        val hostId: String,
        val hostK: String
    )

    private data class HelpOptionTask(
        val group: HelpGroupSpec,
        val optId: String,
        val optName: String,
        val optKind: String,
        val optK: String,
        val fileSize: String
    )

    private data class HelpResolvedStream(
        val group: HelpGroupSpec,
        val serverLabel: String,
        val directUrl: String,
        val fileSize: String
    )

    private suspend fun resolveViaHelpApi(
        helpId: String,
        isTv: Boolean,
        season: Int,
        episode: Int,
        emittedUrls: MutableSet<String>,
        emittedCanonKeys: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val detail = titleCache[helpId]
            ?: httpGetJson("$HICINE_HELP_ORIGIN/hapi/t?c=${URLEncoder.encode(helpId, "UTF-8")}")
                ?.also { titleCache[helpId] = it }
            ?: return 0

        val groupsArr = detail.optJSONArray("groups") ?: return 0
        val allGroups = ArrayList<HelpGroupSpec>()
        for (i in 0 until groupsArr.length()) {
            val g = groupsArr.optJSONObject(i) ?: continue
            val k = g.optString("k", "").trim()
            if (k.isBlank()) continue
            val head = g.optString("head", "")
            val q = g.optString("quality", "").ifBlank { extractQualityLabel(head) }.ifBlank { "HD" }
            val sz = g.optString("size", "").ifBlank { extractSizeLabel(head) }
            val langLbl = extractLangLabel(head)
            val sNum = g.optInt("season", 0)
            allGroups.add(HelpGroupSpec(k, q, sz, langLbl, sNum, head))
        }

        val matchingGroups = if (isTv && season > 0) {
            allGroups.filter { it.season == season }.ifEmpty { allGroups }
        } else {
            allGroups
        }.sortedWith(
            compareBy<HelpGroupSpec>(
                { langTier(it.langLabel) },
                { -qualityRank(it.quality) }
            )
        ).take(6)

        if (matchingGroups.isEmpty()) return 0
        ClipboardLogger.logAndCopy(
            "HiCine-Help",
            "id=$helpId groups=${matchingGroups.size} (${matchingGroups.joinToString { it.quality }})"
        )

        // Bước 1: Fetch /hapi/g cho các quality groups song song
        val hostTasks = matchingGroups.amap { grp ->
            val gJson = httpGetJson("$HICINE_HELP_ORIGIN/hapi/g?k=${URLEncoder.encode(grp.k, "UTF-8")}")
                ?: return@amap emptyList<HelpHostTask>()
            val items = gJson.optJSONArray("items") ?: return@amap emptyList<HelpHostTask>()
            var epItem: JSONObject? = null
            if (!isTv || episode <= 0) {
                epItem = items.optJSONObject(0)
            } else {
                for (j in 0 until items.length()) {
                    val it = items.optJSONObject(j) ?: continue
                    if (it.optInt("ep", -1) == episode) {
                        epItem = it
                        break
                    }
                }
            }
            val hosts = epItem?.optJSONArray("hosts") ?: return@amap emptyList<HelpHostTask>()
            val tasks = ArrayList<HelpHostTask>()
            for (j in 0 until hosts.length()) {
                val h = hosts.optJSONObject(j) ?: continue
                val hid = h.optString("id", "").lowercase()
                val hk = h.optString("k", "").trim()
                if (hk.isBlank()) continue
                // Ưu tiên vcloud & gdirect (trực tiếp R2, GoogleUserContent, PixelDrain)
                if (hid == "vcloud" || hid == "gdirect") {
                    tasks.add(HelpHostTask(grp, hid, hk))
                }
            }
            tasks
        }.flatten()

        if (hostTasks.isEmpty()) return 0

        // Bước 2: Gọi /hapi/dl song song cho tất cả hosts
        val optionTasks = hostTasks.amap { ht ->
            val dlJson = httpGetJson("$HICINE_HELP_ORIGIN/hapi/dl?k=${URLEncoder.encode(ht.hostK, "UTF-8")}")
                ?: return@amap emptyList<HelpOptionTask>()
            val dlSize = dlJson.optString("size", "").takeIf { it.isNotBlank() && it != "null" } ?: ht.group.size
            val opts = dlJson.optJSONArray("options") ?: return@amap emptyList<HelpOptionTask>()
            val out = ArrayList<HelpOptionTask>()
            for (j in 0 until opts.length()) {
                val o = opts.optJSONObject(j) ?: continue
                val oid = o.optString("id", "").lowercase()
                val ok = o.optString("k", "").trim()
                val kind = o.optString("kind", "").lowercase()
                if (ok.isBlank()) continue
                if (kind == "direct" || oid == "pixel" || oid == "fsl" || oid == "fsl2" || oid == "ten" || oid == "server1" || oid == "gdirect") {
                    val oname = o.optString("name", oid.uppercase()).ifBlank { oid.uppercase() }
                    out.add(HelpOptionTask(ht.group, oid, oname, kind, ok, dlSize))
                }
            }
            out
        }.flatten()

        if (optionTasks.isEmpty()) return 0

        // Bước 3: Resolve /hapi/go?k=... (no-redirect 302 Location) + HEAD verify song song
        val resolvedList = optionTasks.amap { ot ->
            val goUrl = "$HICINE_HELP_ORIGIN/hapi/go?k=${URLEncoder.encode(ot.optK, "UTF-8")}"
            val rawLoc = resolveRedirectLocation(goUrl, "$HICINE_HELP_ORIGIN/") ?: return@amap null
            val finalUrl = if (rawLoc.contains("pixeldrain.", ignoreCase = true)) {
                convertPixelDrainDirect(rawLoc)
            } else {
                rawLoc
            }
            if (!finalUrl.startsWith("http", ignoreCase = true)) return@amap null
            // Kiểm tra HEAD nhanh (không tải body) để chắc chắn link sống & không phải trang HTML
            val headState = httpHeadStatus(finalUrl)
            if (headState < 0) return@amap null
            if (headState == 0 && ot.optKind != "direct") return@amap null

            val srvName = when (ot.optId) {
                "fsl" -> "FSL"
                "fsl2" -> "FSL v2"
                "ten" -> "10Gbps"
                "gdirect" -> "G-Direct"
                "server1" -> "Server 1"
                "pixel" -> "PixelDrain"
                else -> ot.optName
            }
            HelpResolvedStream(ot.group, srvName, finalUrl, ot.fileSize)
        }.filterNotNull()

        var emitted = 0
        for (rs in resolvedList) {
            val canon = canonicalCdnDedupeKey(rs.directUrl)
            if (!emittedUrls.add(rs.directUrl) || !emittedCanonKeys.add(canon)) continue

            val parts = ArrayList<String>()
            parts.add("HiCine")
            parts.add(rs.group.quality)
            parts.add(rs.serverLabel)
            if (rs.group.langLabel.isNotBlank()) parts.add(rs.group.langLabel)
            if (rs.fileSize.isNotBlank()) parts.add(rs.fileSize)
            val displayName = parts.joinToString(" • ")

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = displayName,
                    url = rs.directUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = ""
                    this.quality = qualityValue(rs.group.quality)
                    this.headers = mapOf("User-Agent" to ua)
                }
            )
            ClipboardLogger.logAndCopy("Live (${rs.serverLabel})", "${rs.group.quality} -> ${rs.directUrl.take(120)}")
            emitted++
        }
        return emitted
    }

    // Legacy fallback cho workers.dev nếu hicine.help không có tựa phim
    private data class LegacyTarget(
        val workerUrl: String,
        val quality: String,
        val size: String,
        val lang: String
    )

    private suspend fun resolveLegacyWorkers(
        targets: List<LegacyTarget>,
        emittedUrls: MutableSet<String>,
        emittedCanonKeys: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        if (targets.isEmpty()) return 0
        val pref = listOf("fsl", "server1", "fsl2", "ten", "pixel")
        val labels = mapOf(
            "fsl" to "FSL",
            "fsl2" to "FSL v2",
            "ten" to "10Gbps",
            "server1" to "Server 1",
            "pixel" to "PixelDrain"
        )

        val candidates = targets.take(4).amap { t ->
            val qi = t.workerUrl.indexOf('?')
            if (qi < 0) return@amap emptyList<Triple<LegacyTarget, String, String>>()
            val base = t.workerUrl.substring(0, qi).trimEnd('/')
            val vcloud = extractQueryParam(t.workerUrl, "vcloud") ?: return@amap emptyList()
            val apiUrl = "$base/api/links?vcloud=${URLEncoder.encode(vcloud, "UTF-8")}"
            val j = httpGetJson(apiUrl) ?: return@amap emptyList()
            val tokens = j.optJSONObject("tokens") ?: return@amap emptyList()
            if (tokens.length() == 0) {
                ClipboardLogger.logAndCopy("Legacy Dead", "Worker trả tokens rỗng: $vcloud")
                return@amap emptyList()
            }
            val fileSize = j.optString("size", "").takeIf { it.isNotBlank() && it != "null" } ?: t.size
            val keys = tokens.keys().asSequence().toList()
                .sortedBy { k -> pref.indexOf(k).let { if (it < 0) 99 else it } }

            val out = ArrayList<Triple<LegacyTarget, String, String>>()
            for (k in keys) {
                if (k == "gofile") continue
                val tk = tokens.optJSONObject(k) ?: continue
                val ts = tk.optString("ts", "")
                val sig = tk.optString("sig", "")
                if (ts.isBlank() || sig.isBlank()) continue
                val goUrl = "$base/go?type=${URLEncoder.encode(k, "UTF-8")}" +
                    "&vcloud=${URLEncoder.encode(vcloud, "UTF-8")}" +
                    "&ts=${URLEncoder.encode(ts, "UTF-8")}" +
                    "&sig=${URLEncoder.encode(sig, "UTF-8")}"
                var finalUrl = resolveRedirectLocation(goUrl, "$base/") ?: goUrl
                if (k == "pixel" || finalUrl.contains("pixeldrain.", true)) {
                    finalUrl = convertPixelDrainDirect(finalUrl)
                }
                out.add(Triple(t.copy(size = fileSize), labels[k] ?: k.uppercase(), finalUrl))
            }
            out
        }.flatten()

        var emitted = 0
        for ((t, srvLabel, finalUrl) in candidates) {
            val canon = canonicalCdnDedupeKey(finalUrl)
            if (!emittedUrls.add(finalUrl) || !emittedCanonKeys.add(canon)) continue
            val parts = listOfNotNull(
                "HiCine",
                t.quality.ifBlank { "HD" },
                srvLabel,
                t.lang.takeIf { it.isNotBlank() },
                t.size.takeIf { it.isNotBlank() }
            )
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = parts.joinToString(" • "),
                    url = finalUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = ""
                    this.quality = qualityValue(t.quality)
                    this.headers = mapOf("User-Agent" to ua)
                }
            )
            emitted++
        }
        return emitted
    }

    // =========================================================================
    // loadLinks Entry Point
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val startMs = SystemClock.elapsedRealtime()
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("Start", "HiCine loadLinks: $data (casting=$isCasting)")

        val ref = parseHiCineRef(data) ?: run {
            ClipboardLogger.logAndCopy("Error", "Dữ liệu không hợp lệ: $data")
            return false
        }

        var helpId = ref.helpId
        var isTv = ref.kind != "movie"
        var titleHint = ref.titleHint
        var yearHint: Int? = null
        var imdbHint = ref.imdbHint
        val legacyTargets = ArrayList<LegacyTarget>()

        // Nếu đang là link cũ (api.hicine.sbs hoặc bs/api/... bị cắt chuỗi), nạp metadata & sửa URL
        if (!ref.isHelpV2 && ref.legacyUrl.isNotBlank()) {
            val det = httpGetJson(ref.legacyUrl, mapOf("Referer" to "https://www.hicine.sbs/"))
            if (det != null) {
                titleHint = cleanTitle(det.optString("title", "")).ifBlank { titleHint }
                yearHint = extractYear(det.optString("title"), det.optString("date"))
                isTv = ref.season > 0 || ref.episode > 0 ||
                    ref.legacyUrl.contains("series", true) || ref.legacyUrl.contains("anime", true)

                if (isTv && ref.season > 0 && ref.episode > 0) {
                    val sText = det.optString("season_${ref.season}", "")
                    val sLang = extractLangLabel(sText.lineSequence().firstOrNull())
                    for (line in sText.split(Regex("""\r?\n"""))) {
                        val em = Regex("""episode\s*(\d+)\s*[:\-]?\s*(.*)""", RegexOption.IGNORE_CASE).find(line) ?: continue
                        if (em.groupValues[1].toIntOrNull() != ref.episode) continue
                        val rest = em.groupValues[2]
                        for (um in Regex("""https?://[^\s,]+""").findAll(rest)) {
                            val seg = rest.substring(um.range.first, (um.range.last + 40).coerceAtMost(rest.length))
                            legacyTargets.add(
                                LegacyTarget(
                                    workerUrl = um.value,
                                    quality = extractQualityLabel(seg).ifBlank { "HD" },
                                    size = extractSizeLabel(seg),
                                    lang = sLang
                                )
                            )
                        }
                    }
                } else {
                    for (line in det.optString("links", "").split(Regex("""\r?\n"""))) {
                        val um = Regex("""https?://[^\s,]+""").find(line) ?: continue
                        legacyTargets.add(
                            LegacyTarget(
                                workerUrl = um.value,
                                quality = extractQualityLabel(line).ifBlank { "HD" },
                                size = extractSizeLabel(line),
                                lang = extractLangLabel(line)
                            )
                        )
                    }
                }
            }
        } else if (helpId.isNotBlank()) {
            val det = titleCache[helpId]
                ?: httpGetJson("$HICINE_HELP_ORIGIN/hapi/t?c=${URLEncoder.encode(helpId, "UTF-8")}")
                    ?.also { titleCache[helpId] = it }
            if (det != null) {
                titleHint = cleanTitle(det.optString("title", "").ifBlank { det.optString("full", "") }).ifBlank { titleHint }
                yearHint = det.optInt("year", 0).takeIf { it > 1900 } ?: extractYear(det.optString("full", ""))
                imdbHint = det.optString("imdb", "").trim().takeIf { it.startsWith("tt") } ?: imdbHint
                isTv = det.optString("kind", "movie").equals("series", ignoreCase = true) ||
                    (ref.season > 0 && ref.episode > 0)
            }
        }

        // Nếu chưa có helpId (bookmark/dữ liệu cũ từ api.hicine.sbs), tự tìm ID tương ứng trên hicine.help
        if (helpId.isBlank() && titleHint.isNotBlank()) {
            helpId = findBestHelpIdBySearch(titleHint, yearHint, isTv).orEmpty()
            if (helpId.isNotBlank()) {
                ClipboardLogger.logAndCopy("Bridge", "Chuyển từ legacy API sang hicine.help ID=$helpId ($titleHint)")
            }
        }

        // TMDB Match + Subtitles
        val tmdbMatch = resolveTmdbAndImdb(titleHint, yearHint, imdbHint, isTv)
        if (tmdbMatch != null) {
            ClipboardLogger.logAndCopy(
                "TMDB",
                "[${SystemClock.elapsedRealtime() - startMs}ms] TMDB match: '${tmdbMatch.title}' -> ${tmdbMatch.tmdbId} IMDb=${tmdbMatch.imdbId}"
            )
        }

        val subCount = fetchSubtitles(
            match = tmdbMatch,
            titleHint = titleHint,
            yearHint = yearHint,
            isTv = isTv,
            season = ref.season,
            episode = ref.episode,
            subtitleCallback = subtitleCallback
        )
        ClipboardLogger.logAndCopy(
            "Subtitles",
            "[${SystemClock.elapsedRealtime() - startMs}ms] Đã nạp $subCount phụ đề OpenSubtitles/SubDL (IMDb=${tmdbMatch?.imdbId ?: imdbHint}, TMDB=${tmdbMatch?.tmdbId ?: 0})"
        )

        val emittedUrls = HashSet<String>()
        val emittedCanonKeys = HashSet<String>()
        var emitted = 0

        if (helpId.isNotBlank()) {
            emitted += resolveViaHelpApi(
                helpId = helpId,
                isTv = isTv,
                season = ref.season,
                episode = ref.episode,
                emittedUrls = emittedUrls,
                emittedCanonKeys = emittedCanonKeys,
                callback = callback
            )
        }

        if (emitted == 0 && legacyTargets.isNotEmpty()) {
            ClipboardLogger.logAndCopy("Fallback", "Thử legacy worker (${legacyTargets.size} targets)")
            emitted += resolveLegacyWorkers(
                targets = legacyTargets,
                emittedUrls = emittedUrls,
                emittedCanonKeys = emittedCanonKeys,
                callback = callback
            )
        }

        val elapsed = SystemClock.elapsedRealtime() - startMs
        ClipboardLogger.logAndCopy(
            if (emitted > 0) "Done" else "Failed",
            "[${elapsed}ms] Đã nạp $emitted luồng phát & $subCount phụ đề từ HiCine."
        )
        return emitted > 0
    }
}
