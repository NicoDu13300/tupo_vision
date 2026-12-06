package com.keonyrus.tupovision

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Accent = Color(0xFF19C37D)
private val Warning = Color(0xFFFFB454)

class MainActivity : ComponentActivity() {

  private val androidPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { Engine.refreshEnvironment() }

  private val startPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { _ ->
        Engine.start(::requestWearablesPermission)
      }

  // Camera access on the glasses is granted in the Meta AI app, which this launcher opens.
  private val permissionMutex = Mutex()
  private var permissionContinuation: CancellableContinuation<PermissionStatus>? = null
  private val wearablesPermission =
      registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        val status = result.getOrDefault(PermissionStatus.Denied)
        permissionContinuation?.resume(status)
        permissionContinuation = null
      }

  private suspend fun requestWearablesPermission(permission: Permission): PermissionStatus =
      permissionMutex.withLock {
        suspendCancellableCoroutine { continuation ->
          permissionContinuation = continuation
          continuation.invokeOnCancellation { permissionContinuation = null }
          wearablesPermission.launch(permission)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      val state by Engine.state.collectAsStateWithLifecycle()
      MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Color.Black)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
          Screen(
              state = state,
              onGrantPermissions = ::requestAndroidPermissions,
              onInstallMetaAi = ::openMetaAiInStore,
              onRegister = { Engine.register(this) },
              onUnregister = { Engine.unregister(this) },
              onSignIn = { Engine.signIn(this) },
              onStart = {
                val wanted = ArrayList<String>()
                if (Engine.state.value.phoneCamera) wanted.add(Manifest.permission.CAMERA)
                wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
                wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                val missing =
                    wanted.filter {
                      checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    }
                if (missing.isEmpty()) {
                  Engine.start(::requestWearablesPermission)
                } else {
                  startPermissions.launch(missing.toTypedArray())
                }
              },
              onCopyLog = ::copyLog,
              onNotificationAccess = ::openNotificationAccess,
          )
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    Engine.refreshEnvironment()
  }

  private fun requestAndroidPermissions() {
    val wanted = ArrayList<String>()
    wanted.addAll(Engine.REQUIRED_PERMISSIONS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      wanted.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    androidPermissions.launch(wanted.toTypedArray())
  }

  private fun openMetaAiInStore() {
    val page = "details?id=com.facebook.stella"
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://$page")))
    } catch (e: Exception) {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/$page")))
    }
  }

  private fun openNotificationAccess() {
    runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
  }

  private fun copyLog() {
    val clipboard = getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText("Tupo Vision log", Engine.logText()))
  }
}

@Composable
private fun Screen(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
    onSignIn: () -> Unit,
    onStart: () -> Unit,
    onCopyLog: () -> Unit,
    onNotificationAccess: () -> Unit,
) {
  Column(
      modifier =
          Modifier.fillMaxSize()
              .safeDrawingPadding()
              .verticalScroll(rememberScrollState())
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("Tupo Vision", style = MaterialTheme.typography.headlineSmall)

    val error = state.error
    if (error != null) {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(error, color = Warning)
          TextButton(onClick = { Engine.clearError() }) { Text("Fermer") }
        }
      }
    }

    ConversationSection(state, onStart)
    GlassesSection(state, onGrantPermissions, onInstallMetaAi, onRegister, onUnregister)
    AssistantSection(state)
    if (!state.liveMode) ChatGptSection(state, onSignIn)
    SettingsSection(state, onNotificationAccess)
    LogSection(state, onCopyLog)
  }
}

