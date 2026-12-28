package com.qwzx6.nitid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * Imagen con zoom táctil para ver las fotos:
 *
 * - Pellizcar con dos dedos para acercar o alejar (hasta [MAX_ZOOM] respecto a la vista completa).
 * - Arrastrar con un dedo para mover la zona ampliada.
 * - Tocar dos veces para acercar alrededor del punto tocado o volver a la vista completa.
 *
 * La imagen siempre aparece primero entera y centrada, sin deformarse. Para la comparación
 * antes/después se reutiliza la misma vista y [setImageBitmapKeepingView] cambia la imagen
 * conservando exactamente el zoom y el punto de la foto que se está mirando.
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val drawMatrix = Matrix()
    private var baseScale = 0f
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (detector.scaleFactor <= 0f) return false
                zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                // Con dos dedos en pantalla manda el pellizco, no el arrastre.
                if (scaleDetector.isInProgress || e2.pointerCount > 1 || zoom <= 1f) return false
                offsetX -= distanceX
                offsetY -= distanceY
                clampAndApply()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (zoom > 1.01f) {
                    zoomTo(1f, e.x, e.y)
                } else {
                    zoomTo(DOUBLE_TAP_ZOOM, e.x, e.y)
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
        imageMatrix = drawMatrix
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        resetZoom()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetZoom()
    }

    /**
     * Cambia la imagen mostrada (por ejemplo, de la original a la mejorada) sin mover el zoom
     * ni el encuadre: se conserva el mismo punto de la foto en el centro de la vista y el mismo
     * factor de ampliación, aunque los dos mapas de bits tengan distinto tamaño en píxeles.
     */
    fun setImageBitmapKeepingView(bitmap: Bitmap) {
        val next = BitmapDrawable(resources, bitmap)
        val current = drawable
        if (current == null || baseScale <= 0f || width == 0 || height == 0 ||
            current.intrinsicWidth <= 0 || current.intrinsicHeight <= 0
        ) {
            super.setImageDrawable(next)
            resetZoom()
            return
        }

        val scale = baseScale * zoom
        // Punto de la imagen (entre 0 y 1) que está en el centro de la vista.
        val u = ((width / 2f - offsetX) / (current.intrinsicWidth * scale)).coerceIn(0f, 1f)
        val v = ((height / 2f - offsetY) / (current.intrinsicHeight * scale)).coerceIn(0f, 1f)

        super.setImageDrawable(next)
        baseScale = minOf(
            width.toFloat() / next.intrinsicWidth,
            height.toFloat() / next.intrinsicHeight
        )
        val newScale = baseScale * zoom
        offsetX = width / 2f - u * next.intrinsicWidth * newScale
        offsetY = height / 2f - v * next.intrinsicHeight * newScale
        clampAndApply()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** Vuelve a la vista completa: imagen entera, centrada y sin zoom. */
    fun resetZoom() {
        drawMatrix.reset()
        baseScale = 0f
        zoom = 1f
        val d = drawable
        if (d == null || width == 0 || height == 0 ||
            d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0
        ) {
            imageMatrix = drawMatrix
            return
        }
        baseScale = minOf(
            width.toFloat() / d.intrinsicWidth,
            height.toFloat() / d.intrinsicHeight
        )
        offsetX = (width - d.intrinsicWidth * baseScale) / 2f
        offsetY = (height - d.intrinsicHeight * baseScale) / 2f
        clampAndApply()
    }

    /** Cambia el zoom manteniendo quieto el punto de la imagen que está bajo [focusX], [focusY]. */
    private fun zoomTo(target: Float, focusX: Float, focusY: Float) {
        if (drawable == null || baseScale <= 0f) return
        val newZoom = target.coerceIn(1f, MAX_ZOOM)
        val oldScale = baseScale * zoom
        val imageX = (focusX - offsetX) / oldScale
        val imageY = (focusY - offsetY) / oldScale
        zoom = newZoom
        val newScale = baseScale * zoom
        offsetX = focusX - imageX * newScale
        offsetY = focusY - imageY * newScale
        clampAndApply()
    }

    /**
     * En el eje que cabe entero la imagen queda centrada; en el que no cabe, se limita el
     * desplazamiento para que nunca se vean huecos en los bordes.
     */
    private fun clampAndApply() {
        val d = drawable
        if (d == null || baseScale <= 0f) {
            drawMatrix.reset()
            imageMatrix = drawMatrix
            return
        }
        val scale = baseScale * zoom
        val scaledW = d.intrinsicWidth * scale
        val scaledH = d.intrinsicHeight * scale
        offsetX = if (scaledW <= width) {
            (width - scaledW) / 2f
        } else {
            offsetX.coerceIn(width - scaledW, 0f)
        }
        offsetY = if (scaledH <= height) {
            (height - scaledH) / 2f
        } else {
            offsetY.coerceIn(height - scaledH, 0f)
        }
        drawMatrix.setScale(scale, scale)
        drawMatrix.postTranslate(offsetX, offsetY)
        imageMatrix = drawMatrix
    }

    companion object {
        const val MAX_ZOOM = 6f
        const val DOUBLE_TAP_ZOOM = 2.5f
    }
}
