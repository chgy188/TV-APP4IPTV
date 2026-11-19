package com.example.composedtv.player

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * MKV「尾部索引」补丁。
 *
 * 这类 IPTV 点播 MKV 把 Cues、Tracks 全部放在文件末尾，头部 SeekHead 只指向尾部 SeekHead。
 * Media3 的 MatroskaExtractor 只会解析头部 SeekHead，并且：
 *   1) 拿到 Cues 位置后，读到第一个 Cluster 就先跳到 Cues 建 SeekMap；
 *   2) 建完 SeekMap 立刻 seek 回原来的簇位置 —— 于是 Cues 之后的 Tracks 永远不会被读到；
 *   3) SeekHead 里的 Tracks 条目它根本不认（源码只处理 ID_CUES）。
 *
 * 所以只补 Cues 会「有时能播、有时死等」：能不能拿到轨道信息，取决于那次读尾部时
 * 读缓冲有没有顺带把 Tracks 一起喂进解析器（几十毫秒级竞态）。拿不到就从第一个簇
 * 一路顺序扫到 EOF —— 表现为「缓存几百 MB 也不开播」。
 *
 * 本类做两件事，且保持文件长度与所有偏移不变：
 *   A. 把头部那条无用的 SeekID=SeekHead 改写成 SeekID=Cues（等长就地修补）；
 *   B. 把文件末尾真正的 Tracks 元素复制到头部 Attachments 元素所在的整段，
 *      余下长度用 Void 补齐。这样解析器在遇到第一个 Cluster 之前就已经持有全部
 *      轨道信息，不再依赖上面那个竞态。
 *
 * 仅对直连 .mkv 点播源启用；探测、匹配或请求失败时完全透传，不影响正常播放。
 */
