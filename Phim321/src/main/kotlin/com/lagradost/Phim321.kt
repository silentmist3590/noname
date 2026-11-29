package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val DEBUG = true

@CloudstreamPlugin
class Phim321Plugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Phim321Provider())
    }
}

/**
 * 321Phim v2.3
 * - Bypass proxy piracya.workers.dev: trích xuất inner URL và truy cập trực tiếp CDN
 * - 3 tầng vượt hotlink protection: Native UA → HLS Accept → Browser fingerprint
 * - Phụ đề: playlist + OpenSubtitles (REST + Stremio) + SubDL
 */
class Phim321Provider : MainAPI() {
    override var mainUrl = "https://321movies.xyz"
    override var name = "321Phim"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val img = "https://image.tmdb.org/t/p/"
    private val tmdbToken = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJiYmYxODFkOTRiMzk2MTg1ZDBhYmQ5NzA5M2ZkNDhlMCIsIm5iZiI6MTY5MjUzNzk2MS45MTgwMDAyLCJzdWIiOiI2NGUyMTQ2OTM3MTA5NzAxMWM1NDk3YjgiLCJzY29wZXMiOlsiYXBpX3JlYWQiXSwidmVyc2lvbiI6MX0.t4GsujVl9LceOrnPmx-WDdncTSAx60QBLAoaiuTCvXI"
    private val playerKey = "j7wYkYhVgQn5x2L6k2M8hVQfD4zN3bP1aR7uT0cXyE6dZX4sWAd87JKMN8HHGG654GVCFRLMNBOPUY7LK"
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private val preferred = listOf(
        "rivestream", "streamaggregator", "peestream", "movy", "pstream",
        "frame", "bcine", "cinesrc", "vidgod"
    )
    private val maxStreams = 20

    private val subDLAPIKey = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"

    override val mainPage = mainPageOf(
        "/trending/movie/day" to "Phim Lẻ Thịnh Hành Hôm Nay",
        "/movie/popular" to "Phim Lẻ Phổ Biến Nhất",
        "/tv/popular" to "Phim Bộ Phổ Biến",
        "/trending/tv/week" to "Phim Bộ Thịnh Hành Tuần",
        "/movie/top_rated" to "Phim Lẻ Đánh Giá Cao",
        "/tv/airing_today" to "Phim Bộ Đang Chiếu",
        "/movie/upcoming" to "Phim Chiếu Rạp Sắp Tới"
    )

    // =========================================================
    // TMDB
    // =========================================================
    private val tmdbHosts = listOf("https://api.tmdb.org/3", "https://api.themoviedb.org/3")
    private var tmdbPrefer = 0
    private val tmdbLog = StringBuilder()

    private suspend fun tmdbGet(path: String, langCode: String = "vi-VN"): JSONObject? {
        val sep = if (path.contains("?")) "&" else "?"
        val headers = mapOf("Authorization" to "Bearer $tmdbToken", "Accept" to "application/json")
        for (round in 0 until 2) {
            for (k in tmdbHosts.indices) {
                val hi = (tmdbPrefer + k) % tmdbHosts.size
                val url = "${tmdbHosts[hi]}$path${sep}language=$langCode"
                val r = runCatching { app.get(url, headers = headers, timeout = 15L) }
                val resp = r.getOrNull() ?: continue
                val body = runCatching { resp.text }.getOrDefault("")
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (obj != null && !obj.has("status_code")) {
                    tmdbPrefer = hi
                    return obj
                }
                if (obj != null && obj.optInt("status_code") == 34) return null
            }
            if (round == 0) Thread.sleep(300)
        }
        return null
    }

    private fun image(path: String?, size: String): String? {
        if (path.isNullOrBlank() || path == "null") return null
        return "https://wsrv.nl/?url=" + URLEncoder.encode(
            img + size + (if (path.startsWith("/")) path else "/$path"), "UTF-8"
        )
    }

    private fun yearOf(date: String?): Int? = date?.take(4)?.toIntOrNull()
    private fun JSONObject.str(key: String): String? =
        optString(key, "").takeIf { it.isNotBlank() && it != "null" }

    private fun itemType(o: JSONObject, forcedTv: Boolean?): TvType {
        val tv = forcedTv ?: (o.optString("media_type") == "tv" || o.has("first_air_date"))
        return if (tv) TvType.TvSeries else TvType.Movie
    }

