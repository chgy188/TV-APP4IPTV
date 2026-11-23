package com.example.composedtv.asr

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 实时英文字幕总控：
 * 开关/引擎选择 → 检查并下载模型 → 创建引擎 → 旁路取 PCM → 出字。
 *
 * 线程模型：下载/识别都在 Default 协程；AudioProcessor 只在播放线程写环形缓冲；
 * UI 只读 StateFlow。
 */
class LiveSubtitleController(context: Context) {

    private val appContext = context.applicationContext
    private val store = AsrModelStore(appContext)
    val profile: AsrDeviceProfile = AsrHardwareDetector.detect(appContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _ui = MutableStateFlow(LiveSubtitleUi(statusText = "实时字幕已关闭"))
    val ui: StateFlow<LiveSubtitleUi> = _ui

    private var enabled = false
    private var mode = AsrEngineMode.AUTO

    @Volatile
    private var playing = false

    private var engine: AsrEngine? = null
    private var startJob: Job? = null
    private var consumerJob: Job? = null
    private var clearJob: Job? = null
    private var currentKind: AsrEngineKind? = null

    /** 上一句已确认文本，用于剪掉 partial 里重复的结尾 */
    private var lastFinal: String = ""

    /** 媒体时钟：读取播放器当前位置（毫秒），由 PlayerEngine 注入 */
    @Volatile
    private var mediaClock: () -> Long = { -1L }

    /** 当前未确认句子「开始被识别到」的媒体时间；-1 表示无进行中的句子 */
    private var segmentStartMs: Long = -1L

    fun setMediaClock(clock: () -> Long) {
        mediaClock = clock
    }

    /** 当前媒体时间；拿不到（<0）时返回 -1，调用方按「不对齐」降级处理 */
    private fun mediaNow(): Long {
        val v = try {
            mediaClock()
        } catch (_: Throwable) {
            -1L
        }
        return if (v > 0L) v else -1L
    }

    /** 设置变更时由 PlayerEngine 调用（播放中修改即时生效） */
    fun configure(enabled: Boolean, mode: AsrEngineMode) {
        val changed = this.enabled != enabled || this.mode != mode
        this.enabled = enabled
        this.mode = mode
        if (!changed) {
            refreshModelReady()
            return
        }
        if (!enabled) {
            stopInternal()
            publishIdle("实时字幕已关闭")
            return
        }
        stopInternal()
        refreshModelReady()
        _ui.update { it.copy(enabled = true, statusText = if (playing) "准备启用实时字幕…" else "将在播放开始后启用") }
        if (playing) startInternal()
    }

    fun onPlaybackStarted() {
        playing = true
        if (!enabled) return
        if (engine != null) {
            PcmTapBus.startCapture()
            try {
                engine?.reset()
            } catch (_: Throwable) {
            }
            // 切台时引擎被保留，但消费者协程在上次 onPlaybackStopped 里被取消，必须重启
            if (consumerJob?.isActive != true) startConsumer()
            segmentStartMs = -1L
            _ui.update {
                it.copy(
                    active = true,
                    statusText = "实时英文字幕已启用（$engineLabel）",
                    cues = emptyList(),
                    asrLagMs = 0L
                )
            }
        } else if (startJob?.isActive != true) {
            startInternal()
        }
    }

    fun onPlaybackStopped() {
        playing = false
        PcmTapBus.stopCapture()
        consumerJob?.cancel()
        consumerJob = null
        try {
            engine?.reset()
        } catch (_: Throwable) {
        }
        segmentStartMs = -1L
        _ui.update {
            it.copy(
                active = false,
                partial = "",
                lines = emptyList(),
                cues = emptyList(),
                asrLagMs = 0L,
                statusText = if (enabled) "将在播放开始后启用" else "实时字幕已关闭"
            )
        }
    }    /** 设置页「下载模型」按钮 */
    fun downloadModelNow() {
        scope.launch {
            val spec = AsrModelCatalog.spec(resolveKind())
            try {
                store.ensure(
                    spec = spec,
                    onProgress = { pct ->
                        _ui.update {
                            it.copy(
                                downloading = true,
                                downloadPercent = pct,
                                statusText = "正在下载 ${spec.label} $pct%"
                            )
                        }
                    },
                    shouldContinue = { isActive }
                )
                _ui.update {
                    it.copy(modelReady = true, downloading = false, downloadPercent = -1, statusText = "模型已就绪")
                }
                if (enabled && playing && engine == null) startInternal()
            } catch (c: CancellationException) {
                _ui.update { it.copy(downloading = false, downloadPercent = -1) }
            } catch (t: Throwable) {
                _ui.update {
                    it.copy(
                        downloading = false,
                        downloadPercent = -1,
                        error = "模型下载失败：${t.message}",
                        statusText = "模型下载失败，可在设置里重试"
                    )
                }
            }
        }
    }

    fun deleteModels() {
        stopInternal()
        scope.launch {
            store.deleteAll()
            _ui.update {
                it.copy(modelReady = false, statusText = "模型缓存已删除", lines = emptyList(), partial = "")
            }
        }
    }

    fun release() {
        stopInternal()
        scope.cancel()
    }

    // ===== 内部流程 =====

    private fun resolveKind(): AsrEngineKind = when (mode) {
        AsrEngineMode.AUTO -> profile.recommendedKind
        AsrEngineMode.ZIPFORMER -> if (profile.canRunZipformer) AsrEngineKind.ZIPFORMER else AsrEngineKind.VOSK
        AsrEngineMode.VOSK -> AsrEngineKind.VOSK
    }

    private fun refreshModelReady() {
        val spec = AsrModelCatalog.spec(resolveKind())
        _ui.update { it.copy(modelReady = store.isReady(spec)) }
    }

    private fun startInternal() {
        if (startJob?.isActive == true) return
        startJob = scope.launch {
            try {
                runStart()
            } catch (c: CancellationException) {
                // 被新一轮启动/停止取消：静默
            } catch (t: Throwable) {
                _ui.update {
                    it.copy(
                        active = false,
                        downloading = false,
                        downloadPercent = -1,
                        error = "实时字幕启动失败：${t.message}",
                        statusText = "实时字幕启动失败"
                    )
                }
            }
        }
    }

    private suspend fun runStart() {
        val selfJob = currentCoroutineContext()[Job]
        var kind = resolveKind()
        var notice: String? = null
        if (kind == AsrEngineKind.ZIPFORMER && !profile.canRunZipformer) {
            kind = AsrEngineKind.VOSK
            notice = "该设备不支持 Zipformer，已自动使用 Vosk"
        }
        currentKind = kind
        val spec = AsrModelCatalog.spec(kind)

        _ui.update {
            it.copy(
                engineLabel = "",
                active = false,
                modelReady = store.isReady(spec),
                statusText = "正在检查${spec.label}…",
                error = null
            )
        }

        val dir = store.ensure(
            spec = spec,
            onProgress = { pct ->
                _ui.update {
                    it.copy(
                        downloading = true,
                        downloadPercent = pct,
                        statusText = "正在下载 ${spec.label} $pct%"
                    )
                }
            },
            shouldContinue = { selfJob?.isActive == true }
        )

        _ui.update {
            it.copy(
                downloading = false,
                downloadPercent = -1,
                modelReady = true,
                statusText = "正在加载 ${spec.label}…"
            )
        }

        var startedEngine: AsrEngine? = null
        if (kind == AsrEngineKind.ZIPFORMER) {
            // JNI 加载发生在第一次碰 OnlineRecognizer 时（可能在 start 内），
            // 所以「构造 + start」要放在同一个 try 里，失败才能回落 Vosk。
            startedEngine = runCatching { startEngine(SherpaAsrEngine(dir)) }.getOrNull()
            if (startedEngine == null) {
                notice = "Zipformer 不可用，已切换 Vosk"
                kind = AsrEngineKind.VOSK
                currentKind = kind
                val voskSpec = AsrModelCatalog.spec(kind)
                val voskDir = store.ensure(
                    spec = voskSpec,
                    onProgress = { pct ->
                        _ui.update {
                            it.copy(
                                downloading = true,
                                downloadPercent = pct,
                                statusText = "正在下载 ${voskSpec.label} $pct%"
                            )
                        }
                    },
                    shouldContinue = { selfJob?.isActive == true }
                )
                _ui.update { it.copy(downloading = false, downloadPercent = -1, modelReady = true) }
                startedEngine = startEngine(VoskAsrEngine(voskDir))
            }
        } else {
            startedEngine = startEngine(VoskAsrEngine(dir))
        }

        val active = startedEngine ?: throw IllegalStateException("识别引擎初始化失败")

        engine = active
        PcmTapBus.startCapture()
        startConsumer()

        _ui.update {
            it.copy(
                active = true,
                engineLabel = active.kind.displayName,
                modelReady = true,
                downloading = false,
                downloadPercent = -1,
                statusText = notice ?: "实时英文字幕已启用（${active.kind.displayName}）",
                error = null,
                lines = emptyList(),
                partial = ""
            )
        }
    }

    private fun startEngine(e: AsrEngine): AsrEngine {
        e.start { partial, finalLine -> onAsrText(partial, finalLine) }
        return e
    }

    private fun startConsumer() {
        consumerJob?.cancel()
        consumerJob = scope.launch {
            val chunk = ShortArray(CHUNK_SAMPLES)
            var fedChunks = 0
                        while (isActive) {
                if (!PcmTapBus.isCapturing) {
                    delay(20)
                    continue
                }
                if (PcmTapBus.available() < CHUNK_SAMPLES) {
                    delay(10)
                    continue
                }
                val n = PcmTapBus.readInto(chunk, CHUNK_SAMPLES)
                if (n <= 0) {
                    delay(10)
                    continue
                }
                try {
                    engine?.feed(chunk, n)
                    fedChunks++
                    if (fedChunks == 1) {
                        Log.d("AsrCtrl", "边路 PCM 开始喂入：$n samples engine=${engine?.kind}")
                    }
                } catch (_: Throwable) {
                    delay(20)
                }
            }
        }
    }

    private fun onAsrText(partial: String, finalLine: String?) {
        val cleanPartial = partial.trim()
        val cleanFinal = finalLine?.trim().orEmpty()
        if (cleanFinal.isNotEmpty() || cleanPartial.isNotEmpty()) {
            Log.d("AsrCtrl", "asr text partial='$cleanPartial' final='$cleanFinal'")
        }
        // ASR 落后程度：环形缓冲里还堆着多少毫秒没喂进引擎（16 samples = 1ms）
        val lagMs = PcmTapBus.available() / 16L
        clearJob?.cancel()

        if (cleanFinal.isNotEmpty()) {
            lastFinal = cleanFinal
            val wrapped = wrapLines(cleanFinal)
            val now = mediaNow()
            if (now > 0L) {
                // 句子窗口用媒体时间：起点取「这句第一次出现 partial 的时刻」，终点取确认时刻
                val start = if (segmentStartMs > 0L) segmentStartMs else (now - 1_500L)
                val cue = SubtitleCue(
                    startMs = start.coerceAtLeast(0L),
                    endMs = now + CUE_HOLD_MS,
                    text = wrapped.joinToString("\n")
                )
                _ui.update { current ->
                    val kept = current.cues
                        .filter { it.endMs > now - CUE_KEEP_MS }
                        .takeLast(CUE_MAX - 1)
                    current.copy(
                        lines = wrapped,
                        partial = "",
                        cues = (kept + cue).takeLast(CUE_MAX),
                        asrLagMs = lagMs
                    )
                }
            } else {
                // 拿不到播放位置（还没起播）：退化成「无时间轴」模式，仍按老逻辑显示
                _ui.update { current -> current.copy(lines = wrapped, partial = "", asrLagMs = lagMs) }
            }
            segmentStartMs = -1L
            // 说完了保持一段时间再淡出，避免旧字幕一直占着屏幕
            clearJob = scope.launch {
                delay(LINE_LINGER_MS)
                _ui.update { it.copy(lines = emptyList(), partial = "") }
            }
        } else {
            val wrapped = wrapLines(stripOverlap(cleanPartial))
            if (wrapped.isEmpty()) return
            if (segmentStartMs <= 0L) segmentStartMs = mediaNow()
            val text = wrapped.joinToString("\n")
            _ui.update { current ->
                if (current.partial == text && current.asrLagMs == lagMs) current
                else current.copy(partial = text, asrLagMs = lagMs)
            }
        }
    }

    /** Vosk 的 partial 常把上一句结尾重复一遍，这里把重复的开头部分剪掉 */
    private fun stripOverlap(partial: String): String {
        val fw = lastFinal.split(' ').filter { it.isNotBlank() }
        val pw = partial.split(' ').filter { it.isNotBlank() }
        if (fw.isEmpty() || pw.size < 3) return partial
        val max = minOf(fw.size, pw.size, 14)
        for (k in max downTo 3) {
            if (fw.takeLast(k).joinToString(" ").equals(pw.take(k).joinToString(" "), ignoreCase = true)) {
                return pw.drop(k).joinToString(" ")
            }
        }
        return partial
    }

    /** 按词折成最多 MAX_LINES 行，避免一整句挤成四五行盖住画面 */
    private fun wrapLines(text: String, maxChars: Int = 56): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (w in text.split(' ')) {
            if (w.isEmpty()) continue
            if (sb.isNotEmpty() && sb.length + 1 + w.length > maxChars) {
                out.add(sb.toString())
                sb.setLength(0)
            }
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(w)
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        if (out.size <= MAX_LINES) return out
        val tail = out.takeLast(MAX_LINES).toMutableList()
        tail[0] = "… " + tail[0]
        return tail
    }

    private fun stopInternal() {
        startJob?.cancel()
        startJob = null
        consumerJob?.cancel()
        consumerJob = null
        clearJob?.cancel()
        clearJob = null
        PcmTapBus.stopCapture()
        val e = engine
        engine = null
        if (e != null) {
            try {
                e.release()
            } catch (_: Throwable) {
            }
        }
        currentKind = null
        _ui.update {
            it.copy(
                active = false,
                engineLabel = "",
                partial = "",
                downloading = false,
                downloadPercent = -1
            )
        }
    }

    private fun publishIdle(text: String) {
        _ui.update {
            it.copy(
                enabled = enabled,
                active = false,
                engineLabel = "",
                partial = "",
                lines = emptyList(),
                statusText = text,
                error = null
            )
        }
    }

    /** 当前实际引擎名（供状态文案使用） */
    private val engineLabel: String
        get() = engine?.kind?.displayName ?: ""

    companion object {
        private const val CHUNK_SAMPLES = 3_200 // 200ms @16k
        private const val MAX_LINES = 2
        private const val LINE_LINGER_MS = 5_000L

        /** 句子确认后，字幕额外停留多久（时间轴窗口 = 确认时刻 + 该值） */
        private const val CUE_HOLD_MS = 1_500L

        /** 时间轴最多回看多久的 cue（超出直接丢，避免列表无限增长） */
        private const val CUE_KEEP_MS = 30_000L

        /** 同时保留的 cue 上限 */
        private const val CUE_MAX = 12
    }
}


