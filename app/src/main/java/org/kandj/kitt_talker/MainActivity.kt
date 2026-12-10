package org.kandj.kitt_talker

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.kandj.kitt_talker.ui.theme.KittTalkerTheme
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class InteractionState {
    IDLE,           // 待機停止中
    LISTENING,      // マイク待受中 (Silero VAD稼働中)
    HEARING,        // ユーザーが話し中 (96msごとに 0x01 PCM ストリーム送信中)
    SENDING,        // HTTPフォールバック送信中
    WAITING_REPLY,  // Kittの返答待ち (マイクは開いたまま言い足し合流可能！)
    PLAYING         // Kittが音声再生中 (エコー防止のためマイクミュート)
}

class MainActivity : ComponentActivity() {
    private lateinit var exoPlayer: ExoPlayer

    private val DEFAULT_KITT_ID = "2d16ba43-3eb0-46c2-9583-e38dbb82c5fa"
    private val DEFAULT_BASE_URL = ""

    private fun getSavedKittId(): String {
        val prefs = getSharedPreferences("KittPrefs", MODE_PRIVATE)
        return prefs.getString("selected_kitt_id", DEFAULT_KITT_ID) ?: DEFAULT_KITT_ID
    }

    private fun saveKittId(id: String) {
        val prefs = getSharedPreferences("KittPrefs", MODE_PRIVATE)
        prefs.edit().putString("selected_kitt_id", id).apply()
    }

