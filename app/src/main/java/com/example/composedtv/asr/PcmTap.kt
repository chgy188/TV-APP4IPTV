package com.example.composedtv.asr

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "AsrTap"
private const val DBG = false

/**
 * 从播放链路「旁路」取 PCM：
 * 把一个自定义 AudioProcessor 挂到 DefaultAudioSink 的处理器链上，原样透传音频（不影响出声），
 * 同时复制一份 mono / 16kHz / 16bit 的样本喂给识别引擎。
 *
 * 好处：不需要录音权限（不是 AudioRecord），电视盒子没有麦克风也能用；
 * 拿到的是解码后的干净音轨，比录环境声准确得多。
 */
@OptIn(UnstableApi::class)
object PcmTapBus {

    private const val TARGET_RATE = 16_000
    private const val RING_SECONDS = 8

    private val ring = ShortRing(TARGET_RATE * RING_SECONDS)

    @Volatile
    var isCapturing: Boolean = false
        private set

    /** 只有「当前胜出的主 player」的处理器才允许写入，避免竞速候选重复喂音 */
    @Volatile
    private var activeOwner: Any? = null

    fun setOwner(owner: Any?) {
        activeOwner = owner
    }

    fun startCapture() {
        ring.clear()
        isCapturing = true
    }

    fun stopCapture() {
        isCapturing = false
        ring.clear()
        // 保留 activeOwner：切台/重启引擎后新的主 player 会重新 setOwner，
        // 这里清空反而会让「播放中改设置重启识别」拿不到音频。
    }

    fun available(): Int = ring.available()

    fun readInto(dest: ShortArray, maxSamples: Int): Int = ring.read(dest, maxSamples)

    fun createProcessor(ownerRef: AtomicReference<Any?>): AudioProcessor =
        TeePcmAudioProcessor(ownerRef)

    /**
     * 播放器 flush/reset 时清掉该 player 的残留样本；
     * 只影响当前主 player，避免竞速候选的 flush 误伤正在识别的主路。
     */
    internal fun onProcessorFlush(owner: Any?) {
        val expected = activeOwner ?: return
        if (owner != null && owner === expected) {
            ring.clear()
        }
    }

    private val okCounter = AtomicInteger(0)

    internal fun offer(owner: Any?, input: ByteBuffer, format: AudioProcessor.AudioFormat) {
        val expectedOwner = activeOwner ?: run {
            if (DBG) Log.d(TAG, "offer skip: no activeOwner")
            return
        }
        if (!isCapturing || owner == null || owner !== expectedOwner) {
            if (DBG) Log.d(TAG, "offer skip: capturing=$isCapturing ownerNull=${owner == null}")
            return
        }

        val mono = toMono16k(input, format) ?: run {
            if (DBG) Log.d(TAG, "offer skip: unsupported enc=${format.encoding}")
            return
        }
        if (mono.isNotEmpty()) {
            val n = okCounter.incrementAndGet()
            if (DBG && (n <= 3 || n % 100 == 0)) {
                var peak = 0
                var sumAbs = 0L
                for (s in mono) {
                    val a = if (s < 0) -s.toInt() else s.toInt()
                    if (a > peak) peak = a
                    sumAbs += a
                }
                Log.d(
                    TAG,
                    "offer ok #$n ${mono.size} samples src=${format.sampleRate}Hz/${format.channelCount}ch " +
                            "peak=$peak avg=${sumAbs / mono.size}"
                )
            }
            ring.write(mono, mono.size)
        }
    }

    // ===== PCM 转换：多声道混单 + 重采样到 16kHz =====

