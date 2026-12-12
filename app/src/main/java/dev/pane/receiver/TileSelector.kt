package dev.pane.receiver

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A row of big rounded tiles where exactly one is selected (the "modes" look): a white tile with a
 * label and a small caption, the selected one filled with the brand colour. Selecting animates the
 * colour change and gives the tile a little bounce; pressing squeezes it.
 *
 * [setOptions] once, [select] to show a state (animated only if it actually changes, no callback),
 * [onSelectionChanged] for taps.
 */
class TileSelector @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private class Tile(
        val view: LinearLayout,
        val label: TextView,
        val caption: TextView,
        val bg: GradientDrawable,
    ) {
        var progress = 0f // 0 = idle, 1 = selected (where it is drawn now)
        var target = 0f   // where it is heading
        var animator: ValueAnimator? = null
    }

    private val tiles = ArrayList<Tile>()
    private val argb = ArgbEvaluator()
    private val density = resources.displayMetrics.density

    private val surface = context.getColor(R.color.home_surface)
    private val brand = context.getColor(R.color.brand)
    private val ink = context.getColor(R.color.ink)
    private val inkMuted = context.getColor(R.color.ink_muted)
    private val onBrand = context.getColor(R.color.on_brand)
    private val onBrandSoft = context.getColor(R.color.on_brand_soft)

    var selectedIndex = -1
        private set

    /** Called when the person taps a tile (not when [select] is called from code). */
    var onSelectionChanged: ((Int) -> Unit)? = null

    init {
        orientation = HORIZONTAL
        clipChildren = false
    }

    /** Each option is a label and a short caption. */
    fun setOptions(options: List<Pair<String, String>>) {
        removeAllViews()
        tiles.forEach { it.animator?.cancel() }
        tiles.clear()
        val height = resources.getDimensionPixelSize(R.dimen.tile_height)
        val labelPx = resources.getDimension(R.dimen.text_tile_label)
        val captionPx = resources.getDimension(R.dimen.text_tile_caption)
        options.forEachIndexed { index, (label, caption) ->
            val bg = GradientDrawable().apply {
                cornerRadius = 18f * density
                setColor(surface)
            }
            val labelView = TextView(context).apply {
                text = label
                maxLines = 1
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_PX, labelPx)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(ink)
            }
            val captionView = TextView(context).apply {
                text = caption
                maxLines = 1
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_PX, captionPx)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(inkMuted)
            }
            val tileView = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                background = bg
                isClickable = true
                isFocusable = true
                setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
                addView(labelView)
                addView(captionView)
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN ->
                            v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            v.animate().scaleX(1f).scaleY(1f).setDuration(180)
                                .setInterpolator(OvershootInterpolator(2.5f)).start()
                    }
                    false
                }
                setOnClickListener {
                    if (selectedIndex != index) {
                        select(index)
                        onSelectionChanged?.invoke(index)
                    }
                }
            }
            val lp = LayoutParams(0, height, 1f)
            if (index > 0) lp.marginStart = (8 * density).toInt()
            addView(tileView, lp)
            tiles.add(Tile(tileView, labelView, captionView, bg))
        }
        val keep = selectedIndex
        selectedIndex = -1
        select(keep, animate = false)
    }

    /** Shows [index] as selected without notifying the listener. */
    fun select(index: Int, animate: Boolean = true) {
        val changed = index != selectedIndex
        selectedIndex = index
        val motion = animate && ValueAnimator.areAnimatorsEnabled() && isShown
        tiles.forEachIndexed { i, tile ->
            val target = if (i == index) 1f else 0f
            if (tile.target == target && tile.progress == target) return@forEachIndexed
            if (tile.target == target && tile.animator != null) return@forEachIndexed // already on its way
            tile.animator?.cancel()
            tile.target = target
            if (!motion) {
                tile.animator = null
                paint(tile, target)
                return@forEachIndexed
            }
            val from = tile.progress
            tile.animator = ValueAnimator.ofFloat(from, target).apply {
                duration = 240
                addUpdateListener { paint(tile, it.animatedValue as Float) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (tile.animator === animation) tile.animator = null
                    }
                })
                start()
            }
            if (changed && i == index) {
                tile.view.scaleX = 0.92f
                tile.view.scaleY = 0.92f
                tile.view.animate().scaleX(1f).scaleY(1f).setDuration(320)
                    .setInterpolator(OvershootInterpolator(3f)).start()
            }
        }
    }

    private fun paint(tile: Tile, p: Float) {
        tile.progress = p
        tile.bg.setColor(argb.evaluate(p, surface, brand) as Int)
        tile.label.setTextColor(argb.evaluate(p, ink, onBrand) as Int)
        tile.caption.setTextColor(argb.evaluate(p, inkMuted, onBrandSoft) as Int)
    }
}
