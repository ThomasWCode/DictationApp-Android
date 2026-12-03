package com.thomaswcode.dictationapp.platform.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * The shorten button (→|), shown directly under the hands-free pill's check mark while dictating: it finishes like the
 * check mark, with the cleanup shortening the text. Its own small overlay window, so the space beside it stays free for
 * the app underneath.
 */
class ShortenButtonView(context: Context) : View(context) {
    /** The pill's height (the bubble's diameter): the button is as big as the pill's check mark circle. */
    var diameter: Float = 0f
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    val size: Float get() = diameter * INNER_FRACTION
    val pad: Float get() = diameter * PAD_FRACTION

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = (size + 2 * pad).toInt()
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        if (diameter <= 0f) return
        val c = pad + size / 2
        fill.color = BubbleView.DARK
        fill.setShadowLayer(size * 0.11f, 0f, size * 0.04f, SHADOW)
        canvas.drawCircle(c, c, size / 2, fill)
        fill.clearShadowLayer()
        // An arrow into a bar: finish, shortened.
        val s = size * 0.46f
        val h = s / 2
        val barX = c + h * 0.75f
        stroke.color = BubbleView.WHITE
        stroke.strokeWidth = s * 0.18f
        canvas.drawLine(c - h, c, barX - s * 0.2f, c, stroke)
        path.reset()
        path.moveTo(barX - s * 0.45f, c - s * 0.3f)
        path.lineTo(barX - s * 0.12f, c)
        path.lineTo(barX - s * 0.45f, c + s * 0.3f)
        canvas.drawPath(path, stroke)
        canvas.drawLine(barX, c - h, barX, c + h, stroke)
    }

    companion object {
        /** As big as the pill's check mark circle (BubbleView draws it at 0.78 of the diameter). */
        const val INNER_FRACTION = 0.78f

        /** Room for the shadow round the button. */
        const val PAD_FRACTION = 0.12f

        /** The gap between the pill and the button. */
        const val GAP_FRACTION = 0.1f
        private const val SHADOW = 0x55000000
    }
}
