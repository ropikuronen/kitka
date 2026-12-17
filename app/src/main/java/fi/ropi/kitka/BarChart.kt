package fi.ropi.kitka

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Plain vertical bar chart drawn on a Canvas.
 * Values on top of bars, two-line labels under them, optional dashed average line.
 */
class BarChart(ctx: Context) : View(ctx) {

    var values: List<Float> = emptyList()
    var labelsTop: List<String> = emptyList()
    var labelsBottom: List<String> = emptyList()
    var highlight: Int = -1
    var average: Float? = null
    var averageLabel: String = ""
    var fixedMax: Float? = null
    var valueText: (Float) -> String = { Math.round(it).toString() }
    /** Bars with this value are drawn as "no data" (a small dash, no number). */
    var missing: Set<Int> = emptySet()
    /** Off for many bars: only the highlighted bar gets a number. */
    var showValues: Boolean = true
    /** Full label for the selected bar, shown at the top when tapped. */
    var detailLabels: List<String> = emptyList()

    private var selected: Int = -1
    private var downX = 0f
    private var downY = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (values.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                selectAt(e.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // Horizontal scrub selects bars; vertical movement scrolls the page.
                if (abs(e.x - downX) > abs(e.y - downY)) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    selectAt(e.x)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun selectAt(x: Float) {
        val slot = width.toFloat() / values.size
        val i = (x / slot).toInt().coerceIn(0, values.size - 1)
        if (i != selected) {
            selected = i
            invalidate()
        }
    }

    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, context.dp(190))
    }

    override fun onDraw(c: Canvas) {
        if (values.isEmpty()) return
        val ctx = context
        val top = ctx.dpf(22f)
        val bottomPad = ctx.dpf(38f)
        val chartH = height - top - bottomPad
        val baseY = top + chartH
        val n = values.size
        val slot = width.toFloat() / n
        val barW = slot * 0.46f
        val max = (fixedMax ?: maxOf(values.maxOrNull() ?: 0f, average ?: 0f)).coerceAtLeast(1f)

        // baseline
        line.color = Pal.LINE
        line.strokeWidth = ctx.dpf(1f)
        line.pathEffect = null
        c.drawLine(0f, baseY, width.toFloat(), baseY, line)

        for (i in 0 until n) {
            val cx = slot * i + slot / 2
            val isHi = i == highlight || i == selected
            if (i in missing) {
                bar.color = Pal.LINE
                c.drawRect(cx - barW / 2, baseY - ctx.dpf(2f), cx + barW / 2, baseY, bar)
            } else {
                val v = values[i]
                val h = (v / max) * chartH
                bar.color = if (isHi) Pal.INK else Pal.DIM
                c.drawRoundRect(cx - barW / 2, baseY - h, cx + barW / 2, baseY, ctx.dpf(3f), ctx.dpf(3f), bar)
                if (showValues || isHi) {
                    text.color = if (isHi) Pal.INK else Pal.MUTED
                    text.textSize = ctx.dpf(11f)
                    text.typeface = Fonts.MED
                    val label = valueText(v)
                    val half = text.measureText(label) / 2
                    c.drawText(label, cx.coerceIn(half, width - half), baseY - h - ctx.dpf(6f), text)
                }
            }
            text.color = if (isHi) Pal.INK else Pal.MUTED
            text.textSize = ctx.dpf(12f)
            text.typeface = Fonts.MED
            labelsTop.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let {
                val half = text.measureText(it) / 2
                c.drawText(it, cx.coerceIn(half, width - half), baseY + ctx.dpf(16f), text)
            }
            text.typeface = Fonts.REG
            text.textSize = ctx.dpf(11f)
            labelsBottom.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let {
                val half = text.measureText(it) / 2
                c.drawText(it, cx.coerceIn(half, width - half), baseY + ctx.dpf(31f), text)
            }
        }

        if (selected in values.indices) {
            val label = detailLabels.getOrNull(selected)?.takeIf { it.isNotEmpty() }
                ?: listOfNotNull(labelsTop.getOrNull(selected), labelsBottom.getOrNull(selected))
                    .filter { it.isNotEmpty() }.joinToString(" ")
            val detail = if (selected in missing) "$label · no data" else "$label · ${valueText(values[selected])}"
            text.color = Pal.INK
            text.textSize = ctx.dpf(13f)
            text.typeface = Fonts.MED
            text.textAlign = Paint.Align.LEFT
            c.drawText(detail, 0f, ctx.dpf(14f), text)
            text.textAlign = Paint.Align.CENTER
        }

        val avg = average
        if (avg != null && avg > 0f) {
            val y = baseY - (avg / max) * chartH
            line.color = Pal.MUTED
            line.strokeWidth = ctx.dpf(1.5f)
            line.pathEffect = DashPathEffect(floatArrayOf(ctx.dpf(6f), ctx.dpf(5f)), 0f)
            c.drawLine(0f, y, width.toFloat(), y, line)
            if (averageLabel.isNotEmpty()) {
                text.color = Pal.MUTED
                text.textSize = ctx.dpf(11f)
                text.typeface = Fonts.MED
                // Left side: the highlighted (today) value sits on the right and
                // the two labels collide whenever today is near the average.
                text.textAlign = Paint.Align.LEFT
                c.drawText(averageLabel, 0f, (y - ctx.dpf(5f)).coerceAtLeast(ctx.dpf(11f)), text)
                text.textAlign = Paint.Align.CENTER
            }
        }
    }
}
