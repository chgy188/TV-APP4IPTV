package com.example.composedtv.asr

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * sherpa-onnx 流式 Zipformer（int8）英文识别。
 * 自带端点检测：一句话结束 → 上屏为最终字幕；中间结果实时更新。
 */
class SherpaAsrEngine(private val modelDir: File) : AsrEngine {

    override val kind: AsrEngineKind = AsrEngineKind.ZIPFORMER

    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var callback: ((String, String?) -> Unit)? = null
    private var floatBuf = FloatArray(CHUNK_SAMPLES)
    private var lastPartial = ""

    @Synchronized
    override fun start(onText: (partial: String, finalLine: String?) -> Unit) {
        callback = onText

        val encoder = File(modelDir, ENCODER).absolutePath
        val decoder = File(modelDir, DECODER).absolutePath
        val joiner = File(modelDir, JOINER).absolutePath
        val tokens = File(modelDir, TOKENS).absolutePath

        val config = OnlineRecognizerConfig()
        config.featConfig = FeatureConfig(SAMPLE_RATE, 80, 0f)
        config.modelConfig = OnlineModelConfig().apply {
            transducer = OnlineTransducerModelConfig(encoder, decoder, joiner)
            this.tokens = tokens
            numThreads = 2
            provider = "cpu"
            modelType = "zipformer"
        }
        config.enableEndpoint = true
        config.decodingMethod = "greedy_search"
        config.maxActivePaths = 4

        // AssetManager 传 null → 走 newFromFile，模型路径为绝对路径（边下边用，无需打包进 assets）
        val r = OnlineRecognizer(null as AssetManager?, config)
        recognizer = r
        stream = r.createStream("")
        lastPartial = ""
    }

    override fun feed(samples: ShortArray, length: Int) {
        val r = recognizer ?: return
        val s = stream ?: return
        if (length <= 0) return

        if (floatBuf.size != length) floatBuf = FloatArray(length)
        for (i in 0 until length) {
            floatBuf[i] = samples[i] / 32768.0f
        }
        try {
            s.acceptWaveform(floatBuf, SAMPLE_RATE)
            while (r.isReady(s)) {
                r.decode(s)
            }
        } catch (t: Throwable) {
            return
        }

        val text = try {
            r.getResult(s).text.trim()
        } catch (t: Throwable) {
            ""
        }

        if (r.isEndpoint(s)) {
            callback?.invoke("", text.ifBlank { null })
            lastPartial = ""
            try {
                r.reset(s)
            } catch (_: Throwable) {
            }
        } else if (text != lastPartial) {
            lastPartial = text
            callback?.invoke(text, null)
        }
    }

    @Synchronized
    override fun reset() {
        val r = recognizer ?: return
        val s = stream ?: return
        try {
            r.reset(s)
        } catch (_: Throwable) {
        }
        lastPartial = ""
    }

    @Synchronized
    override fun release() {
        callback = null
        try {
            stream?.release()
        } catch (_: Throwable) {
        }
        stream = null
        try {
            recognizer?.release()
        } catch (_: Throwable) {
        }
        recognizer = null
        lastPartial = ""
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 3_200

        val ENCODER = "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
        val DECODER = "decoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
        val JOINER = "joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx"
        val TOKENS = "tokens.txt"
    }
}
