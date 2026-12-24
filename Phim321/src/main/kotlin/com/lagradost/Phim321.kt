package com.lagradost

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import android.webkit.CookieManager
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val DEBUG = true
private const val PHIM321_PREFS = "Phim321SubtitleSettings"
private const val KEY_OPENSUB = "opensubtitles_api_key"
private const val KEY_TMDB = "tmdb_credential"
private const val KEY_SUBDL = "subdl_api_key"
private const val KEY_WYZIE = "wyzie_api_key"

@CloudstreamPlugin
class Phim321Plugin : Plugin() {
    override fun load(context: Context) {
        val appContext = context.applicationContext
        openSettings = { settingsContext -> showSubtitleSettings(settingsContext) }
        registerMainAPI(Phim321Provider(appContext))
    }

    private fun showSubtitleSettings(context: Context) {
        val prefs = context.getSharedPreferences(PHIM321_PREFS, Context.MODE_PRIVATE)
        val density = context.resources.displayMetrics.density
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (8 * density).toInt(),
                (16 * density).toInt(), (8 * density).toInt())
        }

        fun addKeyField(label: String, key: String): EditText {
            root.addView(TextView(context).apply {
                text = label
                textSize = 14f
                setPadding(0, (10 * density).toInt(), 0, (3 * density).toInt())
            })
            val field = EditText(context).apply {
                hint = "Dán API key tại đây"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
                setText(prefs.getString(key, "").orEmpty())
            }
            root.addView(field, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            return field
        }

        root.addView(TextView(context).apply {
            text = "Key được lưu cục bộ trên thiết bị, không ghi vào mã nguồn."
            textSize = 12f
        })
        val openSub = addKeyField("OpenSubtitles API key", KEY_OPENSUB)
        val subDl = addKeyField("SubDL API key", KEY_SUBDL)
        val wyzie = addKeyField("Wyzie Subs API key", KEY_WYZIE)
        val tmdb = addKeyField("TMDB API Key (v3) hoặc Read Access Token (v4)", KEY_TMDB)
        val scroll = ScrollView(context).apply { addView(root) }

        AlertDialog.Builder(context)
            .setTitle("Phụ đề — cấu hình API")
            .setView(scroll)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putString(KEY_OPENSUB, openSub.text.toString().trim())
                    .putString(KEY_SUBDL, subDl.text.toString().trim())
                    .putString(KEY_WYZIE, wyzie.text.toString().trim())
                    .putString(KEY_TMDB, tmdb.text.toString().trim())
                    .apply()
            }
            .setNeutralButton("Xóa key") { _, _ ->
                prefs.edit().remove(KEY_OPENSUB).remove(KEY_SUBDL).remove(KEY_WYZIE).remove(KEY_TMDB).apply()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}

/**
 * 321Phim v3.3 — Final multi-phase
 * Phase 1  : vixsrc-playlist chính + probe song song
 * Phase 1.5: thử player API khác của 321movies
 * Phase 2  : WebView cookie injection (best-effort)
 * Phase 3  : intercept player WebView (timeout 20s)
 * Phase 4a : free streaming APIs qua HTTP probe
 * Phase 4b : free streaming APIs qua WebView intercept (nếu 4a fail)
 */
class Phim321Provider(private val pluginContext: Context) : MainAPI() {
    override var mainUrl = "https://321movies.pro"
    override var name = "321Phim"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val img = "https://image.tmdb.org/t/p/"
    private val playerKey = "j7wYkYhVgQn5x2L6k2M8hVQfD4zN3bP1aR7uT0cXyE6dZX4sWAd87JKMN8HHGG654GVCFRLMNBOPUY7LK"
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private val preferred = listOf(
        "rivestream", "streamaggregator", "peestream", "movy", "pstream",
        "frame", "bcine", "cinesrc", "vidgod", "vidlink", "vidsrc", "2embed", "vidcloud", "upcloud"
    )
    private val maxStreams = 20

    private val altPlayerProviders = listOf(
        "vixsrc", "vidlink", "vidsrc", "2embed", "superembed",
        "videasy", "vidcloud", "upcloud", "wcofun", "streamtape"
    )

    override val mainPage = mainPageOf(
        "/trending/movie/day" to "Top 10 hôm nay",
        "/trending/movie/week" to "Phim thịnh hành tuần này",
        "/movie/popular" to "Phim phổ biến",
        "/movie/now_playing" to "Phim đang chiếu",
        "/movie/upcoming" to "Phim sắp chiếu",
        "/movie/top_rated" to "Phim đánh giá cao",
        "/tv/popular" to "TV Series phổ biến",
        "/discover/movie?with_genres=35" to "Phim hài",
        "/discover/movie?with_genres=28" to "Phim hành động",
        "/discover/movie?with_genres=10752" to "Phim chiến tranh",
        "/discover/movie?with_genres=36" to "Lịch sử / cổ trang"
    )

    private val diagnosticStages = StringBuilder()

    private fun recordStage(stage: String, detail: String) {
        synchronized(diagnosticStages) {
            if (diagnosticStages.length > 10000) {
                diagnosticStages.delete(0, diagnosticStages.length - 7000)
            }
            diagnosticStages.append("[").append(stage).append("] ")
                .append(detail).append('\n')
        }
    }

    private fun diagnosticSnapshot(): String =
        synchronized(diagnosticStages) { diagnosticStages.toString() }

    // ─────── TMDB ───────
    private val tmdbHosts = listOf("https://api.tmdb.org/3", "https://api.themoviedb.org/3")
    private var tmdbPrefer = 0

