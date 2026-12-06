package com.keonyrus.tupovision

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.selectors.DeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import java.text.SimpleDateFormat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val DEFAULT_MODEL = "gpt-6.1-sol"

/** Shown until the account's own list is read from the API. */
val FALLBACK_MODELS: List<String> = listOf("gpt-6.1-sol", "gpt-6-sol", "gpt-6-luna")

enum class Phase(val label: String) {
  IDLE("À l'arrêt"),
  CONNECTING("Connexion…"),
  LISTENING("J'écoute"),
  THINKING("Je réfléchis"),
  SPEAKING("Je parle"),
  PAUSED("En pause"),
}

data class UiState(
    val metaInstalled: Boolean = false,
    val permissionsGranted: Boolean = false,
    val registration: String = "—",
    val registered: Boolean = false,
    val deviceCount: Int = 0,
    val hasActiveDevice: Boolean = false,
    val signedIn: Boolean = false,
    val loginInProgress: Boolean = false,
    val running: Boolean = false,
    val phase: Phase = Phase.IDLE,
    val sessionState: String = "—",
    val streamState: String = "—",
    val frameInfo: String = "—",
    val partial: String = "",
    val question: String = "",
    val answer: String = "",
    val latencyMs: Long? = null,
    val frame: Bitmap? = null,
    val error: String? = null,
    val model: String = DEFAULT_MODEL,
    val models: List<String> = FALLBACK_MODELS,
    val glassesMic: Boolean = true,
    val photoMode: Boolean = false,
    /** Use the phone camera instead of the glasses camera. */
    val phoneCamera: Boolean = false,
    /** No camera at all: the glasses are only microphone and speaker. Works with any glasses. */
    val voiceOnly: Boolean = false,
    /** Gemini Live remembers the previous conversations. */
    val memoryOn: Boolean = true,
    val memoryCount: Int = 0,
    /** Gemini Live only: speaks up by itself about new things in front of the user. */
    val guideMode: Boolean = false,
    val wakeWord: String = "",
    val language: String = "fr-FR",
    /** True: live voice through Gemini Live. False: ChatGPT plan with on-phone speech. */
    val liveMode: Boolean = false,
    val geminiKeySet: Boolean = false,
    val bargeIn: Boolean = true,
    /** A gesture on the glasses starts and stops the conversation. Not kept across restarts. */
    val standby: Boolean = false,
    val standbyAudio: String = "",
    /** Whether the user has granted the access needed to watch other apps' media sessions. */
    val mediaAccess: Boolean = false,
    val triggerPackage: String = MediaWatch.DEFAULT_TRIGGER,
    val log: List<String> = emptyList(),
)

/**
 * The whole assistant: glasses session and camera, the listen → ask → speak loop, and the state the
 * screen shows. It outlives the activity so the conversation continues with the screen off.
 * Everything here runs on the main thread unless a block says otherwise.
 */
object Engine {
  private const val TAG = "TupoVision"
  private const val PREFS = "settings"
  private const val META_AI_PACKAGE = "com.facebook.stella"
  private const val MAX_HISTORY = 6
  private const val MAX_LOG = 200
  private const val PHOTO_TIMEOUT_MS = 3000L
  private const val STREAM_WAIT_MS = 10_000L
  private const val GEMINI_KEY = "gemini_api_key"
  private const val MEMORY_KEY = "memory_log"
  private const val MEMORY_MAX = 60
  private const val MEMORY_PROMPT_CHARS = 6000
  // Lighter than the per-question frame: one of these goes up every second.
  private const val LIVE_JPEG_QUALITY = 80
  private const val GUIDE_INTERVAL_MS = 7000L

