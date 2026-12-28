package com.livetranslate.pro

import android.content.Context
import android.media.*
import android.os.Handler
import android.os.Looper
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class Line(val id: Long, val original: String = "", val translated: String = "")

object Captions {
    val lines = MutableStateFlow(listOf<Line>())
    val status = MutableStateFlow("")
}

class Cfg(c: Context) {
    val p = c.getSharedPreferences("t", Context.MODE_PRIVATE)
    fun s(k: String, d: String = "") = p.getString(k, d)!!
    fun b(k: String, d: Boolean) = p.getBoolean(k, d)
    fun f(k: String, d: Float) = p.getFloat(k, d)
    fun put(k: String, v: Any) = p.edit().apply {
        when (v) { is Boolean -> putBoolean(k, v); is Float -> putFloat(k, v); else -> putString(k, v.toString()) }
    }.apply()
}

private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()

/** One Live Translate session per audio source. */
class Translator(private val cfg: Cfg) {
    @Volatile private var ws: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var closed = false
    private val main = Handler(Looper.getMainLooper())
    private var retries = 0
    private var current = System.nanoTime()
    private var player: AudioTrack? = null

    fun connect() {
        if (closed) return
        Captions.status.value = "…"
        val req = runCatching {
            Request.Builder().url(cfg.s("server")).header("X-App-Secret", cfg.s("secret")).build()
        }.getOrElse { Captions.status.value = "Server URL?"; return }
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) = retry("${e.message}")
            override fun onResponse(call: Call, response: Response) {
                val token = response.use {
                    runCatching { JSONObject(it.body.string()).getString("token") }.getOrNull()
                } ?: return retry("Token HTTP ${response.code}")
                if (!closed) open(token)
            }
        })
    }

    private fun open(token: String) {
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage." +
            "v1beta.GenerativeService.BidiGenerateContentConstrained?access_token=$token"
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(setup()) }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(webSocket, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (webSocket === ws) retry("$code $reason")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) retry("${t.message}")
            }
        })
    }

    private fun setup(): String {
        val generation = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("translationConfig", JSONObject()
                .put("targetLanguageCode", cfg.s("lang", "ar"))
                .put("echoTargetLanguage", cfg.b("echoLang", false)))
        val s = JSONObject().put("model", "models/" + cfg.s("model", "gemini-4-live-translate"))
            .put("generationConfig", generation)
        val extra = listOf("السياق" to "context", "المصطلحات" to "glossary", "الأسلوب" to "style")
            .filter { cfg.s(it.second).isNotBlank() }
            .joinToString(" ") { "${it.first}: ${cfg.s(it.second)}." }
        if (extra.isNotEmpty()) s.put("systemInstruction",
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", extra))))
        return JSONObject().put("setup", s).toString()
    }

    private fun handle(socket: WebSocket, text: String) {
        if (socket !== ws || closed) return
        val m = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (m.has("setupComplete")) { ready = true; retries = 0; Captions.status.value = "✓" }
        if (m.has("goAway")) { ready = false; ws = null; socket.close(1000, null); connect(); return }
        val c = m.optJSONObject("serverContent") ?: return
        c.optJSONObject("inputTranscription")?.optString("text")?.let { add(it, "") }
        c.optJSONObject("outputTranscription")?.optString("text")?.let { add("", it) }
        val parts = c.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null && cfg.b("dub", false)) for (i in 0 until parts.length()) {
            val data = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data") ?: continue
            play(Base64.decode(data, Base64.DEFAULT))
        }
        if (c.optBoolean("turnComplete")) current = System.nanoTime()
    }

    private fun add(o: String, t: String) {
        val id = current
        var done = false
        Captions.lines.update { all ->
            val old = all.lastOrNull { it.id == id } ?: Line(id)
            val new = old.copy(original = old.original + o, translated = old.translated + t)
            done = new.translated.length > 80 && new.translated.trimEnd().lastOrNull() in listOf('.', '!', '?', '؟', '。')
            (all.filter { it.id != id } + new).takeLast(1000)
        }
        if (done) current = System.nanoTime()
    }

    // USAGE_ASSISTANT is not captured, so the dubbing does not loop back.
    @Synchronized private fun play(pcm: ByteArray) {
        if (closed) return
        val track = player ?: AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(96000).build().also { it.play(); player = it }
        track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    fun send(b: ByteArray, n: Int) {
        val socket = ws ?: return
        if (!ready || socket.queueSize() > 200_000) return
        val audio = JSONObject().put("data", Base64.encodeToString(b, 0, n, Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000")
        socket.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
    }

    private fun retry(why: String) {
        ready = false; ws = null
        if (closed) return
        Captions.status.value = why
        main.postDelayed({ connect() }, minOf(30_000L, 1000L shl minOf(retries++, 5)))
    }

    @Synchronized fun close() {
        closed = true
        main.removeCallbacksAndMessages(null)
        ws?.close(1000, null)
        player?.release(); player = null
    }
}