class MkvCuesPatchDataSource(
    private val upstream: DataSource,
    private val url: String,
    private val headers: Map<String, String>,
    private val defaultUserAgent: String,
    client: OkHttpClient
) : DataSource {

    companion object {
        private const val TAG = "MkvCuesPatch"

        /** 头部修补窗口（SeekHead 与 Info 都在这 512B 内） */
        private const val HEAD_SIZE = 512

        /** 解析文件结构时读取的头部探测长度（要覆盖 Attachments 元素头） */
        private const val HEAD_PROBE = 8192

        private const val TAIL_SIZE = 2048

        /** 校验 Cues 位置时读取的字节数（只需确认该偏移能取到数据） */
        private const val CUE_PROBE_SIZE = 4096

        /** 读取 Tracks 元素时的上界（正常 Tracks 小于 4KB） */
        private const val TRACKS_PROBE_SIZE = 2048

        private val CUES_ID = bytes(0x1C, 0x53, 0xBB, 0x6B)
        private val TRACKS_ID = bytes(0x16, 0x54, 0xAE, 0x6B)
        private val ATTACHMENTS_ID = bytes(0x19, 0x41, 0xA4, 0x69)
        private val SEEK_HEAD_ID = bytes(0x11, 0x4D, 0x9B, 0x74)
        private val EBML_MAGIC = bytes(0x1A, 0x45, 0xDF, 0xA3)

        /** 文件尾 SeekHead 中：SeekID(size=4)=Cues + SeekPosition(size=5) 的固定前缀 */
        private val CUES_SEEK_TAIL =
            bytes(0x53, 0xAB, 0x84, 0x1C, 0x53, 0xBB, 0x6B, 0x53, 0xAC, 0x85)

        /** 文件尾 SeekHead 中：SeekID(size=4)=Tracks + SeekPosition(size=5) 的固定前缀 */
        private val TRACKS_SEEK_TAIL =
            bytes(0x53, 0xAB, 0x84, 0x16, 0x54, 0xAE, 0x6B, 0x53, 0xAC, 0x85)

        /** 头部 SeekHead 中待替换的条目：SeekID(size=4)=SeekHead + SeekPosition(size=5) */
        private val HEAD_SEEK_PATTERN =
            bytes(0x53, 0xAB, 0x84, 0x11, 0x4D, 0x9B, 0x74, 0x53, 0xAC, 0x85)

        /** 进程内累计读取字节（真实从源站拿到的字节数），供引擎每秒采样算真实速率 */
        @Volatile
        var liveBytes: Long = 0L
            private set

        private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        /**
         * url -> 补丁。
         *
         * 注意：只存「修补成功」的结果。ConcurrentHashMap 不允许 null value，
         * 早前把「探测失败(null)」也塞进缓存会直接抛 NullPointerException
         * （日志表现为 `Unexpected NullPointerException → ERROR_CODE_IO_UNSPECIFIED`，界面即"未知错误"），
         * 所以「无需/无法修补」单独记在 [noPatch] 里。
         */
        private val cache = ConcurrentHashMap<String, Patch>()

        /** 已探测过但确定无法修补的 url：避免每次起播重复探测 */
        private val noPatch = ConcurrentHashMap.newKeySet<String>()

        /**
         * 被判定「打补丁会导致停滞」的源站 host。
         *
         * 有些 IPTV 源站按 302 票据 + Range 计费/限速，播放器按我们写入的 Cues 位置 seek 过去后
         * 会出现「TCP 已连上、却长时间零字节」的假死。这类源站一旦被停滞看门狗判定，
         * 整站停用补丁、回退到顺序播放，后续同源频道也不再探测。
         */
        private val bypassHosts = ConcurrentHashMap.newKeySet<String>()

        private const val PREFS_NAME = "mkv_patch_state"
        private const val KEY_BYPASS_HOSTS = "bypass_hosts"
        private var prefs: android.content.SharedPreferences? = null

        /** 由引擎在创建数据源前调用一次：加载「已停用补丁的源站」，使停用决定跨进程重启保留 */
        fun attach(context: android.content.Context) {
            if (prefs != null) return
            try {
                val p = context.applicationContext
                    .getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
                prefs = p
                p.getStringSet(KEY_BYPASS_HOSTS, null)?.let { bypassHosts.addAll(it) }
                if (bypassHosts.isNotEmpty()) Log.d(TAG, "已加载停用补丁的源站: $bypassHosts")
            } catch (t: Throwable) {
                Log.w(TAG, "加载补丁停用状态失败: ${t.message}")
            }
        }

        private fun hostOf(url: String): String? = try {
            Uri.parse(url).host
        } catch (t: Throwable) {
            null
        }

        /** 该 url 当前是否已应用过补丁（供引擎判断「停滞」是否由补丁引起） */
        fun isPatchApplied(url: String): Boolean = cache.containsKey(url)

        /** 停用某个源站的补丁（按 host 生效），并清掉该 host 已缓存的补丁头 */
        fun bypassHostOf(url: String) {
            val host = hostOf(url) ?: return
            if (!bypassHosts.add(host)) return
            val stale = cache.keys.filter { hostOf(it) == host }
            stale.forEach {
                cache.remove(it)
                noPatch.add(it)
            }
            Log.w(TAG, "源站 ${host} 已停用 MKV 补丁（补丁导致停滞后回退顺序播放）")
            try {
                prefs?.edit()?.putStringSet(KEY_BYPASS_HOSTS, HashSet(bypassHosts))?.apply()
            } catch (t: Throwable) {
                Log.w(TAG, "持久化补丁停用状态失败: ${t.message}")
            }
        }

        /**
         * 一段「被替换的字节区间」。
         *
         * `start..end` 是原始文件中被替换的绝对偏移；`prefix` 是要交付的字节，
         * 超出 prefix 的部分（直到 end）全部输出 0（用来填 Void 的负载）。
         */
        private class Region(val start: Long, val end: Long, val prefix: ByteArray)

        /** 结构上不适用补丁（不是网络问题），本进程内不再重试 */
        private class Unpatchable(val why: String) : Exception(why)

        /** 一次修补要交付的全部内容 */
        private class Patch(
            /** 头部 512B 的修补结果（含 Cues 指针） */
            val head: ByteArray,
            /** 被 Tracks 副本 + Void 替换掉的原始区间 */
            val region: Region,
        )
    }

    private val probeClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private var regions: List<Region>? = null
    /** 当前应交付给调用方的逻辑文件位置 */
    private var pos = 0L
    private val skipBuf = ByteArray(16 * 1024)

    /** 诊断用：本次 open 后累计读取字节与起始时间，用于分辨「读不到」还是「读得慢」 */
    private var dlBytes = 0L
    private var dlStartMs = 0L
    private var lastDlLogMs = 0L

    override fun open(dataSpec: DataSpec): Long {
        regions = null
        pos = dataSpec.position
        // 探测在上游连接建立前完成，避免探测期间上游响应流闲置被服务器断开。
        val host = hostOf(url)
        // 修补只在「从头读」时才有意义；非 0 偏移（含 Cues/Cluster 的 seek）一律透传
        val patch: Patch? = if (dataSpec.position == 0L && (host == null || !bypassHosts.contains(host))) {
            when {
                cache.containsKey(url) -> cache[url]
                noPatch.contains(url) -> null
                else -> {
                    try {
                        val built = buildPatch()
                        if (built != null) cache[url] = built
                        built
                    } catch (u: Unpatchable) {
                        // 结构上不适用，本进程内不再重复探测
                        noPatch.add(url)
                        null
                    }
                    // 网络类失败（超时/限速）不在 noPatch 里留痕，下次 open 会再试
                }
            }
        } else null

        val remaining = upstream.open(dataSpec)
        dlBytes = 0L
        dlStartMs = SystemClock.elapsedRealtime()
        Log.d(
            TAG,
            "open pos=${dataSpec.position} len=${dataSpec.length} remaining=$remaining " +
                "uri=${upstream.uri} headers=${upstream.responseHeaders}"
        )
        if (dataSpec.position != 0L) {
            Log.d(TAG, "数据源重开 @${dataSpec.position}")
        }
        if (patch != null) {
            val headRegion = Region(0L, HEAD_SIZE.toLong(), patch.head)
            regions = if (patch.region.end > patch.region.start) {
                listOf(headRegion, patch.region)
            } else {
                listOf(headRegion)
            }
            Log.d(
                TAG,
                "补丁生效: 头部Cues + Tracks注入 @${patch.region.start}..${patch.region.end}" +
                    " (${patch.region.prefix.size}B)"
            )
        }
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val segs = regions
        if (segs != null) {
            val seg = segs.firstOrNull { pos >= it.start && pos < it.end }
            if (seg != null) {
                val inSeg = (pos - seg.start).toInt()
                val n = minOf(length.toLong(), seg.end - pos).toInt()
                val fromPrefix = minOf(n, (seg.prefix.size - inSeg).coerceAtLeast(0))
                if (fromPrefix > 0) {
                    System.arraycopy(seg.prefix, inSeg, buffer, offset, fromPrefix)
                }
                if (n > fromPrefix) {
                    java.util.Arrays.fill(buffer, offset + fromPrefix, offset + n, 0)
                }
                pos += n
                // 与上游保持同步：真实文件里这一段本来也要被读掉
                skipUpstream(n.toLong())
                dlBytes += n
                liveBytes += n
                return n
            }
            val nextStart = segs.filter { it.start > pos }.minOfOrNull { it.start }
            val cap = if (nextStart != null) nextStart - pos else Long.MAX_VALUE
            val want = minOf(length.toLong(), cap).toInt()
            if (want <= 0) return 0
            return readUpstream(buffer, offset, want)
        }
        return readUpstream(buffer, offset, length)
    }

    private fun readUpstream(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = try {
            upstream.read(buffer, offset, length)
        } catch (e: IOException) {
            Log.w(TAG, "读取异常 dl=$dlBytes pos=$pos", e)
            throw e
        }
        if (n > 0) {
            pos += n
            dlBytes += n
            liveBytes += n
            val now = SystemClock.elapsedRealtime()
            val dur = now - dlStartMs
            if (now - lastDlLogMs >= 3000L && dur > 0) {
                lastDlLogMs = now
                Log.d(TAG, "下载 ${dlBytes}B / ${dur}ms = ${dlBytes * 1000 / dur} B/s")
            }
        }
        return n
    }

    /** 把上游对应「被替换区间」的字节读掉丢弃，保持流位置同步 */
    private fun skipUpstream(n: Long) {
        var left = n
        while (left > 0) {
            val want = minOf(left, skipBuf.size.toLong()).toInt()
            val r = try {
                upstream.read(skipBuf, 0, want)
            } catch (e: IOException) {
                Log.w(TAG, "跳读异常 left=$left pos=$pos", e)
                throw e
            }
            if (r <= 0) return
            left -= r
        }
    }

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        regions = null
        upstream.close()
    }

    /** 读头部 8KB + 尾部 4KB + 尾部 Tracks，生成「Cues 指针 + 头部 Tracks 副本」补丁。 */
    private fun buildPatch(): Patch? {
        return try {
            val headProbe = fetch(0L, (HEAD_PROBE - 1).toLong()) ?: return null
            val total = headProbe.first
            val head = headProbe.second
            if (total <= TAIL_SIZE || head.size < HEAD_SIZE) throw Unpatchable("文件过小")
            for (i in EBML_MAGIC.indices) {
                if (head[i] != EBML_MAGIC[i]) throw Unpatchable("非 EBML/MKV")
            }
            val segmentContent = segmentContentStart(head)

            val tail = fetch(total - TAIL_SIZE, total - 1)?.second ?: return null
            val cuesRel = readSeekPosition(tail, CUES_SEEK_TAIL) ?: throw Unpatchable("尾部无 Cues 索引")
            val cuesAbs = cuesRel + segmentContent
            // 二次校验：写进去的 Cues 位置必须真的能读。否则播放器按它 seek 过去会拿不到
            // 任何字节，表现为「已连上但一直缓冲」，比不打补丁更糟。
            if (fetch(cuesAbs, cuesAbs + CUE_PROBE_SIZE - 1) == null) {
                Log.w(TAG, "Cues 位置不可读，放弃补丁: cuesAbs=$cuesAbs url=$url")
                return null
            }

            // —— 头部 SeekHead：把 SeekHead 条目改写成 Cues 指针 ——
            val idx = indexOf(head, HEAD_SEEK_PATTERN)
            if (idx < 0 || idx > 256 || idx + HEAD_SEEK_PATTERN.size + 5 > head.size) {
                Log.w(TAG, "头部 SeekHead 未找到可替换条目，放弃补丁: url=$url")
                return null
            }
            // 结构性校验：条目前面必须是完整的 SeekHead 元素头
            val shStart = idx - 8
            if (shStart < 0 || !matches(head, shStart, SEEK_HEAD_ID)) {
                Log.w(TAG, "头部 SeekHead 结构异常，放弃补丁: idx=$idx url=$url")
                return null
            }
            val patchedHead = head.copyOf(HEAD_SIZE)
            System.arraycopy(CUES_ID, 0, patchedHead, idx + 3, 4)
            for (k in 0 until 5) {
                patchedHead[idx + HEAD_SEEK_PATTERN.size + k] =
                    ((cuesRel shr (8 * (4 - k))) and 0xFF).toByte()
            }

            // —— 头部 Tracks 注入 ——
            val tracksRel = readSeekPosition(tail, TRACKS_SEEK_TAIL)
            val region = if (tracksRel != null) {
                buildTracksRegion(head, total, tracksRel + segmentContent)
            } else null
            if (region == null) {
                Log.w(TAG, "未能在头部注入 Tracks（只补 Cues，可能回到竞态路径）: url=$url")
            }

            Log.d(
                TAG,
                "探测: total=$total segmentContent=$segmentContent cues=${cuesRel}(abs $cuesAbs) " +
                    "tracks=${tracksRel} region=${region?.start}..${region?.end}"
            )
            Patch(patchedHead, region ?: Region(HEAD_SIZE.toLong(), HEAD_SIZE.toLong(), ByteArray(0)))
        } catch (u: Unpatchable) {
            Log.d(TAG, "不适用补丁: ${u.why} url=$url")
            throw u
        } catch (t: Throwable) {
            // 网络类失败（超时 / 限速）不缓存，下次起播会重新探测
            Log.w(TAG, "探测失败(可重试，不缓存): ${t.message} url=$url")
            null
        }
    }

    /**
     * 把尾部真实的 Tracks 元素复制到头部 Attachments 元素所在的整段里，
     * 余下长度用 Void 填满，保证文件长度与后续所有元素偏移不变。
     */
    private fun buildTracksRegion(head: ByteArray, total: Long, tracksAbs: Long): Region? {
        val attachIdx = indexOf(head, ATTACHMENTS_ID)
        if (attachIdx < 0) return null
        val attachSize = vint(head, attachIdx + 4) ?: return null
        if (attachSize.first < 0 || attachSize.first > Int.MAX_VALUE) return null
        val attachTotal = 4L + attachSize.second + attachSize.first
        val regionEnd = attachIdx + attachTotal
        if (regionEnd > total) return null

        // 尾部 Tracks 元素本体（含 4B ID + size varint）
        val tracksBytes = fetch(tracksAbs, tracksAbs + TRACKS_PROBE_SIZE - 1)?.second ?: return null
        if (tracksBytes.size < 8 || !matches(tracksBytes, 0, TRACKS_ID)) return null
        val tracksSize = vint(tracksBytes, 4) ?: return null
        if (tracksSize.first < 0 || tracksSize.first > Int.MAX_VALUE) return null
        val tracksTotal = 4 + tracksSize.second + tracksSize.first.toInt()
        if (tracksTotal > tracksBytes.size) {
            Log.w(TAG, "Tracks 元素不完整(${tracksTotal}B > ${tracksBytes.size}B)，放弃注入")
            return null
        }

        val payload = attachTotal - tracksTotal - 1 - 4 // 1B Void ID + 4B length
        if (payload < 0) {
            Log.w(TAG, "Attachments 区间太小(${attachTotal}B)，放不下 Tracks(${tracksTotal}B)")
            return null
        }
        val voidHdr = voidHeader(payload) ?: return null
        val prefix = ByteArray(tracksTotal + 1 + voidHdr.size)
        System.arraycopy(tracksBytes, 0, prefix, 0, tracksTotal)
        prefix[tracksTotal] = 0xEC.toByte()
        System.arraycopy(voidHdr, 0, prefix, tracksTotal + 1, voidHdr.size)
        Log.d(TAG, "Tracks 注入: ${tracksTotal}B 复制到 $attachIdx，其后 Void 填充 ${payload}B")
        return Region(attachIdx.toLong(), regionEnd, prefix)
    }

    /** EBML 变长整数（用于读元素长度）：返回 (值, 占用字节数) */
    private fun vint(b: ByteArray, at: Int): Pair<Long, Int>? {
        if (at >= b.size) return null
        val first = b[at].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var len = 1
        while (len <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8 || at + len > b.size) return null
        var v = (first and (mask - 1)).toLong()
        for (i in 1 until len) v = (v shl 8) or (b[at + i].toLong() and 0xFF)
        val allOnes = (1L shl (7 * len)) - 1
        if (v == allOnes) return null // 未知长度
        return v to len
    }

    /** 生成 Void 元素的长度字段（不含 0xEC ID 本身） */
    private fun voidHeader(payload: Long): ByteArray? {
        if (payload < 0) return null
        val len = when {
            payload < (1L shl 7) - 1 -> 1
            payload < (1L shl 14) - 1 -> 2
            payload < (1L shl 21) - 1 -> 3
            payload < (1L shl 28) - 1 -> 4
            else -> 8
        }
        var v = payload
        val out = ByteArray(len)
        for (i in len - 1 downTo 0) {
            out[i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        out[0] = (out[0].toInt() or (1 shl (8 - len))).toByte()
        return out
    }

    /** Segment 元素内容（data）的绝对起始偏移，media3 内部会给 SeekPosition 加上它 */
    private fun segmentContentStart(head: ByteArray): Long {
        val ebmlSize = vint(head, 4) ?: return 52L
        val p = 4 + ebmlSize.second + ebmlSize.first.toInt()
        if (p + 8 > head.size) return 52L
        if (!(head[p] == 0x18.toByte() && head[p + 1] == 0x53.toByte() &&
                head[p + 2] == 0x80.toByte() && head[p + 3] == 0x67.toByte())
        ) return 52L
        val segSize = vint(head, p + 4) ?: return 52L
        return (p + 4 + segSize.second).toLong()
    }

    /** 返回「文件总长度 + 本次 Range 的响应体」；只按声明长度读取，防止源站忽略 Range 时拖回整个文件。 */
    private fun fetch(from: Long, to: Long): Pair<Long, ByteArray>? {
        val builder = Request.Builder().url(url).header("Range", "bytes=$from-$to")
        if (!headers.containsKey("User-Agent")) builder.header("User-Agent", defaultUserAgent)
        headers.forEach { (k, v) -> builder.header(k, v) }
        probeClient.newCall(builder.build()).execute().use { resp ->
            if (resp.code != 206) return null
            val contentRange = resp.header("Content-Range") ?: return null
            val total = contentRange.substringAfterLast('/').toLongOrNull() ?: return null
            val body = resp.body ?: return null
            val limit = (to - from + 1).toInt()
            val buf = ByteArray(limit)
            var read = 0
            body.byteStream().use { input ->
                while (read < limit) {
                    val n = input.read(buf, read, limit - read)
                    if (n <= 0) break
                    read += n
                }
            }
            if (read == 0) return null
            return total to if (read == limit) buf else buf.copyOf(read)
        }
    }

    private fun readSeekPosition(tail: ByteArray, prefix: ByteArray): Long? {
        val i = indexOf(tail, prefix)
        if (i < 0 || i + prefix.size + 5 > tail.size) return null
        var v = 0L
        for (k in 0 until 5) {
            v = (v shl 8) or (tail[i + prefix.size + k].toLong() and 0xFF)
        }
        return if (v > 0) v else null
    }

    private fun matches(b: ByteArray, at: Int, needle: ByteArray): Boolean {
        if (at < 0 || at + needle.size > b.size) return false
        for (j in needle.indices) if (b[at + j] != needle[j]) return false
        return true
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
