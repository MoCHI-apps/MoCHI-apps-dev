package org.mochiapps.glasses.companion

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {
    private val runtime by lazy { PhoneRuntime.get(this) }
    private var requestedField: VoiceField? = null
    private val nearby = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if(it)runtime.eyewear.devices()
        else runtime.eyewear.permissionDenied(!shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT))
    }
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val target=requestedField;requestedField=null
        if(it && target!=null)runtime.phoneVoice(target)
        else runtime.failPermission()
    }
    private val phoneMedia = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if(PhoneHudService.permitted(this)) startHandset()
        else android.widget.Toast.makeText(this,"Enable camera and microphone access in Device mode to use the phone camera.",android.widget.Toast.LENGTH_LONG).show()
    }
    private fun startHandset() {
        if(runtime.phoneOnly && PhoneHudService.permitted(this) && !runtime.wizard.active) {
            androidx.core.content.ContextCompat.startForegroundService(this,Intent(this,PhoneHudService::class.java))
        }
    }
    private fun media() {
        if(PhoneHudService.permitted(this)) startHandset()
        else phoneMedia.launch(arrayOf(Manifest.permission.CAMERA,Manifest.permission.RECORD_AUDIO))
    }
    private fun overlay() { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,android.net.Uri.parse("package:"+packageName))) }
    private fun voice(target:VoiceField) {
        if(runtime.wizard.active) return
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)runtime.phoneVoice(target)
        else {runtime.awaitMicPermission(target);requestedField=target;microphone.launch(Manifest.permission.RECORD_AUDIO)}
    }
    private fun devices(){
        if(android.os.Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)
            // Once Android stops asking, only the app's settings page can grant it.
            if(runtime.eyewear.nearbyBlocked) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,android.net.Uri.parse("package:"+packageName)))
            else nearby.launch(Manifest.permission.BLUETOOTH_CONNECT)
        else runtime.eyewear.devices()
    }
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        consumeCallback(intent)
        enableEdgeToEdge(statusBarStyle=androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT,android.graphics.Color.DKGRAY))
        setContent {
            CompanionTheme {
                val wantsHandset = runtime.phoneOnly && !runtime.wizard.active
                androidx.compose.runtime.LaunchedEffect(wantsHandset,runtime.handset) { if(wantsHandset && runtime.handset==null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) startHandset() }
                CompanionScreen(
                    enablePhone=::media,allowOverlay=::overlay,
                    prefs=getSharedPreferences("companion",MODE_PRIVATE), runtime=runtime,
                    activeField=runtime.field, micPhase=runtime.phase, voiceMessage=runtime.voiceMessage,
                    dictation=runtime.dictation, results=runtime.results, localDebug=runtime.localDebug,
                    changeLocalDebug=runtime::changeDebug,eyewear=runtime.eyewear,findDevices=::devices,
                    pairDevice={startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))},
                    onDictate=::voice,promptQuestion={voice(VoiceField.Question)},
                    onCancelDictation={if(!runtime.fromGlasses)runtime.cancelVoice()},
                    onSpeak=runtime::speak,onStopAudio={runtime.stopOutput()},
                    speaking=runtime.speaking
                )
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeCallback(intent)
    }
    private fun consumeCallback(incoming: Intent) {
        if (incoming.action == PhoneHudControls.WRITE) {
            incoming.action = null
            if (runtime.canWriteFromHud) {
                val open = runtime.openPage
                if (open == null) runtime.pendingPage = "write question" else open("write question")
            }
            return
        }
        val uri = incoming.data ?: return
        incoming.data = null
        if (incoming.action == Intent.ACTION_VIEW) runtime.loginCallback(uri)
    }
    override fun onResume() {
        super.onResume()
        runtime.checkWindow()
        runtime.phoneAppVisible=true
        if(runtime.phoneOnly) startHandset()
        if(runtime.allowLink) {
            if (android.os.Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
                runtime.eyewear.devices()
            runtime.eyewear.resumeSelection()
            runtime.eyewear.nudge()
        }
    }
    override fun onPause() { runtime.phoneAppVisible=false;super.onPause() }
    override fun onStop() {
        if((!runtime.phoneOnly || runtime.handset==null) && !runtime.fromGlasses && !runtime.shortcutMic && runtime.phase in setOf(MicPhase.Starting,MicPhase.Recording)) runtime.cancelVoice()
        runtime.stopPhonePreview()
        if (runtime.eyewear.video) runtime.eyewear.closePreview()
        super.onStop()
    }
}
