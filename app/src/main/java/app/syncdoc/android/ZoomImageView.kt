package app.syncdoc.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView

/** An ImageView that fits its picture and supports pinch, double-tap zoom and panning. */
class ZoomImageView(ctx: Context) : ImageView(ctx) {
    private val m = Matrix()
    private var fitScale = 1f
    private var scale = 1f // relative to fit
    var onTap: () -> Unit = {}

    val isZoomed get() = scale > 1.01f

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    private fun fit() {
        val d = drawable ?: return
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (dw <= 0 || dh <= 0 || width == 0 || height == 0) return
        fitScale = minOf(width / dw, height / dh)
        scale = 1f
        m.reset()
        m.postScale(fitScale, fitScale)
        m.postTranslate((width - dw * fitScale) / 2, (height - dh * fitScale) / 2)
        imageMatrix = m
    }

    private fun bounds(): RectF {
        val d = drawable ?: return RectF()
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        m.mapRect(r)
        return r
    }

    /** Keeps the picture centred when smaller than the view, and its edges on screen otherwise. */
    private fun clamp() {
        val r = bounds()
        val dx = when {
            r.width() <= width -> width / 2f - r.centerX()
            r.left > 0 -> -r.left
            r.right < width -> width - r.right
            else -> 0f
        }
        val dy = when {
            r.height() <= height -> height / 2f - r.centerY()
            r.top > 0 -> -r.top
            r.bottom < height -> height - r.bottom
            else -> 0f
        }
        m.postTranslate(dx, dy)
        imageMatrix = m
    }

    private fun zoomBy(factor: Float, fx: Float, fy: Float) {
        val target = (scale * factor).coerceIn(1f, MAX)
        val f = target / scale
        scale = target
        m.postScale(f, f, fx, fy)
        clamp()
    }

    private fun animateZoom(to: Float, fx: Float, fy: Float) {
        val from = scale
        ValueAnimator.ofFloat(from, to).apply {
            duration = 200
            addUpdateListener { zoomBy(it.animatedValue as Float / scale, fx, fy) }
            start()
        }
    }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            animateZoom(if (isZoomed) 1f else 2.5f, e.x, e.y)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!isZoomed) return false
            m.postTranslate(-dx, -dy)
            clamp()
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        // while zoomed, panning belongs to the picture, not to the swipe between pictures
        parent?.requestDisallowInterceptTouchEvent(isZoomed || e.pointerCount > 1)
        return true
    }

    companion object {
        private const val MAX = 6f
    }
}
