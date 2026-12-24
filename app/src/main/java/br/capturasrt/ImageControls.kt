package br.capturasrt

import android.content.Context
import android.content.SharedPreferences
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import com.pedro.library.view.GlStreamInterface
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.roundToInt

private const val NO_LUT = "Nenhum"

/**
 * Exposição, ISO, obturador, abertura, cores e LUT de cada fonte.
 *
 * Nas câmeras do celular, ISO, obturador e abertura mexem no sensor. O Android só permite isso com
 * a exposição automática desligada, então os três ficam manuais juntos. Onde não há controle do
 * sensor (placa de captura), o ISO é um ganho digital em que 400 deixa a imagem como ela chega.
 */
class ImageControls(
    context: Context,
    private val ui: AdjustUi,
    private val overlay: PreviewOverlay,
    private val saved: SharedPreferences,
    private val fps: () -> Int,
    private val log: (String) -> Unit,
    private val warn: (String) -> Unit,
) {
    data class Settings(
        val ev: Float = 0f,
        /** Nulo: automático no sensor, ou sem ganho digital. */
        val iso: Int? = null,
        val shutter: Long? = null,
        val aperture: Float? = null,
        val saturation: Int = 0,
        val vibrance: Int = 0,
        val lut: String = "",
        val lutAmount: Int = 100,
        val focus: FocusMode = FocusMode.AUTO,
        /** Dioptrias, no foco manual. */
        val focusDistance: Float = 0f,
    )

    var settings = Settings()
        private set
    private var key = ""
    private var camera: PhoneCamera? = null
    internal var source: PhoneCameraSource? = null
        private set
    internal var metered: Metered? = null
        private set
    internal var gl: GlStreamInterface? = null
        private set
    private var filter: LookFilter? = null
    private var lut: Lut? = null
    private val library = LutLibrary(context)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var lutNames: List<String> = emptyList()

    /** Onde o foco foi travado; vale só enquanto a câmera está em uso. */
    internal var focusPoint = Focus()
        private set
    private var focusState = FocusState.SEARCHING

    private val sensor get() = camera?.manual
    private val manual get() = sensor != null && settings.iso != null

    init {
        ui.onButton = { if (ui.opened == it) close() else open(it) }
        ui.slider.onChange = ::onSlider
        ui.onFocusMode = ::chooseFocus
        ui.reset.setOnClickListener { ui.opened?.let(::reset) }
        ui.lutPicker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                chooseLut(lutNames.getOrNull(position - 1) ?: "")

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        refreshLuts()
    }

    // ---- ligação com a fonte e com o vídeo ----

    /** Passa a ajustar outra fonte; cada uma guarda os próprios valores. */
    fun select(key: String, camera: PhoneCamera?, source: PhoneCameraSource?) {
        close()
        this.key = key
        this.camera = camera
        this.source = source
        metered = null
        settings = load(key)
        source?.onMetered = {
            metered = it
            render()
        }
        source?.onFocus = ::showFocus
        focusPoint = Focus()
        overlay.boxes = emptyList()
        lut = null
        loadLut()
        apply()
    }

    /** Chamar sempre que a prévia for ligada: a biblioteca descarta os filtros ao desligar o vídeo. */
    fun attach(gl: GlStreamInterface) {
        this.gl = gl
        filter = null
        apply()
    }

    fun look(): Look {
        val s = settings
        var ev = s.ev
        val camera = camera
        if (camera != null && !manual) ev -= hardwareSteps(camera) * camera.evStep
        if (sensor == null && s.iso != null) ev += log2(s.iso / DIGITAL_ISO.toFloat())
        if (abs(ev) < 0.01f) ev = 0f
        return Look(ev, 1f + s.saturation / 100f, s.vibrance / 100f, lut, s.lutAmount / 100f)
    }

    /** Quanto da exposição a própria câmera compensa no modo automático. */
    private fun hardwareSteps(camera: PhoneCamera): Int {
        val range = camera.evRange
        if (camera.evStep <= 0f || range == null) return 0
        return (settings.ev / camera.evStep).roundToInt().coerceIn(range.lower, range.upper)
    }

    private fun apply() {
        val look = look()
        val current = filter
        if (current != null) {
            current.look = look
        } else if (!look.neutral) {
            // sem ajuste nenhum o filtro nem entra, para não gastar processamento
            gl?.let { target -> filter = LookFilter(look).also { target.setFilter(it) } }
        }
        camera?.let { camera ->
            val iso = settings.iso
            val shutter = settings.shutter
            val fixed = if (sensor != null && iso != null && shutter != null) {
                Manual(iso, shutter, settings.aperture)
            } else null
            source?.adjust(fixed, hardwareSteps(camera))
            source?.setFocus(focusPoint.copy(mode = settings.focus, distance = settings.focusDistance))
        }
        render()
    }

    private fun change(new: Settings, store: Boolean) {
        settings = new
        apply()
        if (store) save()
    }

    // ---- painel ----

    fun open(control: Control) {
        if (!ui.isAvailable(control)) return
        val onSensor = control in SENSOR_CONTROLS && sensor != null
        val note = when {
            onSensor -> "ISO, obturador e íris ficam manuais juntos. \"Auto\" devolve os três à câmera."
            control == Control.FOCUS -> focusNote()
            control == Control.ISO -> "Ganho digital: 400 é a imagem como ela chega."
            control == Control.EXPOSURE && manual -> "ISO e obturador estão manuais: aqui a exposição é digital."
            else -> ""
        }
        val resetLabel = when {
            control == Control.FOCUS -> ""
            onSensor -> "Auto"
            control == Control.LUT -> "100%"
            else -> "Zerar"
        }
        ui.open(control, resetLabel, note)
        syncSlider()
        render()
    }

    fun close() {
        if (ui.opened == null) return
        ui.close()
        save()
    }

    /** Põe o controle deslizante na posição do valor atual. */
    private fun syncSlider() {
        when (val control = ui.opened ?: return) {
            Control.EXPOSURE -> ui.slider.setup((settings.ev + MAX_EV) / (2 * MAX_EV), 0.5f)
            Control.SATURATION -> ui.slider.setup((settings.saturation + 100) / 200f, 0.5f)
            Control.VIBRANCE -> ui.slider.setup((settings.vibrance + 100) / 200f, 0.5f)
            Control.LUT -> ui.slider.setup(settings.lutAmount / 100f, 0f)
            Control.FOCUS -> {
                val nearest = camera?.focus?.nearest ?: 0f
                ui.slider.setup(if (nearest > 0f) 1 - settings.focusDistance / nearest else 1f, 0f)
            }
            else -> {
                val stops = stops(control)
                val now = current(control)
                val index = stops.indices.minByOrNull { abs(ln(stops[it] / now)) } ?: 0
                val origin = if (sensor == null) stops.indexOf(DIGITAL_ISO.toDouble()) / (stops.size - 1f) else 0f
                ui.slider.setup(if (stops.size > 1) index / (stops.size - 1f) else 0f, origin, stops.size)
            }
        }
    }

    private fun onSlider(position: Float, done: Boolean) {
        val s = settings
        val control = ui.opened ?: return
        val new = when (control) {
            Control.EXPOSURE -> s.copy(ev = ((position * 2 - 1) * MAX_EV * 10).roundToInt() / 10f)
            Control.SATURATION -> s.copy(saturation = (position * 200).roundToInt() - 100)
            Control.VIBRANCE -> s.copy(vibrance = (position * 200).roundToInt() - 100)
            Control.LUT -> s.copy(lutAmount = (position * 100).roundToInt())
            // perto à esquerda, infinito à direita
            Control.FOCUS -> s.copy(focus = FocusMode.MANUAL, focusDistance = (1 - position) * (camera?.focus?.nearest ?: 0f))
            else -> {
                val stops = stops(control)
                val value = stops[(position * (stops.size - 1)).roundToInt()]
                if (sensor == null) {
                    s.copy(iso = value.roundToInt().takeIf { it != DIGITAL_ISO })
                } else {
                    val base = if (manual) s else freeze()
                    when (control) {
                        Control.ISO -> base.copy(iso = value.roundToInt())
                        Control.SHUTTER -> base.copy(shutter = (1e9 / value).toLong())
                        else -> base.copy(aperture = value.toFloat())
                    }
                }
            }
        }
        change(new, done)
    }

    // ---- foco ----

    private fun chooseFocus(mode: FocusMode) {
        // a lente continua onde estava; o controle parte dali
        val distance = if (mode != FocusMode.MANUAL) settings.focusDistance else {
            (source?.lensDistance ?: 0f).coerceIn(0f, camera?.focus?.nearest ?: 0f)
        }
        lockAt(0.5f, 0.5f, mode)
        change(settings.copy(focus = mode, focusDistance = distance), true)
        syncSlider()
        render()
    }

    private fun lockAt(x: Float, y: Float, mode: FocusMode) {
        focusPoint = Focus(x = x, y = y, touch = focusPoint.touch + 1)
        focusState = FocusState.SEARCHING
        showFocus(FocusInfo(focusState, emptyList(), -1), mode)
    }

    /** Toque na imagem: trava o foco ali, escolhe a pessoa ou fecha o painel aberto. */
    fun tap(x: Float, y: Float) {
        val limits = camera?.focus
        val inside = x in 0f..1f && y in 0f..1f
        val focusing = ui.opened == Control.FOCUS || ui.opened == null
        if (limits == null || !inside || !focusing) return close()
        when (settings.focus) {
            FocusMode.PERSON -> if (source?.pickFace(x, y) != true && ui.opened != null) {
                ui.setHint("Não encontrei um rosto aí. Toque sobre o rosto da pessoa.")
            }
            FocusMode.AREA -> {
                lockAt(x, y, FocusMode.AREA)
                apply()
            }
            FocusMode.AUTO -> if (ui.opened != null && limits.area) {
                lockAt(x, y, FocusMode.AREA)
                change(settings.copy(focus = FocusMode.AREA), true)
            } else {
                close()
            }
            FocusMode.MANUAL -> close()
        }
    }

    private fun showFocus(info: FocusInfo) = showFocus(info, settings.focus)

    internal fun showFocus(info: FocusInfo, mode: FocusMode) {
        focusState = info.state
        overlay.boxes = when (mode) {
            FocusMode.AREA -> {
                val color = when (info.state) {
                    FocusState.SEARCHING -> PreviewOverlay.SEARCHING
                    FocusState.LOCKED -> PreviewOverlay.LOCKED
                    FocusState.FAILED -> PreviewOverlay.FAILED
                }
                val half = PhoneCameraSource.AREA_SIZE / 2
                val tall = half * 16 / 9
                val x = focusPoint.x.coerceIn(half, 1 - half)
                val y = focusPoint.y.coerceIn(tall, 1 - tall)
                listOf(PreviewOverlay.Box(RectF(x - half, y - tall, x + half, y + tall), color))
            }
            FocusMode.PERSON -> info.faces.mapIndexed { i, face ->
                PreviewOverlay.Box(face, if (i == info.target) PreviewOverlay.LOCKED else 0x99FFFFFF.toInt())
            }
            else -> emptyList()
        }
        if (ui.opened == Control.FOCUS) ui.setHint(focusNote(mode))
    }

    private fun focusNote(mode: FocusMode = settings.focus) = when (mode) {
        FocusMode.AUTO -> if (camera?.focus?.area == true) "Toque na imagem para travar o foco em um ponto." else ""
        FocusMode.AREA -> when (focusState) {
            FocusState.SEARCHING -> "Focando…"
            FocusState.LOCKED -> "Foco travado. Toque em outro ponto para mudar."
            FocusState.FAILED -> "A câmera não conseguiu focar aí. Tente um ponto com mais contraste."
        }
        FocusMode.PERSON ->
            if (focusState == FocusState.LOCKED) "Seguindo o rosto em verde. Toque em outro rosto para trocar."
            else "Procurando um rosto…"
        FocusMode.MANUAL -> "Esquerda: perto. Direita: longe."
    }

    private fun distanceText(): String {
        val limits = camera?.focus ?: return ""
        val distance = settings.focusDistance
        return when {
            distance < 0.01f -> "∞"
            !limits.metric -> "${((1 - distance / limits.nearest) * 100).roundToInt()}%"
            distance > 1f -> "${(100 / distance).roundToInt()} cm"
            else -> "%.1f m".format(1 / distance)
        }
    }

    /** Sai do automático mantendo a exposição que a câmera estava usando (a compensação já está nela). */
    private fun freeze() = settings.copy(
        iso = current(Control.ISO).roundToInt(),
        shutter = (1e9 / current(Control.SHUTTER)).toLong(),
        aperture = metered?.aperture ?: sensor?.apertures?.firstOrNull(),
        ev = 0f,
    )

    private fun reset(control: Control) {
        val s = settings
        change(
            when (control) {
                Control.EXPOSURE -> s.copy(ev = 0f)
                Control.SATURATION -> s.copy(saturation = 0)
                Control.VIBRANCE -> s.copy(vibrance = 0)
                Control.LUT -> s.copy(lutAmount = 100)
                else -> s.copy(iso = null, shutter = null, aperture = null)
            }, true
        )
        syncSlider()
    }

    /** Valor em uso: o escolhido, ou o que a câmera está medindo. Obturador em 1/x de segundo. */
    private fun current(control: Control): Double {
        val limits = sensor
        return when (control) {
            Control.ISO -> {
                val iso = settings.iso ?: if (limits == null) DIGITAL_ISO else metered?.iso ?: 400
                (if (limits == null) iso else iso.coerceIn(limits.iso.lower, limits.iso.upper)).toDouble()
            }
            Control.SHUTTER -> {
                val time = settings.shutter ?: metered?.shutter ?: 16_666_667L
                val longest = 1_000_000_000L / fps()
                1e9 / (limits?.let { time.coerceIn(it.shutter.lower, it.shutter.upper) } ?: time).coerceAtMost(longest)
            }
            else -> (settings.aperture ?: metered?.aperture ?: limits?.apertures?.firstOrNull() ?: 1f).toDouble()
        }
    }

    private fun stops(control: Control): List<Double> {
        val limits = sensor
        return when (control) {
            Control.ISO -> if (limits == null) {
                ISOS.filter { it in 100..1600 }
            } else {
                (ISOS.filter { it in limits.iso.lower..limits.iso.upper } + limits.iso.lower + limits.iso.upper).distinct().sorted()
            }.map { it.toDouble() }
            Control.SHUTTER -> SPEEDS.filter { speed ->
                // mais lento que o intervalo entre quadros derrubaria o fps
                speed >= fps() && (limits == null || (1e9 / speed).toLong() in limits.shutter.lower..limits.shutter.upper)
            }.map { it.toDouble() }.ifEmpty { listOf(fps().toDouble()) }
            else -> limits?.apertures.orEmpty().map { it.toDouble() }
        }
    }

    private fun render() {
        val s = settings
        val limits = sensor
        ui.setAvailable(Control.SHUTTER, limits != null)
        val focus = camera?.focus
        ui.setAvailable(Control.FOCUS, focus != null)
        if (ui.opened == Control.FOCUS && focus != null) ui.setFocusMode(s.focus, focus::allows)
        ui.setAvailable(Control.APERTURE, limits != null && limits.apertures.size > 1)
        for (control in Control.entries) {
            val auto = control in SENSOR_CONTROLS && limits != null && !manual
            // enquanto a câmera não informa o valor medido, mostra só "Auto"
            val text = if (auto && metered == null) "Auto" else text(control)
            val changed = when (control) {
                Control.EXPOSURE -> s.ev != 0f
                Control.ISO -> s.iso != null
                Control.SHUTTER, Control.APERTURE -> manual
                Control.SATURATION -> s.saturation != 0
                Control.VIBRANCE -> s.vibrance != 0
                Control.LUT -> s.lut.isNotEmpty()
                Control.FOCUS -> s.focus != FocusMode.AUTO
            }
            ui.setButton(control, text, changed)
            if (ui.opened == control) ui.setValue(if (auto && text != "Auto") "Auto · $text" else text)
        }
    }

    private fun text(control: Control): String = when (control) {
        Control.EXPOSURE -> signed(settings.ev)
        Control.FOCUS -> if (settings.focus == FocusMode.MANUAL) distanceText() else settings.focus.label
        Control.ISO -> current(control).roundToInt().toString()
        Control.SHUTTER -> "1/${current(control).roundToInt()}"
        Control.APERTURE -> "f/%.1f".format(current(control))
        Control.SATURATION -> signed(settings.saturation)
        Control.VIBRANCE -> signed(settings.vibrance)
        Control.LUT -> if (settings.lut.isEmpty()) "Não" else "${settings.lutAmount}%"
    }

    private fun signed(value: Float) = if (value == 0f) "0" else "%+.1f".format(value)
    private fun signed(value: Int) = if (value == 0) "0" else "%+d".format(value)

    // ---- LUTs ----

    private fun refreshLuts() {
        lutNames = library.names()
        @Suppress("UNCHECKED_CAST")
        (ui.lutPicker.adapter as ArrayAdapter<String>).apply {
            setNotifyOnChange(false)
            clear()
            addAll(listOf(NO_LUT) + lutNames)
            notifyDataSetChanged()
        }
        showLut()
    }

    private fun showLut() {
        ui.lutPicker.setSelection(lutNames.indexOf(settings.lut) + 1)
        ui.deleteLut.visibility = if (settings.lut.isEmpty()) View.GONE else View.VISIBLE
    }

    fun chooseLut(name: String) {
        if (name == settings.lut) return
        lut = null
        change(settings.copy(lut = name), true)
        loadLut()
    }

    /** Arquivos grandes levam um instante para ler, então isso não acontece na thread da tela. */
    private fun loadLut() {
        showLut()
        val name = settings.lut
        if (name.isEmpty()) return
        val wanted = key
        worker.execute {
            val result = runCatching { library.load(name) }
            main.post {
                if (key != wanted || settings.lut != name) return@post
                result.onSuccess {
                    lut = it
                    log("LUT: $name (${it.size} pontos)")
                    apply()
                }.onFailure {
                    warn("Não consegui abrir o LUT \"$name\": ${it.message}")
                    change(settings.copy(lut = ""), true)
                    showLut()
                }
            }
        }
    }

    fun importLuts(uris: List<Uri>) {
        worker.execute {
            val results = uris.map { uri -> runCatching { library.import(uri) } }
            main.post {
                val names = results.mapNotNull { it.getOrNull() }
                refreshLuts()
                names.lastOrNull()?.let { name ->
                    log("LUT importado: ${names.joinToString()}")
                    if (settings.lut == name) {
                        // mesmo nome, conteúdo novo
                        lut = null
                        loadLut()
                    } else {
                        chooseLut(name)
                    }
                }
                results.firstNotNullOfOrNull { it.exceptionOrNull() }
                    ?.let { warn("LUT não importado: ${it.message ?: "arquivo inválido"}") }
            }
        }
    }

    fun deleteLut() {
        val name = settings.lut
        if (name.isEmpty()) return
        library.delete(name)
        chooseLut("")
        refreshLuts()
    }

    // ---- guardar ----

    private fun save() {
        if (key.isEmpty()) return
        val s = settings
        val json = JSONObject()
            .put("ev", s.ev.toDouble()).put("saturation", s.saturation).put("vibrance", s.vibrance)
            .put("lut", s.lut).put("lutAmount", s.lutAmount)
            .put("focusDistance", s.focusDistance.toDouble())
            // a área travada não é guardada: ao reabrir, a cena já é outra
            .put("focus", (if (s.focus == FocusMode.AREA) FocusMode.AUTO else s.focus).name)
        s.iso?.let { json.put("iso", it) }
        s.shutter?.let { json.put("shutter", it) }
        s.aperture?.let { json.put("aperture", it.toDouble()) }
        saved.edit().putString("look.$key", json.toString()).apply()
    }

    private fun load(key: String): Settings = runCatching {
        val json = JSONObject(saved.getString("look.$key", null) ?: return Settings())
        Settings(
            ev = json.optDouble("ev", 0.0).toFloat(),
            iso = if (json.has("iso")) json.getInt("iso") else null,
            shutter = if (json.has("shutter")) json.getLong("shutter") else null,
            aperture = if (json.has("aperture")) json.getDouble("aperture").toFloat() else null,
            saturation = json.optInt("saturation"),
            vibrance = json.optInt("vibrance"),
            lut = json.optString("lut"),
            lutAmount = json.optInt("lutAmount", 100),
            focus = FocusMode.entries.firstOrNull { it.name == json.optString("focus") } ?: FocusMode.AUTO,
            focusDistance = json.optDouble("focusDistance", 0.0).toFloat(),
        )
    }.getOrDefault(Settings())

    fun release() {
        source?.onMetered = null
        source?.onFocus = null
        main.removeCallbacksAndMessages(null)
        worker.shutdown()
    }

    private companion object {
        const val MAX_EV = 3f
        const val DIGITAL_ISO = 400
        val SENSOR_CONTROLS = setOf(Control.ISO, Control.SHUTTER, Control.APERTURE)
        val ISOS = listOf(
            50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600,
            2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800
        )
        /** Obturador em 1/x: inclui 60, 120 e 240, que evitam cintilação na rede de 60 Hz do Brasil. */
        val SPEEDS = listOf(
            24, 25, 30, 40, 48, 50, 60, 80, 100, 120, 160, 200, 240, 320, 400, 500, 640, 800,
            1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 12000
        )
    }
}
