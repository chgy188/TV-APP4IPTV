package com.example.composedtv.player

import android.os.SystemClock
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 叠加字幕的一条 cue（起止为媒体时间轴毫秒） */
data class OverlayCue(val startMs: Long, val endMs: Long, val text: String)

/**
 * 应用层在线字幕：把本地 SRT 解析成 cue 列表，按「媒体时钟」在当前时刻挑一条输出。
 *
 * 存在意义（低内存电视盒防护）：Media3 对运行中的 ExoPlayer 调用
 * setMediaItem(带新 SubtitleConfiguration) 会整体重建 MediaSource → MTK 解码器
 * flush→释放→重新 init，内核 vdec_fb(~161MB) 在缓冲池紧绷时重配即击穿
 * lowmemorykiller reserved 水位（2026-12-05 两次死亡取证）。因此备播期没赶上
 * prepare 注入的字幕一律改走本控制器纯渲染，player 全程零操作。
 *
 * 时钟对齐：UI 每 ~200ms 调 [tick] 传入播放器当前位置；内部把它换算成
 * 「单调到达时刻」，两次 tick 之间用 elapsedRealtime 外推，保证字幕切换不被
 * tick 粒度拖慢；seek/暂停由位置突变与 isPlaying 自然处理。
 */
class OverlaySubtitleController {

    companion object {
        private const val TAG = "OverlaySubtitle"
        /** 位置回跳超过该值视为 seek/切台，重置外推基准 */
        private const val SEEK_BACK_THRESHOLD_MS = 2_000L
        /** 位置前跳超过外推预期该值视为 seek，重置基准 */
        private const val SEEK_JUMP_THRESHOLD_MS = 5_000L
        /** 内联样式标记，全类共用一份，避免逐行新建 Regex */
        private val TAG_ANGLE = Regex("""<[^>]+>""")
        private val TAG_BRACE = Regex("""\{[^}]*\}""")
    }

    private val _text = MutableStateFlow("")
    /** 当前应显示的字幕文本（无匹配 cue 时为空串） */
    val text: StateFlow<String> = _text.asStateFlow()

    private var cues: List<OverlayCue> = emptyList()
    private var loadedKey: String? = null

    // 外推基准：某次 tick 的 (媒体位置ms, 单调时钟ms)
    private var basePosMs = -1L
    private var baseElapsedMs = 0L
    private var playing = false

    /**
     * 加载 SRT 文件。[contentKey] 用于日志与幂等（同一 key 重复加载直接跳过）。
     * 解析失败返回 false，调用方可回退到其它策略。
     */
    fun load(file: File, contentKey: String): Boolean {
        if (loadedKey == contentKey && cues.isNotEmpty()) return true
        val parsed = try {
            parseSrt(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        } catch (t: Throwable) {
            Log.w(TAG, "SRT 解析失败 ${file.name}: ${t.message}")
            emptyList()
        }
        if (parsed.isEmpty()) return false
        cues = parsed
        loadedKey = contentKey
        resetClock()
        Log.d(TAG, "叠加字幕就绪: ${file.name} cues=${parsed.size}")
        return true
    }

    /** 卸载并清空（切台/关闭字幕时调用） */
    fun clear() {
        cues = emptyList()
        loadedKey = null
        resetClock()
        _text.value = ""
    }

    private fun resetClock() {
        basePosMs = -1L
        playing = false
    }

    /** UI 周期性喂入播放状态；[positionMs] 为播放器当前位置 */
    fun tick(positionMs: Long, isPlaying: Boolean) {
        if (cues.isEmpty()) {
            if (_text.value.isNotEmpty()) _text.value = ""
            return
        }
        val now = SystemClock.elapsedRealtime()
        // 位置无效或大幅回跳：重置基准，直接采用本次位置
        if (basePosMs < 0 || positionMs < basePosMs - SEEK_BACK_THRESHOLD_MS ||
            (!playing && !isPlaying && kotlin.math.abs(positionMs - estimatedPos(now)) > SEEK_JUMP_THRESHOLD_MS)
        ) {
            basePosMs = positionMs
            baseElapsedMs = now
        } else if (kotlin.math.abs(positionMs - estimatedPos(now)) > SEEK_JUMP_THRESHOLD_MS) {
            // 前跳（快进 seek）：同样重置基准
            basePosMs = positionMs
            baseElapsedMs = now
        }
        playing = isPlaying
        val mediaNow = estimatedPos(now)
        val active = pickCue(mediaNow)
        val next = active?.text ?: ""
        if (next != _text.value) _text.value = next
    }

    private fun estimatedPos(nowElapsed: Long): Long {
        if (basePosMs < 0) return -1L
        return if (playing) basePosMs + (nowElapsed - baseElapsedMs) else basePosMs
    }

    private fun pickCue(posMs: Long): OverlayCue? {
        if (posMs < 0) return null
        // cues 已按 start 升序；从尾部找第一条覆盖 pos 的（重叠时取后出现的）
        for (i in cues.indices.reversed()) {
            val c = cues[i]
            if (c.startMs > posMs) continue
            return if (posMs <= c.endMs) c else null
        }
        return null
    }

    /** 简单 SRT 解析：序号行 / 时间轴 / 文本块。容忍缺失序号、多余空行与 BOM。 */
    internal fun parseSrt(raw: String): List<OverlayCue> {
        val out = ArrayList<OverlayCue>()
        val timeRegex = Regex(
            """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
        )
        val lines = raw.split('\n')
        var i = 0
        while (i < lines.size) {
            val m = timeRegex.find(lines[i].trim())
            if (m != null) {
                val g = m.groupValues
                val start = toMs(g[1], g[2], g[3], g[4])
                val end = toMs(g[5], g[6], g[7], g[8])
                i++
                val sb = StringBuilder()
                while (i < lines.size) {
                    val l = lines[i].trim()
                    // 下一条时间轴开始即终止；纯数字行且已有内容视为下一条序号
                    if (l.isEmpty() && sb.isNotEmpty()) break
                    if (timeRegex.containsMatchIn(l)) break
                    if (sb.isNotEmpty() && l.all { it.isDigit() }) break
                    if (l.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(stripTags(l))
                    }
                    i++
                }
                if (start >= 0 && end > start && sb.isNotEmpty()) {
                    out.add(OverlayCue(start, end, sb.toString()))
                }
            } else {
                i++
            }
        }
        return out.sortedBy { it.startMs }
    }

    private fun toMs(h: String, mi: String, s: String, ms: String): Long = try {
        h.toLong() * 3_600_000 + mi.toLong() * 60_000 + s.toLong() * 1_000 +
            ms.padEnd(3, '0').toLong()
    } catch (_: Throwable) { -1L }

    /** 去掉 <i> <b> {\an8} 等内联样式标记，只留纯文本 */
    private fun stripTags(line: String): String {
        // 绝大多数行没有样式标记：先做零分配判断，避免每行新建两个 Regex 并逐行复制到 native
        if (line.indexOf('<') < 0 && line.indexOf('{') < 0) return line.trim()
        return line.replace(TAG_ANGLE, "").replace(TAG_BRACE, "").trim()
    }
}
