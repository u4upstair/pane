package dev.pane.receiver

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * The hand-drawn looking squiggle under the headline. It is a travelling sine wave that tapers to
 * nothing at both ends. How lively it is follows the receiver state: nearly flat when off, a gentle
 * swell when waiting for the Mac, quick and tall while connecting.
 *
 * It redraws itself only while it is on screen (an invisible view is never drawn, so the loop stops
 * by itself) and holds still when the system's animations are turned off.
 */
class WaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3f * density
        color = Color.WHITE
    }
    private val path = Path()

    private var wavePhase = 0f
    private var amplitude = 0.12f      // 0..1 of the available height, eased towards the target
    private var targetAmplitude = 0.12f
    private var speed = 0.8f           // radians per second
    private var lastFrame = 0L

    fun setPhase(phase: ReceiverState.Phase) {
        when (phase) {
            ReceiverState.Phase.OFF -> { targetAmplitude = 0.12f; speed = 0.8f }
            ReceiverState.Phase.READY -> { targetAmplitude = 0.55f; speed = 3.0f }
            else -> { targetAmplitude = 0.95f; speed = 8.0f }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime()
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(0.05f)
        lastFrame = now
        val animated = ValueAnimator.areAnimatorsEnabled()
        if (animated) {
            wavePhase += speed * dt
            amplitude += (targetAmplitude - amplitude) * min(1f, dt * 5f)
        } else {
            amplitude = targetAmplitude
        }

        val pad = paint.strokeWidth
        val w = width - 2 * pad
        val cy = height / 2f
        val maxAmp = (height / 2f - pad) * amplitude
        if (w <= 0f) return
        val k = (2 * PI * 4.5 / w).toFloat()
        path.rewind()
        var x = 0f
        while (x <= w) {
            val envelope = sin(PI * x / w).toFloat()
            val y = cy + maxAmp * envelope * sin(k * x - wavePhase)
            if (x == 0f) path.moveTo(pad + x, y) else path.lineTo(pad + x, y)
            x += 3f * density
        }
        canvas.drawPath(path, paint)
        if (animated) postInvalidateOnAnimation()
    }
}
