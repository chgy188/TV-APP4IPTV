package com.example.composedtv.data.remote

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * 在线中文字幕客户端：IMDb 解析片名 → 优先 OpenSubtitles，失败回退 Assrt。
 *
 * 流程（供 PlayerEngine 在点播且无内嵌中文字幕时调用）：
 * 1. [resolveImdb]：IMDb 官方 suggest（免费、无配额）把片名/年份解析成准确片名和 IMDb ID。
 * 2. OpenSubtitles：用 IMDb ID + zh-CN 搜索，命中才下载 SRT（消耗每日下载额度）。
 * 3. Assrt：OpenSubtitles 未命中或额度不足时使用，支持 ZIP/ASS/SRT。
 *
 * 配额：OpenSubtitles 约 20 次下载/天，耗尽后当日跳过并通过 [consumeHint] 提示 UI；
 * Assrt 约 5 次/分钟，内部做 12 秒节流，网络异常快速失败。结果缓存在 filesDir/online_subtitles/。
 */
object OnlineSubtitleClient {
    private const val TAG = "OnlineSubtitle"

    // 用户提供的 Assrt API 密钥（32 位），配额约 5 次/分钟
    private const val ASSRT_TOKEN = "H1bUDjs5DGPXytp3EYmi1yYipup0ePMR"
    private const val ASSRT_BASE = "https://api.assrt.net/v1"
    private const val IMDB_SUGGEST = "https://v2.sg.media-imdb.com/suggestion"

    // OpenSubtitles：API Key 用于所有请求，登录 token 用于下载
    private const val OPENSUBTITLES_API_KEY = "OEgUW3aItzq4gKQPGwzQ1v7vLRKYcpEk"
    private const val OPENSUBTITLES_BASE = "https://api.opensubtitles.com/api/v1"
    private const val OPENSUBTITLES_USERNAME = "robinz2026"
    private const val OPENSUBTITLES_PASSWORD = "Robin@0312"
    private const val OS_USER_AGENT = "TVAppSubtitle v1.0"

    // ===== 内存硬上限 =====
    // 低内存盒取证：点播起播瞬间，字幕链路一旦把大响应整体读进内存（body.bytes()），
    // 进程 RSS 会被 lmkd 直杀（adj 0，to free ~1.9GB）。所有下载都必须带上限。
    /** 文本类接口（搜索 JSON / detail / wikipedia）单次最多读这么多字节 */
    private const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    /** 单个字幕文件（可能是 zip）下载上限 */
    private const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024
    /** zip 内单条目解压上限（防解压炸弹） */
    private const val MAX_ZIP_ENTRY_BYTES = 4 * 1024 * 1024
    /** zip 解压总上限（多条目累加） */
    private const val MAX_ZIP_TOTAL_BYTES = 16 * 1024 * 1024

    /** Wikipedia 公开 REST：无 key 补充国家、类型、导演、一句话简介和海报 */
    private const val WIKI_SEARCH = "https://api.wikimedia.org/core/v1/wikipedia/en/search/page"
    private const val WIKI_SUMMARY = "https://en.wikipedia.org/api/rest_v1/page/summary"
    private const val WIKI_EN_API = "https://en.wikipedia.org/w/api.php"
    private const val WIKI_ZH_SUMMARY = "https://zh.wikipedia.org/api/rest_v1/page/summary"
    private const val WIKI_UA = "TVAppSubtitle/1.0 (Android; personal IPTV player)"

    /** Assrt 返回 JSON 为 GB18030 编码 */
    private val GB18030: Charset = Charset.forName("GB18030")

    /** 请求间隔节流：Assrt 5次/分钟，留余量按 12 秒一次 */
    private const val MIN_REQUEST_INTERVAL_MS = 12_000L
    @Volatile private var lastAssrtRequestAt = 0L

    /** Assrt 连续网络失败后短暂跳过，避免关闭 CFclient 后每部片都等 1 分钟 */
    private const val ASSRT_SKIP_MS = 5 * 60_000L
    @Volatile private var assrtSkipUntil = 0L

    /** OpenSubtitles 登录限流 1 次/秒，token 进程内缓存 */
    private const val OS_LOGIN_INTERVAL_MS = 1_200L
    @Volatile private var lastOsLoginAt = 0L
    @Volatile private var osToken: String? = null

    /** OpenSubtitles 命中率更高且不依赖 CFclient，优先用；额度耗尽后当日跳过 */
    private const val PREFER_OPENSUBTITLES_FIRST = true
    private const val OS_QUOTA_SKIP_MS = 24 * 60 * 60_000L
    @Volatile private var osQuotaSkipUntil = 0L

    /** 下载到无有效中文 cue 的字幕后，同一内容短期内不再重试，避免反复消耗额度 */
    private const val INVALID_SUB_SKIP_MS = 12 * 60 * 60_000L
    private val invalidSubKeys = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun skipInvalidSub(contentKey: String): Boolean {
        val until = invalidSubKeys[contentKey] ?: return false
        if (System.currentTimeMillis() < until) return true
        invalidSubKeys.remove(contentKey)
        return false
    }

    private fun markInvalidSub(contentKey: String) {
        invalidSubKeys[contentKey] = System.currentTimeMillis() + INVALID_SUB_SKIP_MS
    }

    /** 需要显示在播放 UI 的提示（额度不足/被限流等），由 PlayerEngine 取走消费 */
    @Volatile private var pendingHint: String? = null

    fun consumeHint(): String? {
        val hint = pendingHint
        pendingHint = null
        return hint
    }

    fun osAvailable(): Boolean = System.currentTimeMillis() >= osQuotaSkipUntil

