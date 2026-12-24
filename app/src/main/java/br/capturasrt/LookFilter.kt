package br.capturasrt

import android.content.Context
import android.opengl.GLES20
import com.pedro.encoder.input.gl.render.filters.BaseFilterRender
import com.pedro.encoder.utils.gl.GlUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/** Correção aplicada pela placa de vídeo, igual para todas as fontes. */
data class Look(
    /** Exposição em pontos (EV): +1 dobra a luz. */
    val ev: Float = 0f,
    /** Multiplicador da saturação: 0 é preto e branco, 1 não muda. */
    val saturation: Float = 1f,
    /** De -1 a 1: age mais nas cores apagadas do que nas que já são fortes. */
    val vibrance: Float = 0f,
    val lut: Lut? = null,
    val lutAmount: Float = 1f,
) {
    val neutral get() = ev == 0f && saturation == 1f && vibrance == 0f && (lut == null || lutAmount == 0f)
}

/** Filtro de imagem que vai tanto para a prévia quanto para a transmissão. */
class LookFilter(@Volatile var look: Look) : BaseFilterRender() {

    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        // x, y, u, v
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
    }
    private var program = 0
    private var position = 0
    private var coordinate = 0
    private val lutTexture = IntArray(1)
    private var loadedLut: Lut? = null

    override fun initGlFilter(context: Context) {
        program = GlUtil.createProgram(VERTEX, FRAGMENT)
        position = GLES20.glGetAttribLocation(program, "aPosition")
        coordinate = GLES20.glGetAttribLocation(program, "aCoordinate")
        lutTexture[0] = 0
        loadedLut = null
    }

    override fun drawFilter() {
        val now = look
        GLES20.glUseProgram(program)
        quad.position(0)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(position)
        quad.position(2)
        GLES20.glVertexAttribPointer(coordinate, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(coordinate)

        // a luz dobra a cada ponto; o vídeo guarda a luz com gama de cerca de 2,2
        GLES20.glUniform1f(uniform("uGain"), 2f.pow(now.ev / GAMMA))
        GLES20.glUniform1f(uniform("uSaturation"), now.saturation)
        GLES20.glUniform1f(uniform("uVibrance"), now.vibrance)

        val lut = now.lut
        GLES20.glUniform1f(uniform("uLutAmount"), if (lut == null) 0f else now.lutAmount)
        if (lut != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            if (lut !== loadedLut) upload(lut) else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexture[0])
            GLES20.glUniform3f(uniform("uLutGrid"), lut.size.toFloat(), lut.columns.toFloat(), lut.rows.toFloat())
            GLES20.glUniform3fv(uniform("uLutMin"), 1, lut.min, 0)
            GLES20.glUniform3fv(uniform("uLutMax"), 1, lut.max, 0)
        }
        GLES20.glUniform1i(uniform("uLut"), 1)
        GLES20.glUniform1i(uniform("uImage"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousTexId)
    }

    private fun uniform(name: String) = GLES20.glGetUniformLocation(program, name)

    private fun upload(lut: Lut) {
        if (lutTexture[0] == 0) GLES20.glGenTextures(1, lutTexture, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexture[0])
        for (filter in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, filter, GLES20.GL_LINEAR)
        }
        for (wrap in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, wrap, GLES20.GL_CLAMP_TO_EDGE)
        }
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lut.width, lut.height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lut.pixels.duplicate().apply { position(0) }
        )
        loadedLut = lut
    }

    override fun disableResources() {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GlUtil.disableResources(position, coordinate)
    }

    override fun release() {
        GLES20.glDeleteProgram(program)
        if (lutTexture[0] != 0) GLES20.glDeleteTextures(1, lutTexture, 0)
        lutTexture[0] = 0
        loadedLut = null
    }

    companion object {
        const val GAMMA = 2.2f

        private const val VERTEX = """
            attribute vec4 aPosition;
            attribute vec2 aCoordinate;
            varying vec2 vCoordinate;
            void main() {
                gl_Position = vec4(aPosition.xy, 0.0, 1.0);
                vCoordinate = aCoordinate;
            }
        """

        // Ordem: exposição, LUT, saturação e vibração. Assim a exposição corrige a imagem antes
        // de o LUT convertê-la, e as cores são ajustadas sobre o resultado do LUT.
        private const val FRAGMENT = """
            precision highp float;
            varying vec2 vCoordinate;
            uniform sampler2D uImage;
            uniform sampler2D uLut;
            uniform float uGain;
            uniform float uSaturation;
            uniform float uVibrance;
            uniform float uLutAmount;
            uniform vec3 uLutGrid;
            uniform vec3 uLutMin;
            uniform vec3 uLutMax;

            vec3 slice(vec2 redGreen, float blue) {
                float row = floor(blue / uLutGrid.y + 0.001);
                float column = blue - row * uLutGrid.y;
                vec2 point = vec2(column, row) * uLutGrid.x + redGreen + 0.5;
                return texture2D(uLut, point / (uLutGrid.yz * uLutGrid.x)).rgb;
            }

            void main() {
                vec3 color = clamp(texture2D(uImage, vCoordinate).rgb * uGain, 0.0, 1.0);
                if (uLutAmount > 0.0) {
                    float last = uLutGrid.x - 1.0;
                    vec3 cell = clamp((color - uLutMin) / (uLutMax - uLutMin), 0.0, 1.0) * last;
                    float low = floor(cell.b);
                    float high = min(low + 1.0, last);
                    vec3 graded = mix(slice(cell.rg, low), slice(cell.rg, high), cell.b - low);
                    color = mix(color, graded, uLutAmount);
                }
                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                float strength = max(color.r, max(color.g, color.b)) - min(color.r, min(color.g, color.b));
                float amount = uSaturation * (1.0 + uVibrance * (1.0 - strength));
                gl_FragColor = vec4(clamp(mix(vec3(luma), color, amount), 0.0, 1.0), 1.0);
            }
        """
    }
}
