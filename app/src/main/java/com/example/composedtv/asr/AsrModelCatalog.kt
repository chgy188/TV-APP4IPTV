package com.example.composedtv.asr

import java.io.File

/**
 * 模型下载清单：APK 内不打包模型（否则 +110MB），首次开启实时字幕时按需下载。
 * 下载源默认 hf-mirror（国内可达），失败后自动尝试 HuggingFace 官方源。
 */
sealed interface AsrModelSpec {
    val kind: AsrEngineKind
    /** 模型解压后的目录名（filesDir/asr_models/<dirName>） */
    val dirName: String
    val label: String
    val totalBytes: Long

    val approxMb: Int get() = ((totalBytes + 1024L * 1024L - 1) / (1024L * 1024L)).toInt()

    /** 就绪判定所需的相对文件路径 */
    val requiredFiles: List<String>

    /** 单文件模型（Zipformer：encoder/decoder/joiner/tokens 分别下载） */
    data class RemoteFiles(
        override val kind: AsrEngineKind,
        override val dirName: String,
        override val label: String,
        override val requiredFiles: List<String>,
        val files: List<RemoteFile>
    ) : AsrModelSpec {
        override val totalBytes: Long = files.sumOf { it.size }
    }

    /** 压缩包模型（Vosk：官方 zip，解压后去掉顶层目录） */
    data class RemoteZip(
        override val kind: AsrEngineKind,
        override val dirName: String,
        override val label: String,
        override val requiredFiles: List<String>,
        val zipSize: Long,
        val zipSha256: String,
        val zipUrls: List<String>,
        /** zip 内顶层目录名（解压时剥掉） */
        val zipRootDir: String
    ) : AsrModelSpec {
        override val totalBytes: Long = zipSize
    }
}

data class RemoteFile(
    val name: String,
    val size: Long,
    val sha256: String,
    val urls: List<String>
)

object AsrModelCatalog {

    private const val HF_MIRROR = "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-en-2023-06-26/resolve/main/"
    private const val HF_OFFICIAL = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-2023-06-26/resolve/main/"

    /**
     * sherpa-onnx streaming Zipformer 英文（2023-06-26，chunk16-left128，int8）
     * 全套 4 个文件约 69MB；流式延迟低、自带断句，适合观影字幕。
     */
    val ZIPFORMER: AsrModelSpec.RemoteFiles = AsrModelSpec.RemoteFiles(
        kind = AsrEngineKind.ZIPFORMER,
        dirName = "sherpa_zipformer_en_2023",
        label = "Zipformer 英文模型",
        requiredFiles = listOf(
            "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
            "decoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
            "joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
            "tokens.txt"
        ),
        files = listOf(
            RemoteFile(
                name = "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                size = 71_083_163L,
                sha256 = "563fde436d16cf7607cf408cd6b30909819d03162652ef389c2450ced3f45ac1",
                urls = listOf(
                    HF_MIRROR + "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                    HF_OFFICIAL + "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
                )
            ),
            RemoteFile(
                name = "decoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                size = 1_307_236L,
                sha256 = "98da299f471e38bb4e1a8df579b8cc9122d6039576a77e357b3c60f17dd83b02",
                urls = listOf(
                    HF_MIRROR + "decoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                    HF_OFFICIAL + "decoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
                )
            ),
            RemoteFile(
                name = "joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                size = 259_335L,
                sha256 = "d944208d660d67c8d72cd2acaeac971fa5ceb8c80e76c1968148846fedd6e297",
                urls = listOf(
                    HF_MIRROR + "joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                    HF_OFFICIAL + "joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
                )
            ),
            RemoteFile(
                name = "tokens.txt",
                size = 5_048L,
                sha256 = "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb",
                urls = listOf(
                    HF_MIRROR + "tokens.txt",
                    HF_OFFICIAL + "tokens.txt"
                )
            )
        )
    )

    /** Vosk small en-us（约 39MB，Android 5.1 老设备可用） */
    val VOSK: AsrModelSpec.RemoteZip = AsrModelSpec.RemoteZip(
        kind = AsrEngineKind.VOSK,
        dirName = "vosk_small_en_us",
        label = "Vosk 英文小模型",
        requiredFiles = listOf("am/final.mdl", "conf/model.conf"),
        zipSize = 41_205_931L,
        zipSha256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498",
        // 源顺序：国内优先。
        // hf-mirror 上是同一份官方包的镜像（大小/SHA-256 均与 alphacephei 官方一致，实测 1.2MB/s），
        // alphacephei 官方源在国内常只有 20KB/s 级别（40MB 要半小时），只作兜底。
        zipUrls = listOf(
            "https://hf-mirror.com/rhasspy/vosk-models/resolve/main/en/vosk-model-small-en-us-0.15.zip",
            "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        ),
        zipRootDir = "vosk-model-small-en-us-0.15"
    )

    fun spec(kind: AsrEngineKind): AsrModelSpec = when (kind) {
        AsrEngineKind.ZIPFORMER -> ZIPFORMER
        AsrEngineKind.VOSK -> VOSK
    }

    fun specFor(mode: AsrEngineMode, profile: AsrDeviceProfile): AsrModelSpec {
        val kind = when (mode) {
            AsrEngineMode.AUTO -> profile.recommendedKind
            AsrEngineMode.ZIPFORMER -> if (profile.canRunZipformer) AsrEngineKind.ZIPFORMER else AsrEngineKind.VOSK
            AsrEngineMode.VOSK -> AsrEngineKind.VOSK
        }
        return spec(kind)
    }
}

/** 从模型目录拼出 sherpa 需要的四个绝对路径 */
fun AsrModelSpec.RemoteFiles.pathOf(name: String, dir: File): String =
    File(dir, name).absolutePath
