package app.rly3h.voxwk.translate

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import app.rly3h.voxwk.audio.AudioInput
import app.rly3h.voxwk.audio.CaptureFormat
import app.rly3h.voxwk.audio.CapturePurpose
import app.rly3h.voxwk.audio.ONLINE_CHUNK_MS
import app.rly3h.voxwk.audio.SAMPLE_RATE_16K
import app.rly3h.voxwk.data.AppSettings
import app.rly3h.voxwk.lang.Language
import app.rly3h.voxwk.lang.OnlineProvider
import app.rly3h.voxwk.lang.onlineCode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * Online engine: Gemini Live Translate speech-to-speech translation over the
 * BidiGenerateContent WebSocket.
 *
 * Flow: open `wss://…/BidiGenerateContent?key=<apiKey>` → send a `setup` frame
 * pinning the translation target → on `setupComplete`, push continuous 16 kHz
 * PCM16 mic audio (`realtimeInput.audio`) → receive `serverContent` with input/
 * output transcription (rendered into one turn row) and translated audio
 * (24 kHz PCM16, played via AudioTrack). The model detects the source language;
 * we only pin the target ([target]). Mic audio comes from [input]; [apiKey] and
 * [settings] are the values the caller resolved at session start, except [autoSpeak], which is
 * read live so muting takes effect mid-session. [source] only
 * labels the turns (null = not known up front).
 */