@Composable
private fun ConversationSection(state: UiState, onStart: () -> Unit) {
  val assistantReady = if (state.liveMode) state.geminiKeySet else state.signedIn
  val ready = assistantReady && (state.voiceOnly || state.phoneCamera || state.registered) && state.permissionsGranted
  Section("Conversation") {
    Button(
        onClick = { if (state.running) Engine.stop() else onStart() },
        enabled = state.running || ready,
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
      Text(if (state.running) "Arrêter" else "Démarrer la conversation")
    }
    if (!ready && !state.running) {
      Text(
          "Termine d'abord les étapes ci-dessous : autorisations, liaison des lunettes et " +
              if (state.liveMode) "une clé Gemini." else "connexion à ChatGPT.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    Text(state.phase.label, style = MaterialTheme.typography.titleMedium, color = Accent)
    if (state.partial.isNotEmpty()) Text("… ${state.partial}")
    if (state.question.isNotEmpty()) Text("Toi : ${state.question}")
    if (state.answer.isNotEmpty()) {
      Text((if (state.liveMode) "Gemini : " else "GPT : ") + state.answer)
    }
    val latency = state.latencyMs
    if (latency != null) {
      Text(
          "Délai avant la première réponse : %.1f s".format(latency / 1000.0),
          style = MaterialTheme.typography.bodySmall,
      )
    }
    val frame = state.frame
    if (frame != null) {
      Text(
          if (state.liveMode) "Ce qu'il voit en ce moment :" else "Image envoyée avec la question :",
          style = MaterialTheme.typography.bodySmall,
      )
      Image(
          bitmap = frame.asImageBitmap(),
          contentDescription = "Image de la caméra des lunettes",
          modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
          contentScale = ContentScale.Fit,
      )
    }
    if (state.running) {
      Text(
          "Session : ${state.sessionState} · vidéo : ${state.streamState} · " +
              "image : ${state.frameInfo}",
          style = MaterialTheme.typography.bodySmall,
      )
      Text(
          "Un appui sur la branche des lunettes met en pause ; un autre appui reprend.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun GlassesSection(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
) {
  Section("1. Lunettes") {
    StatusLine(state.permissionsGranted, "Autorisations : Bluetooth et micro")
    if (!state.permissionsGranted) {
      OutlinedButton(onClick = onGrantPermissions) { Text("Donner les autorisations") }
    }
    StatusLine(state.metaInstalled, "Appli Meta AI installée")
    if (!state.metaInstalled) {
      OutlinedButton(onClick = onInstallMetaAi) { Text("Ouvrir Meta AI sur Google Play") }
    }
    Text(
        "Active d'abord le Mode développeur dans Meta AI, lunettes portées et " +
            "connectées : Paramètres → Infos de l'appli, appuie cinq fois sur la version, " +
            "active le Mode développeur et appuie sur Activer. Sur ce même écran, appuie sur " +
            "Installer à côté de Device Access Toolkit s'il ne l'est pas. Si Meta AI affiche " +
            "une erreur à l'ouverture du lien, le Mode développeur est coupé : désactive-le, " +
            "réactive-le, redémarre Meta AI et refais la liaison.",
        style = MaterialTheme.typography.bodySmall,
    )
    StatusLine(state.registered, "Appli liée aux lunettes (${state.registration})")
    if (state.registered) {
      StatusLine(state.hasActiveDevice, "Lunettes connectées (appareils : ${state.deviceCount})")
      TextButton(onClick = onUnregister) { Text("Délier") }
    } else {
      OutlinedButton(onClick = onRegister, enabled = state.permissionsGranted) {
        Text("Lier les lunettes via Meta AI")
      }
    }
  }
}

@Composable
private fun AssistantSection(state: UiState) {
  Section("2. Assistant") {
    SettingSwitch(
        title = "Voix en direct (Gemini Live)",
        subtitle =
            "Écoute et parle tout seul, tu peux l'interrompre et il voit la caméra en " +
                "continu. Nécessite une clé Gemini. Désactivé : GPT avec ton forfait ChatGPT.",
        checked = state.liveMode,
        enabled = !state.running,
        onChange = { Engine.setLiveMode(it) },
    )
    if (state.liveMode) {
      StatusLine(state.geminiKeySet, "Clé Gemini enregistrée sur ce téléphone")
      if (state.geminiKeySet) {
        TextButton(onClick = { Engine.clearGeminiKey() }) { Text("Effacer la clé") }
      } else {
        var draft by remember { mutableStateOf("") }
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text("Clé de aistudio.google.com") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            // A password field keeps the key out of keyboard suggestions and learning.
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
              Engine.setGeminiKey(draft)
              draft = ""
            },
            enabled = draft.isNotBlank(),
        ) {
          Text("Enregistrer la clé")
        }
        Text(
            "La clé est chiffrée sur ce téléphone uniquement et n'est envoyée qu'à Google.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
    }
  }
}

@Composable
private fun ChatGptSection(state: UiState, onSignIn: () -> Unit) {
  Section("ChatGPT") {
    StatusLine(state.signedIn, "Forfait ChatGPT connecté")
    if (state.signedIn) {
      var expanded by remember { mutableStateOf(false) }
      Box {
        OutlinedButton(onClick = { expanded = true }) { Text("Modèle : ${state.model}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
          state.models.forEach { id ->
            DropdownMenuItem(
                text = { Text(id) },
                onClick = {
                  Engine.setModel(id)
                  expanded = false
                },
            )
          }
        }
      }
      Text(
          "Les requêtes comptent dans les limites de ton forfait. Utilisation : chatgpt.com/settings/usage",
          style = MaterialTheme.typography.bodySmall,
      )
      TextButton(onClick = { Engine.signOut() }) { Text("Se déconnecter") }
    } else {
      Button(onClick = onSignIn) { Text("Continuer avec ChatGPT") }
      if (state.loginInProgress) {
        Text(
            "En attente de ta connexion dans le navigateur. Si tu as fermé l'onglet, appuie à nouveau.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
      Text(
          "Nécessite un forfait Go, Plus ou Pro. Sur l'écran de connexion, autorise l'appli à utiliser ton forfait.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun SettingsSection(state: UiState, onNotificationAccess: () -> Unit) {
  Section("Réglages") {
    Text(
        "Modifie-les conversation arrêtée ; ils s'appliquent à la suivante.",
        style = MaterialTheme.typography.bodySmall,
    )
    SettingSwitch(
        title = "Mode veille (expérimental)",
        subtitle =
            "Démarrer et arrêter depuis les lunettes. Dans Meta AI, règle Maintenir appuyé " +
                "sur Musique. Quand l'appli de musique démarre avec le téléphone verrouillé ou " +
                "l'écran éteint, cette appli la coupe et lance ou arrête la conversation. La " +
                "musique que tu lances toi-même téléphone en main, en voiture ou sur d'autres " +
                "écouteurs n'est pas touchée. Active-le avec les lunettes sur le nez." +
                if (state.standbyAudio.isNotEmpty()) "\nAppareil suivi : ${state.standbyAudio}" else "",
        checked = state.standby,
        enabled = true,
        onChange = { Engine.setStandby(it) },
    )
    if (!state.mediaAccess) {
      OutlinedButton(onClick = onNotificationAccess) { Text("Donner l'accès aux notifications") }
      Text(
          "Android ne permet de voir quelle appli de musique joue qu'avec cet accès. Tupo " +
              "Vision ne lit aucune notification. Si l'interrupteur est grisé, ouvre " +
              "Paramètres Android → Applications → Tupo Vision → ⋮ → Autoriser les paramètres restreints.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    OutlinedTextField(
        value = state.triggerPackage,
        onValueChange = { Engine.setTriggerPackage(it.trim()) },
        label = { Text("Appli de musique du mode veille (nom du paquet)") },
        supportingText = { Text("Spotify : com.spotify.music. À modifier avec le mode veille désactivé.") },
        singleLine = true,
        enabled = !state.standby,
        modifier = Modifier.fillMaxWidth(),
    )
    SettingSwitch(
        title = "Micro des lunettes",
        subtitle = "Désactive-le si les lunettes entendent moins bien que le téléphone. C'est alors le téléphone qui écoute.",
        checked = state.glassesMic,
        enabled = !state.running,
        onChange = { Engine.setGlassesMic(it) },
    )
    SettingSwitch(
        title = "Interrompre à la voix",
        subtitle =
            "Voix en direct uniquement. Désactive-le s'il se coupe tout seul : " +
                "il n'écoutera plus pendant qu'il parle.",
        checked = state.bargeIn,
        enabled = !state.running,
        onChange = { Engine.setBargeIn(it) },
    )
    SettingSwitch(
        title = "Mode guide",
        subtitle =
            "Voix en direct uniquement. Parle tout seul quand quelque chose de nouveau et " +
                "d'important apparaît (passage piéton, marches, obstacle, panneau), et se " +
                "tait le reste du temps. Peut se tromper ou réagir en retard : ne compte pas " +
                "uniquement sur lui.",
        checked = state.guideMode,
        enabled = !state.running,
        onChange = { Engine.setGuideMode(it) },
    )
    SettingSwitch(
        title = "Voix seule (caméra coupée)",
        subtitle =
            "Gemini t'entend et te répond, mais ne voit rien. Plus discret, et économise " +
                "la batterie. Marche aussi avec des lunettes sans caméra (Ray-Ban Meta Audio) " +
                "ou n'importe quel casque Bluetooth.",
        checked = state.voiceOnly,
        enabled = !state.running,
        onChange = { Engine.setVoiceOnly(it) },
    )
    SettingSwitch(
        title = "Mémoire des conversations",
        subtitle =
            "Gemini se souvient de vos échanges précédents (${state.memoryCount} en mémoire). " +
                "Gardés uniquement sur ce téléphone et envoyés à Google au début de chaque conversation.",
        checked = state.memoryOn,
        enabled = !state.running,
        onChange = { Engine.setMemoryOn(it) },
    )
    if (state.memoryCount > 0) {
      TextButton(onClick = { Engine.clearMemory() }, enabled = !state.running) {
        Text("Effacer la mémoire")
      }
    }
    SettingSwitch(
        title = "Utiliser la caméra du téléphone au lieu de celle des lunettes",
        subtitle =
            "Utile si la connexion aux lunettes échoue. Porte le téléphone sur la poitrine, " +
                "caméra vers l'avant, appli ouverte et écran allumé. Les lunettes peuvent rester " +
                "le micro et le haut-parleur.",
        checked = state.phoneCamera,
        enabled = !state.running,
        onChange = { Engine.setPhoneCamera(it) },
    )
    SettingSwitch(
        title = "Photo au lieu d'image vidéo",
        subtitle = "Mode ChatGPT uniquement. Plus net pour les petits caractères, mais plus lent.",
        checked = state.photoMode,
        enabled = !state.running,
        onChange = { Engine.setPhotoMode(it) },
    )
    OutlinedTextField(
        value = state.language,
        onValueChange = { Engine.setLanguage(it.trim()) },
        label = { Text("Langue de la voix") },
        supportingText = {
          Text("Mode ChatGPT uniquement : code de langue pour comprendre et parler, ex. fr-FR.")
        },
        singleLine = true,
        enabled = !state.running,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.wakeWord,
        onValueChange = { Engine.setWakeWord(it) },
        label = { Text("Mot d'activation (facultatif)") },
        supportingText = { Text("Mode ChatGPT uniquement : ne répond qu'aux phrases contenant ce mot.") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun LogSection(state: UiState, onCopyLog: () -> Unit) {
  Section("Journal") {
    TextButton(onClick = onCopyLog) { Text("Copier le journal") }
    Text(
        state.log.takeLast(60).joinToString("\n"),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    )
  }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      content()
    }
  }
}

@Composable
private fun StatusLine(ok: Boolean, text: String) {
  Text(
      (if (ok) "✓ " else "○ ") + text,
      color = if (ok) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
  )
}

@Composable
private fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
  Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(title)
      Text(subtitle, style = MaterialTheme.typography.bodySmall)
    }
    Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
  }
}
