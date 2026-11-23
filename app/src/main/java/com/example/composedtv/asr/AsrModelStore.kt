package com.example.composedtv.asr

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.cancellation.CancellationException

/**
 * 模型下载/校验/解压/删除。
 *
 * - 全部落在 app 私有目录 filesDir/asr_models，不需要存储权限；
 * - 下载时边写边算 SHA-256，长度 + 摘要双重校验，避免弱网拿到坏文件；
 * - 先解到 .tmp 再整体改名，失败不会留下半套模型。
 */
class AsrModelStore(context: Context) {

    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, "asr_models")
    private val tmpRoot = File(root, ".tmp")
    private val mutex = Mutex()

    // 老设备（Android 5.1）系统根证书里没有新版 CA，必须用内置根证书的 TrustManager，
    // 否则 HTTPS 握手直接失败：Trust anchor for certification path not found
    private val client: OkHttpClient by lazy { CompatTls.newClient(appContext) }

    /**
     * 直连兜底客户端（忽略系统代理）。
     *
     * 场景：用户给电视配了 HTTP 代理，代理做了 HTTPS 中间人 →
     * 证书链既不在系统根也不在内置根里，握手必失败；而同一网络直连往往是通的。
     * 所以每个源都先走系统默认（可能带代理），失败后再直连重试一次。
     */
    private val directClient: OkHttpClient by lazy { CompatTls.newClient(appContext, ignoreSystemProxy = true) }

    private val clients: List<OkHttpClient> by lazy { listOf(client, directClient) }

    fun dirOf(spec: AsrModelSpec): File = File(root, spec.dirName)

    fun isReady(spec: AsrModelSpec): Boolean = readyCheck(spec, dirOf(spec))

    /**
     * 确保模型就绪；已就绪直接返回目录。
     * @param onProgress 0..100
     */
    suspend fun ensure(
        spec: AsrModelSpec,
        onProgress: (Int) -> Unit = {},
        shouldContinue: () -> Boolean = { true },
        /** 已下载字节 / 总字节，用于显示 MB 进度与速度 */
        onBytes: (Long, Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = dirOf(spec)
            if (readyCheck(spec, dir)) {
                onProgress(100)
                onBytes(spec.totalBytes, spec.totalBytes)
                return@withLock dir
            }
            root.mkdirs()
            deleteRecursively(dir)
            when (spec) {
                is AsrModelSpec.RemoteFiles -> installFiles(spec, dir, onProgress, onBytes, shouldContinue)
                is AsrModelSpec.RemoteZip -> installZip(spec, dir, onProgress, onBytes, shouldContinue)
            }
            if (!readyCheck(spec, dir)) throw IOException("模型安装后校验失败：${spec.label}")
            onProgress(100)
            dir
        }
    }

    fun deleteAll() {
        deleteRecursively(dirOf(AsrModelCatalog.ZIPFORMER))
        deleteRecursively(dirOf(AsrModelCatalog.VOSK))
        deleteRecursively(tmpRoot)
    }

    fun delete(spec: AsrModelSpec) {
        deleteRecursively(dirOf(spec))
    }

    // ===== 单文件模型 =====

    private suspend fun installFiles(
        spec: AsrModelSpec.RemoteFiles,
        destDir: File,
        onProgress: (Int) -> Unit,
        onBytes: (Long, Long) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        val tmp = File(tmpRoot, spec.dirName)
        // 不要每次清空：已下完的单文件保留，失败重试只补没下完的那部分
        if (!tmp.isDirectory) tmp.mkdirs()

        var done = 0L
        val total = spec.totalBytes.coerceAtLeast(1L)
        var lastPercent = -1
        fun report(deltaBase: Long, current: Long) {
            val percent = (((deltaBase + current) * 100) / total).toInt().coerceIn(0, 99)
            if (percent != lastPercent) {
                lastPercent = percent
                onProgress(percent)
            }
            onBytes(deltaBase + current, total)
        }

        for (file in spec.files) {
            val target = File(tmp, file.name)
            // 文件级续传：这个文件已经下满就跳过
            if (target.isFile && target.length() == file.size) {
                done += file.size
                report(done, 0)
                continue
            }
            downloadWithFallback(
                urls = file.urls,
                dest = target,
                expectedSize = file.size,
                expectedSha256 = file.sha256,
                onBytes = { cur -> report(done, cur) },
                shouldContinue = shouldContinue
            )
            done += file.size
            report(done, 0)
        }

        deleteRecursively(destDir)
        destDir.parentFile?.mkdirs()
        if (!tmp.renameTo(destDir)) {
            tmp.copyRecursively(destDir, overwrite = true)
            deleteRecursively(tmp)
        }
    }

    // ===== 压缩包模型（Vosk） =====

    private suspend fun installZip(
        spec: AsrModelSpec.RemoteZip,
        destDir: File,
        onProgress: (Int) -> Unit,
        onBytes: (Long, Long) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        val tmpZip = File(tmpRoot, spec.dirName + ".zip.part")
        val total = spec.zipSize.coerceAtLeast(1L)
        var lastPercent = -1
        downloadWithFallback(
            urls = spec.zipUrls,
            dest = tmpZip,
            expectedSize = spec.zipSize,
            expectedSha256 = spec.zipSha256,
            onBytes = { cur ->
                val percent = ((cur * 100) / total).toInt().coerceIn(0, 90)
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent)
                }
                onBytes(cur, total)
            },
            shouldContinue = shouldContinue
        )
        onProgress(92)

        val tmpDir = File(tmpRoot, spec.dirName + ".part")
        deleteRecursively(tmpDir)
        tmpDir.mkdirs()
        try {
            ZipInputStream(FileInputStream(tmpZip)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!shouldContinue()) throw CancellationException("模型解压已取消")
                    val rawName = entry.name
                    var rel = rawName.replace('\\', '/')
                    if (spec.zipRootDir.isNotEmpty() && rel.startsWith(spec.zipRootDir + "/")) {
                        rel = rel.substring(spec.zipRootDir.length + 1)
                    }
                    if (rel.isEmpty() || rel == spec.zipRootDir || rel.startsWith("/") || rel.contains("..")) {
                        zis.closeEntry()
                        continue
                    }
                    val out = File(tmpDir, rel)
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { os -> zis.copyTo(os) }
                    }
                    zis.closeEntry()
                }
            }
        } finally {
            deleteRecursively(tmpZip)
        }

        deleteRecursively(destDir)
        destDir.parentFile?.mkdirs()
        if (!tmpDir.renameTo(destDir)) {
            tmpDir.copyRecursively(destDir, overwrite = true)
            deleteRecursively(tmpDir)
        }
        onProgress(99)
    }

    // ===== 下载与校验 =====

    private suspend fun downloadWithFallback(
        urls: List<String>,
        dest: File,
        expectedSize: Long,
        expectedSha256: String?,
        onBytes: (Long) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        var lastError: Throwable? = null
        var attemptNo = 0
        for (url in urls) {
            for (attempt in 1..MAX_ATTEMPTS_PER_URL) {
                if (!shouldContinue()) throw CancellationException("模型下载已取消")
                attemptNo++
                try {
                    downloadResume(url, dest, expectedSize, onBytes, shouldContinue)
                    if (expectedSize > 0 && dest.length() != expectedSize) {
                        throw IOException("大小校验失败：${dest.length()} / $expectedSize")
                    }
                    if (!expectedSha256.isNullOrBlank()) {
                        val actual = sha256OfFile(dest)
                        if (!actual.equals(expectedSha256, ignoreCase = true)) {
                            dest.delete()
                            throw IOException("SHA-256 校验失败：$actual")
                        }
                        Log.d(TAG, "模型下载完成并校验通过：${dest.name} ${dest.length()}B")
                    }
                    return
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(
                        TAG,
                        "下载失败 #$attemptNo url=$url 已有=${dest.length()}B -> " +
                            "${t.javaClass.simpleName}: ${t.message}"
                    )
                    // 已下满但校验/断尾异常：这份数据是脏的，删掉整包重来
                    if (expectedSize > 0 && dest.length() >= expectedSize) dest.delete()
                    onBytes(dest.length())
                    if (attempt < MAX_ATTEMPTS_PER_URL) delay(RETRY_BACKOFF_MS * attempt)
                }
            }
        }
        val keptMb = String.format("%.1f", dest.length() / 1048576.0)
        throw IOException(
            "模型下载失败：${lastError?.message ?: "网络不可用"}（已保留 ${keptMb}MB，重试会续传）",
            lastError
        )
    }

    /** 单次连接：从 dest 现有长度开始 Range 续传；失败只保留 .part，下次接着下 */
    private fun downloadResume(
        url: String,
        dest: File,
        expectedSize: Long,
        onBytes: (Long) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        val have = if (dest.exists()) dest.length() else 0L
        if (expectedSize > 0 && have >= expectedSize) return
        dest.parentFile?.mkdirs()

        val builder = Request.Builder()
            .url(url)
            // hf-mirror 对无 UA 的请求偶发 403
            .header("User-Agent", "Mozilla/5.0 (Android TV; ComposedTV)")
        if (have > 0L) builder.header("Range", "bytes=$have-")
        val request = builder.build()
        Log.d(TAG, "开始下载 续传起点=${have}B / $expectedSize url=$url")

        var lastError: Throwable? = null
        for (c in clients) {
            try {
                c.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code} $url")
                    val body = response.body ?: throw IOException("空响应 $url")
                    // 206 = 服务器接受续传；200 = 不支持 Range，只能整包重下
                    val append = have > 0L && response.code == 206
                    var written = if (append) have else 0L
                    dest.parentFile?.mkdirs()
                    FileOutputStream(dest, append).use { output ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (!shouldContinue()) throw CancellationException("模型下载已取消")
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                written += n
                                onBytes(written)
                            }
                        }
                    }
                    if (expectedSize > 0 && written < expectedSize) {
                        throw IOException("连接提前断开：$written / $expectedSize")
                    }
                }
                Log.d(TAG, "下载连接成功（${if (c === directClient) "直连" else "系统代理/默认"}）$url")
                return
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "连接失败（${if (c === directClient) "直连" else "系统代理/默认"}）：${t.message}")
            }
        }
        throw lastError ?: IOException("无法连接 $url")
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return sha256Hex(digest.digest())
    }

    private companion object {
        private const val TAG = "AsrStore"
        /** 每个源最多试几次（每次失败都接着已下的字节续传） */
        private const val MAX_ATTEMPTS_PER_URL = 4
        private const val RETRY_BACKOFF_MS = 2_000L
    }

    private fun readyCheck(spec: AsrModelSpec, dir: File): Boolean {
        if (!dir.isDirectory) return false
        return when (spec) {
            is AsrModelSpec.RemoteFiles -> spec.files.all { f ->
                val file = File(dir, f.name)
                file.isFile && file.length() == f.size
            }
            is AsrModelSpec.RemoteZip -> spec.requiredFiles.all { rel ->
                val file = File(dir, rel)
                file.isFile && file.length() > 0
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun deleteRecursively(file: File?) {
        if (file == null || !file.exists()) return
        try {
            file.deleteRecursively()
        } catch (_: Throwable) {
        }
    }
}
