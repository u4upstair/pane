package dev.pane.receiver

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A row of mutually exclusive options: a rounded track with the selected segment filled in the
 * light colour. Used on the home screen and in the streaming overlay.
 *
 * Call [setOptions] once, then [select] to show a state (no callback) and listen with
 * [onSelectionChanged] for taps.
 */
class SegmentedControl @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val segments = ArrayList<TextView>()

    var selectedIndex: Int = -1
        private set

    /** Called when the person taps a segment (not when [select] is called from code). */
    var onSelectionChanged: ((Int) -> Unit)? = null

    init {
        orientation = HORIZONTAL
        setBackgroundResource(R.drawable.bg_segment_track)
        val pad = (3 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
    }

    fun setOptions(labels: List<String>) {
        removeAllViews()
        segments.clear()
        val height = resources.getDimensionPixelSize(R.dimen.segment_height)
        val textPx = resources.getDimension(R.dimen.text_segment)
        val textColors = context.getColorStateList(R.color.segment_text)
        labels.forEachIndexed { index, label ->
            val tv = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(textColors)
                setBackgroundResource(R.drawable.bg_segment)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (selectedIndex != index) {
                        select(index)
                        onSelectionChanged?.invoke(index)
                    }
                }
            }
            addView(tv, LayoutParams(0, height, 1f))
            segments.add(tv)
        }
        select(selectedIndex)
    }

    /** Shows [index] as selected without notifying the listener. */
    fun select(index: Int) {
        selectedIndex = index
        segments.forEachIndexed { i, tv -> tv.isSelected = i == index }
    }
}