    private fun getSavedBaseUrl(): String {
        val prefs = getSharedPreferences("KittPrefs", MODE_PRIVATE)
        return prefs.getString("base_url", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
    }

    private fun saveBaseUrl(url: String) {
        val prefs = getSharedPreferences("KittPrefs", MODE_PRIVATE)
        prefs.edit().putString("base_url", url).apply()
    }

    private fun createApiService(baseUrl: String): KittApiService? {
        if (baseUrl.isBlank()) return null
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) return null

        val okHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

        return try {
            val normalizedUrl = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            val retrofit = Retrofit.Builder()
                .baseUrl(normalizedUrl)
                .client(okHttpClient)
                .addConverterFactory(GsonConverterFactory.create())
                .build()
            retrofit.create(KittApiService::class.java)
        } catch (e: Exception) {
            Log.e("KittTalker", "Invalid URL: $baseUrl", e)
            null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 展示・対話中のスリープ・スタンバイを無効化 (Keep Screen On)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        exoPlayer = ExoPlayer.Builder(this).build()

        setContent {
            KittTalkerTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    var kittId by remember { mutableStateOf(getSavedKittId()) }
                    var baseUrl by remember { mutableStateOf(getSavedBaseUrl()) }

                    val apiService = remember(baseUrl) {
                        createApiService(baseUrl)
                    }

                    KittScreen(
                        exoPlayer = exoPlayer,
                        apiService = apiService,
                        kittId = kittId,
                        onKittSelected = { newId ->
                            kittId = newId
                            saveKittId(newId)
                        },
                        baseUrl = baseUrl,
                        onBaseUrlChanged = { newUrl ->
                            baseUrl = newUrl
                            saveBaseUrl(newUrl)
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        exoPlayer.release()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KittScreen(
    exoPlayer: ExoPlayer,
    apiService: KittApiService?,
    kittId: String,
    onKittSelected: (String) -> Unit,
    baseUrl: String,
    onBaseUrlChanged: (String) -> Unit
) {
    var interactionState by remember { mutableStateOf(InteractionState.IDLE) }
    var statusText by remember { mutableStateOf(if (apiService == null) "Set Server URL" else "Initializing...") }
    var recognizedText by remember { mutableStateOf("") }
    var lastErrorText by remember { mutableStateOf("") }
    var currentMood by remember { mutableStateOf("neutral") }

    var kitts by remember { mutableStateOf(emptyList<Kitt>()) }
    var expanded by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val isAudioPlaying = remember { AtomicBoolean(false) }
    val isSendingHttpAudio = remember { AtomicBoolean(false) }
    val isPolling = remember { AtomicBoolean(false) }
    val isWsConnected = remember { AtomicBoolean(false) }
    val isServerProtocolV2 = remember { AtomicBoolean(false) }
    val isServerProtocolV3 = remember { AtomicBoolean(false) }
    val isStreamComplete = remember { AtomicBoolean(true) }
    val beepMuteUntilMs = remember { AtomicLong(0L) }

    val activeWebSocketRef = remember { AtomicReference<WebSocket?>(null) }
    val utteranceSeqGen = remember { AtomicInteger(0) }
    val activeStreamSeq = remember { AtomicInteger(0) }
    val currentUtteranceStreamedWs = remember { AtomicBoolean(false) }

    var wsConnectedState by remember { mutableStateOf(false) }
    var wsProtocolVersionState by remember { mutableStateOf(1) }
    var isForeground by remember { mutableStateOf(true) }

    val wsClient = remember {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    val currentApiService by rememberUpdatedState(apiService)
    val currentKittId by rememberUpdatedState(kittId)
    val currentBaseUrl by rememberUpdatedState(baseUrl)

    val vadHolder = remember { AtomicReference<VoiceActivityDetector?>(null) }

    val notifyServerPlaybackState: (Boolean) -> Unit = { playing ->
        val ws = activeWebSocketRef.get()
        if (ws != null && isWsConnected.get() && isServerProtocolV3.get()) {
            ws.send(
                JSONObject()
                    .put("type", "playback_state")
                    .put("playing", playing)
                    .toString()
            )
        }
    }

    // v=2/v=3 超低遅延 AudioTrack (MODE_STREAM) プレイヤー
    val streamingPlayer = remember {
        StreamingAudioPlayer(
            onPlaybackStarted = {
                isAudioPlaying.set(true)
                notifyServerPlaybackState(true)
                scope.launch(Dispatchers.Main) {
                    interactionState = InteractionState.PLAYING
                    statusText = "Kitt is talking..."
                }
            },
            onPlaybackCompleted = {
                isAudioPlaying.set(false)
                notifyServerPlaybackState(false)
                vadHolder.get()?.markPlaybackEndedNow()
                scope.launch(Dispatchers.Main) {
                    if (!isStreamComplete.get()) {
                        interactionState = InteractionState.WAITING_REPLY
                        statusText = "Kitt is thinking..."
                    } else {
                        if (isServerProtocolV3.get()) {
                            if (!isAudioPlaying.get() && !exoPlayer.isPlaying && exoPlayer.mediaItemCount == 0) {
                                interactionState = InteractionState.LISTENING
                                statusText = "Listening (Ready)..."
                            }
                        } else {
                            interactionState = InteractionState.IDLE
                            statusText = "Finished speaking."
                            delay(VadConfig.POST_PLAYBACK_MUTE_GUARD_MS)
                            if (!isAudioPlaying.get() && !exoPlayer.isPlaying && exoPlayer.mediaItemCount == 0) {
                                interactionState = InteractionState.LISTENING
                                statusText = "Listening (Ready)..."
                            }
                        }
                    }
                }
            }
        )
    }

    DisposableEffect(streamingPlayer) {
        onDispose {
            streamingPlayer.release()
        }
    }

    // Silero VAD v5 + 近接距離ゲート (700/300) + 動的2段階無音テール (608ms/864ms)
    val vad = remember {
        VoiceActivityDetector(
            context = context.applicationContext,
            onSpeechStarted = {
                val ws = activeWebSocketRef.get()
                if (isWsConnected.get() && isServerProtocolV2.get() && ws != null) {
                    val seq = utteranceSeqGen.incrementAndGet()
                    activeStreamSeq.set(seq)
                    val startJson = JSONObject()
                        .put("type", "audio_stream_start")
                        .put("seq", seq)
                        .put("sample_rate", VadConfig.SAMPLE_RATE)
                        .toString()
                    val sent = ws.send(startJson)
                    currentUtteranceStreamedWs.set(sent)
                } else {
                    currentUtteranceStreamedWs.set(false)
                }

                scope.launch(Dispatchers.Main) {
                    Log.i("KittTalker", "VAD: Speech started (wsStream=${currentUtteranceStreamedWs.get()})")
                    interactionState = InteractionState.HEARING
                    statusText = "Hearing voice..."
                }
            },
            onSpeechChunk = { pcmBytes ->
                if (currentUtteranceStreamedWs.get()) {
                    val ws = activeWebSocketRef.get()
                    val seq = activeStreamSeq.get()
                    if (ws != null && isWsConnected.get()) {
                        val frame = StreamingAudioPlayer.encodeUpstreamPcmFrame(seq, pcmBytes)
                        if (!ws.send(ByteString.of(frame, 0, frame.size))) {
                            currentUtteranceStreamedWs.set(false)
                        }
                    } else {
                        currentUtteranceStreamedWs.set(false)
                    }
                }
            },
            onSpeechEnded = { wavBytes ->
                // 確認音「ピピッ」の間だけ短時間 (350ms) マイクをマスクし、その後は言い足し合流のためマイクを開く！
                beepMuteUntilMs.set(System.currentTimeMillis() + VadConfig.SEND_BEEP_MUTE_GUARD_MS)
                playSendBeep()

                val ws = activeWebSocketRef.get()
                val seq = activeStreamSeq.get()
                if (currentUtteranceStreamedWs.getAndSet(false) && isWsConnected.get() && ws != null) {
                    val commitJson = JSONObject()
                        .put("type", "audio_stream_commit")
                        .put("seq", seq)
                        .toString()
                    if (ws.send(commitJson)) {
                        scope.launch(Dispatchers.Main) {
                            Log.i("KittTalker", "WS v2: Committed audio stream seq=$seq")
                            if (!isAudioPlaying.get() && interactionState != InteractionState.PLAYING) {
                                interactionState = InteractionState.WAITING_REPLY
                                statusText = "Kitt is thinking..."
                            }
                        }
                        return@VoiceActivityDetector
                    }
                }

                // Fallback: WS未接続時のみ HTTP Multipart POST (`/kitts/:id/talk_audio`) を使用
                if (isSendingHttpAudio.getAndSet(true)) {
                    Log.w("KittTalker", "HTTP Fallback: Already sending audio, ignoring duplicate")
                    return@VoiceActivityDetector
                }

                scope.launch(Dispatchers.Main) {
                    Log.i("KittTalker", "HTTP Fallback: Sending WAV (${wavBytes.size} bytes)...")
                    interactionState = InteractionState.SENDING
                    statusText = "Thinking..."

                    val service = currentApiService
                    val id = currentKittId
                    val url = currentBaseUrl

                    if (service == null) {
                        lastErrorText = "[${formatNowTime()}] Server not connected"
                        statusText = "Error: Server not connected"
                        beepMuteUntilMs.set(System.currentTimeMillis() + VadConfig.ERROR_BEEP_MUTE_GUARD_MS)
                        playErrorBeep()
                        delay(700)
                        isSendingHttpAudio.set(false)
                        interactionState = InteractionState.IDLE
                        return@launch
                    }

                    sendAudio(
                        apiService = service,
                        id = id,
                        wavBytes = wavBytes,
                        onSuccess = { res ->
                            isSendingHttpAudio.set(false)
                            if (res.status == "ignored") {
                                Log.i("KittTalker", "STT ignored: ${res.message}")
                                interactionState = InteractionState.LISTENING
                                statusText = "Listening (Ready)..."
                            } else {
                                recognizedText = res.text ?: ""
                                currentMood = res.mood ?: "neutral"

                                if (!res.audioPath.isNullOrBlank()) {
                                    if (!isWsConnected.get() && !streamingPlayer.isPlaying() && !exoPlayer.isPlaying && exoPlayer.mediaItemCount == 0) {
                                        isStreamComplete.set(true)
                                        interactionState = InteractionState.PLAYING
                                        statusText = "Kitt is talking..."
                                        enqueueOrPlayAudio(exoPlayer, url, res.audioPath)
                                    }
                                } else if (interactionState != InteractionState.PLAYING &&
                                    !isAudioPlaying.get() &&
                                    exoPlayer.mediaItemCount == 0
                                ) {
                                    interactionState = InteractionState.WAITING_REPLY
                                    statusText = "Kitt is thinking..."
                                }
                            }
                        },
                        onError = { error ->
                            Log.e("KittTalker", "STT Error: $error")
                            lastErrorText = "[${formatNowTime()}] $error"
                            statusText = "STT Error (Auto-recovering...)"
                            scope.launch {
                                beepMuteUntilMs.set(System.currentTimeMillis() + VadConfig.ERROR_BEEP_MUTE_GUARD_MS)
                                playErrorBeep()
                                delay(700)
                                isSendingHttpAudio.set(false)
                                if (!isAudioPlaying.get() && interactionState != InteractionState.PLAYING) {
                                    interactionState = InteractionState.LISTENING
                                    statusText = "Listening (Ready)..."
                                }
                            }
                        }
                    )
                }
            },
            onSpeechAborted = {
                if (currentUtteranceStreamedWs.getAndSet(false)) {
                    val ws = activeWebSocketRef.get()
                    val seq = activeStreamSeq.get()
                    if (ws != null && isWsConnected.get()) {
                        val abortJson = JSONObject()
                            .put("type", "audio_stream_abort")
                            .put("seq", seq)
                            .toString()
                        ws.send(abortJson)
                    }
                }
                scope.launch(Dispatchers.Main) {
                    if (!isAudioPlaying.get() &&
                        interactionState == InteractionState.HEARING
                    ) {
                        interactionState = InteractionState.LISTENING
                        statusText = "Listening (Ready)..."
                    }
                }
            },
            onAudioFrame = { frameBytes ->
                val ws = activeWebSocketRef.get()
                if (ws != null && isWsConnected.get()) {
                    ws.send(ByteString.of(frameBytes, 0, frameBytes.size))
                }
            },
            onDtxIdle = {
                val ws = activeWebSocketRef.get()
                if (ws != null && isWsConnected.get()) {
                    ws.send(JSONObject().put("type", "audio_dtx_idle").toString())
                }
            },
            useServerStreamMode = {
                isWsConnected.get() && isServerProtocolV3.get()
            },
            checkSpeakerPlaying = {
                isAudioPlaying.get() || streamingPlayer.isWritingOrDrainingPcm()
            },
            checkBeepPlaying = {
                System.currentTimeMillis() < beepMuteUntilMs.get()
            },
            checkIsMuted = {
                isAudioPlaying.get() ||
                    streamingPlayer.isPlaying() ||
                    isSendingHttpAudio.get() ||
                    interactionState == InteractionState.PLAYING ||
                    interactionState == InteractionState.SENDING ||
                    System.currentTimeMillis() < beepMuteUntilMs.get()
            }
        )
    }
    vadHolder.set(vad)

    // Permission launcher
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            vad.start()
            interactionState = InteractionState.LISTENING
            statusText = "Listening (Ready)..."
        } else {
            Toast.makeText(context, "Audio permission needed for Kitt", Toast.LENGTH_SHORT).show()
            statusText = "Audio Permission Denied"
            interactionState = InteractionState.IDLE
        }
    }

    // ライフサイクル連動: フォアグラウンド(ON_RESUME)時のみマイク待受、非表示(ON_PAUSE/STOP)時は停止
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vad) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isForeground = true
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        vad.start()
                        if (interactionState == InteractionState.IDLE) {
                            interactionState = InteractionState.LISTENING
                            statusText = "Listening (Ready)..."
                        }
                    } else {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isForeground = false
                    vad.stop()
                    streamingPlayer.interrupt()
                    if (interactionState == InteractionState.LISTENING || interactionState == InteractionState.HEARING) {
                        interactionState = InteractionState.IDLE
                        statusText = "Paused"
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vad.stop()
        }
    }

    // ExoPlayer Listener (HTTPポーリング・旧互換用フォールバック再生の完了監視)
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    isAudioPlaying.set(true)
                    notifyServerPlaybackState(true)
                } else if (!streamingPlayer.isPlaying()) {
                    isAudioPlaying.set(false)
                    notifyServerPlaybackState(false)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> {
                        if (!streamingPlayer.isPlaying()) {
                            isAudioPlaying.set(false)
                        }
                        vad.markPlaybackEndedNow()
                        exoPlayer.clearMediaItems()
                        if (!isStreamComplete.get()) {
                            interactionState = InteractionState.WAITING_REPLY
                            statusText = "Kitt is thinking..."
                        } else {
                            interactionState = InteractionState.IDLE
                            statusText = "Finished speaking."

                            scope.launch {
                                delay(VadConfig.POST_PLAYBACK_MUTE_GUARD_MS)
                                if (!streamingPlayer.isPlaying() && !exoPlayer.isPlaying && exoPlayer.mediaItemCount == 0) {
                                    interactionState = InteractionState.LISTENING
                                    statusText = "Listening (Ready)..."
                                }
                            }
                        }
                    }
                    Player.STATE_READY -> {
                        Log.d("KittTalker", "ExoPlayer: Ready to play")
                    }
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!streamingPlayer.isPlaying()) {
                    isAudioPlaying.set(false)
                }
                isStreamComplete.set(true)
                exoPlayer.clearMediaItems()
                Log.e("KittTalker", "ExoPlayer Error: ${error.message}", error)
                lastErrorText = "[${formatNowTime()}] Playback error: ${error.message}"
                statusText = "Playback error (Auto-recovering...)"
                interactionState = InteractionState.IDLE
                scope.launch {
                    beepMuteUntilMs.set(System.currentTimeMillis() + VadConfig.ERROR_BEEP_MUTE_GUARD_MS)
                    playErrorBeep()
                    delay(800)
                    interactionState = InteractionState.LISTENING
                    statusText = "Listening (Ready)..."
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
        }
    }

    // Watchdog timer: WAITING_REPLY や SENDING で万が一固まった場合に自動復旧してエラートーンで知らせる
    LaunchedEffect(interactionState) {
        when (interactionState) {
            InteractionState.WAITING_REPLY -> {
                delay(25_000L)
                if (interactionState == InteractionState.WAITING_REPLY) {
                    Log.w("KittTalker", "Watchdog: Timeout waiting for TTS reply (25s). Auto-recovering to LISTENING.")
                    lastErrorText = "[${formatNowTime()}] Reply timeout (TTS > 25s)"
                    statusText = "Reply timeout (Auto-recovering...)"
                    beepMuteUntilMs.set(System.currentTimeMillis() + VadConfig.ERROR_BEEP_MUTE_GUARD_MS)
                    playErrorBeep()
                    delay(700)
                    interactionState = InteractionState.LISTENING
                    statusText = "Listening (Ready)..."
                }
            }
            InteractionState.SENDING -> {
                delay(50_000L)
                if (interactionState == InteractionState.SENDING) {
                    Log.w("KittTalker", "Watchdog: Timeout sending audio (50s). Auto-recovering to LISTENING.")
                    lastErrorText = "[${formatNowTime()}] Send timeout (> 50s)"
                    statusText = "Send timeout (Auto-recovering...)"
                    beepMuteUntilMs.set(System.currentTimeMillis() + VadConfig.ERROR_BEEP_MUTE_GUARD_MS)
                    playErrorBeep()
                    delay(700)
                    isSendingHttpAudio.set(false)
                    interactionState = InteractionState.LISTENING
                    statusText = "Listening (Ready)..."
                }
            }
            else -> {}
        }
    }

    val loadKitts: (((List<Kitt>) -> Unit)?) -> Unit = { onLoaded ->
        apiService?.getKitts()?.enqueue(object : Callback<List<Kitt>> {
            override fun onResponse(call: Call<List<Kitt>>, response: Response<List<Kitt>>) {
                if (response.isSuccessful) {
                    val list = response.body() ?: emptyList()
                    kitts = list
                    if (list.isNotEmpty() && list.none { it.id == currentKittId }) {
                        onKittSelected(list.first().id)
                    }
                    onLoaded?.invoke(list)
                }
            }
            override fun onFailure(call: Call<List<Kitt>>, t: Throwable) {
                Log.e("KittTalker", "Failed to load kitts", t)
            }
        })
    }

    LaunchedEffect(baseUrl) {
        loadKitts(null)
    }

    // WebSocket v2 connection effect: 双方向バイナリ PCM ストリーミング接続を常時維持
    LaunchedEffect(baseUrl, kittId, isForeground) {
        if (!isForeground || apiService == null || baseUrl.isBlank() || kittId.isBlank()) {
            activeWebSocketRef.set(null)
            isWsConnected.set(false)
            wsConnectedState = false
            return@LaunchedEffect
        }

        val cleanBase = baseUrl.trim().trimEnd('/')
        val wsBase = when {
            cleanBase.startsWith("https://") -> "wss://" + cleanBase.removePrefix("https://")
            cleanBase.startsWith("http://") -> "ws://" + cleanBase.removePrefix("http://")
            else -> return@LaunchedEffect
        }
        val wsUrl = "$wsBase/kitts/$kittId/ws?v=3"

        while (true) {
            val disconnectSignal = CompletableDeferred<Unit>()
            var currentSocket: WebSocket? = null
            try {
                Log.i("KittTalker", "WS v3: Connecting to $wsUrl")
                val request = Request.Builder().url(wsUrl).build()
                currentSocket = wsClient.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        Log.i("KittTalker", "WS v2: Connected ($wsUrl)")
                        activeWebSocketRef.set(webSocket)
                        isWsConnected.set(true)
                        scope.launch(Dispatchers.Main) {
                            wsConnectedState = true
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val subChunk = StreamingAudioPlayer.parseDownstreamPcmFrame(bytes.toByteArray())
                        if (subChunk != null) {
                            isStreamComplete.set(false)
                            streamingPlayer.enqueueSubChunk(subChunk)
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            val obj = JSONObject(text)
                            val type = obj.optString("type", "")
                            scope.launch(Dispatchers.Main) {
                                when (type) {
                                    "connected" -> {
                                        val ver = obj.optInt("protocol_version", 1)
                                        isServerProtocolV2.set(ver >= 2)
                                        isServerProtocolV3.set(ver >= 3)
                                        wsProtocolVersionState = ver
                                        if (ver >= 3 && (isAudioPlaying.get() || streamingPlayer.isPlaying())) {
                                            notifyServerPlaybackState(true)
                                        }
                                        Log.i("KittTalker", "WS Handshake complete (server protocol_version=$ver)")
                                    }
                                    "vad_state" -> {
                                        val listening = obj.optBoolean("listening", false)
                                        if (listening) {
                                            if (interactionState != InteractionState.PLAYING) {
                                                interactionState = InteractionState.HEARING
                                                statusText = "Hearing voice..."
                                            }
                                        } else if (interactionState == InteractionState.HEARING) {
                                            interactionState = InteractionState.LISTENING
                                            statusText = "Listening (Ready)..."
                                        }
                                    }
                                    "turn_committed" -> {
                                        val committedText = obj.optString("text", "")
                                        if (committedText.isNotBlank()) {
                                            recognizedText = committedText
                                        }
                                        beepMuteUntilMs.set(System.currentTimeMillis() + VadConfig.SEND_BEEP_MUTE_GUARD_MS)
                                        playSendBeep()
                                        if (!isAudioPlaying.get() && interactionState != InteractionState.PLAYING) {
                                            interactionState = InteractionState.WAITING_REPLY
                                            statusText = "Kitt is thinking..."
                                        }
                                    }
                                    "stt" -> {
                                        val userText = obj.optString("text", "")
                                        if (userText.isNotBlank()) {
                                            recognizedText = userText
                                            if (interactionState != InteractionState.PLAYING) {
                                                statusText = "Kitt is thinking..."
                                            }
                                        }
                                    }
                                    "stt_ignored" -> {
                                        Log.i("KittTalker", "WS v2: Server ignored noise clip; returning to LISTENING")
                                        if (!isAudioPlaying.get() &&
                                            !streamingPlayer.isPlaying() &&
                                            interactionState == InteractionState.WAITING_REPLY
                                        ) {
                                            interactionState = InteractionState.LISTENING
                                            statusText = "Listening (Ready)..."
                                        }
                                    }
                                    "talk_meta" -> {
                                        val mood = obj.optString("mood", "neutral").ifBlank { "neutral" }
                                        currentMood = mood
                                        isStreamComplete.set(false)
                                        streamingPlayer.markTurnStarted()
                                    }
                                    "audio_interrupt" -> {
                                        Log.i("KittTalker", "WS v2: Received audio_interrupt")
                                        isStreamComplete.set(true)
                                        streamingPlayer.interrupt()
                                        isAudioPlaying.set(false)
                                        notifyServerPlaybackState(false)
                                        interactionState = InteractionState.LISTENING
                                        statusText = "Listening (Ready)..."
                                    }
                                    "talk_chunk" -> {
                                        // v1互換フォールバック
                                        val audioPath = obj.optString("audio_path", "")
                                        val mood = obj.optString("mood", "neutral")
                                        val isLast = obj.optBoolean("is_last", false)
                                        if (audioPath.isNotBlank() && !streamingPlayer.isActiveOrQueued()) {
                                            isStreamComplete.set(isLast)
                                            currentMood = mood.ifBlank { "neutral" }
                                            interactionState = InteractionState.PLAYING
                                            statusText = "Kitt is talking..."
                                            enqueueOrPlayAudio(exoPlayer, currentBaseUrl, audioPath)
                                        }
                                    }
                                    "talk" -> {
                                        val audioPath = obj.optString("audio_path", "")
                                        val mood = obj.optString("mood", "neutral")
                                        if (audioPath.isNotBlank() && !streamingPlayer.isActiveOrQueued()) {
                                            isStreamComplete.set(true)
                                            currentMood = mood.ifBlank { "neutral" }
                                            interactionState = InteractionState.PLAYING
                                            statusText = "Kitt is talking..."
                                            enqueueOrPlayAudio(exoPlayer, currentBaseUrl, audioPath)
                                        }
                                    }
                                    "talk_complete" -> {
                                        Log.i("KittTalker", "WS v2: Received talk_complete")
                                        isStreamComplete.set(true)
                                        streamingPlayer.markStreamComplete()

                                        val hasError = obj.optBoolean("error", false)
                                        if (!streamingPlayer.isActiveOrQueued() &&
                                            !exoPlayer.isPlaying &&
                                            exoPlayer.playbackState != Player.STATE_BUFFERING &&
                                            exoPlayer.mediaItemCount == 0
                                        ) {
                                            if (hasError) {
                                                lastErrorText = "[${formatNowTime()}] Server TTS failed"
                                            }
                                            if (interactionState == InteractionState.WAITING_REPLY ||
                                                interactionState == InteractionState.PLAYING
                                            ) {
                                                delay(VadConfig.POST_PLAYBACK_MUTE_GUARD_MS)
                                                if (!streamingPlayer.isPlaying() && !exoPlayer.isPlaying && exoPlayer.mediaItemCount == 0) {
                                                    interactionState = InteractionState.LISTENING
                                                    statusText = "Listening (Ready)..."
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e("KittTalker", "WS: Failed to parse message: $text", e)
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        activeWebSocketRef.compareAndSet(webSocket, null)
                        isWsConnected.set(false)
                        isServerProtocolV2.set(false)
                        isServerProtocolV3.set(false)
                        scope.launch(Dispatchers.Main) {
                            wsConnectedState = false
                            wsProtocolVersionState = 1
                        }
                        disconnectSignal.complete(Unit)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        Log.i("KittTalker", "WS: Closed ($code: $reason)")
                        activeWebSocketRef.compareAndSet(webSocket, null)
                        isWsConnected.set(false)
                        isServerProtocolV2.set(false)
                        isServerProtocolV3.set(false)
                        scope.launch(Dispatchers.Main) {
                            wsConnectedState = false
                            wsProtocolVersionState = 1
                        }
                        disconnectSignal.complete(Unit)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                        Log.w("KittTalker", "WS: Failure (${t.message})")
                        activeWebSocketRef.compareAndSet(webSocket, null)
                        isWsConnected.set(false)
                        isServerProtocolV2.set(false)
                        isServerProtocolV3.set(false)
                        scope.launch(Dispatchers.Main) {
                            wsConnectedState = false
                            wsProtocolVersionState = 1
                        }
                        disconnectSignal.complete(Unit)
                    }
                })
                disconnectSignal.await()
            } finally {
                activeWebSocketRef.set(null)
                isWsConnected.set(false)
                isServerProtocolV2.set(false)
                isServerProtocolV3.set(false)
                wsConnectedState = false
                wsProtocolVersionState = 1
                try {
                    currentSocket?.close(1000, "Disconnecting")
                } catch (_: Exception) {}
            }
            delay(2000L)
        }
    }

    // Fallback Polling effect: WS未接続時のみポーリング稼働
    LaunchedEffect(baseUrl, kittId) {
        while (true) {
            val pollDelay = if (interactionState == InteractionState.WAITING_REPLY) 500L else 2000L
            delay(pollDelay)

            if (!isWsConnected.get() &&
                interactionState != InteractionState.HEARING &&
                interactionState != InteractionState.SENDING &&
                interactionState != InteractionState.PLAYING &&
                !isSendingHttpAudio.get() &&
                !isAudioPlaying.get() &&
                !streamingPlayer.isPlaying() &&
                !exoPlayer.isPlaying &&
                exoPlayer.mediaItemCount == 0 &&
                apiService != null &&
                !isPolling.getAndSet(true)
            ) {
                pollForContent(apiService, kittId) { content ->
                    isPolling.set(false)
                    if (content != null && !content.audioPath.isNullOrBlank()) {
                        Log.i("KittTalker", "Received content from queue: ${content.message}")
                        isStreamComplete.set(true)
                        interactionState = InteractionState.PLAYING
                        statusText = "Kitt is talking..."
                        currentMood = content.mood ?: "neutral"
                        enqueueOrPlayAudio(exoPlayer, baseUrl, content.audioPath)
                    }
                }
            }
        }
    }

    // Pulse animation for active mic / listening state
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (interactionState == InteractionState.LISTENING || interactionState == InteractionState.HEARING) 1.15f else 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    val coreColor by animateColorAsState(
        targetValue = when (interactionState) {
            InteractionState.PLAYING -> getMoodColor(currentMood)
            InteractionState.HEARING -> Color(0xFFFF9800) // Orange while hearing voice
            InteractionState.SENDING, InteractionState.WAITING_REPLY -> Color(0xFF9C27B0) // Purple while waiting
            InteractionState.LISTENING -> Color(0xFF4CAF50) // Green while listening
            InteractionState.IDLE -> Color(0xFF757575) // Grey when idle
        },
        label = "coreColor"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // Server URL Settings
        OutlinedTextField(
            value = baseUrl,
            onValueChange = onBaseUrlChanged,
            label = { Text("Server URL") },
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            singleLine = true,
            isError = apiService == null
        )

        // Kitt Selector
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp)
                .clickable {
                    if (kitts.isEmpty()) {
                        loadKitts { list ->
                            if (list.isNotEmpty()) {
                                expanded = true
                            }
                        }
                    } else {
                        val nextExpanded = !expanded
                        expanded = nextExpanded
                        if (nextExpanded) {
                            loadKitts(null)
                        }
                    }
                }
        ) {
            val selectedKitt = kitts.find { it.id == kittId }
            TextField(
                value = selectedKitt?.name ?: "Select Kitt",
                onValueChange = {},
                enabled = false,
                readOnly = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                colors = ExposedDropdownMenuDefaults.textFieldColors(
                    disabledTextColor = MaterialTheme.colorScheme.onSurface,
                    disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    disabledIndicatorColor = MaterialTheme.colorScheme.onSurfaceVariant
                ),
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyMedium
            )
            DropdownMenu(
                expanded = expanded && kitts.isNotEmpty(),
                onDismissRequest = { expanded = false }
            ) {
                kitts.forEach { kitt ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(kitt.name, style = MaterialTheme.typography.bodyMedium)
                                kitt.biography?.personality?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                }
                            }
                        },
                        onClick = {
                            onKittSelected(kitt.id)
                            expanded = false
                        }
                    )
                }
            }
        }

        // Mood / Interaction Indicator
        Box(
            modifier = Modifier
                .size(130.dp)
                .padding(bottom = 20.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    if (!streamingPlayer.isPlaying() && !exoPlayer.isPlaying && apiService != null) {
                        isSendingHttpAudio.set(false)
                        interactionState = InteractionState.LISTENING
                        statusText = "Listening (Ready)..."
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .scale(pulseScale),
                shape = androidx.compose.foundation.shape.CircleShape,
                color = coreColor.copy(alpha = 0.25f)
            ) {}
            Surface(
                modifier = Modifier.size(80.dp),
                shape = androidx.compose.foundation.shape.CircleShape,
                color = coreColor
            ) {}
        }

        Text(
            text = "Mood: $currentMood",
            style = MaterialTheme.typography.titleMedium,
            color = getMoodColor(currentMood)
        )
        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Status: $statusText" + if (wsConnectedState) " [WS v$wsProtocolVersionState]" else "",
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(8.dp))

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "You said:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = if (recognizedText.isNotBlank()) recognizedText else "(Listening for your voice...)",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3
                )
            }
        }

        if (lastErrorText.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
                )
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = "Last Error (Auto-recovered):",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Text(
                        text = lastErrorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 3
                    )
                }
            }
        }
    }
}

