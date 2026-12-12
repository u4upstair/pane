package dev.pane.receiver

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.max

/**
 * Pinch to zoom, drag to pan, double-tap to jump between 1x and 2.5x, single tap for [onTap].
 *
 * Install it as the touch listener of the container. It moves the [views] (the SurfaceView and the
 * freeze-frame) with scaleX/scaleY/translationX/translationY, always together. The views are laid
 * out centred in the container, so their pivot is the container centre.
 *
 * Zooming around a focal point f (container coordinates), c = container centre, t = translation:
 *     t' = (f - c) - (f - c - t) * (s' / s)
 * The translation is clamped so the picture never leaves the screen:
 *     |t| <= max(0, (contentSize * scale - containerSize) / 2)   per axis
 */
class ZoomController(
    context: Context,
    private val container: View,
    private val views: List<View>,
    private val onTap: () -> Unit,
    private val onZoomChanged: (Float) -> Unit,
) : View.OnTouchListener {

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 6f
        const val DOUBLE_TAP_SCALE = 2.5f
        private const val ANIMATION_MS = 220L
    }

    /** Gestures are ignored (and not consumed) while this is false, for example on the home screen. */
    var enabled = false

    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private var contentW = 0f
    private var contentH = 0f
    private var animator: ValueAnimator? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomTo(scale * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    ).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (scale <= MIN_SCALE) return false
                tx -= distanceX
                ty -= distanceY
                applyTransform()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                animateTo(if (scale > 1.05f) MIN_SCALE else DOUBLE_TAP_SCALE, e.x, e.y)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap()
                return true
            }
        }
    )

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, e: MotionEvent): Boolean {
        if (!enabled) return false
        if (e.actionMasked == MotionEvent.ACTION_DOWN) animator?.cancel()
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }

    /** Size of the picture views before scaling. Call whenever they are re-laid out. */
    fun setContentSize(w: Int, h: Int) {
        contentW = w.toFloat()
        contentH = h.toFloat()
        applyTransform()
    }

    /** Back to 1x, centred. */
    fun reset() {
        animator?.cancel()
        scale = 1f
        tx = 0f
        ty = 0f
        applyTransform()
    }

    /** Re-apply the transform (after the container changed size, or a view was re-shown). */
    fun refresh() = applyTransform()

    private fun zoomTo(newScale: Float, fx: Float, fy: Float) {
        val s2 = newScale.coerceIn(MIN_SCALE, MAX_SCALE)
        if (s2 == scale) return
        val k = s2 / scale
        val cx = container.width / 2f
        val cy = container.height / 2f
        tx = (fx - cx) - (fx - cx - tx) * k
        ty = (fy - cy) - (fy - cy - ty) * k
        scale = s2
        applyTransform()
        onZoomChanged(scale)
    }

    private fun animateTo(target: Float, fx: Float, fy: Float) {
        animator?.cancel()
        val s0 = scale
        val x0 = tx
        val y0 = ty
        val k = target / s0
        val cx = container.width / 2f
        val cy = container.height / 2f
        val maxX = maxTranslationX(target)
        val maxY = maxTranslationY(target)
        val x1 = ((fx - cx) - (fx - cx - x0) * k).coerceIn(-maxX, maxX)
        val y1 = ((fy - cy) - (fy - cy - y0) * k).coerceIn(-maxY, maxY)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ANIMATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                scale = s0 + (target - s0) * f
                tx = x0 + (x1 - x0) * f
                ty = y0 + (y1 - y0) * f
                applyTransform()
                onZoomChanged(scale)
            }
            start()
        }
    }

    private fun maxTranslationX(s: Float) = max(0f, (contentW * s - container.width) / 2f)
    private fun maxTranslationY(s: Float) = max(0f, (contentH * s - container.height) / 2f)

    private fun applyTransform() {
        val mx = maxTranslationX(scale)
        val my = maxTranslationY(scale)
        tx = tx.coerceIn(-mx, mx)
        ty = ty.coerceIn(-my, my)
        for (v in views) {
            v.scaleX = scale
            v.scaleY = scale
            v.translationX = tx
            v.translationY = ty
        }
    }
}
