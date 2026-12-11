package com.lagradost

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine


private object NgonTVLog {
    private val buffer = StringBuilder()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun getContext(): Context? {
        NgonTVProvider.appContext?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    fun logAndCopy(tag: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$ts][$tag] $message"
        Log.d("NgonTV-Log", line)
        synchronized(buffer) {
            if (buffer.length > 24_000) {
                buffer.delete(0, buffer.length - 12_000)
            }
            buffer.append(line).append('\n')
            val fullText = buffer.toString()
            val ctx = getContext() ?: return
            runCatching {
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("ngontv_logs", fullText))
                    }
                }
            }
        }
    }

    fun reset() {
        synchronized(buffer) {
            buffer.setLength(0)
        }
    }
}

private const val NGONTV_UA =
    "Mozilla/5.0 (Linux; Android 11; Aris) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

private object NgonTVCrypto {
    private val ORIGIN_PATTERN = Pattern.compile("""^(https?://[^/]+)""", Pattern.CASE_INSENSITIVE)
    private val HASH_PATTERN = Pattern.compile("""[?&]hash=([0-9a-fA-F]+)""")
    private val IV_PATTERN = Pattern.compile("""iv=([0-9a-fA-F]+)""")

    fun sha256(b: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(b)

    fun gcmDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray?): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, iv)
        )
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(data)
    }

    fun hexToBytes(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun looksLikePlaylist(t: String?): Boolean {
        if (t == null) return false
        val clean = t.trimStart('\uFEFF').trimStart()
        return clean.startsWith("#EXTM3U") &&
            clean.lines().any { it.isNotBlank() && !it.trimStart().startsWith("#") }
    }

    fun decryptPlaylist(text: String, videoHash: String): String? {
        val clean = text.trimStart('\uFEFF')
        if (!clean.contains("#ENC-AESGCM") && !clean.contains("#EXT-X-B65")) return clean
        val m = IV_PATTERN.matcher(clean)
        val iv = if (m.find()) m.group(1) else null
        if (iv.isNullOrBlank()) return null
        val line = clean.lines().map { it.trim() }
            .lastOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return null
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("stream-derive-v1".toByteArray(), "HmacSHA256"))
        val key = mac.doFinal(videoHash.toByteArray())
        val plain = gcmDecrypt(key, hexToBytes(iv), Base64.decode(line, Base64.DEFAULT), null)
        return String(plain, Charsets.UTF_8)
    }

    fun originOf(url: String): String {
        val m = ORIGIN_PATTERN.matcher(url)
        return if (m.find()) m.group(1).orEmpty() else ""
    }

    fun resolveUrl(base: String, ref: String): String {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) return trimmed
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        val origin = originOf(base)
        if (trimmed.startsWith("//")) {
            val scheme = if (base.startsWith("http://", ignoreCase = true)) "http:" else "https:"
            return scheme + trimmed
        }
        if (trimmed.startsWith("/") && origin.isNotEmpty()) {
            return origin + trimmed
        }
        val dir = base.substringBefore('#').substringBefore('?').substringBeforeLast('/') + "/"
        return dir + trimmed
    }

    fun hashOf(embed: String): String {
        val m = HASH_PATTERN.matcher(embed)
        return if (m.find()) m.group(1).orEmpty() else ""
    }
}

private class InMemoryCookieJar : CookieJar {
    private val store = ConcurrentHashMap<String, ConcurrentHashMap<String, Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val hostMap = store.getOrPut(url.host) { ConcurrentHashMap() }
        for (c in cookies) {
            hostMap["${c.name}|${c.path}"] = c
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val result = ArrayList<Cookie>()
        for (map in store.values) {
            val it = map.entries.iterator()
            while (it.hasNext()) {
                val cookie = it.next().value
                if (cookie.expiresAt < now) {
                    it.remove()
                } else if (cookie.matches(url)) {
                    result.add(cookie)
                }
            }
        }
        return result
    }

    fun clear() {
        store.clear()
    }
}

private class NgonTVDns : Dns {
    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }
    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        val cached = cache[hostname]
        if (cached != null && now - cached.first < 5 * 60_000L && cached.second.isNotEmpty()) {
            return cached.second
        }

        val sys = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull().orEmpty()
        val v4 = sys.filterIsInstance<Inet4Address>()
        if (v4.isNotEmpty()) {
            val ordered = v4 + sys.filterNot { it is Inet4Address }
            cache[hostname] = now to ordered
            return ordered
        }

        // DoH fallback when ISP DNS blocks ngontv.com / stream CDNs
        for (dohBase in listOf(
            "https://cloudflare-dns.com/dns-query",
            "https://dns.google/resolve"
        )) {
            val resolved = queryDoh(dohBase, hostname)
            if (resolved.isNotEmpty()) {
                cache[hostname] = now to resolved
                return resolved
            }
        }

        if (sys.isNotEmpty()) return sys
        throw UnknownHostException("Unable to resolve host $hostname")
    }

    private fun queryDoh(base: String, hostname: String): List<InetAddress> {
        return runCatching {
            val url = "$base?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .build()
            dohClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val body = resp.body?.string() ?: return@use emptyList()
                val arr = JSONObject(body).optJSONArray("Answer") ?: return@use emptyList()
                val list = ArrayList<InetAddress>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optInt("type") == 1) {
                        val ip = obj.optString("data").trim()
                        if (ip.isNotEmpty()) {
                            runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { list.add(it) }
                        }
                    }
                }
                list
            }
        }.getOrDefault(emptyList())
    }
}

private data class NgonTVStreamBundle(
    val playlistText: String,
    val baseUrl: String,
    val hashes: List<String>,
    val via: String,
    val stripPng: Boolean,
    val keyToken: String? = null,
    val keyStreamHost: String? = null
)

private data class NgonTVServerInfo(
    val index: String,
    val label: String
)

private data class NgonTVDecodedSource(
    val file: String,
    val label: String,
    val type: String,
    val token: String?,
    val streamUrl: String?
)

private data class NgonTVSubTrack(
    val label: String,
    val file: String
)

/**
 * Proxy HTTP cục bộ trên 127.0.0.1 dùng OkHttp HTTP/2:
 *  - Giữ Referer/Origin và giao thức HTTP/2 để vượt 403 trên StreamC & StreamVSMov.
 *  - Giải mã playlist #ENC-AESGCM / #EXT-X-B65 (StreamC).
 *  - Gỡ bỏ header PNG giả + padding 0xFF trước gói tin MPEG-TS (StreamVSMov .png & StreamC .png).
 *  - Hỗ trợ chèn header token & đổi host /key (nguonstream.top) khi JWPlayer source có trường token.
 */
private object NgonTVLocalProxy {
    private sealed class ProxyEntry {
        class InlinePlaylist(val body: ByteArray) : ProxyEntry()
        class RemotePlaylist(
            val url: String,
            val embed: String,
            val hashes: List<String>,
            val stripPng: Boolean,
            val keyToken: String?,
            val keyStreamHost: String?
        ) : ProxyEntry()

        class RemoteSegment(
            val url: String,
            val embed: String,
            val forceMime: String,
            val stripPng: Boolean,
            val extraHeaders: Map<String, String> = emptyMap()
        ) : ProxyEntry()
    }

