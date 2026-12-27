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
    /** final 英文句异步翻译为中文（独立协程，不阻塞 ASR 喂 PCM） */
    private val translator = SubtitleTranslator(onResult = ::onTranslationResult)

    /** partial 增量翻译：单槽位只留最新一条，超时更短，绝不与 final 抢队列 */
    private val partialTranslator = SubtitleTranslator(
        queueCapacity = 1,
        requestTimeoutMs = PARTIAL_REQUEST_TIMEOUT_MS,
        maxQueueAgeMs = 6_000L,
        onResult = ::onPartialTranslationResult
    )
    private val partialLock = Any()
    private var partialThrottleJob: Job? = null

    @Volatile
    private var latestPartialReqId = 0L
    private var lastPartialSubmitAtMs = 0L
    private var lastPartialSubmittedWords = 0
    private var lastPartialSubmittedText = ""
    private var latestRawPartial = ""
    /** 用户设置里的翻译开关；与识别启用状态一起决定 translator 是否受理 */
    private var wantTranslation = false
    private var cueSeq = 0L

    @Volatile
    private var playing = false

    private var engine: AsrEngine? = null
    private var startJob: Job? = null
    private var consumerJob: Job? = null
    /** 已确认句子（降级模式）的延迟清除任务 */
    private var clearJob: Job? = null
    /** 未确认 partial 的超时清除任务（文本稳定后自动撤下） */
    private var partialClearJob: Job? = null
    private var lastPartialAtMs = 0L
    private var currentKind: AsrEngineKind? = null

    /** 上一句已确认文本，用于剪掉 partial 里重复的结尾 */
    private var lastFinal: String = ""

    // ===== 下载进度/速度显示（慢链路时能看出到底在动还是在卡） =====
    private var dlBytesAt = 0L
    private var dlTimeAt = 0L
    private var dlSpeedBps = 0L

    private fun resetDownloadMeter() {
        dlBytesAt = 0L
        dlTimeAt = 0L
        dlSpeedBps = 0L
    }

    /** 生成「正在下载 xxx 12.3/41 MB · 320 KB/s」文案，回调过密时按 600ms 节流 */
    private fun downloadText(spec: AsrModelSpec, done: Long, total: Long): String {
        val now = android.os.SystemClock.elapsedRealtime()
        if (dlTimeAt == 0L) {
            dlTimeAt = now
            dlBytesAt = done
        } else {
            val dt = now - dlTimeAt
            if (dt >= 600L) {
                val inst = (done - dlBytesAt) * 1000L / dt
                if (inst > 0L) dlSpeedBps = inst
                dlBytesAt = done
                dlTimeAt = now
            }
        }
        val doneMb = String.format("%.1f", done / 1048576.0)
        val totalMb = String.format("%.0f", total / 1048576.0)
        val speed = when {
            dlSpeedBps <= 0L -> ""
            dlSpeedBps < 1024L -> " · ${dlSpeedBps} B/s"
            else -> " · ${dlSpeedBps / 1024L} KB/s"
        }
        return "正在下载 ${spec.label} $doneMb/$totalMb MB$speed"
    }

    /** 媒体时钟：读取播放器当前位置（毫秒），由 PlayerEngine 注入 */
    @Volatile
    private var mediaClock: () -> Long = { -1L }

    /** 当前未确认句子「开始被识别到」的媒体时间；-1 表示无进行中的句子 */
    private var segmentStartMs: Long = -1L
    /** 当前 lines 对应的 cue id；译文异步返回后靠它判断该不该替换当前显示行 */
    private var lastLineCueId: Long = -1L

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

    /** 设置变更时由 PlayerEngine 调用（播放中修改即时生效，无需重启识别引擎） */
    fun configureTranslation(enabled: Boolean) {
        val changed = wantTranslation != enabled
        wantTranslation = enabled
        translator.configure(enabled && this.enabled)
        partialTranslator.configure(enabled && this.enabled)
        if (!enabled) resetPartialIncremental(clearUi = false)
        if (changed) {
            _ui.update { it.copy(translateEnabled = enabled, incrementalZh = if (enabled) it.incrementalZh else "") }
        }
    }

    /** 设置变更时由 PlayerEngine 调用（播放中修改即时生效） */
    fun configure(enabled: Boolean, mode: AsrEngineMode) {
        val changed = this.enabled != enabled || this.mode != mode
        this.enabled = enabled
        this.mode = mode
        translator.configure(wantTranslation && enabled)
        partialTranslator.configure(wantTranslation && enabled)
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
            resetPartialIncremental(clearUi = false)
            _ui.update {
                it.copy(
                    active = true,
                    statusText = "实时英文字幕已启用（$engineLabel）",
                    lines = emptyList(),
                    partial = "",
                    cues = emptyList(),
                    asrLagMs = 0L,
                    incrementalZh = ""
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
        clearJob?.cancel()
        clearJob = null
        partialClearJob?.cancel()
        partialClearJob = null
        lastPartialAtMs = 0L
        translator.clear()
        resetPartialIncremental(clearUi = false)
        try {
            engine?.reset()
        } catch (_: Throwable) {
        }
        segmentStartMs = -1L
        lastLineCueId = -1L
        _ui.update {
            it.copy(
                active = false,
                partial = "",
                lines = emptyList(),
                cues = emptyList(),
                asrLagMs = 0L,
                incrementalZh = "",
                statusText = if (enabled) "将在播放开始后启用" else "实时字幕已关闭"
            )
        }
    }    /** 设置页「下载模型」按钮 */
    fun downloadModelNow() {
        scope.launch {
            val spec = AsrModelCatalog.spec(resolveKind())
            try {
                resetDownloadMeter()
                store.ensure(
                    spec = spec,
                    onProgress = { pct ->
                        _ui.update {
                            it.copy(
                                downloading = true,
                                downloadPercent = pct
                            )
                        }
                    },
                    shouldContinue = { isActive },
                    onBytes = { done, total ->
                        _ui.update {
                            it.copy(downloading = true, statusText = downloadText(spec, done, total))
                        }
                    }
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
        translator.release()
        partialTranslator.release()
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
                Log.e("AsrCtrl", "启动失败: ${t.javaClass.simpleName}: ${t.message}", t)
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
        Log.d(
            "AsrCtrl",
            "开始启动 kind=$kind sdk=${profile.sdkInt} abis=${profile.abis} mem=${profile.totalMemoryMb}MB " +
                "spec=${spec.dirName} ready=${store.isReady(spec)}"
        )

        _ui.update {
            it.copy(
                engineLabel = "",
                active = false,
                modelReady = store.isReady(spec),
                statusText = "正在检查${spec.label}…",
                error = null
            )
        }

        resetDownloadMeter()
        val dir = store.ensure(
            spec = spec,
            onProgress = { pct ->
                _ui.update { it.copy(downloading = true, downloadPercent = pct) }
            },
            shouldContinue = { selfJob?.isActive == true },
            onBytes = { done, total ->
                _ui.update { it.copy(downloading = true, statusText = downloadText(spec, done, total)) }
            }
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
                resetDownloadMeter()
                val voskDir = store.ensure(
                    spec = voskSpec,
                    onProgress = { pct ->
                        _ui.update { it.copy(downloading = true, downloadPercent = pct) }
                    },
                    shouldContinue = { selfJob?.isActive == true },
                    onBytes = { done, total ->
                        _ui.update {
                            it.copy(downloading = true, statusText = downloadText(voskSpec, done, total))
                        }
                    }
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

        if (cleanFinal.isNotEmpty()) {
            // 断句确认：收掉上一条的清除定时器与进行中的 partial
            clearJob?.cancel()
            clearJob = null
            partialClearJob?.cancel()
            partialClearJob = null
        lastFinal = cleanFinal
        // final 到来：作废所有在途/待发的增量 partial 翻译，切回 activeCue 定稿流程
        resetPartialIncremental(clearUi = false)
        val wrapped = wrapLines(cleanFinal)
            val now = mediaNow()
            val cueId = ++cueSeq
            lastLineCueId = cueId
            if (now > 0L) {
                // 句子窗口用媒体时间：起点取「这句第一次出现 partial 的时刻」，
                // 并限制最大回溯，避免长句/停顿让时间窗盖住之前的画面
                val rawStart = if (segmentStartMs > 0L) segmentStartMs else (now - 1_500L)
                val start = rawStart.coerceIn(now - SEGMENT_MAX_BACK_MS, now).coerceAtLeast(0L)
                val cue = SubtitleCue(
                    startMs = start,
                    // 翻译模式下给足译文请求与阅读时间，避免译文还没回来窗口就过期
                    endMs = now + (if (wantTranslation) ZH_CUE_HOLD_MS else CUE_HOLD_MS),
                    text = wrapped.joinToString("\n"),
                    id = cueId
                )
                _ui.update { current ->
                    val kept = current.cues
                        .filter { it.endMs > now - CUE_KEEP_MS }
                        .takeLast(CUE_MAX - 1)
                    current.copy(
                        lines = wrapped,
                        partial = "",
                        cues = (kept + cue).takeLast(CUE_MAX),
                        asrLagMs = lagMs,
                        incrementalZh = ""
                    )
                }
            } else {
                // 拿不到播放位置（还没起播）：退化成「无时间轴」模式，仍按老逻辑显示
                _ui.update {
                    current -> current.copy(lines = wrapped, partial = "", asrLagMs = lagMs, incrementalZh = "")
                }
            }
            // 英文立即上屏，翻译在独立协程里异步进行；失败保持英文，不影响识别吞吐
            translator.submit(cueId, cleanFinal)
            segmentStartMs = -1L
            // 已确认句保持一段时间再淡出（只清 lines，不碰正在识别的新 partial）
            clearJob = scope.launch {
                delay(LINE_LINGER_MS)
                _ui.update { it.copy(lines = emptyList()) }
            }
        } else {
            // 空 partial（静音/引擎心跳）：不打断已有清除定时器，让断句与超时逻辑正常收尾
            if (cleanPartial.isEmpty()) return
            val wrapped = wrapLines(stripOverlap(cleanPartial))
            if (wrapped.isEmpty()) return
            if (segmentStartMs <= 0L) segmentStartMs = mediaNow()
            val text = wrapped.joinToString("\n")
            if (wantTranslation) onPartialForTranslation(stripOverlap(cleanPartial))
            val textChanged = _ui.value.partial != text
            _ui.update { current ->
                if (current.partial == text && current.asrLagMs == lagMs) current
                else current.copy(partial = text, asrLagMs = lagMs)
            }
            // 仅当文本真正变化才续期；文本稳定超过 PARTIAL_LINGER_MS 自动撤下，
            // 避免说话停顿或断句丢失时半句残留在屏幕上。
            if (textChanged) {
                partialClearJob?.cancel()
                lastPartialAtMs = android.os.SystemClock.elapsedRealtime()
                partialClearJob = scope.launch {
                    delay(PARTIAL_LINGER_MS)
                    if (android.os.SystemClock.elapsedRealtime() - lastPartialAtMs >= PARTIAL_LINGER_MS) {
                        _ui.update { it.copy(partial = "") }
                    }
                }
            }
        }
    }

    /**
     * 译文异步返回：按 [id] 精确替换对应 cue 的文本，并把 endMs 顺延到「译文完成时刻 + 停留时长」，
     * 避免刚返回的中文因时间窗已过而被 UI 轮询漏掉。若当前显示的仍是这句英文，则同步换成中文。
     */
    private fun onTranslationResult(id: Long, translated: String) {
        // 注意：不能用 playing 门控译文回写。重载/竞速瞬停若触发过 onPlaybackStopped()，
        // 后续 ASR 恢复出字（onAsrText 不依赖 playing）时 playing 可能仍为 false，
        // 会导致「英文一直换、翻译全成功、译文却永远被 return 吞掉」。这里只看字幕总开关。
        if (!enabled) {
            android.util.Log.w("SubtitleTranslator", "译文丢弃（字幕总开关已关）id=$id")
            return
        }
        val zhWrapped = wrapLines(translated, maxChars = 28)
        if (zhWrapped.isEmpty()) return
        val zhText = zhWrapped.joinToString("\n")
        val now = mediaNow()
        var restartClear = false
        _ui.update { current ->
            val idx = current.cues.indexOfFirst { it.id == id }
            val oldText = if (idx >= 0) current.cues[idx].text else null
            val cues = if (idx >= 0) {
                val old = current.cues[idx]
                val updated = old.copy(
                    text = zhText,
                    translated = true,
                    endMs = maxOf(old.endMs, now + ZH_CUE_HOLD_MS)
                )
                current.cues.toMutableList().also { it[idx] = updated }
            } else {
                current.cues
            }
            val isCurrentLine = lastLineCueId == id &&
                (oldText == null || current.lines.joinToString("\n") == oldText)
            if (isCurrentLine) restartClear = true
            current.copy(
                cues = cues,
                lines = if (isCurrentLine) zhWrapped else current.lines
            )
        }
        if (restartClear) {
            clearJob?.cancel()
            clearJob = scope.launch {
                delay(LINE_LINGER_MS)
                _ui.update { it.copy(lines = emptyList()) }
            }
        }
        android.util.Log.i("SubtitleTranslator", "译文已写入 id=$id cueFound=${_ui.value.cues.any { it.id == id && it.translated }}")
    }

    /**
     * 方案 A：partial 增量翻译节流。
     * 规则：至少 PARTIAL_MIN_WORDS 个词；距上次发送 ≥PARTIAL_MIN_INTERVAL_MS 且新增 ≥3 词时立即发；
     * 否则挂一个节流任务兜底发送（覆盖说话中间停顿、final 迟迟不来的尾巴）。
     */
    private fun onPartialForTranslation(raw: String) {
        val clean = raw.replace('\n', ' ').trim()
        if (clean.isBlank()) return
        synchronized(partialLock) {
            latestRawPartial = clean
            val now = android.os.SystemClock.elapsedRealtime()
            val words = clean.split(' ').count { it.isNotBlank() }
            val sinceLast = now - lastPartialSubmitAtMs
            val newWords = words - lastPartialSubmittedWords
            val shouldNow = words >= PARTIAL_MIN_WORDS &&
                clean != lastPartialSubmittedText &&
                ((sinceLast >= PARTIAL_MIN_INTERVAL_MS && newWords >= 3) || sinceLast >= 2_000L)
            partialThrottleJob?.cancel()
            partialThrottleJob = null
            if (shouldNow) {
                submitPartialNowLocked(clean, now)
            } else if (clean != lastPartialSubmittedText) {
                val wait = (PARTIAL_MIN_INTERVAL_MS - sinceLast).coerceAtLeast(PARTIAL_TAIL_DELAY_MS)
                partialThrottleJob = scope.launch {
                    delay(wait)
                    synchronized(partialLock) {
                        if (!enabled || !wantTranslation) return@launch
                        val cur = latestRawPartial
                        if (cur.isBlank() || cur == lastPartialSubmittedText) return@launch
                        val curWords = cur.split(' ').count { it.isNotBlank() }
                        if (curWords < PARTIAL_MIN_WORDS) return@launch
                        submitPartialNowLocked(cur, android.os.SystemClock.elapsedRealtime())
                    }
                }
            }
        }
    }

    private fun submitPartialNowLocked(text: String, now: Long) {
        lastPartialSubmitAtMs = now
        lastPartialSubmittedText = text
        lastPartialSubmittedWords = text.split(' ').count { it.isNotBlank() }
        val id = ++latestPartialReqId
        partialTranslator.submit(id, text)
    }

    private fun onPartialTranslationResult(id: Long, zh: String) {
        if (!enabled || !wantTranslation) return
        synchronized(partialLock) {
            if (id != latestPartialReqId) return
        }
        if (zh.isBlank()) return
        val zhText = wrapLines(zh, maxChars = 28).joinToString("\n")
        if (zhText.isBlank()) return
        Log.i("SubtitleTranslator", "增量中文上屏 id=$id: $zhText")
        _ui.update { it.copy(incrementalZh = zhText) }
    }

    private fun resetPartialIncremental(clearUi: Boolean) {
        synchronized(partialLock) {
            partialThrottleJob?.cancel()
            partialThrottleJob = null
            latestPartialReqId++
            lastPartialSubmitAtMs = 0L
            lastPartialSubmittedWords = 0
            lastPartialSubmittedText = ""
            latestRawPartial = ""
        }
        partialTranslator.clear()
        if (clearUi) _ui.update { it.copy(incrementalZh = "") }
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

    /** 按词折成最多 MAX_LINES 行；中文无空格时按字数切分，避免一整句挤成多行盖住画面 */
    private fun wrapLines(text: String, maxChars: Int = 56): List<String> {
        if (text.isEmpty()) return emptyList()
        val words = text.split(' ').filter { it.isNotEmpty() }
        if (words.size == 1 && words[0].length > maxChars) {
            val s = words[0]
            val out = ArrayList<String>()
            var i = 0
            while (i < s.length && out.size < MAX_LINES) {
                val end = minOf(i + maxChars, s.length)
                out.add(s.substring(i, end))
                i = end
            }
            if (i < s.length && out.isNotEmpty()) {
                out[out.lastIndex] = out.last().dropLast(1) + "…"
            }
            return out
        }
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (w in words) {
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
        clearJob?.cancel()
        clearJob = null
        partialClearJob?.cancel()
        partialClearJob = null
        lastPartialAtMs = 0L
        translator.clear()
        resetPartialIncremental(clearUi = true)
        PcmTapBus.stopCapture()
        val consumer = consumerJob
        consumerJob = null
        val e = engine
        engine = null
        currentKind = null
        lastLineCueId = -1L
        _ui.update {
            it.copy(
                active = false,
                engineLabel = "",
                partial = "",
                downloading = false,
                downloadPercent = -1
            )
        }
        // 关键：先让喂 PCM 的协程真正退出，再释放原生识别器。
        // 否则 feed 的 JNI 调用与 release 撞在一起会 SIGABRT（极米 H1S 上实测过一次硬崩）。
        scope.launch {
            runCatching { consumer?.join() }
            if (e != null) runCatching { e.release() }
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
        /** 未确认 partial 文本稳定多久后自动撤下，避免停顿/断句丢失时半句残留 */
        private const val PARTIAL_LINGER_MS = 2_500L
        /** cue 起点最多回溯多久，避免长句时间窗覆盖过宽 */
        private const val SEGMENT_MAX_BACK_MS = 8_000L

        /** 句子确认后，字幕额外停留多久（时间轴窗口 = 确认时刻 + 该值） */
        private const val CUE_HOLD_MS = 1_500L
        /** 翻译模式下已确认句/中文句的停留时长：足够覆盖译文延迟与中文阅读时间 */
        private const val ZH_CUE_HOLD_MS = 4_000L
        /** 增量 partial 翻译节流：最少词数 / 最小发送间隔 / 尾巴兜底延迟 / 单次请求超时 */
        private const val PARTIAL_MIN_WORDS = 4
        private const val PARTIAL_MIN_INTERVAL_MS = 850L
        private const val PARTIAL_TAIL_DELAY_MS = 650L
        private const val PARTIAL_REQUEST_TIMEOUT_MS = 1_300L

        /** 时间轴最多回看多久的 cue（超出直接丢，避免列表无限增长） */
        private const val CUE_KEEP_MS = 30_000L

        /** 同时保留的 cue 上限 */
        private const val CUE_MAX = 12
    }
}