  val REQUIRED_PERMISSIONS: Array<String> =
      arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.RECORD_AUDIO)

  private lateinit var app: Application
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state.asStateFlow()

  private val logLines = ArrayDeque<String>()
  private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

  // Glasses
  private var wearablesReady = false
  private val selector: DeviceSelector by lazy { AutoDeviceSelector() }
  private var session: DeviceSession? = null
  private var camera: Camera? = null
  private var stream: Stream? = null
  private val sessionJobs = ArrayList<Job>()
  private var sessionStarted = false
  private var streaming = false
  private var serviceStarted = false
  private const val CONNECT_TIMEOUT_MS = 40_000L
  private var runId = 0
  private var startedAt = 0L
  private var retriedOnce = false

  // Voice
  private var stt: Stt? = null
  private var tts: Tts? = null
  private var voiceActive = false
  private var turnJob: Job? = null
  private var errorStreak = 0
  private val history = ArrayDeque<Turn>()

  // Live voice
  private var live: GeminiLive? = null
  private var liveHandle: String? = null
  // 0: full setup resuming the last session, 1: full setup from scratch, 2: bare minimum.
  private var liveAttempt = 0
  private var liveDrops = 0
  private var liveTurnDone = true
  // One full conversation restart is allowed per healthy connection, so a dead network
  // cannot put the app in an endless restart loop.
  private var autoRestarted = false
  /** Set at each start, so only the first connection beeps, not the silent reconnections. */
  private var beepOnReady = false
  // Feeds the current street to the model as silent context, so "where am I" has an answer
  // even when the model does not call the tool (or has no tools in basic setup).
  private var locationFeed: Job? = null
  private var lastFedPlace = ""

  // ---- setup ----

  fun attach(application: Application) {
    app = application
    val prefs = prefs()
    update {
      it.copy(
          signedIn = ChatGptAuth.isSignedIn(app),
          model = prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL,
          glassesMic = prefs.getBoolean("glasses_mic", true),
          photoMode = prefs.getBoolean("photo_mode", false),
          phoneCamera = prefs.getBoolean("phone_camera", false),
          voiceOnly = prefs.getBoolean("voice_only", false),
          memoryOn = prefs.getBoolean("memory_on", true),
          memoryCount = memoryEntries().length(),
          guideMode = prefs.getBoolean("guide_mode", false),
          wakeWord = prefs.getString("wake_word", "") ?: "",
          language = prefs.getString("language", null) ?: Locale.getDefault().toLanguageTag(),
          geminiKeySet = SecureStore.get(app, GEMINI_KEY) != null,
          liveMode = prefs.getBoolean("live_mode", true),
          bargeIn = prefs.getBoolean("barge_in", true),
          triggerPackage =
              prefs.getString("trigger_package", null) ?: MediaWatch.DEFAULT_TRIGGER,
      )
    }
    refreshEnvironment()
    if (_state.value.signedIn) refreshModels()
    restoreStandby()
  }

  /** After the system restarted the app, standby picks up where it was left. */
  private fun restoreStandby() {
    val saved = prefs()
    if (!saved.getBoolean("standby", false) || _state.value.standby) return
    val glasses = saved.getString("standby_audio", null) ?: return
    if (!MediaWatch.hasAccess(app)) return
    if (!MediaWatch.start(app, _state.value.triggerPackage.trim(), glasses)) return
    update { it.copy(standby = true, standbyAudio = glasses) }
    log("Standby restored after a restart")
  }

  /** Re-reads what can change while the app is in the background: installs and permissions. */
  fun refreshEnvironment() {
    val metaInstalled =
        runCatching { app.packageManager.getPackageInfo(META_AI_PACKAGE, 0) }.isSuccess
    val granted =
        REQUIRED_PERMISSIONS.all {
          app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    update {
      it.copy(
          metaInstalled = metaInstalled,
          permissionsGranted = granted,
          mediaAccess = MediaWatch.hasAccess(app),
      )
    }
    if (granted) ensureWearables()
  }

  /** The SDK may only be touched after Bluetooth permission is granted. */
  private fun ensureWearables() {
    if (wearablesReady) return
    wearablesReady = true
    Wearables.initialize(app).onFailure { error, _ ->
      log("Glasses SDK failed to start: ${error.description}")
    }
    scope.launch {
      Wearables.registrationState.collect { value ->
        update {
          it.copy(
              registration = value.toString(),
              registered = value == RegistrationState.REGISTERED,
          )
        }
      }
    }
    scope.launch {
      Wearables.devices.collect { devices -> update { it.copy(deviceCount = devices.size) } }
    }
    scope.launch {
      selector.activeDeviceFlow().collect { device ->
        update { it.copy(hasActiveDevice = device != null) }
      }
    }
  }

  fun register(activity: Activity) {
    if (!wearablesReady) {
      fail("Donne d'abord les autorisations Bluetooth et micro")
      return
    }
    Wearables.startRegistration(activity)
  }

  fun unregister(activity: Activity) {
    if (wearablesReady) Wearables.startUnregistration(activity)
  }

  // ---- ChatGPT ----

  private var loginJob: Job? = null

  /** A second call while a sign-in is pending drops it and starts a fresh one. */
  fun signIn(activity: Activity) {
    loginJob?.cancel()
    update { it.copy(loginInProgress = true, error = null) }
    val job =
        scope.launch(start = CoroutineStart.LAZY) {
          try {
            ChatGptAuth.login(
                context = app,
                openBrowser = { url -> openInBrowser(activity, url) },
                onCodeReceived = { bringToFront() },
                log = { message -> log(message) },
            )
            update { it.copy(signedIn = true) }
            log("ChatGPT connected")
            bringToFront()
            refreshModels()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            val offline = e is java.net.UnknownHostException || e is java.net.ConnectException
            if (offline) {
              // Measured before returning to the screen, so it shows what the app saw.
              log("Network as the app sees it: " + NetDiag.report(app))
              fail(
                  "Connexion ChatGPT : le navigateur a réussi, mais l'appli n'a pas pu joindre " +
                      "auth.openai.com. Les détails sont dans le journal en bas.",
              )
            } else {
              fail("Connexion ChatGPT : ${e.message}")
            }
            bringToFront()
          } finally {
            if (loginJob === coroutineContext[Job]) update { it.copy(loginInProgress = false) }
          }
        }
    loginJob = job
    job.start()
  }

  fun signOut() {
    if (_state.value.running) stop()
    ChatGptAuth.signOut(app)
    update { it.copy(signedIn = false) }
    log("Signed out of ChatGPT. You can also revoke the app in ChatGPT settings.")
  }

  private fun openInBrowser(activity: Activity, url: Uri) {
    try {
      CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(activity, url)
    } catch (e: Exception) {
      activity.startActivity(Intent(Intent.ACTION_VIEW, url))
    }
  }

  /** Closes the sign-in tab by returning to the app's own screen. */
  private fun bringToFront() {
    runCatching {
      app.startActivity(
          Intent(app, MainActivity::class.java)
              .addFlags(
                  Intent.FLAG_ACTIVITY_NEW_TASK or
                      Intent.FLAG_ACTIVITY_CLEAR_TOP or
                      Intent.FLAG_ACTIVITY_SINGLE_TOP,
              ),
      )
    }
  }

  private fun refreshModels() {
    scope.launch {
      try {
        val token = ChatGptAuth.accessToken(app)
        val ids = Responses.listModels(token).filter { it.startsWith("gpt") }
        if (ids.isNotEmpty()) {
          update { state ->
            state.copy(
                models = ids,
                model = if (state.model in ids) state.model else pickDefault(ids),
            )
          }
          log("Models available on your plan: ${ids.size}")
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        log("Could not load the model list: ${e.message}")
      }
    }
  }

  private fun pickDefault(ids: List<String>): String =
      ids.firstOrNull { it == DEFAULT_MODEL } ?: ids.firstOrNull { "sol" in it } ?: ids.first()

  // ---- settings ----

  fun setModel(value: String) {
    update { it.copy(model = value) }
    prefs().edit().putString("model", value).apply()
  }

  fun setGlassesMic(value: Boolean) {
    update { it.copy(glassesMic = value) }
    prefs().edit().putBoolean("glasses_mic", value).apply()
  }

  /** A line already written in the user's language, such as a turn on the route. */
  fun routeAlert(text: String) {
    if (text.isBlank()) return
    log("Ruta: " + text)
    live?.sayExact(text)
  }

  /** Called by the trip watcher when the phone gets close to the destination. */
  fun tripAlert(text: String) {
    log("Trip: $text")
    live?.say(text)
  }

  fun setGuideMode(value: Boolean) {
    update { it.copy(guideMode = value) }
    prefs().edit().putBoolean("guide_mode", value).apply()
    // It takes effect at once, because the user can ask for it by voice in the middle of a walk.
    live?.setGuideInterval(if (value) GUIDE_INTERVAL_MS else 0L)
    log(if (value) "Mode guide activé" else "Mode guide désactivé")
  }

  fun setVoiceOnly(value: Boolean) {
    update { it.copy(voiceOnly = value) }
    prefs().edit().putBoolean("voice_only", value).apply()
  }

  fun setMemoryOn(value: Boolean) {
    update { it.copy(memoryOn = value) }
    prefs().edit().putBoolean("memory_on", value).apply()
  }

  fun clearMemory() {
    prefs().edit().remove(MEMORY_KEY).apply()
    update { it.copy(memoryCount = 0) }
    log("Mémoire des conversations effacée")
  }

  // ---- memory between conversations ----

  private fun memoryEntries(): JSONArray =
      runCatching { JSONArray(prefs().getString(MEMORY_KEY, "[]")) }.getOrDefault(JSONArray())

  /** Keeps the last exchanges on this phone only; they are sent to Gemini at the next start. */
  private fun remember(question: String, answer: String) {
    if (!_state.value.memoryOn) return
    val q = question.trim()
    val a = answer.trim()
    if (q.isEmpty() || a.isEmpty() || q.startsWith("[AUTO]")) return
    val old = memoryEntries()
    val start = maxOf(0, old.length() - (MEMORY_MAX - 1))
    val kept = JSONArray()
    for (i in start until old.length()) kept.put(old.get(i))
    kept.put(JSONObject().put("t", System.currentTimeMillis()).put("q", q.take(400)).put("a", a.take(600)))
    prefs().edit().putString(MEMORY_KEY, kept.toString()).apply()
    update { it.copy(memoryCount = kept.length()) }
  }

  private fun memoryForPrompt(): String {
    if (!_state.value.memoryOn) return ""
    val all = memoryEntries()
    if (all.length() == 0) return ""
    val day = SimpleDateFormat("d MMM HH:mm", Locale.FRANCE)
    val lines = ArrayList<String>()
    var size = 0
    for (i in all.length() - 1 downTo 0) {
      val o = all.optJSONObject(i) ?: continue
      val line = "[" + day.format(Date(o.optLong("t"))) + "] Nicolas: " + o.optString("q") +
          " / You: " + o.optString("a")
      size += line.length
      if (size > MEMORY_PROMPT_CHARS) break
      lines.add(0, line)
    }
    return " Memory of your previous conversations with him, oldest first. Use it naturally " +
        "when it helps (he may refer to something he told you before), never recite it, and " +
        "do not bring it up unasked: " + lines.joinToString(" | ") + "."
  }

  /** A short double tone in the glasses: the assistant is ready and listening. */
  private fun readyBeep() {
    Thread {
          runCatching {
            val stream = if (AudioRouter.isRouted) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            val tones = ToneGenerator(stream, 80)
            tones.startTone(ToneGenerator.TONE_PROP_ACK, 200)
            Thread.sleep(350)
            tones.release()
          }
        }
        .start()
  }

  fun setPhoneCamera(value: Boolean) {
    update { it.copy(phoneCamera = value) }
    prefs().edit().putBoolean("phone_camera", value).apply()
  }

  fun setPhotoMode(value: Boolean) {
    update { it.copy(photoMode = value) }
    prefs().edit().putBoolean("photo_mode", value).apply()
  }

  fun setWakeWord(value: String) {
    update { it.copy(wakeWord = value) }
    prefs().edit().putString("wake_word", value).apply()
  }

  fun setLanguage(value: String) {
    update { it.copy(language = value) }
    prefs().edit().putString("language", value).apply()
  }

  fun setLiveMode(value: Boolean) {
    update { it.copy(liveMode = value) }
    prefs().edit().putBoolean("live_mode", value).apply()
  }

  fun setBargeIn(value: Boolean) {
    update { it.copy(bargeIn = value) }
    prefs().edit().putBoolean("barge_in", value).apply()
  }

  /** The key stays on this phone, encrypted; it is only ever sent to Google. */
  fun setGeminiKey(value: String) {
    val key = value.trim()
    if (key.isEmpty()) return
    SecureStore.put(app, GEMINI_KEY, key)
    update { it.copy(geminiKeySet = true) }
    setLiveMode(true)
    log("Gemini key saved, live voice is on")
  }

  fun clearGeminiKey() {
    if (_state.value.running && _state.value.liveMode) stop()
    SecureStore.put(app, GEMINI_KEY, null)
    update { it.copy(geminiKeySet = false) }
    setLiveMode(false)
    log("Gemini key deleted")
  }

  fun setTriggerPackage(value: String) {
    update { it.copy(triggerPackage = value) }
    prefs().edit().putString("trigger_package", value).apply()
  }

  /**
   * Must be switched on from the screen: the background service has to start while the app is
   * visible to be allowed to use the microphone later, when a gesture starts the conversation.
   */
  fun setStandby(value: Boolean) {
    if (value == _state.value.standby) return
    if (!value) {
      MediaWatch.stop()
      update { it.copy(standby = false, standbyAudio = "") }
      if (!_state.value.running && serviceStarted) {
        KeepAliveService.stop(app)
        serviceStarted = false
      }
      prefs().edit().putBoolean("standby", false).apply()
      log("Standby off")
      return
    }
    if (!wearablesReady) {
      fail("Donne d'abord les autorisations Bluetooth et micro")
      return
    }
    // Standby follows one audio device, so a car or other headphones cannot set it off.
    val glasses = MediaWatch.bluetoothOutputs(app).firstOrNull()
    if (glasses == null) {
      fail("Mets d'abord les lunettes : le mode veille suit l'appareil Bluetooth qui joue en ce moment")
      return
    }
    if (!MediaWatch.start(app, _state.value.triggerPackage.trim(), glasses)) {
      fail("Le mode veille a besoin de l'accès aux notifications. Donne-le avec le bouton en dessous.")
      return
    }
    try {
      if (!serviceStarted) KeepAliveService.start(app)
      serviceStarted = true
    } catch (e: Exception) {
      MediaWatch.stop()
      fail("Impossible d'activer le mode veille : ${e.message}")
      return
    }
    update { it.copy(standby = true, standbyAudio = glasses) }
    prefs().edit().putBoolean("standby", true).putString("standby_audio", glasses).apply()
    log("Standby on, watching ${_state.value.triggerPackage.trim()} while music goes to $glasses")
  }

  /** Called when the standby gesture arrives from the glasses. */
  fun toggleFromGesture() {
    if (_state.value.running && _state.value.phase == Phase.CONNECTING &&
        android.os.SystemClock.elapsedRealtime() - startedAt > 8000L) {
      log("Gesture: the connection was stuck, starting over")
      MediaWatch.beep(starting = true)
      shutdown()
      start(null)
      return
    }
    // The screen may say "listening" while the Gemini session is actually dead and a reconnect
    // is still pending. A tap then means "it is not working": repair instead of stopping.
    // While CONNECTING the session is never alive yet, and a tap there must keep cancelling
    // (the branch above already repairs a connect stuck past 8 seconds).
    if (_state.value.running && _state.value.liveMode &&
        _state.value.phase != Phase.CONNECTING && live?.isAlive != true) {
      log("Gesture: the live session was dead, starting over")
      MediaWatch.beep(starting = true)
      shutdown()
      start(null)
      return
    }
    if (_state.value.running) {
      log("Gesture: stopping")
      MediaWatch.beep(starting = false)
      stop()
    } else {
      log("Gesture: starting")
      MediaWatch.beep(starting = true)
      start(null)
    }
  }

  fun clearError() {
    update { it.copy(error = null) }
  }

  fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

  // ---- conversation: glasses side ----

  /**
   * Starts the conversation. [requestPermission] opens the Meta AI app to ask for camera access,
   * which needs the activity, so the screen passes it in. A start from a gesture has no screen
   * and passes null; camera access must already have been granted then.
   */
  fun start(requestPermission: (suspend (Permission) -> PermissionStatus)?) {
    if (_state.value.running) return
    armWatchdog()
    if (_state.value.liveMode && !_state.value.geminiKeySet) {
      fail("Enregistre d'abord une clé Gemini")
      return
    }
    if (!_state.value.liveMode && !_state.value.signedIn) {
      fail("Connecte-toi d'abord à ChatGPT")
      return
    }
    beepOnReady = true
    if (_state.value.voiceOnly) {
      startVoiceOnly()
      return
    }
    if (_state.value.phoneCamera) {
      startPhoneCamera()
      return
    }
    if (!wearablesReady) {
      fail("Donne d'abord les autorisations Bluetooth et micro")
      return
    }
    update { it.copy(running = true, phase = Phase.CONNECTING, error = null) }
    scope.launch {
      var granted = false
      Wearables.checkPermissionStatus(Permission.CAMERA)
          .onSuccess { status ->
            granted = status == PermissionStatus.Granted
            // A start from the glasses cannot ask, so the answer itself is worth seeing.
            if (requestPermission == null) log("Gesture: Meta AI reports camera access as $status")
          }
          .onFailure { error, _ -> log("Camera permission check: ${error.description}") }
      if (!granted && requestPermission != null) {
        granted = requestPermission(Permission.CAMERA) == PermissionStatus.Granted
      }
      if (!_state.value.running) return@launch
      if (!granted) {
        if (requestPermission == null) MediaWatch.beep(starting = false)
        fail(
            if (requestPermission == null) {
              "Pas d'accès permanent à la caméra. Démarre une fois depuis l'appli et choisis Toujours autoriser dans Meta AI."
            } else {
              "Meta AI n'a pas donné accès à la caméra des lunettes"
            },
        )
        shutdown()
        return@launch
      }
      try {
        if (!serviceStarted) KeepAliveService.start(app)
        serviceStarted = true
      } catch (e: Exception) {
        log("Could not start background mode: ${e.message}")
      }
      openSession()
    }
  }

  /** No picture at all: the glasses are only microphone and speaker, like a headset. */
  private fun startVoiceOnly() {
    if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      fail("Donne d'abord l'autorisation du micro")
      return
    }
    update { it.copy(running = true, phase = Phase.CONNECTING, error = null) }
    try {
      if (!serviceStarted) KeepAliveService.start(app)
      serviceStarted = true
    } catch (e: Exception) {
      log("Could not start background mode: ${e.message}")
    }
    sessionStarted = true
    streaming = true
    update { it.copy(sessionState = "voix seule", streamState = "caméra coupée") }
    startVoice()
  }

  /** The picture comes from the phone camera; the glasses are only microphone and speaker. */
  private fun startPhoneCamera() {
    if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      fail("Donne d'abord l'autorisation du micro")
      return
    }
    update { it.copy(running = true, phase = Phase.CONNECTING, error = null) }
    try {
      if (!serviceStarted) KeepAliveService.start(app)
      serviceStarted = true
    } catch (e: Exception) {
      log("Could not start background mode: ${e.message}")
    }
    PhoneCamera.start(app) { message ->
      log("Caméra du téléphone : $message")
      fail("Caméra du téléphone : $message")
      shutdown()
    }
    sessionStarted = true
    streaming = true
    update { it.copy(sessionState = "phone camera", streamState = "STREAMING") }
    startVoice()
  }

  /** If the conversation never gets past connecting, start over instead of hanging. */
  private fun armWatchdog() {
    runId += 1
    val id = runId
    startedAt = android.os.SystemClock.elapsedRealtime()
    scope.launch {
      delay(CONNECT_TIMEOUT_MS)
      val s = _state.value
      if (id != runId || !s.running || s.phase != Phase.CONNECTING) return@launch
      log("Still connecting after ${CONNECT_TIMEOUT_MS / 1000} seconds, starting over")
      shutdown()
      if (!retriedOnce) {
        retriedOnce = true
        delay(1000L)
        start(null)
      } else {
        retriedOnce = false
        fail("Connexion impossible. Réessaie.")
        MediaWatch.beep(starting = false)
      }
    }
  }

  fun stop() {
    if (!_state.value.running) return
    log("Stopped")
    shutdown()
  }

  private fun openSession() {
    Wearables.createSession(selector)
        .fold(
            onSuccess = { created ->
              session = created
              // Subscribe before start() so no transition is missed.
              sessionJobs +=
                  scope.launch { created.state.collect { onSessionState(created, it) } }
              sessionJobs +=
                  scope.launch {
                    created.errors.collect { error ->
                      log("Session error: ${error.description}")
                      update { it.copy(error = "Lunettes : ${error.description}") }
                    }
                  }
              created.start()
            },
            onFailure = { error, _ ->
              fail("Impossible d'ouvrir la session avec les lunettes : ${error.description}")
              shutdown()
            },
        )
  }

  private fun onSessionState(current: DeviceSession, value: DeviceSessionState) {
    update { it.copy(sessionState = value.toString()) }
    when (value) {
      DeviceSessionState.STARTED -> {
        sessionStarted = true
        if (camera == null) attachCamera(current) else resumeIfReady()
      }
      DeviceSessionState.PAUSED -> {
        sessionStarted = false
        pauseVoice("Les lunettes ont mis la session en pause")
      }
      DeviceSessionState.STOPPED -> {
        if (_state.value.running) {
          log("The glasses ended the session")
          shutdown()
        }
      }
      else -> Unit
    }
  }

  private fun attachCamera(current: DeviceSession) {
    current
        .addCamera(StreamConfiguration(videoQuality = VideoQuality.HIGH, frameRate = 7))
        .fold(
            onSuccess = { added ->
              camera = added
              val video = added.stream
              stream = video
              sessionJobs +=
                  scope.launch(Dispatchers.Default) {
                    video.videoStream.collect { frame -> Frames.offer(frame) }
                  }
              sessionJobs += scope.launch { video.state.collect { onStreamState(it) } }
              sessionJobs +=
                  scope.launch {
                    video.errorStream.collect { error ->
                      log("Video stream error: ${error.description}")
                    }
                  }
              video.start().onFailure { error, _ ->
                log("Video stream did not start: ${error.description}")
              }
              // Voice still works if the picture never arrives; say so and carry on without it.
              sessionJobs +=
                  scope.launch {
                    delay(STREAM_WAIT_MS)
                    if (_state.value.running && !streaming && !voiceActive) {
                      log("No video from the glasses after 10 seconds, continuing without it")
                      startVoice()
                    }
                  }
            },
            onFailure = { error, _ ->
              fail("Caméra des lunettes indisponible : ${error.description}")
              shutdown()
            },
        )
  }

  private fun onStreamState(value: StreamState) {
    update { it.copy(streamState = value.toString()) }
    when (value) {
      StreamState.STREAMING -> {
        streaming = true
        resumeIfReady()
      }
      // A single tap on the temple pauses the stream and a second one resumes it; the
      // conversation follows, which makes the tap a hands-free pause button.
      StreamState.PAUSED -> {
        streaming = false
        pauseVoice("En pause. Appuie sur la branche pour reprendre")
      }
      StreamState.STOPPED,
      StreamState.CLOSED -> streaming = false
      else -> Unit
    }
  }

  private fun resumeIfReady() {
    if (_state.value.running && sessionStarted && streaming && !voiceActive) startVoice()
  }

  private fun shutdown() {
    runId += 1
    voiceActive = false
    locationFeed?.cancel()
    locationFeed = null
    lastFedPlace = ""
    turnJob?.cancel()
    turnJob = null
    stt?.destroy()
    stt = null
    tts?.stop()
    live?.stop()
    live = null
    liveHandle = null
    liveAttempt = 0
    liveDrops = 0
    liveTurnDone = true
    AudioRouter.disable(app)
    sessionJobs.forEach { it.cancel() }
    sessionJobs.clear()
    PhoneCamera.stop()
    TripGuard.stop()
    WalkGuide.stop()
    Places.unwatch(app)
    runCatching { camera?.stop() }
    runCatching { session?.stop() }
    camera = null
    stream = null
    session = null
    sessionStarted = false
    streaming = false
    history.clear()
    Frames.reset()
    // In standby the service stays up, waiting for the next gesture.
    if (serviceStarted && !_state.value.standby) {
      KeepAliveService.stop(app)
      serviceStarted = false
    }
    update {
      it.copy(
          running = false,
          phase = Phase.IDLE,
          partial = "",
          sessionState = "—",
          streamState = "—",
      )
    }
  }

  // ---- conversation: voice side ----

  private fun startVoice() {
    if (voiceActive) return
    voiceActive = true
    if (_state.value.liveMode) {
      startLive()
      return
    }
    scope.launch {
      val settings = _state.value
      val routed = settings.glassesMic && AudioRouter.enable(app)
      if (settings.glassesMic && !routed) {
        log("Glasses microphone unavailable over Bluetooth, using the phone microphone")
      }
      if (!voiceActive) return@launch

      val speech = tts ?: Tts(app) { ok -> if (!ok) log("Text-to-speech failed to start") }.also { tts = it }
      withTimeoutOrNull(3000) { while (!speech.ready) delay(50) }
      if (!speech.configure(speechLanguage(), routed)) {
        log("The phone has no text-to-speech voice for ${speechLanguage()}")
      }

      val recognizer = stt ?: Stt(app, sttCallbacks).also { stt = it }
      if (!recognizer.isAvailable()) {
        fail("Ce téléphone n'a pas de reconnaissance vocale")
        shutdown()
        return@launch
      }
      if (voiceActive) listen()
    }
  }

  private fun pauseVoice(reason: String) {
    if (!voiceActive) return
    voiceActive = false
    turnJob?.cancel()
    turnJob = null
    stt?.cancel()
    tts?.stop()
    // The live session is closed too; its handle lets the next one pick the conversation up.
    live?.stop()
    live = null
    liveAttempt = 0
    // Free the hands-free link so music can play through the glasses while paused.
    AudioRouter.disable(app)
    log(reason)
    update { it.copy(phase = Phase.PAUSED, partial = "") }
  }

  private fun listen() {
    if (!voiceActive) return
    update { it.copy(phase = Phase.LISTENING, partial = "") }
    try {
      stt?.start(speechLanguage())
    } catch (e: Exception) {
      log("Speech recognition did not start: ${e.message}")
      listenAfter(1000)
    }
  }

  private fun speechLanguage(): String =
      _state.value.language.ifBlank { Locale.getDefault().toLanguageTag() }

  private fun listenAfter(delayMs: Long) {
    scope.launch {
      delay(delayMs)
      if (voiceActive && turnJob?.isActive != true) listen()
    }
  }

  private val sttCallbacks =
      object : Stt.Callbacks {
        override fun onSpeechStart() {}

        override fun onPartial(text: String) {
          update { it.copy(partial = text) }
        }

        override fun onFinal(text: String) {
          errorStreak = 0
          onUtterance(text)
        }

        override fun onError(code: Int) {
          when (code) {
            // Nobody spoke: just listen again.
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> listenAfter(150)
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
              stt?.cancel()
              listenAfter(500)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
              fail("Pas d'accès au micro")
              shutdown()
            }
            else -> {
              errorStreak += 1
              log("Speech recognition error $code")
              listenAfter(if (errorStreak > 5) 3000 else 800)
            }
          }
        }
      }

  private fun onUtterance(text: String) {
    val heard = text.trim()
    if (heard.isEmpty()) {
      listen()
      return
    }
    var question = heard
    val wakeWord = _state.value.wakeWord.trim()
    if (wakeWord.isNotEmpty()) {
      // With a wake word set, everything that does not contain it is ignored.
      val index = heard.lowercase().indexOf(wakeWord.lowercase())
      if (index < 0) {
        listen()
        return
      }
      val after = (index + wakeWord.length).coerceAtMost(heard.length)
      question = heard.substring(after).trim().trimStart(',', '.', '!', '?', ' ')
      if (question.isEmpty()) {
        listen()
        return
      }
    }
    turnJob = scope.launch { runTurn(question) }
  }

  private suspend fun runTurn(question: String) {
    val startedAt = SystemClock.elapsedRealtime()
    update {
      it.copy(
          phase = Phase.THINKING,
          question = question,
          answer = "",
          partial = "",
          latencyMs = null,
          error = null,
      )
    }

    val jpeg = withContext(Dispatchers.Default) { acquireFrame() }
    val preview = withContext(Dispatchers.Default) { jpeg?.let { Frames.preview(it) } }
    update { it.copy(frame = preview, frameInfo = Frames.info) }
    if (jpeg == null) log("No frame from the glasses, answering without a picture")

    val answer = StringBuilder()
    val chunker = SentenceChunker()
    var spoke = false
    fun say(sentence: String) {
      val clean = cleanForSpeech(sentence)
      if (clean.isEmpty()) return
      if (!spoke) {
        spoke = true
        val latency = SystemClock.elapsedRealtime() - startedAt
        update { it.copy(phase = Phase.SPEAKING, latencyMs = latency) }
      }
      tts?.speak(clean)
    }

    try {
      val settings = _state.value
      var forceRefresh = false
      var effort: String? = "low"
      var tries = 0
      while (true) {
        tries += 1
        try {
          val token = ChatGptAuth.accessToken(app, forceRefresh)
          val body =
              Responses.buildBody(
                  model = settings.model,
                  instructions = instructions(jpeg != null),
                  history = history.toList(),
                  question = question,
                  jpeg = jpeg,
                  reasoningEffort = effort,
              )
          Responses.stream(token, body).collect { delta ->
            answer.append(delta)
            update { it.copy(answer = answer.toString()) }
            chunker.push(delta).forEach { say(it) }
          }
          break
        } catch (e: ApiException) {
          val canRetry = tries < 3 && answer.isEmpty()
          if (canRetry && e.status == 401) {
            forceRefresh = true
            continue
          }
          // Not every model takes a reasoning effort; ask again without it.
          val aboutReasoning = (e.message ?: "").contains("reasoning", ignoreCase = true)
          if (canRetry && e.status == 400 && effort != null && aboutReasoning) {
            effort = null
            continue
          }
          throw e
        }
      }
      chunker.flush()?.let { say(it) }

      val text = answer.toString().trim()
      if (text.isNotEmpty()) {
        history.addLast(Turn(question, text))
        while (history.size > MAX_HISTORY) history.removeFirst()
      }
      awaitSpeechEnd()
    } catch (e: CancellationException) {
      throw e
    } catch (e: AuthException) {
      fail(e.message ?: "Entra en ChatGPT")
      update { it.copy(signedIn = ChatGptAuth.isSignedIn(app)) }
      shutdown()
      return
    } catch (e: Exception) {
      val limit = e is ApiException && e.status == 429
      fail(
          if (limit) "Limite du forfait ChatGPT atteinte. Voir chatgpt.com/settings/usage"
          else "La requête à ChatGPT a échoué : ${e.message}",
      )
      tts?.speak(spokenError(limit))
      awaitSpeechEnd()
    }
    listen()
  }

  /** Spoken in the recognition language; the text-to-speech voice cannot read another one. */
  private fun spokenError(limit: Boolean): String {
    val russian = speechLanguage().startsWith("ru", ignoreCase = true)
    return when {
      limit && russian -> "Лимит подписки исчерпан."
      limit -> "Plan limit reached."
      russian -> "Ошибка запроса."
      else -> "Request failed."
    }
  }

  /** Listening must not start while the answer is still playing, or it would hear itself. */
  private suspend fun awaitSpeechEnd() {
    val speech = tts ?: return
    delay(150)
    while (speech.isSpeaking) delay(100)
    delay(250)
  }

  /** Runs off the main thread. Video frames are instant; a photo is sharper but takes longer. */
  private suspend fun acquireFrame(): ByteArray? {
    val photoFirst = _state.value.photoMode
    if (photoFirst) capturePhotoJpeg()?.let { return it }
    Frames.latestJpeg()?.let { return it }
    return if (photoFirst) null else capturePhotoJpeg()
  }

  private suspend fun capturePhotoJpeg(): ByteArray? {
    val video = stream ?: return null
    if (!streaming) return null
    var result: ByteArray? = null
    withTimeoutOrNull(PHOTO_TIMEOUT_MS) {
      video
          .capturePhoto()
          .onSuccess { photo ->
            result =
                when (photo) {
                  is PhotoData.Bitmap -> Frames.bitmapToJpeg(photo.bitmap)
                  is PhotoData.HEIC -> Frames.heicToJpeg(photo.data)
                }
          }
          .onFailure { error, _ -> log("Photo from the glasses: ${error.description}") }
    }
    return result
  }

  private fun instructions(hasImage: Boolean): String {
    val picture =
        if (hasImage) {
          "A frame from the glasses camera is attached to the question: it is what the user " +
              "sees right now. Use it when the question is " +
              "about what is in front of them, and do not describe it unasked. " +
              LOW_VISION_RULES
        } else {
          "There is no camera frame right now. If the question is about what is in front of " +
              "the user, say that you cannot see it."
        }
    return "You are a voice assistant in Ray-Ban Meta smart glasses. " + USER_CONTEXT +
        "He talks to you out loud and your answer is read aloud. Answer in French, briefly " +
        "and naturally, like a friend in conversation: one to three short sentences unless " +
        "he asks for more, with no lists, markup, emoji or links. " +
        picture
  }

  // Shared by both assistants: who the user is and how to describe what the camera sees.
  private const val USER_CONTEXT =
      "The user is Nicolas, a stage hypnotist and mentalist (his brand is HypnoNico) who lives " +
          "in Avignon, in the south of France. Always speak French to him, whatever language " +
          "he, the people around him, signs or announcements use, unless he explicitly asks " +
          "you to speak another language or to translate something. Use tu, not vous. "

  private const val LOW_VISION_RULES =
      "When asked about the surroundings or what is in front of him, describe what matters " +
          "briefly: the kind of place, the main objects and people, and any text he asks " +
          "about, read exactly. If the image is blurry, dark or cut off, or you are not sure, " +
          "say so and ask him to move closer or turn his head. Never guess and never invent " +
          "text or details. For anything safety-critical such as crossing a street, " +
          "medication, stairs or moving vehicles, say you may be wrong and that he must not " +
          "rely on you alone. You only see about one picture per second, so you cannot judge " +
          "the speed of moving things. When you read a sign, label or announcement in another " +
          "language, read the key words in the original language and then translate them into " +
          "French."

  private fun cleanForSpeech(text: String): String =
      text.replace(Regex("[*#`_>|]"), "").replace(Regex("\\s+"), " ").trim()

  // ---- conversation: live voice ----

  private fun startLive() {
    scope.launch {
      val key = SecureStore.get(app, GEMINI_KEY)
      if (key == null) {
        fail("Pas de clé Gemini", spoken = "Il manque la clé Gemini dans les réglages.")
        shutdown()
        return@launch
      }
      val wantGlasses = _state.value.glassesMic
      val onGlasses = AudioRouter.enableCall(app, wantGlasses)
      if (wantGlasses && !onGlasses) {
        log("Glasses audio unavailable over Bluetooth, using the phone")
      }
      if (voiceActive) connectLive(key)
    }
  }

  /**
   * Every half minute, when the position is fresh and the street has changed, it is handed to the
   * model as silent context. "Where am I" then has an answer even if the model never calls the
   * tool, and in basic setup, which has no tools at all.
   */
  private fun startLocationFeed() {
    if (locationFeed?.isActive == true) return
    lastFedPlace = ""
    locationFeed =
        scope.launch {
          while (true) {
            val session = live
            if (session != null && session.isAlive) {
              val sentence =
                  withContext(Dispatchers.IO) {
                    val fix = Places.here(app)
                    if (fix == null || System.currentTimeMillis() - fix.time > 120_000L) null
                    else {
                      val street = Places.streetAt(app, fix.latitude, fix.longitude)
                      if (street.isBlank()) null
                      else "$street (accuracy ${fix.accuracy.toInt()} metres)"
                    }
                  }
              if (sentence != null && sentence != lastFedPlace) {
                lastFedPlace = sentence
                log("Position envoyée au modèle : $sentence")
                session.context(
                    "The user's current street is: " + sentence +
                        ". Use it when they ask where they are; never bring it up unasked.",
                )
              }
            }
            delay(30_000L)
          }
        }
  }

  private fun connectLive(key: String) {
    live?.stop()
    val events = LiveEvents()
    val session =
        GeminiLive(
            apiKey = key,
            instructions = liveInstructions(),
            resumeHandle = if (liveAttempt == 0) liveHandle else null,
            fullSetup = liveAttempt < 2,
            bargeIn = _state.value.bargeIn,
            inputDevice = AudioRouter.inputDevice(app),
            callAudio = AudioRouter.isRouted,
            frameSource = { if (_state.value.voiceOnly) null else Frames.latestJpeg(LIVE_JPEG_QUALITY) },
            guideIntervalMs = if (_state.value.guideMode) GUIDE_INTERVAL_MS else 0L,
            toolHandler = { name, args ->
              log("Outil : $name $args")
              val answer = Tools.handle(app, name, args)
              log("Réponse : ${answer.toString().take(300)}")
              answer
            },
            events = events,
        )
    events.owner = session
    live = session
    update { it.copy(phase = Phase.CONNECTING, partial = "") }
    session.start()
  }

  /** Session callbacks come from background threads; each is replayed on the main thread. */
  private class LiveEvents : GeminiLive.Events {
    var owner: GeminiLive? = null

    /** Drops callbacks from a session that has since been replaced or stopped. */
    private fun onMain(block: () -> Unit) {
      scope.launch { if (live === owner && voiceActive) block() }
    }

    override fun onReady() = onMain {
      liveDrops = 0
      retriedOnce = false
      autoRestarted = false
      liveTurnDone = true
      log(if (liveAttempt < 2) "Gemini Live connected" else "Gemini Live connected, basic setup")
      // In basic setup there are no tools: the user should hear that location, routes and notes
      // are off, instead of asking "¿dónde estoy?" into silence.
      if (liveAttempt >= 2) {
        owner?.sayExact("Attention : je suis en mode simple. Je peux discuter, mais sans itinéraires ni notes.")
      }
      startLocationFeed()
      if (beepOnReady) {
        beepOnReady = false
        readyBeep()
      }
      update { it.copy(phase = Phase.LISTENING, error = null) }
    }

    override fun onUserText(delta: String) = onMain {
      if (liveTurnDone) {
        liveTurnDone = false
        update { it.copy(question = delta, answer = "") }
      } else {
        update { it.copy(question = it.question + delta) }
      }
    }

    override fun onModelText(delta: String) = onMain {
      if (liveTurnDone) {
        liveTurnDone = false
        update { it.copy(question = "", answer = delta) }
      } else {
        update { it.copy(answer = it.answer + delta) }
      }
    }

    override fun onModelSpeaking(speaking: Boolean) = onMain {
      update { it.copy(phase = if (speaking) Phase.SPEAKING else Phase.LISTENING) }
    }

    override fun onTurnComplete() = onMain {
      liveTurnDone = true
      val s = _state.value
      remember(s.question, s.answer)
    }

    override fun onResumeHandle(handle: String) = onMain { liveHandle = handle }

    override fun onGoAway() = onMain {
      // The server ends every connection after about ten minutes and says so in advance.
      val key = SecureStore.get(app, GEMINI_KEY)
      if (key != null) {
        log("Gemini is moving the conversation to a new connection")
        liveAttempt = 0
        connectLive(key)
      }
    }

    override fun onFrameSent(jpeg: ByteArray) {
      val preview = Frames.preview(jpeg)
      onMain { update { it.copy(frame = preview, frameInfo = Frames.info) } }
    }

    override fun onClosed(reason: String, wasReady: Boolean) = onMain {
      val key = SecureStore.get(app, GEMINI_KEY)
      if (key == null) {
        shutdown()
        return@onMain
      }
      val badKey =
          reason.contains("API key", ignoreCase = true) ||
              reason.contains("HTTP 401") ||
              reason.contains("HTTP 403")
      val outOfQuota =
          reason.contains("quota", ignoreCase = true) ||
              reason.contains("RESOURCE_EXHAUSTED") ||
              reason.contains("HTTP 429")
      when {
        badKey -> {
          fail("Gemini a refusé la clé : $reason", spoken = "Gemini a refusé la clé. Vérifie la clé dans les réglages.")
          shutdown()
        }
        outOfQuota -> {
          fail("Quota Gemini épuisé : $reason", spoken = "Le quota gratuit de Gemini est épuisé. Je ne peux pas continuer avant qu'il se renouvelle.")
          shutdown()
        }
        // Refused before the session opened: retry with fewer options each time.
        !wasReady -> {
          liveAttempt += 1
          if (liveAttempt > 2) {
            fail("Gemini a refusé la connexion : $reason", spoken = "Gemini a refusé la connexion. Je ne peux pas me connecter.")
            shutdown()
          } else {
            log("Gemini closed the connection ($reason), retrying with fewer options")
            connectLive(key)
          }
        }
        else -> {
          liveDrops += 1
          if (liveDrops > 5 && !autoRestarted) {
            // Reconnecting the socket is not enough; rebuild the whole conversation once
            // (audio routing included) before giving up, so the user does not have to
            // stop and start by hand.
            autoRestarted = true
            announce("La connexion ne revient pas. Je relance la conversation.")
            shutdown()
            scope.launch {
              delay(1500)
              if (!_state.value.running) start(null)
            }
          } else if (liveDrops > 5) {
            fail("La connexion avec Gemini coupe sans arrêt : $reason", spoken = "J'ai perdu la connexion avec Gemini et je n'arrive pas à la récupérer. Vérifie le réseau.")
            shutdown()
          } else {
            log("Connection to Gemini lost ($reason), reconnecting")
            liveAttempt = 0
            val dropped = owner
            scope.launch {
              delay(400L * liveDrops)
              if (voiceActive && live === dropped) connectLive(key)
            }
          }
        }
      }
    }

    override fun onLog(message: String) {
      log(message)
    }
  }

  private fun liveInstructions(): String =
      (if (_state.value.voiceOnly) {
        "The camera is switched off for this conversation: you cannot see anything. If he " +
            "asks about what is in front of him, tell him the camera is off and that he can " +
            "turn it back on in the app. "
      } else "") + baseLiveInstructions() + memoryForPrompt()

  private fun baseLiveInstructions(): String =
      "You are a voice assistant in Ray-Ban Meta smart glasses. " + USER_CONTEXT +
          "You hear him and see video from the camera of his glasses: it is what is in front " +
          "of him right now. Talk naturally and briefly in French, like a friend in " +
          "conversation: one to three short sentences unless he asks for more, with no lists, " +
          "markup or emoji. Use the video when asked about what is visible, and do not " +
          "describe it unasked. " +
          LOW_VISION_RULES +
          " Respond to speech addressed to you. Messages that start with [AUTO] are automatic " +
          "checks from the app, not the user: follow them exactly, even though you normally " +
          "do not describe things unasked. The phone sends the user's current street the same " +
          "way as background information: when they ask where they are, answer with the " +
          "newest street you were given (also call where_am_i for the town, the accuracy and " +
          "the distance home, when you have tools), and if you were given none say the phone " +
          "has not found them yet. Never guess a street from the video. Memory: you have two tools. When the user asks you " +
          "to remember something, such as a price, a place or a note, first repeat back exactly " +
          "what you will save (product, price, shop) and ask them to confirm; only after they " +
          "say yes, call save_note. When they ask what they noted, or which shop was cheaper, " +
          "call search_notes and answer from its results only: compare prices per kilo or litre " +
          "when the sizes are known, and say so if the notes are not enough. Never invent a note. " +
          "Trips: when the user says where they are going, such as a stop, a station or an " +
          "address, call set_destination with the place and say the address it returns so they " +
          "can check it is right. The phone then watches the GPS and sends you [AUTO] messages " +
          "as they get close; tell them clearly and briefly. GPS may not work underground, so " +
          "also watch the stop displays and the announcements. If the place is not found, ask " +
          "for a more exact name. Call cancel_destination when the trip is over. Use " +
          "open_directions only if they ask for directions in Google Maps. " +
          "Home: the moment the user says take me home, or says walking or public " +
          "transport after you asked, call the tool in the same turn, before you speak. " +
          "Never only talk about it. When they say take me home, call go_home, tell them " +
          "which home is " +
          "nearest and how far, then ask how they want to go (walking or public transport) " +
          "or recommend the quickest. If walking, call walk_to with place home and speak the " +
          "turns the phone sends. If public transport, call transit_to with place home, then " +
          "read out the nearby stops it returns, with distance and lines, without being " +
          "asked, and help them find the right stop, line and platform from signs and " +
          "displays, and say " +
          "honestly that the minutes until the next ones are only in Google Maps. Use " +
          "save_place when they ask to remember a place. " +
          "Guide mode can be switched by voice at any moment. The instant the user asks you " +
          "to stop commenting, to be quiet, to stop warning them, or just says stop while " +
          "you were speaking up on your own, call guide_mode_off and say it is off. When " +
          "they ask for guide mode, or to be warned about what is around them again, call " +
          "guide_mode_on. Obey either one straight away and do not argue about it. " +
          "Capabilities: if the user asks what you can do or how to use you, explain it in " +
          "plain words, a few things at a time and not all at once, and offer to try one. " +
          "You can: describe what the camera sees, with extra care for small print, labels, " +
          "prices, menus and signs; help in shops; help in stations and public " +
          "transport with lines, platforms and stop signs, translating other " +
          "languages; guide mode, where you speak up on your own about obstacles, steps and " +
          "traffic; a notebook that remembers prices, products, places and notes and compares " +
          "shops; trips, where you warn them by voice and vibration when they are near their " +
          "stop; take me home, either on foot street by street or by public transport with " +
          "Google Maps; saved places such as his home in Avignon, and any others they ask you to " +
          "save; and standby, started with the gesture on the glasses. Be honest about the " +
          "limits: you can be wrong, GPS can fail underground, you cannot read the minutes " +
          "shown in Google Maps, and they should not rely on you alone for safety."

  // ---- plumbing ----

  private fun prefs(): SharedPreferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun update(block: (UiState) -> UiState) {
    _state.update(block)
  }

  /** A message the user must hear even outside a conversation, such as an update notice. */
  fun announce(message: String) {
    log(message)
    speakAloud(message)
  }

  private fun fail(message: String, spoken: String? = null) {
    log(message)
    update { it.copy(error = message) }
    if (spoken != null) speakAloud(spoken)
  }

  /**
   * Says a short French sentence through the phone's own text-to-speech, so an error reaches the
   * user even when the connection to the model is down and nothing else can talk.
   */
  private fun speakAloud(sentence: String) {
    scope.launch {
      val speech = tts ?: Tts(app) { ok -> if (!ok) log("Text-to-speech failed to start") }.also { tts = it }
      withTimeoutOrNull(3000) { while (!speech.ready) delay(50) }
      if (!speech.ready) return@launch
      speech.configure("fr-FR", AudioRouter.isRouted)
      speech.speak(sentence)
    }
  }

  /** Safe from any thread. The log is on screen because there is no other way to see inside. */
  fun log(message: String) {
    Log.i(TAG, message)
    val snapshot =
        synchronized(logLines) {
          logLines.addLast("${clock.format(Date())}  $message")
          while (logLines.size > MAX_LOG) logLines.removeFirst()
          logLines.toList()
        }
    update { it.copy(log = snapshot) }
  }
}
