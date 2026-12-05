package com.example.composedtv.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * 在线版本更新：检查最新版本 → 下载 APK → 拉起系统安装器。
 *
 * 数据源按优先级依次尝试：
 * 1. GitHub Releases（匿名）
 *    https://api.github.com/repos/chgy188/TV-APP4IPTV/releases/latest
 *    要求仓库为公开仓库，否则匿名请求只会拿到 404。
 * 2. 自建接口兜底
 *    http://144.24.81.84/api/app-version
 *    约定返回：{"versionName":"1.4.5","notes":"更新说明","apkUrl":"http://.../影直播-V1.4.5.apk","size":12345678}
 *
 * APK 下载到应用私有的外部 Download 目录（file provider 可读），下载完成后用
 * FileProvider 生成 content:// 交给系统安装器，避免 Android 7+ 的 FileUriExposedException。
 */
object AppUpdater {

    private const val TAG = "AppUpdater"

    const val GITHUB_RELEASES_API =
        "https://api.github.com/repos/chgy188/TV-APP4IPTV/releases/latest"
    const val FALLBACK_VERSION_JSON = "http://144.24.81.84/api/app-version"

    /** 安装用的 FileProvider authority，必须与 AndroidManifest 中的 ${applicationId}.fileprovider 一致 */
    val providerAuthorityOf: (Context) -> String = { "${it.packageName}.fileprovider" }

    data class UpdateInfo(
        val versionName: String,
        val notes: String,
        val apkUrl: String,
        val sizeBytes: Long,
    )

    sealed class CheckResult {
        /** 已是最新版本 */
        object UpToDate : CheckResult()

        /** 发现新版本 */
        data class Available(val info: UpdateInfo) : CheckResult()

        /** 检查失败（网络不通 / 数据源不可用） */
        data class Failed(val message: String) : CheckResult()
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    // ---------------------------------------------------------------- 版本号工具

    /** "v1.4.5" / "V1.4.5" / "1.4.5-beta" → "1.4.5" */
    fun normalizeVersion(raw: String?): String {
        val s = (raw ?: "").trim().removePrefix("v").removePrefix("V")
        val m = Regex("""\d+(\.\d+)*""").find(s)
        return m?.value ?: s
    }

    /** 语义化比较：返回 >0 表示 a 比 b 新 */
    fun compareVersions(a: String, b: String): Int {
        val pa = normalizeVersion(a).split(".").map { it.toIntOrNull() ?: 0 }
        val pb = normalizeVersion(b).split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x - y
        }
        return 0
    }

    // ---------------------------------------------------------------- 检查更新

    /** 阻塞调用，请在 IO 线程执行 */
    fun check(currentVersion: String): CheckResult {
        val current = normalizeVersion(currentVersion)

        runCatching { queryGithub() }
            .onFailure { Log.w(TAG, "GitHub 检查失败：${it.message}") }
            .getOrNull()
            ?.let { return decide(current, it) }

        runCatching { queryFallbackJson() }
            .onFailure { Log.w(TAG, "备用接口检查失败：${it.message}") }
            .getOrNull()
            ?.let { return decide(current, it) }

        return CheckResult.Failed("检查更新失败，请检查网络后重试")
    }

    private fun decide(current: String, info: UpdateInfo): CheckResult =
        if (compareVersions(info.versionName, current) > 0) CheckResult.Available(info)
        else CheckResult.UpToDate

    private fun queryGithub(): UpdateInfo? {
        val request = Request.Builder()
            .url(GITHUB_RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "YingZhiBo-TV")
            .build()

        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.d(TAG, "GitHub 返回 ${resp.code}")
                return null
            }
            val body = resp.body?.string() ?: return null
            val o = JSONObject(body)
            val tag = o.optString("tag_name")
            val notes = o.optString("body").trim().let { if (it.length > 300) it.take(300) + "…" else it }
            val assets = o.optJSONArray("assets") ?: return null