    private fun isQuotaError(code: Int, body: String): Boolean =
        code == 403 || code == 429 || body.contains("quota", ignoreCase = true) ||
            body.contains("limit", ignoreCase = true) || body.contains("额度", ignoreCase = true)

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /** IMDb 解析/影片信息缓存：字幕流程和 UP 键详情浮层复用同一份结果 */
    @Volatile private var cachedImdbKey: String? = null
    @Volatile private var cachedImdb: ImdbInfo? = null
    @Volatile private var cachedMovieKey: String? = null
    @Volatile private var cachedMovie: MovieInfo? = null

    /** 通用客户端：OpenSubtitles 在弱网下较慢，给足 callTimeout 上限 */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** Assrt 专用：快速失败，直连被重置时最多等 12 秒就切 OpenSubtitles */
    private val assrtClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun assrtAvailable(): Boolean = System.currentTimeMillis() >= assrtSkipUntil

    private fun markAssrtUnavailable() {
        assrtSkipUntil = System.currentTimeMillis() + ASSRT_SKIP_MS
        Log.w(TAG, "Assrt 网络不可用，未来 5 分钟跳过，直接走 OpenSubtitles")
    }

    /** IMDb 解析结果（suggest 免费接口可拿海报、主演、类型和热度排名） */
    data class ImdbInfo(
        val title: String,
        val year: Int?,
        val imdbId: String?,
        val posterUrl: String? = null,
        val cast: String = "",
        val typeLabel: String = "",
        val rank: Int = 0
    )

    /** 影片详情浮层展示数据 */
    data class MovieInfo(
        val imdbId: String?,
        val title: String,
        val year: Int?,
        val typeLabel: String,
        val cast: String,
        val posterUrl: String?,
        val rank: Int,
        val plot: String,
        val description: String = "",
        val country: String = "",
        val genres: String = "",
        val director: String = "",
        val wikiUrl: String? = null,
        val titleZh: String = "",
        val descriptionZh: String = "",
        val plotIsChinese: Boolean = false
    )

    /** 下载好的字幕结果 */
    data class Result(val file: File, val label: String)

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 内存埋点：native 分配 + Java 堆，用于定位字幕链路的内存暴涨点 */
    private fun mpoint(tag: String) {
        val native = android.os.Debug.getNativeHeapAllocatedSize() / 1048576
        val rt = Runtime.getRuntime()
        val java = (rt.totalMemory() - rt.freeMemory()) / 1048576
        Log.d(TAG, "MEM[$tag] native=${native}MB java=${java}MB")
    }

    private fun subtitleDir(context: Context): File =
        File(context.filesDir, "online_subtitles").apply { if (!exists()) mkdirs() }