fun formatNowTime(): String {
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
}

/**
 * 録音完了・サーバー送信開始時に鳴らす短い確認音（「ピピッ」）
 */
fun playSendBeep() {
    Thread {
        var toneGen: ToneGenerator? = null
        try {
            toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            toneGen.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            Thread.sleep(200)
        } catch (e: Exception) {
            Log.e("KittTalker", "Failed to play send beep", e)
        } finally {
            try {
                toneGen?.release()
            } catch (_: Exception) {}
        }
    }.start()
}

/**
 * エラーまたはタイムアウト発生時に鳴らす通知音（「ププー」）
 */
fun playErrorBeep() {
    Thread {
        var toneGen: ToneGenerator? = null
        try {
            toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 95)
            toneGen.startTone(ToneGenerator.TONE_PROP_NACK, 220)
            Thread.sleep(260)
            toneGen.startTone(ToneGenerator.TONE_PROP_NACK, 220)
            Thread.sleep(260)
        } catch (e: Exception) {
            Log.e("KittTalker", "Failed to play error beep", e)
        } finally {
            try {
                toneGen?.release()
            } catch (_: Exception) {}
        }
    }.start()
}

fun sendAudio(
    apiService: KittApiService,
    id: String,
    wavBytes: ByteArray,
    onSuccess: (KittAudioResponse) -> Unit,
    onError: (String) -> Unit
) {
    val mediaType = MediaType.parse("audio/wav")
    val requestBody = RequestBody.create(mediaType, wavBytes)
    val part = MultipartBody.Part.createFormData("audio", "speech.wav", requestBody)

    apiService.talkAudio(id, part).enqueue(object : Callback<KittAudioResponse> {
        override fun onResponse(call: Call<KittAudioResponse>, response: Response<KittAudioResponse>) {
            if (response.isSuccessful && response.body() != null) {
                onSuccess(response.body()!!)
            } else {
                val errBody = response.errorBody()?.string() ?: response.message()
                onError("HTTP ${response.code()}: $errBody")
            }
        }

        override fun onFailure(call: Call<KittAudioResponse>, t: Throwable) {
            onError(t.localizedMessage ?: "Network error")
        }
    })
}

