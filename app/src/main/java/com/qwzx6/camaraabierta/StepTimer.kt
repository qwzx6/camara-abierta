package com.qwzx6.camaraabierta

import android.os.SystemClock
import android.util.Log

internal const val LOG_TAG = "CamaraAbierta"

/**
 * Medidor de tiempos por paso. Escribe una línea en logcat con el desglose en milisegundos.
 */
class StepTimer(private val name: String) {

    private val startNs = System.nanoTime()
    private var lastNs = startNs
    private val marks = ArrayList<Pair<String, Long>>()

    @Synchronized
    fun mark(step: String) {
        val now = System.nanoTime()
        marks.add(step to (now - lastNs) / 1_000_000L)
        lastNs = now
    }

    @Synchronized
    fun totalMs(): Long = (System.nanoTime() - startNs) / 1_000_000L

    fun log(extra: String = "") {
        val detail = synchronized(this) { marks.joinToString(", ") { "${it.first}=${it.second}ms" } }
        val suffix = if (extra.isEmpty()) "" else " $extra"
        Log.i(LOG_TAG, "tiempos[$name] $detail total=${totalMs()}ms$suffix")
    }
}
