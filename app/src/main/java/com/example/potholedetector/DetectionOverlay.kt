
package com.example.potholedetector

import android.content.Context
import android.util.AttributeSet
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

data class Detection(
    val box: RectF,
    val confidence: Float
)

class DetectionOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val boxPaint = Paint().apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 5f
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = Color.GREEN
        textSize = 38f
        isAntiAlias = true
    }

    private var detections = emptyList<Detection>()
    private var imageWidth = 416
    private var imageHeight = 416

    fun update(
        newDetections: List<Detection>,
        imageWidth: Int,
        imageHeight: Int
    ) {
        detections = newDetections
        this.imageWidth = imageWidth
        this.imageHeight = imageHeight
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (imageWidth <= 0 || imageHeight <= 0) return

        val scale = minOf(
            width.toFloat() / imageWidth,
            height.toFloat() / imageHeight
        )

        val offsetX = (width - imageWidth * scale) / 2f
        val offsetY = (height - imageHeight * scale) / 2f

        detections.forEach { detection ->

            val b = detection.box

            val rect = RectF(
                offsetX + b.left * scale,
                offsetY + b.top * scale,
                offsetX + b.right * scale,
                offsetY + b.bottom * scale
            )

            canvas.drawRect(rect, boxPaint)

            canvas.drawText(
                "Pothole ${(detection.confidence * 100).toInt()}%",
                rect.left,
                (rect.top - 10).coerceAtLeast(40f),
                textPaint
            )
        }
    }
}