    private fun toMono16k(input: ByteBuffer, format: AudioProcessor.AudioFormat): ShortArray? {
        val channels = format.channelCount.coerceAtLeast(1)
        val sampleRate = format.sampleRate
        if (sampleRate <= 0) return null
        // 关键：Android AudioSink 的 PCM 是小端；ByteBuffer 默认大端顺序，直接 getShort() 会把每个样本
        // 的高低字节对调，幅度放大约 256 倍并削顶，听感变成噪声、识别结果为空。
        input.order(java.nio.ByteOrder.LITTLE_ENDIAN)

        return when (format.encoding) {
            C.ENCODING_PCM_16BIT -> {
                val bytesPerFrame = 2 * channels
                val frames = input.remaining() / bytesPerFrame
                if (frames <= 0) return null
                val mono = ShortArray(frames)
                for (i in 0 until frames) {
                    var sum = 0
                    for (c in 0 until channels) {
                        sum += input.getShort()
                    }
                    mono[i] = (sum / channels).toShort()
                }
                resample(mono, sampleRate)
            }
            C.ENCODING_PCM_FLOAT -> {
                val bytesPerFrame = 4 * channels
                val frames = input.remaining() / bytesPerFrame
                if (frames <= 0) return null
                val mono = ShortArray(frames)
                for (i in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channels) {
                        sum += input.getFloat()
                    }
                    val v = ((sum / channels) * 32767f).toInt().coerceIn(-32768, 32767)
                    mono[i] = v.toShort()
                }
                resample(mono, sampleRate)
            }
            else -> null
        }
    }

    /** 线性插值 + 均值降采样，够用且便宜（48k→16k 就是 3:1 均值） */
    private fun resample(input: ShortArray, inputRate: Int): ShortArray {
        if (inputRate == TARGET_RATE || input.isEmpty()) return input
        val ratio = inputRate.toDouble() / TARGET_RATE.toDouble()
        val outLen = (input.size / ratio).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        if (ratio >= 1.0) {
            for (i in 0 until outLen) {
                val start = (i * ratio).toInt()
                val end = ((i + 1) * ratio).toInt().coerceAtMost(input.size).coerceAtLeast(start + 1)
                var sum = 0
                var n = 0
                for (j in start until end) {
                    sum += input[j]
                    n++
                }
                out[i] = if (n > 0) (sum / n).toShort() else 0
            }
        } else {
            for (i in 0 until outLen) {
                val pos = i * ratio
                val idx = pos.toInt()
                val frac = pos - idx
                val a = input[idx.coerceIn(0, input.size - 1)]
                val b = input[(idx + 1).coerceIn(0, input.size - 1)]
                out[i] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }

    /** 固定容量环形缓冲：识别线程偶尔落后时丢最旧样本，避免延迟无限增长 */
    private class ShortRing(private val capacity: Int) {
        private val data = ShortArray(capacity)
        private var head = 0
        private var size = 0

        @Synchronized
        fun write(src: ShortArray, length: Int) {
            if (length <= 0) return
            var start = 0
            var n = length
            if (n > capacity) {
                start = n - capacity
                n = capacity
                size = 0
                head = 0
            }
            for (i in 0 until n) {
                data[(head + size) % capacity] = src[start + i]
                if (size < capacity) {
                    size++
                } else {
                    head = (head + 1) % capacity
                }
            }
        }

        @Synchronized
        fun available(): Int = size

        @Synchronized
        fun read(dest: ShortArray, maxSamples: Int): Int {
            val n = minOf(maxSamples, size)
            for (i in 0 until n) {
                dest[i] = data[(head + i) % capacity]
            }
            head = (head + n) % capacity
            size -= n
            return n
        }

        @Synchronized
        fun clear() {
            head = 0
            size = 0
        }
    }
}

/**
 * 旁路取音的 AudioProcessor：不改数据，只复制一份给 PcmTapBus。
 * 必须原样输出，否则会静音。
 */
@OptIn(UnstableApi::class)
class TeePcmAudioProcessor(
    private val ownerRef: AtomicReference<Any?>
) : BaseAudioProcessor() {

    private val queueCounter = AtomicInteger(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // 直接透传：不对采样率/声道做任何改动
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val n = queueCounter.incrementAndGet()
        if (DBG && (n <= 3 || n % 200 == 0)) {
            Log.d(TAG, "queueInput #$n bytes=$remaining enc=${inputAudioFormat.encoding} " +
                    "${inputAudioFormat.sampleRate}Hz/${inputAudioFormat.channelCount}ch capturing=${PcmTapBus.isCapturing}")
        }

        if (PcmTapBus.isCapturing) {
            // duplicate 不移动原 buffer，复制后交给旁路
            PcmTapBus.offer(ownerRef.get(), inputBuffer.duplicate(), inputAudioFormat)
        }

        val output = replaceOutputBuffer(remaining)
        output.put(inputBuffer)
        output.flip()
    }

    override fun onFlush() {
        // 切台/seek 后丢弃未识别完的尾巴
        PcmTapBus.onProcessorFlush(ownerRef.get())
    }

    override fun onReset() {
        PcmTapBus.onProcessorFlush(ownerRef.get())
    }
}

