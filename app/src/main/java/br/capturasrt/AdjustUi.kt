package br.capturasrt

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

enum class Control(val short: String, val title: String) {
    EXPOSURE("EXP", "Exposição"),
    ISO("ISO", "ISO"),
    SHUTTER("OBT", "Obturador"),
    APERTURE("ÍRIS", "Abertura do diafragma"),
    FOCUS("FOCO", "Foco"),
    SATURATION("SAT", "Saturação"),
    VIBRANCE("VIB", "Vibração"),
    LUT("LUT", "LUT"),
}

private const val ACTIVE = 0xFFFFB000.toInt()
private const val MUTED = 0xFFB0B0B5.toInt()

/** Botões de imagem na lateral esquerda e o painel com o controle deslizante. */
class AdjustUi(private val context: Context) {
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()

    /** Coluna de botões; rola se a tela for baixa. */
    val column = ScrollView(context)
    val panel = LinearLayout(context)
    val slider = AdjustSlider(context)
    val reset = action("Zerar")
    val lutPicker = Spinner(context)
    val importLut = action("Importar .cube")
    val deleteLut = action("Excluir")
    private val focusRow = LinearLayout(context)
    private val focusModes = FocusMode.entries.associateWith { mode ->
        action(mode.label).apply { setOnClickListener { onFocusMode(mode) } }
    }
    var onFocusMode: (FocusMode) -> Unit = {}
    private val title = TextView(context)
    private val value = TextView(context)
    private val hint = TextView(context)
    private val lutRow = LinearLayout(context)

    var opened: Control? = null
        private set
    var onButton: (Control) -> Unit = {}
    var onOpenChange: (Boolean) -> Unit = {}

    private class Item(val root: LinearLayout, val value: TextView)
    private val items = Control.entries.associateWith { item(it) }

