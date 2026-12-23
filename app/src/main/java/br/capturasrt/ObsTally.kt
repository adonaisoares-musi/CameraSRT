package br.capturasrt

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

enum class TallyState { OFF, PREVIEW, PROGRAM }

/**
 * Tally pelo obs-websocket 5 (embutido no OBS 28+). Consulta algumas vezes por segundo se a fonte
 * está no programa ou na cena de preview. Os avisos chegam numa thread própria.
 */
class ObsTally(
    private val host: String,
    private val obsPort: Int,
    private val password: String,
    private val typedName: String,
    private val srtPort: Int,
    private val onState: (TallyState) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    private class Session {
        lateinit var socket: WebSocket
        val identified = CompletableFuture<Boolean>()
        @Volatile var closed = false
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .build()
    private val pending = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    @Volatile private var running = false
    @Volatile private var session: Session? = null
    private var thread: Thread? = null
    private var nextId = 0
    private var lastState = TallyState.OFF
    private var lastMessage = ""

    fun start() {
        running = true
        thread = Thread(::loop, "obs-tally").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        session?.socket?.cancel()
        client.dispatcher.executorService.shutdown()
    }

    private fun loop() {
        var source = typedName
        while (running) {
            try {
                if (session?.closed != false) {
                    publish(TallyState.OFF)
                    connect()
                }
                if (source.isEmpty()) source = detectSource()
                publish(readState(source))
                say("Tally: acompanhando \"$source\"")
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                publish(TallyState.OFF)
                say("Tally: ${e.message}")
                session?.socket?.cancel()
                session = null
                source = typedName
                try {
                    Thread.sleep(3000)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun publish(state: TallyState) {
        if (state != lastState && running) {
            lastState = state
            onState(state)
        }
    }

    private fun say(message: String) {
        if (message != lastMessage && running) {
            lastMessage = message
            onMessage(message)
        }
    }

    private fun connect() {
        val current = Session()
        val request = Request.Builder().url("ws://$host:$obsPort").build()
        current.socket = client.newWebSocket(request, listener(current))
        session = current
        try {
            current.identified.get(5, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw IOException(e.cause?.message)
        } catch (e: TimeoutException) {
            throw IOException("o OBS não respondeu em $host:$obsPort.")
        }
    }

    private fun listener(current: Session) = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = JSONObject(text)
            val data = message.getJSONObject("d")
            when (message.getInt("op")) {
                0 -> webSocket.send(identify(data).toString())
                2 -> current.identified.complete(true)
                7 -> pending.remove(data.getString("requestId"))?.complete(data)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            fail(current, if (code == 4009) "senha do WebSocket incorreta." else "o OBS fechou a conexão ($code).")
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            fail(current, "sem conexão com o WebSocket do OBS (${t.message}).")
        }
    }

    private fun fail(current: Session, reason: String) {
        if (current.closed) return
        current.closed = true
        current.identified.completeExceptionally(IOException(reason))
        pending.values.forEach { it.completeExceptionally(IOException(reason)) }
        pending.clear()
    }

    private fun identify(hello: JSONObject): JSONObject {
        val data = JSONObject().put("rpcVersion", 1).put("eventSubscriptions", 0)
        hello.optJSONObject("authentication")?.let {
            val secret = (password + it.getString("salt")).encodeUtf8().sha256().base64()
            data.put("authentication", (secret + it.getString("challenge")).encodeUtf8().sha256().base64())
        }
        return JSONObject().put("op", 1).put("d", data)
    }

    private fun request(type: String, data: JSONObject = JSONObject()): JSONObject {
        val current = session ?: throw IOException("sem conexão.")
        val id = (++nextId).toString()
        val future = CompletableFuture<JSONObject>()
        pending[id] = future
        val body = JSONObject().put("op", 6).put(
            "d", JSONObject().put("requestType", type).put("requestId", id).put("requestData", data)
        )
        val reply = try {
            if (!current.socket.send(body.toString())) throw IOException("conexão perdida.")
            future.get(3, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw IOException(e.cause?.message)
        } catch (e: TimeoutException) {
            throw IOException("o OBS demorou para responder.")
        } finally {
            pending.remove(id)
        }
        val result = reply.getJSONObject("requestStatus")
        if (!result.getBoolean("result")) throw IOException(result.optString("comment", "pedido recusado ($type)."))
        return reply.optJSONObject("responseData") ?: JSONObject()
    }

    /** Sem nome informado: procura a Fonte de mídia que escuta na porta SRT do app. */
    private fun detectSource(): String {
        val inputs = request("GetInputList", JSONObject().put("inputKind", "ffmpeg_source"))
            .optJSONArray("inputs") ?: JSONArray()
        val names = (0 until inputs.length()).map { inputs.getJSONObject(it).getString("inputName") }
        val match = names.firstOrNull { name ->
            val address = request("GetInputSettings", JSONObject().put("inputName", name))
                .optJSONObject("inputSettings")?.optString("input").orEmpty()
            address.startsWith("srt://") && Regex(":$srtPort(\\D|$)").containsMatchIn(address)
        }
        return match ?: names.singleOrNull()
            ?: throw IOException("não achei a fonte SRT. Informe o nome dela no menu.")
    }

    private fun readState(name: String): TallyState {
        val active = request("GetSourceActive", JSONObject().put("sourceName", name))
        if (active.optBoolean("videoActive")) return TallyState.PROGRAM
        if (!request("GetStudioModeEnabled").optBoolean("studioModeEnabled")) return TallyState.OFF
        val preview = request("GetCurrentPreviewScene")
        val scene = preview.optString("sceneName").ifEmpty { preview.optString("currentPreviewSceneName") }
        return if (scene == name || sceneContains(scene, name, "GetSceneItemList", 0)) TallyState.PREVIEW
        else TallyState.OFF
    }

    private fun sceneContains(scene: String, name: String, type: String, depth: Int): Boolean {
        if (depth > 4) return false
        val items = request(type, JSONObject().put("sceneName", scene)).optJSONArray("sceneItems") ?: return false
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (!item.optBoolean("sceneItemEnabled", true)) continue
            val source = item.optString("sourceName")
            if (source == name) return true
            val inside = when {
                item.optBoolean("isGroup") -> sceneContains(source, name, "GetGroupSceneItemList", depth + 1)
                item.optString("sourceType") == "OBS_SOURCE_TYPE_SCENE" ->
                    sceneContains(source, name, "GetSceneItemList", depth + 1)
                else -> false
            }
            if (inside) return true
        }
        return false
    }
}