    private fun toSearch(o: JSONObject, forcedTv: Boolean?): SearchResponse? {
        val id = o.optLong("id", 0L)
        if (id == 0L || o.optBoolean("adult", false)) return null
        if (o.optString("media_type") == "person") return null
        val type = itemType(o, forcedTv)
        val title = o.str("title") ?: o.str("name") ?: o.str("original_title")
            ?: o.str("original_name") ?: return null
        val poster = image(o.str("poster_path"), "w500") ?: image(o.str("backdrop_path"), "w780")
        val path = if (type == TvType.TvSeries) "tv" else "movie"
        val date = if (type == TvType.TvSeries) o.str("first_air_date") else o.str("release_date")
        return newMovieSearchResponse(title, "$mainUrl/$path/$id", type) {
            this.posterUrl = poster
            this.year = yearOf(date)
        }
    }

    private fun parseList(arr: JSONArray?, forcedTv: Boolean?): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        if (arr == null) return out
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            toSearch(o, forcedTv)?.let { out.add(it) }
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data
        var res = tmdbGet("$path?page=$page", "vi-VN")
        if (res == null || (res.optJSONArray("results")?.length() ?: 0) == 0) {
            res = tmdbGet("$path?page=$page", "en-US")
        }
        val forcedTv = path.startsWith("/tv") || path.contains("/tv/")
        val items = parseList(res?.optJSONArray("results"), forcedTv)
        if (items.isEmpty() && DEBUG) {
            copyLog("321Phim getMainPage $path page=$page\n$tmdbLog")
            tmdbLog.setLength(0)
        }
        val total = res?.optInt("total_pages", 1) ?: 1
        return newHomePageResponse(request.name, items, hasNext = page < total && page < 20)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return emptyList()
        val res = tmdbGet("/search/multi?query=$q&include_adult=false&page=1", "vi-VN")
            ?: tmdbGet("/search/multi?query=$q&include_adult=false&page=1", "en-US")
            ?: tmdbGet("/search/movie?query=$q&include_adult=false&page=1", "vi-VN")
        return parseList(res?.optJSONArray("results"), null)
    }

    private data class Ref(val tv: Boolean, val id: String, val season: Int?, val episode: Int?)

    private fun refOf(url: String): Ref? {
        val m = Regex(
            "/(movie|tv|series)/(\\d+)(?:/(?:season/)?(\\d+))?(?:/(?:episode/)?(\\d+))?",
            RegexOption.IGNORE_CASE
        ).find(url) ?: return null
        val kind = m.groupValues[1].lowercase()
        return Ref(
            tv = kind != "movie",
            id = m.groupValues[2],
            season = m.groupValues[3].toIntOrNull(),
            episode = m.groupValues[4].toIntOrNull()
        )
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = refOf(url) ?: return null
        val path = if (ref.tv) "/tv/${ref.id}?append_to_response=credits"
                   else "/movie/${ref.id}?append_to_response=credits"
        var d = tmdbGet(path, "vi-VN")
        if (d == null || d.optLong("id", 0L) == 0L) {
            d = tmdbGet(path, "en-US") ?: return null
        }
        if (d.optLong("id", 0L) == 0L) return null
        val title = d.str("title") ?: d.str("name") ?: d.str("original_title") ?: return null
        val kind = if (ref.tv) "tv" else "movie"
        val pageUrl = "$mainUrl/$kind/${d.optLong("id")}"
        val poster = image(d.str("poster_path"), "w500") ?: image(d.str("backdrop_path"), "w780")
        val backdrop = image(d.str("backdrop_path") ?: d.str("poster_path"), "w1280")
        val year = yearOf(if (ref.tv) d.str("first_air_date") else d.str("release_date"))
        val tags = mutableListOf<String>()
        d.optJSONArray("genres")?.let { g ->
            for (i in 0 until g.length()) g.optJSONObject(i)?.str("name")?.let { tags.add(it) }
        }
        val cast = mutableListOf<String>()
        d.optJSONObject("credits")?.optJSONArray("cast")?.let { c ->
            for (i in 0 until minOf(c.length(), 12)) c.optJSONObject(i)?.str("name")?.let { cast.add(it) }
        }
        val plot = listOfNotNull(
            d.str("overview"),
            cast.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { "Diễn viên: $it" }
        ).joinToString("\n\n").takeIf { it.isNotBlank() }
        val runtime = d.optInt("runtime", 0).takeIf { it > 0 }
            ?: d.optJSONArray("episode_run_time")?.optInt(0, 0)?.takeIf { it > 0 }

        if (!ref.tv) {
            return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = runtime
            }
        }

        val episodes = mutableListOf<Episode>()
        val seasons = d.optJSONArray("seasons")
        if (seasons != null) {
            var fetched = 0
            for (i in 0 until seasons.length()) {
                val s = seasons.optJSONObject(i) ?: continue
                val sn = s.optInt("season_number", 0)
                if (sn <= 0) continue
                if (ref.season != null && sn != ref.season) continue
                if (++fetched > 40) break
                val sd = tmdbGet("/tv/${ref.id}/season/$sn", "vi-VN")
                    ?: tmdbGet("/tv/${ref.id}/season/$sn", "en-US") ?: continue
                val eps = sd.optJSONArray("episodes") ?: continue
                for (j in 0 until eps.length()) {
                    val e = eps.optJSONObject(j) ?: continue
                    val en = e.optInt("episode_number", 0)
                    if (en <= 0) continue
                    episodes.add(
                        newEpisode("$pageUrl/$sn/$en") {
                            this.name = e.str("name") ?: "Tập $en"
                            this.season = sn
                            this.episode = en
                            this.description = e.str("overview")
                            this.posterUrl = image(e.str("still_path"), "w300")
                                ?: image(d.str("poster_path"), "w300")
                        }
                    )
                }
            }
        }
        if (episodes.isEmpty()) return null
        return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.tags = tags
            this.duration = runtime
        }
    }

    // =========================================================
    // Load Links — Direct CDN access
    // =========================================================
    private fun decodeFile(file: String?): String {
        if (file.isNullOrBlank()) return ""
        if (!file.startsWith("enc:")) return file
        return runCatching {
            var b64 = file.substring(4).replace('-', '+').replace('_', '/')
            while (b64.length % 4 != 0) b64 += "="
            val raw = Base64.decode(b64, Base64.DEFAULT)
            if (raw.size < 9) return@runCatching ""
            val key = playerKey.toByteArray(Charsets.ISO_8859_1)
            val out = StringBuilder(raw.size)
            for (i in 8 until raw.size) {
                val salt = raw[(i - 8) % 8].toInt() and 0xFF
                val k = key[(i - 8 + salt) % key.size].toInt() and 0xFF
                out.append(((raw[i].toInt() and 0xFF) xor k).toChar())
            }
            val s = out.toString()
            if (s.startsWith("http://") || s.startsWith("https://")) s else ""
        }.getOrDefault("")
    }

    private fun siteHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> =
        mapOf("User-Agent" to ua, "Referer" to "$mainUrl/", "Origin" to mainUrl) + extra

    private fun mergeHeaders(vararg maps: Map<String, String>?): Map<String, String> {
        val out = mutableMapOf<String, String>()
        maps.filterNotNull().forEach { out.putAll(it) }
        if (out["Referer"].isNullOrBlank()) out["Referer"] = "$mainUrl/"
        if (out["Origin"].isNullOrBlank()) out["Origin"] = mainUrl
        if (out["User-Agent"].isNullOrBlank()) out["User-Agent"] = ua
        return out
    }

    private data class Cand(
        val url: String,
        val family: String,
        val label: String,
        val declared: String,
        val rank: Int
    )

    private data class Verdict(
        val state: String,
        val m3u8: Boolean,
        val headers: Map<String, String>? = null,
        val note: String = "",
        val url: String? = null
    )

    private fun blockingGet(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>
    ): Pair<Int, String> {
        val rb = Request.Builder().url(url)
        headers.forEach { (k, v) -> rb.header(k, v) }
        return runCatching {
            client.newCall(rb.build()).execute().use { r -> r.code to (r.body?.string() ?: "") }
        }.getOrElse { 0 to (it.message ?: "") }
    }

    private fun playerPlaylist(ref: Ref, log: StringBuilder): JSONObject? {
        var q = "type=${if (ref.tv) "tv" else "movie"}&id=${ref.id}"
        if (ref.tv) q += "&season=${ref.season ?: 1}&episode=${ref.episode ?: 1}"
        val url = "$mainUrl/api/player/vixsrc-playlist?$q"
        val client = app.baseClient.newBuilder()
            .callTimeout(25, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
        val h = siteHeaders(mapOf("Accept" to "application/json"))
        for (i in 0 until 4) {
            val (code, body) = blockingGet(client, url, h)
            log.append("player #").append(i + 1).append(": HTTP ").append(code)
                .append(" len=").append(body.length).append('\n')
            if (code == 200) {
                val j = runCatching { JSONObject(body) }.getOrNull()
                if (j != null && (j.optJSONArray("playlist")?.length() ?: 0) > 0) return j
            }
            if (code == 404) return null
            if (i < 3) Thread.sleep(1500)
        }
        return null
    }

    private fun getBytes(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        range: String?,
        limit: Long
    ): Pair<Int, String> {
        return try {
            val rb = Request.Builder().url(url)
            headers.forEach { (k, v) -> rb.header(k, v) }
            rb.header("Accept", headers["Accept"] ?: "*/*")
            if (range != null) rb.header("Range", range)
            client.newCall(rb.build()).execute().use { r ->
                val body = runCatching { r.peekBody(limit).string() }.getOrDefault("")
                if (r.code == 200 || r.code == 206) r.code to body
                else r.code to body.take(300).replace('\n', ' ')
            }
        } catch (e: UnknownHostException) {
            -1 to "dns"
        } catch (e: Exception) {
            0 to (e.message ?: e.javaClass.simpleName)
        }
    }

    private fun chain(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>
    ): Verdict {
        val (c1, b1) = getBytes(client, url, headers, null, 400_000)
        if (c1 == -1) return Verdict("dead", false, note = "DNS")
        if (c1 != 200 && c1 != 206) {
            val st = if (c1 == 401 || c1 == 403 || c1 == 429 || c1 == 0) "unknown" else "dead"
            return Verdict(st, false, note = "HTTP $c1 ${b1.take(280)}")
        }
        val head = b1.replace("\uFEFF", "").trimStart()
        if (!head.startsWith("#EXTM3U")) {
            if (Regex("^<(!doctype|html|\\?xml)", RegexOption.IGNORE_CASE).containsMatchIn(head)) {
                return Verdict("unknown", false, note = "HTTP $c1 HTML: ${b1.take(280)}")
            }
            return Verdict("unknown", false, note = "invalid playlist: ${b1.take(100)}")
        }
        return Verdict("ok", true, headers = headers, note = "playlist OK")
    }

    private fun embeddedHeaders(url: String): Map<String, String>? = runCatching {
        val raw = Regex("[?&]headers=([^&]+)").find(url)?.groupValues?.get(1)
            ?: return@runCatching null
        val decoded = java.net.URLDecoder.decode(raw, "UTF-8")
        val j = JSONObject(decoded)
        val m = HashMap<String, String>()
        m["User-Agent"] = ua
        m["Referer"] = j.optString("Referer", "").ifBlank { "$mainUrl/" }
        m["Origin"] = j.optString("Origin", "").ifBlank { mainUrl }
        m
    }.getOrNull()

    private fun innerUrl(url: String): String? = runCatching {
        val raw = Regex("[?&]url=([^&]+)").find(url)?.groupValues?.get(1)
            ?: return@runCatching null
        java.net.URLDecoder.decode(raw, "UTF-8").takeIf { it.startsWith("http") }
    }.getOrNull()

    private fun cleanProxyUrl(url: String): String? = runCatching {
        val m = Regex("([?&]headers=)([^&]+)").find(url) ?: return@runCatching null
        val j = JSONObject(java.net.URLDecoder.decode(m.groupValues[2], "UTF-8"))
        val bad = Regex(
            "^(x-forwarded-.*|x-real-ip|x-client-ip|x-originating-ip|cf-connecting-ip|true-client-ip|cf-ipcountry|x-country)$",
            RegexOption.IGNORE_CASE
        )
        var changed = false
        for (k in j.keys().asSequence().toList()) {
            if (bad.matches(k)) { j.remove(k); changed = true }
        }
        if (!changed) return@runCatching null
        url.replaceRange(m.range, m.groupValues[1] + URLEncoder.encode(j.toString(), "UTF-8"))
    }.getOrNull()

    private fun isProxy(url: String): Boolean =
        url.contains(".workers.dev/") ||
            url.contains("piracya.workers.dev") ||
            url.contains("/m3u8-proxy/")

    /**
     * Danh sách Referer/Origin tiềm năng cho các CDN piracy phổ biến.
     * Bao gồm self-referer (URL của chính CDN), Google, và các embed domain.
     */
    private fun possibleReferers(targetDomain: String, targetOrigin: String): List<Pair<String, String>> =
        listOf(
            "" to "",                                          // Không referer
            targetDomain to targetOrigin,                      // Self-referer
            "https://www.google.com/" to "https://www.google.com",
            "$mainUrl/" to mainUrl,
            "https://bcine.ru/" to "https://bcine.ru",
            "https://cine.su/" to "https://cine.su",
            "https://cinesrc.to/" to "https://cinesrc.to",
            "https://player.cinesrc.to/" to "https://player.cinesrc.to",
            "https://fluxplayer.xyz/" to "https://fluxplayer.xyz",
            "https://vidlink.pro/" to "https://vidlink.pro",
            "https://vidsrc.to/" to "https://vidsrc.to",
            "https://embed.su/" to "https://embed.su"
        )

    private fun browserHeaders(referer: String?, origin: String?): Map<String, String> {
        val h = mutableMapOf(
            "User-Agent" to ua,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
            "Sec-Ch-Ua" to "\"Chromium\";v=\"134\", \"Not:A-Brand\";v=\"24\", \"Google Chrome\";v=\"134\"",
            "Sec-Ch-Ua-Mobile" to "?0",
            "Sec-Ch-Ua-Platform" to "\"Windows\""
        )
        if (referer != null && referer.isNotBlank()) h["Referer"] = referer
        if (origin != null && origin.isNotBlank()) h["Origin"] = origin
        return h
    }

    /**
     * Probe 1 URL: ưu tiên truy cập trực tiếp CDN (bypass proxy),
     * thử 3 tầng: Native UA → HLS Accept → Browser fingerprint.
     */
    private fun probeOne(
        client: OkHttpClient,
        url: String,
        setA: Map<String, String>,
        setB: Map<String, String>,
        extra: List<Map<String, String>>
    ): Verdict {
        val notes = StringBuilder()
        var first: Verdict? = null

        fun attempt(
            tag: String,
            target: String,
            hs: Map<String, String>,
            replaceUrl: Boolean
        ): Verdict? {
            var v = chain(client, target, hs)
            // Retry 1 lần nếu lỗi mạng (code 0) không phải do block
            if (v.state == "unknown" && v.note.startsWith("HTTP 0") && !v.note.contains("forbidden")) {
                v = chain(client, target, hs)
            }
            if (v.state == "ok") {
                return v.copy(
                    note = v.note + " (" + tag + ")",
                    url = if (replaceUrl) target else null
                )
            }
            if (first == null) first = v
            notes.append(" | ").append(tag).append(": ").append(v.note.take(100))
            return null
        }

        val inner = innerUrl(url)
        val useInner = inner != null
        val target = inner ?: url

        // Lấy domain của CDN đích (để dùng self-referer)
        val targetDomain = runCatching {
            URI(target).let { "${it.scheme}://${it.host}/" }
        }.getOrDefault("")
        val targetOrigin = runCatching {
            URI(target).let { "${it.scheme}://${it.host}" }
        }.getOrDefault("")

        // ───── TẦNG 1: Native Player UA (thường được whitelist) ─────
        val nativeUAs = listOf(
            "AppleCoreMedia/1.0.0.15E148 (iPhone; U; CPU OS 11_3 like Mac OS X; en_us)",
            "Lavf/58.12.100",
            "VLC/3.0.16 LibVLC/3.0.16",
            "ExoPlayerLib/2.18.1",
            "stagefright/1.2 (Linux;Android 11)"
        )
        for (nua in nativeUAs) {
            attempt(
                "native(${nua.substringBefore("/")})",
                target,
                mapOf("User-Agent" to nua, "Accept" to "*/*"),
                useInner
            )?.let { return it }
        }

        // ───── TẦNG 2: HLS Accept + 12 Referer ─────
        val hlsAccept = "application/vnd.apple.mpegurl, application/x-mpegURL, */*"
        for ((ref, org) in possibleReferers(targetDomain, targetOrigin)) {
            val h = mutableMapOf(
                "User-Agent" to ua,
                "Accept" to hlsAccept,
                "Accept-Language" to "en-US,en;q=0.9"
            )
            if (ref.isNotBlank()) h["Referer"] = ref
            if (org.isNotBlank()) h["Origin"] = org
            val tag = "hls(" + ref.ifBlank { "no-ref" }.take(25) + ")"
            attempt(tag, target, h, useInner)?.let { return it }
        }

        // ───── TẦNG 3: Full browser fingerprint ─────
        val topReferers = possibleReferers(targetDomain, targetOrigin).take(5)
        for ((ref, org) in topReferers) {
            val h = browserHeaders(ref.ifBlank { null }, org.ifBlank { null })
            attempt("browser(" + ref.ifBlank { "no-ref" }.take(20) + ")", target, h, useInner)?.let { return it }
        }

        // ───── TẦNG 4: Proxy URL fallback (nếu có) ─────
        if (inner != null) {
            embeddedHeaders(url)?.let { emb ->
                attempt("emb", url, emb, false)?.let { return it }
            }
            attempt("proxy-site", url, setA, false)?.let { return it }
            cleanProxyUrl(url)?.let { cu ->
                attempt("proxy-clean", cu, setA, true)?.let { return it }
            }
        }

        // ───── TẦNG 5: Minimal fallback ─────
        attempt("min-target", target, mapOf("User-Agent" to ua), useInner)?.let { return it }
        attempt("trống", url, setB, false)?.let { return it }

        val f = first ?: return Verdict("unknown", false, note = "no verdict")
        return f.copy(note = notes.toString().drop(3).ifBlank { f.note })
    }

    private fun probeAll(
        cands: List<Cand>,
        setA: Map<String, String>,
        setB: Map<String, String>,
        extra: List<Map<String, String>>
    ): List<Verdict> {
        if (cands.isEmpty()) return emptyList()
        val client = app.baseClient.newBuilder()
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val pool = Executors.newFixedThreadPool(minOf(cands.size, 8))
        return try {
            val fs = cands.map { c ->
                pool.submit(Callable { probeOne(client, c.url, setA, setB, extra) })
            }
            fs.map { f ->
                runCatching { f.get(90, TimeUnit.SECONDS) }
                    .getOrDefault(Verdict("unknown", false, note = "quá thời gian"))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun heightOf(label: String): Int = when {
        Regex("4k|2160", RegexOption.IGNORE_CASE).containsMatchIn(label) -> 2160
        else -> Regex("(1080|720|480|360)").find(label)?.value?.toIntOrNull() ?: 0
    }

    private fun qualityValue(h: Int): Int = when (h) {
        2160 -> Qualities.P2160.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val log = StringBuilder("321Phim loadLinks (v2.3 direct mode)\ndata=$data\n")
        var found = false
        var verified = 0
        try {
            val ref = refOf(data)
            if (ref == null) {
                log.append("URL không nhận ra\n")
                return false
            }

            val payload = playerPlaylist(ref, log)

            val tracks = payload?.optJSONArray("tracks")
            if (tracks != null) {
                for (ti in 0 until tracks.length()) {
                    val t = tracks.optJSONObject(ti) ?: continue
                    val file = t.optString("file", "")
                    val label = t.optString("label", "Phụ đề")
                    if (file.startsWith("http")) subtitleCallback(SubtitleFile(label, file))
                }
            }

            val tmdbId = ref.id
            runCatching { fetchSubtitlesFromOpenSubtitles(tmdbId, subtitleCallback) }
            runCatching { fetchSubtitlesFromSubDL(tmdbId, subtitleCallback) }

            val seen = HashSet<String>()
            val cands = mutableListOf<Cand>()
            var encoded = 0
            val groups = payload?.optJSONArray("playlist") ?: JSONArray()
            for (gi in 0 until groups.length()) {
                val srcs = groups.optJSONObject(gi)?.optJSONArray("sources") ?: continue
                for (si in 0 until srcs.length()) {
                    val s = srcs.optJSONObject(si) ?: continue
                    val file = s.optString("file", "")
                    if (file.startsWith("enc:")) encoded++
                    val real = decodeFile(file)
                    if (!real.startsWith("http") || !seen.add(real)) continue
                    val fam = s.optString("provider", "other").removePrefix("sourcepack-")
                    cands.add(
                        Cand(
                            url = real,
                            family = fam,
                            label = s.optString("label", ""),
                            declared = s.optString("type", ""),
                            rank = preferred.indexOf(fam).let { if (it < 0) 50 else it }
                        )
                    )
                }
            }
            log.append("nguồn giải mã được: ${cands.size} (enc: $encoded)\n")

            if (cands.isNotEmpty()) {
                val headers = siteHeaders()
                val extra = cands.mapNotNull { embeddedHeaders(it.url) }.distinctBy { it["Referer"] }
                val verdicts = probeAll(cands, headers, mapOf("User-Agent" to ua), extra)

                val ok = mutableListOf<Pair<Cand, Verdict>>()
                val unknown = mutableListOf<Pair<Cand, Verdict>>()

                cands.forEachIndexed { i, c ->
                    val v = verdicts[i]
                    log.append("  [").append(v.state).append("] ")
                        .append(c.family).append(" | ").append(c.label).append('\n')
                        .append("     url=").append((v.url ?: c.url).take(180)).append('\n')
                        .append("     log=").append(v.note.take(280)).append('\n')
                    if (v.state == "ok") ok.add(c to v)
                    else if (v.state == "unknown") unknown.add(c to v)
                }

                val order = Comparator<Pair<Cand, Verdict>> { a, b ->
                    val ha = heightOf(a.first.label).let { if (it == 0) 500 else it }
                    val hb = heightOf(b.first.label).let { if (it == 0) 500 else it }
                    if (ha != hb) hb.compareTo(ha) else a.first.rank.compareTo(b.first.rank)
                }

                verified = ok.size
                ok.sortWith(order)
                unknown.sortWith(order)

                val picked = ok.map { it to false } +
                    (if (ok.isEmpty()) unknown.take(4).map { it to true } else emptyList())

                val names = HashMap<String, Int>()
                for ((pair, unverified) in picked) {
                    if (names.values.sum() >= maxStreams) break
                    val (c, v) = pair
                    val fam = c.family.replaceFirstChar { it.uppercase() }
                    val label = c.label
                        .replace(Regex("\\bauto\\b", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("\\s*\\|\\s*"), " · ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .ifBlank { fam }
                    var disp = label + if (unverified) " (có thể không phát)" else ""
                    val n = (names[disp] ?: 0) + 1
                    names[disp] = n
                    if (n > 1) disp += " #$n"

                    val isM3u8 = if (v.state == "ok") v.m3u8
                                 else c.declared.equals("hls", true)

                    val finalHeaders = mergeHeaders(
                        headers,
                        v.headers,
                        embeddedHeaders(c.url)
                    )

                    callback(
                        newExtractorLink(
                            name,
                            disp,
                            v.url ?: c.url,
                            if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = finalHeaders["Referer"] ?: "$mainUrl/"
                            this.quality = if (unverified) 100
                            else heightOf(c.label).let {
                                if (it > 0) qualityValue(it) else Qualities.P720.value
                            }
                            this.headers = finalHeaders
                        }
                    )
                    found = true
                }
            }

            if (!found) log.append("NO_STREAMS: Không lấy được nguồn phát\n")
            return found
        } catch (e: Exception) {
            log.append("EXCEPTION: ").append(e.javaClass.simpleName)
                .append(": ").append(e.message).append('\n')
            return found
        } finally {
            if (DEBUG && (!found || verified == 0)) copyLog(log.toString())
        }
    }

    // =========================================================
    // Phụ đề
    // =========================================================
    private fun appendSubExtFragment(url: String, hint: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") ||
            lower.contains(".ass") || lower.contains(".ssa")) return url
        val ext = when (hint.lowercase()) {
            "vtt", "webvtt" -> "vtt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            else -> "srt"
        }
        return "$url#file.$ext"
    }

    private suspend fun fetchSubtitlesFromOpenSubtitles(
        tmdbId: String,
        callback: (SubtitleFile) -> Unit
    ) {
        val imdbId = runCatching {
            val details = tmdbGet("/movie/$tmdbId/external_ids", "en-US")
                ?: tmdbGet("/tv/$tmdbId/external_ids", "en-US")
            details?.optString("imdb_id", "")
        }.getOrNull().orEmpty()
        if (imdbId.isBlank() || !imdbId.startsWith("tt")) return
        val cleanId = imdbId.removePrefix("tt").trimStart('0')
        if (cleanId.isBlank()) return

        val headers = mapOf(
            "User-Agent" to "trailers.to-UA",
            "X-User-Agent" to "trailers.to-UA"
        )
        for ((langCode, fallback) in listOf("vie" to "Tiếng Việt", "eng" to "English")) {
            runCatching {
                val url = "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$langCode"
                val text = app.get(url, headers = headers, timeout = 8L).text.trim()
                if (!text.startsWith("[")) return@runCatching
                val arr = JSONArray(text)
                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedBy {
                        if (it.optString("SubFormat", "").lowercase() in listOf("srt", "vtt")) 0 else 1
                    }
                for (item in items.take(4)) {
                    val raw = item.optString("SubDownloadLink", "").trim()
                    if (!raw.startsWith("http")) continue
                    val direct = raw
                        .replace("/filead/", "/subencoding-utf8/filead/")
                        .replace("/file/", "/subencoding-utf8/file/")
                        .removeSuffix(".gz")
                    val label = "${item.optString("LanguageName", fallback)} • OpenSubtitles"
                    callback(SubtitleFile(label, appendSubExtFragment(direct, item.optString("SubFormat", "srt"))))
                }
            }
        }

        runCatching {
            val url = "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            val text = app.get(url, headers = mapOf("User-Agent" to ua), timeout = 8L).text.trim()
            if (!text.startsWith("{")) return@runCatching
            val arr = JSONObject(text).optJSONArray("subtitles") ?: return@runCatching
            var vi = 0
            var en = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val subUrl = item.optString("url", "").trim()
                if (!subUrl.startsWith("http")) continue
                val lang = item.optString("lang", "").lowercase()
                when {
                    lang == "vie" || lang == "vi" -> {
                        if (vi >= 3) continue; vi++
                        callback(SubtitleFile("Tiếng Việt • OpenSub-V3", appendSubExtFragment(subUrl)))
                    }
                    lang == "eng" || lang == "en" -> {
                        if (en >= 3) continue; en++
                        callback(SubtitleFile("English • OpenSub-V3", appendSubExtFragment(subUrl)))
                    }
                }
            }
        }
    }

    private suspend fun fetchSubtitlesFromSubDL(
        tmdbId: String,
        callback: (SubtitleFile) -> Unit
    ) {
        if (subDLAPIKey.isBlank()) return
        val encodedKey = URLEncoder.encode(subDLAPIKey, "UTF-8")
        for (type in listOf("movie", "tv")) {
            runCatching {
                val url = "https://api.subdl.com/api/v1/subtitles" +
                    "?api_key=$encodedKey&tmdb_id=$tmdbId&type=$type&languages=VI,EN"
                val resp = app.get(
                    url,
                    headers = mapOf("User-Agent" to ua, "Accept" to "application/json"),
                    timeout = 10L
                )
                if (resp.code !in 200..299) return@runCatching
                val json = JSONObject(resp.text)
                if (!json.optBoolean("status", false)) return@runCatching
                val arr = json.optJSONArray("subtitles") ?: return@runCatching
                for (i in 0 until minOf(arr.length(), 10)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val lang = item.optString("language", "").lowercase()
                    val rawPath = item.optString("url", "").trim()
                    if (rawPath.isBlank()) continue
                    val zipUrl = when {
                        rawPath.startsWith("http", true) -> rawPath
                        rawPath.startsWith("/") -> "https://dl.subdl.com$rawPath"
                        else -> "https://dl.subdl.com/$rawPath"
                    }
                    val label = when {
                        lang.contains("vietnam") || lang == "vi" || lang == "vie" -> "Tiếng Việt • SubDL"
                        lang.contains("english") || lang == "en" || lang == "eng" -> "English • SubDL"
                        else -> continue
                    }
                    callback(SubtitleFile(label, zipUrl))
                }
            }
        }
    }

    private fun copyLog(text: String) {
        runCatching {
            val act = com.lagradost.cloudstream3.CommonActivity.activity ?: return
            act.runOnUiThread {
                runCatching {
                    val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("321Phim log", text.take(60000)))
                    android.widget.Toast.makeText(
                        act,
                        "Đã chép log 321Phim vào clipboard",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }
}
