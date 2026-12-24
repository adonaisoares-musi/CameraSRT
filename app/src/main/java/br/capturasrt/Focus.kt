package br.capturasrt

import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class FocusMode(val label: String) {
    /** Contínuo na cena toda. */
    AUTO("Auto"),
    /** Foca uma vez no ponto tocado e trava. */
    AREA("Área"),
    /** Contínuo no rosto escolhido, acompanhando a pessoa. */
    PERSON("Pessoa"),
    MANUAL("Manual"),
}

/** Ponto em fração da prévia (0 a 1); distância em dioptrias (1/metro, 0 é infinito). */
data class Focus(
    val mode: FocusMode = FocusMode.AUTO,
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val distance: Float = 0f,
    /** Muda a cada toque, para focar de novo mesmo no ponto anterior. */
    val touch: Int = 0,
)

data class FocusLimits(
    /** Distância mais próxima, em dioptrias; zero se não há foco manual. */
    val nearest: Float,
    /** A câmera sabe a distância em metros, e não só a posição da lente. */
    val metric: Boolean,
    val area: Boolean,
    /** Modo de detecção de rosto do Camera2, ou nulo se a câmera não detecta. */
    val faceMode: Int?,
) {
    fun allows(mode: FocusMode) = when (mode) {
        FocusMode.AUTO -> true
        FocusMode.AREA -> area
        FocusMode.PERSON -> area && faceMode != null
        FocusMode.MANUAL -> nearest > 0f
    }
}

enum class FocusState { SEARCHING, LOCKED, FAILED }

/** Rostos em fração da prévia; [target] é o índice do acompanhado, ou -1. */
class FocusInfo(val state: FocusState, val faces: List<RectF>, val target: Int)

/**
 * Converte entre a prévia 16:9 e as coordenadas do sensor.
 * [turn] é quanto a imagem do sensor gira, no sentido horário, para aparecer em pé.
 */
class SensorMap(area: Rect, private val turn: Int, private val mirrored: Boolean) {
    /** Parte do sensor que aparece no vídeo: o centro, cortado em 16:9. */
    private val visible: Rect

    init {
        val width = minOf(area.width(), area.height() * 16 / 9)
        val height = minOf(area.height(), area.width() * 9 / 16)
        val left = area.left + (area.width() - width) / 2
        val top = area.top + (area.height() - height) / 2
        visible = Rect(left, top, left + width, top + height)
    }

    /** Área do sensor em volta de um ponto da prévia; [size] é a fração da largura do vídeo. */
    fun around(x: Float, y: Float, size: Float): Rect {
        val (u, v) = turned(x, y)
        val half = (visible.width() * size / 2).roundToInt()
        val cx = (visible.left + u * visible.width()).roundToInt().coerceIn(visible.left + half, visible.right - half)
        val cy = (visible.top + v * visible.height()).roundToInt().coerceIn(visible.top + half, visible.bottom - half)
        return Rect(cx - half, cy - half, cx + half, cy + half)
    }

    private fun turned(x: Float, y: Float): Pair<Float, Float> {
        val u = if (mirrored) 1 - x else x
        return when (turn) {
            90 -> y to 1 - u
            180 -> 1 - u to 1 - y
            270 -> 1 - y to u
            else -> u to y
        }
    }

    fun toPreview(rect: Rect): RectF {
        val a = back(rect.left, rect.top)
        val b = back(rect.right, rect.bottom)
        return RectF(minOf(a.first, b.first), minOf(a.second, b.second), maxOf(a.first, b.first), maxOf(a.second, b.second))
    }

    private fun back(sx: Int, sy: Int): Pair<Float, Float> {
        val u = (sx - visible.left) / visible.width().toFloat()
        val v = (sy - visible.top) / visible.height().toFloat()
        val (x, y) = when (turn) {
            90 -> 1 - v to u
            180 -> 1 - u to 1 - v
            270 -> v to 1 - u
            else -> u to v
        }
        return (if (mirrored) 1 - x else x) to y
    }

    /** Recorta a área de um rosto ao que o sensor aceita. */
    fun clip(rect: Rect) = Rect(rect).apply { if (!intersect(visible)) set(visible) }

    companion object {
        fun turn(sensorOrientation: Int, displayDegrees: Int, front: Boolean) =
            (sensorOrientation + (if (front) displayDegrees else -displayDegrees) + 360) % 360
    }
}

/** Mantém o foco na mesma pessoa de um quadro para o outro, pela posição do rosto. */
class FaceTracker {
    private var last: RectF? = null
    private var lastSeen = 0L

    fun reset() {
        last = null
    }

    /** Escolhe o rosto tocado; falso se não havia rosto ali. */
    fun pick(faces: List<RectF>, x: Float, y: Float, now: Long): Boolean {
        val face = faces.filter {
            val slack = it.width() * 0.4f
            x in it.left - slack..it.right + slack && y in it.top - slack..it.bottom + slack
        }.minByOrNull { hypot(it.centerX() - x, it.centerY() - y) } ?: return false
        last = face
        lastSeen = now
        return true
    }

    /** Índice da pessoa acompanhada, ou -1 enquanto ela não aparece. */
    fun update(faces: List<RectF>, now: Long): Int {
        // sumiu há tempo demais: passa a valer o maior rosto em cena
        if (last != null && now - lastSeen > FORGET_MS) last = null
        val previous = last
        val face = if (previous == null) {
            faces.maxByOrNull { it.width() * it.height() }
        } else {
            // longe demais é outra pessoa, não a mesma que andou
            val reach = maxOf(previous.width() * 1.5f, 0.12f)
            faces.map { it to hypot(it.centerX() - previous.centerX(), it.centerY() - previous.centerY()) }
                .filter { it.second <= reach }.minByOrNull { it.second }?.first
        } ?: return -1
        last = face
        lastSeen = now
        return faces.indexOf(face)
    }

    val lost get() = last == null

    private companion object {
        const val FORGET_MS = 2500
    }
}