    private val seq = AtomicLong(0)
    private val pool = Executors.newCachedThreadPool()
    private val entries = Collections.synchronizedMap(
        object : LinkedHashMap<String, ProxyEntry>(1024, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProxyEntry>?): Boolean =
                size > 60_000
        }
    )

    private var server: ServerSocket? = null
    private var listenPort: Int = -1

    @Volatile
    private var cachedClient: OkHttpClient? = null

    fun client(dns: Dns = NgonTVDns()): OkHttpClient {
        cachedClient?.let { return it }
        return synchronized(this) {
            cachedClient ?: app.baseClient.newBuilder()
                .dns(dns)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
                .also { cachedClient = it }
        }
    }

    private val URI_ATTR_PATTERN = Pattern.compile("""URI="([^"]+)"""")

    @Synchronized
    private fun ensureStarted(): Int {
        val current = server
        if (current != null && !current.isClosed && listenPort > 0) return listenPort
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        server = ss
        listenPort = ss.localPort
        Thread {
            while (!ss.isClosed) {
                val clientSock = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                pool.execute { handle(clientSock) }
            }
        }.apply {
            name = "NgonTV-LocalProxy"
            isDaemon = true
        }.start()
        return listenPort
    }

    fun registerPlaylist(
        rawPlaylist: String,
        baseUrl: String,
        embed: String,
        hashes: List<String>,
        stripPng: Boolean,
        keyToken: String? = null,
        keyStreamHost: String? = null
    ): String {
        val port = ensureStarted()
        val rewritten = rewritePlaylist(
            rawPlaylist,
            baseUrl,
            embed,
            hashes,
            stripPng,
            keyToken,
            keyStreamHost,
            port
        )
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = ProxyEntry.InlinePlaylist(rewritten.toByteArray(Charsets.UTF_8))
        return "http://127.0.0.1:$port/$id"
    }

    private fun registerRemotePlaylist(
        url: String,
        embed: String,
        hashes: List<String>,
        stripPng: Boolean,
        keyToken: String?,
        keyStreamHost: String?,
        port: Int
    ): String {
        val id = "pl_${seq.incrementAndGet()}.m3u8"
        entries[id] = ProxyEntry.RemotePlaylist(url, embed, hashes, stripPng, keyToken, keyStreamHost)
        return "http://127.0.0.1:$port/$id"
    }

    private fun registerSegment(
        url: String,
        embed: String,
        forceMime: String,
        ext: String,
        stripPng: Boolean,
        port: Int,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val id = "seg_${seq.incrementAndGet()}.$ext"
        entries[id] = ProxyEntry.RemoteSegment(url, embed, forceMime, stripPng, extraHeaders)
        return "http://127.0.0.1:$port/$id"
    }

    private fun detectSegMimeAndExt(url: String): Pair<String, String> {
        val clean = url.substringBefore('#').substringBefore('?').lowercase()
        return when {
            clean.endsWith(".m4s") || clean.endsWith(".mp4") -> "video/mp4" to "m4s"
            clean.endsWith(".aac") -> "audio/aac" to "aac"
            clean.endsWith(".vtt") -> "text/vtt; charset=utf-8" to "vtt"
            clean.endsWith(".key") || clean.contains("/key") -> "application/octet-stream" to "key"
            else -> "video/mp2t" to "ts"
        }
    }

    private fun replaceUriAttr(
        line: String,
        transform: (String) -> String
    ): String {
        val m = URI_ATTR_PATTERN.matcher(line)
        val sb = StringBuffer()
        while (m.find()) {
            val rawUri = m.group(1) ?: ""
            val replacement = """URI="${transform(rawUri)}""""
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement))
        }
        m.appendTail(sb)
        return sb.toString()
    }

    private fun rewriteKeyUri(rawAbs: String, keyStreamHost: String?): String {
        if (keyStreamHost.isNullOrBlank()) return rawAbs
        val hostBase = keyStreamHost.trimEnd('/')
        return if (!rawAbs.contains(hostBase, ignoreCase = true) && rawAbs.contains("/key", ignoreCase = true)) {
            rawAbs.replace(Regex("""https?://[^/]+/key""", RegexOption.IGNORE_CASE), "$hostBase/key")
        } else {
            rawAbs
        }
    }

    private fun rewritePlaylist(
        text: String,
        baseUrl: String,
        embed: String,
        hashes: List<String>,
        stripPng: Boolean,
        keyToken: String?,
        keyStreamHost: String?,
        port: Int
    ): String {
        val lines = text.trimStart('\uFEFF').lines()
        val out = StringBuilder(text.length + 512)
        var nextIsVariant = false

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> out.append('\n')

                trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) -> {
                    if (trimmed.contains("URI=\"")) {
                        val replaced = replaceUriAttr(trimmed) { raw ->
                            val abs = NgonTVCrypto.resolveUrl(baseUrl, raw)
                            registerRemotePlaylist(abs, embed, hashes, stripPng, keyToken, keyStreamHost, port)
                        }
                        out.append(replaced).append('\n')
                    } else {
                        nextIsVariant = true
                        out.append(trimmed).append('\n')
                    }
                }

                trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    val replaced = replaceUriAttr(trimmed) { raw ->
                        val abs = NgonTVCrypto.resolveUrl(baseUrl, raw)
                        when {
                            trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ->
                                registerRemotePlaylist(abs, embed, hashes, stripPng, keyToken, keyStreamHost, port)

                            trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) ->
                                registerSegment(abs, embed, "video/mp4", "mp4", stripPng, port)

                            else -> {
                                val targetKeyUrl = rewriteKeyUri(abs, keyStreamHost)
                                val extra = if (!keyToken.isNullOrBlank()) mapOf("token" to keyToken) else emptyMap()
                                registerSegment(targetKeyUrl, embed, "application/octet-stream", "key", false, port, extra)
                            }
                        }
                    }
                    out.append(replaced).append('\n')
                }

                trimmed.startsWith("#") -> out.append(trimmed).append('\n')

                else -> {
                    val abs = NgonTVCrypto.resolveUrl(baseUrl, trimmed)
                    val proxied = if (nextIsVariant) {
                        nextIsVariant = false
                        registerRemotePlaylist(abs, embed, hashes, stripPng, keyToken, keyStreamHost, port)
                    } else {
                        val (mime, ext) = detectSegMimeAndExt(abs)
                        val lowerNoQuery = abs.substringBefore('?').lowercase()
                        val isImageMask = lowerNoQuery.endsWith(".png") ||
                            lowerNoQuery.endsWith(".jpg") ||
                            lowerNoQuery.endsWith(".jpeg") ||
                            lowerNoQuery.endsWith(".webp")
                        registerSegment(abs, embed, mime, ext, stripPng || isImageMask, port)
                    }
                    out.append(proxied).append('\n')
                }
            }
        }
        return out.toString()
    }

    fun fetchTextWithHttp2(
        url: String,
        embed: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<Int, String>? {
        val origin = NgonTVCrypto.originOf(embed)
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", NGONTV_UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
        if (embed.isNotBlank()) reqBuilder.header("Referer", embed)
        if (origin.isNotBlank()) reqBuilder.header("Origin", origin)
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        return runCatching {
            client().newCall(reqBuilder.build()).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
        }.getOrNull()
    }

    fun postJsonWithHttp2(
        url: String,
        jsonBody: String,
        embed: String
    ): Pair<Int, String>? {
        val origin = NgonTVCrypto.originOf(embed)
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
            .header("User-Agent", NGONTV_UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
            .apply {
                if (origin.isNotBlank()) header("Origin", origin)
                if (embed.isNotBlank()) header("Referer", embed)
            }
            .build()

        return runCatching {
            client().newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
        }.getOrNull()
    }

    fun probeFirstSegment(playlistText: String, baseUrl: String, embed: String): Boolean {
        if (playlistText.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return true
        val firstSeg = playlistText.lines()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return false

        val abs = NgonTVCrypto.resolveUrl(baseUrl, firstSeg)
        val origin = NgonTVCrypto.originOf(embed)
        val referers = listOf(embed, if (origin.isNotBlank()) "$origin/" else "")
            .filter { it.isNotBlank() }
            .distinct()

        for (ref in referers) {
            val req = Request.Builder()
                .url(abs)
                .header("User-Agent", NGONTV_UA)
                .header("Accept", "*/*")
                .header("Referer", ref)
                .apply { if (origin.isNotBlank()) header("Origin", origin) }
                .header("Range", "bytes=0-63")
                .build()

            val ok = runCatching {
                client().newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body ?: return@use false
                    val buf = ByteArray(64)
                    val n = body.byteStream().read(buf)
                    if (n <= 0) return@use false
                    val head = String(buf, 0, n, Charsets.UTF_8).trimStart()
                    !head.startsWith("<!doctype", ignoreCase = true) &&
                        !head.startsWith("<html", ignoreCase = true)
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun findTsStripOffset(buf: ByteArray, len: Int): Int {
        if (len < 16) return 0
        val isPng = buf[0] == 0x89.toByte() &&
            buf[1] == 0x50.toByte() &&
            buf[2] == 0x4E.toByte() &&
            buf[3] == 0x47.toByte()
        if (!isPng) return 0

        if (len > 377) {
            val limit = len - 377
            for (i in 8..limit) {
                if (buf[i] == 0x47.toByte() &&
                    buf[i + 188] == 0x47.toByte() &&
                    buf[i + 376] == 0x47.toByte()
                ) {
                    return i
                }
            }
        } else if (len > 189) {
            val limit = len - 189
            for (i in 8..limit) {
                if (buf[i] == 0x47.toByte() && buf[i + 188] == 0x47.toByte()) {
                    return i
                }
            }
        }

        val iendLimit = len - 8
        for (i in 8..iendLimit) {
            if (buf[i] == 0x49.toByte() &&
                buf[i + 1] == 0x45.toByte() &&
                buf[i + 2] == 0x4E.toByte() &&
                buf[i + 3] == 0x44.toByte()
            ) {
                var pos = i + 8
                while (pos < len && buf[pos] == 0xFF.toByte()) {
                    pos++
                }
                if (pos < len) return pos
            }
        }
        return 0
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            var rangeHeader: String? = null
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                val colon = h.indexOf(':')
                if (colon > 0) {
                    val key = h.substring(0, colon).trim()
                    if (key.equals("Range", ignoreCase = true)) {
                        rangeHeader = h.substring(colon + 1).trim()
                    }
                }
            }

            val reqParts = requestLine.split(" ")
            val method = reqParts.getOrNull(0)?.uppercase() ?: "GET"
            val id = reqParts.getOrNull(1)?.trimStart('/')?.substringBefore('?')
            val entry = id?.let { entries[it] }
            val out = socket.getOutputStream()

            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            when (entry) {
                is ProxyEntry.InlinePlaylist -> {
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${entry.body.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(entry.body)
                    out.flush()
                }

                is ProxyEntry.RemotePlaylist -> {
                    val fetched = fetchTextWithHttp2(entry.url, entry.embed)
                    if (fetched == null || fetched.first !in 200..299) {
                        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                    var body = fetched.second
                    if (body.contains("#ENC-AESGCM") || body.contains("#EXT-X-B65")) {
                        var decoded: String? = null
                        for (h in entry.hashes) {
                            val candidate = runCatching { NgonTVCrypto.decryptPlaylist(body, h) }.getOrNull()
                            if (NgonTVCrypto.looksLikePlaylist(candidate)) {
                                decoded = candidate
                                break
                            }
                        }
                        if (decoded == null) {
                            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                            return
                        }
                        body = decoded
                    }
                    if (!NgonTVCrypto.looksLikePlaylist(body)) {
                        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }
                    val rewrittenBytes = rewritePlaylist(
                        body,
                        entry.url,
                        entry.embed,
                        entry.hashes,
                        entry.stripPng,
                        entry.keyToken,
                        entry.keyStreamHost,
                        ensureStarted()
                    ).toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${rewrittenBytes.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(rewrittenBytes)
                    out.flush()
                }

                is ProxyEntry.RemoteSegment -> {
                    relaySegment(entry, method, rangeHeader, out)
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun relaySegment(
        entry: ProxyEntry.RemoteSegment,
        method: String,
        rangeHeader: String?,
        out: java.io.OutputStream
    ) {
        val origin = NgonTVCrypto.originOf(entry.embed)
        val referers = listOf(entry.embed, if (origin.isNotBlank()) "$origin/" else "")
            .filter { it.isNotBlank() }
            .distinct()

        for (i in referers.indices) {
            val req = Request.Builder()
                .url(entry.url)
                .apply {
                    if (method == "HEAD") head() else get()
                    header("User-Agent", NGONTV_UA)
                    header("Accept", "*/*")
                    header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
                    header("Referer", referers[i])
                    if (origin.isNotBlank()) header("Origin", origin)
                    entry.extraHeaders.forEach { (k, v) -> header(k, v) }
                    if (!rangeHeader.isNullOrBlank() && !entry.stripPng) header("Range", rangeHeader)
                }
                .build()

            val resp = try {
                client().newCall(req).execute()
            } catch (_: Exception) {
                null
            } ?: continue

            resp.use { r ->
                if (r.code == 403 && i < referers.lastIndex) {
                    return@use
                }
                if (r.code !in 200..299) {
                    out.write("HTTP/1.1 ${r.code} Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val body = r.body
                val upstreamLen = body?.contentLength() ?: -1L

                if (method == "HEAD" || body == null) {
                    val hdr = StringBuilder()
                        .append("HTTP/1.1 200 OK\r\n")
                        .append("Content-Type: ").append(entry.forceMime).append("\r\n")
                        .append("Access-Control-Allow-Origin: *\r\n")
                    if (upstreamLen >= 0 && !entry.stripPng) {
                        hdr.append("Content-Length: ").append(upstreamLen).append("\r\n")
                    }
                    hdr.append("Connection: close\r\n\r\n")
                    out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                body.byteStream().use { input ->
                    if (entry.stripPng && rangeHeader.isNullOrBlank()) {
                        val headBuf = ByteArray(4096)
                        var headRead = 0
                        while (headRead < headBuf.size) {
                            val n = input.read(headBuf, headRead, headBuf.size - headRead)
                            if (n <= 0) break
                            headRead += n
                        }
                        val stripOff = findTsStripOffset(headBuf, headRead)
                        val adjustedLen = if (upstreamLen >= 0L) (upstreamLen - stripOff).coerceAtLeast(0L) else -1L
                        val hdr = StringBuilder()
                            .append("HTTP/1.1 200 OK\r\n")
                            .append("Content-Type: ").append(entry.forceMime).append("\r\n")
                            .append("Access-Control-Allow-Origin: *\r\n")
                        if (adjustedLen >= 0L) {
                            hdr.append("Content-Length: ").append(adjustedLen).append("\r\n")
                        }
                        hdr.append("Connection: close\r\n\r\n")
                        out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                        if (headRead > stripOff) {
                            out.write(headBuf, stripOff, headRead - stripOff)
                        }
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                        return
                    } else {
                        val statusText = if (r.code == 206) "Partial Content" else "OK"
                        val hdr = StringBuilder()
                            .append("HTTP/1.1 ").append(r.code).append(' ').append(statusText).append("\r\n")
                            .append("Content-Type: ").append(entry.forceMime).append("\r\n")
                            .append("Access-Control-Allow-Origin: *\r\n")
                        r.header("Content-Range")?.let { hdr.append("Content-Range: ").append(it).append("\r\n") }
                        r.header("Accept-Ranges")?.let { hdr.append("Accept-Ranges: ").append(it).append("\r\n") }
                        if (upstreamLen >= 0) hdr.append("Content-Length: ").append(upstreamLen).append("\r\n")
                        hdr.append("Connection: close\r\n\r\n")
                        out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                        return
                    }
                }
            }
        }

        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }
}

class NgonTVProvider : MainAPI() {
    override var mainUrl = "https://ngontv.com"
    override var name = "NgonTV"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    private val cookieJar = InMemoryCookieJar()
    private val dns = NgonTVDns()
    private val primeLock = Any()

    private val httpClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .dns(dns)
            .cookieJar(cookieJar)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    companion object {
        @Volatile
        var appContext: Context? = null

        private const val GRAB_ORIGIN = "https://grab.ngontv.com"
        private val YEAR_PATTERN = Pattern.compile("""\b(19\d{2}|20\d{2})\b""")
        private val NUMBER_PATTERN = Pattern.compile("""(\d+)""")
        private val KEY_PATTERN = Pattern.compile("""(?:key\s*:\s*|npPhim\.setKey\s*\()\s*['"]([^'"]+)['"]""")
        private val FID_PATTERN = Pattern.compile("""['"]?fid['"]?\s*:\s*(\d+)""")
        private val TIME_PATTERN = Pattern.compile("""['"]?time['"]?\s*:\s*(\d+)""")
        private val FROM_EMBED_URL_PATTERN = Pattern.compile("""var\s+url\s*=\s*['"]([^'"]*fromEmbed=1[^'"]*)['"]""")
        private val B64_SOURCE_PATTERN = Pattern.compile("""var\s+v[0-9a-fA-F]+\s*=\s*['"]([A-Za-z0-9+/=]{20,})['"]""")
        private val TRACKS_ARRAY_PATTERN = Pattern.compile("""tracks\s*:\s*(\[\s*\{.*?\}\s*\])""", Pattern.DOTALL)
        private val STREAM_BOOTSTRAP_PATTERN = Pattern.compile(
            """<script\s+id="stream-bootstrap"[^>]*>(.*?)</script>""",
            Pattern.DOTALL
        )
        private val DATA_OBF_PATTERN = Pattern.compile("""data-obf="([^"]+)"""")
        private val M3U8_SCAN_PATTERN = Pattern.compile("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
        private val MP4_SCAN_PATTERN = Pattern.compile("""https?://[^\s"'<>\\]+\.mp4[^\s"'<>\\]*""")
        private val IFRAME_SRC_PATTERN = Pattern.compile("""<iframe[^>]+src=["']([^"']+)["']""", Pattern.CASE_INSENSITIVE)
    }

    override val mainPage = mainPageOf(
        "/tuy-chon/phim-hot.html?ft=ho&ho=1" to "Phim Hot",
        "/tuy-chon/phim-moi.html?ft=ne&ne=1" to "Phim Mới",
        "/tuy-chon/phim-le.html?ft=ty&ty=1" to "Phim Lẻ",
        "/tuy-chon/phim-bo.html?ft=ty&ty=2" to "Phim Bộ",
        "/phim-chieu-rap-c18.html" to "Phim Chiếu Rạp",
        "/phim-hoat-hinh-c7.html" to "Phim Hoạt Hình",
        "/phim-hanh-dong-c3.html" to "Hành Động",
        "/phim-tam-ly-tinh-cam-c5.html" to "Tâm Lý - Tình Cảm",
        "/phim-kinh-di-c9.html" to "Kinh Dị",
        "/phim-co-trang-c14.html" to "Cổ Trang"
    )

    private fun absUrl(href: String): String {
        val h = href.trim()
        if (h.isEmpty()) return ""
        if (h.startsWith("http://", true) || h.startsWith("https://", true)) return h
        if (h.startsWith("//")) return "https:$h"
        val path = if (h.startsWith("/")) h else "/$h"
        return "$mainUrl$path"
    }

    private fun firstGroup(pattern: Pattern, text: String): String? {
        val m = pattern.matcher(text)
        return if (m.find()) m.group(1) else null
    }

    private fun parseYear(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        return firstGroup(YEAR_PATTERN, text)?.toIntOrNull()
    }

    private fun isNpCheckerResponse(finalUrl: String, html: String): Boolean {
        return finalUrl.contains("/site/site/embed", ignoreCase = true) ||
            html.contains("<title>NP Checker</title>", ignoreCase = true)
    }

    private fun primeSession(forceClear: Boolean = false) {
        synchronized(primeLock) {
            if (forceClear) cookieJar.clear()
            repeat(2) { attempt ->
                val req = Request.Builder()
                    .url("$mainUrl/")
                    .header("User-Agent", NGONTV_UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
                    .build()
                runCatching {
                    httpClient.newCall(req).execute().use { resp ->
                        val fUrl = resp.request.url.toString()
                        val body = resp.body?.string().orEmpty()
                        if (!isNpCheckerResponse(fUrl, body) && body.length > 5000) {
                            NgonTVLog.logAndCopy("Session", "NP Checker primed OK (step=${attempt + 1})")
                            return
                        }
                    }
                }
            }
        }
    }

    private fun fetchHtml(url: String, referer: String = "$mainUrl/"): String {
        for (attempt in 0..1) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", NGONTV_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
                .apply { if (referer.isNotBlank()) header("Referer", referer) }
                .build()

            val (finalUrl, html) = httpClient.newCall(req).execute().use { resp ->
                resp.request.url.toString() to (resp.body?.string().orEmpty())
            }

            if (!isNpCheckerResponse(finalUrl, html)) {
                return html
            }
            if (attempt == 0) {
                NgonTVLog.logAndCopy("NP Checker", "Detected session gate on $url -> priming...")
                primeSession()
            } else {
                return html
            }
        }
        return ""
    }

    private fun postAjax(
        url: String,
        formParams: Map<String, String>,
        referer: String,
        origin: String = mainUrl
    ): String {
        for (attempt in 0..1) {
            val formBuilder = FormBody.Builder()
            formParams.forEach { (k, v) -> formBuilder.add(k, v) }
            val req = Request.Builder()
                .url(url)
                .post(formBuilder.build())
                .header("User-Agent", NGONTV_UA)
                .header("Accept", "application/json, text/javascript, */*; q=0.01")
                .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", referer)
                .header("Origin", origin)
                .build()

            val (finalUrl, body) = httpClient.newCall(req).execute().use { resp ->
                resp.request.url.toString() to (resp.body?.string().orEmpty())
            }

            if (!isNpCheckerResponse(finalUrl, body)) {
                return body
            }
            if (attempt == 0) {
                primeSession()
            } else {
                return body
            }
        }
        return ""
    }

    private fun normalizeTitle(raw: String): String {
        return raw.replace(Regex("""\s+"""), " ")
            .replace(Regex("""\s+-\s+"""), " - ")
            .trim()
    }

    private fun parseCard(item: Element): SearchResponse? {
        val imgAnchor = item.selectFirst(".img-item-file-index a[href]")
        val titleAnchor = item.selectFirst(".info-item-file-index h3 a[href]") ?: item.selectFirst("h3 a[href]")
        val href = titleAnchor?.attr("href")?.takeIf { it.isNotBlank() }
            ?: imgAnchor?.attr("href")?.takeIf { it.isNotBlank() }
            ?: return null
        val url = absUrl(href)
        if (url.isBlank()) return null

        val h3Text = normalizeTitle(titleAnchor?.text().orEmpty())
        val attrTitle = normalizeTitle(imgAnchor?.attr("title").orEmpty())
        val title = h3Text.ifBlank { attrTitle }.ifBlank { return null }

        val imgEl = item.selectFirst(".img-item-file-index img, img")
        val poster = imgEl?.let {
            it.attr("data-src").trim().ifBlank { it.attr("src").trim() }
        }?.let { if (it.startsWith("//")) "https:$it" else if (it.startsWith("/")) absUrl(it) else it }
            ?.takeIf { it.startsWith("http", true) }

        val yearText = item.selectFirst(".description a[href*='ft=ye']")?.text()
            ?: item.selectFirst(".description")?.text()
        val year = parseYear(yearText)

        val epText = item.selectFirst("p.episode")?.text()?.trim().orEmpty()
        val currentEp = firstGroup(NUMBER_PATTERN, item.selectFirst("p.episode span.current-episode")?.text().orEmpty())?.toIntOrNull()
        val isSeries = epText.isNotBlank() && !epText.equals("Full", ignoreCase = true)

        return if (isSeries) {
            newAnimeSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                if (currentEp != null) addSub(currentEp)
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun parseCards(container: Element?): List<SearchResponse> {
        if (container == null) return emptyList()
        val list = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (card in container.select("div.item-file-index")) {
            val sr = parseCard(card) ?: continue
            if (seen.add(sr.url)) {
                list.add(sr)
            }
        }
        return list
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val basePath = request.data.trim()
        val sep = if (basePath.contains("?")) "&" else "?"
        val url = if (page <= 1) "$mainUrl$basePath" else "$mainUrl$basePath${sep}page=$page"

        return try {
            val html = fetchHtml(url, "$mainUrl/")
            val doc = Jsoup.parse(html, url)
            val list = parseCards(doc)
            val hasNext = doc.selectFirst("ul.Pager li.page a[href*='page=${page + 1}']") != null ||
                doc.selectFirst("ul.Pager li.next:not(.hidden) a") != null
            NgonTVLog.logAndCopy("getMainPage", "${request.name} (p=$page) -> ${list.size} phim, hasNext=$hasNext")
            newHomePageResponse(request.name, list, hasNext = hasNext)
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            NgonTVLog.logAndCopy("getMainPage Error", "${request.name} p=$page: ${e.message}")
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val searchUrl = "$mainUrl/tim-kiem.html?q=$encoded"
        return try {
            val html = fetchHtml(searchUrl, "$mainUrl/")
            val doc = Jsoup.parse(html, searchUrl)
            val list = parseCards(doc)
            NgonTVLog.logAndCopy("Search", "'$q' -> ${list.size} kết quả")
            list
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            NgonTVLog.logAndCopy("Search Error", "'$q': ${e.message}")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val inputUrl = absUrl(url)
        return try {
            val firstHtml = fetchHtml(inputUrl, "$mainUrl/")
            val firstDoc = Jsoup.parse(firstHtml, inputUrl)

            // Nếu người dùng mở trực tiếp link /xem-phim/... hãy tìm link trang chi tiết hoặc đọc trực tiếp
            val isDirectWatchUrl = inputUrl.contains("/xem-phim/", ignoreCase = true)
            val detailLinkFromWatch = if (isDirectWatchUrl) {
                firstDoc.selectFirst(".bread-crumb a[href*='-f']:not([href*='/xem-phim/']), h1 a[href*='-f'], h2 a[href*='-f']")
                    ?.attr("href")?.let { absUrl(it) }
            } else null

            val detailUrl = detailLinkFromWatch ?: inputUrl
            val doc = if (detailLinkFromWatch != null && detailLinkFromWatch != inputUrl) {
                Jsoup.parse(fetchHtml(detailLinkFromWatch, inputUrl), detailLinkFromWatch)
            } else {
                firstDoc
            }

            val viTitle = normalizeTitle(
                doc.selectFirst("h1.title-2, h1.title-1, h1")?.text().orEmpty()
            ).ifBlank {
                normalizeTitle(doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty())
            }.ifBlank { return null }

            val enTitle = normalizeTitle(doc.selectFirst("p.subname")?.text().orEmpty())
            val displayTitle = if (enTitle.isNotBlank() && !viTitle.contains(enTitle, ignoreCase = true)) {
                "$viTitle - $enTitle"
            } else {
                viTitle
            }

            val poster = doc.selectFirst(".height-standard img, .img-detail img")?.let {
                it.attr("data-src").trim().ifBlank { it.attr("src").trim() }
            }?.takeIf { it.startsWith("http", true) }
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.startsWith("http", true) }

            val plotEl = doc.selectFirst(".detail-film-desc")
            val plot = plotEl?.text()
                ?.replace(Regex("""\s*(?:Xem thêm|Thu gọn)\s*$"""), "")
                ?.trim()
                ?.ifBlank { null }
                ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

            var year: Int? = null
            var statusText = ""
            val tags = mutableListOf<String>()

            for (p in doc.select(".infor-movie p")) {
                val rawText = p.text().trim()
                val low = rawText.lowercase()
                when {
                    low.startsWith("thể loại") -> {
                        p.select("a").forEach { a ->
                            val t = a.text().trim()
                            if (t.isNotEmpty() && !tags.contains(t)) tags.add(t)
                        }
                    }
                    low.startsWith("quốc gia") -> {
                        p.select("a").forEach { a ->
                            val t = a.text().trim()
                            if (t.isNotEmpty() && !tags.contains(t)) tags.add(t)
                        }
                    }
                    low.startsWith("năm") -> {
                        year = parseYear(rawText)
                    }
                    low.startsWith("đang phát") -> {
                        statusText = rawText
                    }
                }
            }
            if (year == null) {
                year = parseYear(enTitle) ?: parseYear(viTitle)
            }

            val recommendations = parseCards(doc.selectFirst("div.list-other-movie"))

            val watchUrl = if (isDirectWatchUrl && detailLinkFromWatch == null) {
                inputUrl
            } else {
                doc.selectFirst("a.watch-movie[href*='/xem-phim/']")?.attr("href")?.let { absUrl(it) }
                    ?: doc.selectFirst("div.film-episodes a.episodeLink[href]")?.attr("href")?.let { absUrl(it) }
                    ?: doc.selectFirst("a[href*='/xem-phim/']")?.attr("href")?.let { absUrl(it) }
            }

            val episodeLinks = mutableListOf<Pair<String, String>>()
            if (!watchUrl.isNullOrBlank()) {
                val watchDoc = if (watchUrl == inputUrl && isDirectWatchUrl) {
                    firstDoc
                } else {
                    Jsoup.parse(fetchHtml(watchUrl, detailUrl), watchUrl)
                }
                val seenEpUrls = HashSet<String>()
                for (a in watchDoc.select("div.film-episodes a.episodeLink[href]")) {
                    val epUrl = absUrl(a.attr("href"))
                    val epLabel = a.text().trim().ifBlank { "Full" }
                    if (epUrl.isNotBlank() && seenEpUrls.add(epUrl)) {
                        episodeLinks.add(epLabel to epUrl)
                    }
                }
            }

            val isAnime = tags.any {
                it.contains("hoạt hình", ignoreCase = true) || it.contains("anime", ignoreCase = true)
            }

            val isSeries = episodeLinks.size > 1 ||
                statusText.contains("tập", ignoreCase = true) ||
                (episodeLinks.size == 1 && !episodeLinks[0].second.contains("-full-", ignoreCase = true))

            if (isSeries && episodeLinks.isNotEmpty()) {
                val episodes = episodeLinks.mapIndexed { idx, (label, epUrl) ->
                    val epNum = firstGroup(NUMBER_PATTERN, label)?.toIntOrNull() ?: (idx + 1)
                    val epName = if (label.matches(Regex("""^\d+$"""))) "Tập $label" else label
                    newEpisode(epUrl) {
                        this.name = epName
                        this.episode = epNum
                        this.season = 1
                    }
                }
                val tvType = if (isAnime) TvType.Anime else TvType.TvSeries
                NgonTVLog.logAndCopy("load", "Series: $displayTitle ($year) | episodes=${episodes.size}")
                newTvSeriesLoadResponse(displayTitle, detailUrl, tvType, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    if (tags.isNotEmpty()) this.tags = tags
                    if (recommendations.isNotEmpty()) this.recommendations = recommendations
                }
            } else {
                val singleWatchData = episodeLinks.firstOrNull()?.second ?: watchUrl ?: detailUrl
                NgonTVLog.logAndCopy("load", "Movie: $displayTitle ($year) | watch=$singleWatchData")
                newMovieLoadResponse(displayTitle, detailUrl, TvType.Movie, singleWatchData) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    if (tags.isNotEmpty()) this.tags = tags
                    if (recommendations.isNotEmpty()) this.recommendations = recommendations
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            NgonTVLog.logAndCopy("load Error", "$inputUrl -> ${e.message}")
            null
        }
    }

    // =========================================================================
    // TRÍCH XUẤT LUỒNG PHÁT (ngontv.com -> grab.ngontv.com -> VSM / StreamC / HLS)
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        NgonTVLog.reset()
        val watchUrl = absUrl(data)
        NgonTVLog.logAndCopy("LoadLinks Start", "WatchUrl: $watchUrl")
        if (watchUrl.isBlank()) return false

        val emittedUrls = Collections.synchronizedSet(HashSet<String>())
        val seenSubs = Collections.synchronizedSet(HashSet<String>())
        val seenInnerEmbeds = Collections.synchronizedSet(HashSet<String>())
        val foundAny = AtomicBoolean(false)

        try {
            var watchHtml = fetchHtml(watchUrl, "$mainUrl/")
            if (watchHtml.isBlank()) {
                NgonTVLog.logAndCopy("LoadLinks Error", "Không tải được trang xem phim: $watchUrl")
                return false
            }

            // Nếu lỡ truyền URL trang chi tiết thay vì /xem-phim/, tự chuyển sang nút xem phim
            if (!watchUrl.contains("/xem-phim/", ignoreCase = true)) {
                val d = Jsoup.parse(watchHtml, watchUrl)
                val w = d.selectFirst("a.watch-movie[href*='/xem-phim/']")?.attr("href")?.let { absUrl(it) }
                if (!w.isNullOrBlank()) {
                    watchHtml = fetchHtml(w, watchUrl)
                }
            }

            val watchKey = firstGroup(KEY_PATTERN, watchHtml)
            val watchFid = firstGroup(FID_PATTERN, watchHtml)
            val watchTime = firstGroup(TIME_PATTERN, watchHtml)

            if (watchKey.isNullOrBlank() || watchFid.isNullOrBlank() || watchTime.isNullOrBlank()) {
                NgonTVLog.logAndCopy("Watch Parse Warn", "Thiếu fid/time/key trên $watchUrl -> thử quét trực tiếp")
                if (scanDirectStreams(watchHtml, watchUrl, "Direct", emittedUrls, callback)) {
                    foundAny.set(true)
                }
                return foundAny.get()
            }

            val ajaxRespText = postAjax(
                url = watchUrl,
                formParams = mapOf(
                    "fid" to watchFid,
                    "time" to watchTime,
                    "key" to watchKey,
                    "loadTime" to "0",
                    "indexL" to "0",
                    "indexSL" to "0"
                ),
                referer = watchUrl,
                origin = mainUrl
            )

            val ajaxObj = runCatching { JSONObject(ajaxRespText) }.getOrNull()
            val playerHtmlChunk = ajaxObj?.optString("html").orEmpty()
            val grabEmbedUrl = firstGroup(IFRAME_SRC_PATTERN, playerHtmlChunk)?.let {
                NgonTVCrypto.resolveUrl(watchUrl, it)
            }

            if (grabEmbedUrl.isNullOrBlank()) {
                NgonTVLog.logAndCopy("Player AJAX Fail", "Không thấy iframe embed: ${ajaxRespText.take(200)}")
                return false
            }

            NgonTVLog.logAndCopy("Grab Embed", grabEmbedUrl)
            val embedHtml = fetchGrabEmbed(grabEmbedUrl, "$mainUrl/")
            if (embedHtml.isBlank()) {
                NgonTVLog.logAndCopy("Grab Embed Fail", "Rỗng khi tải $grabEmbedUrl")
                return false
            }

            val embedDoc = Jsoup.parse(embedHtml, grabEmbedUrl)
            val servers = embedDoc.select("ul.listList li a.serverItem[data-index]")
                .mapNotNull { el ->
                    val idx = el.attr("data-index").trim()
                    val label = el.text().trim().ifBlank { "Server $idx" }
                    if (idx.isNotEmpty()) NgonTVServerInfo(idx, label) else null
                }
                .distinctBy { it.index }

            val firstServer = servers.firstOrNull { it.index == "0" }
                ?: servers.firstOrNull()
                ?: NgonTVServerInfo("0", "Server 1")

            val fromEmbedPath = firstGroup(FROM_EMBED_URL_PATTERN, embedHtml)
            val emFid = firstGroup(FID_PATTERN, embedHtml) ?: watchFid
            val emTime = firstGroup(TIME_PATTERN, embedHtml) ?: watchTime
            val emKey = firstGroup(KEY_PATTERN, embedHtml).orEmpty()

            val allServersToProcess = if (!fromEmbedPath.isNullOrBlank()) {
                listOf(firstServer) + servers.filter { it.index != firstServer.index }
            } else {
                listOf(firstServer)
            }
            val fromEmbedUrl = fromEmbedPath?.let { NgonTVCrypto.resolveUrl(grabEmbedUrl, it) }
            val grabOrigin = NgonTVCrypto.originOf(grabEmbedUrl).ifBlank { GRAB_ORIGIN }

            allServersToProcess.amap { sv ->
                try {
                    val svHtml = if (sv.index == firstServer.index) {
                        embedHtml
                    } else {
                        val svResp = postAjax(
                            url = fromEmbedUrl!!,
                            formParams = mapOf(
                                "fid" to emFid,
                                "time" to emTime,
                                "key" to emKey,
                                "loadTime" to "1",
                                "indexL" to sv.index,
                                "indexSL" to "0"
                            ),
                            referer = grabEmbedUrl,
                            origin = grabOrigin
                        )
                        val svJson = runCatching { JSONObject(svResp) }.getOrNull()
                        val chunk = svJson?.optString("html").orEmpty()
                        if (chunk.isBlank()) {
                            NgonTVLog.logAndCopy("Server ${sv.label} Empty", svResp.take(150))
                        }
                        chunk
                    }

                    if (svHtml.isNotBlank()) {
                        if (processServerHtml(
                                serverLabel = sv.label,
                                chunkHtml = svHtml,
                                embedUrl = grabEmbedUrl,
                                emittedUrls = emittedUrls,
                                seenSubs = seenSubs,
                                seenInnerEmbeds = seenInnerEmbeds,
                                subtitleCallback = subtitleCallback,
                                callback = callback
                            )
                        ) {
                            foundAny.set(true)
                        }
                    }
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    NgonTVLog.logAndCopy("Server ${sv.label} Err", "${e.message}")
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            NgonTVLog.logAndCopy("LoadLinks Error", "${e.javaClass.simpleName}: ${e.message}")
        }

        NgonTVLog.logAndCopy("LoadLinks Done", "Success=${foundAny.get()}, streams=${emittedUrls.size}")
        return foundAny.get()
    }

    private fun fetchGrabEmbed(url: String, referer: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", NGONTV_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
            .header("Referer", referer)
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                resp.body?.string().orEmpty()
            }
        }.getOrDefault("")
    }

    private fun extractDecodedSources(html: String): List<NgonTVDecodedSource> {
        val out = mutableListOf<NgonTVDecodedSource>()
        val m = B64_SOURCE_PATTERN.matcher(html)
        while (m.find()) {
            val b64 = m.group(1) ?: continue
            val decoded = runCatching {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()?.trim() ?: continue
            if (!decoded.startsWith("[")) continue
            runCatching {
                val arr = JSONArray(decoded)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val file = obj.optString("file").replace("\\/", "/").trim()
                    if (!file.startsWith("http", true)) continue
                    out.add(
                        NgonTVDecodedSource(
                            file = file,
                            label = obj.optString("label").trim(),
                            type = obj.optString("type").trim(),
                            token = obj.optString("token").trim().takeIf { it.isNotEmpty() },
                            streamUrl = obj.optString("streamUrl").replace("\\/", "/").trim().takeIf { it.isNotEmpty() }
                        )
                    )
                }
            }
        }
        return out
    }

    private fun extractSubTracks(html: String): List<NgonTVSubTrack> {
        val out = mutableListOf<NgonTVSubTrack>()
        val m = TRACKS_ARRAY_PATTERN.matcher(html)
        if (!m.find()) return out
        val rawArr = m.group(1)?.replace("\\/", "/") ?: return out
        runCatching {
            val arr = JSONArray(rawArr)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val file = obj.optString("file").trim()
                if (!file.startsWith("http", true)) continue
                val label = obj.optString("label").trim().ifBlank { "VI" }
                out.add(NgonTVSubTrack(label, file))
            }
        }
        return out
    }

    private suspend fun processServerHtml(
        serverLabel: String,
        chunkHtml: String,
        embedUrl: String,
        emittedUrls: MutableSet<String>,
        seenSubs: MutableSet<String>,
        seenInnerEmbeds: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var added = false

        // 1. Nạp phụ đề đính kèm từ JWPlayer tracks (VTT / SRT)
        for (track in extractSubTracks(chunkHtml)) {
            if (seenSubs.add(track.file)) {
                subtitleCallback.invoke(SubtitleFile(track.label, track.file))
            }
        }

        // 2. Nạp nguồn phát Base64 JWPlayer (grab.ngontv.com/hls2, streamvsmov.com, nguonstream.top...)
        val decodedSources = extractDecodedSources(chunkHtml)
        for (src in decodedSources) {
            val fileUrl = src.file
            val isMp4 = src.type.equals("mp4", true) ||
                (fileUrl.contains(".mp4", true) && !fileUrl.contains(".m3u8", true))

            if (isMp4) {
                if (emittedUrls.add(fileUrl)) {
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "${this.name} - $serverLabel",
                            url = fileUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = embedUrl
                            this.quality = parseQualityLabel(src.label)
                            this.headers = mapOf("User-Agent" to NGONTV_UA, "Referer" to embedUrl)
                        }
                    )
                    NgonTVLog.logAndCopy("Stream Added", "$serverLabel (MP4) -> $fileUrl")
                    added = true
                }
                continue
            }

            // Kiểm tra nội dung M3U8: nếu có segment .png / AES-GCM / token /key -> đi qua NgonTVLocalProxy
            val fetched = NgonTVLocalProxy.fetchTextWithHttp2(fileUrl, embedUrl)
            val m3u8Body = fetched?.second.orEmpty()
            val needsProxy = !src.token.isNullOrBlank() ||
                m3u8Body.contains(".png", ignoreCase = true) ||
                m3u8Body.contains("#ENC-AESGCM", ignoreCase = true) ||
                m3u8Body.contains("#EXT-X-B65", ignoreCase = true)

            if (fetched != null && fetched.first in 200..299 && NgonTVCrypto.looksLikePlaylist(m3u8Body)) {
                if (needsProxy) {
                    val proxyUrl = NgonTVLocalProxy.registerPlaylist(
                        rawPlaylist = m3u8Body,
                        baseUrl = fileUrl,
                        embed = embedUrl,
                        hashes = emptyList(),
                        stripPng = m3u8Body.contains(".png", ignoreCase = true),
                        keyToken = src.token,
                        keyStreamHost = src.streamUrl ?: "https://nguonstream.top"
                    )
                    if (emittedUrls.add(proxyUrl)) {
                        callback.invoke(
                            newExtractorLink(
                                source = this.name,
                                name = "${this.name} - $serverLabel",
                                url = proxyUrl,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = embedUrl
                                this.quality = parseQualityLabel(src.label)
                            }
                        )
                        NgonTVLog.logAndCopy("Stream Added", "$serverLabel (Proxy-HLS) -> $fileUrl")
                        added = true
                    }
                } else {
                    if (emittedUrls.add(fileUrl)) {
                        callback.invoke(
                            newExtractorLink(
                                source = this.name,
                                name = "${this.name} - $serverLabel",
                                url = fileUrl,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = embedUrl
                                this.quality = parseQualityLabel(src.label)
                                this.headers = mapOf(
                                    "User-Agent" to NGONTV_UA,
                                    "Referer" to embedUrl,
                                    "Origin" to GRAB_ORIGIN
                                )
                            }
                        )
                        NgonTVLog.logAndCopy("Stream Added", "$serverLabel (HLS) -> $fileUrl")
                        added = true
                    }
                }
            }
        }

        if (added) return true

        // 3. Kiểm tra iframe bên trong (ví dụ embed12.streamc.xyz, embed13.streamc.xyz...)
        val iframeMatcher = IFRAME_SRC_PATTERN.matcher(chunkHtml)
        while (iframeMatcher.find()) {
            val rawSrc = iframeMatcher.group(1)?.trim() ?: continue
            val innerUrl = NgonTVCrypto.resolveUrl(embedUrl, rawSrc)
            if (!innerUrl.startsWith("http", true)) continue
            if (!seenInnerEmbeds.add(innerUrl)) continue

            if (innerUrl.contains("streamc", ignoreCase = true) || innerUrl.contains("embed.php?hash=", ignoreCase = true)) {
                NgonTVLog.logAndCopy("StreamC", "[$serverLabel] Extracting $innerUrl")
                for (tier in listOf("bootstrap", "data-obf", "scan", "webview")) {
                    val st = runCatching {
                        when (tier) {
                            "bootstrap" -> viaStreamCBootstrap(innerUrl)
                            "data-obf" -> viaStreamCDataObf(innerUrl)
                            "scan" -> viaScan(innerUrl)
                            else -> viaWebView(innerUrl)
                        }
                    }.onFailure {
                        if (it is java.util.concurrent.CancellationException) throw it
                        NgonTVLog.logAndCopy("StreamC $tier Err", "${it.javaClass.simpleName}: ${it.message?.take(120)}")
                    }.getOrNull()

                    if (st != null) {
                        val proxyUrl = NgonTVLocalProxy.registerPlaylist(
                            rawPlaylist = st.playlistText,
                            baseUrl = st.baseUrl,
                            embed = innerUrl,
                            hashes = st.hashes,
                            stripPng = st.stripPng
                        )
                        if (emittedUrls.add(proxyUrl)) {
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = "${this.name} - $serverLabel",
                                    url = proxyUrl,
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = innerUrl
                                    this.quality = Qualities.P1080.value
                                }
                            )
                            NgonTVLog.logAndCopy("Stream Added", "$serverLabel (StreamC/${st.via})")
                            return true
                        }
                    }
                }
            } else {
                val scanned = viaScan(innerUrl)
                if (scanned != null) {
                    val proxyUrl = NgonTVLocalProxy.registerPlaylist(
                        rawPlaylist = scanned.playlistText,
                        baseUrl = scanned.baseUrl,
                        embed = innerUrl,
                        hashes = scanned.hashes,
                        stripPng = scanned.stripPng
                    )
                    if (emittedUrls.add(proxyUrl)) {
                        callback.invoke(
                            newExtractorLink(
                                source = this.name,
                                name = "${this.name} - $serverLabel",
                                url = proxyUrl,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = innerUrl
                                this.quality = Qualities.Unknown.value
                            }
                        )
                        NgonTVLog.logAndCopy("Stream Added", "$serverLabel (Scan)")
                        return true
                    }
                }
                val extOk = runCatching {
                    loadExtractor(innerUrl, embedUrl, subtitleCallback, callback)
                }.getOrDefault(false)
                if (extOk) return true
            }
        }

        // 4. Quét trực tiếp m3u8/mp4 nếu không có Base64 và không có iframe
        return scanDirectStreams(chunkHtml, embedUrl, serverLabel, emittedUrls, callback)
    }

    private suspend fun scanDirectStreams(
        html: String,
        referer: String,
        serverLabel: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val clean = html.replace("\\/", "/")
        var added = false
        val m3u8Matcher = M3U8_SCAN_PATTERN.matcher(clean)
        while (m3u8Matcher.find()) {
            val u = m3u8Matcher.group(0) ?: continue
            if (emittedUrls.add(u)) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} - $serverLabel",
                        url = u,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = referer
                        this.quality = Qualities.Unknown.value
                    }
                )
                added = true
            }
        }
        val mp4Matcher = MP4_SCAN_PATTERN.matcher(clean)
        while (mp4Matcher.find()) {
            val u = mp4Matcher.group(0) ?: continue
            if (emittedUrls.add(u)) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} - $serverLabel",
                        url = u,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer
                        this.quality = Qualities.Unknown.value
                    }
                )
                added = true
            }
        }
        return added
    }

    private fun parseQualityLabel(label: String): Int {
        val clean = label.lowercase().trim()
        return when {
            clean.contains("2160") || clean.contains("4k") -> Qualities.P2160.value
            clean.contains("1080") -> Qualities.P1080.value
            clean.contains("720") -> Qualities.P720.value
            clean.contains("480") -> Qualities.P480.value
            clean.contains("360") -> Qualities.P360.value
            else -> Qualities.P1080.value
        }
    }

    // -------------------------------------------------------------------------
    // StreamC Multi-Tier Extractor (bootstrap -> data-obf -> scan -> webview)
    // -------------------------------------------------------------------------
    private fun directPlaylist(
        url: String,
        embed: String,
        via: String,
        hashes: List<String> = emptyList()
    ): NgonTVStreamBundle? {
        val (code, body) = NgonTVLocalProxy.fetchTextWithHttp2(url, embed) ?: return null
        if (code !in 200..299 || body.isBlank()) return null

        val tryHashes = (hashes + NgonTVCrypto.hashOf(embed)).filter { it.isNotBlank() }.distinct()
        val resolvedText = if (body.contains("#ENC-AESGCM") || body.contains("#EXT-X-B65")) {
            var decoded: String? = null
            for (h in tryHashes) {
                val plain = runCatching { NgonTVCrypto.decryptPlaylist(body, h) }.getOrNull()
                if (NgonTVCrypto.looksLikePlaylist(plain)) {
                    decoded = plain
                    break
                }
            }
            decoded ?: return null
        } else {
            if (!NgonTVCrypto.looksLikePlaylist(body)) return null
            body
        }

        if (!NgonTVLocalProxy.probeFirstSegment(resolvedText, url, embed)) {
            return null
        }
        return NgonTVStreamBundle(resolvedText, url, tryHashes, via, stripPng = true)
    }

    private fun viaStreamCBootstrap(embed: String): NgonTVStreamBundle? {
        val origin = NgonTVCrypto.originOf(embed).takeIf { it.isNotBlank() } ?: return null
        val (shellCode, shellHtml) = NgonTVLocalProxy.fetchTextWithHttp2(embed, "$GRAB_ORIGIN/") ?: return null
        if (shellCode !in 200..299) return null

        val cfg = firstGroup(STREAM_BOOTSTRAP_PATTERN, shellHtml) ?: return null
        val api = JSONObject(cfg).optString("api").takeIf { it.isNotBlank() } ?: return null

        for (pFmt in listOf("hls", "aesgcm-v2")) {
            val body = JSONObject().apply {
                put("action", "bootstrap")
                put("referrer", "$GRAB_ORIGIN/")
                put("frame_origins", JSONArray().put(GRAB_ORIGIN))
                put("request_grant", true)
                put("playlist_format", pFmt)
                put("pretty_url", true)
                put("path_chunks", true)
                put("bootstrap_format", "aesgcm-v1")
            }.toString()

            val (postCode, postText) = NgonTVLocalProxy.postJsonWithHttp2(api, body, embed) ?: continue
            if (postCode !in 200..299 || postText.isBlank()) continue

            var j = runCatching { JSONObject(postText) }.getOrNull() ?: continue
            if (j.optString("format") == "aesgcm-v1") {
                val aad = "stream-bootstrap-v1\n$api".toByteArray()
                val plain = NgonTVCrypto.gcmDecrypt(
                    NgonTVCrypto.sha256(aad),
                    NgonTVCrypto.hexToBytes(j.getString("iv")),
                    Base64.decode(j.getString("data"), Base64.DEFAULT),
                    aad
                )
                j = JSONObject(String(plain, Charsets.UTF_8))
            }

            val video = j.optString("video").ifBlank { NgonTVCrypto.hashOf(embed) }
            var playlist = j.optJSONObject("preissued")?.optString("playlist")?.takeIf { it.isNotBlank() }

            if (playlist == null && !j.optBoolean("turnstileEnabled", false)) {
                val bootToken = j.optString("bootstrap").takeIf { it.isNotBlank() }
                if (bootToken != null) {
                    val issueBody = JSONObject().apply {
                        put("action", "issue")
                        put("bootstrap", bootToken)
                        put("turnstile_response", "")
                        put("frame_origins", JSONArray().put(GRAB_ORIGIN))
                        put("playlist_format", pFmt)
                        put("pretty_url", true)
                        put("path_chunks", true)
                    }.toString()
                    val (iCode, iText) = NgonTVLocalProxy.postJsonWithHttp2(api, issueBody, embed) ?: (0 to "")
                    if (iCode in 200..299 && iText.isNotBlank()) {
                        playlist = runCatching { JSONObject(iText).optString("playlist") }
                            .getOrNull()?.takeIf { it.isNotBlank() }
                    }
                }
            }

            if (playlist != null) {
                directPlaylist(playlist, embed, "bootstrap-$pFmt", listOf(video))?.let { return it }
            }

            if (j.optBoolean("turnstileEnabled", false)) {
                NgonTVLog.logAndCopy("StreamC Turnstile", "$origin bật Turnstile -> chuyển WebView")
                return null
            }
        }
        return null
    }

    private fun viaStreamCDataObf(embed: String): NgonTVStreamBundle? {
        val origin = NgonTVCrypto.originOf(embed).takeIf { it.isNotBlank() } ?: return null
        val (code, html) = NgonTVLocalProxy.fetchTextWithHttp2(embed, "$GRAB_ORIGIN/") ?: return null
        if (code !in 200..299) return null
        val obf = firstGroup(DATA_OBF_PATTERN, html) ?: return null
        val j = JSONObject(String(Base64.decode(obf, Base64.DEFAULT)))
        val sub = j.optString("sUb").takeIf { it.isNotBlank() } ?: return null
        return directPlaylist("$origin/$sub.m3u8", embed, "data-obf", listOf(j.optString("hD")))
    }

    private fun viaScan(embed: String): NgonTVStreamBundle? {
        val seen = HashSet<String>()
        fun scan(url: String, depth: Int): NgonTVStreamBundle? {
            if (!seen.add(url) || depth > 1) return null
            val (_, htmlRaw) = NgonTVLocalProxy.fetchTextWithHttp2(url, "$GRAB_ORIGIN/") ?: return null
            val html = htmlRaw.replace("\\/", "/")

            val m3u8Matcher = M3U8_SCAN_PATTERN.matcher(html)
            while (m3u8Matcher.find()) {
                val m3u8 = m3u8Matcher.group(0) ?: continue
                directPlaylist(m3u8, embed, "scan", listOf(NgonTVCrypto.hashOf(embed)))?.let { return it }
            }

            val iframeMatcher = IFRAME_SRC_PATTERN.matcher(html)
            while (iframeMatcher.find()) {
                val rawSrc = iframeMatcher.group(1) ?: continue
                val src = NgonTVCrypto.resolveUrl(url, rawSrc)
                if (src.startsWith("http")) scan(src, depth + 1)?.let { return it }
            }
            return null
        }
        return scan(embed, 0)
    }

    private fun resolveContext(): Context? {
        appContext?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    private val adUrlPatterns = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "googletagmanager.com", "google-analytics.com", "popads.net",
        "propellerads.com", "popcash.net", "adsterra.com", "adcash.com",
        "/ads.js", "vast.js"
    )

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun viaWebView(embed: String): NgonTVStreamBundle? {
        val signedPlaylistRegex = Pattern.compile(
            """\.m3u8(\?|$|#)|/conf\.php\?t=|^https?://[^/]*streamc[^/]*/(?:[A-Za-z0-9_-]{180}/){0,30}[A-Za-z0-9_-]{80,}(?:\?d)?$""",
            Pattern.CASE_INSENSITIVE
        )
        val assetSkipRegex = Pattern.compile(
            """\.(js|css|woff2?|ttf|svg|ico|png|jpe?g|webp|gif)(\?|$)|/assets/""",
            Pattern.CASE_INSENSITIVE
        )

        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val act = CommonActivity.activity
                val ctx = act ?: resolveContext()
                if (ctx == null) {
                    cont.resume(null)
                    return@post
                }

                try {
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    val finished = AtomicBoolean(false)
                    val probedUrls = Collections.synchronizedSet(HashSet<String>())
                    val jsVideoHash = AtomicReference(NgonTVCrypto.hashOf(embed))

                    fun finish(res: NgonTVStreamBundle?) {
                        if (!finished.compareAndSet(false, true)) return
                        handler.removeCallbacksAndMessages(null)
                        runCatching {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        }
                        cont.resume(res)
                    }

                    val hookJs = """
                        (function(){
                            if (window.__ngtvHooked) return;
                            window.__ngtvHooked = true;
                            try { window.open = function(){ return null; }; } catch(e){}
                            try {
                                var origDecode = TextDecoder.prototype.decode;
                                TextDecoder.prototype.decode = function(input, opts){
                                    var out = origDecode.apply(this, arguments);
                                    try {
                                        if (typeof out === 'string' && out.indexOf('#EXTM3U') === 0 && out.length > 30) {
                                            if (!window.__ngtvSent && window.NgonTVBridge) {
                                                window.__ngtvSent = true;
                                                window.NgonTVBridge.onPlaylistText(out, String(window.videoHash || ''), String(location.href));
                                            }
                                        }
                                    } catch(ex){}
                                    return out;
                                };
                            } catch(e){}
                            try {
                                var origText = Response.prototype.text;
                                Response.prototype.text = function(){
                                    var respUrl = this.url || '';
                                    return origText.apply(this, arguments).then(function(txt){
                                        try {
                                            if (typeof txt === 'string' && txt.indexOf('#EXTM3U') === 0 &&
                                                txt.indexOf('#ENC-AESGCM') === -1 && txt.indexOf('#EXT-X-B65') === -1 &&
                                                !window.__ngtvSent && window.NgonTVBridge) {
                                                window.__ngtvSent = true;
                                                window.NgonTVBridge.onPlaylistText(txt, String(window.videoHash || ''), String(respUrl || location.href));
                                            }
                                        } catch(ex){}
                                        return txt;
                                    });
                                };
                            } catch(e){}
                        })();
                    """.trimIndent()

                    val autoPlayJs = """
                        (function(){
                            try {
                                if (window.NgonTVBridge && window.videoHash) {
                                    window.NgonTVBridge.onVideoHash(String(window.videoHash));
                                }
                                var btn = document.querySelector('.jw-display-icon-container, .jw-icon-playback, button[aria-label*="Phát"], button[aria-label*="Play"]');
                                if (btn) btn.click();
                                var v = document.querySelector('video');
                                if (v && v.paused) {
                                    v.muted = true;
                                    var p = v.play();
                                    if (p && p.catch) p.catch(function(){});
                                }
                            } catch(e){}
                        })();
                    """.trimIndent()

                    val bridge = object {
                        @JavascriptInterface
                        fun onVideoHash(vh: String?) {
                            if (!vh.isNullOrBlank()) jsVideoHash.set(vh.trim())
                        }

                        @JavascriptInterface
                        fun onPlaylistText(text: String?, vh: String?, baseUrl: String?) {
                            if (finished.get() || text.isNullOrBlank()) return
                            if (!vh.isNullOrBlank()) jsVideoHash.set(vh.trim())
                            if (!NgonTVCrypto.looksLikePlaylist(text)) return
                            if (text.contains("#ENC-AESGCM") || text.contains("#EXT-X-B65")) return
                            val resolvedBase = baseUrl?.takeIf { it.startsWith("http") } ?: embed
                            Thread {
                                if (finished.get()) return@Thread
                                if (NgonTVLocalProxy.probeFirstSegment(text, resolvedBase, embed)) {
                                    val st = NgonTVStreamBundle(
                                        playlistText = text,
                                        baseUrl = resolvedBase,
                                        hashes = listOf(jsVideoHash.get(), NgonTVCrypto.hashOf(embed))
                                            .filter { it.isNotBlank() }.distinct(),
                                        via = "webview-js",
                                        stripPng = true
                                    )
                                    handler.post { finish(st) }
                                }
                            }.apply { isDaemon = true }.start()
                        }
                    }

                    wv.addJavascriptInterface(bridge, "NgonTVBridge")

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = NGONTV_UA
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false
                    }

                    var taps = 0
                    fun tapLoop() {
                        if (finished.get()) return
                        taps++
                        runCatching {
                            wv.evaluateJavascript(hookJs, null)
                            wv.evaluateJavascript(autoPlayJs, null)
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                            val u = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle()
                            u.recycle()
                        }
                        if (taps < 12) handler.postDelayed({ tapLoop() }, 1600)
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            runCatching { wv.evaluateJavascript(hookJs, null) }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            runCatching {
                                wv.evaluateJavascript(hookJs, null)
                                wv.evaluateJavascript(autoPlayJs, null)
                            }
                            handler.postDelayed({ tapLoop() }, 1500)
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            if (finished.get()) return null
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http", ignoreCase = true)) return null

                            if (adUrlPatterns.any { u.contains(it, ignoreCase = true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }

                            if (!assetSkipRegex.matcher(u).find() &&
                                signedPlaylistRegex.matcher(u).find() &&
                                probedUrls.add(u)
                            ) {
                                Thread {
                                    if (finished.get()) return@Thread
                                    val hashes = listOf(jsVideoHash.get(), NgonTVCrypto.hashOf(embed))
                                        .filter { it.isNotBlank() }.distinct()
                                    val st = directPlaylist(u, embed, "webview-net", hashes)
                                    if (st != null && !finished.get()) {
                                        handler.post { finish(st) }
                                    }
                                }.apply { isDaemon = true }.start()
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val u = request?.url?.toString() ?: return false
                            if (adUrlPatterns.any { u.contains(it, ignoreCase = true) }) return true
                            if (request.isForMainFrame) {
                                val allow = u.contains("streamc", ignoreCase = true) ||
                                    u.contains("challenges.cloudflare.com", ignoreCase = true) ||
                                    u.contains("nguonc", ignoreCase = true)
                                return !allow
                            }
                            return false
                        }
                    }

                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    runCatching {
                        act?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    }

                    handler.postDelayed({ finish(null) }, 24_000L)
                    wv.loadUrl(embed, mapOf("Referer" to "$GRAB_ORIGIN/"))
                } catch (e: Exception) {
                    NgonTVLog.logAndCopy("WebView Error", e.message ?: "Unknown")
                    cont.resume(null)
                }
            }
        }
    }
}
