package com.qwzx6.camaraabierta

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Suma los márgenes de las barras del sistema y del recorte de pantalla al padding actual.
 *
 * Con targetSdk 35 la app se dibuja detrás de las barras; esto evita que la interfaz quede tapada.
 */
fun View.applySystemBarInsets(
    top: Boolean = true,
    bottom: Boolean = true,
    left: Boolean = true,
    right: Boolean = true
) {
    val baseLeft = paddingLeft
    val baseTop = paddingTop
    val baseRight = paddingRight
    val baseBottom = paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        view.setPadding(
            baseLeft + if (left) bars.left else 0,
            baseTop + if (top) bars.top else 0,
            baseRight + if (right) bars.right else 0,
            baseBottom + if (bottom) bars.bottom else 0
        )
        insets
    }
    ViewCompat.requestApplyInsets(this)
}
