package com.example.composedtv.data.remote

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * worker4iptv 后端 API 客户端（Compose TV 版）
 *
 * 支持多用户会话存储：可保存多个已登录用户的 token，在用户选择界面快速切换。
 * 当前活跃用户的 token 用于所有需认证的 API 调用。
 */
object ApiClient {

    private const val TAG = "ApiClient"

    /**
     * 后台服务器缺省值（纯 IP，不带协议）。
     * 未显式指定协议时，所有请求按 http → https 顺序自动尝试，成功后记住该协议。
     */
    const val DEFAULT_BASE_URL = "144.24.81.84"
    private const val KEY_BASE_URL = "base_url"

    /** 用户配置的服务器地址：纯 host[:port][/path]，或显式带 http(s):// 的完整地址 */
    var baseUrl: String = DEFAULT_BASE_URL
        private set

    /** 最近一次连接成功的协议；null 表示尚未探测，严格按 http → https 顺序 */
    private var activeScheme: String? = null
    /** 带协议的完整地址（供 hlsProxyUrl 与请求模板使用），初始按 http 优先 */
    private var activeBaseUrl: String = "http://$DEFAULT_BASE_URL"

    /**
     * 展示用的完整服务器地址：`http://<配置地址>`（用户显式写 https:// 时保留 https）。
     * 与实际请求地址 [activeBaseUrl] 分离：不随协议探测结果变化，供服务器信息、登录页二维码使用。
     */
    val effectiveBaseUrl: String get() = defaultActiveUrl(baseUrl)