    init {
        column.isVerticalScrollBarEnabled = false
        column.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            items.values.forEach {
                addView(it.root, LinearLayout.LayoutParams(dp(62), dp(44)).apply { bottomMargin = dp(4) })
            }
        })

        panel.orientation = LinearLayout.VERTICAL
        panel.visibility = View.GONE
        panel.isClickable = true
        panel.setPadding(dp(16), dp(8), dp(16), dp(8))
        panel.background = box(0x991C1C1E.toInt(), 14)

        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        title.setTextColor(Color.WHITE)
        title.textSize = 15f
        title.typeface = Typeface.DEFAULT_BOLD
        header.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        value.setTextColor(ACTIVE)
        value.textSize = 17f
        value.typeface = Typeface.DEFAULT_BOLD
        header.addView(value, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(14) })
        header.addView(reset)
        panel.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        lutPicker.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, mutableListOf<String>())
        lutRow.gravity = Gravity.CENTER_VERTICAL
        lutRow.addView(lutPicker, LinearLayout.LayoutParams(0, dp(44), 1f))
        lutRow.addView(importLut)
        lutRow.addView(deleteLut, LinearLayout.LayoutParams(WRAP_CONTENT, dp(38)).apply { leftMargin = dp(8) })
        panel.addView(lutRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        focusModes.values.forEachIndexed { i, chip ->
            focusRow.addView(chip, LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        panel.addView(focusRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        panel.addView(slider, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)))

        hint.setTextColor(Color.WHITE)
        hint.textSize = 12f
        hint.setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
        hint.setPadding(0, dp(6), 0, 0)
        panel.addView(hint)
    }

    /** Botões de modo de foco que a câmera aceita, com o atual marcado. O controle só serve ao manual. */
    fun setFocusMode(current: FocusMode, allowed: (FocusMode) -> Boolean) {
        focusModes.forEach { (mode, chip) ->
            chip.visibility = if (allowed(mode)) View.VISIBLE else View.GONE
            chip.setTextColor(if (mode == current) Color.BLACK else Color.WHITE)
            chip.background = box(if (mode == current) ACTIVE else 0xFF3A3A3C.toInt(), 10)
        }
        slider.visibility = if (current == FocusMode.MANUAL) View.VISIBLE else View.GONE
    }

    fun focusChip(mode: FocusMode): View = focusModes.getValue(mode)

    fun setHint(note: String) {
        hint.text = note
        hint.visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Texto do botão; [changed] destaca o que está fora do padrão. */
    fun setButton(control: Control, text: String, changed: Boolean) {
        val item = items.getValue(control)
        item.value.text = text
        item.value.setTextColor(if (changed) ACTIVE else Color.WHITE)
        item.root.contentDescription = "${control.title}: $text"
    }

    fun setAvailable(control: Control, available: Boolean) {
        items.getValue(control).root.visibility = if (available) View.VISIBLE else View.GONE
    }

    fun isAvailable(control: Control) = items.getValue(control).root.visibility == View.VISIBLE

    fun button(control: Control): View = items.getValue(control).root

    fun open(control: Control, resetLabel: String, note: String) {
        opened = control
        title.text = control.title
        reset.text = resetLabel
        setHint(note)
        reset.visibility = if (resetLabel.isEmpty()) View.GONE else View.VISIBLE
        slider.visibility = View.VISIBLE
        focusRow.visibility = if (control == Control.FOCUS) View.VISIBLE else View.GONE
        lutRow.visibility = if (control == Control.LUT) View.VISIBLE else View.GONE
        panel.visibility = View.VISIBLE
        onOpenChange(true)
        items.forEach { (key, item) -> item.root.background = buttonBox(key == control) }
    }

    fun close() {
        opened = null
        panel.visibility = View.GONE
        onOpenChange(false)
        items.values.forEach { it.root.background = buttonBox(false) }
    }

    fun setValue(text: String) {
        value.text = text
        slider.contentDescription = "${title.text}: $text"
    }

    private fun item(control: Control): Item {
        val name = TextView(context).apply {
            text = control.short
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(MUTED)
        }
        val value = TextView(context).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            setTextColor(Color.WHITE)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = buttonBox(false)
            isClickable = true
            setOnClickListener { onButton(control) }
            addView(name, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(value, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        return Item(root, value)
    }

    private fun action(label: String) = TextView(context).apply {
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        minWidth = dp(64)
        minHeight = dp(38)
        setPadding(dp(12), 0, dp(12), 0)
        background = box(0xFF3A3A3C.toInt(), 10)
        isClickable = true
    }

    private fun box(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun buttonBox(selected: Boolean) = box(0xB0000000.toInt(), 10).apply {
        setStroke(dp(if (selected) 2 else 1), if (selected) ACTIVE else 0x50FFFFFF)
    }
}

/**
 * Controle deslizante de 0 a 1. O preenchimento parte de [origin]: com 0,5, o zero fica no centro.
 * Com [steps] maior que 1, para apenas nas posições da lista.
 */
class AdjustSlider(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var origin = 0f
    private var steps = 0
    var position = 0f
        private set
    /** Recebe a posição e se o dedo já saiu do controle. */
    var onChange: (Float, Boolean) -> Unit = { _, _ -> }

    fun setup(position: Float, origin: Float, steps: Int = 0) {
        this.origin = origin
        this.steps = steps
        this.position = position.coerceIn(0f, 1f)
        invalidate()
    }

    /** Move como se fosse o dedo. */
    fun moveTo(target: Float, done: Boolean) {
        var next = target.coerceIn(0f, 1f)
        if (steps > 1) next = (next * (steps - 1)).roundToInt() / (steps - 1f)
        // o ponto de origem "segura" o controle, para ser fácil voltar a ele
        else if (abs(next - origin) < 0.02f) next = origin
        if (next == position && !done) return
        position = next
        invalidate()
        onChange(next, done)
    }

    private val margin get() = 16 * density

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val target = (event.x - margin) / (width - 2 * margin)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                moveTo(target, false)
            }
            MotionEvent.ACTION_UP -> moveTo(target, true)
            MotionEvent.ACTION_CANCEL -> moveTo(position, true)
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val y = height / 2f
        val length = width - 2 * margin
        fun x(at: Float) = margin + at * length
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 4 * density
        paint.color = 0xFF55555A.toInt()
        canvas.drawLine(x(0f), y, x(1f), y, paint)

        paint.strokeWidth = 2 * density
        paint.color = MUTED
        if (steps in 2..40) {
            for (i in 0 until steps) x(i / (steps - 1f)).let { canvas.drawLine(it, y - 7 * density, it, y + 7 * density, paint) }
        }
        if (origin > 0f && origin < 1f) x(origin).let { canvas.drawLine(it, y - 12 * density, it, y + 12 * density, paint) }

        paint.strokeWidth = 4 * density
        paint.color = ACTIVE
        if (position != origin) canvas.drawLine(x(origin), y, x(position), y, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(x(position), y, 11 * density, paint)
    }
}
