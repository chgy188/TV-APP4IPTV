package com.example.composedtv.asr

import android.util.Log
import com.example.composedtv.data.remote.ApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.LinkedHashMap

/**
 * 实时字幕英译中调度器（只翻已确认 final 句，绝不翻 partial）。
 *
 * 设计要点：
 * - 独立协程 + 有界队列，submit() 仅 trySend，永不阻塞 ASR 的 PCM 消费协程；
 * - 队列满时丢最旧的句子（过期的译文比没有译文更糟）；
 * - 排队超过 [MAX_QUEUE_AGE_MS] 的句子直接跳过，避免译文持续落后画面；
 * - 单次请求超时 [REQUEST_TIMEOUT_MS]，失败静默回退英文（英文已即时上屏）；
 * - 进程内 LRU 缓存，重复句不重复请求后端。
 */
class SubtitleTranslator(
    private val queueCapacity: Int = QUEUE_CAPACITY,
    private val requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
    private val maxQueueAgeMs: Long = MAX_QUEUE_AGE_MS,
    private val onResult: (id: Long, translated: String) -> Unit
) {
    private data class Request(val id: Long, val text: String, val enqueuedAt: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // queueCapacity=1 + DROP_OLDEST 即为「只保留最新一条」的单槽位通道
    private val queue = Channel<Request>(
        capacity = queueCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val cache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > CACHE_MAX
    }

    @Volatile
    private var enabled = false
    private var worker: Job? = null

    @Volatile
    private var lastDisabledLogAt = 0L

    fun configure(enabled: Boolean) {
        val changed = this.enabled != enabled
        this.enabled = enabled
        if (changed) Log.i("SubtitleTranslator", "翻译受理开关 -> $enabled")
        if (!enabled) drainQueue()
        if (enabled && worker?.isActive != true) startWorker()
    }

    fun submit(id: Long, english: String) {
        if (!enabled) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastDisabledLogAt > 10_000L) {
                lastDisabledLogAt = now
                Log.w("SubtitleTranslator", "翻译未受理（enabled=false），跳过 id=$id")
            }
            return
        }
        val text = english.trim()
        if (text.isEmpty()) return
        queue.trySend(Request(id, text, android.os.SystemClock.elapsedRealtime()))
    }

    fun clear() {
        drainQueue()
    }

    fun release() {
        enabled = false
        worker?.cancel()
        worker = null
        scope.cancel()
    }

    private fun drainQueue() {
        while (queue.tryReceive().isSuccess) { /* 丢弃在途句子 */ }
    }

    private fun startWorker() {
        worker = scope.launch {
            for (req in queue) {
                try {
                    if (!enabled) continue
                    val age = android.os.SystemClock.elapsedRealtime() - req.enqueuedAt
                    if (age > maxQueueAgeMs) {
                        Log.w("SubtitleTranslator", "排队过期跳过 id=${req.id} age=${age}ms")
                        continue
                    }
                    val cached = synchronized(cache) { cache[req.text] }
                    if (cached != null) {
                        onResult(req.id, cached)
                        continue
                    }
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    val zh = try {
                        withTimeout(requestTimeoutMs) { ApiClient.translateSubtitle(req.text) }
                    } catch (t: Throwable) {
                        Log.w("SubtitleTranslator", "翻译失败 id=${req.id}: ${t.javaClass.simpleName} ${t.message}")
                        null
                    }
                    if (!zh.isNullOrBlank()) {
                        synchronized(cache) { cache[req.text] = zh }
                        Log.i("SubtitleTranslator", "翻译成功 id=${req.id} 耗时=${android.os.SystemClock.elapsedRealtime() - t0}ms: $zh")
                        onResult(req.id, zh)
                    } else {
                        Log.w("SubtitleTranslator", "翻译返回空 id=${req.id}")
                    }
                } catch (t: Throwable) {
                    Log.w("SubtitleTranslator", "worker 处理异常 id=${req.id}: ${t.message}")
                }
            }
        }
    }

    companion object {
        private const val QUEUE_CAPACITY = 4
        private const val CACHE_MAX = 256
        /** 排队超过该时长则跳过，防止译文滞后于画面 */
        private const val MAX_QUEUE_AGE_MS = 1_200L
        /** 单次翻译请求超时（OCI 本地推理约 100–200ms，留足网络抖动余量） */
        private const val REQUEST_TIMEOUT_MS = 1_800L
    }
}
