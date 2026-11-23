package com.example.composedtv.asr

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * 开机一次性探测设备能力，决定默认用 Zipformer 还是 Vosk。
 *
 * 不做 NNAPI 探测：sherpa-onnx 这里统一走 CPU 推理（provider=cpu），
 * MTK(MT9669) 的 NNAPI 在部分固件上反而会崩，CPU 多线程更稳。
 */
object AsrHardwareDetector {

    @Volatile
    private var cached: AsrDeviceProfile? = null

    fun detect(context: Context): AsrDeviceProfile {
        cached?.let { return it }
        val profile = AsrDeviceProfile(
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
            soc = listOf(Build.HARDWARE, Build.BOARD, Build.MODEL)
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" / "),
            totalMemoryMb = readTotalMemoryMb(context)
        )
        cached = profile
        return profile
    }

    private fun readTotalMemoryMb(context: Context): Long {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            if (info.totalMem > 0) info.totalMem / (1024L * 1024L) else 0L
        } catch (t: Throwable) {
            0L
        }
    }
}
