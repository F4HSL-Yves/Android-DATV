package fr.yvespetit.androiddatv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import kotlin.math.ceil
import kotlin.math.max

internal data class ScrollingBannerSettings(val enabled: Boolean = false, val text: String = "", val crossingDuration: Int = 10) {
    val singleLineText: String get() = text.take(300).trim().split(Regex("\\s+")).joinToString(" ")
}

internal fun bannerPosition(screenWidth: Float, textWidth: Float, seconds: Double, duration: Int): Float {
    val time = if(seconds.isFinite()) seconds.coerceAtLeast(0.0) else 0.0
    return screenWidth - ((time * screenWidth / duration.coerceIn(3,60)) % (screenWidth + textWidth)).toFloat()
}

/** Rasterize on a text change only; translate the same tiles into preview and TS. */
internal class ScrollingBannerRenderer(private val videoHeight: Int) {
    private data class Tile(val texture: Int, val offset: Int, val width: Int)
    private var settings: ScrollingBannerSettings? = null
    private val tiles = mutableListOf<Tile>()
    private var background = 0
    private var textWidth = 1
    private var height = 1

    fun draw(value: ScrollingBannerSettings, seconds: Double, left: Int, bottom: Int, width: Int, pictureHeight: Int,
             drawTexture: (Int) -> Unit) {
        if(settings?.copy(crossingDuration = value.crossingDuration) != value) rebuild(value)
        settings = value
        if(tiles.isEmpty()) return
        val scale = pictureHeight.toFloat() / videoHeight
        val bandHeight = ceil(height * scale).toInt().coerceAtLeast(1)
        val bandBottom = bottom + pictureHeight - bandHeight
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(left,bandBottom,width,bandHeight)
        GLES20.glViewport(left,bandBottom,width,bandHeight)
        drawTexture(background)
        val x = bannerPosition(width.toFloat(),textWidth * scale,seconds,value.crossingDuration)
        tiles.forEach { tile ->
            GLES20.glViewport(left + (x + tile.offset * scale).toInt(),bandBottom,
                ceil(tile.width * scale).toInt().coerceAtLeast(1),bandHeight)
            drawTexture(tile.texture)
        }
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun rebuild(value: ScrollingBannerSettings) {
        release()
        val text = value.singleLineText
        if(!value.enabled || text.isBlank()) return
        val padding = max(3f,videoHeight * .008f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = max(12f,videoHeight * .04f)
            typeface = Typeface.create("sans-serif",Typeface.BOLD)
        }
        textWidth = ceil(paint.measureText(text) + padding * 2).toInt().coerceAtLeast(1)
        height = ceil(paint.fontMetrics.descent - paint.fontMetrics.ascent + padding * 2).toInt()
        // Tiles avoid exceeding the GPU maximum texture width for 300 characters.
        var offset = 0
        while(offset < textWidth) {
            val tileWidth = minOf(1024,textWidth-offset)
            val bitmap = Bitmap.createBitmap(tileWidth,height,Bitmap.Config.ARGB_8888)
            Canvas(bitmap).drawText(text,padding-offset,padding-paint.fontMetrics.ascent,paint)
            tiles += Tile(upload(bitmap),offset,tileWidth)
            bitmap.recycle()
            offset += tileWidth
        }
        val bitmap = Bitmap.createBitmap(1,1,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.argb(128,0,0,0))
        background = upload(bitmap)
        bitmap.recycle()
    }

    private fun upload(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1,ids,0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bitmap,0)
        return ids[0]
    }

    fun release() {
        val ids = (tiles.map { it.texture } + background.takeIf { it != 0 }.let { listOfNotNull(it) }).toIntArray()
        if(ids.isNotEmpty()) GLES20.glDeleteTextures(ids.size,ids,0)
        tiles.clear(); background = 0
    }
}
