package com.qwzx6.nitid

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import java.util.Locale

/**
 * Decide cuántos fotogramas tiene la ráfaga y a qué resolución se procesa según la memoria.
 * Si hay poca memoria libre se recorta la ráfaga o la resolución en vez de arriesgarse a un cierre.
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

    /**
     * Lado mayor máximo de la imagen mejorada. La original siempre se guarda a resolución completa.
     *
     * El procesado en Rust reduce la resolución de trabajo con escalado DCT (1, 1/2, 1/4 u 1/8)
     * y, si aun así hace falta memoria, [PhotoEnhancer] reintenta con menos resolución o menos
     * fotogramas. En teléfonos de 2 GB se procesa a unos 3 MP; en equipos con más memoria,
     * hasta unos 5 MP (lado mayor 2560), que es también el límite de la IA local.
     */
    fun processingMaxDimension(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 2048
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val totalGb = info.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val freeMb = info.availMem / (1024L * 1024L)

        var maxDim = when {
            totalGb <= 2.3 -> 2048
            totalGb <= 3.3 -> 2560
            else -> 2560
        }
        if (am.isLowRamDevice && maxDim > 2048) maxDim = 2048
        if (freeMb < 500L) maxDim = minOf(maxDim, 1600)
        if (freeMb < 250L) maxDim = minOf(maxDim, 1024)

        Log.i(
            LOG_TAG,
            String.format(
                Locale.US,
                "procesado: total=%.1fGB libres=%dMB maxDim=%d",
                totalGb, freeMb, maxDim
            )
        )
        return maxDim
    }
}
