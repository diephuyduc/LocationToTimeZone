package com.tzlookup.sample

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

class WorldMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val mapBitmap: Bitmap = BitmapFactory.decodeResource(
        resources,
        R.drawable.world_tz_map,
        BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
    )
    private val destRect = Rect()

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 26, 115, 232)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(26, 115, 232) // Blue dot
        style = Paint.Style.FILL
    }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(180, 195, 215)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    private var currentLat: Double? = null
    private var currentLon: Double? = null

    var onMapTapped: ((lat: Double, lon: Double) -> Unit)? = null

    fun setLocation(lat: Double, lon: Double) {
        currentLat = lat.coerceIn(-90.0, 90.0)
        currentLon = normalizeLon(lon)
        invalidate()
    }

    fun clearLocation() {
        currentLat = null
        currentLon = null
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (width / 2f).toInt().coerceAtLeast(1)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        destRect.set(0, 0, width, height)
        canvas.drawBitmap(mapBitmap, null, destRect, null)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), framePaint)

        val lat = currentLat ?: return
        val lon = currentLon ?: return

        val px = ((lon + 180.0) / 360.0 * width).toFloat()
        val py = ((90.0 - lat) / 180.0 * height).toFloat()

        val density = resources.displayMetrics.density
        canvas.drawCircle(px, py, 10f * density, haloPaint)
        canvas.drawCircle(px, py, 5.5f * density, borderPaint)
        canvas.drawCircle(px, py, 4f * density, dotPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && width > 0 && height > 0) {
            val lon = (event.x / width) * 360.0 - 180.0
            val lat = 90.0 - (event.y / height) * 180.0
            onMapTapped?.invoke(
                (lat.coerceIn(-90.0, 90.0) * 10000.0).toInt() / 10000.0,
                (lon.coerceIn(-180.0, 180.0) * 10000.0).toInt() / 10000.0
            )
            performClick()
            return true
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun normalizeLon(lon: Double): Double {
        var x = (lon + 180.0) % 360.0
        if (x < 0) x += 360.0
        return x - 180.0
    }
}
