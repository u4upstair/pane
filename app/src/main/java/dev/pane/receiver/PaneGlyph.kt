package dev.pane.receiver

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The four rounded squares of the Pane logo, alive:
 *  - off: they breathe slowly, like something asleep,
 *  - waiting for the Mac: a light travels clockwise around them,
 *  - connecting: the same light, three times as fast.
 * Switching state (or tapping it) makes the whole thing pop. Stays still when system animations are off.
 */
class PaneGlyph @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()

    private var mode = ReceiverState.Phase.OFF
    private var cycle = 0f        // position inside the loop, in cycles
    private var speed = 0.25f     // cycles per second
    private var lastFrame = 0L
    private var popStart = 0L

    init {
        isClickable = true
        setOnClickListener { pop() }
    }

    fun setPhase(phase: ReceiverState.Phase) {
        if (phase == mode) return
        mode = phase
        speed = when (phase) {
            ReceiverState.Phase.OFF -> 0.25f
            ReceiverState.Phase.READY -> 0.4f
            else -> 1.2f
        }
        pop()
    }

    fun pop() {
        popStart = System.nanoTime()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime()
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(0.05f)
        lastFrame = now
        val animated = ValueAnimator.areAnimatorsEnabled()
        if (animated) cycle = (cycle + speed * dt) % 1f

        val popT = ((now - popStart) / 1e9f / 0.45f).coerceIn(0f, 1f)
        val popping = animated && popStart != 0L && popT < 1f
        val scale = if (popping) 1f + 0.12f * sin(PI * popT).toFloat() else 1f

        val size = min(width, height).toFloat()
        val gap = size * 0.1f
        val s = (size - gap) / 2f
        val r = s * 0.3f
        val ox = (width - size) / 2f
        val oy = (height - size) / 2f

        // Clockwise order: top-left, top-right, bottom-right, bottom-left.
        val col = intArrayOf(0, 1, 1, 0)
        val row = intArrayOf(0, 0, 1, 1)

        canvas.save()
        canvas.scale(scale, scale, width / 2f, height / 2f)
        for (k in 0 until 4) {
            val alpha = if (!animated) {
                if (k == 1) 1f else 0.4f // still image: the logo, with its one bright square
            } else if (mode == ReceiverState.Phase.OFF) {
                0.3f + 0.15f * (1f + sin(2.0 * PI * (cycle + k * 0.12)).toFloat())
            } else {
                val head = cycle * 4f
                val d = ((head - k) % 4f + 4f) % 4f
                val b = max(0f, 1f - d / 2.2f)
                0.3f + 0.7f * b * b
            }
            paint.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
            val left = ox + col[k] * (s + gap)
            val top = oy + row[k] * (s + gap)
            rect.set(left, top, left + s, top + s)
            canvas.drawRoundRect(rect, r, r, paint)
        }
        canvas.restore()
        if (animated) postInvalidateOnAnimation()
    }
}
