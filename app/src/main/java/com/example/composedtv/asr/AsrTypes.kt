package com.example.composedtv.asr

/**
 * 实时英文字幕：识别引擎选择。
 *
 * AUTO 按硬件自动挑：
 * - arm64 + Android 6.0(API23) 以上 + 内存充足 → Zipformer（sherpa-onnx，精度高）
 * - 其余（如极米 H1S，Android 5.1 / API22 / armeabi-v7a）→ Vosk small（轻量、兼容老系统）
 */
enum class AsrEngineMode(val value: Int, val label: String) {
    AUTO(0, "自动（按硬件选择）"),
    ZIPFORMER(1, "Zipformer（精度优先）"),
    VOSK(2, "Vosk（低占用）");

    companion object {
        fun fromValue(value: Int): AsrEngineMode =
            entries.firstOrNull { it.value == value } ?: AUTO
    }
}

/** 实际使用的识别后端 */
enum class AsrEngineKind(val label: String, val displayName: String) {
    /** sherpa-onnx 流式 Zipformer（英文 int8） */
    ZIPFORMER("Zipformer 英文模型", "Zipformer"),

    /** Vosk small en-us（Kaldi，极轻量） */
    VOSK("Vosk 英文小模型", "Vosk")
}

/** 设备能力画像（只做一次性探测，结果缓存） */
data class AsrDeviceProfile(
    val sdkInt: Int,
    val abis: List<String>,
    val soc: String,
    val totalMemoryMb: Long
) {
    /**
     * Zipformer 需要「主 ABI 就是 arm64」+ API23（sherpa/onnxruntime 的 minSdk）+ 内存充足。
     *
     * 为什么必须看主 ABI 而不是「是否包含 arm64」：部分 x86 模拟器 / 云真机会在
     * SUPPORTED_ABIS 里列出 arm64-v8a（native bridge 翻译），但 APK 里的 arm64 JNI
     * 实际加载会崩（dlopen 失败或 SIGSEGV，后者 try/catch 也兜不住），只能落回 Vosk。
     */
    val canRunZipformer: Boolean
        get() = sdkInt >= 23 &&
                abis.firstOrNull()?.startsWith("arm64") == true &&
                totalMemoryMb >= 1_800L

    val recommendedKind: AsrEngineKind
        get() = if (canRunZipformer) AsrEngineKind.ZIPFORMER else AsrEngineKind.VOSK

    /** 用于设置页展示的一句话设备说明 */
    fun describe(): String {
        val abi = if (abis.any { it == "arm64-v8a" }) "arm64" else (abis.firstOrNull() ?: "unknown")
        return "Android ${sdkInt} · $abi · ${totalMemoryMb}MB · ${soc.ifBlank { "未知芯片" }}"
    }
}

/** 一条时间轴字幕：窗口按「播放器媒体时间」定义，渲染时按当前位置取用 */
data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    /** 句唯一标识：译文异步返回后靠它精确替换对应句，避免误改新句 */
    val id: Long = 0L,
    /** 文本是否已被替换为译文 */
    val translated: Boolean = false
)

/** 实时字幕 UI 状态（供 Compose 悬浮层 / 设置抽屉读取） */
data class LiveSubtitleUi(
    /** 用户是否在设置里开启 */
    val enabled: Boolean = false,
    /** 引擎是否已在运行（真正出字） */
    val active: Boolean = false,
    /** 当前后端名（Zipformer / Vosk） */
    val engineLabel: String = "",
    /** 对应模型是否已下载完成 */
    val modelReady: Boolean = false,
    val downloading: Boolean = false,
    /** 0..100；-1 表示未在下载 */
    val downloadPercent: Int = -1,
    /** 最近两条已确认字幕（旧→新） */
    val lines: List<String> = emptyList(),
    /** 正在识别的中间结果（灰色显示） */
    val partial: String = "",
    /** 带媒体时间戳的已确认字幕（时间轴对齐用，旧→新） */
    val cues: List<SubtitleCue> = emptyList(),
    /** ASR 相对播放位置的滞后（毫秒，诊断用；负数/0 表示未知） */
    val asrLagMs: Long = 0L,
    /** 翻译模式：开启时优先展示增量中文/已确认译文，不被英文 partial 遮挡 */
    val translateEnabled: Boolean = false,
    /** 增量 partial 翻译得到的当前句中文（节流重翻，非空时优先于 partial/activeCue 显示） */
    val incrementalZh: String = "",
    /** 状态提示（准备中 / 已启用 / 错误） */
    val statusText: String = "",
    val error: String? = null
) {
    /** 设置抽屉里模型项的动态文案 */
    fun modelActionLabel(approxMb: Int): String = when {
        downloading && downloadPercent >= 0 -> "下载中 $downloadPercent%（点此查看进度）"
        downloading -> "下载中…"
        modelReady -> "模型已就绪（$approxMb MB，点此重新下载）"
        else -> "下载模型（约 $approxMb MB，需联网）"
    }
}

/** 识别后端统一接口，屏蔽 Vosk / sherpa-onnx 差异 */
interface AsrEngine {
    val kind: AsrEngineKind

    /**
     * 启动识别。
     * @param onText partial=当前中间结果；finalLine 非空表示一句已结束（用于追加字幕行）
     */
    fun start(onText: (partial: String, finalLine: String?) -> Unit)

    /** 喂入 16kHz / 单声道 / 16bit PCM，length 为有效样本数 */
    fun feed(samples: ShortArray, length: Int)

    /** 丢弃当前未完成的句子 */
    fun reset()

    fun release()
}
