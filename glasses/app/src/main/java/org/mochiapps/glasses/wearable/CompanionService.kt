package org.mochiapps.glasses.wearable

import android.Manifest
import org.mochiapps.glasses.shared.HudCardView
import org.mochiapps.glasses.shared.VideoProtocol
import org.mochiapps.glasses.shared.InteractionSound
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.BluetoothManager
import android.content.*
import androidx.core.content.ContextCompat
import org.mochiapps.glasses.shared.VoiceCapture
import java.util.concurrent.atomic.AtomicBoolean
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import android.provider.Settings
import androidx.lifecycle.*
import org.mochiapps.glasses.shared.RemoteLink
import kotlinx.coroutines.*
import org.json.JSONObject

/** Wearer-started, one trusted bonded phone, stopped on process death. Camera opens only for explicit tasks. */
class CompanionService : Service(), LifecycleOwner {
    companion object { @Volatile var active = false; private set
        /** How long a paused live reply waits for the wearer's speech to be confirmed. */
        private const val LIVE_HOLD_MS = 800L
        internal var describeSetup:((List<String>)->Boolean)?=null; private set
        internal var leaveSetup:(()->Unit)?=null; private set
    }
    private val registry = LifecycleRegistry(this)
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private var displayWake: PowerManager.WakeLock? = null
    private var sleepAfterDismiss: Job? = null
    private var displaySleepRequestedAt = 0L
    private var wakeAfterSleep = false

