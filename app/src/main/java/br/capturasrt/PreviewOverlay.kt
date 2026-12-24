package br.capturasrt

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

enum class Grid(val label: String) {
    NONE("Desligada"),
    THIRDS("Regra dos terços"),
    THIRDS_DIAGONALS("Regra dos terços com diagonais"),
}

/** Grade e marcações de foco. Fica só na tela do celular: não faz parte do vídeo enviado. */
class PreviewOverlay(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    class Box(val area: RectF, val color: Int)

    var grid = Grid.NONE
        set(value) {
            field = value
            invalidate()
        }

    /** Quadros em fração da prévia. */
    var boxes: List<Box> = emptyList()
        set(value) {
            if (value.isEmpty() && field.isEmpty()) return
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        if (grid != Grid.NONE) {
            // contorno escuro por baixo, para a linha aparecer também sobre fundo claro
            drawGrid(canvas, 0x59000000, 3f)
            drawGrid(canvas, 0xB3FFFFFF.toInt(), 1f)
        }
        for (box in boxes) {
            val area = RectF(box.area.left * width, box.area.top * height, box.area.right * width, box.area.bottom * height)
            val corner = 6 * density
            paint.color = 0x80000000.toInt()
            paint.strokeWidth = 4 * density
            canvas.drawRoundRect(area, corner, corner, paint)
            paint.color = box.color
            paint.strokeWidth = 2 * density
            canvas.drawRoundRect(area, corner, corner, paint)
        }
    }

    private fun drawGrid(canvas: Canvas, color: Int, thickness: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        paint.color = color
        paint.strokeWidth = thickness * density
        for (i in 1..2) {
            canvas.drawLine(w * i / 3, 0f, w * i / 3, h, paint)
            canvas.drawLine(0f, h * i / 3, w, h * i / 3, paint)
        }
        if (grid == Grid.THIRDS_DIAGONALS) {
            canvas.drawLine(0f, 0f, w, h, paint)
            canvas.drawLine(w, 0f, 0f, h, paint)
        }
    }

    companion object {
        const val SEARCHING = Color.WHITE
        const val LOCKED = 0xFF30D158.toInt()
        const val FAILED = 0xFFFF453A.toInt()
    }
}