fun pollForContent(apiService: KittApiService, id: String, onContentReceived: (KittContent?) -> Unit) {
    apiService.dequeueTalk(id).enqueue(object : Callback<KittContent> {
        override fun onResponse(call: Call<KittContent>, response: Response<KittContent>) {
            if (response.isSuccessful) {
                onContentReceived(response.body())
            } else {
                onContentReceived(null)
            }
        }
        override fun onFailure(call: Call<KittContent>, t: Throwable) {
            Log.e("KittTalker", "Poll error", t)
            onContentReceived(null)
        }
    })
}

fun getMoodColor(mood: String?): Color {
    val m = (mood ?: "neutral").lowercase()
    return when {
        m.contains("assisting") -> Color(0xFF00BCD4) // Cyan (Default)
        m.contains("smug")      -> Color(0xFF9C27B0) // Purple
        m.contains("kindly")    -> Color(0xFFFF80AB) // Pink

        m.contains("happy") || m.contains("joy") -> Color(0xFFFFC107) // Amber
        m.contains("sad") || m.contains("cry")   -> Color(0xFF2196F3) // Blue
        m.contains("angr") || m.contains("mad")  -> Color(0xFFF44336) // Red
        m.contains("fear") || m.contains("scar") -> Color(0xFF673AB7) // Deep Purple
        m.contains("surpris") || m.contains("shock") -> Color(0xFF4CAF50) // Green
        m.contains("love") || m.contains("sedu") -> Color(0xFFE91E63) // Deep Pink

        m.contains("serious") || m.contains("cold") -> Color(0xFF607D8B) // Blue Grey

        else -> Color(0xFF00BCD4)
    }
}

