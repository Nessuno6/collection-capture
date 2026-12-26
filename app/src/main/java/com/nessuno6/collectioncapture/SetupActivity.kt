package com.nessuno6.collectioncapture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nessuno6.collectioncapture.oneui.OneUi
import com.nessuno6.collectioncapture.oneui.OneUiCapsuleButton
import com.nessuno6.collectioncapture.oneui.OneUiCardGroup
import com.nessuno6.collectioncapture.oneui.OneUiDimens
import com.nessuno6.collectioncapture.oneui.OneUiListRow
import com.nessuno6.collectioncapture.oneui.OneUiShapes
import com.nessuno6.collectioncapture.oneui.OneUiTextButton
import com.nessuno6.collectioncapture.oneui.OneUiTheme
import com.nessuno6.collectioncapture.updater.GitHubUpdater
import com.nessuno6.collectioncapture.updater.UpdateInfo
import kotlinx.coroutines.launch

class SetupActivity : ComponentActivity() {
    private var micGrantedState by mutableStateOf(false)

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micGrantedState = granted
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        micGrantedState = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        setContent {
            OneUiTheme {
                SetupScreen(
                    micGranted = micGrantedState,
                    onRequestMic = { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onOpenAccessibility = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onOpenOverlayPermission = {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName"),
                            ),
                        )
                    },
                    onTestCapture = {
                        moveTaskToBack(true)
                        CollectionCaptureService.requestCapture(delayMs = 350L)
                    },
                    onTestVoice = {
                        if (!micGrantedState) {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            CollectionCaptureService.requestVoiceCapture(this)
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        micGrantedState = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }
}

@Composable
private fun SetupScreen(
    micGranted: Boolean,
    onRequestMic: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenOverlayPermission: () -> Unit,
    onTestCapture: () -> Unit,
    onTestVoice: () -> Unit,
) {
    val c = OneUi.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var serviceActive by remember { mutableStateOf(CollectionCaptureService.isRunning()) }
    var voiceServiceActive by remember { mutableStateOf(VoiceNoteShortcutService.isRunning()) }
    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var voiceComboEnabled by remember { mutableStateOf(CollectionCaptureService.isVoiceComboEnabled(ctx)) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var downloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                serviceActive = CollectionCaptureService.isRunning()
                voiceServiceActive = VoiceNoteShortcutService.isRunning()
                canDrawOverlays = Settings.canDrawOverlays(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(Unit) {
        GitHubUpdater.checkForUpdateIfStale(ctx)?.getOrNull()?.let { updateInfo = it }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = OneUiDimens.PageMargin, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(24.dp))
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(OneUiShapes.Card)
                    .background(
                        Brush.linearGradient(
                            listOf(
                                Color(0xFF5CAEFF), // ONEUI-OK: icon blue gradient
                                Color(0xFF2E74F8), // ONEUI-OK: icon blue gradient
                                Color(0xFF1744BE), // ONEUI-OK: icon blue gradient
                            ),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.oui_ic_screen_capture),
                    contentDescription = null,
                    tint = Color(0xFFFCFCFF),
                    modifier = Modifier.size(30.dp),
                )
            }
            Spacer(Modifier.height(14.dp))
            Text("Save to Collection", style = OneUi.type.hero, color = c.onSurface)
            Spacer(Modifier.height(24.dp))

            OneUiCardGroup {
                OneUiListRow(
                    title = "Accessibility service",
                    value = if (serviceActive) "Ready" else null,
                    summary = if (serviceActive) null else "Off",
                    leadingIcon = painterResource(R.drawable.oui_ic_screen_capture),
                    showDivider = serviceActive,
                    trailing = {
                        OneUiTextButton(if (serviceActive) "Settings" else "Enable", onClick = onOpenAccessibility)
                    },
                    onClick = onOpenAccessibility,
                )
                if (serviceActive) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    ) {
                        OneUiCapsuleButton("Test capture", onClick = onTestCapture)
                        OneUiCapsuleButton("Voice note", onClick = onTestVoice)
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Column(Modifier.fillMaxWidth()) {
                OneUiCardGroup {
                    OneUiListRow(
                        title = "Voice note shortcut",
                        value = if (voiceComboEnabled) "Side & Volume up" else "Off",
                        showDivider = true,
                        trailing = {
                            Switch(
                                checked = voiceComboEnabled,
                                onCheckedChange = { enabled ->
                                    voiceComboEnabled = enabled
                                    CollectionCaptureService.setVoiceComboEnabled(ctx, enabled)
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color(0xFFFCFCFF),
                                    checkedTrackColor = c.accent,
                                    uncheckedThumbColor = Color(0xFFFCFCFF),
                                    uncheckedTrackColor = c.divider,
                                    uncheckedBorderColor = Color.Transparent,
                                ),
                            )
                        },
                        onClick = {
                            val next = !voiceComboEnabled
                            voiceComboEnabled = next
                            CollectionCaptureService.setVoiceComboEnabled(ctx, next)
                        },
                    )
                    OneUiListRow(
                        title = "Microphone (on-device voice)",
                        value = if (micGranted) "Allowed" else null,
                        summary = if (micGranted) null else "Required to transcribe voice notes inside the floating pill",
                        showDivider = true,
                        trailing = if (!micGranted) {
                            { OneUiTextButton("Allow", onClick = onRequestMic) }
                        } else {
                            null
                        },
                        onClick = if (!micGranted) onRequestMic else null,
                    )
                    OneUiListRow(
                        title = "Assign Side + Volume up",
                        value = if (voiceServiceActive) "Ready" else null,
                        summary = "In Accessibility → Installed apps → My Collection voice note, turn on the shortcut for Side and Volume up buttons",
                        showDivider = false,
                        trailing = {
                            OneUiTextButton("Set up", onClick = onOpenAccessibility)
                        },
                        onClick = onOpenAccessibility,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Press Side and Volume up together from any screen to record a voice note. When you finish speaking, System Intelligence transcribes it on-device (Italian or English) and sends the transcript to your paired device for analysis.",
                    style = OneUi.type.listSecondary,
                    color = c.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            Spacer(Modifier.height(14.dp))

            OneUiCardGroup {
                OneUiListRow(
                    title = "Version ${BuildConfig.VERSION_NAME}",
                    value = if (updateInfo?.hasUpdate == true) "Update ${updateInfo?.latestVersion}" else null,
                    leadingIcon = painterResource(R.drawable.oui_ic_info),
                    showDivider = updateInfo?.hasUpdate == true,
                    trailing = {
                        if (checkingUpdate) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            OneUiTextButton("Check") {
                                scope.launch {
                                    checkingUpdate = true
                                    GitHubUpdater.checkForUpdate(ctx).getOrNull()?.let { updateInfo = it }
                                    checkingUpdate = false
                                }
                            }
                        }
                    },
                    onClick = {
                        scope.launch {
                            checkingUpdate = true
                            GitHubUpdater.checkForUpdate(ctx).getOrNull()?.let { updateInfo = it }
                            checkingUpdate = false
                        }
                    },
                )
                val info = updateInfo
                if (info != null && info.hasUpdate && info.apkDownloadUrl != null) {
                    Column(Modifier.padding(16.dp)) {
                        if (downloadingUpdate) {
                            LinearProgressIndicator(
                                progress = { downloadProgress },
                                modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                color = c.accent,
                            )
                        } else {
                            OneUiCapsuleButton("Update to ${info.latestVersion}") {
                                scope.launch {
                                    downloadingUpdate = true
                                    GitHubUpdater.downloadAndInstallApk(ctx, info.apkDownloadUrl) { p ->
                                        downloadProgress = p
                                    }
                                    downloadingUpdate = false
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
