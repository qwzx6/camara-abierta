package com.qwzx6.camaraabierta

import android.content.Context

/**
 * Preferencias locales. Nada de esto sale del teléfono.
 */
class Prefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Si es true, la bienvenida se muestra al arrancar la app. */
    var showWelcomeOnStart: Boolean
        get() = sp.getBoolean(KEY_SHOW_WELCOME, true)
        set(value) {
            sp.edit().putBoolean(KEY_SHOW_WELCOME, value).apply()
        }

    fun saveLastResult(uri: String, previewPath: String, displayPath: String, frames: Int, totalMs: Long) {
        sp.edit()
            .putString(KEY_LAST_URI, uri)
            .putString(KEY_LAST_PREVIEW, previewPath)
            .putString(KEY_LAST_DISPLAY, displayPath)
            .putInt(KEY_LAST_FRAMES, frames)
            .putLong(KEY_LAST_MS, totalMs)
            .apply()
    }

    val lastUri: String? get() = sp.getString(KEY_LAST_URI, null)
    val lastPreviewPath: String? get() = sp.getString(KEY_LAST_PREVIEW, null)
    val lastDisplayPath: String? get() = sp.getString(KEY_LAST_DISPLAY, null)
    val lastFrames: Int get() = sp.getInt(KEY_LAST_FRAMES, 0)
    val lastTotalMs: Long get() = sp.getLong(KEY_LAST_MS, 0L)

    private companion object {
        const val NAME = "camara_abierta"
        const val KEY_SHOW_WELCOME = "show_welcome_on_start"
        const val KEY_LAST_URI = "last_uri"
        const val KEY_LAST_PREVIEW = "last_preview_path"
        const val KEY_LAST_DISPLAY = "last_display_path"
        const val KEY_LAST_FRAMES = "last_frames"
        const val KEY_LAST_MS = "last_total_ms"
    }
}
