package br.capturasrt

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pedro.encoder.input.sources.video.BitmapSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** No emulador, 10.0.2.2 é o computador que roda o ffmpeg recebendo o SRT (ver ci/teste.sh). */
@RunWith(AndroidJUnit4::class)
class TransmissaoTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @After
    fun cleanup() {
        MainActivity.testSource = null
    }

    @Test
    fun transmiteSemAudioComTelasEReinicio() {
        abrir(port = 9000, audio = false).use { app ->
            shot("1-parado")
            app.onActivity { it.screen.menuButton.performClick() }
            assertTrue(app.read { it.screen.isMenuOpen })
            shot("2-menu")
            app.onActivity { it.screen.scrim.performClick() }
            assertFalse(app.read { it.screen.isMenuOpen })

            app.tapRec()
            app.waitState(LiveState.LIVE)
            Thread.sleep(8000)
            shot("3-ao-vivo")
            app.onActivity {
                it.screen.tally.isChecked = true
                it.onTally(TallyState.PREVIEW)
            }
            shot("4-tally-preview")
            app.onActivity { it.onTally(TallyState.PROGRAM) }
            shot("5-tally-programa")
            app.onActivity { it.screen.tally.isChecked = false }

            app.tapRec()
            app.waitState(LiveState.IDLE)
            Thread.sleep(2000)
            // segunda transmissão sem fechar o app
            app.tapRec()
            app.waitState(LiveState.LIVE)
            Thread.sleep(7000)
            app.tapRec()
            app.waitState(LiveState.IDLE)
        }
    }

    @Test
    fun transmiteComAudio() {
        abrir(port = 9001, audio = true).use { app ->
            app.tapRec()
            app.waitState(LiveState.LIVE)
            Thread.sleep(10000)
            app.tapRec()
            app.waitState(LiveState.IDLE)
        }
    }

    @Test
    fun semServidorMostraOMotivoNaTela() {
        abrir(port = 9999, audio = false).use { app ->
            app.tapRec()
            waitFor("aviso de falta de resposta") { app.status().contains("Sem resposta") }
            assertEquals(LiveState.CONNECTING, app.read { it.state })
            shot("6-sem-resposta")
            app.tapRec()
            app.waitState(LiveState.IDLE)
        }
    }

    private fun abrir(port: Int, audio: Boolean): ActivityScenario<MainActivity> {
        context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit().clear()
            .putString("ip", "10.0.2.2")
            .putString("port", port.toString())
            .putBoolean("audio", audio)
            .commit()
        MainActivity.testSource = { BitmapSource(testImage()) }
        val app = ActivityScenario.launch(MainActivity::class.java)
        Thread.sleep(2000)
        return app
    }

    private fun testImage(): Bitmap {
        val bitmap = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        listOf(Color.GRAY, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.BLUE)
            .forEachIndexed { i, color ->
                paint.color = color
                canvas.drawRect(i * 320f, 0f, (i + 1) * 320f, 1080f, paint)
            }
        paint.color = Color.BLACK
        paint.textSize = 160f
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("IMAGEM DE TESTE", 960f, 600f, paint)
        return bitmap
    }

    private fun <T> ActivityScenario<MainActivity>.read(block: (MainActivity) -> T): T {
        val result = arrayOfNulls<Any>(1)
        onActivity { result[0] = block(it) }
        @Suppress("UNCHECKED_CAST")
        return result[0] as T
    }

    private fun ActivityScenario<MainActivity>.status(): String = read { it.screen.status.text.toString() }

    private fun ActivityScenario<MainActivity>.tapRec() {
        waitFor("botão REC habilitado") { read { it.screen.rec.isEnabled } }
        onActivity { it.screen.rec.performClick() }
    }

    private fun ActivityScenario<MainActivity>.waitState(wanted: LiveState) {
        try {
            waitFor("estado $wanted") { read { it.state } == wanted }
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; na tela: ${status()}")
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 45_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("Tempo esgotado esperando $what")
            Thread.sleep(200)
        }
    }

    private fun shot(name: String) {
        Thread.sleep(1500)
        val full = instrumentation.uiAutomation.takeScreenshot() ?: return
        val small = Bitmap.createScaledBitmap(full, 1000, full.height * 1000 / full.width, true)
        val folder = File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(folder, "$name.jpg").outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 55, it) }
    }
}
