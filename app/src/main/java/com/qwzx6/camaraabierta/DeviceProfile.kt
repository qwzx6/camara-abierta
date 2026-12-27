package com.qwzx6.camaraabierta

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import java.util.Locale

/**
 * Decide cuántos fotogramas tiene la ráfaga según la memoria del teléfono.
 * Si hay poca memoria libre se recorta la ráfaga en vez de arriesgarse a un cierre.
 */
object DeviceProfile {

    fun burstFrames(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 3
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)

        val totalGb = info.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val byTotal = when {
            totalGb <= 2.3 -> 3
            totalGb <= 3.3 -> 4
            totalGb <= 4.3 -> 5
            else -> 6
        }
        val adjustedForLowRam = if (am.isLowRamDevice) minOf(byTotal, 4) else byTotal

        val freeMb = info.availMem / (1024L * 1024L)
        val frames = if (freeMb < 350L) maxOf(2, adjustedForLowRam - 1) else adjustedForLowRam

        Log.i(
            LOG_TAG,
            String.format(
                Locale.US,
                "dispositivo: total=%.1fGB libres=%dMB lowRam=%s memoryClass=%dMB rafaga=%d",
                totalGb, freeMb, am.isLowRamDevice, am.memoryClass, frames
            )
        )
        return frames
    }
}