    private var prefs: SharedPreferences? = null
    /** 应用 Context（由 init 注入，用于访问 filesDir） */
    private var appContext: Context? = null
    private const val PREFS_NAME = "composedtv_prefs"
    private const val KEY_TOKEN = "auth_token"
    private const val KEY_USER = "auth_user"
    private const val KEY_STORED_USERS = "stored_users"
    private const val KEY_LAST_LOGIN_USERNAME = "last_login_username"
    /** 未登录 / 游客的存储作用域标识 */
    private const val SCOPE_GUEST = "guest"
    /** 登录用户存储作用域前缀：u_<userId|username> */
    private const val SCOPE_PREFIX_USER = "u_"
    /** 与用户无关的公开数据缓存目录名 */
    private const val CACHE_DIR_SHARED = "_shared"
    /** 旧版（无用户后缀）SP 迁移标记前缀 */
    private const val KEY_MIGRATED_PREFIX = "migrated_pref_"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    // 2.5GB 电视盒上，节目列表页多个协程并发拉源/频道/收藏/海报，OkHttp 默认的
    // maxRequests=64 + 64 条空闲连接会让 native 虚拟内存暴涨，触发 MTK LMK 杀前台。
    // 严格限制并发与连接数：API 请求都是小 JSON，4 并发/4 空闲连接足够。
    private val client = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 4
        })
        .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    fun init(context: Context) {
        val ctx = context.applicationContext
        prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        appContext = ctx
        // 恢复用户自定义的服务器地址；本地无配置或配置非法时使用缺省 IP
        baseUrl = normalizeBaseUrl(prefs?.getString(KEY_BASE_URL, null)) ?: DEFAULT_BASE_URL
        activeScheme = null
        activeBaseUrl = defaultActiveUrl(baseUrl)
        // 清理过期的每日缓存（昨天及以前的）
        cleanOldDailyCache()
    }

    /* ====================== 服务器地址设置 ====================== */

    /** 是否正在使用缺省服务器地址 */
    val isDefaultBaseUrl: Boolean get() = baseUrl.equals(DEFAULT_BASE_URL, ignoreCase = true)

    /** 拆出用户显式指定的协议；返回 (协议?, 不含协议的地址) */
    private fun splitServer(server: String): Pair<String?, String> {
        val idx = server.indexOf("://")
        if (idx < 0) return null to server
        val s = server.substring(0, idx).lowercase(Locale.US)
        return if (s == "http" || s == "https") s to server.substring(idx + 3) else null to server
    }

    /** 未探测出协议前的默认完整地址：显式协议则用之，否则按 http 优先 */
    private fun defaultActiveUrl(server: String): String {
        val (scheme, core) = splitServer(server)
        return scheme?.let { server } ?: "http://$core"
    }

    /** 本次连接要尝试的协议顺序：成功过的协议优先，随后严格 http → https */
    private fun schemeCandidates(): List<String> {
        val (explicit, _) = splitServer(baseUrl)
        val ordered = explicit?.let { listOf(it) } ?: listOf("http", "https")
        return (listOfNotNull(activeScheme) + ordered).distinct()
    }

    /** 保留 host / port / path / query，只替换协议，生成按序尝试的 URL 列表 */
    private fun schemeVariants(url: String): List<String> {
        val idx = url.indexOf("://")
        if (idx < 0) return listOf(url)
        val tail = url.substring(idx)
        return schemeCandidates().map { "$it$tail" }
    }

    /** 记录成功协议，并同步 hlsProxyUrl 使用的完整地址 */
    private fun applyActiveScheme(scheme: String) {
        activeScheme = scheme
        val (explicit, core) = splitServer(baseUrl)
        activeBaseUrl = if (explicit != null) baseUrl else "$scheme://$core"
    }

    /**
     * 规范化服务器地址：
     * - 可只填 IP / 域名 / host:port / 带路径前缀；此时不带协议，由请求层按 http → https 自动探测
     * - 写 `http://` 前缀等同于不写（仍自动探测），只有显式 `https://` 才固定协议
     * - 去尾斜杠，拒绝空格、查询串、片段与非法主机名
     * 返回 null 表示地址不可用。
     */
    fun normalizeBaseUrl(raw: String?): String? {
        val s = raw?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        if (s.any { it.isWhitespace() }) return null
        val hasScheme = s.contains("://")
        val uri = try {
            URI(if (hasScheme) s else "http://$s")
        } catch (e: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (host.isBlank() || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = (uri.path ?: "").trimEnd('/')
        val core = "$host$port$path"
        // http:// 只是展示前缀，不固定协议（仍按 http → https 探测）；显式 https:// 才固定
        return if (hasScheme && scheme == "https") "https://$core" else core
    }

    /**
     * 保存并切换后台服务器；地址非法或未初始化时返回 false。
     * 地址真的变化时会重置协议探测（重新按 http → https 尝试），并清除旧服务器的登录态与缓存。
     */
    fun setBaseUrl(raw: String): Boolean {
        val normalized = normalizeBaseUrl(raw) ?: return false
        val p = prefs ?: return false
        p.edit().putString(KEY_BASE_URL, normalized).apply()
        if (normalized == baseUrl) return true
        baseUrl = normalized
        activeScheme = null
        activeBaseUrl = defaultActiveUrl(normalized)
        clearServerScopedData()
        Log.d(TAG, "API 服务器已切换为 $baseUrl（按 http→https 探测）")
        return true
    }

    /** 恢复缺省服务器地址，并清除旧服务器的会话与缓存 */
    fun resetBaseUrl() {
        prefs?.edit()?.remove(KEY_BASE_URL)?.apply()
        if (baseUrl != DEFAULT_BASE_URL) {
            baseUrl = DEFAULT_BASE_URL
            activeScheme = null
            activeBaseUrl = defaultActiveUrl(DEFAULT_BASE_URL)
            clearServerScopedData()
            Log.d(TAG, "API 服务器已恢复缺省 $baseUrl")
        }
    }

    /** 切换服务器后清掉只属于旧服务器的数据 */
    private fun clearServerScopedData() {
        token = null
        currentUser = null
        prefs?.edit()
            ?.remove(KEY_STORED_USERS)
            ?.remove(KEY_LAST_LOGIN_USERNAME)
            ?.apply()
        invalidateCache(channels = true, favorites = true, sources = true)
        // 每日磁盘缓存按天命名，当天文件仍可能被误当作新服务器数据，故全部删除
        runCatching { dailyCacheRoot()?.listFiles()?.forEach { f -> f.deleteRecursively() } }
    }

    /* ====================== 每日磁盘缓存（按用户隔离） ====================== */
    /** 每日缓存根目录：filesDir/daily_cache/ */
    private fun dailyCacheRoot(): File? {
        val ctx = appContext ?: return null
        val dir = File(ctx.filesDir, "daily_cache")
        if (!dir.exists()) dir.mkdirs()
        return if (dir.exists() && dir.isDirectory) dir else null
    }

    /**
     * 按用户隔离的每日缓存目录：filesDir/daily_cache/<scope>/
     * 承载频道列表、我的源等「与登录用户相关」的数据，避免多账号互相看到对方数据。
     */
    private fun dailyCacheDir(): File? = subCacheDir(storageScope)

    /**
     * 全局共享的每日缓存目录：filesDir/daily_cache/_shared/
     * 仅用于与用户无关的公开数据（公开源列表），避免每个账号重复下载同一份数据。
     */
    private fun sharedCacheDir(): File? = subCacheDir(CACHE_DIR_SHARED)

    private fun subCacheDir(name: String): File? {
        val root = dailyCacheRoot() ?: return null
        val dir = File(root, name)
        if (!dir.exists()) dir.mkdirs()
        return if (dir.exists() && dir.isDirectory) dir else null
    }

    /** 今天的日期字符串 yyyyMMdd，用于构造缓存文件名 */
    private fun todayStr(): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    /** 清理昨天及以前的每日缓存文件（共享目录 + 各用户目录） */
    private fun cleanOldDailyCache() {
        val root = dailyCacheRoot() ?: return
        val today = todayStr()
        try {
            cleanExpiredIn(sharedCacheDir(), today)
            root.listFiles()?.forEach { d -> if (d.isDirectory) cleanExpiredIn(d, today) }
        } catch (_: Exception) { }
    }

    private fun cleanExpiredIn(dir: File?, today: String) {
        val d = dir ?: return
        try {
            d.listFiles()?.forEach { f ->
                if (f.isFile && f.name.contains("_") && !f.name.startsWith("sources_$today")
                    && !f.name.startsWith("channels_$today")) {
                    f.delete()
                }
            }
        } catch (_: Exception) { }
    }

    /** 将 sourceId 转换为文件安全的名称（替换特殊字符） */
    private fun safeFileName(raw: String): String =
        raw.replace("[^a-zA-Z0-9._-]".toRegex(), "_")

    /**
     * 读每日磁盘缓存：成功返回 JSONArray，失败返回 null
     * @param userScoped true=读当前用户目录；false=读全局共享目录
     */
    private fun readDailyCache(filename: String, userScoped: Boolean = true): JSONArray? = runCatching {
        val dir = (if (userScoped) dailyCacheDir() else sharedCacheDir()) ?: return null
        val f = File(dir, filename)
        if (!f.exists() || !f.isFile) return null
        val text = f.readText(Charsets.UTF_8)
        if (text.isBlank()) return null
        JSONArray(text)
    }.getOrNull()

    /** 写每日磁盘缓存（@param userScoped 同 [readDailyCache]） */
    private fun writeDailyCache(filename: String, arr: JSONArray, userScoped: Boolean = true) {
        runCatching {
            val dir = (if (userScoped) dailyCacheDir() else sharedCacheDir()) ?: return
            val f = File(dir, filename)
            f.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    /* ====================== 内存缓存 ====================== */
    private var cachedPublicSources: List<ApiSource>? = null
    private var cachedMySources: List<ApiSource>? = null
    /**
     * 各源频道列表的内存缓存。电视盒内存有限，最多保留 1 个源；
     * 访问顺序即 LRU，超限淘汰最久未用的源，避免多源全量频道长期驻留。
     */
    private val cachedChannels = object : LinkedHashMap<String, List<ApiChannel>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ApiChannel>>?): Boolean {
            return size > 1
        }
    }
    private var cachedFavorites: List<ApiFavorite>? = null

    fun invalidateCache(channels: Boolean = false, favorites: Boolean = false, sources: Boolean = false) {
        if (sources) {
            cachedPublicSources = null
            cachedMySources = null
        }
        if (channels) cachedChannels.clear()
        if (favorites) cachedFavorites = null
    }

    /**
     * 只清除「频道表（节目单）」缓存：内存 + 当日磁盘缓存。
     *
     * 与 [invalidateCache] 的区别：这里连磁盘上的 channels_*.json 一起删掉，
     * 下次 [getChannels] 必然走网络；登录态、源列表、收藏都不受影响。
     *
     * @param sourceId 指定源；传 null 表示清空所有源的频道表缓存
     */
    fun invalidateChannelCache(sourceId: String? = null) {
        synchronized(cachedChannels) {
            if (sourceId == null) cachedChannels.clear() else cachedChannels.remove(sourceId)
        }
        runCatching {
            val prefix = if (sourceId == null) "channels_" else "channels_${safeFileName(sourceId)}_"
            // 频道表按用户隔离存放在用户目录，但历史版本/共享目录里也可能残留同名文件，一并清理
            listOfNotNull(dailyCacheDir(), sharedCacheDir()).forEach { dir ->
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith(prefix)) f.delete()
                }
            }
            Log.d(TAG, "已清空频道表缓存: ${sourceId ?: "全部"}")
        }
    }

    /**
     * 清除「源列表」缓存：内存 + 当日磁盘文件（sources_*.json）。
     *
     * 后台删除/新增源后，只清内存不够——当天磁盘文件还在，[getPublicSources] /
     * [getMySources] 仍会命中旧文件，界面就永远看不到变化。
     */
    fun invalidateSourceCache() {
        cachedPublicSources = null
        cachedMySources = null
        runCatching {
            listOfNotNull(dailyCacheDir(), sharedCacheDir()).forEach { dir ->
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith("sources_")) f.delete()
                }
            }
            Log.d(TAG, "已清空源列表缓存（内存 + 磁盘）")
        }
    }

    /* ====================== 认证态 ====================== */

    var token: String?
        get() = prefs?.getString(KEY_TOKEN, null)
        private set(v) {
            prefs?.edit()?.putString(KEY_TOKEN, v)?.apply()
        }

    var currentUser: ApiUser?
        get() {
            val raw = prefs?.getString(KEY_USER, null) ?: return null
            return try {
                val o = JSONObject(raw)
                ApiUser(
                    id = o.optString("id", ""),
                    username = o.optString("username", ""),
                    role = o.optString("role", "").takeIf { it.isNotEmpty() },
                    needsDefaultSource = o.optBoolean("needsDefaultSource", false)
                )
            } catch (e: Exception) { null }
        }
        private set(v) {
            if (v == null) prefs?.edit()?.remove(KEY_USER)?.apply()
            else prefs?.edit()?.putString(KEY_USER, JSONObject().apply {
                put("id", v.id); put("username", v.username)
                put("role", v.role); put("needsDefaultSource", v.needsDefaultSource)
            }.toString())?.apply()
        }

    val isLoggedIn: Boolean get() = !token.isNullOrEmpty()

    /* ====================== 用户存储作用域（持久化隔离） ====================== */

    /** 当前用户的存储作用域：登录用户 = "u_<userId|用户名>"，未登录/游客 = "guest"。
     *
     *  所有「用户级」持久化（播放设置、续播记录、播放模式记忆、频道/我的源缓存）
     *  都按该标识隔离到各自的 SharedPreferences / 缓存目录，多账号互不干扰。 */
    val storageScope: String
        get() {
            val u = currentUser
            val raw = when {
                u == null -> ""
                u.id.isNotBlank() -> u.id
                else -> u.username
            }
            return if (raw.isBlank()) SCOPE_GUEST else SCOPE_PREFIX_USER + safeFileName(raw)
        }

    /** 生成按用户隔离的 SharedPreferences 名（各模块的持久化统一走这里） */
    fun userSpName(base: String): String = "${base}_$storageScope"

    /**
     * 一次性迁移：把旧版（升级前、无用户后缀）SP 的内容复制给当前用户作用域，
     * 使老用户升级后不会丢掉原有设置。
     *
     * 每个 (SP 名, 作用域) 组合只执行一次；目标 SP 已有数据时不再覆盖。
     */
    fun migrateLegacyPref(context: Context, legacyName: String) {
        val global = prefs ?: return
        val markKey = KEY_MIGRATED_PREFIX + legacyName + "_" + storageScope
        if (global.getBoolean(markKey, false)) return
        global.edit().putBoolean(markKey, true).apply()

        val legacy = context.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
        val old = legacy.all
        if (old.isEmpty()) return
        val target = context.getSharedPreferences(userSpName(legacyName), Context.MODE_PRIVATE)
        if (target.all.isNotEmpty()) return

        val ed = target.edit()
        for ((k, v) in old) {
            when (v) {
                is String -> ed.putString(k, v)
                is Int -> ed.putInt(k, v)
                is Long -> ed.putLong(k, v)
                is Boolean -> ed.putBoolean(k, v)
                is Float -> ed.putFloat(k, v)
                is Set<*> -> ed.putStringSet(k, v.filterIsInstance<String>().toSet())
            }
        }
        ed.apply()
        Log.d(TAG, "迁移旧版持久化到用户作用域: $legacyName -> ${userSpName(legacyName)}")
    }

    /* ====================== 多用户存储 ====================== */

    /** 获取所有已存储的用户会话（不含当前活跃用户重复） */
    fun getStoredUsers(): List<StoredUser> {
        val raw = prefs?.getString(KEY_STORED_USERS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<StoredUser>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(StoredUser(
                    username = o.optString("username", ""),
                    token = o.optString("token", ""),
                    userId = o.optString("userId", ""),
                    role = o.optString("role", "").takeIf { it.isNotEmpty() },
                    rememberPwd = o.optBoolean("rememberPwd", false)
                ))
            }
            list
        } catch (e: Exception) { emptyList() }
    }

    /** 保存/更新一个用户会话到存储列表（按 username 去重） */
    private fun saveStoredUser(user: StoredUser) {
        val users = getStoredUsers().filter { it.username != user.username }.toMutableList()
        users.add(user)
        val arr = JSONArray()
        users.forEach { u ->
            arr.put(JSONObject().apply {
                put("username", u.username)
                put("token", u.token)
                put("userId", u.userId)
                put("role", u.role ?: JSONObject.NULL)
                put("rememberPwd", u.rememberPwd)
            })
        }
        prefs?.edit()?.putString(KEY_STORED_USERS, arr.toString())?.apply()
    }

    /** 从存储列表中移除一个用户 */
    fun removeStoredUser(username: String) {
        val users = getStoredUsers().filter { it.username != username }
        val arr = JSONArray()
        users.forEach { u ->
            arr.put(JSONObject().apply {
                put("username", u.username)
                put("token", u.token)
                put("userId", u.userId)
                put("role", u.role ?: JSONObject.NULL)
                put("rememberPwd", u.rememberPwd)
            })
        }
        prefs?.edit()?.putString(KEY_STORED_USERS, arr.toString())?.apply()
    }

    /** 以游客身份进入（清除当前活跃 token，但不删除存储的用户） */
    fun enterAsGuest() {
        token = null
        currentUser = null
        invalidateCache(channels = true, favorites = true, sources = true)
    }

    /* ====================== 上次登录用户名 ====================== */

    /** 获取上次成功登录的用户名（仅供登录界面预填，不参与鉴权） */
    fun getLastLoginUsername(): String? =
        prefs?.getString(KEY_LAST_LOGIN_USERNAME, null)?.takeIf { it.isNotEmpty() }

    /** 保存上次成功登录的用户名 */
    fun saveLastLoginUsername(username: String) {
        prefs?.edit()?.putString(KEY_LAST_LOGIN_USERNAME, username)?.apply()
    }

    /** 清除上次登录用户名 */
    fun clearLastLoginUsername() {
        prefs?.edit()?.remove(KEY_LAST_LOGIN_USERNAME)?.apply()
    }

    /* ====================== 代理 ====================== */

    fun hlsProxyUrl(playUrl: String): String {
        val enc = URLEncoder.encode(playUrl, "UTF-8")
        return "$activeBaseUrl/api/hls?url=$enc"
    }

    /* ====================== 基础请求 ====================== */

    private fun authedGet(path: String): Request.Builder {
        val b = Request.Builder().url("$activeBaseUrl$path").get()
        token?.let { b.header("Authorization", "Bearer $it") }
        return b
    }

    private fun authedSend(path: String, method: String, body: JSONObject?): Request.Builder {
        val b = Request.Builder().url("$activeBaseUrl$path").method(method,
            if (method == "GET" || method == "DELETE") null
            else body?.toString()?.toRequestBody(JSON)
        )
        b.header("Content-Type", "application/json")
        token?.let { b.header("Authorization", "Bearer $it") }
        return b
    }

    /**
     * 按 http → https 顺序连接后台。
     * - 用户未写协议：首次严格 http → https；成功后记住协议，后续优先用该协议（失败仍回退到全序）
     * - 用户显式写了 http(s)://：固定用该协议
     * - 只有 IOException（连不上 / TLS 握手失败 / 超时）才换协议；
     *   HTTP 4xx/5xx 说明协议已连通，属于业务错误，直接抛出不换协议。
     */
    private fun executeWithFallback(builder: Request.Builder): String {
        val req = builder.build()
        var lastIo: IOException? = null
        for (url in schemeVariants(req.url.toString())) {
            val attempt = req.newBuilder().url(url).build()
            try {
                val text = executeOnce(attempt)
                applyActiveScheme(attempt.url.scheme)
                return text
            } catch (e: IOException) {
                lastIo = e
                Log.w(TAG, "${attempt.url.scheme} 连接失败，尝试下一个协议: ${e.message}")
            }
        }
        throw lastIo ?: RuntimeException("无法连接服务器 $baseUrl")
    }

    private fun executeOnce(req: Request): String {
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = runCatching { JSONObject(text).optString("error", text) }.getOrDefault(text)
                throw RuntimeException("HTTP ${resp.code}: $msg")
            }
            return text
        }
    }

    private fun exec(builder: Request.Builder): JSONObject {
        val text = executeWithFallback(builder)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun execArray(builder: Request.Builder): JSONArray = parseArray(executeWithFallback(builder))

    private fun parseStatus(v: Any?): Int = when (v) {
        is Int -> v
        is String -> v.toIntOrNull() ?: -1
        else -> -1
    }

    private fun parseArray(body: String): JSONArray {
        val json = body.trim()
        return if (json.startsWith("[")) {
            JSONArray(body)
        } else {
            val obj = JSONObject(body)
            val data = if (obj.has("data")) obj.get("data") else obj
            when (data) {
                is JSONArray -> data
                else -> JSONArray().also { it.put(data) }
            }
        }
    }

    /* ====================== 公开接口 ====================== */

    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        try { getPublicSources(); true } catch (e: Throwable) {
            Log.w(TAG, "ping failed: ${e.message}"); false
        }
    }

    /**
     * 实时英文字幕翻译（en→zh）：仅对已确认的 final 句调用，短超时、失败由调用方静默回退英文。
     * 复用现有 OkHttpClient 与 http→https 协议探测，不额外建连接池（低内存盒友好）。
     */
    suspend fun translateSubtitle(text: String): String? = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("text", text)
            .put("from", "en")
            .put("to", "zh")
        // 翻译是实时字幕旁路，绝不能拖慢 ASR：用协程超时封顶（含 http/https 协议探测重试）
        val resp = withTimeout(1_800L) { exec(authedSend("/api/translate", "POST", body)) }
        if (resp.has("error")) return@withContext null
        resp.optString("text").ifBlank { null }
    }

    suspend fun getPublicSources(): List<ApiSource> = withContext(Dispatchers.IO) {
        // 1. 内存缓存
        cachedPublicSources?.let { return@withContext it }
        // 2. 每日磁盘缓存
        val today = todayStr()
        val cacheFile = "sources_public_$today.json"
        // 公开源与用户无关：存共享目录，多账号复用同一份，避免重复下载
        readDailyCache(cacheFile, userScoped = false)?.let { arr ->
            val list = parseSourcesFromJson(arr)
            if (list.isNotEmpty()) {
                cachedPublicSources = list
                Log.d(TAG, "命中每日缓存: $cacheFile (${list.size} 个源)")
                return@withContext list
            }
        }
        // 3. 网络拉取
        val json = execArray(authedGet("/api/public-sources"))
        val list = parseSourcesFromJson(json)
        cachedPublicSources = list
        // 写入每日缓存（共享目录）
        writeDailyCache(cacheFile, json, userScoped = false)
        list
    }

    private fun parseSourcesFromJson(arr: JSONArray): List<ApiSource> {
        val list = mutableListOf<ApiSource>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(ApiSource(
                id = o.optString("id", ""),
                name = o.optString("name", o.optString("id", "未命名源")),
                url = o.optString("url", ""),
                local = o.optBoolean("local", false),
                public = o.optBoolean("public", true)
            ))
        }
        return list
    }

    suspend fun getChannels(sourceId: String): List<ApiChannel> = withContext(Dispatchers.IO) {
        // 1. 内存缓存
        cachedChannels[sourceId]?.let { return@withContext it }
        // 2. 每日磁盘缓存
        val today = todayStr()
        val cacheFile = "channels_${safeFileName(sourceId)}_$today.json"
        readDailyCache(cacheFile)?.let { arr ->
            val list = parseChannelsFromJson(arr)
            if (list.isNotEmpty()) {
                cachedChannels[sourceId] = list
                Log.d(TAG, "命中每日缓存: $cacheFile (${list.size} 个频道, sourceId=$sourceId)")
                return@withContext list
            }
        }
        // 3. 网络拉取
        val path = "/api/channels?sourceId=${URLEncoder.encode(sourceId, "UTF-8")}"
        val json = execArray(authedGet(path))
        val list = parseChannelsFromJson(json)
        cachedChannels[sourceId] = list
        // 写入每日缓存
        writeDailyCache(cacheFile, json)
        list
    }

    private fun parseChannelsFromJson(arr: JSONArray): List<ApiChannel> {
        val total = arr.length()
        val list = ArrayList<ApiChannel>(total)
        for (i in 0 until total) {
            val o = arr.getJSONObject(i)
            list.add(ApiChannel(
                id = o.optString("id", "ch_$i"),
                name = o.optString("n", "未命名频道"),
                group = o.optString("g", ""),
                logo = o.optString("l", ""),
                url = o.optString("u", ""),
                status = o.optString("s", ""),
                checkedAt = o.optLong("t", 0L),
                checkError = o.optString("e", ""),
                ua = o.optString("ua", ""),
                rf = o.optString("rf", ""),
                lastStatus = parseStatus(o.opt("k")),
                country = o.optString("c", ""),
                countryAttr = o.optString("a", ""),
                langs = run {
                    val larr = o.optJSONArray("g2") ?: run {
                        o.optJSONArray("langs") ?: o.optString("langs", "")
                            .takeIf { it.isNotEmpty() }?.split(",")?.map { it.trim() }
                    }
                    when (larr) {
                        is org.json.JSONArray -> (0 until larr.length()).map { larr.getString(it) }
                        is List<*> -> larr.mapNotNull { it?.toString() }
                        else -> emptyList()
                    }
                }
            ))
        }
        return list
    }

    suspend fun getGuestStart(): ApiChannel? = withContext(Dispatchers.IO) {
        try {
            val o = exec(authedGet("/api/guest-start"))
            if (o.optString("sourceId", "").isNotEmpty() && o.optString("url", "").isNotEmpty()) {
                ApiChannel(
                    id = o.optString("sourceId", "guest"),
                    name = o.optString("name", "起始频道"),
                    group = "",
                    logo = "",
                    url = o.optString("url", ""),
                    status = "", checkedAt = 0, checkError = "",
                    lastStatus = -1, country = o.optString("country", ""),
                    ua = o.optString("ua", ""), rf = o.optString("rf", "")
                )
            } else null
        } catch (e: Throwable) { null }
    }

    /* ====================== 需登录接口 ====================== */

    suspend fun getMySources(): List<ApiSource> = withContext(Dispatchers.IO) {
        // 1. 内存缓存
        cachedMySources?.let { return@withContext it }
        // 2. 每日磁盘缓存
        val today = todayStr()
        val cacheFile = "sources_my_$today.json"
        readDailyCache(cacheFile)?.let { arr ->
            val list = parseMySourcesFromJson(arr)
            if (list.isNotEmpty()) {
                cachedMySources = list
                Log.d(TAG, "命中每日缓存: $cacheFile (${list.size} 个我的源)")
                return@withContext list
            }
        }
        // 3. 网络拉取
        val json = execArray(authedGet("/api/mysources"))
        val list = parseMySourcesFromJson(json)
        cachedMySources = list
        writeDailyCache(cacheFile, json)
        list
    }

    private fun parseMySourcesFromJson(arr: JSONArray): List<ApiSource> {
        val list = mutableListOf<ApiSource>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(ApiSource(
                id = o.optString("id", ""),
                name = o.optString("name", o.optString("id", "未命名源")),
                url = o.optString("url", ""),
                local = o.optBoolean("local", false),
                public = o.optBoolean("public", false),
                ownerId = o.optString("ownerId", ""),
                ownerName = o.optString("ownerName", "")
            ))
        }
        return list
    }

    /**
     * 获取所有可用源：登录用户 = 我的源 + 公开源；游客 = 公开源
     * 按 sourceId 去重。
     */
    suspend fun getAllSources(): List<ApiSource> = withContext(Dispatchers.IO) {
        val result = mutableMapOf<String, ApiSource>()
        if (isLoggedIn) {
            try {
                getMySources().forEach { result[it.id] = it }
            } catch (e: Throwable) {
                Log.w(TAG, "getMySources failed: ${e.message}")
            }
        }
        try {
            getPublicSources().forEach { result.putIfAbsent(it.id, it) }
        } catch (e: Throwable) {
            Log.w(TAG, "getPublicSources failed: ${e.message}")
        }
        result.values.toList()
    }

    suspend fun getFavorites(): List<ApiFavorite> = withContext(Dispatchers.IO) {
        cachedFavorites?.let { return@withContext it }
        val json = execArray(authedGet("/api/favorites"))
        val items = if (json.length() == 1 && json.getJSONObject(0).has("favorites")) {
            json.getJSONObject(0).getJSONArray("favorites")
        } else {
            json
        }
        val list = mutableListOf<ApiFavorite>()
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val ch = when {
                o.has("channel") && o.get("channel") is JSONObject -> o.getJSONObject("channel")
                o.has("item") && o.get("item") is JSONObject -> o.getJSONObject("item")
                o.has("source") && o.get("source") is JSONObject -> o.getJSONObject("source")
                else -> o
            }
            val name = o.optString("name", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("name", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("title", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("channelName", "").takeIf { it.isNotEmpty() }
                ?: "未命名频道"
            val url = o.optString("url", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("url", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("channelUrl", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("streamUrl", "").takeIf { it.isNotEmpty() }
                ?: ""
            val logo = o.optString("logo", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("logo", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("logoUrl", "").takeIf { it.isNotEmpty() }
            val country = o.optString("country", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("country", "").takeIf { it.isNotEmpty() }
            val sid = o.optString("sourceId", "").takeIf { it.isNotEmpty() }
                ?: ch.optString("sourceId", "").takeIf { it.isNotEmpty() }
            list.add(ApiFavorite(
                // hls4iptv 后端不返回 id，用 url 作为唯一标识（后端按 url 去重/删除）
                id = o.optString("id", "").takeIf { it.isNotEmpty() } ?: url,
                url = url,
                country = country ?: "",
                sourceId = sid,
                name = name,
                logo = logo,
                status = o.optString("status", "").takeIf { it.isNotEmpty() }
                    ?: ch.optString("status", "").takeIf { it.isNotEmpty() },
                ua = ch.optString("ua", "").takeIf { it.isNotEmpty() } ?: o.optString("ua", ""),
                rf = ch.optString("rf", "").takeIf { it.isNotEmpty() } ?: o.optString("rf", "")
            ))
        }
        cachedFavorites = list
        list
    }

    suspend fun addFavorite(url: String, name: String, logo: String?, country: String): String {
        val result = withContext(Dispatchers.IO) {
            // hls4iptv 后端要求 body 嵌套在 channel 字段下
            val channel = JSONObject().apply {
                put("url", url)
                put("name", name)
                put("country", country)
                if (!logo.isNullOrEmpty()) put("logo", logo)
            }
            val body = JSONObject().apply { put("channel", channel) }
            exec(authedSend("/api/favorites", "POST", body))
        }
        invalidateCache(favorites = true)
        // hls4iptv 后端不返回单独的 id，用 url 作为唯一标识
        // 后端返回 { favorites: [...], added: true }
        Log.d("ApiClient", "addFavorite 响应: ${result.optString("added", "?")} url=$url")
        return url
    }

    suspend fun removeFavorite(url: String) {
        withContext(Dispatchers.IO) {
            // hls4iptv 后端用 ?url= 查询参数删除，不是 ?id=
            exec(authedSend("/api/favorites?url=${URLEncoder.encode(url, "UTF-8")}", "DELETE", null))
        }
        invalidateCache(favorites = true)
    }

    /* ====================== 认证 ====================== */

    suspend fun auth(action: String, params: Map<String, String> = emptyMap(), rememberMe: Boolean = false): AuthResult =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply { put("action", action); params.forEach { put(it.key, it.value) } }
            return@withContext try {
                val o = exec(authedSend("/api/auth", "POST", body))
                val okField = o.optBoolean("ok", o.optBoolean("success", false))
                val t = o.optString("token", "").takeIf { it.isNotEmpty() }
                val userObj = if (o.has("user")) o.getJSONObject("user") else null
                val user = userObj?.let {
                    ApiUser(
                        id = it.optString("id", ""),
                        username = it.optString("username", ""),
                        role = it.optString("role", "").takeIf { r -> r.isNotEmpty() },
                        needsDefaultSource = it.optBoolean("needsDefaultSource", false)
                    )
                }
                val ok = if (action == "logout") okField else (t != null)
                if (ok) {
                    if (action != "logout" && t != null && user != null) {
                        // 登录/注册成功：保存活跃会话 + 存储到用户列表 + 记住用户名
                        token = t
                        currentUser = user
                        // 切换账号：清空上一个账号的内存缓存，避免串号看到对方数据
                        invalidateCache(channels = true, favorites = true, sources = true)
                        saveStoredUser(StoredUser(
                            username = user.username,
                            token = if (rememberMe) t else "",
                            userId = user.id,
                            role = user.role,
                            rememberPwd = rememberMe
                        ))
                        saveLastLoginUsername(user.username)
                    } else if (action == "logout" && okField) {
                        val uname = currentUser?.username
                        token = null
                        currentUser = null
                        if (uname != null) removeStoredUser(uname)
                        clearLastLoginUsername()
                    }
                }
                val msg = o.optString("message", "").takeIf { it.isNotEmpty() }
                    ?: o.optString("error", "").takeIf { it.isNotEmpty() }
                AuthResult(ok, t, user, msg)
            } catch (e: Throwable) {
                AuthResult(false, null, null, e.message ?: e.toString())
            }
        }

    /** 读取单个已存储用户（按用户名） */
    fun getStoredUser(username: String): StoredUser? =
        getStoredUsers().firstOrNull { it.username == username }

    /** 设置某用户是否“记住密码/自动登录”：关闭时同时清除已存 token（下次必输密码） */
    fun setRememberPwd(username: String, on: Boolean) {
        val users = getStoredUsers().toMutableList()
        val idx = users.indexOfFirst { it.username == username }
        if (idx < 0) return
        users[idx] = if (on) users[idx].copy(rememberPwd = true)
                     else users[idx].copy(rememberPwd = false, token = "")
        persistUsers(users)
    }

    /** 仅清除某用户已存 token（保留 rememberPwd 偏好，过期后重新登录可再次保存） */
    private fun clearUserToken(username: String) {
        val users = getStoredUsers().toMutableList()
        val idx = users.indexOfFirst { it.username == username }
        if (idx < 0) return
        users[idx] = users[idx].copy(token = "")
        persistUsers(users)
    }

    private fun persistUsers(users: List<StoredUser>) {
        val arr = JSONArray()
        users.forEach { u ->
            arr.put(JSONObject().apply {
                put("username", u.username)
                put("token", u.token)
                put("userId", u.userId)
                put("role", u.role ?: JSONObject.NULL)
                put("rememberPwd", u.rememberPwd)
            })
        }
        prefs?.edit()?.putString(KEY_STORED_USERS, arr.toString())?.apply()
    }

    /**
     * 凭已存储 token 直接登录（免输密码）。
     * 返回 true 表示登录成功；false 表示 token 缺失或已过期（过期 token 会被自动清除）。
     */
    suspend fun autoLogin(user: StoredUser): Boolean = withContext(Dispatchers.IO) {
        if (!user.rememberPwd || user.token.isEmpty()) return@withContext false
        return@withContext try {
            // 用存储 token 试探一次需鉴权的接口，验证是否仍有效（过期/失效会抛异常）
            token = user.token
            currentUser = ApiUser(
                id = user.userId,
                username = user.username,
                role = user.role,
                needsDefaultSource = false
            )
            // 切换账号：清空上一个账号的内存缓存，避免串号看到对方数据
            invalidateCache(channels = true, favorites = true, sources = true)
            getMySources()
            saveLastLoginUsername(user.username)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "autoLogin token 失效: ${e.message}")
            clearUserToken(user.username)
            token = null
            currentUser = null
            false
        }
    }

    fun logoutLocal() {
        val uname = currentUser?.username
        token = null
        currentUser = null
        if (uname != null) removeStoredUser(uname)
        invalidateCache(channels = true, favorites = true, sources = true)
    }
}
