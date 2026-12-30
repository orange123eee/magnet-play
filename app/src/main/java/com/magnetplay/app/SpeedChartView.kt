package com.magnetplay.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/** Compact Canvas speed sparkline with cyan glow stroke and vertical gradient fill. */
class SpeedChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var samples: List<Long> = emptyList()
    private val linePath = Path()
    private val fillPath = Path()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1F2B42")
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    fun setSamples(values: List<Long>) {
        samples = values
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val padY = dp(2f)
        val usableH = h - padY * 2f
        canvas.drawLine(0f, h - padY, w, h - padY, baselinePaint)

        if (samples.size < 2) return
        val maxVal = (samples.maxOrNull() ?: 0L).coerceAtLeast(1024L).toFloat()

        linePath.reset()
        fillPath.reset()

        val stepX = w / (samples.size - 1).coerceAtLeast(1)
        samples.forEachIndexed { idx, v ->
            val x = idx * stepX
            val ratio = (v.toFloat() / maxVal).coerceIn(0f, 1f)
            val y = h - padY - ratio * usableH
            if (idx == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h - padY)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo((samples.size - 1) * stepX, h - padY)
        fillPath.close()

        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.parseColor("#5538BDF8"),
            Color.parseColor("#0038BDF8"),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, strokePaint)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
