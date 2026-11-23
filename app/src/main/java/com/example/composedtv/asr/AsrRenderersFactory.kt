package com.example.composedtv.asr

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.util.concurrent.atomic.AtomicReference

/**
 * 在默认渲染器工厂基础上，把「旁路取音」处理器挂到 AudioSink 的处理器链上。
 *
 * 每个竞速候选 player 各有一个 ownerRef；只有成为主播放器的那个，
 * PcmTapBus 才会接收它的 PCM（否则直连 + 代理两路会重复喂音）。
 */
@OptIn(UnstableApi::class)
class AsrRenderersFactory(
    context: Context,
    private val ownerRef: AtomicReference<Any?>
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink {
        return DefaultAudioSink.Builder(context)
            .setAudioProcessors(arrayOf(PcmTapBus.createProcessor(ownerRef)))
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .build()
    }
}