    @Suppress("DEPRECATION")
    private fun wakeForAction() {
        sleepAfterDismiss?.cancel()
        sleepAfterDismiss=null
        if(power.isInteractive && displaySleepRequestedAt>0 && SystemClock.elapsedRealtime()-displaySleepRequestedAt<2000) {
            wakeAfterSleep=true
        }
        val display=getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY)
        if ((power.isInteractive && display?.state != android.view.Display.STATE_OFF) || displayWake?.isHeld==true) return
        try {
            displayWake=power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "MoCHI-Glasses:Display").apply { setReferenceCounted(false);acquire(1800) }
        } catch (_: SecurityException) {
            android.util.Log.w("MoCHI-GlassesDisplay","Android denied display wake")
        }
    }

    private fun releaseDisplayWake() {
        displayWake?.takeIf { it.isHeld }?.let { runCatching { it.release() } }
        displayWake=null
    }

    private fun sleepOnDismiss() {
        sleepAfterDismiss?.cancel()
        releaseDisplayWake()
        // Keep the user-initiated recording activity visible across Guide turns.
        if(recordingLease && videoJob?.isActive==true) return
        // A capture Activity may still be finishing. A new session cancels this deferred sleep.
        sleepAfterDismiss=scope.launch {
            delay(120)
            if (power.isInteractive) {
                displaySleepRequestedAt=SystemClock.elapsedRealtime()
                wakeAfterSleep=false
                HudDisplayService.sleep(this@CompanionService) { requested ->
                    if (!requested) { displaySleepRequestedAt=0;wakeAfterSleep=false }
                    android.util.Log.i("MoCHI-GlassesDisplay",if(requested) "Requested display sleep" else "Screen-off service not available")
                }
            }
        }
    }
    override val lifecycle: Lifecycle get() = registry
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences by lazy { getSharedPreferences("companion_link", MODE_PRIVATE) }
    private var recording: Job? = null
    private var voiceId = ""
    private var readyToSend = false
    private val finishVoice = AtomicBoolean()
    private val endCuePlayed = AtomicBoolean()
    private var pendingGesture: String? = null
    private var pendingVoiceCancel=false
    private var returnToGuide=false
    private var manualLiveCancel: (() -> Boolean)? = null
    private var gestureExpires = 0L
    private var lastGesture = 0L
    private val gesture = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothDeviceAction) {
                val d = intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                if (d?.address == phone && intent.getIntExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE,-1) == android.bluetooth.BluetoothDevice.BOND_NONE) {
                    preferences.edit().remove("phone").apply(); stopSelf()
                }
                return
            }
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                val restore = wakeAfterSleep && SystemClock.elapsedRealtime()-displaySleepRequestedAt<2000
                wakeAfterSleep=false;displaySleepRequestedAt=0
                if(restore || sessionCard!=null || captureOwner!=null) wakeForAction()
                return
            }
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                renderCard(read = false)
                return
            }
            if (intent.action==TWO_FINGER_FORWARD || intent.action==TWO_FINGER_BACK) {
                if (swipe(intent.action==TWO_FINGER_FORWARD) && isOrderedBroadcast) abortBroadcast()
                return
            }
            if (intent.action == SYSTEM_AI_HOLD) {
                HudVoiceTap.cancel()
                if (practice && accepted) {
                    if (isOrderedBroadcast) abortBroadcast()
                    practiceGesture("HOLD")
                    return
                }
                if (accepted && isOrderedBroadcast) {
                    // This firmware can collapse a double-finger hold to AI_START while asleep.
                    if (!power.isInteractive) {
                        abortBroadcast()
                        android.util.Log.i("MoCHI-GlassesGestures", "Screen-off hold routed to Guide")
                        voiceGesture()
                    } else if (overlay.visible && sessionCard?.handoff != true) {
                        abortBroadcast()
                        android.util.Log.i("MoCHI-GlassesGestures", "System assistant hold consumed by active Guide")
                    }
                }
                return
            }
            if (!accepted || intent.action != TWO_FINGER_HOLD) return
            HudVoiceTap.cancel()
            val now = SystemClock.elapsedRealtime()
            if (isOrderedBroadcast) abortBroadcast()
            if (now-lastGesture < 550) return
            lastGesture = now
            android.util.Log.i("GuideVoice","Two-finger hold received (ordered=$isOrderedBroadcast)")
            voiceGesture()
        }
    }
    /** A two-finger swipe. Returns true when the HUD handled it. */
    private fun swipe(forward:Boolean):Boolean {
        HudVoiceTap.direction()
        if (practice && accepted) {
            if (forward || backSwipe.accept(SystemClock.elapsedRealtime())) practiceGesture(if (forward) "FORWARD" else "BACK")
            return true
        }
        val ownsGesture = accepted && overlay.visible && sessionCard?.handoff!=true
        if (!ownsGesture) return false
        android.util.Log.i("GuideVoice","HUD handled ${if(forward) "forward" else "backward"} swipe")
        if (forward) { if (forwardSwipe.accept(SystemClock.elapsedRealtime())) confirmQuestion() else android.util.Log.i("GuideVoice","Ignored duplicate two-finger forward swipe") }
        else if(backSwipe.accept(SystemClock.elapsedRealtime())) guideBack()
        else android.util.Log.i("GuideVoice","Ignored duplicate two-finger backward swipe")
        return true
    }

    private fun voiceGesture() {
        wakeForAction()
        if (practice && accepted) { practiceGesture("HOLD"); return }
        if (!accepted) { overlay.show("Connect your phone first");setupVoice.speak(listOf("Connect your phone first"));return }
        if (sessionCard?.handoff == true && foregroundCard == null && messageCard == null) {
            reader.cancel(); renderCard(); return
        }
        if (handsFree && !liveAudioSession) {
            // Hands-free: a hold starts the conversation, resumes paused listening, or sends the open turn now.
            listenPaused=false
            if (recording?.isActive==true) {
                // A hold sends the wearer's own held turn; it replaces a turn the glasses opened by themselves.
                if (heldRecording) { submitTurn(); return }
                android.util.Log.i("GuideVoice","Hold replaces the voice-started turn")
                val open=recording
                open?.cancel()
                scope.launch { open?.join(); requestGuideTurn() }
                return
            }
            if (pendingGesture!=null && SystemClock.elapsedRealtime()<=gestureExpires) return
            stopLivePlayback();reader.cancel()
            requestGuideTurn()
            return
        }
        if (liveAudioSession || recording?.isActive==true || sessionCard!=null) return
        requestGuideTurn()
    }

    private fun tapGuide(): Boolean {
        if (practice && accepted) { practiceGesture("TAP"); return true }
        if(backgroundRecordingCamera && manualLiveGesture!=null) { manualLiveGesture?.invoke();return true }
        if (!accepted || videoJob?.isActive==true && watchLabel!="Recording" || sessionCard?.handoff==true ||
            (!guideTapEnabled && sessionCard==null && messageCard==null)) return false
        if (decisionCard!=null || feedbackCard!=null) {
            android.util.Log.i("GuideVoice","Ignored tap on decision or feedback card: ${(decisionCard?:feedbackCard)?.let { it.label+" / "+it.text.take(80) }}")
            return true
        }
        android.util.Log.i("GuideVoice", "Two-finger tap received")
        if (recording?.isActive == true) requestSend()
        else {
            stopLivePlayback()
            reader.cancel()
            requestGuideTurn()
        }
        return true
    }

    private fun requestGuideTurn(auto:Boolean=false) {
        if (pendingGesture != null && SystemClock.elapsedRealtime() <= gestureExpires) return
        if (!auto && !guideTapEnabled && !quietVoiceStart) InteractionSound.play(InteractionSound.Kind.WORKING)
        clearFeedback()
        val ticket = java.util.UUID.randomUUID().toString()
        pendingGesture = ticket
        pendingVoiceCancel=false
        returnToGuide=sessionCard!=null || decisionCard!=null
        gestureExpires = SystemClock.elapsedRealtime() + 8000
        // A turn the wearer started by speaking records at once: its first words are already buffered.
        val instant=auto || guideTapEnabled && fastTap && !quietVoiceStart
        send(JSONObject().put("type","voiceGesture").put("ticket",ticket).put("instant",instant).put("heard",auto))
        if(instant) recordVoice(ticket,ticket,"",true)
    }
    private fun requestSend() {
        if (readyToSend && finishVoice.compareAndSet(false, true) && guideTapEnabled && !quietVoiceStart) {
            endCuePlayed.set(true)
            VoiceCapture.cue(false)
            inputCard=Card("Thinking","",visualOnly=true)
            if(captureOwner!=null) foregroundCard=inputCard
            renderCard(read=false)
        }
    }
    /** Hands-free: the wearer paused, so the turn is sent as a second tap would. */
    private fun submitTurn() {
        if (!readyToSend || !finishVoice.compareAndSet(false, true)) return
        android.util.Log.i("GuideVoice","Hands-free turn sent after the wearer paused")
        endCuePlayed.set(true)
        VoiceCapture.cue(false)
        inputCard=Card("Thinking","",visualOnly=true)
        if(captureOwner!=null) foregroundCard=inputCard
        renderCard(read=false)
    }

    /*
     * Guided practice (the phone's Wizard). While it runs, the glasses only report gestures and the
     * wearer's speech, and show, say and play what the phone sends. Nothing reaches the Guide.
     */
    private var practice=false
    private var practiceCard:Card?=null
    private var practiceGestures=emptyList<HudCardView.GestureHint>()
    private var practiceListening=false
    private var practiceMic="off"
    private var practiceStream=false
    private var practiceFeed:Job?=null
    /** The practice asks a yes-or-no question (or another short answer), so one short word counts. */
    @Volatile private var practiceAnswers=false
    private var practiceLastGesture=""
    private var practiceLastGestureAt=0L
    private fun practiceGesture(name:String) {
        wakeForAction()
        // The touchpad can report one swipe twice within a few milliseconds.
        val now=SystemClock.elapsedRealtime()
        if (name==practiceLastGesture && now-practiceLastGestureAt<300) {
            android.util.Log.i("MoCHI-Practice","Gesture $name repeated within ${now-practiceLastGestureAt} ms: ignored")
            return
        }
        practiceLastGesture=name;practiceLastGestureAt=now
        val voiced=if (practiceMic=="turn" || practiceMic=="auto") ears.voicedMs else 0
        android.util.Log.i("MoCHI-Practice","Gesture $name (voiced=$voiced ms)")
        send(JSONObject().put("type","practiceGesture").put("gesture",name).put("voicedMs",voiced))
    }
    private fun startPractice(on:Boolean) {
        if (on == practice) { renderCard(read=false); return }
        android.util.Log.i("MoCHI-Practice", if (on) "Practice started" else "Practice ended")
        if (on) {
            // Nothing from a real conversation may continue under the practice.
            pendingGesture=null
            InteractionSound.stopPassive();reader.cancel();stopLivePlayback();clearSession()
            foregroundCard=null;messageCard=null
            recording?.cancel();abandonAutoTurn()
            ears.stop();handsFreeTicker?.cancel();handsFreeTicker=null
        }
        practice=on
        practiceCard=null;practiceGestures=emptyList();practiceListening=false
        practiceMicMode("off",false)
        if (!on) { reader.cancel();overlay.clear() }
        renderCard(read=false,wake=on)
    }
    private fun restoreWearerLevel() {
        if (ears.wearerLevel==null && preferences.contains("wearer_level")) ears.wearerLevel=preferences.getFloat("wearer_level",-30f)
    }
    private fun practiceMicMode(mode:String, stream:Boolean) {
        practiceFeed?.cancel();practiceFeed=null
        val previous=practiceMic
        practiceMic=mode;practiceStream=stream
        android.util.Log.i("MoCHI-Practice","Mic $mode (was $previous)${if (practiceAnswers) " for a short answer" else ""}")
        when (mode) {
            "off" -> if (previous!="off") { ears.closeTurn();ears.stop() }
            "send" -> {
                val voiced=ears.finishTurn();practiceMic="off";ears.stop()
                ears.wearerLevel?.let { preferences.edit().putFloat("wearer_level",it).apply() }
                android.util.Log.i("MoCHI-Practice","Held turn sent ($voiced ms voiced)")
            }
            "turn","auto" -> { restoreWearerLevel();ears.start();streamPractice(ears.openTurn(false,held=mode=="turn")) }
            "listen" -> { restoreWearerLevel();ears.start();ears.closeTurn() }
        }
    }
    private fun streamPractice(feed:kotlinx.coroutines.channels.ReceiveChannel<ByteArray>) {
        practiceFeed?.cancel()
        val peer=link
        val stream=practiceStream
        practiceFeed=scope.launch {
            for (frame in feed) if (stream && link===peer) peer?.send(JSONObject().put("type","practicePcm")
                .put("pcm",android.util.Base64.encodeToString(frame,android.util.Base64.NO_WRAP)))
        }
    }
    private fun practiceSpeech(event:String, voiced:Int, bargeIn:Boolean=false) {
        android.util.Log.i("MoCHI-Practice","Speech $event (voiced=$voiced ms, interrupting=$bargeIn)")
        send(JSONObject().put("type","practiceSpeech").put("event",event).put("voicedMs",voiced).put("bargeIn",bargeIn))
    }

    // Hands-free conversation (the phone's setting): see HandsFree.
    private var handsFree=false
    private var autoTurn=false
    private var turnFeed:kotlinx.coroutines.channels.ReceiveChannel<ByteArray>?=null
    private var listenPaused=false
    private var lastHeard=0L
    private var wasAudible=false
    private var readyCuePending=false
    private var quietSince=0L
    @Volatile private var audible=false
    private var handsFreeTicker:Job?=null
    private var heldRecording=false
    private var idleLogged=0L
    private var linkLossSpoken=false
    private val ears: HandsFree by lazy { HandsFree(this, object : HandsFree.Host {
        override fun playbackActive()=(if (practice) reader.audible else audible) || InteractionSound.playing
        override fun expectingAnswer()=if (practice) practiceAnswers else decisionCard!=null
        override fun speechStarted(bargeIn:Boolean) {
            if (practice) {
                if (practiceMic!="listen") { ears.decline(); return }
                // As in a real conversation, the wearer's voice stops whatever is playing at once.
                reader.cancel()
                practiceMic="auto"
                streamPractice(ears.openTurn(true))
                practiceSpeech("START",ears.voicedMs,bargeIn)
                return
            }
            val videoMode=videoJob?.isActive==true && watchLabel!="Recording"
            if (!earsArmed() || recording?.isActive==true || videoMode ||
                pendingGesture!=null && SystemClock.elapsedRealtime()<=gestureExpires) { ears.decline(); return }
            lastHeard=SystemClock.elapsedRealtime()
            android.util.Log.i("GuideVoice","Hands-free turn started by the wearer's voice (interrupting=$bargeIn)")
            stopLivePlayback();reader.cancel();InteractionSound.stopPassive();clearFeedback()
            autoTurn=true
            turnFeed=ears.openTurn(true)
            requestGuideTurn(auto=true)
            if (pendingGesture==null && recording?.isActive!=true) abandonAutoTurn()
        }
        override fun turnEnded(event:org.mochiapps.glasses.shared.SpeechGate.Event) {
            if (practice) {
                if (practiceMic=="auto") {
                    practiceMic="off"
                    if (event==org.mochiapps.glasses.shared.SpeechGate.Event.END)
                        ears.wearerLevel?.let { preferences.edit().putFloat("wearer_level",it).apply() }
                    practiceSpeech(event.name,ears.voicedMs)
                }
                return
            }
            if (voiceId.isEmpty() || recording?.isActive!=true) return
            lastHeard=SystemClock.elapsedRealtime()
            when (event) {
                org.mochiapps.glasses.shared.SpeechGate.Event.END -> {
                    submitTurn()
                    ears.wearerLevel?.let { preferences.edit().putFloat("wearer_level",it).apply() }
                }
                org.mochiapps.glasses.shared.SpeechGate.Event.NO_SPEECH -> {
                    android.util.Log.i("GuideVoice","Hands-free turn closed: no speech")
                    InteractionSound.play(InteractionSound.Kind.CANCELED)
                    recording?.cancel()
                }
                else -> {
                    android.util.Log.i("GuideVoice","Hands-free turn discarded: too little speech")
                    recording?.cancel()
                }
            }
        }
        override fun level(level:Float) { overlay.level(level) }
    }) }

    /** Listening is open while a conversation is on screen, never during a live visual session. */
    private fun earsArmed():Boolean = handsFree && accepted && !listenPaused && !liveAudioSession && !quietVoiceStart &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED &&
        (recording?.isActive==true || listOf(sessionCard,decisionCard,inputCard,feedbackCard).any { it!=null && !it.handoff })

    private fun abandonAutoTurn() {
        if (!autoTurn && turnFeed==null) return
        autoTurn=false; turnFeed=null
        ears.closeTurn()
    }

    private fun syncHandsFree() {
        if (practice) return
        if (!earsArmed()) {
            if (ears.running || handsFreeTicker!=null) {
                ears.stop()
                handsFreeTicker?.cancel(); handsFreeTicker=null
                android.util.Log.i("GuideVoice","Hands-free listening off")
            }
            return
        }
        if (!ears.running) {
            if (ears.wearerLevel==null && preferences.contains("wearer_level")) ears.wearerLevel=preferences.getFloat("wearer_level",-30f)
            ears.start()
            lastHeard=SystemClock.elapsedRealtime()
            android.util.Log.i("GuideVoice","Hands-free listening on")
        }
        if (handsFreeTicker==null) handsFreeTicker=scope.launch {
            lastHeard=SystemClock.elapsedRealtime()
            while (isActive) {
                delay(100)
                val now=SystemClock.elapsedRealtime()
                audible=liveSpeech.playing || reader.audible || setupVoice.playing
                // A thinking state counts only while the Guide is still producing audio or a gap cue.
                val thinking=guideActivity.isNotEmpty() && now-lastGuidePcm<20000
                val busy=audible || recording?.isActive==true || thinking || pendingGesture!=null || captureOwner!=null
                if (busy && now-lastHeard>=LISTEN_IDLE_MS && now-idleLogged>15000) {
                    idleLogged=now
                    android.util.Log.i("GuideVoice","Hands-free idle pause held: audible=$audible recording=${recording?.isActive} thinking=$thinking pending=${pendingGesture!=null} capture=${captureOwner!=null}")
                }
                if (busy) lastHeard=now
                if (audible || recording?.isActive==true || pendingGesture!=null) readyCuePending=false
                if (wasAudible && !audible) { readyCuePending=true; quietSince=now }
                wasAudible=audible
                // Wait a moment: the Guide's reply is often followed by its card being read.
                if (readyCuePending && !busy && feedbackCard==null && now-quietSince>=500) {
                    readyCuePending=false
                    // The Guide has finished: one soft note says the microphone is open.
                    InteractionSound.play(InteractionSound.Kind.LISTENING, gain=.5f)
                }
                if (!busy && now-lastHeard>=LISTEN_IDLE_MS) {
                    listenPaused=true
                    android.util.Log.i("GuideVoice","Hands-free listening paused after ${LISTEN_IDLE_MS/1000} s of silence")
                    setupVoice.speak(listOf(LISTEN_PAUSED))
                    renderCard(read=false)
                    break
                }
            }
        }
    }
    private val LISTEN_IDLE_MS=45000L
    private val LISTEN_PAUSED="Listening paused. Hold two fingers to talk."

    private val SYSTEM_AI_HOLD = "com.android.action.ACTION_AI_START"
    private val TWO_FINGER_HOLD = "com.android.action.ACTION_SETTINGS_KEY"
    private val TWO_FINGER_FORWARD = "com.android.action.ACTION_TWO_FINGER_SWIPE_FORWARD"
    private val TWO_FINGER_BACK = "com.android.action.ACTION_TWO_FINGER_SWIPE_BACK"
    private val backSwipe=HudBackSwipe()
    private val forwardSwipe=HudBackSwipe()
    private val BluetoothDeviceAction = android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED
    private var phone = ""
    private var link: RemoteLink? = null
    private var accepted = false
    private val DEMO_ACTION = "org.mochiapps.glasses.DEMO"
    private val ROKID_TAKE_STATUS = "com.rokid.sprite.ACTION_TAKE_STATUS_CHANGED"
    private val ROKID_LEG_STATUS = "com.rokid.sprite.ACTION_LEG_STATUS_CHANGED"
    private val overlay by lazy { AssistantCard(this, ::tapGuide) }
    private val arOverlay by lazy { ArOverlay(this) }
    private data class Card(val label: String, val text: String = "", val receipt:Long?=null, val handoff: Boolean = false, val checked: Boolean = false, val tip: String = "", val visualOnly: Boolean = false, val speechHint:String="", val icon:String="", val caption:String="")
    private var quietVoiceStart = false
    private val setupVoice by lazy { SetupVoice(this) }
    private var previewCue: Job? = null
    private var requestedSetup=""
    private var setupName = ""
    private var setupBuffer = java.io.ByteArrayOutputStream()
    private fun setupPart(msg: JSONObject) {
        val id = msg.optString("name")
        val size = msg.optInt("size")
        val offset = msg.optInt("offset", -1)
        if (msg.optString("profile") != requestedSetup || size !in 45..262144 || offset !in 0 until size) return
        val bytes = runCatching { android.util.Base64.decode(msg.getString("data"), android.util.Base64.NO_WRAP) }.getOrNull() ?: return
        if (bytes.size !in 1..4096 || offset + bytes.size > size) return
        if (offset == 0) { setupName = id; setupBuffer.reset() }
        if (setupName != id || setupBuffer.size() != offset) return
        setupBuffer.write(bytes)
        if (setupBuffer.size() == size) {
            setupVoice.cache(requestedSetup, id, setupBuffer.toByteArray())
            setupName = ""; setupBuffer.reset()
        }
    }
    private var setupNarrating=false
    private val reader by lazy { HudReader(this,setupVoice,::send) }
    private var fastTap=false
    private var guideTapEnabled=false
    private var liveAudioSession=false
    /** The phone decodes μ-law live audio sent as binary packets. */
    @Volatile private var packedVoice=false
    /** The hands-free live microphone is open: the HUD shows its level instead of gesture hints. */
    @Volatile private var liveVoiceListening=false
    /** When the glasses last heard the wearer start speaking in a live session. */
    private var liveHeardAt=0L
    /** The wearer started speaking in a live session: stop the reply at once, as hands-free does for the Guide. */
    private fun liveWearerStarted(id:String) {
        liveHeardAt=android.os.SystemClock.elapsedRealtime()
        stopLivePlayback()
        liveHoldJob?.cancel();liveHoldJob=null;liveHoldCards=null
        sessionCard=Card("Visual assistant","Listening",visualOnly=true)
        messageCard=null
        renderCard(read=false)
        InteractionSound.play(InteractionSound.Kind.VOICE_START, gain=.35f)
        send(JSONObject().put("type","liveWearerStart").put("id",id))
        android.util.Log.i("GuideLiveTiming","Wearer started speaking: stopped playback on the glasses")
    }
    private var liveHoldJob:Job?=null
    private var liveHoldCards:Pair<Card?,Card?>?=null
    /**
     * The wearer may be starting to talk over a reply: pause it at once and show that the glasses are
     * listening. [liveWearerStarted] follows within a moment if it was the wearer; otherwise the reply
     * plays on from where it paused.
     */
    private fun liveWearerMayStart() {
        if(!liveSpeech.playing || liveSpeech.held) return
        liveSpeech.held=true
        val listening=Card("Visual assistant","Listening",visualOnly=true)
        liveHoldCards=sessionCard to messageCard
        sessionCard=listening;messageCard=null
        renderCard(read=false)
        android.util.Log.i("GuideLiveTiming","Wearer may be speaking: paused the reply")
        liveHoldJob=scope.launch {
            delay(LIVE_HOLD_MS)
            liveSpeech.held=false
            val (session,message)=liveHoldCards ?: return@launch
            liveHoldCards=null
            if(sessionCard===listening) { sessionCard=session;messageCard=message;renderCard(read=false) }
            android.util.Log.i("GuideLiveTiming","No speech followed: the reply plays on")
        }
    }
    private fun releaseLiveHold() {
        liveHoldJob?.cancel();liveHoldJob=null;liveHoldCards=null
        liveSpeech.held=false
    }
    private var liveControlsOpening=false
    private var manualLiveGesture: (() -> Unit)?=null
    private var manualLiveListening=false
    private var livePlaybackToken:Long?=null
    private var guideActivity=""
    private var guideGap=""
    private var guideGapJob:Job?=null
    private var lastGuidePcm=0L
    private val liveSpeech=StreamedSpeech(
        { token -> send(JSONObject().put("type","playing").put("token",token)) },
        { token,ok -> send(JSONObject().put("type","finished").put("token",token).put("ok",ok)) }
    )
    private fun stopLivePlayback() {
        livePlaybackToken=null
        liveSpeech.stop()
        liveSpeech.held=false
    }
    private var foregroundCard: Card? = null
    private var messageCard: Card? = null
    private var sessionCard: Card? = null
    private var decisionCard: Card? = null
    private var inputCard: Card? = null
    private var feedbackCard: Card? = null
    private var feedbackJob: Job? = null
    private var questionTicket = ""
    private var notice: Job? = null
    private var busyHint = false
    private fun confirmQuestion() {
        val ticket = questionTicket
        if (ticket.isEmpty() || captureOwner != null && watchLabel!="Recording" || recording?.isActive==true || pendingGesture!=null || inputCard!=null) return
        questionTicket = ""
        if(decisionCard?.label=="Align photo") {
            reader.cancel();stopLivePlayback()
            decisionCard=null
            sessionCard=Card("Retaking photo","",visualOnly=true)
            renderCard(read=false)
        }
        android.util.Log.i("GuideVoice","Forward swipe submitted the pending decision")
        send(JSONObject().put("type","confirmed").put("ticket",ticket))
    }
    private val PLAN_CONTROLS = "Swipe forward with two fingers to confirm, or backward with two fingers to cancel."
    private val VOICE_CONTROLS = "Tap with two fingers to send. Swipe back with two fingers to cancel."
    /** Hands-free answers to a pending decision, spoken after the question. */
    private fun voiceDecision(label:String) = when(label) {
        "Align photo" -> "Say retake, or use this photo."
        "Add person" -> "Say yes to save, or no to cancel."
        else -> "Say yes to confirm, or no to cancel."
    }

    private fun setGuideGap(value:String) {
        if(guideGap==value) return
        if(value.isEmpty()) InteractionSound.stopPassive()
        else android.util.Log.i("GuideVoice","HUD voice gap $value")
        guideGap=value
        renderCard(read=false)
    }

    private fun endGuideActivity() {
        guideGapJob?.cancel()
        guideGapJob=null
        guideActivity=""
        if(guideGap.isNotEmpty()) InteractionSound.stopPassive()
        guideGap=""
    }

    private fun updateGuideActivity(value:String) {
        if(value!="thinking" && value!="tool") {
            val redraw=guideGap.isNotEmpty()
            endGuideActivity()
            if(redraw) renderCard(read=false)
            return
        }
        guideActivity=value
        if(guideGapJob?.isActive==true) return
        lastGuidePcm=SystemClock.elapsedRealtime()
        guideGapJob=scope.launch {
            var previousHead=liveSpeech.playbackPosition()
            var lastCue=0L
            while(isActive) {
                delay(125)
                val head=liveSpeech.playbackPosition()
                val draining=head!=null && head!=previousHead
                previousHead=head
                val now=SystemClock.elapsedRealtime()
                val elapsed=now-lastGuidePcm
                val tool=guideActivity=="tool"
                val waiting=!draining && elapsed >= (if(tool) 350L else 650L) &&
                    !reader.audible && !manualLiveListening &&
                    recording?.isActive!=true && feedbackCard==null
                setGuideGap(if(waiting) { if(tool) "Looking it up…" else "Thinking…" } else "")
                if(!waiting) lastCue=0
                if(waiting && elapsed>=650L && now-lastCue>=1800L) {
                    InteractionSound.play(InteractionSound.Kind.THINKING)
                    lastCue=now
                }
            }
        }
    }

    private fun clearFeedback() {
        feedbackJob?.cancel()
        feedbackJob=null
        feedbackCard=null
    }

    private fun showFeedback(text:String, checked:Boolean=false, label:String="Guide", body:String="") {
        if(text.isBlank()) return
        clearFeedback()
        InteractionSound.stopPassive()
        // A labeled result shows its own summary while the spoken confirmation plays.
        val card=Card(label,body.ifBlank { text },checked=checked,visualOnly=true)
        feedbackCard=card
        renderCard(read=false)
        val speech=reader.speakFeedback(text)
        feedbackJob=scope.launch {
            val completed=withTimeoutOrNull(6000) { speech.await() }
            if (feedbackCard===card) {
                feedbackCard=null
                if(completed==null) reader.cancel()
                renderCard(read=false)
                send(JSONObject().put("type","turnFeedbackEnded"))
                android.util.Log.i("GuideVoice","Feedback card closed after its speech ended (ok=${completed==true})")
            }
        }
    }

    private fun clearSession() {
        HudVoiceTap.cancel()
        endGuideActivity()
        notice?.cancel(); busyHint = false; questionTicket = ""; sessionCard = null; decisionCard=null; inputCard=null; clearFeedback(); quietVoiceStart = false; guideTapEnabled = false
        GuideInputActivity.close()
    }
    private var captureOwner: Any? = null
    private var work: Job? = null
    private var pulse: Job? = null
    private var dismissFence: String? = null
    private fun guideBack() {
        if (manualLiveCancel?.invoke()==true) return
        if (recording?.isActive==true) {
            recording?.cancel()
            if(returnToGuide) showFeedback("Voice input canceled. Back to session.")
            android.util.Log.i("GuideVoice","Canceled microphone input and kept the Guide thread")
            return
        }
        if (pendingGesture!=null && SystemClock.elapsedRealtime()<=gestureExpires) {
            pendingVoiceCancel=true
            return
        }
        val ticket=questionTicket
        if (accepted && ticket.isNotBlank() && (captureOwner==null || watchLabel=="Recording") && !quietVoiceStart) {
            questionTicket=""
            stopLivePlayback()
            send(JSONObject().put("type","rejected").put("ticket",ticket))
        } else interruptTask()
    }

    private fun interruptTask() {
        // Reject packets already in transit until the phone has canceled this turn.
        val fence = java.util.UUID.randomUUID().toString()
        dismissFence = if (accepted) fence else null
        pendingGesture = null
        reader.cancel();stopLivePlayback();clearSession()
        foregroundCard = null; messageCard = null; captureOwner = null
        recording?.cancel(); work?.cancel(); if(!recordingLease) videoJob?.cancel()
        overlay.clear(); arOverlay.clear()
        syncHandsFree()
        if (accepted) send(JSONObject().put("type", "dismissed").put("id", fence))
        sleepOnDismiss()
        android.util.Log.i("MoCHI-GlassesFeedback", "Wearer dismissed current task")
    }
    private fun renderCard(read:Boolean=true, wake:Boolean=false) {
        if (practice) {
            if (wake) wakeForAction()
            val card=practiceCard ?: Card("Practice","")
            overlay.show(card.label,card.text,expireWhenIdle=false,takesKeys=true,checked=card.checked,
                gestures=practiceGestures,icon=card.icon,listening=practiceListening)
            if (!HudKeyService.passingBack && !PreviewActivity.openingOrActive) GuideInputActivity.show(this, ::tapGuide, overlay::page)
            return
        }
        val card = feedbackCard ?: foregroundCard?.takeIf { recording?.isActive==true } ?: inputCard ?:
            decisionCard?.takeIf { foregroundCard==null || watchLabel=="Recording" } ?: if (watchLabel!=null && foregroundCard!=null && recording?.isActive!=true) messageCard ?: sessionCard ?: foregroundCard
            else foregroundCard ?: messageCard ?: sessionCard
        if(card==null) { GuideInputActivity.close();overlay.hide();reader.noCard();syncHandsFree();return }
        if(wake) wakeForAction()
        if (card.handoff) GuideInputActivity.close()
        if (sessionCard!=null && captureOwner==null && pendingGesture==null && voiceId.isEmpty() && !card.handoff && videoJob?.isActive!=true && !PreviewActivity.openingOrActive && !HudKeyService.passingBack) {
            GuideInputActivity.show(this, ::tapGuide, overlay::page)
        }
        SetupVoice.silence(setupVoice)
        if(setupNarrating){reader.cancel();setupNarrating=false}
        val label=if(busyHint) "Busy · try again shortly" else card.label
        syncHandsFree()
        // Hands-free: the gesture hints become a live microphone level, and decisions are answered by voice.
        val voiceFirst=(handsFree && ears.running || liveVoiceListening) && !busyHint
        val tip=listOf(if(voiceFirst && card===decisionCard) voiceDecision(card.label) else card.tip,
            guideGap.takeIf { feedbackCard==null && foregroundCard==null }.orEmpty())
            .filter(String::isNotBlank).joinToString("\n")
        val standardVoiceControls=card.label=="Listening" && (card.text==VOICE_CONTROLS || card.caption.isNotBlank())
        fun back(action:String)=HudCardView.GestureHint(HudCardView.Gesture.BACK,action)
        fun tap(action:String)=HudCardView.GestureHint(HudCardView.Gesture.TAP,action)
        val gestures=when {
            voiceFirst || busyHint || card===feedbackCard -> emptyList()
            card===decisionCard -> listOf(HudCardView.GestureHint(HudCardView.Gesture.FORWARD,
                when(card.label) { "Align photo" -> "Retake"; "Add person" -> "Save"; else -> "Confirm" }),back(if(card.label=="Align photo") "Use photo" else "Cancel"))
            standardVoiceControls -> listOf(tap("Send"),back("Cancel"))
            quietVoiceStart || card.handoff -> emptyList()
            watchLabel=="Visual assistant" && manualLiveGesture!=null && !liveControlsOpening ->
                if(manualLiveListening) listOf(tap("Send"),back("Cancel")) else listOf(tap("Speak"),back("End"))
            card.label=="Visual assistant" && !liveControlsOpening && watchLabel==null && guideTapEnabled ->
                listOf(tap("Speak"),back("End"))
            watchLabel!=null || card.label=="Live camera" || card.label=="Visual assistant" && liveControlsOpening -> listOf(back("End"))
            captureOwner!=null && voiceId.isEmpty() -> listOf(back("Cancel"))
            guideTapEnabled && card===sessionCard && !card.handoff -> listOf(tap("Speak"),back("End"))
            else -> emptyList()
        }
        overlay.show(label,if(card.caption.isNotBlank()) "“"+card.caption+"”" else if(standardVoiceControls) "" else card.text,
            expireWhenIdle=captureOwner==null && sessionCard==null,takesKeys=captureOwner==null && !card.handoff,
            checked=card.checked && !busyHint,tip=tip,gestures=gestures,icon=card.icon,listening=voiceFirst)
        if (read && accepted && !liveAudioSession && !card.visualOnly && label != "Recognizing speech" && label != "Thinking") {
            if(busyHint) reader.notice(label) else {reader.clearNotice();reader.display(if(label=="Align photo") "" else label,card.text,card.receipt,if(card===decisionCard) card.speechHint else card.tip)}
        }
    }
    private suspend fun <T> capture(label: String, hint: String, voice: Boolean = false,
                                    voiceTap: (() -> Unit)? = null, block: suspend () -> T): T {
        val owner = Any()
        captureOwner = owner
        wakeForAction()
        foregroundCard = if (label!="Live camera") messageCard ?: sessionCard ?: Card(label,hint) else Card(label,hint)
        // Release any HUD window focus before starting the capture Activity.
        renderCard(read = false)
        try { return PreviewActivity.capture(this,label,voice,overlay::page,voiceTap,{ !voice && recordingLease && videoJob?.isActive==true },block) }
        finally {
            if (captureOwner === owner) {
                captureOwner = null; foregroundCard = null
                renderCard(read = !voice)
            }
        }
    }
    private var requestId = ""
    private val camera = lazy { StillCamera(this, this) }

    private suspend fun photo(label: String): ByteArray {
        val bitmap = capture(label, "Hold still") { camera.value.grab() }
            ?: error("No image received")
        return try { withContext(Dispatchers.Default) { camera.value.jpeg(bitmap) } }
        finally { bitmap.recycle() }
    }
    private var videoJob: Job? = null
    private var videoId = ""
    override fun onCreate() {
        super.onCreate()
        HudKeyService.route = { overlay.routeKey(it) }
        HudKeyService.connectionChanged = { renderCard(read = false) }
        leaveSetup={if(setupNarrating){setupNarrating=false;reader.cancel()}}; describeSetup={ lines ->
            if(accepted) {
                if(sessionCard==null && foregroundCard==null && messageCard==null) {setupNarrating=true;reader.display(lines.first(),lines.drop(1).joinToString(". "))}
                true
            } else false
        }; registry.currentState = Lifecycle.State.CREATED
        ContextCompat.registerReceiver(this, gesture, IntentFilter().apply {
            addAction(BluetoothDeviceAction); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); priority = 100
        }, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(this, radio, IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(ROKID_TAKE_STATUS); addAction(ROKID_LEG_STATUS)
        }, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(this, gesture, IntentFilter(TWO_FINGER_HOLD).apply {
            addAction(SYSTEM_AI_HOLD)
            addAction(TWO_FINGER_FORWARD)
            addAction(TWO_FINGER_BACK)
            // Claim only Guide's hold before Halo's priority-100 receiver on this firmware.
            priority = 200
        }, ContextCompat.RECEIVER_EXPORTED)
        // Debug builds only, and only adb's shell holds DUMP: other apps cannot send demo commands.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            ContextCompat.registerReceiver(this, demo, IntentFilter(DEMO_ACTION), android.Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED)
    }

    /**
     * Debuggable builds only: reproduces the recorded demo with prepared input. "voice" streams a
     * 16 kHz PCM file through the glasses microphone path after a simulated two-finger tap.
     */
    private val demo = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            when (intent.getStringExtra("cmd")) {
                "voice" -> {
                    val file = java.io.File(getExternalFilesDir("demo"), java.io.File(intent.getStringExtra("file").orEmpty()).name)
                    if (!file.isFile) { android.util.Log.w("MoCHI-Demo", "Missing demo utterance ${file.path}"); return }
                    org.mochiapps.glasses.shared.VoiceCapture.injectNext = file
                    // A Guide card takes a two-finger tap; with no card open, a two-finger hold starts the Guide.
                    if (tapGuide()) android.util.Log.i("MoCHI-Demo", "Two-finger tap (demo)")
                    else { android.util.Log.i("MoCHI-Demo", "Two-finger hold (demo)"); voiceGesture() }
                }
                "tap" -> android.util.Log.i("MoCHI-Demo", "Two-finger tap (demo) handled=${tapGuide()}")
                "wear" -> wearChanged(intent.getStringExtra("file") != "off")
                "forward", "back" -> android.util.Log.i("MoCHI-Demo", "Two-finger ${intent.getStringExtra("cmd")} swipe (demo) handled=${swipe(intent.getStringExtra("cmd")=="forward")}")
                "hold" -> { android.util.Log.i("MoCHI-Demo", "Two-finger hold (demo)"); voiceGesture() }
                "noise" -> {
                    // Loops background noise under the live microphone (no file: stop), to test crowds silently.
                    val name = java.io.File(intent.getStringExtra("file").orEmpty()).name
                    val file = java.io.File(getExternalFilesDir("demo"), name)
                    if (name.isEmpty() || !file.isFile) { ears.noise(null); android.util.Log.i("MoCHI-Demo", "Background noise off"); return }
                    val gain = Math.pow(10.0, intent.getFloatExtra("gainDb", 0f) / 20.0)
                    val raw = file.readBytes()
                    val pcm = ByteArray(raw.size and 0x7ffffffe)
                    for (i in pcm.indices step 2) {
                        val v = (((raw[i].toInt() and 255) or (raw[i + 1].toInt() shl 8)).toShort() * gain).toInt().coerceIn(-32768, 32767)
                        pcm[i] = v.toByte(); pcm[i + 1] = (v shr 8).toByte()
                    }
                    android.util.Log.i("MoCHI-Demo", "Background noise on: ${file.name} (${intent.getFloatExtra("gainDb", 0f)} dB)")
                    ears.noise(pcm)
                }
                "say" -> {
                    // Mixes a prepared utterance into the live microphone, as if the wearer spoke it.
                    val file = java.io.File(getExternalFilesDir("demo"), java.io.File(intent.getStringExtra("file").orEmpty()).name)
                    if (!file.isFile) { android.util.Log.w("MoCHI-Demo", "Missing demo utterance ${file.path}"); return }
                    val gain = Math.pow(10.0, intent.getFloatExtra("gainDb", 0f) / 20.0)
                    val raw = file.readBytes()
                    val pcm = ByteArray(raw.size and 0x7ffffffe)
                    for (i in pcm.indices step 2) {
                        val v = (((raw[i].toInt() and 255) or (raw[i + 1].toInt() shl 8)).toShort() * gain).toInt().coerceIn(-32768, 32767)
                        pcm[i] = v.toByte(); pcm[i + 1] = (v shr 8).toByte()
                    }
                    android.util.Log.i("MoCHI-Demo", "Wearer speech mixed into the microphone: ${file.name} (${pcm.size / 32} ms, ${intent.getFloatExtra("gainDb", 0f)} dB)")
                    ears.inject(pcm)
                }
            }
        }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (intent?.action == "talk" && active) { if (!tapGuide()) voiceGesture(); return START_STICKY }
        val address = intent?.getStringExtra("phone") ?: preferences.getString("phone",null)
        if (address == null || !android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address) ||
            !HudWindows.allowed(this) || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            stopSelf(); return START_NOT_STICKY
        }
        if (getSystemService(BluetoothManager::class.java).adapter?.bondedDevices.orEmpty().none { it.address == address }) {
            preferences.edit().remove("phone").apply(); stopSelf(); return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("remote", "Companion mode", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, CompanionSetup::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "remote").setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("MoCHI Glasses HUD · Companion mode").setContentText("Open to stop or change the phone.")
            .setContentIntent(open).setOngoing(true).build()
        startForeground(42, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or (if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0))
        registry.currentState = Lifecycle.State.STARTED
        active = true
        releasePeer()
        preferences.edit().putString("phone",address).apply()
        phone = address
        listen()
        return START_STICKY
    }
    @SuppressLint("MissingPermission")
    private fun listen() {
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        // With Bluetooth off the service keeps running; the radio receiver listens again once it is back on.
        if (adapter?.isEnabled != true) { android.util.Log.i("GlassesLink","Bluetooth is off; waiting");return }
        link = RemoteLink(adapter, { device ->
            if (device.address != phone) reconnect()
            else {
                accepted = true
                if (linkLossSpoken) {
                    linkLossSpoken=false
                    if (messageCard?.label==LINK_LOST) { messageCard=null;renderCard(read=false) }
                    setupVoice.speak(listOf("Phone connected."))
                    android.util.Log.i("MoCHI-GlassesFeedback","Phone link back; announced")
                }
                pulse = scope.launch { while (isActive) { report(); delay(15000) } }
            }
        }, { if (accepted) receive(it) }, ::reconnect).also { it.listen() }
    }
    /**
     * Rokid force-stops every third-party app that holds a task when the temples fold or another
     * scene opens, and that would take this service with it. So the app keeps no task while the
     * glasses are off the face: by the time they fold, nothing is left to close.
     */
    private val radio = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> when (intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                    android.bluetooth.BluetoothAdapter.STATE_ON -> if (active && link==null) { retry?.cancel();listen() }
                    android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF -> if (active) { retry?.cancel();if (accepted) reconnect() else releasePeer() }
                }
                ROKID_TAKE_STATUS -> wearChanged(intent.getStringExtra("glasses_take_state") != "0")
                ROKID_LEG_STATUS -> if (intent.getStringExtra("glasses_leg_state") == "0") wearChanged(false)
            }
        }
    }
    private fun wearChanged(worn: Boolean) {
        android.util.Log.i("GlassesLink", if (worn) "Glasses on: Guide input may open" else "Glasses off: closing app windows")
        GuideInputActivity.suppressed = !worn
        if (worn) { renderCard(read = false);return }
        GuideInputActivity.close()
        // Every window this app opened lives in its own task; with none left, Rokid has no reason to close the app.
        getSystemService(android.app.ActivityManager::class.java).appTasks.forEach { runCatching { it.finishAndRemoveTask() } }
    }
    private var retry: Job? = null
    private fun reconnect() {
        val lost=accepted
        releasePeer()
        if (lost) {
            // Without the phone nothing else can speak: the glasses say it themselves.
            linkLossSpoken=true
            messageCard=Card(LINK_LOST,"Reconnecting…")
            overlay.show(LINK_LOST,"Reconnecting…",expireWhenIdle=true,takesKeys=false)
            wakeForAction()
            setupVoice.speak(listOf("Phone disconnected. Reconnecting."))
            android.util.Log.i("MoCHI-GlassesFeedback","Phone link lost; announced")
            linkHint?.cancel()
            linkHint = scope.launch {
                delay(20000)
                if (!accepted && messageCard?.label==LINK_LOST) {
                    messageCard=Card(LINK_LOST,PHONE_HINT)
                    overlay.show(LINK_LOST,PHONE_HINT,expireWhenIdle=true,takesKeys=false)
                }
            }
        }
        retry = scope.launch { delay(1500); listen() }
    }
    private val LINK_LOST="Phone disconnected"
    private val PHONE_HINT="Open MoCHI Glasses on your phone. It reconnects on its own."
    private var linkHint: Job? = null
    private fun releasePeer() {
        onboard?.stopBeforeAttach();onboard=null
        recordingLease=false
        masterTransfer?.cancel();masterTransfer=null
        povSound?.finish(false);povSound=null;povSoundId=""
        overlayFeed?.cancel(); overlayFeed=null
        setupName=""; setupBuffer.reset()
        sleepAfterDismiss?.cancel();releaseDisplayWake()
        pendingGesture=null;recording?.cancel()
        // Practice needs the phone's voice: it stops with the link, and the phone resumes it.
        practiceFeed?.cancel();practiceFeed=null;practice=false;practiceCard=null;practiceMic="off"
        abandonAutoTurn();ears.stop();handsFreeTicker?.cancel();handsFreeTicker=null;listenPaused=false
        InteractionSound.stopPassive();previewCue?.cancel();reader.cancel();stopLivePlayback()
        dismissFence = null; retry?.cancel(); accepted = false
        videoJob?.cancel()
        pulse?.cancel(); work?.cancel()
        clearSession(); captureOwner = null; foregroundCard = null; messageCard = null
        overlay.clear(); link?.dispose(); link = null
    }
    private fun send(j: JSONObject) { if (accepted) link?.send(j) }
    private val sensorOrientation by lazy {
        val cameras = getSystemService(android.hardware.camera2.CameraManager::class.java)
        val key = android.hardware.camera2.CameraCharacteristics.LENS_FACING
        val rear = cameras.cameraIdList.map { cameras.getCameraCharacteristics(it) }
            .firstOrNull { it[key] == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK }
        rear?.get(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
    }
    @Suppress("DEPRECATION")
    private val onboardSupported by lazy { PreviewCamera(this).supportsMaster() }
    private val hdPreview by lazy { PreviewCamera(this).supportsHd() }
    private fun report() {
        val battery = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val displayDegrees = getSystemService(android.view.WindowManager::class.java).defaultDisplay.rotation * 90
        val rotation = runCatching { (sensorOrientation - displayDegrees + 360) % 360 }.getOrDefault(0)
        send(JSONObject().put("videoRotation", rotation).put("type","device").put("battery",battery)
            .put("liveVisualVoice",checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
            .put("systemDisplayCapture",DisplayCaptureService.active!=null).put("rokidAR",rokidRecorder)
            .put("onboardStill",onboardSupported).put("onboard1080",onboardSupported).put(VideoProtocol.HD_CAPABILITY,hdPreview))
    }
    private var recordingLease=false
    private var backgroundRecordingCamera=false
    private var watchLabel:String? = null
    private data class CameraMode(val task:String,val voice:Boolean,val manual:Boolean)
    private var stagedMode:CameraMode?=null
    private var configureVideoVoice:((String,Boolean,Boolean)->Unit)?=null
    private fun startVideo(id: String, task:String, liveVoice:Boolean, manualVoice:Boolean, hd:Boolean) {
        val peer = link ?: return
        if (id.length !in 1..64 || work?.isActive == true || videoJob != null) {
            send(JSONObject().put("type","videoEnded").put("id",id).put("error","Camera busy. Try again."))
            return
        }
        videoId = id
        stagedMode=null
        backgroundRecordingCamera=task=="Recording"
        watchLabel=task.takeIf { it in setOf("Visual assistant","Recording") }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var error = "Video stopped."
            try {
                val voiceTap:()->Unit = { manualLiveGesture?.invoke() ?: if(watchLabel=="Recording") {tapGuide();Unit} else Unit }
                suspend fun runStream() {
                    coroutineScope {
                        var mic:Job?=null
                        val finish=java.util.concurrent.atomic.AtomicBoolean()

                        val endCue = AtomicBoolean()
                        var savedLiveCard: Card? = null

                        fun launchMicrophone(manual:Boolean):Job = launch(start=CoroutineStart.LAZY) {
                            var started=false
                            // An open microphone sends only the wearer's voice: nearby talkers and the reply's echo stay here.
                            val filter=if(manual) null else {
                                restoreWearerLevel()
                                org.mochiapps.glasses.shared.WearerVoiceFilter(ears.wearerLevel)
                            }
                            try {
                                VoiceCapture.record(this@CompanionService,true,finish,
                                    ready={
                                        if(manual) {
                                            started=true
                                        } else withContext(Dispatchers.Main.immediate) { liveVoiceListening=true;renderCard(read=false) }
                                        android.util.Log.i("GuideVoice","Visual Assistant live microphone ready (manual=$manual)")
                                    },
                                    signal={opening -> if(manual && (opening || !endCue.get())) VoiceCapture.cue(opening) },
                                    continuous=true,onCaptured={
                                        if(manual && started && link===peer) {
                                            peer.sendAndWait(JSONObject().put("type","liveVoiceEnd").put("id",id))
                                            android.util.Log.i("GuideLiveTiming","Visual turn submitted after last audio packet")
                                        }
                                    }) { pcm ->
                                    val wasOpen=filter?.open
                                    val bytes=filter?.process(pcm,liveSpeech.playing || InteractionSound.playing) ?: pcm
                                    if(filter!=null) {
                                        val level=filter.level
                                        val opened=filter.open && wasOpen==false
                                        if(filter.open!=wasOpen)
                                            android.util.Log.i("GuideVoice",if(filter.open) "Live microphone: wearer speaking" else "Live microphone: wearer finished")
                                        // The waveform is posted without waiting, so the microphone never stalls on the UI;
                                        // only the wearer's first word waits, so the phone hears it before their audio.
                                        val onset=filter.onset
                                        if(opened) withContext(Dispatchers.Main.immediate) {
                                            overlay.level(level)
                                            if(link===peer) liveWearerStarted(id)
                                        } else scope.launch {
                                            overlay.level(level)
                                            if(onset && link===peer) liveWearerMayStart()
                                        }
                                    }
                                    // The phone accepts live audio in packets of up to 100 ms; the pre-roll is longer.
                                    // μ-law binary packets are a third the size of Base64 PCM, which leaves the radio to the video.
                                    var at=0
                                    while(at<bytes.size) {
                                        val n=minOf(3200,bytes.size-at)
                                        if(packedVoice) peer.sendCaptureBytes("liveVoiceUlaw",id,org.mochiapps.glasses.shared.MuLaw.encode(bytes,at,n),"")
                                        else peer.sendAndWait(JSONObject().put("type","liveVoicePcm").put("id",id)
                                            .put("pcm",android.util.Base64.encodeToString(bytes,at,n,android.util.Base64.NO_WRAP)))
                                        at+=n
                                    }
                                }
                            } catch(e:CancellationException) {
                                if(manual && link===peer)
                                    send(JSONObject().put("type","liveVoiceCancel").put("id",id))
                                throw e
                            } catch(_:Exception) {
                                send(JSONObject().put("type","liveVoiceError").put("id",id))
                            } finally {
                                if (manual) manualLiveListening=false
                                else withContext(NonCancellable+Dispatchers.Main.immediate) { releaseLiveHold();liveVoiceListening=false;renderCard(read=false) }
                            }
                        }
                        configureVideoVoice={newTask,wantsVoice,manual ->
                            mic?.cancel();mic=null
                            manualLiveListening=false;manualLiveGesture=null;manualLiveCancel=null
                            watchLabel=newTask
                            val allowed=wantsVoice && newTask=="Visual assistant"
                            liveAudioSession=allowed
                            if(allowed) reader.cancel()
                            if(allowed && manual) manualLiveGesture = tap@{
                            if(liveControlsOpening) return@tap
                            if (mic?.isActive == true) {
                                if(finish.compareAndSet(false,true)) {
                                    endCue.set(true);VoiceCapture.cue(false)
                                    manualLiveListening=false
                                }
                            } else {
                                reader.cancel()
                                stopLivePlayback()
                                savedLiveCard=sessionCard
                                manualLiveListening=true
                                endCue.set(false)
                                peer.send(JSONObject().put("type","liveVoiceStart").put("id",id))
                                finish.set(false)
                                android.util.Log.i("GuideLiveTiming", "Wearer opened live microphone by gesture")
                                mic=launchMicrophone(true).also { it.start() }
                            }
                        } else if(allowed) mic=launchMicrophone(false).also { it.start() }
                        if (allowed && manual) manualLiveCancel = {
                            if (mic?.isActive!=true) false else {
                                mic?.cancel()
                                sessionCard=savedLiveCard
                                renderCard(read=false)
                                showFeedback("Voice input canceled. Back to session.")
                                true
                            }
                        }
                            renderCard(read=false)
                        }
                        val requested=stagedMode ?: CameraMode(task,liveVoice,manualVoice)
                        configureVideoVoice?.invoke(requested.task,requested.voice,requested.manual)
                        try {
                            PreviewCamera(this@CompanionService).stream(hd && hdPreview,{onboard}) { pts, flags, data ->
                                peer.sendVideo(id, pts, flags, data)
                            }
                        } finally {
                            configureVideoVoice=null
                            manualLiveGesture=null
                            liveControlsOpening=false
                            manualLiveCancel=null
                            manualLiveListening=false
                            liveAudioSession=false
                            mic?.cancel()
                            if(liveVoice) stopLivePlayback()
                        }
                    }
                }
                if(backgroundRecordingCamera) {
                    // Android camera access is while-in-use. Wait for the capture Activity
                    // to resume even when the recording is started from the phone.
                    wakeForAction()
                    GuideInputActivity.close()
                    PreviewActivity.capture(this@CompanionService,"Recording",false,overlay::page,voiceTap,block=::runStream)
                } else capture(watchLabel ?: "Live camera","",voiceTap=voiceTap,block=::runStream)
            } catch (e: TimeoutCancellationException) { error = "Camera timed out." }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("GuideVideo", "Preview failed", e)
                error = if(e is android.hardware.camera2.CameraAccessException &&
                    e.reason==android.hardware.camera2.CameraAccessException.CAMERA_DISABLED)
                    "Camera access is disabled by Android. Check camera access on the glasses and try again."
                    else "Camera unavailable. Try again."
            } finally {
                // An open failure can occur before the recorder attaches its surface.
                onboard?.stopBeforeAttach(error)
                if (link === peer) send(JSONObject().put("type","videoEnded").put("id",id).put("error",error))
            }
        }
        videoJob = job
        job.invokeOnCompletion { if (videoJob === job) { videoJob = null; videoId = ""; watchLabel=null;backgroundRecordingCamera=false } }
        job.start()
    }

    private fun recordVoice(id: String, ticket: String, hint:String, continuous:Boolean) {
        val peer = link ?: return
        fun error(reason: String) {
            abandonAutoTurn()
            android.util.Log.i("GuideVoice", "Voice request ended: $reason")
            if (link === peer) send(JSONObject().put("type","voiceError").put("id",id).put("reason",reason))
        }
        if (ticket != pendingGesture || SystemClock.elapsedRealtime() > gestureExpires) {
            error("expired"); return
        }
        pendingGesture=null
        if (pendingVoiceCancel) {
            pendingVoiceCancel=false
            abandonAutoTurn()
            send(JSONObject().put("type","voiceCanceled").put("id",id))
            if(returnToGuide) showFeedback("Voice input canceled. Back to session.")
            return
        }
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            error("permission"); show("Allow microphone in Companion setup");return
        }
        if (id.length !in 1..64) { error("expired"); return }
        if (recording?.isCompleted == false) { error("busy"); return }
        if (videoJob != null && watchLabel==null) { error("camera"); return }
        val priorWatch=videoJob?.takeUnless { watchLabel=="Recording" }
        priorWatch?.cancel()
        val priorCapture = work
        priorCapture?.cancel()
        reader.cancel()
        val auto=autoTurn
        heldRecording=!auto
        val heardFeed=turnFeed
        autoTurn=false; turnFeed=null
        voiceId = id; readyToSend = false; finishVoice.set(false); endCuePlayed.set(false); messageCard=null;renderCard(false)
        recording = scope.launch {
            var feed:kotlinx.coroutines.channels.ReceiveChannel<ByteArray>?=null
            var reason = "screen"
            try {
                priorWatch?.join(); priorCapture?.join()
                var endSent=false
                suspend fun record() {
                    reason = "mic"
                    // Hands-free turns take their audio from the listening microphone; a held turn opens one.
                    if (handsFree && VoiceCapture.injectNext==null && feed==null) feed=heardFeed ?: withContext(Dispatchers.Main.immediate) {
                        ears.start(); ears.openTurn(false)
                    }
                    val instructions=if(feed!=null) "" else hint.ifBlank { VOICE_CONTROLS }
                    VoiceCapture.record(this@CompanionService, true, finishVoice, {
                        withContext(Dispatchers.Main.immediate) {
                            readyToSend = true
                            inputCard=Card("Listening",instructions,visualOnly=true)
                            if(captureOwner!=null) foregroundCard=inputCard
                            renderCard(false)
                        }
                        peer.sendAndWait(JSONObject().put("type","voiceReady").put("id",id))
                    },signal={ start -> if(start && !auto || !start && !endCuePlayed.get()) VoiceCapture.cue(start) },
                        continuous=continuous,feed=feed,onCaptured={
                            if((guideTapEnabled && !quietVoiceStart || feed!=null) && finishVoice.get()) {
                                peer.sendAndWait(JSONObject().put("type","voiceEnd").put("id",id).put("submitted",true))
                                endSent=true
                            }
                        }) { bytes ->
                        peer.sendAndWait(JSONObject().put("type","voicePcm").put("id",id)
                            .put("pcm",android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
                    }
                }
                if(watchLabel=="Recording" && videoJob?.isActive==true) record()
                else if(!guideTapEnabled || quietVoiceStart || !GuideInputActivity.recordInPlace(::record))
                    capture("Listening",hint,voice=true,voiceTap=::requestSend,block=::record)
                renderCard(read=false)
                if(!endSent) send(JSONObject().put("type","voiceEnd").put("id",id).put("submitted",finishVoice.get()))
            } catch (e: Exception) {
                if (e is CancellationException) {
                    if (link === peer) send(JSONObject().put("type","voiceCanceled").put("id",id))
                    throw e
                }
                error(if (e is SecurityException) "permission" else if (e is java.io.IOException) "link" else reason)
            } finally {
                if (feed!=null || heardFeed!=null) ears.closeTurn()
                if (voiceId == id) { voiceId = ""; readyToSend = false; renderCard(read=false) }
            }
        }
    }
    private val rokidRecorder by lazy { runCatching { packageManager.getApplicationInfo("com.rokid.os.sprite.assistserver",0) }.isSuccess }
    private fun rokidCapture(action:String) {
        val stop=action=="stop"
        val result=when {
            !rokidRecorder -> "Rokid AR recorder unavailable."
            !stop && (videoJob!=null || work?.isActive==true || recording?.isActive==true) -> "Stop the MoCHI camera or microphone first."
            action !in setOf("photo","start","stop") -> return
            else -> runCatching {
                sendBroadcast(Intent("com.rokid.os.master.assist.server.cmd").setPackage("com.rokid.os.sprite.assistserver")
                    .putExtra("cmd_type","control_scene").putExtra("scene",if(action=="photo") "ar_picture" else "mix_record")
                    .putExtra("open",if(stop) "false" else "true"))
                when(action) {
                    "photo" -> "AR screenshot requested."
                    "start" -> "Rokid AR recorder requested."
                    else -> "Rokid stop requested. Check the Rokid gallery."
                }
            }.getOrElse { "Rokid declined the capture request." }
        }
        send(JSONObject().put("type","rokidCaptureStatus").put("text",result))
    }
    private var masterTransfer:Job?=null
    private fun sendMaster(id:String) {
        val peer=link ?: return
        masterTransfer?.cancel()
        masterTransfer=scope.launch(Dispatchers.IO) {
            fun notice(type:String)=JSONObject().put("type",type).put("token",id)
            try {
                check(videoJob?.isActive!=true && onboard==null) { "End the camera stream before importing." }
                val videos=android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                val master=contentResolver.query(videos,arrayOf("_id"),
                    "relative_path=? AND owner_package_name=? AND is_pending=0",
                    arrayOf("Movies/MoCHI-Glasses/",packageName),"date_added DESC, _id DESC")?.use { rows ->
                    if(rows.moveToFirst()) rows.getLong(0) else null
                } ?: error("No onboard recording.")
                val uri=android.content.ContentUris.withAppendedId(videos,master)
                val size=contentResolver.openFileDescriptor(uri,"r")!!.use {it.statSize}
                check(size>0)
                peer.sendAndWait(notice("masterBegin").put("size",size))
                contentResolver.openInputStream(uri)!!.use { input ->
                    val buf=ByteArray(48*1024)
                    while(isActive) {
                        val n=input.read(buf);if(n<0)break
                        peer.sendCaptureBytes("masterChunk",id,buf.copyOf(n),"")
                    }
                }
                ensureActive();peer.sendAndWait(notice("masterEnd"))
            } catch(e:CancellationException){throw e}
            catch(e:Exception){peer.send(notice("masterEnd").put("error",e.message ?: "Transfer failed"))}
        }
    }
    @Volatile private var onboard:OnboardSession?=null
    private var povSound:PovSound?=null
    private var povSoundId=""
    private var overlayFeed:Job?=null
    private fun shareOverlay(token:String) {
        overlayFeed?.cancel()
        val peer=link ?: return
        if(token.isEmpty()) return
        overlayFeed=scope.launch {
            var previous:android.graphics.Bitmap?=null
            var initial=true
            try {
                while(isActive) {
                    val system=DisplayCaptureService.active
                    val frame=if(system!=null) try { system.frame() } catch (_:SecurityException) { null } catch (_:IllegalStateException) { null } else overlay.snapshot()
                    if(initial || (frame==null)!=(previous==null) || frame!=null && !frame.sameAs(previous)) {
                        val png=withContext(Dispatchers.Default) {
                            frame?.let {
                                val bytes=java.io.ByteArrayOutputStream()
                                it.compress(android.graphics.Bitmap.CompressFormat.PNG,100,bytes)
                                bytes.toByteArray()
                            } ?: byteArrayOf()
                        }
                        peer.sendHud(token,png)
                        previous?.recycle();previous=frame;initial=false
                    } else frame?.recycle()
                    delay(if(system!=null) 650 else 200)
                }
            } catch(e:java.io.IOException) { android.util.Log.i("MoCHICapture","Display feed disconnected") }
            finally { previous?.recycle() }
        }
    }

    private fun receive(j: JSONObject) {
        if (dismissFence != null) {
            if (j.optString("type") == "dismissAck" && j.optString("id") == dismissFence) dismissFence = null
            return
        }
        when (j.optString("type")) {
            "setupPart" -> setupPart(j)
            "setupVoiceProfile" -> {
                val profile=j.getString("profile")
                if(profile != requestedSetup) { setupName=""; setupBuffer.reset() }; requestedSetup=profile
                val missing=setupVoice.configure(requestedSetup,j.optDouble("rate",1.0).toFloat())
                if(missing.length()>0) send(JSONObject().put("type","setupWords").put("profile",requestedSetup).put("words",missing))
            }
            "hudStart","hudData","hudEnd","hudFailed" -> reader.receive(j)
            "guideActivity" -> updateGuideActivity(j.optString("text"))
            "pcmStart","pcmBlock","pcmEnd" -> {
                val token=j.optLong("token")
                if(j.optBoolean("live") && j.optString("type")=="pcmStart" && (liveAudioSession || guideTapEnabled)) {
                    if (decisionCard!=null || manualLiveListening || guideTapEnabled && recording?.isActive == true && !finishVoice.get()) return
                    InteractionSound.stopPassive()
                    clearFeedback();reader.cancel();livePlaybackToken=token
                }
                if(livePlaybackToken==token) {
                    if(guideActivity.isNotEmpty() && j.optString("type")=="pcmBlock") {
                        lastGuidePcm=SystemClock.elapsedRealtime()
                        setGuideGap("")
                    }
                    liveSpeech.receive(j,if(liveAudioSession) 100 else 40)
                } else reader.receive(j)
            }
            "liveListening" -> if(liveAudioSession) {
                stopLivePlayback()
                // The glasses may have heard the wearer first and already acknowledged.
                if(android.os.SystemClock.elapsedRealtime()-liveHeardAt>=4000) {
                    sessionCard=Card("Visual assistant","Listening",visualOnly=true)
                    messageCard=null
                    renderCard(read=false)
                    InteractionSound.play(InteractionSound.Kind.VOICE_START, gain=.35f)
                    android.util.Log.i("GuideLiveTiming","Stopped playback and acknowledged listening")
                }
            }
            "liveCaption" -> {
                // The phone streams the wearer's words while the microphone stays open.
                val caption=j.optString("text").take(400)
                inputCard?.takeIf { it.label=="Listening" }?.let { inputCard=it.copy(caption=caption) }
                foregroundCard?.takeIf { it.label=="Listening" }?.let { foregroundCard=it.copy(caption=caption) }
                renderCard(read=false)
            }
            "arScan" -> arOverlay.scan(j.optBoolean("on"))
            "arTrack" -> arOverlay.track(j)
            "arClear" -> arOverlay.clear()
            "inputCard" -> {
                inputCard=Card(j.optString("label","Listening"),j.optString("text"),visualOnly=true,icon=j.optString("icon"))
                renderCard(read=false,wake=true)
            }
            "liveCard" -> {
                liveControlsOpening=j.optString("controls")=="opening"
                inputCard=null
                decisionCard=null
                sessionCard=Card(j.optString("label","Visual assistant"),j.optString("text"),visualOnly=true,icon=j.optString("icon"))
                messageCard=null;renderCard(read=false,wake=true)
            }
            "spokenCard" -> {
                quietVoiceStart = j.optBoolean("gesturePractice")
                val token=j.getLong("token")
                val card=Card(j.optString("label","Guide"),j.getString("text"),token, handoff=j.optBoolean("handoff"),visualOnly=liveAudioSession,speechHint=j.optString("speechHint"),icon=j.optString("icon"))
                if (liveAudioSession) send(JSONObject().put("type","finished").put("token",token).put("ok",true))
                val nextTicket=j.optString("ticket")
                if(nextTicket.isNotBlank() && nextTicket!=questionTicket && !quietVoiceStart) {
                    stopLivePlayback();reader.cancel();clearFeedback()
                }
                questionTicket=nextTicket
                if (questionTicket.isNotBlank() && !quietVoiceStart) {
                    decisionCard=card
                    messageCard=null
                } else if(j.optBoolean("held")) { decisionCard=null;sessionCard=card;messageCard=null } else messageCard=card
                renderCard(wake=true)
            }
            "sessionCard" -> {
                inputCard=null
                quietVoiceStart = j.optBoolean("gesturePractice") || j.optBoolean("soundDemo")
                val visualOnly = j.optBoolean("visualOnly")
                val next=Card(j.optString("label","Guide"), j.optString("text"), handoff = j.optBoolean("handoff"), checked = j.optBoolean("checked"), tip = j.optString("tip"), visualOnly=visualOnly, icon=j.optString("icon"))
                val nextTicket=j.optString("ticket")
                val sameSpokenDecision=nextTicket.isNotEmpty() && nextTicket==questionTicket &&
                    decisionCard?.let { it.receipt!=null && it.text==next.text && it.label==next.label }==true
                if(visualOnly && feedbackCard==null && !sameSpokenDecision) reader.cancel()
                if(nextTicket.isNotBlank() && nextTicket!=questionTicket && !quietVoiceStart) {
                    stopLivePlayback();reader.cancel();clearFeedback()
                }
                questionTicket=nextTicket
                if(questionTicket.isNotBlank() && !quietVoiceStart) {
                    if(!sameSpokenDecision) decisionCard=next
                } else { decisionCard=null;sessionCard=next }
                messageCard = null
                renderCard(wake=true)
            }
            "practice" -> startPractice(j.optBoolean("on"))
            "practiceCard" -> if (practice) {
                val hints=j.optJSONArray("gestures")
                practiceGestures=(0 until (hints?.length() ?: 0)).mapNotNull { i ->
                    val hint=hints!!.getJSONArray(i)
                    HudCardView.Gesture.entries.firstOrNull { it.name==hint.getString(0) }?.let { HudCardView.GestureHint(it,hint.getString(1)) }
                }
                practiceListening=j.optBoolean("listening")
                android.util.Log.i("MoCHI-Practice","Card ${j.optString("label")}: ${j.optString("text").take(60)}${if (j.optBoolean("checked")) " ✓" else ""}${if (j.optBoolean("listening")) " (listening)" else ""}")
                practiceCard=Card(j.optString("label","Practice"),j.optString("text"),checked=j.optBoolean("checked"),visualOnly=true,icon=j.optString("icon"))
                renderCard(read=false,wake=true)
            }
            "practiceSay" -> if (practice) {
                val id=j.optString("id")
                android.util.Log.i("MoCHI-Practice","Say #$id: ${j.optString("text")}")
                val speech=reader.speakFeedback(j.optString("text"))
                val peer=link
                scope.launch {
                    val ok=speech.await()
                    android.util.Log.i("MoCHI-Practice","Said #$id ${if (ok) "to the end" else "cut off"}")
                    if (link===peer) send(JSONObject().put("type","practiceSaid").put("id",id).put("ok",ok))
                }
            }
            "practiceHush" -> { android.util.Log.i("MoCHI-Practice","Hush");reader.cancel() }
            "practiceCue" -> {
                val id=j.optString("id")
                val kind=InteractionSound.Kind.entries.firstOrNull { it.name==j.optString("kind") }
                // The pulses wait for the wearer: never over their own turn.
                val skip=kind==InteractionSound.Kind.WAITING && practiceMic in setOf("auto","turn")
                android.util.Log.i("MoCHI-Practice", if (skip) "Cue $kind skipped: the wearer is talking" else "Cue $kind")
                val peer=link
                if (kind==null || skip) send(JSONObject().put("type","practiceCueDone").put("id",id))
                else InteractionSound.play(kind,j.optDouble("gain",1.0).toFloat()) { _ ->
                    if (link===peer) send(JSONObject().put("type","practiceCueDone").put("id",id))
                }
            }
            "practiceMic" -> if (practice) { practiceAnswers=j.optBoolean("answers");practiceMicMode(j.optString("mode","off"),j.optBoolean("stream")) }
            "practiceMicReset" -> if (practice && practiceMic in setOf("turn","auto")) ears.restartTurn(practiceMic=="turn")
            "volume" -> {
                val audio=getSystemService(android.media.AudioManager::class.java)
                val max=audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                if (j.has("level")) audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                    Math.round(j.optDouble("level")*max).toInt().coerceIn(1,max),0)
                send(JSONObject().put("type","volume").put("level",audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC))
                    .put("max",max))
            }
            "endSession" -> {
                InteractionSound.stopPassive();reader.cancel();stopLivePlayback();clearSession()
                foregroundCard=null;messageCard=null;captureOwner=null
                recording?.cancel();work?.cancel();if(!recordingLease) videoJob?.cancel()
                overlay.clear();arOverlay.clear()
                listenPaused=false;syncHandsFree()
            }
            "planControls" -> if(questionTicket==j.optString("text") && decisionCard!=null && feedbackCard==null) {
                val label=decisionCard?.label.orEmpty()
                reader.display("Guide",when {
                    handsFree && ears.running -> voiceDecision(label)
                    label=="Align photo" -> "Swipe forward with two fingers to retake, or backward to use this photo."
                    else -> PLAN_CONTROLS
                })
            }
            "handsFree" -> {
                handsFree=j.optString("text")=="on"
                preferences.edit().putBoolean("hands_free",handsFree).apply()
                android.util.Log.i("GuideVoice","Hands-free conversation ${if(handsFree) "on" else "off"}")
                if(!handsFree) { abandonAutoTurn();listenPaused=false }
                renderCard(read=false)
            }
            "turnHint" -> if(handsFree && recording?.isActive==true) {
                if(j.optString("text")=="end") submitTurn() else ears.transcript(j.optString("text")=="complete")
            }
            "turnFeedback", "confirmedFeedback" -> showFeedback(j.optString("text"),j.optString("type")=="confirmedFeedback",j.optString("label","Guide").ifBlank { "Guide" },j.optString("body"))
            "busyNotice" -> {
                if(readyToSend && !finishVoice.get())return
                notice?.cancel(); busyHint = true; renderCard()
                notice = scope.launch { delay(1200); busyHint = false; renderCard() }
            }
            "interactionCue", "ambientCue", "previewCue" -> {
                val kind = InteractionSound.Kind.entries.firstOrNull { it.name == j.optString("text") } ?: return
                previewCue?.cancel()
                if (j.optString("type") == "previewCue") {
                    previewCue = scope.launch {
                        if (reader.reading && !reader.awaitVisible()) return@launch
                        if (!liveAudioSession && recording?.isActive != true) InteractionSound.play(kind)
                    }
                } else {
                    // Hands-free: the pulses say the conversation is still open, but never over the wearer's own turn.
                    if (kind==InteractionSound.Kind.WAITING && handsFree && (ears.inTurn || recording?.isActive==true)) return
                    val passive = j.optString("type") == "ambientCue"
                    val narrating = if (kind == InteractionSound.Kind.WORKING) reader.audible else reader.reading
                    if (j.has("feedbackAt")) {
                        val peer = link
                        InteractionSound.play(kind) { ok ->
                            if (ok && link === peer) send(JSONObject().put("type","workHeard").put("feedbackAt",j.getLong("feedbackAt")))
                        }
                    } else if (!passive || (!narrating && recording?.isActive!=true && !manualLiveListening &&
                            !liveSpeech.playing &&
                            (!liveAudioSession || kind==InteractionSound.Kind.WAITING || kind==InteractionSound.Kind.THINKING))) {
                        InteractionSound.play(kind)
                    }
                }
            }
            "voiceDeclined" -> {
                val rejected=j.optString("ticket")
                if(pendingGesture==rejected) { pendingGesture=null;abandonAutoTurn() }
                if(rejected.isNotEmpty() && voiceId==rejected)recording?.cancel()
            }
            "guideTap" -> {
                fastTap=j.optString("text")=="fast"
                if(!fastTap && j.optString("text")!="on") endGuideActivity()
                guideTapEnabled = fastTap || j.optString("text") == "on"
                if (!guideTapEnabled) GuideInputActivity.close()
            }
            "voiceStart" -> recordVoice(j.optString("id"),j.optString("ticket"),j.optString("hint").take(160),j.optBoolean("continuousVoice"))
            "voiceStop" -> if (j.optString("id")==voiceId) requestSend()
            "voiceCancel" -> if (j.optString("id")==voiceId) { recording?.cancel() }
            "show" -> show(j.optString("text"))
            "stopReplyAudio" -> { reader.cancel();stopLivePlayback() }
            "hide" -> { reader.cancel();stopLivePlayback();messageCard=null;renderCard(false) }
            "frameClock" -> send(JSONObject().put("type","frameClockReply").put("echo",j.optLong("echo")).put("glass",android.os.SystemClock.elapsedRealtime())
                // Camera frames given to an encoder carry monotonic time, which excludes sleep.
                .put("video",android.os.SystemClock.uptimeMillis()))
            "importMaster" -> if(accepted) sendMaster(j.optString("token"))
            "cancelMasterImport" -> masterTransfer?.cancel()
            "onboardStart" -> if(accepted && onboardSupported && onboard==null) {
                val id=j.getString("token")
                val session=OnboardSession(this,scope,link!!,id,sensorOrientation,j.optBoolean("hud"),j.optBoolean("mic"),j.optBoolean("output"),
                    snapshot={DisplayCaptureService.active?.frame() ?: overlay.snapshot()},
                    status={text,done ->
                        if(done && onboard?.id==id) onboard=null
                        send(JSONObject().put("type","onboardStatus").put("token",id).put("text",text).put("done",done))
                    })
                onboard=session
            }
            "onboardStop" -> if(onboard?.id==j.optString("token")) {
                val old=onboard;onboard=null;old?.stopBeforeAttach()
            }
            "povAudioStart" -> if(accepted && j.optString("token").isNotBlank()) {
                val id=j.getString("token")
                if(id!=povSoundId) {
                    povSound?.finish(false);povSoundId=id
                    povSound=PovSound(this,link!!,id,j.optBoolean("mic"),j.optBoolean("output"),scope)
                }
            }
            "povAudioStop" -> if(j.optString("token")==povSoundId) {
                povSound?.finish(true);povSound=null;povSoundId=""
            }
            "displayCaptureSettings" -> if(accepted) startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "rokidCapture" -> if(accepted) rokidCapture(j.optString("text"))
            "povCameraLease" -> if(accepted) recordingLease=j.optString("text")=="on"
            "povHud" -> if(accepted) shareOverlay(j.optString("token"))
            "videoMode" -> if(j.optString("id")==videoId) {
                packedVoice=j.optBoolean("packedVoice")
                val requested=CameraMode(j.optString("task"),j.optBoolean("liveVoice"),j.optBoolean("manualVoice"))
                stagedMode=requested
                configureVideoVoice?.invoke(requested.task,requested.voice,requested.manual)
            }
            "startVideo" -> { packedVoice=j.optBoolean("packedVoice"); startVideo(j.optString("id"),j.optString("task"),j.optBoolean("liveVoice"),j.optBoolean("manualVoice"),j.optBoolean("hd")) }
            "stopVideo" -> if (j.optString("id") == videoId && videoJob?.isActive == true) { videoJob?.cancel() }
            "cancel" -> if (requestId == j.optString("id")) work?.cancel()
            "photo" -> {
                val id = j.optString("id")
                val master=onboard
                if(j.optBoolean("onboardStill") && master!=null) {
                    requestId=id
                    work?.cancel()
                    work=scope.launch {
                        try { link?.sendImage(id,master.photograph()) }
                        catch(e:CancellationException){ throw e }
                        catch(e:Exception){send(JSONObject().put("type","result").put("id",id).put("error","Capture failed. Try again."))}
                    }
                    return
                }
                val closing=videoJob
                if (closing?.isActive==true || recording?.isActive == true) {
                    send(JSONObject().put("type","result").put("id",id).put("error","Finish the current capture before taking a photo."))
                    return
                }
                work?.cancel()
                requestId = id
                work = scope.launch {
                    val response = JSONObject().put("type","result").put("id",id)
                    try {
                        closing?.join()
                        val label = when (j.optString("subject")) {
                            "Poster" -> "Reading poster"
                            "Slide" -> "Reading slide"
                            "Person" -> "Reading name badge"
                            "Scene" -> "Reading scene"
                            "Look" -> "Looking"
                            else -> "Taking a photo"
                        }
                        link?.sendImage(id, photo(label))
                    } catch (e: CancellationException) {
                        // A Back gesture on the glasses must also release the phone's waiting request.
                        send(response.put("error", "Capture canceled."))
                        throw e
                    }
                    catch (_: Exception) { send(response.put("error","Could not capture a photo. Hold still and try again.")) }
                }
            }
        }
    }
    private fun show(text: String) { messageCard = Card("MoCHI Glasses", text); renderCard(wake=true) }
    override fun onDestroy() {
        HudKeyService.route = null; HudKeyService.connectionChanged = null
        describeSetup=null;leaveSetup=null;setupVoice.stop();unregisterReceiver(gesture); unregisterReceiver(radio); runCatching { unregisterReceiver(demo) }; active = false; releasePeer(); scope.cancel()
        if (camera.isInitialized()) camera.value.close()
        registry.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }
}
