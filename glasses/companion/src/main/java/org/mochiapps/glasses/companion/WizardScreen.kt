package org.mochiapps.glasses.companion

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * The guided practice on the phone: setup (device, connection, voice and volume, talk style), then a
 * mirror of the glasses practice with its step, instruction and spoken words, and Repeat and Skip.
 * Every screen works with TalkBack; the practice itself is also spoken on the glasses.
 */
@Composable
internal fun WizardScreen(
    runtime: PhoneRuntime, pairDevice: () -> Unit, findDevices: () -> Unit, openGlassesSettings: () -> Unit,
    voiceSettings: @Composable () -> Unit, speedSettings: @Composable () -> Unit,
) {
    val wizard = runtime.wizard
    val eyewear = runtime.eyewear
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            when (wizard.stage) {
                Wizard.Stage.WELCOME -> {
                    Spacer(Modifier.height(24.dp))
                    MochiMark(Modifier.align(Alignment.CenterHorizontally).width(220.dp))
                    Heading("Welcome to MoCHI Glasses", Modifier.align(Alignment.CenterHorizontally), center = true)
                    Text("The Guide is your conference assistant on your glasses. A short practice teaches every gesture and sound, hands-on. It takes about eight minutes.",
                        Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    PrimaryButton("Practice with my glasses", icon = MochiIcons.Glasses, onClick = wizard::useGlasses)
                    TonalButton("I'll use my phone only", icon = MochiIcons.Smartphone, onClick = wizard::usePhone)
                    TextButton(wizard::finish, Modifier.align(Alignment.CenterHorizontally)) { Text("Skip practice") }
                }
                Wizard.Stage.CONNECT -> {
                    StageHeader(1, "Connect your glasses")
                    val connected = eyewear.identity.isNotEmpty()
                    if (connected) Banner("Connected to ${eyewear.identity}.", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, tone = Tone.Success)
                    else {
                        LaunchedEffect(Unit) { findDevices() }
                        // The glasses only answer once their own app is set up for this phone, so say what to do there.
                        val context = androidx.compose.ui.platform.LocalContext.current
                        // Read again with the list: the name needs the Bluetooth permission granted on this screen.
                        val phoneName = remember(eyewear.choices) {
                            runCatching { context.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.name }.getOrNull()
                                ?.takeIf { it.isNotBlank() }
                        }
                        ListGroup("On your glasses") {
                            PanelText("1. Put them on and open MoCHI Glasses HUD from the app list.", muted = false)
                            PanelText("2. Follow its three steps. The last one is choosing this phone" + (phoneName?.let { ", $it." } ?: "."), muted = false)
                        }
                        val devices = eyewear.choices
                        ListGroup("On this phone", footer = "Status: ${eyewear.status}") {
                            if (eyewear.needsNearby) NearbyPermission(eyewear, findDevices)
                            else if (devices.isEmpty()) PanelText("No paired devices yet. Pair your glasses first.")
                            else PanelText("Choose your glasses:")
                            devices.forEach { device ->
                                ListRow(device.name ?: "Device", subtitle = "Ends in " + device.address.takeLast(5),
                                    icon = if (eyewear.looksLikeGlasses(device)) MochiIcons.Glasses else null,
                                    chevron = true) { eyewear.connect(device) }
                            }
                            ListRow("Refresh the list", icon = MochiIcons.Refresh, onClick = findDevices)
                            ListRow("Pair new glasses", subtitle = "Opens Bluetooth settings", icon = MochiIcons.Add, onClick = pairDevice)
                        }
                        LinkTroubleBanner(eyewear)
                    }
                    TextButton(wizard::finish, Modifier.align(Alignment.CenterHorizontally)) { Text("Skip practice") }
                }
                Wizard.Stage.VOICE -> {
                    StageHeader(2, "Voice and volume")
                    Text("The Guide speaks on your glasses. Choose a voice and a speed you like, and set the glasses volume.",
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ListGroup("Voice") {
                        voiceSettings()
                        speedSettings()
                    }
                    ListGroup("Glasses volume") {
                        var level by remember { mutableFloatStateOf(wizard.volume.coerceAtLeast(0f)) }
                        LaunchedEffect(wizard.volume) { if (wizard.volume >= 0) level = wizard.volume }
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            RowIcon(MochiIcons.VolumeUp)
                            Slider(level, { level = it }, onValueChangeFinished = { wizard.changeVolume(level); wizard.sample() },
                                modifier = Modifier.weight(1f).semantics { contentDescription = "Glasses volume" })
                        }
                    }
                    PrimaryButton("Next", onClick = wizard::voiceDone)
                }
                Wizard.Stage.STYLE -> {
                    StageHeader(3, "How do you want to talk?")
                    ListGroup(footer = "You can change this later in Settings, Voice and conversation.") {
                        Column(Modifier.selectableGroup()) {
                            RadioRow("Hands-free (recommended)", wizard.style == TalkStyle.HANDS_FREE,
                                "Hold two fingers once to start. Then just talk: pause to send, talk over the Guide to interrupt, and answer with yes or no.") {
                                wizard.chooseStyle(TalkStyle.HANDS_FREE)
                            }
                            RadioRow("Tap to talk", wizard.style == TalkStyle.TAP,
                                "Tap with two fingers to talk, and tap again to send. Swipe forward for yes, back for no. Good for loud places.") {
                                wizard.chooseStyle(TalkStyle.TAP)
                            }
                        }
                    }
                    PrimaryButton("Start practice", icon = MochiIcons.School, onClick = wizard::startPractice)
                }
                Wizard.Stage.PRACTICE -> Practice(runtime, wizard)
            }
        }
    }
}

