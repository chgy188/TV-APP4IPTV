package com.example.composedtv.asr

import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * Vosk 英文流式识别（Kaldi HMM-DNN）。
 * 优点：极轻量、Android 5.1 可用；缺点：无标点、对背景音乐较敏感。
 */
class VoskAsrEngine(private val modelDir: File) : AsrEngine {

    override val kind: AsrEngineKind = AsrEngineKind.VOSK

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var callback: ((String, String?) -> Unit)? = null

    @Synchronized
    override fun start(onText: (partial: String, finalLine: String?) -> Unit) {
        callback = onText
        val m = Model(modelDir.absolutePath)
        model = m
        // 16kHz 采样率由模型自带；small en-us 即 16k
        recognizer = Recognizer(m, 16_000f).also { it.setWords(false) }
    }

    /**
     * 必须与 [release] 互斥：feed 里是 JNI 原生调用，
     * 若一边 acceptWaveForm 一边 close() 原生句柄，会直接 SIGABRT（Android 5.1 上是硬崩，无 Java 栈）。
     */
    @Synchronized
    override fun feed(samples: ShortArray, length: Int) {
        val r = recognizer ?: return
        val chunk = if (length == samples.size) samples else samples.copyOf(length)
        val endOfUtterance = try {
            r.acceptWaveForm(chunk, chunk.size)
        } catch (t: Throwable) {
            return
        }
        val partial = parseText(r.partialResult, "partial")
        if (endOfUtterance) {
            val finalLine = parseText(r.result, "text")
            callback?.invoke("", finalLine.ifBlank { null })
        } else if (partial.isNotBlank()) {
            callback?.invoke(partial, null)
        }
    }

    @Synchronized
    override fun reset() {
        try {
            recognizer?.reset()
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    override fun release() {
        callback = null
        try {
            recognizer?.close()
        } catch (_: Throwable) {
        }
        recognizer = null
        try {
            model?.close()
        } catch (_: Throwable) {
        }
        model = null
    }

    private fun parseText(json: String?, key: String): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString(key, "").trim()
        } catch (t: Throwable) {
            ""
        }
    }
}
