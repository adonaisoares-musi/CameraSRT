package br.capturasrt

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedReader
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.StringTokenizer
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * LUT 3D pronto para a placa de vídeo: cada fatia de azul é um quadrado (vermelho na horizontal,
 * verde na vertical), e as fatias ficam lado a lado numa única textura.
 */
class Lut(val name: String, val size: Int, colors: FloatArray, val min: FloatArray, val max: FloatArray) {
    val columns = ceil(sqrt(size.toDouble())).toInt()
    val rows = (size + columns - 1) / columns
    val width = columns * size
    val height = rows * size
    val pixels: ByteBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())

    init {
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            val from = (r + size * (g + size * b)) * 3
            val x = b % columns * size + r
            val y = b / columns * size + g
            val to = (y * width + x) * 4
            for (i in 0..2) pixels.put(to + i, (colors[from + i].coerceIn(0f, 1f) * 255).roundToInt().toByte())
            pixels.put(to + 3, -1)
        }
    }

    companion object {
        private const val MAX_SIZE = 129
        /** Tamanho do cubo em que um LUT 1D é convertido. */
        private const val FROM_1D = 65

        /** Lê o formato .cube (Resolve, Blackmagic, Premiere…), 3D ou 1D. */
        fun parse(name: String, reader: BufferedReader): Lut {
            var size = 0
            var is3d = true
            var values = FloatArray(0)
            var count = 0
            val min = floatArrayOf(0f, 0f, 0f)
            val max = floatArrayOf(1f, 1f, 1f)
            reader.forEachLine { raw ->
                val line = raw.trim().trimStart('\uFEFF')
                if (line.isEmpty() || line[0] == '#') return@forEachLine
                val parts = StringTokenizer(line)
                val first = parts.nextToken()
                fun number() = requireNotNull(parts.nextToken().toFloatOrNull()?.takeIf { it.isFinite() }) { "número inválido" }
                when (first.uppercase()) {
                    "TITLE" -> {}
                    "LUT_3D_SIZE", "LUT_1D_SIZE" -> {
                        is3d = first.uppercase() == "LUT_3D_SIZE"
                        size = number().toInt()
                        require(size in 2..(if (is3d) MAX_SIZE else 65536)) { "tamanho $size não suportado" }
                        values = FloatArray((if (is3d) size * size * size else size) * 3)
                    }
                    "DOMAIN_MIN" -> for (i in 0..2) min[i] = number()
                    "DOMAIN_MAX" -> for (i in 0..2) max[i] = number()
                    "LUT_3D_INPUT_RANGE", "LUT_1D_INPUT_RANGE" -> {
                        min.fill(number())
                        max.fill(number())
                    }
                    else -> {
                        val red = requireNotNull(first.toFloatOrNull()) { "não é um arquivo .cube" }
                        require(count + 3 <= values.size) { "não é um arquivo .cube" }
                        values[count++] = red
                        values[count++] = number()
                        values[count++] = number()
                    }
                }
            }
            require(size > 0 && count == values.size) { "arquivo incompleto" }
            require((0..2).all { max[it] > min[it] }) { "intervalo de entrada inválido" }
            return if (is3d) Lut(name, size, values, min, max) else Lut(name, FROM_1D, cube(values, size), min, max)
        }

        private fun cube(curve: FloatArray, points: Int): FloatArray {
            fun at(channel: Int, step: Int): Float {
                val position = step / (FROM_1D - 1f) * (points - 1)
                val low = position.toInt().coerceAtMost(points - 2)
                val a = curve[low * 3 + channel]
                return a + (curve[(low + 1) * 3 + channel] - a) * (position - low)
            }
            val out = FloatArray(FROM_1D * FROM_1D * FROM_1D * 3)
            var i = 0
            for (b in 0 until FROM_1D) for (g in 0 until FROM_1D) for (r in 0 until FROM_1D) {
                out[i++] = at(0, r)
                out[i++] = at(1, g)
                out[i++] = at(2, b)
            }
            return out
        }
    }
}

/** LUTs importados; ficam copiados dentro do app. Não chamar na thread da tela, exceto [names]. */
class LutLibrary(private val context: Context) {
    private val folder = File(context.filesDir, "luts").apply { mkdirs() }

    private fun file(name: String) = File(folder, "$name.cube")

    fun names(): List<String> = folder.listFiles().orEmpty()
        .filter { it.extension == "cube" }.map { it.nameWithoutExtension }.sortedBy { it.lowercase() }

    fun load(name: String): Lut = file(name).bufferedReader().use { Lut.parse(name, it) }

    fun delete(name: String) {
        file(name).delete()
    }

    /** Copia e confere o arquivo; devolve o nome com que ficou guardado. */
    fun import(uri: Uri): String {
        val name = displayName(uri).removeSuffix(".cube").removeSuffix(".CUBE")
            .replace(Regex("[/\\\\\\p{Cntrl}]"), "_").trim('.', ' ').take(80).ifEmpty { "LUT" }
        val temporary = File(folder, "importando.tmp")
        try {
            val input = requireNotNull(context.contentResolver.openInputStream(uri)) { "não consegui abrir o arquivo" }
            input.use { from ->
                temporary.outputStream().use { to ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = from.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_BYTES) { "arquivo grande demais" }
                        to.write(buffer, 0, read)
                    }
                }
            }
            temporary.bufferedReader().use { Lut.parse(name, it) }
            check(temporary.renameTo(file(name))) { "não consegui guardar o arquivo" }
            return name
        } finally {
            temporary.delete()
        }
    }

    private fun displayName(uri: Uri): String {
        val shown = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        return shown ?: uri.lastPathSegment?.substringAfterLast('/') ?: "LUT"
    }

    private companion object {
        const val MAX_BYTES = 100L * 1024 * 1024
    }
}
