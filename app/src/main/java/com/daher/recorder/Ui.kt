package com.daher.recorder

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/** Colors measured from the reference design. */
object Palette {
    val PAGE = Color.parseColor("#080C0F")
    val CARD = Color.parseColor("#15181F")
    val CARD_BORDER = Color.parseColor("#23272D")
    val TILE = Color.parseColor("#1F2229")
    val TILE_BORDER = Color.parseColor("#2E3138")
    val SELECTED = Color.parseColor("#341B1F")
    val SELECTED_BORDER = Color.parseColor("#E5484A")
    val RED = Color.parseColor("#E53935")
    val PILL = Color.parseColor("#292C31")
    val SWITCH_OFF = Color.parseColor("#464952")
    val SUMMARY = Color.parseColor("#271416")
    val SUMMARY_BORDER = Color.parseColor("#3A2024")
    val SUMMARY_VALUE = Color.parseColor("#FF5A52")
    val TITLE = Color.parseColor("#F1F2F5")
    val TILE_TEXT = Color.parseColor("#C6C9D0")
    val NOTE = Color.parseColor("#A9ACB5")
    val CAPTION = Color.parseColor("#8B8E96")
    val FOOTER = Color.parseColor("#6B6E78")
}

fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

fun Context.rounded(fill: Int, border: Int, radius: Float, borderWidth: Float = 1f) = GradientDrawable().apply {
    setColor(fill)
    setStroke(dp(borderWidth), border)
    cornerRadius = dp(radius).toFloat()
}

/** TEXT_DIRECTION_LOCALE would use the phone's language, which can differ from the language in the app. */
val Context.appTextDirection: Int
    get() = if (resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
        View.TEXT_DIRECTION_RTL
    } else {
        View.TEXT_DIRECTION_LTR
    }

/** Bold text that follows the direction of the app language, not of its first letter. */
fun Context.text(value: String, size: Float, color: Int) = TextView(this).apply {
    text = value
    textSize = size
    setTextColor(color)
    typeface = Typeface.DEFAULT_BOLD
    includeFontPadding = false
    textDirection = appTextDirection
    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
}

fun Context.card(fill: Int = Palette.CARD, border: Int = Palette.CARD_BORDER) =
    LinearLayout(this).apply { asCard(fill, border) }

fun LinearLayout.asCard(fill: Int = Palette.CARD, border: Int = Palette.CARD_BORDER) {
    orientation = LinearLayout.VERTICAL
    background = context.rounded(fill, border, 18f)
    val space = context.dp(18f)
    setPadding(space, space, space, space)
}

/** A rounded button. Its colors fade when it is selected. */
class Tile(context: Context, label: String) : TextView(context) {
    private val shape = context.rounded(Palette.TILE, Palette.TILE_BORDER, 11f)
    private var progress = 0f
    private var animator: ValueAnimator? = null

    init {
        text = label
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        textDirection = context.appTextDirection
        maxLines = 1
        background = shape
        isClickable = true
        isFocusable = true
        paint(0f)
    }

    override fun setSelected(selected: Boolean) {
        val changed = selected != isSelected
        super.setSelected(selected)
        if (!changed) return
        animator?.cancel()
        val target = if (selected) 1f else 0f
        if (!isAttachedToWindow) {
            paint(target)
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 150
            addUpdateListener { paint(it.animatedValue as Float) }
            start()
        }
    }

    private fun paint(value: Float) {
        progress = value
        fun mix(from: Int, to: Int) = COLORS.evaluate(value, from, to) as Int
        shape.setColor(mix(Palette.TILE, Palette.SELECTED))
        shape.setStroke(context.dp(1f + 0.5f * value), mix(Palette.TILE_BORDER, Palette.SELECTED_BORDER))
        setTextColor(mix(Palette.TILE_TEXT, Color.WHITE))
    }

    private companion object {
        val COLORS = ArgbEvaluator()
    }
}

/** A titled card with a two-column grid of tiles, one of which is selected. */
class OptionCard<T>(
    context: Context, title: String, private val values: List<T>, selected: T, name: (T) -> String,
    onSelected: (T) -> Unit
) : LinearLayout(context) {
    private val tiles = values.map { Tile(context, name(it)) }

    init {
        asCard()
        addView(context.text(title, 16.5f, Palette.TITLE), context.titleParams())
        tiles.forEachIndexed { index, tile ->
            tile.setOnClickListener {
                select(values[index])
                onSelected(values[index])
            }
        }
        context.addTileRows(this, tiles)
        select(selected)
    }

    fun select(value: T) = tiles.forEachIndexed { index, tile -> tile.isSelected = values[index] == value }
}

fun Context.titleParams() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
    bottomMargin = dp(15f)
}

fun Context.addTileRows(card: LinearLayout, tiles: List<View>) {
    tiles.chunked(2).forEachIndexed { index, pair ->
        val row = LinearLayout(this)
        // A single tile keeps its half of the row, on the side where reading starts.
        listOf(pair[0], pair.getOrNull(1) ?: View(this)).forEachIndexed { column, view ->
            row.addView(view, LinearLayout.LayoutParams(0, dp(47.5f), 1f).apply {
                if (column == 1) marginStart = dp(10f)
            })
        }
        card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (index > 0) topMargin = dp(9f)
        })
    }
}

/** A label and a switch. The whole row can be tapped. */
class ToggleRow(context: Context, label: String, private val onToggled: (Boolean) -> Unit) :
    LinearLayout(context) {

    private val track = SwitchView(context)

    var checked = false
        set(value) {
            if (field != value) track.moveTo(value, animate = isAttachedToWindow)
            field = value
        }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(51f)
        contentDescription = label
        isFocusable = true
        addView(context.text(label, 16f, Palette.TITLE), LayoutParams(0, WRAP_CONTENT, 1f))
        addView(track, LayoutParams(context.dp(49f), context.dp(28f)))
        setOnClickListener {
            checked = !checked
            onToggled(checked)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Switch::class.java.name
        info.isCheckable = true
        info.isChecked = checked
    }

    private class SwitchView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val colors = ArgbEvaluator()
        private var position = 0f
        private var animator: ValueAnimator? = null

        fun moveTo(on: Boolean, animate: Boolean) {
            animator?.cancel()
            val target = if (on) 1f else 0f
            if (!animate) {
                position = target
                invalidate()
                return
            }
            animator = ValueAnimator.ofFloat(position, target).apply {
                duration = 180
                addUpdateListener {
                    position = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            paint.color = colors.evaluate(position, Palette.SWITCH_OFF, Palette.RED) as Int
            canvas.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, paint)
            paint.color = Color.WHITE
            val travel = h / 2 + (w - h) * position
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) w - travel else travel
            canvas.drawCircle(x, h / 2, h / 2 - context.dp(3f), paint)
        }
    }
}