    private fun get(
        url: String,
        charset: Charset = Charsets.UTF_8,
        headers: Map<String, String> = emptyMap(),
        fast: Boolean = false
    ): String? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36")
        headers.forEach { (k, v) -> builder.header(k, v) }
        val req = builder.get().build()
        val httpClient = if (fast) assrtClient else client
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "GET 失败 ${resp.code}: $url")
                    return null
                }
                val body = resp.body ?: return null
                val declared = body.contentLength()
                if (declared > MAX_TEXT_BYTES) {
                    Log.w(TAG, "响应过大(${declared}B > ${MAX_TEXT_BYTES}B)，放弃: $url")
                    return null
                }
                val bytes = readBounded(body, MAX_TEXT_BYTES) ?: return null
                String(bytes, charset)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GET 异常: ${t.message} url=$url")
            null
        }
    }

    /** POST 原始响应：下载接口需要看 403/429 判断额度问题 */
    private data class RawResponse(val code: Int, val body: String)

    private fun postRaw(url: String, json: String, headers: Map<String, String>): RawResponse? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", OS_USER_AGENT)
            .header("Accept", "application/json")
        headers.forEach { (k, v) -> builder.header(k, v) }
        val req = builder.post(json.toRequestBody(JSON_MEDIA)).build()
        return try {
            client.newCall(req).execute().use { resp ->
                RawResponse(resp.code, resp.body?.string().orEmpty())
            }
        } catch (t: Throwable) {
            Log.w(TAG, "POST 异常: ${t.message} url=$url")
            null
        }
    }

    /** 统一 JSON POST，供 OpenSubtitles 登录使用 */
    private fun post(url: String, json: String, headers: Map<String, String>): String? {
        val raw = postRaw(url, json, headers) ?: return null
        if (raw.code !in 200..299) {
            Log.w(TAG, "POST 失败 ${raw.code}: ${raw.body.take(200)} url=$url")
            return null
        }
        return raw.body
    }

    /** 下载字节流（字幕可能是 zip 二进制，必须按字节读取） */
    private fun getBytes(url: String, fast: Boolean = false): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36")
            .get()
            .build()
        val httpClient = if (fast) assrtClient else client
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "字幕下载失败 ${resp.code}: $url")
                    return null
                }
                val body = resp.body ?: return null
                val declared = body.contentLength()
                if (declared > MAX_SUBTITLE_BYTES) {
                    Log.w(TAG, "字幕文件过大(${declared}B > ${MAX_SUBTITLE_BYTES}B)，放弃: $url")
                    return null
                }
                readBounded(body, MAX_SUBTITLE_BYTES)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "字幕下载异常: ${t.message}")
            null
        }
    }

    /**
     * 带上限的响应读取：超过 [max] 字节立刻放弃并返回 null。
     * 用流式读替代 body.bytes()，避免未知长度响应把整块内容读进内存。
     */
    private fun readBounded(body: okhttp3.ResponseBody, max: Int): ByteArray? {
        return try {
            body.source().use { src ->
                val out = java.io.ByteArrayOutputStream(minOf(max, 64 * 1024))
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = src.read(buf)
                    if (n == -1) break
                    total += n
                    if (total > max) {
                        Log.w(TAG, "响应超过上限 ${max}B，放弃读取")
                        return null
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "响应读取异常: ${t.message}")
            null
        }
    }

    /** 统一 SRT 时间轴毫秒分隔符为逗号，兼容部分源站返回的点号格式 */
    private fun normalizeSrtTiming(text: String): String =
        text.lineSequence().map { line ->
            if (line.contains("-->")) line.replace('.', ',') else line
        }.joinToString("\n")

    /**
     * 是否有足量有效 cue 且含中文：排除空文件/机器占位/错误影片的字幕。
     *
     * 必须逐字符扫描，禁止 Regex("...").findAll(text).count()：
     * Android 的 java.util.regex 走 ICU，Matcher.setInputImpl 是 native 方法，
     * 每个匹配都会把整段输入复制进 ICU UnicodeString，再靠 GC 回收。
     * 10 万字符的中文 SRT 里汉字约 3 万个，等于 3 万次整串 native 拷贝，
     * native 堆 1~3 秒内涨到 1.5GB 后被 lmkd 杀掉（2026-12-06 线程栈取证）。
     */
    private fun hasUsableCues(text: String): Boolean {
        var cueCount = 0
        var hanCount = 0
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '-' && i + 2 < n && text[i + 1] == '-' && text[i + 2] == '>') {
                cueCount++
                i += 3
                continue
            }
            if (c in '\u4e00'..'\u9fff') hanCount++
            // 提前退出：满足阈值立刻返回，不必扫完剩下的文本
            if (cueCount >= 5 && hanCount >= 10) return true
            i++
        }
        return false
    }

    /** 候选字幕片名是否与目标影片兼容：片名关键词命中、年份一致、排除剧集字幕 */
    private fun titleCompatible(query: String, candidate: String): Boolean {
        val qYear = Regex("\\b(?:19|20)\\d{2}\\b").find(query)?.value
        val cYear = Regex("\\b(?:19|20)\\d{2}\\b").find(candidate)?.value
        if (qYear != null && cYear != null && qYear != cYear) return false
        val qWords = Regex("[A-Za-z]{3,}").findAll(query).map { it.value.lowercase(Locale.US) }.toList()
        val cWords = Regex("[A-Za-z]{3,}").findAll(candidate).map { it.value.lowercase(Locale.US) }.toSet()
        if (qWords.isNotEmpty() && !qWords.all { it in cWords }) return false
        return !Regex(
            "(?:\\bS\\d{1,2}\\b|season|episode|\\bE\\d{1,2}\\b)",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(candidate)
    }

    /**
     * 把下载内容解析为 UTF-8 SRT 文本：
     * - ZIP（PK 魔数）：解压，优先取 .srt，其次 .ass/.ssa 转 SRT
     * - 纯文本：按 BOM/GB18030 解码；ass/ssa 内容转 SRT
     */
    private fun parseToSrt(bytes: ByteArray): String? {
        val isZip = bytes.size > 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
        val rawText: String
        val ext: String
        if (isZip) {
            var srtEntry: Pair<String, ByteArray>? = null
            var assEntry: Pair<String, ByteArray>? = null
            var totalOut = 0L
            try {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var e = zis.nextEntry
                    while (e != null) {
                        if (!e.isDirectory) {
                            val data = readZipEntryBounded(zis, MAX_ZIP_ENTRY_BYTES)
                            if (data == null) {
                                Log.w(TAG, "zip 条目过大或解压失败，跳过: ${e.name}")
                            } else {
                                totalOut += data.size
                                if (totalOut > MAX_ZIP_TOTAL_BYTES) {
                                    Log.w(TAG, "zip 解压总量超限(${totalOut}B)，放弃")
                                    return null
                                }
                                val name = e.name.lowercase(Locale.US)
                                if (name.endsWith(".srt")) { srtEntry = e.name to data; break }
                                if (name.endsWith(".ass") || name.endsWith(".ssa")) {
                                    if (assEntry == null) assEntry = e.name to data
                                }
                            }
                        }
                        e = zis.nextEntry
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "解压字幕失败: ${t.message}")
            }
            val chosen = srtEntry ?: assEntry ?: return null
            ext = chosen.first.substringAfterLast('.', "srt").lowercase(Locale.US)
            rawText = decodeSubtitleBytes(chosen.second)
        } else {
            ext = "srt"
            rawText = decodeSubtitleBytes(bytes)
        }
        val text = rawText.removePrefix("\uFEFF").trim()
        if (text.contains("pan.baidu.com", ignoreCase = true) || text.length < 40) return null
        // ASS/SSA 需转成 SRT，ExoPlayer 不原生支持 ASS 文本轨
        val srt = if (ext == "ass" || ext == "ssa" || text.startsWith("[Script Info]", ignoreCase = true)) {
            assToSrt(text)
        } else text
        return srt?.let { normalizeSrtTiming(it) }
    }

    /** 单个 zip 条目按上限读取，超过 [max] 返回 null（不继续解压，防解压炸弹） */
    private fun readZipEntryBounded(zis: ZipInputStream, max: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(minOf(max, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = zis.read(buf)
            if (n == -1) break
            total += n
            if (total > max) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeSubtitleBytes(bytes: ByteArray): String {
        // 有 UTF-8 BOM 或能正确解码则按 UTF-8，否则按 GB18030
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        // UTF-8 解码出现替换字符说明不是 UTF-8，回退 GB18030
        return if (utf8.contains('\uFFFD')) String(bytes, GB18030) else utf8
    }

    /** 简易 ASS/SSA → SRT：提取 Dialogue 的起止时间与文本，丢弃样式 */
    private fun assToSrt(ass: String): String? {
        val sb = StringBuilder()
        var index = 1
        // 读取 [V4+ Styles]/[Events] 里的 Format 行以确定 Dialogue 字段顺序
        val formatLine = ass.lineSequence()
            .firstOrNull { it.trimStart().startsWith("Format:", ignoreCase = true) && it.contains("Start", ignoreCase = true) }
        val fields = formatLine?.removePrefix("Format:")?.split(",")?.map { it.trim().lowercase(Locale.US) }
        val startIdx = fields?.indexOf("start") ?: 1
        val endIdx = fields?.indexOf("end") ?: 2
        val textIdx = fields?.indexOfFirst { it == "text" } ?: 9
        for (line in ass.lineSequence()) {
            if (!line.trimStart().startsWith("Dialogue:", ignoreCase = true)) continue
            val parts = line.substringAfter(":").split(",")
            if (parts.size <= maxOf(startIdx, endIdx, textIdx)) continue
            val start = assTimeToSrt(parts[startIdx].trim())
            val end = assTimeToSrt(parts[endIdx].trim())
            var text = parts.subList(textIdx, parts.size).joinToString(",")
            // 去掉 ASS 内联样式标签 {\...}
            text = text.replace(Regex("\\{[^}]*\\}"), "")
                .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
            if (text.isBlank()) continue
            sb.append(index++).append('\n')
                .append(start).append(" --> ").append(end).append('\n')
                .append(text.trim()).append("\n\n")
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    /** ASS 时间 0:00:01.23 → SRT 00:00:01,230 */
    private fun assTimeToSrt(t: String): String {
        val p = t.split(":")
        if (p.size != 3) return "00:00:00,000"
        val h = p[0].toIntOrNull() ?: 0
        val m = p[1].toIntOrNull() ?: 0
        val sec = p[2].toDoubleOrNull() ?: 0.0
        val totalMs = ((h * 3600 + m * 60 + sec) * 1000).toLong()
        val hh = totalMs / 3_600_000
        val mm = (totalMs % 3_600_000) / 60_000
        val ss = (totalMs % 60_000) / 1000
        val ms = totalMs % 1000
        return "%02d:%02d:%02d,%03d".format(hh, mm, ss, ms)
    }

    /** Assrt 请求节流：必要时阻塞等待，避免超过 5次/分钟 */
    private fun throttle() {
        val wait = MIN_REQUEST_INTERVAL_MS - (System.currentTimeMillis() - lastAssrtRequestAt)
        if (wait > 0) {
            try { Thread.sleep(wait) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        lastAssrtRequestAt = System.currentTimeMillis()
    }

    /** OpenSubtitles 登录，token 进程内缓存；登录接口限流 1 次/秒 */
    private fun openSubtitlesToken(): String? {
        osToken?.let { return it }
        mpoint("OS:登录前")
        val wait = OS_LOGIN_INTERVAL_MS - (System.currentTimeMillis() - lastOsLoginAt)
        if (wait > 0) {
            try { Thread.sleep(wait) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        lastOsLoginAt = System.currentTimeMillis()
        val body = JSONObject()
            .put("username", OPENSUBTITLES_USERNAME)
            .put("password", OPENSUBTITLES_PASSWORD)
            .toString()
        val resp = post(
            "$OPENSUBTITLES_BASE/login",
            body,
            mapOf("Api-Key" to OPENSUBTITLES_API_KEY, "Content-Type" to "application/json")
        ) ?: return null
        val token = runCatching { JSONObject(resp).optString("token") }
            .getOrNull()?.takeIf { it.isNotBlank() }
        if (token == null) {
            Log.w(TAG, "OpenSubtitles 登录未返回 token: ${resp.take(200)}")
            return null
        }
        osToken = token
        Log.d(TAG, "OpenSubtitles 登录成功")
        return token
    }

    /** OpenSubtitles：IMDb ID + zh-CN 搜索并下载 SRT */
    private fun findOpenSubtitle(
        context: Context,
        contentKey: String,
        imdbId: String?,
        queryTitle: String,
        queryYear: Int?
    ): Result? {
        if (!osAvailable()) {
            Log.d(TAG, "OpenSubtitles 今日额度已用完，跳过")
            return null
        }
        val searchUrl = if (!imdbId.isNullOrBlank()) {
            "$OPENSUBTITLES_BASE/subtitles?imdb_id=${imdbId.removePrefix("tt")}&languages=zh-CN"
        } else {
            val q = if (queryYear != null) "$queryTitle $queryYear" else queryTitle
            "$OPENSUBTITLES_BASE/subtitles?query=${encode(q)}&languages=zh-CN"
        }
        val searchBody = get(
            searchUrl,
            headers = mapOf(
                "Api-Key" to OPENSUBTITLES_API_KEY,
                "User-Agent" to OS_USER_AGENT,
                "Accept" to "application/json"
            )
        ) ?: return null
        mpoint("OS:搜索返回")
        val data = runCatching { JSONObject(searchBody).optJSONArray("data") }.getOrNull() ?: run {
            Log.w(TAG, "OpenSubtitles 搜索响应解析失败: ${searchBody.take(200)}")
            return null
        }

        var bestFileId: Int? = null
        var bestLabel = ""
        var bestScore = Int.MAX_VALUE
        val queryWithYear = if (queryYear != null) "$queryTitle $queryYear" else queryTitle
        for (i in 0 until data.length()) {
            val attr = data.optJSONObject(i)?.optJSONObject("attributes") ?: continue
            val lang = attr.optString("language", "")
            if (lang != "zh-CN" && !lang.startsWith("zh")) continue
            val fileObj = attr.optJSONArray("files")?.optJSONObject(0) ?: continue
            val fileId = fileObj.optInt("file_id", 0)
            if (fileId <= 0) continue
            val name = fileObj.optString("file_name", "")
            val release = attr.optString("release", name).ifBlank { name }
            // 按片名/年份过滤，避免同名剧集或其他影片的字幕被误选
            val feature = attr.optJSONObject("feature_details")
            val featureTitle = feature?.optString("title", "").orEmpty()
            val featureYear = feature?.optInt("year", 0) ?: 0
            val candidate = if (featureTitle.isNotBlank()) {
                if (featureYear > 0) "$featureTitle $featureYear" else featureTitle
            } else release
            if (!titleCompatible(queryWithYear, candidate)) continue
            // 非机器翻译优先，评分/下载数仅作轻微加权
            val score = (if (attr.optBoolean("ai_translated") || attr.optBoolean("machine_translated")) 20 else 0) -
                minOf(attr.optInt("ratings", 0), 10) - minOf(attr.optInt("download_count", 0) / 100, 5)
            if (score < bestScore) {
                bestScore = score
                bestFileId = fileId
                bestLabel = release
            }
        }
        if (bestFileId == null) {
            Log.w(TAG, "OpenSubtitles 无可用中文字幕: $searchUrl，共${data.length()}条")
            return null
        }

        val token = openSubtitlesToken() ?: return null
        mpoint("OS:token后")
        val dlBody = JSONObject()
            .put("file_id", bestFileId)
            .put("sub_format", "srt")
            .toString()
        val dlRaw = postRaw(
            "$OPENSUBTITLES_BASE/download",
            dlBody,
            mapOf(
                "Api-Key" to OPENSUBTITLES_API_KEY,
                "Authorization" to "Bearer $token",
                "Content-Type" to "application/json"
            )
        )
        if (dlRaw == null) {
            osToken = null
            return null
        }
        if (dlRaw.code !in 200..299) {
            osToken = null
            if (isQuotaError(dlRaw.code, dlRaw.body)) {
                osQuotaSkipUntil = System.currentTimeMillis() + OS_QUOTA_SKIP_MS
                pendingHint = "OpenSubtitles 下载额度已用完，已改用其他字幕源"
                Log.w(TAG, "OpenSubtitles 额度问题 ${dlRaw.code}: ${dlRaw.body.take(200)}")
            }
            return null
        }
        val dlResp = dlRaw.body
        val link = runCatching { JSONObject(dlResp).optString("link") }
            .getOrNull()?.takeIf { it.startsWith("http") }
        if (link == null) {
            Log.w(TAG, "OpenSubtitles 下载未返回链接: ${dlResp.take(200)}")
            osToken = null
            return null
        }
        val bytes = getBytes(link) ?: return null
        val srtText = parseToSrt(bytes)
        if (srtText == null || !hasUsableCues(srtText)) {
            Log.w(TAG, "OpenSubtitles 字幕解析失败或无有效中文 cue，不缓存: fileId=$bestFileId")
            markInvalidSub(contentKey)
            return null
        }
        val file = File(subtitleDir(context), "${md5(contentKey)}.srt")
        file.writeText(srtText, Charsets.UTF_8)
        val remaining = runCatching { JSONObject(dlResp).optInt("remaining", -1) }.getOrDefault(-1)
        if (remaining == 0) {
            osQuotaSkipUntil = System.currentTimeMillis() + OS_QUOTA_SKIP_MS
            pendingHint = "OpenSubtitles 今日额度已用完，后续将使用其他字幕源"
        } else if (remaining in 1..2) {
            pendingHint = "OpenSubtitles 今日额度仅剩 $remaining 次"
        }
        Log.d(TAG, "OpenSubtitles 字幕下载成功: fileId=$bestFileId label=$bestLabel remaining=$remaining -> ${file.name} (${file.length()} bytes)")
        return Result(file, bestLabel)
    }

    /**
     * 用 IMDb 官方 suggest 解析片名。免费、无 key、无配额。
     * 片名需已清洗（去 |MULTI| 前缀、去括号年份）。年份用于挑最匹配的条目。
     */
    fun resolveImdb(cleanTitle: String, year: Int?): ImdbInfo? {
        if (cleanTitle.isBlank()) return null
        val cacheKey = "$cleanTitle|$year"
        if (cacheKey == cachedImdbKey) return cachedImdb

        val slug = cleanTitle.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
        val first = slug.firstOrNull() ?: return null
        val encoded = java.net.URLEncoder.encode(cleanTitle, "UTF-8")
        val url = "$IMDB_SUGGEST/$first/$encoded.json"
        val body = get(url) ?: return null
        val result = try {
            val arr = JSONObject(body).optJSONArray("d") ?: return null
            var best: ImdbInfo? = null
            var bestScore = Int.MAX_VALUE
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (!id.matches(Regex("tt\\d+"))) continue
                val q = o.optString("q", "")
                if (q != "feature" && q != "TV movie" && q != "TV series") continue
                val title = o.optString("l", "")
                if (title.isBlank()) continue
                val y = if (o.has("y")) o.optInt("y") else null
                val score = if (year != null && y != null) kotlin.math.abs(y - year) else 0
                if (score < bestScore) {
                    bestScore = score
                    best = ImdbInfo(
                        title = title,
                        year = y,
                        imdbId = id,
                        posterUrl = o.optJSONObject("i")?.optString("imageUrl", "")?.takeIf { it.startsWith("http") },
                        cast = o.optString("s", ""),
                        typeLabel = o.optString("tl", "").ifBlank { q },
                        rank = o.optInt("rank", 0)
                    )
                }
            }
            best
        } catch (t: Throwable) {
            Log.w(TAG, "IMDb 解析失败: ${t.message}")
            null
        }
        cachedImdbKey = cacheKey
        cachedImdb = result
        return result
    }

    /** 供播放页 UP 键详情浮层调用：IMDb 基本信息 + Wikipedia 无 key 补充国家/类型/导演/简介 */
    fun lookupMovieInfo(rawTitle: String): MovieInfo? {
        if (rawTitle.isBlank()) return null
        if (rawTitle == cachedMovieKey) return cachedMovie
        val (cleanTitle, year) = cleanTitleAndYear(rawTitle)
        Log.d(TAG, "查询影片信息: raw=$rawTitle clean=$cleanTitle year=$year")
        val imdb = resolveImdb(cleanTitle, year) ?: return null
        val type = imdb.typeLabel.ifBlank { "电影" }
        val base = MovieInfo(
            imdbId = imdb.imdbId,
            title = imdb.title,
            year = imdb.year,
            typeLabel = type,
            cast = imdb.cast,
            posterUrl = imdb.posterUrl,
            rank = imdb.rank,
            plot = "暂未获取到剧情简介。"
        )
        // 片单本身带中文名时直接用；否则交给 Wikipedia 语言链接补充
        val baseWithZh = if (containsCjk(cleanTitle)) base.copy(titleZh = cleanTitle) else base
        val info = enrichFromWikipedia(baseWithZh, cleanTitle, year).let {
            if (it.descriptionZh.isBlank()) {
                it.copy(descriptionZh = buildChineseDescription(it.year, it.genres, it.typeLabel))
            } else it
        }
        cachedMovieKey = rawTitle
        cachedMovie = info
        return info
    }

    /** Wikipedia 补充：搜索条目 → 取 summary（extract/description/thumbnail），失败则保留 IMDb 基础信息 */
    private fun enrichFromWikipedia(base: MovieInfo, cleanTitle: String, year: Int?): MovieInfo {
        val wikiHeaders = mapOf("User-Agent" to WIKI_UA, "Accept" to "application/json")
        val query = if (year != null) "$cleanTitle $year film" else "$cleanTitle film"
        val searchUrl = "$WIKI_SEARCH?q=${encode(query)}&limit=3"
        val searchBody = get(searchUrl, headers = wikiHeaders) ?: return base
        val pages = runCatching { JSONObject(searchBody).optJSONArray("pages") }.getOrNull() ?: return base
        if (pages.length() == 0) return base

        var pageKey = ""
        for (i in 0 until pages.length()) {
            val p = pages.optJSONObject(i) ?: continue
            val key = p.optString("key", "")
            if (key.isBlank()) continue
            val excerpt = p.optString("excerpt", "")
            if (year == null || excerpt.contains(year.toString()) || p.optString("description", "").contains(year.toString())) {
                pageKey = key
                break
            }
        }
        if (pageKey.isBlank()) pageKey = pages.optJSONObject(0)?.optString("key", "").orEmpty()
        if (pageKey.isBlank()) return base

        val summaryUrl = "$WIKI_SUMMARY/${encode(pageKey)}"
        val summaryBody = get(summaryUrl, headers = wikiHeaders) ?: return base
        val s = runCatching { JSONObject(summaryBody) }.getOrNull() ?: return base
        val extract = s.optString("extract", "")
        val description = s.optString("description", "")
        if (extract.isBlank() && description.isBlank()) return base

        val poster = base.posterUrl ?: s.optJSONObject("thumbnail")?.optString("source", "")
            ?.takeIf { it.startsWith("http") }
        val wikiUrl = s.optJSONObject("content_urls")?.optJSONObject("desktop")?.optString("page", "")
            ?.takeIf { it.startsWith("http") }
        val genres = parseGenres(description.ifBlank { extract })

        // 中文片名/中文简介：优先取英文条目的 zh 语言链接，再取中文维基 summary
        val zhTitle = base.titleZh.ifBlank { lookupZhTitle(pageKey, wikiHeaders) }
        var finalPlot = extract.ifBlank { description }
        var plotIsChinese = containsCjk(finalPlot)
        if (zhTitle.isNotBlank()) {
            val zhSummaryBody = get("$WIKI_ZH_SUMMARY/${encode(zhTitle)}", headers = wikiHeaders)
            val zh = runCatching { zhSummaryBody?.let { JSONObject(it) } }.getOrNull()
            val zhExtract = zh?.optString("extract", "").orEmpty()
            if (zhExtract.isNotBlank()) {
                finalPlot = zhExtract
                plotIsChinese = true
            }
        }

        return base.copy(
            posterUrl = poster,
            plot = finalPlot,
            plotIsChinese = plotIsChinese,
            description = description,
            descriptionZh = buildChineseDescription(base.year, genres, base.typeLabel),
            country = parseCountry("$description $extract"),
            genres = genres,
            director = Regex("directed by ([^,.;]+)", RegexOption.IGNORE_CASE)
                .find(extract)?.groupValues?.get(1)?.trim().orEmpty(),
            wikiUrl = wikiUrl,
            titleZh = zhTitle
        )
    }

    /** 英文维基条目的中文语言链接 → 中文片名（无 key，失败返回空） */
    private fun lookupZhTitle(pageKey: String, headers: Map<String, String>): String {
        val url = "$WIKI_EN_API?action=query&prop=langlinks&lllang=zh&lllimit=1&format=json&titles=${encode(pageKey)}"
        val body = get(url, headers = headers) ?: return ""
        return runCatching {
            val pages = JSONObject(body).optJSONObject("query")?.optJSONObject("pages") ?: return ""
            val first = pages.keys().next() ?: return ""
            val links = pages.optJSONObject(first)?.optJSONArray("langlinks") ?: return ""
            links.optJSONObject(0)?.optString("*", "").orEmpty()
        }.getOrDefault("")
    }

    private fun containsCjk(text: String): Boolean =
        text.any { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }

    private fun typeZh(type: String): String = when {
        type.contains("TV series", ignoreCase = true) -> "电视剧"
        type.contains("TV movie", ignoreCase = true) -> "电视电影"
        type.contains("mini", ignoreCase = true) -> "迷你剧"
        type.contains("short", ignoreCase = true) -> "短片"
        type.contains("feature", ignoreCase = true) -> "电影"
        type.contains("film", ignoreCase = true) -> "电影"
        else -> type
    }

    private fun buildChineseDescription(year: Int?, genres: String, type: String): String = buildString {
        year?.let { append("${it}年 ") }
        if (genres.isNotBlank()) append(genres)
        append(typeZh(type))
    }

    private fun parseCountry(text: String): String {
        val map = mapOf(
            "american" to "美国", "french" to "法国", "british" to "英国", "german" to "德国",
            "italian" to "意大利", "spanish" to "西班牙", "japanese" to "日本", "korean" to "韩国",
            "chinese" to "中国", "canadian" to "加拿大", "australian" to "澳大利亚", "indian" to "印度",
            "russian" to "俄罗斯", "brazilian" to "巴西", "mexican" to "墨西哥", "swedish" to "瑞典",
            "danish" to "丹麦", "norwegian" to "挪威", "finnish" to "芬兰", "dutch" to "荷兰",
            "belgian" to "比利时", "swiss" to "瑞士", "austrian" to "奥地利", "polish" to "波兰"
        )
        val lower = text.lowercase(Locale.US)
        return map.entries.firstOrNull { lower.contains(it.key) }?.value ?: ""
    }

    private fun parseGenres(text: String): String {
        val map = linkedMapOf(
            "action" to "动作", "adventure" to "冒险", "thriller" to "惊悚", "drama" to "剧情",
            "comedy" to "喜剧", "horror" to "恐怖", "romance" to "爱情", "romantic" to "爱情",
            "sci-fi" to "科幻", "science fiction" to "科幻", "fantasy" to "奇幻", "crime" to "犯罪",
            "documentary" to "纪录片", "animation" to "动画", "animated" to "动画", "mystery" to "悬疑",
            "western" to "西部", "war" to "战争", "musical" to "歌舞", "biography" to "传记",
            "biographical" to "传记", "history" to "历史", "historical" to "历史", "family" to "家庭",
            "sport" to "体育", "sports" to "体育", "superhero" to "超级英雄"
        )
        val lower = text.lowercase(Locale.US)
        return map.filter { lower.contains(it.key) }.values.distinct().joinToString(" / ")
    }

    /**
     * 查找并下载中文字幕。返回本地 .srt 文件；任何失败返回 null（调用方据此关闭字幕）。
     * 顺序：缓存 → Assrt → OpenSubtitles fallback。
     * @param contentKey 内容唯一标识（原始 URL / 频道名），用于缓存
     * @param rawTitle 原始片名（可能含 |MULTI| 前缀、括号年份）
     */
    fun findChineseSubtitle(context: Context, contentKey: String, rawTitle: String): Result? {
        mpoint("findSub:入口")
        // 命中本地缓存直接用，不消耗配额
        val cached = cachedSubtitle(context, contentKey)
        mpoint("findSub:缓存检查后 cached=${cached != null}")
        if (cached != null) {
            Log.d(TAG, "字幕缓存命中: ${cached.name}")
            return Result(cached, cached.name)
        }
        // 缓存无效/不存在时，若此前确认该内容无有效字幕则暂停重试，避免反复扣下载额度
        if (skipInvalidSub(contentKey)) {
            Log.d(TAG, "该内容此前无有效中文字幕，暂停重试: $contentKey")
            return null
        }

        val (cleanTitle, year) = cleanTitleAndYear(rawTitle)
        Log.d(TAG, "解析片名: raw=$rawTitle clean=$cleanTitle year=$year")

        // 第一步：IMDb 拿到准确片名和 IMDb ID（免费），查不到就用清洗后的片名兜底
        mpoint("findSub:IMDb前")
        val imdb = resolveImdb(cleanTitle, year)
        mpoint("findSub:IMDb后")
        val queryTitle = imdb?.title ?: cleanTitle
        val queryYear = imdb?.year ?: year
        val query = if (queryYear != null) "$queryTitle $queryYear" else queryTitle
        Log.d(TAG, "IMDb=${imdb?.imdbId} 查询词=$query")

        // 第二步/第三步：默认优先 OpenSubtitles（命中率高、不依赖 CFclient），
        // 仅在未命中/额度不足时才走 Assrt；搜索本身免费，只有下载才扣额度。
        return if (PREFER_OPENSUBTITLES_FIRST) {
            mpoint("findSub:OS前")
            val os = findOpenSubtitle(context, contentKey, imdb?.imdbId, queryTitle, queryYear)
            mpoint("findSub:OS后")
            os ?: run {
                Log.d(TAG, "OpenSubtitles 未命中，尝试 Assrt")
                mpoint("findSub:Assrt前")
                val r = findAssrtSubtitle(context, contentKey, query)
                mpoint("findSub:Assrt后")
                r
            }
        } else {
            findAssrtSubtitle(context, contentKey, query) ?: run {
                Log.d(TAG, "Assrt 未命中，尝试 OpenSubtitles")
                findOpenSubtitle(context, contentKey, imdb?.imdbId, queryTitle, queryYear)
            }
        }
    }

    /** Assrt 搜索/下载，失败返回 null */
    private fun findAssrtSubtitle(context: Context, contentKey: String, query: String): Result? {
        if (!assrtAvailable()) {
            Log.d(TAG, "Assrt 处于网络失败跳过窗口，直接回退")
            return null
        }
        throttle()
        val searchBody = get("$ASSRT_BASE/sub/search?token=$ASSRT_TOKEN&q=${encode(query)}&cnt=10", GB18030, fast = true)
        if (searchBody == null) {
            markAssrtUnavailable()
            Log.w(TAG, "Assrt 搜索请求失败: $query")
            return null
        }
        val searchJson = runCatching { JSONObject(searchBody) }.getOrNull()
        if (searchJson == null) {
            Log.w(TAG, "Assrt 搜索响应解析失败: ${searchBody.take(200)}")
            return null
        }
        // Assrt 业务错误（如配额超限 / invalid token）在 status != 0 时给出
        val apiStatus = searchJson.optInt("status", 0)
        if (apiStatus != 0) {
            val msg = searchJson.optString("message", "")
            if (isQuotaError(0, msg)) {
                pendingHint = "Assrt 配额不足或请求过于频繁，已尝试其他字幕源"
                markAssrtUnavailable()
            }
            Log.w(TAG, "Assrt 搜索业务错误 status=$apiStatus msg=$msg body=${searchBody.take(200)}")
            return null
        }
        val subs = searchJson.optJSONObject("sub")?.optJSONArray("subs")
        if (subs == null || subs.length() == 0) {
            Log.w(TAG, "Assrt 无搜索结果: $query")
            return null
        }

        // 选最优：优先 SRT，其次 ASS（已支持转换）+ 简体中文；排除网盘占位
        var bestId: Int? = null
        var bestLabel = ""
        var bestScore = Int.MAX_VALUE
        for (i in 0 until subs.length()) {
            val o = subs.optJSONObject(i) ?: continue
            val subtype = o.optString("subtype", "")
            val isSrt = subtype.contains("srt", ignoreCase = true) || subtype.contains("subrip", ignoreCase = true)
            val isAss = subtype.contains("ass", ignoreCase = true) || subtype.contains("ssa", ignoreCase = true)
            if (!isSrt && !isAss) continue
            // 同名不同片的字幕（如 Alpha Males 剧集冒充 Alpha 电影）直接排除
            val title = o.optString("native_name", "").ifBlank { o.optString("videoname", "") }
            if (!titleCompatible(query, title)) continue
            val lang = o.optJSONObject("lang")?.optJSONObject("langlist")
            val isChs = lang?.optBoolean("langchs", false) == true
            val vote = o.optInt("vote_score", 0)
            val down = o.optInt("down_count", 0)
            val score = (if (isSrt) 0 else 30) + (if (isChs) 0 else 20) - minOf(vote, 10) - minOf(down / 100, 10)
            if (score < bestScore) {
                bestScore = score
                bestId = o.optInt("id")
                bestLabel = o.optString("native_name", "").ifBlank { o.optString("videoname", "") }
            }
        }
        if (bestId == null) {
            Log.w(TAG, "Assrt 未找到可用中文字幕(srt/ass): $query，共${subs.length()}条")
            return null
        }

        // detail 拿直链（节流），下载
        throttle()
        val detailBody = get("$ASSRT_BASE/sub/detail?token=$ASSRT_TOKEN&id=$bestId", GB18030, fast = true)
        if (detailBody == null) {
            markAssrtUnavailable()
            Log.w(TAG, "Assrt detail 请求失败: id=$bestId")
            return null
        }
        val downUrl = runCatching {
            val arr = JSONObject(detailBody).optJSONObject("sub")?.optJSONArray("subs")
            val first = arr?.optJSONObject(0)
            first?.optString("url", "")?.replace("\\/", "/")
        }.getOrNull()?.takeIf { it.startsWith("http") } ?: return null

        val bytes = getBytes(downUrl, fast = true) ?: run {
            markAssrtUnavailable()
            return null
        }
        val srtText = parseToSrt(bytes)
        if (srtText == null || !hasUsableCues(srtText)) {
            Log.w(TAG, "Assrt 字幕解析失败或无有效中文 cue，不缓存: id=$bestId")
            markInvalidSub(contentKey)
            return null
        }
        val file = File(subtitleDir(context), "${md5(contentKey)}.srt")
        file.writeText(srtText, Charsets.UTF_8)
        Log.d(TAG, "Assrt 字幕下载成功: id=$bestId label=$bestLabel -> ${file.name} (${file.length()} bytes)")
        return Result(file, bestLabel)
    }

    /** 返回本地缓存的字幕文件（存在、非空且是有效 SRT 文本才命中；旧版错误缓存的 zip 会自动失效重下） */
    fun cachedSubtitle(context: Context, contentKey: String): File? {
        val f = File(subtitleDir(context), "${md5(contentKey)}.srt")
        if (!f.exists() || f.length() <= 40) return null
        val text = try {
            f.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        } catch (_: Throwable) {
            return null
        }
        if (text.startsWith("PK") || text.contains("[Script Info]", ignoreCase = true)) {
            Log.w(TAG, "缓存字幕无效（旧格式），删除重下: ${f.name}")
            f.delete()
            return null
        }
        val normalized = normalizeSrtTiming(text)
        if (!hasUsableCues(normalized)) {
            Log.w(TAG, "缓存字幕无有效中文 cue，删除并暂停重试: ${f.name}")
            f.delete()
            markInvalidSub(contentKey)
            return null
        }
        // 旧缓存用点号时间轴时就地规范化，ExoPlayer 才能解析出 cue
        if (normalized != text) runCatching { f.writeText(normalized, Charsets.UTF_8) }
        return f
    }

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    /** 清洗片名：去 |MULTI| 前缀、提取尾部 (年份)，返回 (片名, 年份) */
    private fun cleanTitleAndYear(raw: String): Pair<String, Int?> {
        var t = raw.trim()
        // 去 |XXX| 前缀（如 |MULTI|）
        t = t.replace(Regex("^\\|[^^|]*\\|\\s*"), "").trim()
        var year: Int? = null
        val m = Regex("\\((\\d{4})\\)\\s*$").find(t)
        if (m != null) {
            year = m.groupValues[1].toIntOrNull()
            t = t.substring(0, m.range.first).trim()
        }
        return t to year
    }
}