            var apkUrl: String? = null
            var size = 0L
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url").takeIf { it.isNotBlank() }
                    size = a.optLong("size")
                    break
                }
            }
            val url = apkUrl ?: return null
            return UpdateInfo(normalizeVersion(tag), notes, url, size)
        }
    }

    /** 备用数据源：读一个约定的 version json（自建服务器可直接返回该结构） */
    private fun queryFallbackJson(): UpdateInfo? {
        val request = Request.Builder().url(FALLBACK_VERSION_JSON).get().build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            if (!body.trimStart().startsWith("{")) return null
            val o = JSONObject(body)
            val ver = o.optString("versionName").takeIf { it.isNotBlank() } ?: return null
            val url = o.optString("apkUrl").takeIf { it.isNotBlank() } ?: return null
            return UpdateInfo(normalizeVersion(ver), o.optString("notes"), url, o.optLong("size"))
        }
    }

    // ---------------------------------------------------------------- 下载与安装

    /** 本地缓存文件名（保持 ASCII，避免个别 ROM 对中文名处理异常） */
    fun localApkName(versionName: String): String =
        "yingzhibo-V${normalizeVersion(versionName)}.apk"

    /**
     * 自行用 OkHttp 下载 APK 到应用私有的外部 Download 目录。
     *
     * 不用系统 DownloadManager：一是不少 TV 盒子精简了该服务，二是 DownloadManager 跑在
     * downloads provider 进程里，不继承 App 的 usesCleartextTraffic，对着 http 源的 APK
     * 会直接报 "Cleartext HTTP traffic not permitted"。自己下载还能回报进度。
     *
     * 阻塞调用，需在 IO 线程执行。
     */
    fun downloadApk(context: Context, info: UpdateInfo, onProgress: (Int) -> Unit): File {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException("无法访问下载目录")
        if (!dir.exists()) dir.mkdirs()

        val target = File(dir, localApkName(info.versionName))
        val part = File(dir, "${localApkName(info.versionName)}.part")
        if (target.exists()) target.delete()
        if (part.exists()) part.delete()

        val request = Request.Builder()
            .url(info.apkUrl)
            .header("User-Agent", "YingZhiBo-TV")
            .build()

        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("响应为空")
            val total = body.contentLength()

            body.byteStream().use { input ->
                FileOutputStream(part).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var read = 0L
                    var lastTick = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        out.write(buffer, 0, n)
                        read += n
                        if (total > 0) {
                            val percent = (read * 100 / total).toInt()
                            val now = System.currentTimeMillis()
                            if (now - lastTick >= 200 || percent >= 100) {
                                lastTick = now
                                onProgress(percent)
                            }
                        }
                    }
                    out.flush()
                }
            }

            if (total > 0 && part.length() != total) {
                throw IllegalStateException("下载不完整（${part.length()}/$total）")
            }
        }

        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        Log.d(TAG, "APK 下载完成：${target.absolutePath} (${target.length()} bytes)")
        return target
    }

    private fun apkFile(context: Context, versionName: String): File? {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        return File(dir, localApkName(versionName))
    }

    /**
     * 拉起系统安装器。
     *
     * @return true 表示安装界面已拉起；false 表示需要先授权"安装未知应用"或文件不存在
     */
    fun installApk(context: Context, versionName: String): Boolean {
        val file = apkFile(context, versionName)?.takeIf { it.exists() && it.length() > 0 }
            ?: run {
                Log.w(TAG, "APK 不存在，无法安装：${localApkName(versionName)}")
                return false
            }

        // Android 8.0+ 需要"安装未知应用"权限，未授权时先跳到系统设置页
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val opened = runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            Log.d(TAG, "未授予安装未知应用权限，跳设置页 opened=$opened")
            if (opened) return false
        }

        val uri = runCatching {
            FileProvider.getUriForFile(context, providerAuthorityOf(context), file)
        }.getOrElse {
            Log.e(TAG, "FileProvider 取 uri 失败：${it.message}")
            return false
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }
            .onFailure { Log.e(TAG, "拉起安装器失败：${it.message}") }
            .getOrDefault(false)
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0L -> ""
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        else -> "${bytes / 1024} KB"
    }
}