    private suspend fun tmdbGet(path: String, langCode: String = "vi-VN"): JSONObject? {
        val credential = subtitleSetting(KEY_TMDB)
        if (credential.isBlank()) {
            recordStage("TMDB", "credential missing; enter API key/token in Phim321 plugin settings")
            return null
        }

        // TMDB v4 Read Access Tokens are JWTs (three dot-separated segments).
        // TMDB v3 API keys are sent as the api_key query parameter, not as Bearer tokens.
        val isV4ReadToken = Regex("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$")
            .matches(credential)
        val headers = if (isV4ReadToken) {
            mapOf("Authorization" to "Bearer $credential", "Accept" to "application/json")
        } else {
            mapOf("Accept" to "application/json")
        }

        var requestPath = path
        var separator = if (requestPath.contains("?")) "&" else "?"
        if (!isV4ReadToken) {
            requestPath += separator + "api_key=" + URLEncoder.encode(credential, "UTF-8")
            separator = "&"
        }
        requestPath += separator + "language=" + URLEncoder.encode(langCode, "UTF-8")

        for (round in 0 until 2) {
            for (k in tmdbHosts.indices) {
                val hi = (tmdbPrefer + k) % tmdbHosts.size
                val url = "${tmdbHosts[hi]}$requestPath"
                val response = runCatching {
                    app.get(url, headers = headers, timeout = 15L)
                }.getOrNull()

                if (response == null) {
                    recordStage("TMDB", "host=${tmdbHosts[hi]}; route=${path.substringBefore('?')}; network request failed")
                    continue
                }

                val body = runCatching { response.text }.getOrDefault("")
                val json = runCatching { JSONObject(body) }.getOrNull()
                val apiStatus = json?.optInt("status_code", 0) ?: 0
                val apiMessage = json?.optString("status_message", "").orEmpty()
                    .replace(Regex("[\\r\\n]+"), " ")
                    .take(140)

                if (response.code in 200..299 && json != null && !json.has("status_code")) {
                    tmdbPrefer = hi
                    recordStage(
                        "TMDB",
                        "auth=${if (isV4ReadToken) "v4 bearer" else "v3 api_key"}; route=${path.substringBefore('?')}; HTTP=${response.code}; results=${json.optJSONArray("results")?.length() ?: "detail"}"
                    )
                    return json
                }

                recordStage(
                    "TMDB",
                    "auth=${if (isV4ReadToken) "v4 bearer" else "v3 api_key"}; route=${path.substringBefore('?')}; HTTP=${response.code}; status_code=$apiStatus; message=$apiMessage"
                )
                if (apiStatus == 34) return null
                if (response.code in 400..499 && response.code != 429) continue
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
        val separator = if (path.contains("?")) "&" else "?"
        val pagePath = "$path${separator}page=$page"
        var res = tmdbGet(pagePath, "vi-VN")
        if (res == null || (res.optJSONArray("results")?.length() ?: 0) == 0) {
            res = tmdbGet(pagePath, "en-US")
        }
        val forcedTv = path.startsWith("/tv") || path.contains("/tv/")
        val items = parseList(res?.optJSONArray("results"), forcedTv)
        val total = res?.optInt("total_pages", 1) ?: 1
        val hasNext = page < total && page < 20
        recordStage("HOME", "section=${request.name}; path=$path; page=$page; items=${items.size}; hasNext=$hasNext")
        copyLog(diagnosticSnapshot(), showToast = items.isEmpty())
        return newHomePageResponse(request.name, items, hasNext = hasNext)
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
        return Ref(kind != "movie", m.groupValues[2],
            m.groupValues[3].toIntOrNull(), m.groupValues[4].toIntOrNull())
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = refOf(url) ?: return null
        val path = if (ref.tv) "/tv/${ref.id}?append_to_response=credits,external_ids"
                   else "/movie/${ref.id}?append_to_response=credits,external_ids"
        var d = tmdbGet(path, "vi-VN")
        if (d == null || d.optLong("id", 0L) == 0L) d = tmdbGet(path, "en-US") ?: return null
        if (d.optLong("id", 0L) == 0L) return null
        recordStage("DETAIL", "type=${if (ref.tv) "tv" else "movie"}; id=${ref.id}; tmdbLoaded=true")
        copyLog(diagnosticSnapshot(), showToast = false)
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
                    episodes.add(newEpisode("$pageUrl/$sn/$en") {
                        this.name = e.str("name") ?: "Tập $en"
                        this.season = sn
                        this.episode = en
                        this.description = e.str("overview")
                        this.posterUrl = image(e.str("still_path"), "w300")
                            ?: image(d.str("poster_path"), "w300")
                    })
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

    // ─────── Helpers ───────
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

    private fun subtitleSetting(key: String): String =
        pluginContext.getSharedPreferences(PHIM321_PREFS, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty().trim()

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
        val url: String? = null,
        val linkType: ExtractorLinkType? = null
    )

    private data class HttpPayload(
        val code: Int,
        val body: String,
        val mime: String,
        val finalUrl: String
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

    /**
     * Read the player bootstrap endpoints used by the current 321Movies Next.js player.
     * The older vixsrc-playlist endpoint is retained below as a legacy fallback.
     */
    private suspend fun currentPlayerCandidates(ref: Ref, log: StringBuilder): List<Cand> {
        val query = buildString {
            append("type=").append(if (ref.tv) "tv" else "movie")
            append("&id=").append(ref.id)
            if (ref.tv) {
                append("&season=").append(ref.season ?: 1)
                append("&episode=").append(ref.episode ?: 1)
            }
        }
        val headers = siteHeaders(mapOf("Accept" to "application/json"))
        val out = mutableListOf<Cand>()

        val piracyUrl = "$mainUrl/api/player/piracy-cloud?$query"
        val piracyResponse = runCatching {
            app.get(piracyUrl, headers = headers, timeout = 8L)
        }.getOrNull()
        if (piracyResponse == null) {
            log.append("[current-api] piracy-cloud request failed\n")
        } else {
            val body = runCatching { piracyResponse.text }.getOrDefault("")
            log.append("[current-api] piracy-cloud HTTP ${piracyResponse.code}; chars=${body.length}\n")
            val json = runCatching { JSONObject(body) }.getOrNull()
            val url = json?.optString("url", "").orEmpty()
            if (json?.optBoolean("found", false) == true && url.startsWith("http")) {
                out.add(Cand(url, "Piracy Cloud", "Piracy Cloud", "auto", 0))
            }
        }

        val embedUrl = "$mainUrl/api/player/custom-embed?$query"
        val embedResponse = runCatching {
            app.get(embedUrl, headers = headers, timeout = 8L)
        }.getOrNull()
        if (embedResponse == null) {
            log.append("[current-api] custom-embed request failed\n")
        } else {
            val body = runCatching { embedResponse.text }.getOrDefault("")
            log.append("[current-api] custom-embed HTTP ${embedResponse.code}; chars=${body.length}\n")
            val embeds = runCatching { JSONObject(body).optJSONArray("embeds") }.getOrNull()
            if (embeds != null) {
                for (i in 0 until embeds.length()) {
                    val item = embeds.opt(i)
                    val source: String
                    val label: String
                    val declared: String
                    if (item is JSONObject) {
                        source = listOf("url", "src", "source", "embed", "link", "file")
                            .firstNotNullOfOrNull { key ->
                                item.optString(key, "").takeIf {
                                    it.startsWith("http") || it.startsWith("/") || it.startsWith("//")
                                }
                            }.orEmpty()
                        label = listOf("name", "title", "provider", "server", "label")
                            .firstNotNullOfOrNull { key ->
                                item.optString(key, "").takeIf { it.isNotBlank() }
                            } ?: "Custom Embed ${i + 1}"
                        declared = item.optString("type", item.optString("mode", ""))
                    } else {
                        source = item?.toString().orEmpty()
                        label = "Custom Embed ${i + 1}"
                        declared = ""
                    }
                    if (source.isBlank()) continue
                    val absolute = when {
                        source.startsWith("//") -> "https:$source"
                        source.startsWith("/") -> "$mainUrl$source"
                        else -> source
                    }
                    if (absolute.startsWith("http")) {
                        out.add(Cand(absolute, label, label, declared, 10 + i))
                    }
                }
            }
            log.append("[current-api] custom embeds parsed=${out.size}\n")
        }
        return out.distinctBy { it.url }
    }

    private fun playerPageUrl(ref: Ref): String =
        if (ref.tv) "$mainUrl/tv/${ref.id}/${ref.season ?: 1}/${ref.episode ?: 1}/player"
        else "$mainUrl/movie/${ref.id}/player"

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

    private fun tryAltPlaylists(ref: Ref, log: StringBuilder): List<Cand> {
        val out = mutableListOf<Cand>()
        val client = app.baseClient.newBuilder()
            .callTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val baseQ = "type=${if (ref.tv) "tv" else "movie"}&id=${ref.id}" +
            if (ref.tv) "&season=${ref.season ?: 1}&episode=${ref.episode ?: 1}" else ""
        val h = siteHeaders(mapOf("Accept" to "application/json"))
        for (provider in altPlayerProviders) {
            if (provider == "vixsrc") continue
            val url = "$mainUrl/api/player/${provider}-playlist?$baseQ"
            val (code, body) = blockingGet(client, url, h)
            val preview = body.trim().take(60).replace('\n', ' ')
            log.append("  alt[$provider] HTTP $code len=${body.length} head=$preview\n")
            if (code != 200) continue
            val j = runCatching { JSONObject(body) }.getOrNull() ?: continue
            val groups = j.optJSONArray("playlist") ?: continue
            for (gi in 0 until groups.length()) {
                val srcs = groups.optJSONObject(gi)?.optJSONArray("sources") ?: continue
                for (si in 0 until srcs.length()) {
                    val s = srcs.optJSONObject(si) ?: continue
                    val real = decodeFile(s.optString("file", ""))
                    if (!real.startsWith("http")) continue
                    val fam = s.optString("provider", provider)
                    out.add(Cand(
                        real, fam, s.optString("label", ""),
                        s.optString("type", ""),
                        preferred.indexOf(fam).let { if (it < 0) 25 else it }
                    ))
                }
            }
        }
        return out
    }

    private fun getBytes(
        client: OkHttpClient, url: String, headers: Map<String, String>,
        range: String?, limit: Long
    ): HttpPayload {
        return try {
            val rb = Request.Builder().url(url)
            headers.forEach { (k, v) -> rb.header(k, v) }
            rb.header("Accept", headers["Accept"] ?: "*/*")
            if (range != null) rb.header("Range", range)
            client.newCall(rb.build()).execute().use { response ->
                val bytes = runCatching { response.peekBody(limit).bytes() }.getOrDefault(ByteArray(0))
                val body = String(bytes, Charsets.ISO_8859_1)
                val mime = response.header("Content-Type").orEmpty()
                HttpPayload(
                    response.code,
                    if (response.code == 200 || response.code == 206) body
                    else body.take(300).replace('\n', ' '),
                    mime,
                    response.request.url.toString()
                )
            }
        } catch (e: UnknownHostException) {
            HttpPayload(-1, "dns", "", url)
        } catch (e: Exception) {
            HttpPayload(0, e.message ?: e.javaClass.simpleName, "", url)
        }
    }

    private fun sniffLinkType(url: String, body: String, contentType: String): ExtractorLinkType? {
        val clean = body.replace("\uFEFF", "").trimStart()
        val mime = contentType.lowercase()
        when {
            clean.startsWith("#EXTM3U") -> return ExtractorLinkType.M3U8
            Regex("""(?is)^\s*(?:<\?xml[^>]*>\s*)?<MPD\b""").containsMatchIn(clean) ->
                return ExtractorLinkType.DASH
            body.length >= 8 && body.substring(4, 8) == "ftyp" -> return ExtractorLinkType.VIDEO
            body.length > 376 && body[0] == 'G' && body[188] == 'G' && body[376] == 'G' ->
                return ExtractorLinkType.VIDEO
        }
        when {
            "mpegurl" in mime || "vnd.apple.mpegurl" in mime -> return ExtractorLinkType.M3U8
            "dash+xml" in mime -> return ExtractorLinkType.DASH
            "video/mp4" in mime || "video/mp2t" in mime -> return ExtractorLinkType.VIDEO
            "text/html" in mime -> return null
        }
        val path = runCatching { URI(url).path.orEmpty() }.getOrDefault(url).lowercase()
        return when {
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".ts") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun failedProbe(code: Int, detail: String, stage: String): Verdict {
        val state = when {
            code == 401 || code == 403 -> "blocked"
            code == 404 || code == 410 || (code in 400..499 && code != 408 && code != 429) -> "dead"
            code == 0 || code == -1 || code == 408 || code == 429 || code in 500..599 -> "unknown"
            else -> "dead"
        }
        return Verdict(state, false, note = "$stage HTTP $code ${detail.take(140)}")
    }

    private fun resolvePlaylistUri(baseUrl: String, rawUri: String): String? = runCatching {
        val cleaned = rawUri.trim().trim('"').replace(" ", "%20")
        val parsed = URI(cleaned)
        val resolved = if (parsed.isAbsolute) parsed else URI(baseUrl).resolve(parsed)
        resolved.toString().takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }.getOrNull()

    private fun firstHlsVariant(playlist: String): String? {
        val lines = playlist.removePrefix("\uFEFF").lineSequence().map { it.trim() }.toList()
        for (i in lines.indices) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF", true)) continue
            val next = (i + 1 until lines.size)
                .firstOrNull { lines[it].isNotBlank() && !lines[it].startsWith("#") }
            if (next != null) return lines[next]
        }
        return Regex("(?i)#EXT-X-I-FRAME-STREAM-INF:[^\\r\\n]*URI=\"([^\"]+)\"")
            .find(playlist)?.groupValues?.getOrNull(1)
    }

    private fun firstHlsSegment(playlist: String): String? {
        val lines = playlist.removePrefix("\uFEFF").lineSequence().map { it.trim() }.toList()
        lines.firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.let { return it }

        // Low-latency HLS may publish PART URIs before a complete segment URI.
        val partUri = Regex("(?i)#EXT-X-PART:[^\\r\\n]*URI=\"([^\"]+)\"")
            .find(playlist)?.groupValues?.getOrNull(1)
        if (!partUri.isNullOrBlank()) return partUri

        // Empty/live playlists may contain only an initialization map so far.
        return Regex("(?i)#EXT-X-MAP:[^\\r\\n]*URI=\"([^\"]+)\"")
            .find(playlist)?.groupValues?.getOrNull(1)
    }

    private fun verifyHls(
        client: OkHttpClient,
        manifest: HttpPayload,
        headers: Map<String, String>
    ): Verdict {
        var mediaPlaylist = manifest
        val variant = firstHlsVariant(manifest.body)
        if (!variant.isNullOrBlank()) {
            val variantUrl = resolvePlaylistUri(manifest.finalUrl, variant)
                ?: return Verdict("unknown", false, note = "HLS master: variant URI không hợp lệ")
            val child = getBytes(client, variantUrl, headers, null, 16_384)
            if (child.code != 200 && child.code != 206) {
                return failedProbe(child.code, child.body, "HLS variant")
            }
            if (sniffLinkType(child.finalUrl, child.body, child.mime) != ExtractorLinkType.M3U8) {
                return Verdict("unknown", false, note = "HLS variant không trả về media playlist")
            }
            mediaPlaylist = child
        }

        val segmentPath = firstHlsSegment(mediaPlaylist.body)
            ?: return Verdict("unknown", false, note = "HLS playlist không có segment trong 16 KB đầu")
        val segmentUrl = resolvePlaylistUri(mediaPlaylist.finalUrl, segmentPath)
            ?: return Verdict("unknown", false, note = "HLS segment URI không hợp lệ")
        val segment = getBytes(client, segmentUrl, headers, "bytes=0-1023", 1024)
        if (segment.code != 200 && segment.code != 206) {
            return failedProbe(segment.code, segment.body, "HLS first segment")
        }

        val segmentText = segment.body.trimStart().lowercase()
        val segmentMime = segment.mime.lowercase()
        if (segment.body.isBlank() || "text/html" in segmentMime ||
            "application/json" in segmentMime || segmentText.startsWith("<!doctype html") ||
            segmentText.startsWith("<html")) {
            return Verdict("unknown", false, note = "HLS segment trả payload rỗng/HTML; mime=${segment.mime}")
        }

        val segmentHost = runCatching { URI(segment.finalUrl).host }.getOrNull().orEmpty()
        return Verdict(
            "ok",
            true,
            headers = headers,
            note = "HLS đã kiểm tra manifest + segment đầu; HTTP ${segment.code}; host=$segmentHost",
            linkType = ExtractorLinkType.M3U8
        )
    }

    private fun chain(client: OkHttpClient, url: String, headers: Map<String, String>): Verdict {
        // Read only a small prefix; never download a full video during source discovery.
        val response = getBytes(client, url, headers, "bytes=0-16383", 16_384)
        if (response.code != 200 && response.code != 206) {
            return failedProbe(response.code, response.body, "media")
        }

        val head = response.body.replace("\uFEFF", "").trimStart()
        val type = sniffLinkType(response.finalUrl, response.body, response.mime)
        if (type == null) {
            if (Regex("^<(!doctype|html)", RegexOption.IGNORE_CASE).containsMatchIn(head)) {
                return Verdict("unknown", false, note = "HTTP ${response.code} HTML response: ${head.take(120)}")
            }
            return Verdict("unknown", false,
                note = "unrecognized payload; mime=${response.mime}; head=${head.take(80)}")
        }

        if (type == ExtractorLinkType.M3U8) {
            val hls = verifyHls(client, response, headers)
            if (hls.state != "ok") return hls
            return hls.copy(note = hls.note + "; request headers preserved")
        }

        return Verdict(
            "ok",
            false,
            headers = headers,
            note = "media confirmed: $type; mime=${response.mime}",
            linkType = type
        )
    }

    private fun embeddedHeaders(url: String): Map<String, String>? = runCatching {
        val raw = Regex("[?&]headers=([^&]+)").find(url)?.groupValues?.get(1)
            ?: return@runCatching null
        val j = JSONObject(java.net.URLDecoder.decode(raw, "UTF-8"))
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

    private fun probeOne(client: OkHttpClient, url: String, setA: Map<String, String>): Verdict {
        val notes = StringBuilder()
        var first: Verdict? = null
        fun attempt(tag: String, target: String, hs: Map<String, String>, replaceUrl: Boolean): Verdict? {
            val v = chain(client, target, hs)
            if (v.state == "ok") return v.copy(note = v.note + " (" + tag + ")", url = if (replaceUrl) target else null)
            if (first == null) first = v
            notes.append(" | ").append(tag).append(": ").append(v.note.take(100))
            return null
        }
        embeddedHeaders(url)?.let { attempt("emb", url, it, false)?.let { v -> return v } }
        attempt("site", url, setA, false)?.let { return it }
        var inner = innerUrl(url)
        var depth = 0
        while (inner != null && depth < 3) {
            val origin = runCatching { URI(inner).let { "${it.scheme}://${it.host}" } }.getOrDefault(mainUrl)
            for (e in listOf(
                mapOf("Referer" to "$mainUrl/", "Origin" to mainUrl, "User-Agent" to ua),
                mapOf("Referer" to inner, "Origin" to origin, "User-Agent" to ua),
                mapOf("Referer" to origin, "Origin" to origin, "User-Agent" to ua),
                mapOf("User-Agent" to ua)
            )) {
                attempt("gốc$depth", inner, e, true)?.let { return it }
            }
            inner = innerUrl(inner); depth++
        }
        return (first ?: Verdict("unknown", false, note = "no verdict"))
            .copy(note = notes.toString().drop(3).ifBlank { first?.note ?: "" })
    }

    private fun probeAll(cands: List<Cand>, setA: Map<String, String>): List<Verdict> {
        if (cands.isEmpty()) return emptyList()
        val client = app.baseClient.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS).followRedirects(true).build()
        val pool = Executors.newFixedThreadPool(minOf(cands.size, 3))
        return try {
            val fs = cands.map { c -> pool.submit(Callable { probeOne(client, c.url, setA) }) }
            fs.map { f -> runCatching { f.get(20, TimeUnit.SECONDS) }
                .getOrDefault(Verdict("unknown", false, note = "quá thời gian")) }
        } finally { pool.shutdownNow() }
    }

    // ═══ WebView helpers ═══
    private val webviewCookieCache = ConcurrentHashMap<String, String>()

    private suspend fun getCookieViaWebView(url: String, log: StringBuilder): String? {
        val host = runCatching { URI(url).host }.getOrNull() ?: return null
        webviewCookieCache[host]?.let { return it }
        log.append("  [webview] Mở WebView host=$host\n")
        return try {
            val resolver = WebViewResolver(
                interceptUrl = Regex("__phim321_never_match__"),
                additionalUrls = emptyList(),
                userAgent = null, useOkhttp = false,
                script = null, scriptCallback = null, timeout = 12_000L
            )
            runCatching {
                resolver.resolveUsingWebView(
                    Request.Builder().url(url).header("User-Agent", ua).build()
                )
            }
            Thread.sleep(2_000L)
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            if (!cookie.isNullOrBlank()) {
                webviewCookieCache[host] = cookie
                log.append("  [webview] Cookie acquired for $host (value redacted)\n")
                cookie
            } else {
                log.append("  [webview] Cookie rỗng (CDN không dùng cookie)\n")
                null
            }
        } catch (e: Throwable) {
            log.append("  [webview] Lỗi: ${e.message?.take(100)}\n")
            null
        }
    }

    private suspend fun interceptMediaFromPlayer(pageUrl: String, log: StringBuilder): String? {
        log.append("  [webview] Intercept player page: $pageUrl\n")
        return try {
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(?i)\.(?:m3u8|mpd|mp4|m4v|ts)(?:[?#]|$)|/playlist\.m3u8"""),
                additionalUrls = emptyList(),
                userAgent = null,
                useOkhttp = false,
                script = """
                    (function() {
                        var text = (document.body && document.body.innerText || '').toLowerCase();
                        if (text.indexOf('please read this disclaimer') >= 0 ||
                            text.indexOf('before you watch') >= 0) return 'CONSENT_REQUIRED';
                        var selectors = [
                            '.vjs-big-play-button',
                            '.jw-icon-playback',
                            'button[aria-label="Play"]',
                            'button[title="Play"]',
                            '[data-media-button="play"]',
                            'button.play-btn',
                            '.play-btn'
                        ];
                        var tries = 0;
                        var timer = setInterval(function() {
                            var pageText = (document.body && document.body.innerText || '').toLowerCase();
                            if (pageText.indexOf('please read this disclaimer') >= 0 ||
                                pageText.indexOf('before you watch') >= 0) {
                                clearInterval(timer);
                                return;
                            }
                            for (var i = 0; i < selectors.length; i++) {
                                var nodes = document.querySelectorAll(selectors[i]);
                                for (var j = 0; j < nodes.length; j++) {
                                    var el = nodes[j];
                                    if (el && el.offsetParent !== null && !el.disabled) {
                                        try { el.click(); } catch (e) {}
                                        clearInterval(timer);
                                        return;
                                    }
                                }
                            }
                            tries++;
                            if (tries >= 10) clearInterval(timer);
                        }, 1200);
                        return 'PLAYER_PAGE_READY';
                    })();
                """.trimIndent(),
                scriptCallback = { state ->
                    if (state.contains("CONSENT_REQUIRED")) {
                        log.append("  [webview] Website notice requires human acknowledgement; no notice buttons were auto-accepted.\n")
                    }
                },
                timeout = 18_000L
            )
            val (request, _) = resolver.resolveUsingWebView(
                Request.Builder().url(pageUrl).header("User-Agent", ua).build()
            )
            val mediaUrl = request?.url?.toString()
            if (!mediaUrl.isNullOrBlank()) {
                log.append("  [webview] Intercepted media request: ${mediaUrl.take(180)}\n")
                mediaUrl
            } else {
                log.append("  [webview] No media request captured (18s).\n")
                null
            }
        } catch (e: Throwable) {
            log.append("  [webview] Resolver error: ${e.javaClass.simpleName}: ${e.message?.take(120)}\n")
            null
        }
    }

    // ═══ Phase 4a: HTTP free APIs ═══
    private suspend fun tryFreeStreamingApis(
        tmdbId: String, imdbId: String?, season: Int?, episode: Int?, log: StringBuilder
    ): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val h = mapOf("User-Agent" to ua, "Accept" to "*/*")
        val client = app.baseClient.newBuilder()
            .callTimeout(15, TimeUnit.SECONDS).followRedirects(true).build()

        runCatching {
            val u = if (season != null && episode != null)
                "https://vidlink.pro/api/b/tv/$tmdbId/$season/$episode"
            else "https://vidlink.pro/api/b/movie/$tmdbId"
            val (code, body) = blockingGet(client, u, h + ("Referer" to "https://vidlink.pro/"))
            log.append("  [free] vidlink HTTP $code len=${body.length}\n")
            if (code == 200 && body.contains("m3u8")) {
                Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""").findAll(body).forEach { m ->
                    out.add(m.value to "VidLink")
                }
            }
        }
        runCatching {
            val u = if (season != null && episode != null && imdbId != null)
                "https://vidsrc.xyz/embed/tv/$imdbId/$season/$episode"
            else if (imdbId != null) "https://vidsrc.xyz/embed/movie/$imdbId"
            else return@runCatching
            val (code, body) = blockingGet(client, u, h)
            log.append("  [free] vidsrc.xyz HTTP $code len=${body.length}\n")
            if (code == 200) {
                Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""").findAll(body).forEach { m ->
                    out.add(m.value to "VidSrc")
                }
            }
        }
        runCatching {
            val u = if (season != null && episode != null)
                "https://www.2embed.cc/embedtv/$tmdbId&s=$season&e=$episode"
            else "https://www.2embed.cc/embed/$tmdbId"
            val (code, body) = blockingGet(client, u, h)
            log.append("  [free] 2embed HTTP $code len=${body.length}\n")
            if (code == 200) {
                Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""").findAll(body).forEach { m ->
                    out.add(m.value to "2Embed")
                }
                Regex("""(?:source|file)\s*[:=]\s*["']([^"']+\.m3u8[^"']*)["']""").findAll(body).forEach { m ->
                    out.add(m.groupValues[1] to "2Embed")
                }
            }
        }
        runCatching {
            val u = if (season != null && episode != null)
                "https://multiembed.mov/?video_id=$tmdbId&tmdb=1&s=$season&e=$episode"
            else "https://multiembed.mov/?video_id=$tmdbId&tmdb=1"
            val (code, body) = blockingGet(client, u, h)
            log.append("  [free] multiembed HTTP $code len=${body.length}\n")
            if (code == 200) {
                Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""").findAll(body).forEach { m ->
                    out.add(m.value to "MultiEmbed")
                }
            }
        }
        return out.distinctBy { it.first }
    }

    private fun heightOf(label: String): Int = when {
        Regex("4k|2160", RegexOption.IGNORE_CASE).containsMatchIn(label) -> 2160
        else -> Regex("(1080|720|480|360)").find(label)?.value?.toIntOrNull() ?: 0
    }

    private fun qualityValue(h: Int): Int = when (h) {
        2160 -> Qualities.P2160.value; 1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value; 480 -> Qualities.P480.value
        360 -> Qualities.P360.value; else -> Qualities.Unknown.value
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val log = StringBuilder("321Phim loadLinks (v3.3 final)\ndata=$data\n")
        var found = false
        var verified = 0
        try {
            val ref = refOf(data) ?: run { log.append("URL không nhận ra\n"); return false }

            val metaPath = if (ref.tv) "/tv/${ref.id}?append_to_response=external_ids"
                           else "/movie/${ref.id}?append_to_response=external_ids"
            val meta = tmdbGet(metaPath, "vi-VN")
            val imdbId = meta?.optJSONObject("external_ids")?.str("imdb_id")

            recordStage("LINKS", "start type=${if (ref.tv) "tv" else "movie"} id=${ref.id} season=${ref.season} episode=${ref.episode}")
            val currentCands = currentPlayerCandidates(ref, log)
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
            val extraSubtitles = mutableListOf<SubtitleFile>()
            runCatching { fetchSubtitlesFromOpenSubtitles(ref.id) { extraSubtitles.add(it) } }
            if (extraSubtitles.count { isVietnameseSubtitle(it.lang) } < 2) {
                runCatching { fetchSubtitlesFromOpenSubtitlesV1(ref) { extraSubtitles.add(it) } }
            }
            if (extraSubtitles.count { isVietnameseSubtitle(it.lang) } < 2) {
                runCatching { fetchSubtitlesFromSubDL(ref) { extraSubtitles.add(it) } }
            }
            if (extraSubtitles.count { isVietnameseSubtitle(it.lang) } < 2) {
                runCatching { fetchSubtitlesFromWyzie(ref) { extraSubtitles.add(it) } }
            }
            val vietnamese = extraSubtitles.filter { isVietnameseSubtitle(it.lang) }
                .distinctBy { it.url }.take(2)
            val english = extraSubtitles.filter { isEnglishSubtitle(it.lang) }
                .distinctBy { it.url }.take(2)
            val selected = if (vietnamese.isNotEmpty()) vietnamese else english
            selected.forEach(subtitleCallback)
            recordStage("SUBTITLES", "server=${tracks?.length() ?: 0}; external=${selected.size}")

            val seen = HashSet<String>()
            val cands = mutableListOf<Cand>()
            for (candidate in currentCands) {
                if (seen.add(candidate.url)) cands.add(candidate)
            }
            val groups = payload?.optJSONArray("playlist") ?: JSONArray()
            for (gi in 0 until groups.length()) {
                val srcs = groups.optJSONObject(gi)?.optJSONArray("sources") ?: continue
                for (si in 0 until srcs.length()) {
                    val s = srcs.optJSONObject(si) ?: continue
                    val real = decodeFile(s.optString("file", ""))
                    if (!real.startsWith("http") || !seen.add(real)) continue
                    val fam = s.optString("provider", "other").removePrefix("sourcepack-")
                    cands.add(Cand(real, fam, s.optString("label", ""),
                        s.optString("type", ""), preferred.indexOf(fam).let { if (it < 0) 50 else it }))
                }
            }
            log.append("nguồn chính: ${cands.size}\n")

            // ── PHASE 1.5 ──
            log.append("\n── PHASE 1.5: Alt player APIs ──\n")
            val altCands = tryAltPlaylists(ref, log)
            for (c in altCands) {
                if (seen.add(c.url)) cands.add(c)
            }
            log.append("nguồn sau phase 1.5: ${cands.size}\n")

            // Run the real /player route even if both JSON APIs return an empty list.
            var playerPageTried = false
            if (cands.isEmpty()) {
                playerPageTried = true
                val playerUrl = playerPageUrl(ref)
                log.append("\n-- Direct player-page fallback: $playerUrl --\n")
                val mediaUrl = interceptMediaFromPlayer(playerUrl, log)
                if (mediaUrl != null && seen.add(mediaUrl)) {
                    val declared = when {
                        mediaUrl.contains(".mpd", true) -> "dash"
                        mediaUrl.contains(".m3u8", true) -> "hls"
                        else -> "video"
                    }
                    cands.add(Cand(mediaUrl, "321Movies Player", "Player page", declared, 0))
                }
            }

            if (cands.isNotEmpty()) {
                // ── PHASE 1 ──
                val verdicts = probeAll(cands, siteHeaders())
                val ok = mutableListOf<Pair<Cand, Verdict>>()
                val unknown = mutableListOf<Pair<Cand, Verdict>>()

                // Client dùng chung cho Phase 2/3/4
                val probeClient = app.baseClient.newBuilder()
                    .callTimeout(10, TimeUnit.SECONDS).followRedirects(true).build()

                cands.forEachIndexed { i, c ->
                    val v = verdicts[i]
                    val sourceHost = runCatching { URI(c.url).host }.getOrNull().orEmpty()
                    log.append("  [${v.state}] ${c.family} | ${c.label} | ${sourceHost}\n     ${v.note.take(200)}\n")
                    when (v.state) {
                        "ok" -> ok.add(c to v)
                        "unknown" -> unknown.add(c to v)
                    }
                }

                // ── PHASE 2 ──
                if (ok.isEmpty()) {
                    log.append("\n── PHASE 2: WebView Cookie ──\n")
                    val triedHosts = mutableSetOf<String>()
                    for (c in cands) {
                        val targetUrl = innerUrl(c.url) ?: c.url
                        val host = runCatching { URI(targetUrl).host }.getOrNull() ?: continue
                        if (!triedHosts.add(host)) continue
                        getCookieViaWebView(targetUrl, log)
                    }
                    for (c in cands) {
                        val targetUrl = innerUrl(c.url) ?: c.url
                        val host = runCatching { URI(targetUrl).host }.getOrNull() ?: continue
                        val cookie = webviewCookieCache[host] ?: continue
                        val hs = mapOf(
                            "Cookie" to cookie, "User-Agent" to ua,
                            "Referer" to "https://$host/", "Accept" to "*/*"
                        )
                        val v = chain(probeClient, targetUrl, hs)
                        log.append("  [cookie] ${c.family} -> ${v.state}\n")
                        if (v.state == "ok") ok.add(c to v.copy(url = targetUrl, headers = hs))
                    }
                }

                // ── PHASE 3 ──
                if (ok.isEmpty() && !playerPageTried) {
                    log.append("\n── PHASE 3: Intercept player ──\n")
                    val pagePath = playerPageUrl(ref)
                    val mediaUrl = interceptMediaFromPlayer(pagePath, log)
                    if (mediaUrl != null) {
                        val host = runCatching { URI(mediaUrl).host }.getOrNull().orEmpty()
                        val cookie = CookieManager.getInstance().getCookie(mediaUrl).orEmpty()
                        val hs = mutableMapOf(
                            "User-Agent" to ua, "Referer" to "https://$host/", "Accept" to "*/*"
                        )
                        if (cookie.isNotBlank()) hs["Cookie"] = cookie
                        val checked = chain(probeClient, mediaUrl, hs)
                        log.append("  [player-webview] ${checked.state} (${checked.note.take(100)})\\n")
                        if (checked.state == "ok") {
                            val mediaType = checked.linkType ?: ExtractorLinkType.VIDEO
                            ok.add(Cand(mediaUrl, "321Movies Player", "Player (WebView)", mediaType.name, 0)
                                to checked.copy(url = mediaUrl, headers = hs))
                        }
                    }
                }

                // ── PHASE 4: Free APIs ──
                if (ok.isEmpty()) {
                    log.append("\n── PHASE 4: Free APIs ──\n")

                    // 4a. HTTP probe nhanh
                    val freeHttpUrls = tryFreeStreamingApis(ref.id, imdbId, ref.season, ref.episode, log)
                    for ((url, label) in freeHttpUrls) {
                        val hs = mapOf(
                            "User-Agent" to ua,
                            "Referer" to "https://${runCatching { URI(url).host }.getOrDefault("")}/",
                            "Accept" to "*/*"
                        )
                        val v = chain(probeClient, url, hs)
                        log.append("  [http-free] $label -> ${v.state} (${v.note.take(60)})\n")
                        if (v.state == "ok") ok.add(Cand(url, label, label, "hls", 10) to v.copy(headers = hs))
                    }

                    // 4b. WebView intercept free APIs nếu 4a fail
                    if (ok.isEmpty()) {
                        log.append("  ── 4b: WebView intercept free APIs ──\n")
                        val embedUrls = mutableListOf<Pair<String, String>>()

                        embedUrls.add(
                            (if (ref.season != null && ref.episode != null)
                                "https://vidlink.pro/tv/${ref.id}/${ref.season}/${ref.episode}"
                            else "https://vidlink.pro/movie/${ref.id}") to "VidLink"
                        )
                        embedUrls.add(
                            (if (ref.season != null && ref.episode != null)
                                "https://www.2embed.cc/embedtv/${ref.id}&s=${ref.season}&e=${ref.episode}"
                            else "https://www.2embed.cc/embed/${ref.id}") to "2Embed"
                        )
                        embedUrls.add(
                            (if (ref.season != null && ref.episode != null)
                                "https://multiembed.mov/?video_id=${ref.id}&tmdb=1&s=${ref.season}&e=${ref.episode}"
                            else "https://multiembed.mov/?video_id=${ref.id}&tmdb=1") to "MultiEmbed"
                        )
                        if (imdbId != null && imdbId.startsWith("tt")) {
                            embedUrls.add(
                                (if (ref.season != null && ref.episode != null)
                                    "https://vidsrc.to/embed/tv/$imdbId/${ref.season}/${ref.episode}"
                                else "https://vidsrc.to/embed/movie/$imdbId") to "VidSrc.to"
                            )
                            embedUrls.add(
                                (if (ref.season != null && ref.episode != null)
                                    "https://vidsrc.xyz/embed/tv/$imdbId/${ref.season}/${ref.episode}"
                                else "https://vidsrc.xyz/embed/movie/$imdbId") to "VidSrc.xyz"
                            )
                        }

                        for ((embedUrl, label) in embedUrls) {
                            log.append("  [webview-free] $label: ${embedUrl.take(70)}\n")
                            val m3u8 = interceptMediaFromPlayer(embedUrl, log)
                            if (m3u8 != null) {
                                val host = runCatching { URI(m3u8).host }.getOrNull().orEmpty()
                                val cookie = CookieManager.getInstance().getCookie(m3u8).orEmpty()
                                val hs = mutableMapOf(
                                    "User-Agent" to ua,
                                    "Referer" to "https://$host/",
                                    "Accept" to "*/*"
                                )
                                if (cookie.isNotBlank()) hs["Cookie"] = cookie
                                val checked = chain(probeClient, m3u8, hs)
                                log.append("  [webview-free] $label -> ${checked.state} (${checked.note.take(80)})\\n")
                                if (checked.state == "ok") {
                                    ok.add(Cand(m3u8, label, "$label (WebView)", "hls", 5)
                                        to checked.copy(url = m3u8, headers = hs))
                                }
                            }
                        }
                    }
                }

                // ── Emit ──
                verified = ok.size
                val order = Comparator<Pair<Cand, Verdict>> { a, b ->
                    val ha = heightOf(a.first.label).let { if (it == 0) 500 else it }
                    val hb = heightOf(b.first.label).let { if (it == 0) 500 else it }
                    if (ha != hb) hb.compareTo(ha) else a.first.rank.compareTo(b.first.rank)
                }
                ok.sortWith(order)
                unknown.sortWith(order)

                val picked = ok.map { it to false } +
                    (if (ok.isEmpty()) unknown.take(4).map { it to true } else emptyList())
                val names = HashMap<String, Int>()
                for ((pair, unverified) in picked) {
                    if (names.values.sum() >= maxStreams) break
                    val (c, v) = pair
                    val fam = c.family.replaceFirstChar { it.uppercase() }
                    val lbl = c.label.replace(Regex("\\bauto\\b", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("\\s*\\|\\s*"), " · ")
                        .replace(Regex("\\s+"), " ").trim().ifBlank { fam }
                    var disp = lbl + if (unverified) " (chưa xác minh)" else ""
                    val n = (names[disp] ?: 0) + 1
                    names[disp] = n
                    if (n > 1) disp += " #$n"
                    val linkType = v.linkType ?: when {
                        c.declared.contains("dash", true) || c.declared.contains("mpd", true) ->
                            ExtractorLinkType.DASH
                        c.declared.contains("hls", true) || c.declared.contains("m3u8", true) ->
                            ExtractorLinkType.M3U8
                        else -> {
                            val p = runCatching { URI(v.url ?: c.url).path.orEmpty() }.getOrDefault("")
                            when {
                                p.endsWith(".mpd", true) -> ExtractorLinkType.DASH
                                p.endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
                                else -> ExtractorLinkType.VIDEO
                            }
                        }
                    }
                    val finalHeaders = mergeHeaders(siteHeaders(), embeddedHeaders(c.url), v.headers)
                    callback(newExtractorLink(name, disp, v.url ?: c.url, linkType) {
                        this.referer = finalHeaders["Referer"] ?: "$mainUrl/"
                        this.quality = if (unverified) 100
                        else heightOf(c.label).let { if (it > 0) qualityValue(it) else Qualities.P720.value }
                        this.headers = finalHeaders
                    })
                    found = true
                }
            }

            if (!found) log.append("NO_STREAMS\n")
            recordStage("LINKS", "done found=$found verified=$verified")
            return found
        } catch (e: Exception) {
            log.append("EXCEPTION: ${e.javaClass.simpleName}: ${e.message}\n")
            return found
        } finally {
            if (DEBUG) copyLog(diagnosticSnapshot() + log.toString())
        }
    }

    // ─────── Subtitles ───────
    private fun appendSubExtFragment(url: String, hint: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") ||
            lower.contains(".ass") || lower.contains(".ssa")) return url
        val ext = when (hint.lowercase()) {
            "vtt", "webvtt" -> "vtt"; "ass" -> "ass"; "ssa" -> "ssa"; else -> "srt"
        }
        return "$url#file.$ext"
    }

    private fun isVietnameseSubtitle(label: String): Boolean {
        val value = label.lowercase()
        return value == "vi" || value == "vie" || value.startsWith("vi-") ||
            value.contains("tiếng việt") || value.contains("vietnam")
    }

    private fun isEnglishSubtitle(label: String): Boolean {
        val value = label.lowercase()
        return value == "en" || value == "eng" || value.startsWith("en-") ||
            value.contains("english") || value.contains("tiếng anh")
    }

    private suspend fun fetchSubtitlesFromOpenSubtitles(tmdbId: String, callback: (SubtitleFile) -> Unit) {
        val imdbId = runCatching {
            val d = tmdbGet("/movie/$tmdbId/external_ids", "en-US")
                ?: tmdbGet("/tv/$tmdbId/external_ids", "en-US")
            d?.optString("imdb_id", "")
        }.getOrNull().orEmpty()
        if (imdbId.isBlank() || !imdbId.startsWith("tt")) return
        val cleanId = imdbId.removePrefix("tt").trimStart('0')
        if (cleanId.isBlank()) return
        val headers = mapOf("User-Agent" to "trailers.to-UA", "X-User-Agent" to "trailers.to-UA")
        for ((langCode, fallback) in listOf("vie" to "Tiếng Việt", "eng" to "English")) {
            runCatching {
                val url = "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$langCode"
                val text = app.get(url, headers = headers, timeout = 8L).text.trim()
                if (!text.startsWith("[")) return@runCatching
                val arr = JSONArray(text)
                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedBy { if (it.optString("SubFormat").lowercase() in listOf("srt","vtt")) 0 else 1 }
                for (item in items.take(4)) {
                    val raw = item.optString("SubDownloadLink", "").trim()
                    if (!raw.startsWith("http")) continue
                    val direct = raw.replace("/filead/", "/subencoding-utf8/filead/")
                        .replace("/file/", "/subencoding-utf8/file/").removeSuffix(".gz")
                    callback(SubtitleFile(
                        "${item.optString("LanguageName", fallback)} • OpenSubtitles",
                        appendSubExtFragment(direct, item.optString("SubFormat", "srt"))
                    ))
                }
            }
        }
        runCatching {
            val url = "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            val text = app.get(url, headers = mapOf("User-Agent" to ua), timeout = 8L).text.trim()
            if (!text.startsWith("{")) return@runCatching
            val arr = JSONObject(text).optJSONArray("subtitles") ?: return@runCatching
            var vi = 0; var en = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val subUrl = item.optString("url", "").trim()
                if (!subUrl.startsWith("http")) continue
                when (item.optString("lang", "").lowercase()) {
                    "vie", "vi" -> { if (vi >= 3) continue; vi++
                        callback(SubtitleFile("Tiếng Việt • OpenSub-V3", appendSubExtFragment(subUrl))) }
                    "eng", "en" -> { if (en >= 3) continue; en++
                        callback(SubtitleFile("English • OpenSub-V3", appendSubExtFragment(subUrl))) }
                }
            }
        }
    }

    private suspend fun fetchSubtitlesFromOpenSubtitlesV1(ref: Ref, callback: (SubtitleFile) -> Unit) {
        val key = subtitleSetting(KEY_OPENSUB)
        if (key.isBlank()) return
        val query = buildString {
            append("tmdb_id=").append(ref.id)
            append("&languages=vi,en")
            if (ref.tv && ref.season != null && ref.episode != null) {
                append("&season_number=").append(ref.season)
                append("&episode_number=").append(ref.episode)
            }
        }
        val headers = mapOf(
            "Api-Key" to key,
            "User-Agent" to "Phim321 CloudStream Extension v11",
            "Accept" to "application/json"
        )
        val search = runCatching {
            app.get("https://api.opensubtitles.com/api/v1/subtitles?$query",
                headers = headers, timeout = 10L)
        }.getOrNull() ?: return
        if (search.code !in 200..299) return
        val data = runCatching { JSONObject(search.text).optJSONArray("data") }.getOrNull() ?: return
        val rows = (0 until data.length()).mapNotNull { data.optJSONObject(it) }
        val vietnamese = rows.filter {
            val language = it.optJSONObject("attributes")?.optString("language", "").orEmpty()
            isVietnameseSubtitle(language)
        }
        val english = rows.filter {
            val language = it.optJSONObject("attributes")?.optString("language", "").orEmpty()
            isEnglishSubtitle(language)
        }
        val candidates = if (vietnamese.isNotEmpty()) vietnamese.take(2) else english.take(2)

        for (item in candidates) {
            val attributes = item.optJSONObject("attributes") ?: continue
            val language = attributes.optString("language", "")
            val files = attributes.optJSONArray("files") ?: continue
            val file = (0 until files.length()).mapNotNull { files.optJSONObject(it) }
                .firstOrNull {
                    it.optString("file_name", "").endsWith(".srt", true) ||
                        it.optString("file_name", "").endsWith(".vtt", true)
                } ?: files.optJSONObject(0) ?: continue
            val fileId = file.optLong("file_id", 0L)
            if (fileId <= 0L) continue

            val download = runCatching {
                app.post(
                    "https://api.opensubtitles.com/api/v1/download",
                    data = mapOf("file_id" to fileId.toString(), "sub_format" to "srt"),
                    headers = headers,
                    timeout = 10L
                )
            }.getOrNull() ?: continue
            if (download.code !in 200..299) continue
            val directUrl = runCatching { JSONObject(download.text).optString("link", "") }
                .getOrDefault("")
            if (!directUrl.startsWith("http")) continue
            val label = if (isVietnameseSubtitle(language)) "Tiếng Việt • OpenSubtitles API"
                else "English • OpenSubtitles API"
            callback(SubtitleFile(label, directUrl))
        }
    }

    private suspend fun fetchSubtitlesFromSubDL(ref: Ref, callback: (SubtitleFile) -> Unit) {
        val key = subtitleSetting(KEY_SUBDL)
        if (key.isBlank()) return
        val query = buildString {
            append("api_key=").append(URLEncoder.encode(key, "UTF-8"))
            append("&tmdb_id=").append(ref.id)
            append("&type=").append(if (ref.tv) "tv" else "movie")
            append("&languages=VI,EN&unpack=1&subs_per_page=10")
            if (ref.tv && ref.season != null && ref.episode != null) {
                append("&season_number=").append(ref.season)
                append("&episode_number=").append(ref.episode)
            }
        }
        val response = runCatching {
            app.get("https://api.subdl.com/api/v1/subtitles?$query",
                headers = mapOf("User-Agent" to ua, "Accept" to "application/json"), timeout = 10L)
        }.getOrNull() ?: return
        if (response.code !in 200..299) return
        val json = runCatching { JSONObject(response.text) }.getOrNull() ?: return
        if (!json.optBoolean("status", false)) return
        val rows = json.optJSONArray("subtitles") ?: return
        for (i in 0 until minOf(rows.length(), 10)) {
            val item = rows.optJSONObject(i) ?: continue
            val files = item.optJSONArray("unpack_files") ?: continue
            for (j in 0 until files.length()) {
                val file = files.optJSONObject(j) ?: continue
                if (ref.tv && ref.season != null &&
                    file.optInt("season", ref.season) != ref.season) continue
                if (ref.tv && ref.episode != null &&
                    file.optInt("episode", ref.episode) != ref.episode) continue
                val language = file.optString("language", item.optString("language", ""))
                val label = when {
                    isVietnameseSubtitle(language) -> "Tiếng Việt • SubDL"
                    isEnglishSubtitle(language) -> "English • SubDL"
                    else -> continue
                }
                val rawUrl = file.optString("url", "").trim()
                if (rawUrl.isBlank()) continue
                val directUrl = when {
                    rawUrl.startsWith("http", true) -> rawUrl
                    rawUrl.startsWith("/") -> "https://dl.subdl.com$rawUrl"
                    else -> "https://dl.subdl.com/$rawUrl"
                }
                callback(SubtitleFile(label, appendSubExtFragment(directUrl,
                    file.optString("format", "srt"))))
            }
        }
    }

    private suspend fun fetchSubtitlesFromWyzie(ref: Ref, callback: (SubtitleFile) -> Unit) {
        val key = subtitleSetting(KEY_WYZIE)
        if (key.isBlank()) return
        val query = buildString {
            append("id=").append(ref.id)
            append("&language=vi,en&format=srt,vtt,ass")
            if (ref.tv && ref.season != null && ref.episode != null) {
                append("&season=").append(ref.season)
                append("&episode=").append(ref.episode)
            }
            append("&key=").append(URLEncoder.encode(key, "UTF-8"))
        }
        val response = runCatching {
            app.get("https://sub.wyzie.io/search?$query",
                headers = mapOf("User-Agent" to ua, "Accept" to "application/json"), timeout = 10L)
        }.getOrNull() ?: return
        if (response.code !in 200..299) return
        val rows = runCatching { JSONArray(response.text) }.getOrNull() ?: return
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val language = item.optString("language", "")
            val label = when {
                isVietnameseSubtitle(language) -> "Tiếng Việt • Wyzie"
                isEnglishSubtitle(language) -> "English • Wyzie"
                else -> continue
            }
            val url = item.optString("url", "").trim()
            if (url.startsWith("http")) {
                callback(SubtitleFile(label, appendSubExtFragment(url, item.optString("format", "srt"))))
            }
        }
    }

    private fun copyLog(text: String, showToast: Boolean = true) {
        runCatching {
            val safeText = text
                .replace(Regex("(?i)([?&](?:api_key|apikey|token|key|auth|signature|passphrase|password)=)[^&\\s]+")) {
                    it.groupValues[1] + "[redacted]"
                }
                .replace(Regex("(?im)^(Cookie|Authorization):.*$")) {
                    it.groupValues[1] + ": [redacted]"
                }
            val act = com.lagradost.cloudstream3.CommonActivity.activity ?: return
            act.runOnUiThread {
                runCatching {
                    val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("321Phim log", safeText.take(60000)))
                    if (showToast) {
                        android.widget.Toast.makeText(act, "Đã chép log 321Phim vào clipboard",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
}