fun enqueueOrPlayAudio(exoPlayer: ExoPlayer, baseUrl: String, audioPath: String) {
    var cleanedPath = audioPath
    if (cleanedPath.startsWith("/app/")) {
        cleanedPath = cleanedPath.removePrefix("/app")
    }
    if (!cleanedPath.startsWith("/")) {
        cleanedPath = "/$cleanedPath"
    }

    val finalBaseUrl = if (baseUrl.endsWith("/")) baseUrl.substring(0, baseUrl.length - 1) else baseUrl
    val fullUrl = "$finalBaseUrl$cleanedPath"

    val mediaItem = MediaItem.fromUri(fullUrl)
    if (exoPlayer.playbackState == Player.STATE_IDLE ||
        exoPlayer.playbackState == Player.STATE_ENDED ||
        exoPlayer.mediaItemCount == 0
    ) {
        exoPlayer.setMediaItem(mediaItem)
        exoPlayer.prepare()
        exoPlayer.play()
    } else {
        exoPlayer.addMediaItem(mediaItem)
        if (!exoPlayer.isPlaying && exoPlayer.playbackState == Player.STATE_READY) {
            exoPlayer.play()
        }
    }
}

fun playAudio(exoPlayer: ExoPlayer, baseUrl: String, audioPath: String) {
    enqueueOrPlayAudio(exoPlayer, baseUrl, audioPath)
}
