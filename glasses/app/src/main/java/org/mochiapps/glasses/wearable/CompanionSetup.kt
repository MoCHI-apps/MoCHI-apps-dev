package org.mochiapps.glasses.wearable

import org.mochiapps.glasses.shared.HudCardView

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Configure a wearer-approved background session. */
class CompanionSetup : ComponentActivity() {
    private val setupVoice by lazy { SetupVoice(this) }
    private var screenLines:List<String> = emptyList()
    private var spoken=false
    private fun announceScreen() {
        if(!hasWindowFocus() || spoken || screenLines.isEmpty())return
        spoken=true
        if(CompanionService.describeSetup?.invoke(screenLines)!=true) setupVoice.speak(screenLines)
    }
    override fun onWindowFocusChanged(hasFocus:Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if(hasFocus) announceScreen() else {spoken=false;setupVoice.stop();CompanionService.leaveSetup?.invoke()}
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (CompanionService.active && granted[Manifest.permission.RECORD_AUDIO] == true)
            startForegroundService(Intent(this, CompanionService::class.java))
        render()
    }
    private val advertise = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) discoverable() }
    private fun discoverable() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            advertise.launch(Manifest.permission.BLUETOOTH_ADVERTISE); return
        }
        val intent = Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
        if (intent.resolveActivity(packageManager) != null) startActivity(intent)
        else startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }
    override fun onCreate(state: Bundle?) { super.onCreate(state) }
    override fun onResume() {
        super.onResume()
        findViewById<android.view.View>(android.R.id.content).visibility=android.view.View.VISIBLE
        spoken=false
        render()
        if (!CompanionService.active && getSharedPreferences("companion_link", MODE_PRIVATE).contains("phone")) {
            startForegroundService(Intent(this, CompanionService::class.java))
            window.decorView.postDelayed({ if (hasWindowFocus() && CompanionService.active) render() },300)
        }
    }
    // Once companion mode runs, leaving this screen ends its task: a task left behind makes Rokid close the whole app.
    override fun onStop() {
        super.onStop()
        if (CompanionService.active && !isChangingConfigurations && !isFinishing) finishAndRemoveTask()
    }
    override fun onPause() {
        if(GuideInputActivity.ownsKeys || PreviewActivity.openingOrActive)
            findViewById<android.view.View>(android.R.id.content).visibility=android.view.View.INVISIBLE
        setupVoice.stop()
        CompanionService.leaveSetup?.invoke()
        super.onPause()
    }

    private fun outline(fill: Int, stroke: Int, width: Int) = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = 18f; setColor(fill); setStroke(width, stroke)
    }

    @SuppressLint("MissingPermission")
    private fun render() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16, 24, 16, 24) }
        setContentView(ScrollView(this).apply { addView(box) })
        val lines=mutableListOf("Companion mode")
        fun label(text: String, dim: Boolean = false) {
            lines.add(text)
            box.addView(TextView(this).apply {
                this.text = text; textSize = if (dim) 14f else 17f; setTextColor(if (dim) DIM else INK); setPadding(6, 14, 6, 8)
            })
        }
        // Touchpad swipes move the focus between buttons, so the focused one is filled.
        fun button(text: String, main: Boolean = false, click: () -> Unit) {
            lines.add(text)
            box.addView(Button(this).apply {
                this.text = text; isAllCaps = false; textSize = if (main) 17f else 15f; stateListAnimator = null
                setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                    intArrayOf(android.graphics.Color.BLACK, INK)))
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), outline(INK, INK, 3))
                    addState(intArrayOf(android.R.attr.state_pressed), outline(INK, INK, 3))
                    addState(intArrayOf(), outline(android.graphics.Color.BLACK, if (main) INK else DIM, if (main) 3 else 2))
                }
                setPadding(20, 18, 20, 18)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 6, 0, 6) }
                setOnClickListener { setupVoice.stop();click() }
            })
        }
        box.addView(HudCardView(this).apply {
            display("Companion mode",gestures=listOf(
                HudCardView.GestureHint(HudCardView.Gesture.HOLD,"Open Guide"),
                HudCardView.GestureHint(HudCardView.Gesture.TAP,"Talk / send")))
        })
        val power = getSystemService(android.os.PowerManager::class.java)
        if (getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted && !power.isIgnoringBatteryOptimizations(packageName)) {
            label("The system may stop the HUD after you leave this screen.")
            button("Allow background HUD") {
                val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                if (request.resolveActivity(packageManager) != null) startActivity(request)
                else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        val hearing = checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
        if (CompanionService.active) {
            label("Ready. Your phone can reach the glasses now. You can return to Home.")
            if (hearing) button("Talk to Guide", main = true) { startService(Intent(this, CompanionService::class.java).setAction("talk")) }
            else button("Allow the microphone, so the Guide can hear you", main = true) { permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }
            button("Stop companion mode") { getSharedPreferences("companion_link", MODE_PRIVATE).edit().remove("phone").apply(); stopService(Intent(this, CompanionService::class.java)); box.postDelayed(::render, 300) }
        } else {
            val required = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.CAMERA)
            when {
                required.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } -> {
                    label("Step 1 of 3", dim = true)
                    label("Let the HUD use Bluetooth, the camera and the microphone.")
                    button("Allow", main = true) { permissions.launch(required + Manifest.permission.RECORD_AUDIO) }
                }
                !HudWindows.allowed(this) && HudWindows.overlaySwitchMissing(this) -> {
                    // These glasses have no "Display over other apps" switch; the gestures service shows the cards instead.
                    label("Step 2 of 3", dim = true)
                    label("Let the HUD show its cards. In Accessibility, open MoCHI Glasses HUD cards, turn it on and allow it, then come back.")
                    button("Open Accessibility", main = true) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                }
                !HudWindows.allowed(this) -> {
                    label("Step 2 of 3", dim = true)
                    label("Let the HUD show cards over other apps. On the next screen, turn it on for MoCHI Glasses HUD, then come back.")
                    button("Open the setting", main = true) {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }
                }
                else -> {
                    label("Step 3 of 3", dim = true)
                    // The phone's last hands-free setting decides how a conversation continues after the hold.
                    lines.add(if (getSharedPreferences("companion_link", MODE_PRIVATE).getBoolean("hands_free", true))
                        "Hold with two fingers to open Guide, then just speak. Pause to send."
                        else "Hold with two fingers to open Guide. Tap with two fingers to talk or send.")
                    label("Choose your phone. Only it can use the glasses until you stop companion mode.")
                    val devices = getSystemService(BluetoothManager::class.java).adapter?.bondedDevices.orEmpty()
                    if (devices.isEmpty()) label("Pair your phone in Bluetooth settings first.")
                    devices.sortedBy { it.name ?: it.address }.filter { it.type != android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE }.forEach { device ->
                        button("${device.name ?: "Phone"} · ${device.address.takeLast(5)}", main = true) {
                            startForegroundService(Intent(this, CompanionService::class.java).putExtra("phone", device.address))
                            finish()
                        }
                    }
                    button("Pair a new phone", click = ::discoverable)
                    if (!hearing) button("Allow the microphone, so the Guide can hear you") { permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }
                }
            }
        }
        label("Optional, in Accessibility settings", dim = true)
        // Where step 2 turns the gestures service on, it is not offered twice.
        if (!HudWindows.gesturesOn(this) && (CompanionService.active || !HudWindows.overlaySwitchMissing(this))) button("Guide gestures over system screens") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button(if (HudDisplayService.enabled(this)) "Display sleep after the Guide" else "Turn the display off after the Guide") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("Include the whole display in recordings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        if(lines!=screenLines){ screenLines=lines.toList();spoken=false };announceScreen()
    }

    private companion object {
        val INK = 0xff50ff50.toInt()
        val DIM = 0xff2f9a2f.toInt()
    }
}
