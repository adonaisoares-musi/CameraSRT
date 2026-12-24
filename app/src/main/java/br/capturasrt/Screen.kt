package br.capturasrt

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView

/** Toda a parte visual: prévia em tela cheia, botão REC, menu flutuante e tally. */
@SuppressLint("ClickableViewAccessibility")
class Screen(private val context: Context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()

    val preview = SurfaceView(context)
    val root = FrameLayout(context)
    private val border = View(context)
    private val badge = LinearLayout(context)
    private val dot = View(context)
    private val badgeText = TextView(context)
    val status = TextView(context)
    val scrim = View(context)
    private val panel = ScrollView(context)
    val menuButton = TextView(context)
    val rec = RecButton(context)
    /** Ajustes de imagem, na lateral esquerda. */
    val adjust = AdjustUi(context)
    /** Ponto tocado, em fração da prévia; pode cair fora de 0 a 1, nas barras pretas. */
    var onPreviewTap: (Float, Float) -> Unit = { _, _ -> }
    val overlay = PreviewOverlay(context)
    var onMenuClosed: () -> Unit = {}

    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(16))
    }

    init { title("Vídeo") }
    val camera = spinner("Câmera", listOf(CARD_NAME))
    val resolution = spinner("Resolução e FPS", listOf("1080p 30 fps"))
    val grid = spinner("Grade na tela (não vai para o OBS)", Grid.entries.map { it.label })
    init { title("Transmissão") }
    val ip = input("IP do computador (OBS)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, "192.168.0.10")
    val port = input("Porta SRT", InputType.TYPE_CLASS_NUMBER, "9000")
    val audio = switch("Enviar áudio")
    val codec = spinner("Codec", listOf("H.264", "H.265 (mais eficiente)"))
    val quality = spinner("Qualidade", listOf("Alta (12 Mbps)", "Máxima (20 Mbps)", "Rede fraca (8 Mbps)"))
    val latency = spinner("Latência", listOf("Baixa (120 ms)", "500 ms", "1000 ms", "1500 ms (mais estável)"))
    init { title("Tally do OBS") }
    val tally = switch("Borda verde/vermelha")
    val obsPort = input("Porta do WebSocket", InputType.TYPE_CLASS_NUMBER, "4455")
    val obsPassword = input("Senha do WebSocket", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, "")
    val obsSource = input("Nome da fonte no OBS (opcional)", InputType.TYPE_CLASS_TEXT, "detectar sozinho")
    val diagnostics = Button(context).apply { text = "Diagnóstico e registro" }.also { column.addView(it) }

    val isMenuOpen get() = panel.visibility == View.VISIBLE

    /** Troca as opções de uma lista e marca a escolhida. */
    fun setItems(spinner: Spinner, items: List<String>, selected: Int) {
        @Suppress("UNCHECKED_CAST")
        val adapter = spinner.adapter as ArrayAdapter<String>
        if (items != (0 until adapter.count).map { adapter.getItem(it) }) {
            adapter.setNotifyOnChange(false)
            adapter.clear()
            adapter.addAll(items)
            adapter.notifyDataSetChanged()
        }
        spinner.setSelection(selected.coerceAtLeast(0))
    }

    init {
        root.setBackgroundColor(Color.BLACK)

        // mantém a prévia em 16:9, centralizada
        val frame = object : FrameLayout(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val w = r - l
                val h = b - t
                val pw = minOf(w, h * 16 / 9)
                val ph = pw * 9 / 16
                preview.layout((w - pw) / 2, (h - ph) / 2, (w + pw) / 2, (h + ph) / 2)
                overlay.layout(preview.left, preview.top, preview.right, preview.bottom)
            }
        }
        frame.addView(preview)
        frame.addView(overlay)
        var touchX = 0f
        var touchY = 0f
        frame.setOnTouchListener { _, event ->
            touchX = event.x
            touchY = event.y
            false // o toque em si continua sendo tratado pelo clique abaixo
        }
        frame.setOnClickListener {
            if (preview.width > 0) onPreviewTap((touchX - preview.left) / preview.width, (touchY - preview.top) / preview.height)
        }
        root.addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        border.visibility = View.GONE
        root.addView(border, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        badge.orientation = LinearLayout.HORIZONTAL
        badge.gravity = Gravity.CENTER_VERTICAL
        badge.setPadding(dp(12), dp(6), dp(14), dp(6))
        badge.background = rounded(0x99000000.toInt(), 20)
        badge.visibility = View.GONE
        badge.addView(dot, LinearLayout.LayoutParams(dp(14), dp(14)).apply { rightMargin = dp(8) })
        badgeText.setTextColor(Color.WHITE)
        badgeText.textSize = 18f
        badgeText.typeface = Typeface.DEFAULT_BOLD
        badge.addView(badgeText)
        root.addView(badge, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(22), dp(18), 0, 0)
        })

        status.setTextColor(Color.WHITE)
        status.textSize = 13f
        status.setPadding(dp(10), dp(6), dp(10), dp(6))
        status.background = rounded(0x99000000.toInt(), 10)
        status.maxWidth = (context.resources.displayMetrics.widthPixels * 0.7f).toInt()
        status.maxLines = 5

        root.addView(adjust.column, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(16), dp(56), 0, dp(6))
        })

        // embaixo, ao lado dos botões: o aviso e, quando aberto, o painel de ajuste
        val bottom = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        bottom.addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        bottom.addView(adjust.panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        // durante o ajuste o aviso sai da frente da imagem; erros ainda aparecem como mensagem rápida
        adjust.onOpenChange = { status.visibility = if (it) View.GONE else View.VISIBLE }
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(92), 0, dp(112), dp(14))
        })

        // camada que recebe o toque fora do menu
        scrim.visibility = View.GONE
        scrim.setOnClickListener { closeMenu() }
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        panel.visibility = View.GONE
        panel.background = rounded(0xF01C1C1E.toInt(), 16)
        panel.isClickable = true
        panel.addView(column)
        root.addView(panel, FrameLayout.LayoutParams(dp(320), MATCH_PARENT, Gravity.END).apply {
            setMargins(0, dp(12), dp(112), dp(12))
        })

        menuButton.text = "☰"
        menuButton.contentDescription = "Menu"
        menuButton.textSize = 24f
        menuButton.gravity = Gravity.CENTER
        menuButton.setTextColor(Color.WHITE)
        menuButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xB0000000.toInt())
            setStroke(dp(1), 0x80FFFFFF.toInt())
        }
        menuButton.isClickable = true
        root.addView(menuButton, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(18), dp(28), 0)
        })

        root.addView(rec, FrameLayout.LayoutParams(dp(84), dp(84), Gravity.CENTER_VERTICAL or Gravity.END).apply {
            rightMargin = dp(14)
        })
    }

    fun openMenu() {
        scrim.visibility = View.VISIBLE
        panel.visibility = View.VISIBLE
        menuButton.text = "✕"
    }

    fun closeMenu() {
        if (!isMenuOpen) return
        val keyboard = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        keyboard.hideSoftInputFromWindow(root.windowToken, 0)
        panel.clearFocus()
        scrim.visibility = View.GONE
        panel.visibility = View.GONE
        menuButton.text = "☰"
        onMenuClosed()
    }

    fun hideBadge() {
        badge.clearAnimation()
        badge.visibility = View.GONE
        border.visibility = View.GONE
    }

    /** [borderColor] nulo esconde a borda; [blink] faz o aviso piscar. */
    fun showBadge(text: String, dotColor: Int, borderColor: Int?, blink: Boolean) {
        badge.visibility = View.VISIBLE
        badgeText.text = text
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        if (borderColor == null) {
            border.visibility = View.GONE
        } else {
            border.background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(7), borderColor)
                cornerRadius = dp(22).toFloat()
            }
            border.visibility = View.VISIBLE
        }
        if (!blink) {
            badge.clearAnimation()
        } else if (badge.animation == null) {
            badge.startAnimation(AlphaAnimation(1f, 0.1f).apply {
                duration = 500
                repeatCount = Animation.INFINITE
                repeatMode = Animation.REVERSE
            })
        }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun title(text: String) {
        column.addView(TextView(context).apply {
            this.text = text
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
        })
    }

    private fun label(text: String) {
        column.addView(TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(0xFFB0B0B5.toInt())
            setPadding(0, dp(8), 0, 0)
        })
    }

    private fun input(label: String, type: Int, placeholder: String): EditText {
        label(label)
        return EditText(context).apply {
            inputType = type
            hint = placeholder
            setSingleLine()
            if (type and InputType.TYPE_TEXT_VARIATION_PASSWORD == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            }
        }.also { column.addView(it) }
    }

    private fun switch(text: String): Switch = Switch(context).apply {
        this.text = text
        setPadding(0, dp(10), 0, dp(4))
    }.also { column.addView(it) }

    private fun spinner(label: String, items: List<String>): Spinner {
        label(label)
        return Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, items.toMutableList())
        }.also { column.addView(it) }
    }
}

const val CARD_NAME = "Placa de captura (USB)"

/** Botão redondo com aparência de REC: círculo parado, quadrado enquanto transmite. */
class RecButton(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    var recording = false
        set(value) {
            field = value
            contentDescription = if (value) "Parar" else "Transmitir"
            invalidate()
        }

    init {
        isClickable = true
        contentDescription = "Transmitir"
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.4f
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        val r = minOf(width, height) / 2f
        paint.style = Paint.Style.FILL
        paint.color = 0x66000000
        canvas.drawCircle(c, c, r, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = r * 0.09f
        paint.color = Color.WHITE
        canvas.drawCircle(c, c, r * 0.9f, paint)

        paint.style = Paint.Style.FILL
        paint.color = if (isPressed) 0xFFB3261E.toInt() else 0xFFFF3B30.toInt()
        if (recording) {
            val half = r * 0.36f
            canvas.drawRoundRect(c - half, c - half, c + half, c + half, r * 0.12f, r * 0.12f, paint)
        } else {
            canvas.drawCircle(c, c, r * 0.72f, paint)
        }
    }
}
