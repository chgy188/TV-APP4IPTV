package com.example.composedtv.asr

import android.content.Context
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.TimeUnit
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

    private val root = File(context.filesDir, "asr_models")
    private val tmpRoot = File(root, ".tmp")
    private val mutex = Mutex()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun dirOf(spec: AsrModelSpec): File = File(root, spec.dirName)

    fun isReady(spec: AsrModelSpec): Boolean = readyCheck(spec, dirOf(spec))

    /**
     * 确保模型就绪；已就绪直接返回目录。
     * @param onProgress 0..100
     */
    suspend fun ensure(
        spec: AsrModelSpec,
        onProgress: (Int) -> Unit = {},
        shouldContinue: () -> Boolean = { true }
    ): File = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = dirOf(spec)
            if (readyCheck(spec, dir)) {
                onProgress(100)
                return@withLock dir
            }
            root.mkdirs()
            deleteRecursively(dir)
            when (spec) {
                is AsrModelSpec.RemoteFiles -> installFiles(spec, dir, onProgress, shouldContinue)
                is AsrModelSpec.RemoteZip -> installZip(spec, dir, onProgress, shouldContinue)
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

    private fun installFiles(
        spec: AsrModelSpec.RemoteFiles,
        destDir: File,
        onProgress: (Int) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        val tmp = File(tmpRoot, spec.dirName)
        deleteRecursively(tmp)
        tmp.mkdirs()

        var done = 0L
        val total = spec.totalBytes.coerceAtLeast(1L)
        var lastPercent = -1
        fun report(deltaBase: Long, current: Long) {
            val percent = (((deltaBase + current) * 100) / total).toInt().coerceIn(0, 99)
            if (percent != lastPercent) {
                lastPercent = percent
                onProgress(percent)
            }
        }

        for (file in spec.files) {
            val target = File(tmp, file.name)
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

    private fun installZip(
        spec: AsrModelSpec.RemoteZip,
        destDir: File,
        onProgress: (Int) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        val tmpZip = File(tmpRoot, spec.dirName + ".zip.part")
        deleteRecursively(tmpZip)
        var lastPercent = -1
        downloadWithFallback(
            urls = spec.zipUrls,
            dest = tmpZip,
            expectedSize = spec.zipSize,
            expectedSha256 = spec.zipSha256,
            onBytes = { cur ->
                val percent = ((cur * 100) / spec.zipSize.coerceAtLeast(1L)).toInt().coerceIn(0, 90)
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent)
                }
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

    private fun downloadWithFallback(
        urls: List<String>,
        dest: File,
        expectedSize: Long,
        expectedSha256: String?,
        onBytes: (Long) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        var lastError: Throwable? = null
        for (url in urls) {
            try {
                onBytes(0)
                downloadOne(url, dest, expectedSize, expectedSha256, onBytes, shouldContinue)
                return
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                lastError = t
                dest.delete()
                onBytes(0)
            }
        }
        throw IOException("模型下载失败：${lastError?.message ?: "网络不可用"}", lastError)
    }

    private fun downloadOne(
        url: String,
        dest: File,
        expectedSize: Long,
        expectedSha256: String?,
        onBytes: (Long) -> Unit,
        shouldContinue: () -> Boolean
    ) {
        val request = Request.Builder()
            .url(url)
            // hf-mirror 对无 UA 的请求偶发 403
            .header("User-Agent", "Mozilla/5.0 (Android TV; ComposedTV)")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} $url")
            val body = response.body ?: throw IOException("空响应 $url")
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { output ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (!shouldContinue()) throw CancellationException("模型下载已取消")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        written += n
                        onBytes(written)
                    }
                }
            }
            val actualSha = sha256Hex(digest.digest())
            if (expectedSize > 0 && written != expectedSize) {
                throw IOException("大小校验失败：$written / $expectedSize")
            }
            if (!expectedSha256.isNullOrBlank() && !actualSha.equals(expectedSha256, ignoreCase = true)) {
                throw IOException("SHA-256 校验失败：$actualSha")
            }
        }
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