internal class GeminiTranslator(
  private val context: Context,
  private val apiKey: String,
  private val settings: AppSettings,
  private val autoSpeak: () -> Boolean,
  private val target: Language,
  private val input: AudioInput,
  private val source: Language? = null,
  // false: mic audio arrives through feed() from a capture owned by the caller.
  private val ownCapture: Boolean = true,
  // non-null: decoded 24 kHz PCM goes here instead of the engine's own RealtimeAudioSink.
  private val audioOut: ((ByteArray) -> Unit)? = null,
) : FeedableTranslator {
  override val inputSampleRate: Int = SAMPLE_RATE_16K

  private val running = AtomicBoolean(false)

  @Volatile private var webSocket: WebSocket? = null
  @Volatile private var failure: String? = null
  @Volatile private var lastAudioSentMs = 0L
  // Completes on `setupComplete` (true) or a failed open (false). Capture buffers
  // audio until then so it isn't sent before the session is configured.
  private val ready = CompletableDeferred<Boolean>()
  private val preConnect = PreConnectAudioBuffer(SAMPLE_RATE_16K * 2 * PRE_CONNECT_MS / 1000)
  private val finished = CompletableDeferred<Unit>()

  // Fixed direction for the session: target language is pinned, source auto-detected.
  private val targetCode = onlineCode(OnlineProvider.GEMINI, target)
    ?: throw IllegalArgumentException("Gemini cannot translate into ${target.code}")

  private val audio = RealtimeAudioSink(
    autoSpeak = autoSpeak,
    outputTypes = { mediaOutputTypes(context) },
  )

  private val json = Json { ignoreUnknownKeys = true }

  override fun start(scope: CoroutineScope, callbacks: TranslatorCallbacks) {
    running.set(true)
    val cb = callbacks
    // Gemini Live streams without end-of-turn signals; split on sentence punctuation.
    val sink = RealtimeTurnAssembler(source, target, cb, splitOnSentenceEnd = true, onTurnEnd = audio::endTurn)
    scope.launch(Dispatchers.IO) {
      try {
        // Start the mic before connecting so speech during "Connecting…" is
        // buffered; teardown() stops it if the connect fails.
        if (ownCapture) launch(Dispatchers.IO) { captureLoop(cb) }
        cb.onStatus(EngineStatus.Connecting)

        val client = OkHttpClient.Builder()
          .pingInterval(20, TimeUnit.SECONDS)
          .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived stream
          .build()
        val request = Request.Builder()
          .url("${GeminiLive.WS_URL}?key=$apiKey")
          .build()
        webSocket = client.newWebSocket(request, listener(cb, sink))

        val idleGapMs = settings.onlineIdleGapMs.toLong()
        if (audioOut == null) launch(Dispatchers.IO) { audio.playbackLoop() }
        launch(Dispatchers.IO) { idleWatchdog(sink, idleGapMs) }
        launch(Dispatchers.IO) { keepAliveLoop() }

        finished.await()
        cb.onFinished(failure)
      } catch (e: Throwable) {
        cb.onFinished(e.message ?: e.toString())
      } finally {
        teardown()
      }
    }
  }

  override fun stop() {
    if (!running.compareAndSet(true, false)) return
    runCatching { webSocket?.close(1000, "client stop") }
    // Give the socket a moment to flush trailing deltas, then unblock start().
    if (!finished.isCompleted) finished.complete(Unit)
  }

  // --- WebSocket events ---

  private fun listener(cb: TranslatorCallbacks, sink: RealtimeTurnAssembler) = object : WebSocketListener() {
    override fun onOpen(ws: WebSocket, response: Response) {
      ws.send(GeminiLive.setupMessage(targetCode))
    }

    // The Live API delivers its JSON responses as binary frames; OkHttp routes
    // those here, not to the String overload. Decode and feed the same handler.
    override fun onMessage(ws: WebSocket, bytes: ByteString) {
      handleEvent(bytes.utf8(), cb, sink)
    }

    override fun onMessage(ws: WebSocket, text: String) {
      handleEvent(text, cb, sink)
    }

    override fun onClosing(ws: WebSocket, code: Int, reason: String) {
      // Gemini reports fatal setup/quota errors via the close frame.
      if (running.get() && code != 1000 && reason.isNotBlank()) failure = reason
      sink.finalize()
      if (!ready.isCompleted) ready.complete(false)
      if (!finished.isCompleted) finished.complete(Unit)
    }

    override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
      // A failed WS upgrade carries the server's reason (bad model/key/quota) in
      // the HTTP response, not the throwable — surface the code + body snippet.
      val http = response?.let { resp ->
        val body = runCatching { resp.body.string() }.getOrNull().orEmpty().take(300)
        "HTTP ${resp.code}${if (body.isNotBlank()) ": $body" else ""}"
      }
      val detail = http ?: t.message ?: t.toString()
      Log.e(TAG, "WebSocket failure: $detail", t)
      if (running.get()) failure = detail
      if (!ready.isCompleted) ready.complete(false)
      if (!finished.isCompleted) finished.complete(Unit)
    }
  }

  private fun handleEvent(text: String, cb: TranslatorCallbacks, sink: RealtimeTurnAssembler) {
    val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
    if (obj.containsKey("setupComplete")) {
      cb.onStatus(EngineStatus.Listening)
      lastAudioSentMs = SystemClock.elapsedRealtime()
      if (!ready.isCompleted) ready.complete(true)
      return
    }
    (obj["serverContent"] as? JsonObject)?.let { handleServerContent(it, sink) }
  }

  private fun handleServerContent(content: JsonObject, sink: RealtimeTurnAssembler) {
    (content["inputTranscription"] as? JsonObject)?.let {
      sink.sourceDelta(textOf(it), detectedLang = langOf(it))
    }
    (content["outputTranscription"] as? JsonObject)?.let {
      sink.targetDelta(textOf(it))
    }
    // A server event can carry multiple parts at once — drain audio from all of them.
    (content["modelTurn"] as? JsonObject)?.get("parts")?.let { parts ->
      runCatching { parts.jsonArray }.getOrNull()?.forEach { part ->
        val data = (part as? JsonObject)?.get("inlineData")?.jsonObject
          ?.get("data")?.jsonPrimitive?.contentOrNull
        if (data != null) {
          val out = audioOut
          if (out == null) audio.enqueueBase64(data) else decodePcmBase64(data)?.let(out)
        }
      }
    }
    if (content["turnComplete"]?.jsonPrimitive?.booleanOrNull == true) sink.finalize()
  }

  private fun textOf(obj: JsonObject): String = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()

  private fun langOf(obj: JsonObject): String = obj["languageCode"]?.jsonPrimitive?.contentOrNull.orEmpty()

  // No `turnComplete` for a while after the last delta → close the open turn.
  private suspend fun idleWatchdog(sink: RealtimeTurnAssembler, idleGapMs: Long) {
    while (running.get()) {
      kotlinx.coroutines.delay(IDLE_POLL_MS)
      sink.finalizeIfIdle(idleGapMs)
    }
  }

  // The server closes a session that gets no client message for 120 s, and WebSocket pings do not
  // count. The unselected direction of an online Conversation is fed nothing, so send it a silent
  // chunk now and then.
  private suspend fun keepAliveLoop() {
    while (running.get()) {
      kotlinx.coroutines.delay(KEEP_ALIVE_POLL_MS)
      if (!ready.isCompleted || SystemClock.elapsedRealtime() - lastAudioSentMs < KEEP_ALIVE_MS) continue
      webSocket?.let { sendAudio(it, ByteArray(onlineChunkBytes(SAMPLE_RATE_16K))) }
    }
  }

  // --- Audio in (16 kHz PCM16, the Live API's native input rate) ---

  private fun captureLoop(cb: TranslatorCallbacks) {
    try {
      input.capture(CaptureFormat(SAMPLE_RATE_16K, ONLINE_CHUNK_MS, CapturePurpose.COMMUNICATION), running) { chunk ->
        feed(chunk)
      }
    } catch (e: Throwable) {
      if (running.get()) cb.onStatus(EngineStatus.Failed(EngineStatus.Stage.MIC, e.message))
    }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  override fun feed(chunk: ByteArray) {
    if (!running.get()) return
    val ws = webSocket
    val gate = if (ready.isCompleted) ready.getCompleted() else null
    if (gate == false) return // session is ending
    // `webSocket` is assigned after newWebSocket() returns and can lag the events.
    if (gate == null || ws == null) {
      preConnect.offer(chunk)
      return
    }
    preConnect.drain().forEach { sendAudio(ws, it) }
    sendAudio(ws, chunk)
  }

  private fun sendAudio(ws: WebSocket, chunk: ByteArray) {
    // Drop audio rather than build an unbounded send queue on a stalled link.
    if (ws.queueSize() > MAX_WS_QUEUE_BYTES) return
    val b64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
    lastAudioSentMs = SystemClock.elapsedRealtime()
    ws.send("""{"realtimeInput":{"audio":{"data":"$b64","mimeType":"audio/pcm;rate=16000"}}}""")
  }

  private fun teardown() {
    // Capture starts before the socket exists, so a failed connect must stop the mic.
    running.set(false)
    audio.close()
    runCatching { webSocket?.cancel() }
    webSocket = null
  }

  private companion object {
    const val TAG = "GeminiTranslator"
    const val MAX_WS_QUEUE_BYTES = 256 * 1024L
    const val IDLE_POLL_MS = 300L
    const val KEEP_ALIVE_MS = 30_000L
    const val KEEP_ALIVE_POLL_MS = 5_000L
  }
}