@Composable
private fun Heading(text: String, modifier: Modifier = Modifier, center: Boolean = false) =
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium,
        textAlign = if (center) TextAlign.Center else null)

@Composable
private fun StageHeader(number: Int, title: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Setup · $number of 3", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Heading(title)
    }
}

@Composable
private fun Practice(runtime: PhoneRuntime, wizard: Wizard) {
    val step = wizard.step
    val steps = wizard.steps
    val index = steps.indexOf(step)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (index >= 0) "Practice · step ${index + 1} of ${steps.size}" else "Practice", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        if (index >= 0) LinearProgressIndicator(progress = { (index + 1f) / steps.size }, Modifier.fillMaxWidth().clearAndSetSemantics {},
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh, drawStopIndicator = {})
    }
    Heading(step?.title ?: "Starting")
    if (wizard.waitingForLink) {
        Banner(if (runtime.phoneOnly) "Practice is paused at this step." else if (wizard.glassesReady) "Your glasses are connected."
            else "Waiting for your glasses. Practice continues from this step when they connect.",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (runtime.phoneOnly || wizard.glassesReady) PrimaryButton("Continue practice", onClick = wizard::resume)
    } else {
        // The instruction is what to do now; it is announced when it changes.
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary)) {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(MochiIcons.School, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                Text(wizard.instruction, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleMedium)
            }
        }
        val hud = wizard.hud
        if (hud.label.isNotBlank()) {
            // A mirror of the glasses display, drawn like it: light text on black.
            SectionLabel("On the glasses")
            Surface(shape = MaterialTheme.shapes.medium, color = Color.Black, contentColor = Color.White) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(hud.label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        if (hud.checked) Icon(MochiIcons.Check, "Done", Modifier.size(18.dp))
                        if (hud.listening) Icon(MochiIcons.Mic, "Listening", Modifier.size(18.dp))
                    }
                    if (hud.text.isNotBlank()) Text(hud.text, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = .85f))
                    hud.gestures.forEach { (touch, label) ->
                        Text("${touch.name.lowercase().replaceFirstChar { it.uppercase() }}: $label", style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = .7f))
                    }
                }
            }
        }
        if (wizard.caption.isNotBlank()) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(MochiIcons.RecordVoiceOver, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("“" + wizard.caption + "”", style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(wizard::repeat, enabled = !wizard.waitingForLink) {
            Icon(MochiIcons.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Repeat")
        }
        OutlinedButton(wizard::skipStep) { Text("Skip step") }
    }
    TextButton(wizard::finish) { Text("Leave practice") }
}
