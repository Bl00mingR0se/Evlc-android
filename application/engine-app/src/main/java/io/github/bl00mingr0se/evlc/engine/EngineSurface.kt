package io.github.bl00mingr0se.evlc.engine

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Surface

object EngineSurface {
    private val lock = Any()

    @Volatile
    private var surface: Surface? = null

    @Volatile
    var width: Int = 0
        private set

    @Volatile
    var height: Int = 0
        private set

    @Volatile
    private var touchListener: ((action: Int, x: Float, y: Float) -> Unit)? = null

    fun attach(newSurface: Surface?, w: Int, h: Int) {
        synchronized(lock) {
            surface?.release()
            surface = if (newSurface != null && newSurface.isValid) newSurface else null
            width = w.coerceAtLeast(0)
            height = h.coerceAtLeast(0)
        }
    }

    fun clear() {
        synchronized(lock) {
            touchListener = null
            surface?.release()
            surface = null
            width = 0
            height = 0
        }
    }
    fun drawFrame(drawer: (Canvas, Int, Int) -> Unit): Boolean {
        synchronized(lock) {
            val s = surface ?: return false
            if (!s.isValid) return false
            val canvas = try {
                s.lockCanvas(null)
            } catch (e: Exception) {
                return false
            } ?: return false
            return try {
                canvas.clipRect(0, 0, canvas.width, canvas.height)
                drawer(canvas, canvas.width, canvas.height)
                true
            } finally {
                try {
                    s.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun drawBanner(text: String, bgColor: Int = Color.BLACK, textColor: Int = Color.WHITE): Boolean =
        drawFrame { canvas, w, h ->
            canvas.drawColor(bgColor)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = textColor
                textSize = (h * 0.08f).coerceIn(24f, 64f)
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(text, w / 2f, h / 2f, paint)
        }

    fun setTouchListener(listener: ((action: Int, x: Float, y: Float) -> Unit)?) {
        touchListener = listener
    }

    fun dispatchTouch(action: Int, x: Float, y: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        touchListener?.invoke(action, x.coerceIn(0f, w), y.coerceIn(0f, h))
    }
}
