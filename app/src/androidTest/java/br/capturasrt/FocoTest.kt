package br.capturasrt

import android.graphics.Rect
import android.graphics.RectF
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Contas do foco: do toque na prévia ao ponto do sensor, e qual rosto acompanhar. */
@RunWith(AndroidJUnit4::class)
class FocoTest {
    private val sensor = Rect(0, 0, 4000, 3000) // 4:3; o vídeo usa a faixa de 375 a 2625

    private fun ponto(map: SensorMap, x: Float, y: Float) = map.around(x, y, 0.1f).let { it.centerX() to it.centerY() }

    @Test
    fun toqueViraPontoDoSensor() {
        // celular deitado para um lado e para o outro
        assertEquals(0, SensorMap.turn(90, 90, false))
        assertEquals(180, SensorMap.turn(90, 270, false))
        assertEquals(0, SensorMap.turn(270, 90, true))
        assertEquals(180, SensorMap.turn(270, 270, true))

        assertEquals(1000 to 937, ponto(SensorMap(sensor, 0, false), 0.25f, 0.25f).let { it.first to it.second })
        assertEquals(3000 to 2063, ponto(SensorMap(sensor, 180, false), 0.25f, 0.25f))
        // a frontal aparece espelhada
        assertEquals(3000 to 937, ponto(SensorMap(sensor, 0, true), 0.25f, 0.25f))
        // no canto, a área continua dentro do que aparece no vídeo
        assertEquals(Rect(0, 375, 400, 775), SensorMap(sensor, 0, false).around(0f, 0f, 0.1f))
    }

    @Test
    fun idaEVoltaDaNoMesmoLugar() {
        for (turn in listOf(0, 90, 180, 270)) for (mirrored in listOf(false, true)) {
            val map = SensorMap(sensor, turn, mirrored)
            val back = map.toPreview(map.around(0.3f, 0.6f, 0.05f))
            assertEquals("$turn $mirrored", 0.3f, back.centerX(), 0.002f)
            assertEquals("$turn $mirrored", 0.6f, back.centerY(), 0.002f)
        }
    }

    private fun rosto(x: Float, size: Float) = RectF(x - size / 2, 0.4f - size / 2, x + size / 2, 0.4f + size / 2)

    @Test
    fun continuaNaMesmaPessoa() {
        val tracker = FaceTracker()
        assertEquals("começa pelo maior", 1, tracker.update(listOf(rosto(0.2f, 0.1f), rosto(0.7f, 0.2f)), 0))
        // toque no menor: passa a segui-lo, mesmo mudando de ordem na lista
        val faces = listOf(rosto(0.2f, 0.1f), rosto(0.7f, 0.2f))
        assertFalse(tracker.pick(faces, 0.45f, 0.9f, 100))
        assertTrue(tracker.pick(faces, 0.21f, 0.4f, 100))
        assertEquals(1, tracker.update(listOf(rosto(0.7f, 0.2f), rosto(0.26f, 0.1f)), 200))
        // sumiu: não pula para a outra pessoa na hora
        assertEquals(-1, tracker.update(listOf(rosto(0.7f, 0.2f)), 300))
        assertFalse(tracker.lost)
        assertEquals("voltou", 0, tracker.update(listOf(rosto(0.3f, 0.1f), rosto(0.7f, 0.2f)), 1500))
        // sumiu de vez: segue quem ficou
        assertEquals(0, tracker.update(listOf(rosto(0.7f, 0.2f)), 6000))
    }
}
