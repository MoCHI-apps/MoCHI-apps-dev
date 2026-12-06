package org.mochiapps.glasses.companion

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import org.mochiapps.glasses.shared.InteractionSound
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.*
import org.mochiapps.glasses.shared.VoiceCapture
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val VISUAL = "Visual assistant"
/** Goals for the Visual assistant that were once modes of their own. */
internal const val POSTER_GOAL = "Tell me about posters that match my interests as I walk."
internal const val PEOPLE_GOAL = "Tell me when someone I might want to meet is near, with their name badge."

internal enum class VoiceField { Interests, Question, Assistant }
internal enum class MicPhase { Idle, Starting, Recording, Transcribing }
internal data class Dictation(val field: VoiceField, val text: String, val revision: Int)
internal class PhoneRuntime private constructor(ctx: Context) : ContextWrapper(ctx.applicationContext) {
    companion object {
        private var instance: PhoneRuntime? = null
        fun get(ctx: Context) = instance ?: PhoneRuntime(ctx).also { instance = it }
    }
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private fun runOnUiThread(f: () -> Unit) { main.post(f) }
    internal val prefs = getSharedPreferences("companion", MODE_PRIVATE)
    val results = Results(this)
    val eyewear = Eyewear(this, results)
    var phoneOnly by mutableStateOf(prefs.getBoolean("phone_only",false)); private set
    var phoneAppVisible by mutableStateOf(false)
    var shortcutMic=false
    var handset by mutableStateOf<HandsetCamera?>(null)
    /** First-run setup and guided practice. While it runs, the Guide itself is off. */
    val wizard = Wizard(this)
    val allowLink get() = !phoneOnly
    val usingGlasses get() = !phoneOnly && eyewear.identity.isNotEmpty() && !wizard.active
    val cameraReady get() = if(phoneOnly) handset!=null else usingGlasses
    val canTakePhoto get() = if(phoneOnly) handset!=null else usingGlasses
    val guideAvailable get() = !wizard.active
    var phoneCard by mutableStateOf(PhoneCard()); private set
    var previewFrame by mutableStateOf<android.graphics.Bitmap?>(null); private set
    private var hudImage by mutableStateOf<android.graphics.Bitmap?>(null)
    var hudScroll:Pair<String,Int>?=null
    private var imageGeneration=0L
    private fun clearHudImage() { imageGeneration++;hudImage=null }
    private suspend fun showHudImage(thread:String,jpeg:ByteArray) {
        if (!phoneOnly || session?.id!=thread) return
        val version=++imageGeneration
        val thumbnail=withContext(Dispatchers.Default) { sampledPhoto(jpeg,180) }
        if(version==imageGeneration && session?.id==thread && phoneOnly) hudImage=thumbnail
    }
    var phonePreview by mutableStateOf(false); private set
    private var previewJob:Job?=null
    fun selectDevice(phone:Boolean) {
        if(phoneOnly==phone) return
        endSession(); stopPhonePreview()
        phoneOnly=phone; prefs.edit().putBoolean("phone_only",phone).apply()
        if(phone) eyewear.pauseSelection() else {
            PhoneHudService.stopIfRunning()
            if(allowLink) eyewear.resumeSelection()
        }
    }
    private suspend fun openCamera(label:String, liveVoice:Boolean=false, manualVoice:Boolean=false):String =
        if(phoneOnly) requireHandset().open() else eyewear.openObservation(label,liveVoice,manualVoice)
    private suspend fun frame(id:String):ObservationFrame? {
        val camera=if(id.startsWith("phone-")) requireHandset().next(id) else eyewear.freshObservation(id)
        // Demo replay (debuggable builds) substitutes only the pixels; the camera session stays real.
        val next=DemoReplay.live()?.let { ObservationFrame(it,android.os.SystemClock.elapsedRealtime()) } ?: camera
        val thread=session?.id
        if(next!=null && phoneOnly && !phonePreview && thread!=null) showHudImage(thread,next.jpeg)
        return next
    }
    private fun releaseCamera(id:String) { if(id.startsWith("phone-")) handset?.release(id) else eyewear.closeObservation(id) }
    private fun requireHandset() = checkNotNull(handset) { "Enable phone camera and microphone in Settings, Device mode." }
    fun startPhonePreview() {
        if(phonePreview || mode.isNotBlank() || working.isNotBlank()) return
        phonePreview=true
        previewJob=scope.launch {
            var id=""
            try {
                id=openCamera("Live camera")
                while(isActive) {
                    frame(id)?.let { f -> previewFrame=withContext(Dispatchers.Default) { android.graphics.BitmapFactory.decodeByteArray(f.jpeg,0,f.jpeg.size) } }
                    delay(200)
                }
            } catch(e:CancellationException){throw e}
            catch(e:Exception){notice=e.message ?: "Camera unavailable."}
            finally { releaseCamera(id);phonePreview=false;previewFrame=null }
        }
    }
    fun stopPhonePreview() { previewJob?.cancel();previewJob=null }
    private var lastEyeCard=PhoneCard()
    fun showCard(label:String,body:String,ticket:String="",handoff:Boolean=false,checked:Boolean=false,tip:String="", visualOnly:Boolean=false, icon:String="") {
        if(phoneOnly) phoneCard=PhoneCard(label,body,ticket,checked,tip)
        else if(usingGlasses) { lastEyeCard=PhoneCard(label,body,ticket,checked,tip);eyewear.sessionCard(label,body,ticket,tip=tip,handoff=handoff,checked=checked,visualOnly=visualOnly,icon=icon) }
    }
    /** A result card that a tool produced for the current Guide answer (author status, saved contact). */
    private data class PinnedCard(val label:String,val body:String,val icon:String)
    private var pinnedCard:PinnedCard?=null
    private var scanShown=false
    private fun syncScan(on:Boolean) {
        if(on==scanShown) return
        scanShown=on
        if(usingGlasses) eyewear.sendJson(JSONObject().put("type","arScan").put("on",on))
    }
    private var liveCaption:LiveCaption?=null
    private fun openLiveCaption() {
        liveCaption?.close()
        liveCaption=if(localDebug || !services.configured("openai")) null else runCatching {
            LiveCaption(services, sentence = { text ->
                val reads=soundsComplete(text)
                if (BuildConfig.DEBUG) android.util.Log.i("GuideVoice","Live caption segment: “${text.takeLast(80)}” reads "+when(reads) { true -> "finished"; false -> "unfinished"; null -> "unclear" })
                main.post { if (phase==MicPhase.Recording && usingGlasses) {
                    if (reads!=null) eyewear.send("turnHint",if(reads) "complete" else "unfinished")
                    if (handsFree) endTurnFromTranscript(reads)
                } }
            }) { text -> main.post {
                if(phase!=MicPhase.Recording || field!=VoiceField.Assistant) return@post
                if(usingGlasses) eyewear.send("liveCaption",text)
                else if(phoneOnly) phoneCard=PhoneCard("Listening","“"+text+"”")
            } }
        }.getOrNull()
    }
    private fun closeLiveCaption() { transcriptEnd?.cancel(); liveCaption?.close(); liveCaption=null }
    private var transcriptEnd:Job?=null
    /**
     * Hands-free backstop for loud places: when the transcript shows the wearer has finished and no new
     * words follow, the phone ends the turn even if the glasses still hear the crowd as talking.
     */
    private fun endTurnFromTranscript(reads:Boolean?) {
        transcriptEnd?.cancel()
        val caption=liveCaption ?: return
        val wait=when(reads) { true -> 1500L; null -> 2600L; false -> 4000L }
        val mark=caption.changedAt
        transcriptEnd=scope.launch {
            delay(wait)
            if (liveCaption===caption && caption.changedAt==mark && !caption.hearing && phase==MicPhase.Recording && fromGlasses) {
                android.util.Log.i("GuideVoice","Hands-free turn ended by the transcript (${wait} ms without new words)")
                eyewear.send("turnHint","end")
            }
        }
    }
    private fun clearCard() { clearHudImage();lastEyeCard=PhoneCard();phoneCard=PhoneCard();eyewear.send("endSession") }
    fun hudConfirm(ticket:String) { confirm(ticket) }
    fun hudEnd(ticket:String=phoneCard.ticket) {
        if(phoneFeedback!=null) { stopOutput();renderSession(quiet=true);return }
        if(ticket!=phoneCard.ticket) return
        if(nativeVisualRunning && manualVisualRecording) { cancelHandsetLiveTurn();return }
        if(!fromGlasses && phase in setOf(MicPhase.Starting,MicPhase.Recording)) {
            val previous=voiceReturnSession
            cancelVoice();stopOutput()
            session=previous?.copy(inFlight="")
            if(session==null) clearCard() else renderSession(quiet=true)
            sendDecisionFeedback(if(session==null) "Voice input canceled." else "Voice input canceled. Back to session.")
            return
        }
        if(ticket.isNotEmpty()) rejectGuideProposal(ticket) else cancelInteraction()
    }
    fun hudTalk() {
        if(phoneFeedback!=null || phoneCard.ticket.isNotEmpty()) return
        val target = field?.takeIf { it == VoiceField.Question && !fromGlasses && phase == MicPhase.Recording } ?: VoiceField.Assistant
        phoneVoice(target)
    }
    val conference = ConferenceSync(this)
    val program get() = if(localDebug) sampleProgram else conference.schedule?.items.orEmpty()
    fun setRate(value:Float) { prefs.edit().putFloat("rate",value.coerceIn(.75f,2f)).apply() }
    fun deviceUnavailable() {
        cancelWork();stopMode();stopOutput();session?.let {pauseInterrupted(it)};renderSession()
    }
    private var phoneFeedback by mutableStateOf<PhoneCard?>(null)
    val canWriteFromHud get() = phoneOnly && phoneFeedback == null &&
        session?.hasDecision != true && phase == MicPhase.Idle && !manualVisualRecording
    fun preparePhoneQuestion() {
        if (session?.oneShot == true) promote()
    }
    val visiblePhoneCard: PhoneCard? get() {
        if (!phoneOnly || wizard.active) return null
        val card = displayedPhoneCard
        if (card == PhoneCard()) return null
        val image=if(phase==MicPhase.Idle && phoneFeedback==null) hudImage else null
        return card.copy(title=notice.ifBlank { card.title },thumbnail=image)
    }
    val displayedPhoneCard get()=phoneFeedback ?: phoneCard
    private fun expireShot() { endSession() }
    /** The practice ended or was left: the Guide takes over the glasses again. */
    fun wizardEnded() {
        // A conversation from before the practice does not come back: the Guide starts idle.
        endSession()
        clearCard()
        if (eyewear.identity.isNotEmpty()) eyewear.send("handsFree",if(handsFreePreference) "on" else "off")
        if(allowLink) eyewear.resumeSelection()
    }
    internal suspend fun transcribeOffline(pcm:ByteArray, phrases:List<String>) = offline.transcribe(pcm,phrases)
    internal suspend fun <T> synthesizeVoice(text:String, use:suspend (File)->T):T = prompts.synthesize(text,rate,use=use)
    fun loginCallback(uri: android.net.Uri) {
        if (!localDebug) scope.launch { conference.callback(uri) }
    }
    private val offline = OfflineVoice(this)
    val services = ModelServices(this)
    val guide = Guide(services)
    private var sessionState by mutableStateOf(GuideSession.restore(prefs))
    var session: GuideSession?
        get() = sessionState
        private set(value) {
            val previous=sessionState
            if(previous?.pending=="align" && (value?.pending!="align" || value.ticket!=previous.ticket))
                alignmentFile(previous.ticket)?.delete()
            if(previous?.id!=value?.id) {clearHudImage();hudScroll=null}
            sessionState = value
            if (value == null) prefs.edit().remove("open_guide").apply() else value.persist(prefs)
        }
    var working by mutableStateOf(""); private set
    var notice by mutableStateOf(""); private set
    private var noticeJob: Job? = null
    private var followUpJob: Job? = null
    private var captureLabel by mutableStateOf("")
    fun captureState(action: GlassAction?): String = when {
        working==captureLabel(action) -> "Working"
        captureLabel==captureLabel(action) && speaking -> "Playing"
        else -> ""
    }
    private var hearingTurn = 0L
    private var announcedPlanControls=""
    private var alignmentControlsThread=""
    private var feedbackTimeout:Job?=null
    private var feedbackPending by mutableStateOf(false)
    private var generation = 0L
    private val followUpSeconds = 30
    private var workingTranscript = ""
    private fun renderSession(forSpeech: Boolean = false, quiet:Boolean=false) {
        val s = session ?: return
        val idle = working.isEmpty() && phase == MicPhase.Idle
        val nativeVoice = guideTapThread == s.id && s.owner=="Guide"
        val showingDecision=phase==MicPhase.Idle && s.hasDecision
        val captureInProgress=isCaptureLabel(working)
        val heading = when {
            showingDecision -> s.decisionTitle
            working=="Retaking photo" -> working
            captureInProgress -> when(working) {
                GlassAction.Person.label -> GlassAction.Person.displayName
                GlassAction.Poster.label -> "Reading poster"
                GlassAction.Slide.label -> "Reading slide"
                GlassAction.Scene.label -> "Describing scene"
                LOOK_LABEL -> "Looking"
                else -> working
            }
            nativeVoice && guideVoice?.submitted==true && working=="Thinking" &&
                guideVoice?.transcript.isNullOrBlank() && !speaking -> "Thinking"
            nativeVoice && guideVoice?.submitted==true -> "Guide"
            phase == MicPhase.Transcribing -> if (nativeVoice) "Thinking" else "Recognizing speech"
            phase == MicPhase.Recording -> "Listening"
            working.isNotEmpty() && !speaking -> working
            s.owner != "Guide" -> s.owner
            s.oneShot -> results.items.firstOrNull { it.id == s.id }?.action?.ifBlank { "Single capture" } ?: "Single capture"
            else -> "Guide"
        }
        val body = when {
            phase == MicPhase.Starting -> "Opening microphone…"
            phase == MicPhase.Recording -> if(fromGlasses) "" else "Phone microphone"
            phase == MicPhase.Transcribing -> ""
            showingDecision -> s.planPrompt.ifBlank { s.card }
            captureInProgress -> guideVoice?.transcript?.ifBlank { workingTranscript }.orEmpty().ifBlank { workingTranscript }
            !idle && !speaking -> workingTranscript.takeIf { it.isNotBlank() }?.let { "“"+it+"”" }.orEmpty()
            else -> s.card
        }
        val ticket = if (idle || showingDecision) s.ticket else ""
        syncScan(captureInProgress && (working==GlassAction.Poster.label || working==GlassAction.Slide.label || working==LOOK_LABEL))
        if (phase==MicPhase.Starting || phase==MicPhase.Recording) {
            if(phoneOnly) { phoneCard=PhoneCard(if(phase==MicPhase.Starting) "Opening microphone…" else "Listening");return }
            if(fromGlasses) return // Glasses switch cards when their mic actually opens.
            eyewear.inputCard(if(phase==MicPhase.Starting) "Opening microphone…" else "Listening",body)
            return
        }
        if (!showingDecision && nativeVisualRunning && s.owner=="Visual assistant" && !forSpeech) {
            nativeCard(body.ifBlank { if(manualVisualRunning && !manualVisualRecording) "Mic off" else "Listening" })
            return
        }
        val pin=pinnedCard?.takeIf { heading=="Guide" && !showingDecision }
        if (forSpeech && usingGlasses) lastEyeCard = PhoneCard(heading,body,ticket)
        else if (pin!=null) showCard(pin.label,pin.body,ticket,checked=pin.icon=="CHECK",visualOnly=true,icon=pin.icon)
        else showCard(heading,body,ticket,visualOnly=nativeVoice || quiet)
    }
    private fun deadline() {
        followUpJob?.cancel()
        val s = session ?: return
        if (!s.oneShot || s.until == 0L) return
        followUpJob = scope.launch {
            delay((s.until - System.currentTimeMillis()).coerceAtLeast(0))
            if (session?.id == s.id && session?.until == s.until && session?.oneShot == true) expireShot()
        }
    }
    fun checkWindow() {
        val s = session ?: return
        if (s.oneShot && s.until > 0 && s.until <= System.currentTimeMillis()) expireShot()
    }
    private fun playbackDone(ok: Boolean = true) {
        if(phoneOnly && phoneFeedback!=null) clearFeedbackCue()
        hearingTurn = 0; captureLabel=""
        val s = session ?: return
        if (!s.hasDecision && s.oneShot && s.until == 0L) {
            session = s.copy(until=System.currentTimeMillis()+followUpSeconds*1000L)
            deadline()
        }
        renderSession()
        val decision=session
        if (decision?.hasDecision==true && decision.ticket.isNotEmpty() && decision.ticket!=announcedPlanControls) {
            announcedPlanControls=decision.ticket
            if(decision.pending!="meet_person" && (decision.pending!="align" || alignmentControlsThread!=decision.id)) {
                if(decision.pending=="align") alignmentControlsThread=decision.id
                eyewear.send("planControls",decision.ticket)
            }
        }
    }
    private fun promote() {
        checkWindow()
        followUpJob?.cancel()
        val s = session
        if (s == null) session = GuideSession() else if (s.oneShot) session = s.copy(oneShot=false,until=0)
    }
    fun openComposer() {
        if (!guideAvailable) return
        cancelVoice(); cancelWork(); liveVisual?.interrupt(); stopOutput(); promote(); renderSession()
    }
    private fun busyHint() {
        noticeJob?.cancel()
        notice = "Busy · try again shortly"
        eyewear.send("busyNotice")
        noticeJob = scope.launch { delay(1200); notice="" }
    }
    private fun cancelWork() {
        generation++; actionJob?.cancel(); cancelGuideVoice(); working=""; workingTranscript=""
    }
    fun acknowledgeWork() {
        if (usingGlasses) eyewear.workCue() else playCue(InteractionSound.Kind.WORKING)
    }

    fun playCue(kind: InteractionSound.Kind, preview: Boolean = false, periodic: Boolean = false) {
        if (preview && (phase == MicPhase.Recording || phase == MicPhase.Starting)) return
        if (usingGlasses) {
            val message = when { preview -> "previewCue"; periodic -> "ambientCue"; else -> "interactionCue" }
            eyewear.send(message, kind.name)
        } else InteractionSound.play(kind)
    }

    var nativeVisualRunning by mutableStateOf(false); private set
    var manualVisualRunning by mutableStateOf(false); private set
    var manualVisualRecording by mutableStateOf(false); private set
    var manualVisualPreference by mutableStateOf(prefs.getBoolean("visual_two_finger_voice",true)); private set
    /** Hands-free conversation: a two-finger hold starts; then the wearer just speaks, interrupts, and pauses to send. */
    var handsFreePreference by mutableStateOf(prefs.getBoolean("hands_free",true)); private set
    private val handsFree get() = handsFreePreference && usingGlasses
    fun chooseHandsFree(value:Boolean) {
        handsFreePreference=value
        prefs.edit().putBoolean("hands_free",value).apply()
        eyewear.send("handsFree",if(value) "on" else "off")
    }

    private fun ongoingCue(): InteractionSound.Kind? {
        if ((!phoneOnly && !usingGlasses) || speaking || feedbackPending ||
            phase==MicPhase.Starting || phase==MicPhase.Recording || manualVisualRecording) return null
        if (nativeVisualRunning && (!manualVisualRunning || !visualCameraReady)) return null
        if (guideVoice?.submitted==true) return if(phoneOnly) InteractionSound.Kind.THINKING else null // The glasses time the cue against actual PCM playback.
        if (nativeVisualRunning && listeningForLiveReply) return InteractionSound.Kind.THINKING
        if (awaitingFirstSpeech && phase == MicPhase.Idle) return InteractionSound.Kind.WORKING
        return session.feedbackCue(phase, speaking, working.isNotEmpty() || mode.isNotEmpty() && mode!="Visual assistant",
            true, System.currentTimeMillis())
    }

    private fun observeCues() {
        scope.launch {
            snapshotFlow { session?.id to ongoingCue() }.collectLatest { (_, cue) ->
                if (cue == null) return@collectLatest
                delay(when(cue) {
                    InteractionSound.Kind.THINKING -> 650L
                    InteractionSound.Kind.WAITING -> 1500L
                    else -> 2000L
                })
                while (ongoingCue() == cue) {
                    playCue(cue, periodic = true)
                    delay(when(cue) {
                        InteractionSound.Kind.THINKING -> 1800L
                        InteractionSound.Kind.WAITING -> 3000L
                        else -> 6000L
                    })
                }
            }
        }
    }

    fun cancelInteraction() {
        endSession()
        playCue(InteractionSound.Kind.CANCELED)
    }

    fun endSession() {
        InteractionSound.stopPassive()
        followUpJob?.cancel(); noticeJob?.cancel(); notice=""
        cancelWork(); stopMode(); cancelVoice(); stopOutput()
        guideTapThread=null
        session = null; clearCard(); voiceMessage="Stopped."
    }
    private fun pauseInterrupted(s: GuideSession) {
        val clean = s.copy(inFlight="")
        if(s.hasDecision) { session=clean;return }
        session = when {
            s.owner != "Guide" -> clean.question("resume",s.owner).copy(card="Observation paused. Resume?")
            isCaptureLabel(s.inFlight) -> clean.question("retake",s.inFlight,s.failedTurn).copy(card="Reading interrupted. Retake the photo?")
            s.inFlight.isNotEmpty() -> clean.clearQuestion().copy(card="Interrupted.")
            else -> clean
        }
    }
    fun restoreDeviceCard() { restoreCard() }
    private fun restoreCard() {
        checkWindow()
        val s = session ?: return
        if (!s.hasDecision && s.oneShot && s.until == 0L && !speaking && working.isEmpty()) playbackDone()
        else { renderSession(); deadline() }
    }
    var field by mutableStateOf<VoiceField?>(null); private set
    var phase by mutableStateOf(MicPhase.Idle); private set
    var voiceMessage by mutableStateOf(""); private set
    var dictation by mutableStateOf<Dictation?>(null); private set
    private var awaitingFirstSpeech by mutableStateOf(false)
    var speaking by mutableStateOf(false); private set
    private var debugSetting by mutableStateOf(prefs.getBoolean("local_debug", !BuildConfig.LIVE_GUIDE))
    val localDebug get() = debugSetting
    private var revision = 0
    private var tts: TextToSpeech? = null
    var ttsReady by mutableStateOf(false); private set
    var voices by mutableStateOf<List<android.speech.tts.Voice>>(emptyList()); private set
    var voiceName by mutableStateOf(prefs.getString("speech_voice", "").orEmpty()); private set
    private var playbackVoice = ""
    private var voiceGeneration = 0
    fun chooseVoice(name: String) {
        val engine = tts ?: return
        if (name.isNotEmpty() && voices.none { it.name == name }) return
        stopOutput()
        if (selectInstalledVoice(engine, name)) {
            voiceName = name
            playbackVoice = engine.voice?.name.orEmpty()
            prefs.edit().putString("speech_voice", name).apply()
            warmPrompts()
        }
    }
    private var utterance = 0L
    private var clipJob: Job? = null
    private val visualPlaybackJobs = mutableSetOf<Job>()
    private var visualPlaybackReceipt: Pair<Long,CompletableDeferred<Boolean>>? = null
    var fromGlasses by mutableStateOf(false); private set
    private var recordingId = ""
    private var buffer: ByteArrayOutputStream? = null
    private var guideTapThread: String? = null
    private var guideVoice by mutableStateOf<GuideVoiceInput?>(null)
    private var voiceReturnSession: GuideSession? = null
    private var voiceToolOutput: VoiceToolOutput? = null

    private class VoiceToolOutput {
        var text=""
        var action=""
        var title=""
        var jpeg:ByteArray?=null
        var retry=false
        var replaces=0L
        var receipt=0L
    }

    private class GuideVoiceInput(val thread: String, val glassesOutput:Boolean) {
        val audio = Channel<ByteArray>(160)
        var job: Job? = null
        var playback: PcmSynthesis? = null
        var transcript = ""
        var userSaved = false
        var wearerText = ""
        var submitted by mutableStateOf(false)
        var handoff: (() -> Unit)? = null
        var replyHandedOff=false
        var toolOutput: VoiceToolOutput? = null
        var confirmationPrompt = ""
        /** A look the phone itself asked for: its subject, whatever focus the model picks. */
        var lookFocus: String? = null
    }
    private var recJob: Job? = null
    private var asrJob: Job? = null
    private var actionJob: Job? = null
    private val finish = AtomicBoolean()
    private val expiry = Runnable { fail("Voice input expired. Try opening the microphone again.") }
    val rate get() = prefs.getFloat("rate",1.15f)
    var mode by mutableStateOf(""); private set
    private var scanJob: Job? = null
    var dismissScreenTask: (() -> Unit)? = null
    var openPage: ((String)->Unit)? = null
    var pendingPage: String? = null
    fun changeDebug(value: Boolean) {
        endSession()
        debugSetting=value; prefs.edit().putBoolean("local_debug",value).apply()
    }
    fun chooseLanguage(value:ReplyLanguage) {
        if(value==services.primaryLanguage) return
        services.chooseLanguage(value)
        val active=session ?: return
        if(liveVisual!=null && mode.isNotEmpty()) {
            val owner=mode
            val previous=scanJob
            stopMode();stopOutput()
            scope.launch {
                previous?.join()
                if(session?.id==active.id && mode.isEmpty()) startMode(owner,active.task)
            }
        }
    }

    /** True when the Guide can answer: with sample answers, or with an OpenAI key. */
    val guideReady get() = localDebug || services.configured("openai")
    fun serviceChanged(slot:String) {
        // Adding a key means the wearer wants the live Guide, so sample answers end.
        if (slot=="openai" && localDebug && services.configured("openai")) changeDebug(false)
        val owner = mode.ifEmpty { session?.owner.orEmpty() }
        if(slot=="gemini" && owner in setOf("Visual assistant","Poster discovery")) endSession()
        if (slot=="openai" && working.isNotEmpty() && mode.isEmpty()) {
            cancelWork(); session=session?.clearQuestion()?.copy(inFlight="",card="Model settings changed. Hold to continue."); renderSession()
        }
    }
    private val prompts = PromptVoice(this) { tts }
    private var setupJob:Job?=null
    private var hudVoiceJob:Job?=null
    private val rateListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "rate" || key == "local_debug") warmPrompts()
    }
    /** Tells the glasses which voice and speed to cache their setup words in. */
    private fun warmPrompts() {
        val speaker = tts ?: return
        if (!ttsReady || eyewear.identity.isEmpty() || !selectInstalledVoice(speaker, playbackVoice)) return
        eyewear.setupVoice("setup:"+speaker.defaultEngine+"|"+speaker.voice?.name,rate)
    }

    init {
        scope.launch { conference.restore() }
        observeCues()
        prefs.registerOnSharedPreferenceChangeListener(rateListener)
        eyewear.linkAllowed = {allowLink}
        eyewear.onPractice = { j -> wizard.message(j) }
        eyewear.onVoice = ::remoteVoice
        eyewear.onLiveVoiceTurn = ::liveTurn
        eyewear.onLiveVoiceCanceled = {
            if(nativeVisualRunning && manualVisualRunning && manualVisualRecording) {
                liveVisual?.cancelSpeechActivity()
                manualVisualRecording=false
                listeningForLiveReply=false
                nativeCard(session?.card?.takeIf(String::isNotBlank) ?: visualMicHint(true))
            }
        }
        eyewear.onLiveWearerStart = {
            if(nativeVisualRunning && !manualVisualRunning) liveVisual?.wearerStarted()
        }
        eyewear.onLiveVoice = { bytes ->
            if(nativeVisualRunning) {
                if (bytes != null) liveVisual?.sendAudio(bytes)
                else {
                    val task=session?.task.orEmpty()
                    stopMode(); stopOutput()
                    session=session?.question("resume","Visual assistant")?.copy(task=task)
                    say("The live microphone could not open. Check the glasses microphone permission.")
                }
            }
        }
        eyewear.onDismiss = onDismiss@{
            dismissScreenTask?.invoke()
            pendingPage = null
            endSession()
            main.post { playCue(InteractionSound.Kind.CANCELED) }
        }
        eyewear.onSetupWords = { profile,words ->
            setupJob?.cancel()
            setupJob=scope.launch {
                suspend fun waitForIdle() {
                    while (wizard.practicing || session != null || hudVoiceJob?.isActive == true || speaking ||
                        phase != MicPhase.Idle) delay(250)
                }
                delay(2000)
                for(id in words.keys().asSequence().take(80)) {
                    waitForIdle()
                    try { prompts.synthesize(words.getString(id).take(180),1f){file->
                        val data=withContext(Dispatchers.IO){ file.readBytes() }
                        eyewear.setupWord(profile,id,data,::waitForIdle)
                    } } catch(e:CancellationException){throw e} catch(_:Exception){break}
                }
            }
        }
        eyewear.onReadHud = { id,text ->
            hudVoiceJob?.cancel()
            hudVoiceJob=scope.launch {
                try {
                    withTimeout(5000){ while(!ttsReady) delay(50) }
                    check(prepareReplyVoice(checkNotNull(tts),text))
                    prompts.readHud(text,rate,id,eyewear)
                } catch(e:TimeoutCancellationException){eyewear.hudFailed(id)}
                catch(e:CancellationException){throw e}
                catch(_:Exception){eyewear.hudFailed(id);audioError()}
            }
        }
        eyewear.onCancelHudRead = { hudVoiceJob?.cancel() }
        eyewear.onVideoStall = { stalled -> if(mode.isNotEmpty())
            liveNotice(if(stalled) "Camera video stalled. Waiting for it to come back." else "Camera video is back.") }
        eyewear.onReady = { warmPrompts(); eyewear.send("handsFree",if(handsFreePreference) "on" else "off"); if (wizard.active) wizard.connected() else restoreCard() }
        eyewear.onConfirm = ::hudConfirm
        eyewear.onReject = ::rejectGuideProposal
        eyewear.onFeedbackEnded = ::clearFeedbackCue
        eyewear.onLoss = onLoss@{ setupJob?.cancel();hudVoiceJob?.cancel()
            if(wizard.active) { wizard.linkLost(); return@onLoss }
            if(!usingGlasses) return@onLoss // An unsuccessful reconnect cannot interrupt a phone-only turn.
            cancelVoice(); cancelWork(); stopMode(); stopOutput()
            session?.let { s ->
                pauseInterrupted(s)
                if (!s.hasDecision && s.oneShot && s.until == 0L) playbackDone()
            }
        }
        eyewear.onBookmarkReply = { text -> stopOutput(); speak(text, prefs.getFloat("rate", 1.15f)) }
        eyewear.onSpeechCanceled = { token -> if(token==utterance) {
            awaitingFirstSpeech=false; speaking=false;if(hearingTurn>0)results.interrupted(hearingTurn);hearingTurn=0
        } }
        eyewear.onPlaying = { token ->
            if (token == utterance) awaitingFirstSpeech = false
            if (token==utterance && speechStartedAt>0) android.util.Log.i("GuideSpeech","Phone reply playing after "+
                (android.os.SystemClock.elapsedRealtime()-speechStartedAt)+" ms")
        }
        eyewear.onFinished = onFinished@{ token, ok ->
            visualPlaybackReceipt?.takeIf { it.first==token }?.second?.complete(ok)
            if (token == utterance) {
                awaitingFirstSpeech = false
                speaking = false
                if (!ok && hearingTurn > 0) results.interrupted(hearingTurn)
                playbackDone(ok)
                if (!ok) android.widget.Toast.makeText(this, "Glasses could not play the reply. The text is in Recent activity.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        initializeVoice()
    }

    fun initializeVoice() {
        val generation = ++voiceGeneration
        tts?.shutdown()
        ttsReady = false
        tts = TextToSpeech(this) { status -> main.post {
            if (generation != voiceGeneration) return@post
            val engine = tts
            if (status == TextToSpeech.SUCCESS && engine != null) {
                voices = installedVoices(engine)
                if (voiceName.isNotEmpty() && voices.none { it.name == voiceName }) {
                    voiceName = ""; prefs.edit().remove("speech_voice").apply()
                }
                ttsReady = selectInstalledVoice(engine, voiceName)
                playbackVoice = engine.voice?.name.orEmpty()
                warmPrompts()
            }
        } }
        tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onBeginSynthesis(id: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) =
                prompts.begin(id, sampleRateInHz, audioFormat, channelCount)
            override fun onAudioAvailable(id: String?, audio: ByteArray) = prompts.audio(id, audio)
            override fun onStart(id: String?) = runOnUiThread {
                if (id == utterance.toString() && !usingGlasses) {
                    awaitingFirstSpeech = false
                    android.util.Log.i("GuideSpeech","Handset TTS started after "+
                        (android.os.SystemClock.elapsedRealtime()-speechStartedAt)+" ms")
                }
            }
            override fun onDone(id: String?) = finished(id, true)
            override fun onError(id: String?) = finished(id, false)
            override fun onStop(id: String?, interrupted: Boolean) = finished(id, false)
            private fun finished(id: String?, ok: Boolean) { if (prompts.finished(id,ok)) return; runOnUiThread {
                if (id == utterance.toString()) {
                if (!ok) audioError()
                speaking = false
                if (session == null) { eyewear.send("hide") } else playbackDone(ok)
            } } }
        })
    }
    private var speechStartedAt=0L
    fun speak(bodyText: String, rate: Float): Boolean {
        val person=session?.takeIf {it.pending=="meet_person" && it.planPrompt==bodyText}
        val hint=if(person==null) "" else {
            val zh=services.primaryLanguage==ReplyLanguage.Mandarin
            when {
                usingGlasses -> if(zh) "双指前滑保存，后滑取消。" else "Swipe forward with two fingers to save, or back to cancel."
                getSystemService(android.view.accessibility.AccessibilityManager::class.java).isTouchExplorationEnabled ->
                    if(zh) "使用确认操作保存，或选择取消。" else "Use the Confirm action to save, or Cancel."
                else -> if(zh) "向左滑动保存，向右滑动取消。" else "Swipe left to save, or right to cancel."
            }
        }
        val text=if(hint.isBlank() || usingGlasses) bodyText else "$bodyText. $hint"
        speechStartedAt=android.os.SystemClock.elapsedRealtime()
        if (usingGlasses) {
            val card=lastEyeCard
            val held=session!=null
            val body=if(held && (card.body.startsWith(text) || session?.card?.let { it.isNotBlank() && card.body.startsWith(it) && text.startsWith(it.substringBefore('\n')) }==true)) card.body else text
            speaking=true; awaitingFirstSpeech=true
            eyewear.spokenCard(if(held) card.title else "Guide",body,if(held) card.ticket else "",++utterance,held,speechHint=hint)
            return true
        }
        if (!ttsReady) return false
        val speaker = tts ?: return false
        speaker.setAudioAttributes(android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        if (!prepareReplyVoice(speaker,text)) return false
        speaker.setSpeechRate(rate)
        if (getSystemService(android.view.accessibility.AccessibilityManager::class.java).isTouchExplorationEnabled) {
            // TalkBack can flush the engine's speech queue during focus changes. Own reply playback
            // independently, while the screen reader continues to narrate the controls.
            val token = ++utterance
            speaking = true
            awaitingFirstSpeech = true
            clipJob = scope.launch {
                val ok = try {
                    prompts.synthesize(text, rate) { file ->
                        val player = android.media.MediaPlayer()
                        val done = CompletableDeferred<Unit>()
                        val prepared = CompletableDeferred<Unit>()
                        try {
                            player.setAudioAttributes(android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            player.setDataSource(file.path)
                            player.setOnPreparedListener { prepared.complete(Unit) }
                            player.setOnCompletionListener { done.complete(Unit) }
                            player.setOnErrorListener { _, _, _ ->
                                val error = IllegalStateException("Speech playback failed")
                                prepared.completeExceptionally(error); done.completeExceptionally(error); true
                            }
                            player.prepareAsync()
                            withTimeout(10000) { prepared.await() }
                            currentCoroutineContext().ensureActive()
                            player.start(); awaitingFirstSpeech = false
                            withTimeout(player.duration.coerceAtLeast(0) + 5000L) { done.await() }
                        } finally { player.release() }
                    }
                    true
                } catch (_: TimeoutCancellationException) { false }
                catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                if (utterance == token) {
                    awaitingFirstSpeech = false; speaking = false
                    if (!ok) audioError()
                    if (session != null) playbackDone(ok)
                }
            }
            return true
        }
        awaitingFirstSpeech = true
        speaking = speaker.speak(text, TextToSpeech.QUEUE_FLUSH, null, (++utterance).toString()) == TextToSpeech.SUCCESS
        if (!speaking) awaitingFirstSpeech = false
        return speaking
    }

    private fun prepareReplyVoice(engine: TextToSpeech,text: String): Boolean {
        val selected=selectReplyVoice(engine,playbackVoice,text)
        if (!selected && mandarinReply(text)) android.widget.Toast.makeText(this,
            "Install an offline Mandarin voice in Android’s text-to-speech settings.",
            android.widget.Toast.LENGTH_LONG).show()
        return selected
    }

    private fun audioError() {
        android.widget.Toast.makeText(this, "Audio unavailable. Read the reply in Recent activity.", android.widget.Toast.LENGTH_LONG).show()
    }
    fun stopOutput(notifyGlasses: Boolean = true) {
        clearFeedbackCue()
        for (job in visualPlaybackJobs.toList()) job.cancel()
        livePcm?.packets?.cancel()
        livePcm=null
        awaitingFirstSpeech = false
        captureLabel=""
        if (speaking && hearingTurn > 0) results.interrupted(hearingTurn)
        hearingTurn = 0
        val stopEngine = speaking
        utterance++; speaking = false
        clipJob?.cancel(); clipJob = null
        if (stopEngine) tts?.stop()
        if(notifyGlasses) eyewear.send("hide")
    }

    fun awaitMicPermission(target: VoiceField) {
        if (target!=VoiceField.Interests && !guideAvailable) return
        if (target!=VoiceField.Interests) { promote(); renderSession() }
    }
    fun phoneVoice(target: VoiceField) {
        if (target!=VoiceField.Interests && !guideAvailable) return
        if(nativeVisualRunning && target!=VoiceField.Interests) {
            if(phoneOnly) { if(manualVisualRunning) toggleHandsetLiveTurn();return }
            if(visualCameraReady && !manualVisualRecording) nativeCard(if(listeningForLiveReply) "Thinking" else visualMicHint(manualVisualRunning))
            return
        }
        if (phase != MicPhase.Idle) {
            if (!fromGlasses && field == target && phase == MicPhase.Recording) finish.set(true)
            else if (fromGlasses && target == VoiceField.Assistant) eyewear.sendVoice("voiceStop",recordingId)
            return
        }
        begin(target, false)
    }
    private fun begin(target: VoiceField, remote: Boolean, ticket: String? = null, instant:Boolean=false) {
        if (!remote) acknowledgeWork()
        voiceReturnSession=session
        cancelWork(); stopOutput(notifyGlasses=!remote)
        if (target != VoiceField.Interests) {
            promote()
            if (liveVisual != null && session?.owner == mode) {
                liveVisual?.interrupt()
                if (remote) pauseLiveCamera?.invoke()
            } else {
                scanJob?.cancel(); scanJob=null
                if(session?.owner=="Guide") mode=""
            }
        }
        fromGlasses=remote; field=target; phase=MicPhase.Starting; voiceMessage="Opening microphone…"
        if(target!=VoiceField.Interests) session=session?.copy(inFlight="Listening")
        renderSession()
        val id=if(instant) requireNotNull(ticket) else UUID.randomUUID().toString(); recordingId=id
        val current = session
        val voice = current?.takeIf { it.owner=="Guide" && target!=VoiceField.Interests && realtimeGuideAvailable }?.let { startGuideVoice(it) }
        if (voice != null) { openLiveCaption(); renderSession(); voice.job?.start() }
        val pcm=if (voice==null) ByteArrayOutputStream() else null
        buffer=pcm
        main.postDelayed(expiry, if(usingGlasses) 60000 else 25000)
        if (remote) {
            if(!instant) eyewear.sendVoice("voiceStart",id,ticket,null,continuousVoice=voice!=null)
            return
        }
        finish.set(false)
        val activity = if (phoneOnly && target != VoiceField.Interests) VoiceActivity() else null
        recJob=scope.launch {
            try {
                VoiceCapture.record(this@PhoneRuntime,false,finish,{
                    withContext(Dispatchers.Main) {
                        main.removeCallbacks(expiry)
                        if (voice==null) main.postDelayed(expiry,25000)
                        phase=MicPhase.Recording
                        voiceMessage="Listening on phone · tap again to send"
                        if(!usingGlasses) renderSession()
                    }
                }, signal = { opening -> withContext(Dispatchers.Main.immediate) {
                    playCue(if (opening) InteractionSound.Kind.VOICE_START else InteractionSound.Kind.VOICE_END)
                } }, continuous=voice!=null) {
                    activity?.observe(it)
                    if (voice!=null) { check(voice.audio.trySend(it).isSuccess) { "Voice upload is too slow." }; liveCaption?.append(it) }
                    else pcm?.write(it)
                }
                if (recordingId==id) {
                    if (activity?.hasInput == false) hudEnd()
                    else if (voice!=null) submitGuideVoice(voice)
                    else recognize()
                }
            } catch(e: CancellationException){ throw e }
            catch(e: Exception){ fail("Phone microphone unavailable. Check microphone permission.") }
        }
    }
    fun cancelVoice() {
        if (fromGlasses && recordingId.isNotEmpty()) eyewear.sendVoice("voiceCancel",recordingId)
        cancelGuideVoice()
        closeLiveCaption()
        recordingId=""; voiceReturnSession=null; recJob?.cancel();asrJob?.cancel();buffer=null
        main.removeCallbacks(expiry); phase=MicPhase.Idle;field=null;fromGlasses=false
    }
    fun failPermission() { fail("Allow microphone access to use phone voice input.") }
    private fun fail(msg:String) {
        if (guideVoice!=null) { guideVoiceFailed(msg); return }
        cancelVoice()
        val s=session
        if (s!=null && s.owner!="Guide" && scanJob?.isActive!=true) {
            stopMode(); session=s.question("resume",s.owner)
            say(msg)
        } else say(msg)
    }
    private fun hudPhaseMessage(text:String) { if(usingGlasses) eyewear.send("show",text) }
    private fun remoteVoice(j:JSONObject) {
        val type=j.optString("type")
        if(type=="voiceGesture") {
            if(!usingGlasses) { eyewear.sendVoice("voiceDeclined","",j.optString("ticket")); return }
            heardTurn=j.optBoolean("heard")
            if(phase==MicPhase.Idle) begin(VoiceField.Assistant,true,j.optString("ticket"),j.optBoolean("instant"))
            else if(fromGlasses && phase in setOf(MicPhase.Transcribing, MicPhase.Recording)) {
                // A fresh ticket means the previous recording has already ended on the glasses.
                cancelVoice()
                begin(VoiceField.Assistant,true,j.optString("ticket"),j.optBoolean("instant"))
            }
            else {
                eyewear.sendVoice("voiceDeclined", "", j.optString("ticket"))
                hudPhaseMessage("Voice input already in use")
            }
            return
        }
        if(!fromGlasses || recordingId.isEmpty() || j.optString("id")!=recordingId) return
        when(type) {
            "voiceReady" -> {
                main.removeCallbacks(expiry)
                if (guideVoice==null) main.postDelayed(expiry,25000)
                android.util.Log.i("GuideVoice","Glasses microphone ready")
                phase=MicPhase.Recording
                voiceMessage="Listening on glasses · tap with two fingers to send"
            }
            "voicePcm" -> {
                if(phase!=MicPhase.Recording)return
                val bytes=runCatching {android.util.Base64.decode(j.getString("pcm"),android.util.Base64.NO_WRAP)}.getOrNull()
                val voice=guideVoice
                if (bytes==null || bytes.size>3200 || bytes.size%2!=0) fail("Invalid microphone stream.")
                else if (voice!=null) {
                    if (!voice.audio.trySend(bytes).isSuccess) fail("Voice upload is too slow. Try again.")
                    else liveCaption?.append(bytes)
                } else {
                    val b=buffer ?: return
                    if (b.size()+bytes.size>VoiceCapture.MAX_BYTES) fail("Invalid microphone stream.")
                    else b.write(bytes)
                }
            }
            "voiceEnd" -> if (phase==MicPhase.Recording) {
                val voice=guideVoice
                if (voice!=null) {
                    if(j.optBoolean("submitted")) submitGuideVoice(voice) else fail("Recording ended. Try again.")
                } else recognize()
            }
            "voiceCanceled" -> {
                val prior=voiceReturnSession
                cancelVoice()
                voiceMessage="Recording canceled."
                session=prior?.copy(inFlight="")
                if (session==null) {
                    clearCard()
                    sendDecisionFeedback("Voice input canceled.")
                } else { renderSession(quiet=true); deadline() }
            }
            "voiceError" -> fail(when (j.optString("reason")) {
                "permission" -> "Allow microphone access in Companion setup on the glasses."
                "camera" -> "Finish the camera task before starting a voice question."
                "busy" -> "The previous voice turn is closing. Try again after the end tone."
                "expired" -> "Voice request expired. Try opening the microphone again."
                "screen" -> "Couldn’t open the glasses microphone controls. Try again."
                "link" -> "Voice transfer was interrupted. Check the glasses connection."
                "mic" -> "The glasses microphone could not record. Try again."
                else -> "Voice input did not start. Try again."
            })
        }
    }
    private fun startGuideVoice(current: GuideSession, report: VoiceToolOutput? = null, prompt: String? = null, firstTool: String? = null, visualHandoff:Boolean=false, lookRequest:String?=null): GuideVoiceInput {
        val turn = GuideVoiceInput(current.id,usingGlasses)
        if(firstTool=="look") turn.lookFocus=lookRequest ?: "auto"
        if(report==null) pinnedCard=null
        turn.toolOutput=report
        turn.submitted=report!=null || prompt!=null
        val available = if (report!=null) emptyList() else if(visualHandoff) listOf(
            "find_author_sessions","search_program","read_program_details","read_plan","add_sessions_to_plan","replace_plan_sessions","remove_session_from_plan"
        ) else availableGuideTools(current) + listOf(
            "stop_guide", "open_guide_page", "bookmark_program_session",
            "unbookmark_program_session", "adjust_reading_speed", "repeat_last_answer")
        val turnGeneration=generation
        guideVoice=turn
        guideTapThread=current.id
        if (usingGlasses) eyewear.send("guideTap",if(eyewear.onboardVideo) "fast" else "on")
        turn.job=scope.launch(start=CoroutineStart.LAZY) {
            if(turn.submitted) eyewear.send("guideActivity","thinking")
            try {
                val pending=if (!current.hasDecision) "" else if (handsFree)
                    " A decision is pending. The wearer answers it by voice. If they say something else, answer briefly, then ask them to say yes or no."
                    else " A decision is pending. The wearer resolves it with the confirmation controls."
                val history=if (report==null) guide.voiceHistory(personal(),results.turns(current.id)) else org.json.JSONArray()
                if (prompt!=null) {
                    saveGuideUser(turn,prompt)
                    android.util.Log.i("GuideVoice","Realtime Guide text submitted, tool="+(firstTool ?: "auto"))
                }
                val answer=VoiceGuide(services).run(
                    history,
                    if (report==null) guide.voiceInstructions(conferenceGuideContext()+pending)+(if(visualHandoff) "\nThe visual assistant handed this current request to you. The visual context event contains its evidence. Use find_author_sessions for a named person. Carry out only the latest request, including proposing the matching sessions when requested. Earlier requests were handled already." else "")
                    else services.primaryLanguage.rule+" Read the supplied Guide status in that language. Do not add commentary.",
                    guide.toolDefinitions(available),turn.audio,textInput=report?.text ?: prompt,firstTool=firstTool,
                    submitted={ android.util.Log.i("GuideVoice","Realtime Guide voice committed") },
                    onAudio={ playGuideVoice(turn,it) },
                    onTranscript={ words ->
                        if (guideVoice===turn) {
                            if (!turn.replyHandedOff) {
                                turn.transcript=words
                                renderGuideCaption(turn,words)
                            }
                        }
                    },
                    onUser={ words -> saveGuideUser(turn,words) },
                    onToolActivity={ active ->
                        if(guideVoice===turn && !turn.replyHandedOff) eyewear.send("guideActivity",if(active) "tool" else "thinking")
                    },
                    shouldFinishTools={ turn.confirmationPrompt.isNotBlank() || turn.handoff!=null },
                    tool={ name, args ->
                        check(name in available) { "That voice tool is unavailable." }
                        val decided=guide.decision(name,args)
                        val focus=turn.lookFocus.takeIf { name=="look" }
                        if(focus!=null) turn.lookFocus=null
                        guideVoiceTool(turn,current,if(focus!=null) decided.copy(focus=focus) else decided)
                    })
                saveGuideUser(turn,answer.user)
                demoLog("Guide said: ${answer.reply}")
                if (guideVoice !== turn || turn.replyHandedOff) return@launch
                val tool=turn.toolOutput
                val text=answer.reply.ifBlank { tool?.text.orEmpty() }
                val saved=if (tool!=null && tool.receipt>0) tool.receipt else if (text.isBlank()) 0 else results.append(current.id,tool?.title?.ifBlank { text.take(70) } ?: text.take(70),
                    "assistant",text,tool?.action.orEmpty(),tool?.jpeg,tool?.retry==true,tool?.replaces ?: 0)
                if (turn.playback!=null && speaking) hearingTurn=saved
                val updated=session?.takeIf { it.id==turn.thread }
                if (updated!=null) {
                    val state=if (report==null && tool?.retry==true && updated.pending!="align") updated.question("retake",tool.action,saved).copy(planPrompt=tool.text) else updated
                    session=state.copy(card=if(state.hasDecision && state.planPrompt.isNotBlank()) state.card else text.ifBlank { state.card },inFlight="")
                }
                working=""; workingTranscript=""
                voiceMessage=text
                eyewear.send("guideActivity","off")
                turn.playback?.packets?.close()
                guideVoice=null
                renderSession()
                val handoff=turn.handoff
                if (handoff!=null) {
                    snapshotFlow { speaking }.first { !it }
                    if (session?.id==turn.thread && generation==turnGeneration) handoff()
                }
            } catch (e: TimeoutCancellationException) {
                if (guideVoice===turn) {
                    if (turn.replyHandedOff) return@launch
                    if (report==null) guideVoiceFailed("The voice service timed out. Try again.")
                    else { turn.playback?.packets?.close();audioError() }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (guideVoice===turn) {
                    if (turn.replyHandedOff) return@launch
                    if (report==null) guideVoiceFailed(e.message ?: "The voice service couldn't finish. Try again.")
                    else { turn.playback?.packets?.close();audioError() }
                }
            } finally {
                turn.audio.cancel()
                if (guideVoice===turn) {
                    guideVoice=null
                    if(!turn.replyHandedOff) eyewear.send("guideActivity","off")
                }
            }
        }
        return turn
    }

    private fun saveGuideUser(turn: GuideVoiceInput, text:String) {
        if (!turn.userSaved && text.isNotBlank() && session?.id==turn.thread) {
            results.append(turn.thread,text,"user",text)
            demoLog("Wearer: $text")
            turn.wearerText=text
            turn.userSaved=true
            workingTranscript=text
            session?.takeIf { it.isPlanDecision && it.card.isBlank() }?.let {
                session=it.copy(card=text)
            }
        }
    }

    /** The current turn was started by the wearer's voice, not a gesture (hands-free). */
    private var heardTurn=false

    private fun submitGuideVoice(turn: GuideVoiceInput) {
        if (guideVoice!==turn || turn.submitted) return
        turn.submitted=true
        val decision=session?.takeIf { handsFree && it.hasDecision && it.ticket.isNotEmpty() }
        val caption=liveCaption
        if (heardTurn && handsFree && caption!=null && caption.healthy && decision==null) {
            // A turn the glasses opened on their own is only sent once it holds words: noise is dropped quietly.
            phase=MicPhase.Transcribing
            scope.launch {
                withTimeoutOrNull(1200) { while (caption.text.isBlank() || caption.hearing) delay(40) }
                if (guideVoice!==turn) return@launch
                if (caption.text.isNotBlank() || !caption.healthy) { commitGuideVoice(turn); return@launch }
                android.util.Log.i("GuideVoice","Hands-free turn dropped: no words in it")
                val prior=voiceReturnSession
                cancelVoice()
                session=prior?.copy(inFlight="") ?: session?.copy(inFlight="")
                renderSession(quiet=true); deadline()
            }
            return
        }
        if (decision!=null && caption!=null) {
            // Hands-free: a short spoken answer resolves the pending decision directly.
            phase=MicPhase.Transcribing
            scope.launch {
                withTimeoutOrNull(1500) { while (!caption.settled) delay(40) }
                val words=caption.text
                if (guideVoice!==turn || session?.ticket!=decision.ticket) return@launch
                val answer=voiceAnswer(decision,words)
                demoLog("Voice answer to “${decision.decisionTitle}”: “$words” → "+when(answer) { true -> "confirm"; false -> "cancel"; null -> "ask the Guide" })
                if (answer==null) { commitGuideVoice(turn); return@launch }
                cancelGuideVoice()
                closeLiveCaption()
                recordingId=""; voiceReturnSession=null; phase=MicPhase.Idle; field=null; fromGlasses=false
                main.removeCallbacks(expiry)
                if (answer) confirm(decision.ticket) else rejectGuideProposal(decision.ticket)
            }
            return
        }
        commitGuideVoice(turn)
    }

    /**
     * Reads a hands-free answer to a pending decision: true to confirm (or retake a photo), false to
     * cancel (or keep the photo), null when the wearer said something else.
     */
    private fun voiceAnswer(decision: GuideSession, words: String): Boolean? {
        val t=words.lowercase().replace(Regex("[^\\p{L}\\p{N}' ]")," ").trim().replace(Regex("\\s+")," ")
        if (t.isEmpty()) return null
        if (decision.pending=="align") {
            if (Regex("\\b(retake|take (it |another |a new )?(photo |picture )?again|another (one|photo)|new (photo|picture)|try again)\\b").containsMatchIn(t) || "重拍" in t) return true
            if (Regex("\\b(use (this|that|the|it)|keep (it|this|that)|(this|that|it)( one)? is fine|fine|good)\\b").containsMatchIn(t) || "用这张" in t) return false
            return null
        }
        return shortVoiceAnswer(words)
    }

    private fun commitGuideVoice(turn: GuideVoiceInput) {
        if (guideVoice!==turn) return
        closeLiveCaption()
        clearHudImage()
        recordingId=""; voiceReturnSession=null; phase=MicPhase.Idle; field=null; fromGlasses=false
        main.removeCallbacks(expiry)
        voiceMessage="Thinking"
        working="Thinking"
        session=session?.copy(inFlight="Thinking")
        renderSession()
        eyewear.send("guideActivity","thinking")
        turn.audio.close()
    }

    private fun renderGuideCaption(turn: GuideVoiceInput, text:String) {
        if (session?.id!=turn.thread || text.isBlank()) return
        val current=session
        if(current?.hasDecision==true)
            showCard(current.decisionTitle,current.planPrompt.ifBlank { current.card },current.ticket,visualOnly=true)
        else {
            syncScan(false)
            val pin=pinnedCard
            if(pin!=null) showCard(pin.label,pin.body,current?.ticket.orEmpty(),checked=pin.icon=="CHECK",visualOnly=true,icon=pin.icon)
            else showCard("Guide",text,current?.ticket.orEmpty(),visualOnly=true)
        }
    }

    private suspend fun playHandsetSpeech(stream:PcmSynthesis,token:Long,bufferMs:Int=40) {
        org.mochiapps.glasses.shared.playSpeechPcm(stream.packets,stream.rate,stream.channels,rate,bufferMs) {
            if(token==utterance && awaitingFirstSpeech) {
                awaitingFirstSpeech=false
                android.util.Log.i("GuideSpeech","Phone PCM playback started")
            }
        }
        if(token==utterance) { awaitingFirstSpeech=false;speaking=false;playbackDone() }
    }

    private fun playGuideVoice(turn: GuideVoiceInput, data: ByteArray) {
        if (guideVoice!==turn || turn.replyHandedOff) return
        val pcm=turn.playback ?: PcmSynthesis().also { stream ->
            speechStartedAt=android.os.SystemClock.elapsedRealtime()
            val token=++utterance
            speaking=true; awaitingFirstSpeech=true
            stream.begin(24000,android.media.AudioFormat.ENCODING_PCM_16BIT,1)
            turn.playback=stream
            clipJob=scope.launch {
                try {
                    if(turn.glassesOutput) check(eyewear.playPcm(token,stream,live=true,speed=rate))
                    else playHandsetSpeech(stream,token)
                } catch (e:CancellationException) { throw e }
                catch (e:Exception) {
                    android.util.Log.w("GuideSpeech","Guide audio output failed",e)
                    if (utterance==token) { speaking=false; awaitingFirstSpeech=false; audioError() }
                }
            }
        }
        pcm.audio(data)
    }

    private fun cancelGuideVoice() {
        val turn=guideVoice ?: return
        guideVoice=null
        eyewear.send("guideActivity","off")
        voiceToolOutput=null
        if (turn.transcript.isNotBlank() && turn.playback!=null && session?.id==turn.thread) {
            runCatching {
                val id=turn.toolOutput?.receipt?.takeIf { it>0 } ?: results.append(turn.thread,"Guide","assistant",turn.transcript)
                results.interrupted(id)
            }
        }
        turn.job?.cancel()
        turn.audio.cancel()
        turn.playback?.packets?.cancel()
    }

    private fun guideVoiceFailed(message:String) {
        cancelVoice()
        stopOutput()
        working=""
        session=session?.copy(card=message,inFlight="")
        voiceMessage=message
        renderSession()
        // The card is silent in a voice conversation: say what went wrong.
        if (usingGlasses) sendDecisionFeedback(message) else playCue(InteractionSound.Kind.CANCELED)
    }

    private suspend fun guideVoiceTool(turn: GuideVoiceInput, current: GuideSession, proposed: GuideDecision): String? {
        demoLog("Tool call ${proposed.tool}: argument=${proposed.argument.take(200)}"+
            (if(proposed.people.isNotEmpty()) " people=${proposed.people.joinToString { it.name+" / "+it.note }} turn=${proposed.bookmarkTurn}" else "")+
            (if(proposed.watchFor.isNotBlank()) " watch_for=${proposed.watchFor}" else ""))
        val result=runGuideVoiceTool(turn,current,proposed)
        demoLog("Tool result ${proposed.tool}: "+(result?.replace('\n',' ')?.take(400) ?: "(handed off)"))
        return result
    }

    private suspend fun runGuideVoiceTool(turn: GuideVoiceInput, current: GuideSession, proposed: GuideDecision): String? {
        val routed=routeVisualTool(proposed,turn.wearerText)
        val request=if(routed.tool=="look" && lookFocus(routed.focus)==GlassAction.Person && requestsPeopleSave(turn.wearerText))
            routed.copy(argument=turn.wearerText) else routed
        if(request.tool=="search_program") return withContext(Dispatchers.Default) { lookupGuideTool(request) }
        if(request.tool=="find_author_sessions") pinnedCard=authorCard(request.argument)
        lookupGuideTool(request)?.let { return it }
        if(request.tool=="add_person_to_meet" && explicitSaveRequest(turn.wearerText)) return savePeopleNow(current,request.people,request.bookmarkTurn)
        val argument = request.argument.trim()
        val action = request.tool
        if (action=="open_guide_page") return openGuideVoicePage(argument)
        if (action=="repeat_last_answer") return results.turns(current.id).lastOrNull { it.role=="assistant" }?.text ?: "No recent answer."
        if (action=="adjust_reading_speed" && argument.lowercase() in setOf("faster","slower")) {
            setRate(rate + if (argument.equals("faster",true)) 0.25f else -0.25f)
            return "Reading speed updated."
        }
        if (action in setOf("bookmark_program_session","unbookmark_program_session")) {
            val item=program.singleOrNull { !it.isPresentation && (it.id==argument || it.title.equals(argument,true)) }
                ?: return "Use an exact published session title or ID from the schedule."
            val saved=prefs.getStringSet("saved",emptySet()).orEmpty()
            val add=action=="bookmark_program_session"
            prefs.edit().putStringSet("saved",if(add) saved+item.id else saved-item.id).apply()
            return if(add) "Bookmarked ${item.title}." else "Removed ${item.title} from the collection."
        }
        when (request.tool) {
            "ask_confirmation" -> {
                if(turn.confirmationPrompt.isNotBlank()) return turn.confirmationPrompt
                if(requestsPeopleSave(turn.wearerText) || requestsPeopleSave("save "+argument))
                    return "Use add_person_to_meet to prepare the actual confirmation card with the person and note. Do not ask for a separate confirmation."
            }
            "stop_guide" -> {
                turn.handoff=::cancelInteraction
                return "The Guide is closing. Reply with a brief acknowledgement."
            }
            "bookmark" -> return saveGuideBookmark(current.id,request,turn.wearerText)
            "start_visual_assistant" -> {
                if (!services.configured("gemini")) return "Not started. Tell the wearer: "+services.missing("gemini")
                // The Visual assistant speaks for itself from here, including asking for a goal when none was given.
                turn.replyHandedOff=true
                turn.playback?.packets?.cancel()
                eyewear.send("guideActivity","off")
                stopOutput()
                android.util.Log.i("GuideVideo","Guide playback stopped for Visual Assistant handoff")
                startMode(VISUAL,request.argument,target=request.watchFor)
                return null
            }
        }
        val output=VoiceToolOutput()
        voiceToolOutput=output
        try {
            runGuideAction(request)
        } finally {
            if (voiceToolOutput===output) voiceToolOutput=null
        }
        if(turn.replyHandedOff) return null
        if (output.text.isNotBlank()) {
            turn.toolOutput=output
            // The streamed speech transcript supplies the visible reply.
        }
        if (session?.pending?.isNotBlank()==true && session?.ticket!=current.ticket)
            turn.confirmationPrompt=output.text
        if(output.receipt>0 && output.action.isNotBlank() && !output.retry)
            return "Reading ID ${output.receipt} (${output.action}).\n${output.text}" +
                if (output.action==GlassAction.Poster.label || output.action==GlassAction.Slide.label || output.action==LOOK_LABEL)
                    "\n(Unless the wearer asked something specific, speak only the title and main contribution in one or two sentences; they can ask for more.)" else ""
        return output.text.ifBlank { "The local action completed." }
    }

    private val titleJobs=mutableMapOf<String,Job>()
    private val titleSlots=kotlinx.coroutines.sync.Semaphore(2)
    init { results.onReply=::refineSessionTitle }

    fun refineSessionTitle(thread:String) {
        // Guided practice keeps its own title; its scripted turns never go to a model.
        if(localDebug || !services.configured("openai") || thread.startsWith("practice-")) return
        titleJobs.remove(thread)?.cancel()
        titleJobs[thread]=scope.launch {
            try {
                delay(900)
                val input=withContext(Dispatchers.IO) { results.titleInput(thread) } ?: return@launch
                val title=titleSlots.withPermit { withTimeoutOrNull(12000) { guide.sessionTitle(input.second) } }
                if(!title.isNullOrBlank()) results.updateSessionTitle(thread,input.first,title)
                refineCollectionTitle(thread,null)
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* Keep the local title while offline. */ }
            finally { if(titleJobs[thread]===coroutineContext[Job]) titleJobs.remove(thread) }
        }
    }

    fun refineCollectionTitle(thread:String,turn:Long?) {
        if (localDebug || !services.configured("openai")) return
        val entry=results.collectionRecord(thread,turn)?.takeIf { it.saved && !it.hasSavedTitle } ?: return
        scope.launch {
            try {
                val source=if(turn==null) results.turns(thread).takeLast(8).joinToString("\n") { it.text.take(280) } else entry.text
                val title=titleSlots.withPermit { withTimeoutOrNull(10000) { guide.collectionTitle(source,entry.note) } }.orEmpty()
                if(title.isNotBlank()) results.titleCollection(entry,title)
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* The local headline remains available. */ }
        }
    }

    private fun saveGuideBookmark(thread:String,request:GuideDecision,wearer:String=""):String {
        val words=wearer.lowercase()
        val requested=when {
            listOf("this poster","that poster","这个海报","这张海报","刚才的海报").any(words::contains) -> GlassAction.Poster
            listOf("this slide","that slide","这张幻灯片","这页投影").any(words::contains) -> GlassAction.Slide
            else -> request.bookmarkKind
        }
        return results.bookmarkRequest("bookmark "+request.argument,thread,request.bookmarkNote,request.bookmarkTurn,requested) { source,id ->
            refineCollectionTitle(source,id)
        } ?: "Choose a result to save."
    }

    fun openOfficialVoiceProgram(): String {
        val event=conference.schedule?.event ?: return "Sync the conference program first."
        val address=android.net.Uri.Builder().scheme("https").authority("programs.sigchi.org")
            .appendPath(event.shortName.lowercase()).appendPath(event.year.toString()).appendPath("program").build()
        val intent=android.content.Intent(android.content.Intent.ACTION_VIEW,address).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { startActivity(intent); "Opened the official program." }
        catch (_: android.content.ActivityNotFoundException) { "No browser is available to open the official program." }
    }

    private fun openGuideVoicePage(name:String): String {
        if (name.equals("official program",true)) {
            if (conference.schedule==null) return "Sync the conference program first."
            if (openPage!=null) return openOfficialVoiceProgram()
            pendingPage="official program"
            return "Open the phone companion to launch the official program."
        }
        val key=when(name.lowercase()) {
            "personal information", "personal context" -> "interests"
            "my plan" -> "my plan"
            "video" -> "Video"
            "device mode", "program", "schedule", "glasses", "saved", "collection", "recent results", "recent activity", "people to meet", "settings",
            "conference guide", "speech", "model services", "interests", "advanced" -> name.lowercase()
            else -> return "That page is not available in MoCHI Glasses."
        }
        val open=openPage
        if (open==null) {
            pendingPage=if(key=="Video") "camera" else key
            return "Open the phone companion to view ${if(key=="Video") "Live video" else name}."
        }
        open(key)
        return "Opened $name in the phone companion."
    }

    private fun recognize() {
        val target=field ?: return
        val bytes=buffer?.toByteArray() ?: return
        android.util.Log.i("GuideVoice","Recognizing origin="+(if(fromGlasses)"glasses" else "phone")+" bytes="+bytes.size)
        buffer=null;phase=MicPhase.Transcribing;voiceMessage="Recognizing speech…"
        playCue(InteractionSound.Kind.RECOGNIZING)
        renderSession()
        main.removeCallbacks(expiry)
        asrJob=scope.launch {
            try {
                val started = android.os.SystemClock.elapsedRealtime()
                val text=offline.transcribe(bytes)
                android.util.Log.i("GuideASR", "Final transcript ready in ${android.os.SystemClock.elapsedRealtime()-started} ms")
                if(text.isBlank()){ fail("No clear speech heard. Try again.");return@launch }
                recordingId="";phase=MicPhase.Idle;fromGlasses=false
                if (session?.inFlight == "Listening") session = session?.copy(inFlight = "")
                voiceMessage="Heard: $text"
                if(target!=VoiceField.Interests) execute(text)
                else dictation=Dictation(target,text,++revision)
            } catch(e: CancellationException){throw e}
            catch(e: Exception){fail("Offline English recognition failed. Try again.")}
        }
    }
    private fun say(text: String, action: String = "", title: String = "", jpeg: ByteArray? = null,
                    retry: Boolean = false, replaces: Long = 0, receipt:Long=0) {
        voiceToolOutput?.let {
            it.receipt=receipt; it.text=text; it.action=action; it.title=title; it.jpeg=jpeg; it.retry=retry; it.replaces=replaces
            return
        }
        if (speaking) stopOutput()
        val s = session
        if (s != null) {
            val heading=title.ifBlank { text.take(70) }
            val id = try { if(receipt>0) receipt else results.append(s.id,heading,"assistant",text,action,jpeg,retry,replaces) }
            catch (e: android.database.sqlite.SQLiteFullException) {
                if (jpeg == null) { storageUnavailable(); return }
                android.widget.Toast.makeText(this,"Storage full. Only the text was saved.",android.widget.Toast.LENGTH_LONG).show()
                try { results.append(s.id,heading,"assistant",text,action,null,retry,replaces) }
                catch (_: android.database.sqlite.SQLiteFullException) { storageUnavailable(); return }
            }
            val pending = if (s.pending=="align") s else if (retry) s.question("retake",action,id).copy(planPrompt=text) else s.copy(failedTurn=0)
            session = pending.copy(card=if(pending.hasDecision && pending.planPrompt.isNotBlank()) pending.card else text,inFlight="")
            hearingTurn = id
            captureLabel = action
        }
        voiceMessage=text
        // Set the answer before starting playback, so the same card is used throughout.
        working=""
        renderSession(forSpeech = true)
        if (!speak(text,rate)) {
            if (s == null) hudPhaseMessage(text) else playbackDone(false)
        }
    }
    private fun storageUnavailable() {
        working=""
        val text="Phone storage is full. Free space to save this interaction."
        session = session?.clearQuestion()?.copy(card=text,inFlight="")
        voiceMessage=text; renderSession()
        if (!speak(text,rate)) playbackDone()
    }
    private fun launchWork(label: String, transcript: String = "", block: suspend () -> Unit) {
        cancelWork()
        val gen = generation
        working=label; workingTranscript=transcript; session=session?.copy(inFlight=label); renderSession()
        actionJob = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == gen) say(e.message ?: "Action failed. Try again.") }
            finally {
                if (generation == gen && mode.isEmpty()) { working=""; workingTranscript=""; session=session?.copy(inFlight=""); if (!speaking) renderSession() }
            }
        }
    }
    private val realtimeGuideAvailable get() = !localDebug && services.configured("openai")

    private fun submitPhonePrompt(prompt: String, firstTool: String? = null, visualHandoff:Boolean=false, lookRequest:String?=null): Boolean {
        if (phase!=MicPhase.Idle || scanJob?.isActive==true || eyewear.video || phonePreview ||
            (working.isNotEmpty() && !speaking)) {
            busyHint()
            return false
        }
        promote()
        val current=session ?: return false
        cancelWork()
        stopOutput()
        acknowledgeWork()
        working="Thinking"
        workingTranscript=prompt
        session=current.copy(inFlight=working)
        clearHudImage()
        val turn=startGuideVoice(current,prompt=prompt,firstTool=firstTool,visualHandoff=visualHandoff,lookRequest=lookRequest)
        renderSession()
        turn.job?.start()
        return true
    }

    /** One photo for the Guide; null lets the reading decide what the photo shows. */
    fun singleCapture(action: GlassAction?): Boolean {
        val label=captureLabel(action)
        if (wizard.practicing) { wizard.ui("action:$label"); return true }
        if (!canTakePhoto) return false
        checkWindow()
        if (realtimeGuideAvailable && (session==null || session?.owner=="Guide") && canTakePhoto)
            return submitPhonePrompt(action?.displayName ?: if(services.primaryLanguage==ReplyLanguage.Mandarin) "看看我面前是什么" else "Take a look",
                "look",lookRequest=captureTool(action))
        if (phonePreview || working.isNotEmpty() || speaking || scanJob?.isActive==true || phase!=MicPhase.Idle || session?.owner?.let { it != "Guide" } == true || eyewear.video) {
            busyHint(); return false
        }
        acknowledgeWork()
        val old=session
        val retryRow = if (old?.pending=="retake" && old.argument==label) old.failedTurn else 0
        if (old == null || (old.oneShot && retryRow==0L)) session = GuideSession(oneShot=true)
        else session=old.clearQuestion().copy(until=0)
        followUpJob?.cancel()
        launchWork(label) { read(action,label,retryRow,withHistory=false) }
        return true
    }
    private fun alignmentFile(ticket:String):File? = runCatching {
        File(cacheDir,"guide-alignment-"+UUID.fromString(ticket)+".jpg")
    }.getOrNull()

    private suspend fun read(action: GlassAction?, task: String, replaces: Long = 0, withHistory: Boolean = true, original: ByteArray? = null, useCurrentPhoto:Boolean=false) {
        val s = session ?: return
        val label = captureLabel(action)
        if(original==null && !canTakePhoto) { say(if(phoneOnly) "Enable the phone camera in Device mode." else "Connect glasses to take a photo.");return }
        if (!localDebug && !services.configured("openai")) {
            say(services.missing("openai")); return
        }
        if (working!="Retaking photo" && (working != label || s.inFlight != label || s.failedTurn != replaces)) {
            working=label; session=s.copy(inFlight=label,failedTurn=replaces); renderSession()
        }
        try {
            if(phoneOnly) clearHudImage()
            val frame = original ?: (if(phoneOnly) requireHandset().photo() else eyewear.photo(action)).let { DemoReplay.still() ?: it }
            interpretCapture(s,frame,action,task,replaces,withHistory,original!=null,useCurrentPhoto)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            say((e.message ?: "Could not complete the reading."),label,label,retry=true,replaces=replaces)
        }
    }
    internal suspend fun interpretCapture(s:GuideSession, frame:ByteArray, requested:GlassAction?, task:String,
                                          replaces:Long, withHistory:Boolean, savedFrame:Boolean, useCurrentPhoto:Boolean) {
        showHudImage(s.id,frame)
        val r = when {
            localDebug -> practiceReading(requested ?: GlassAction.Poster,services.primaryLanguage,
                retake=!savedFrame && (requested==GlassAction.Poster || requested==GlassAction.Slide || requested==null) && darkPracticeFrame(frame))
            else -> guide.describe(frame,requested,task,if (withHistory) personal() else "",
                if (withHistory) results.turns(s.id) else emptyList(),useAsIs=savedFrame,handheld=phoneOnly)
        }
        // A look reports what it saw; the reading is then filed like any capture of that kind.
        val action=requested ?: GlassAction.entries.firstOrNull { it.name==r.optString("kind") } ?: GlassAction.Poster
        currentCoroutineContext().ensureActive()
        if(session?.id!=s.id) return
        if(!savedFrame && r.optBoolean("retry")) {
            val direction=r.getString("text")
            val args=JSONObject().put("action",action.label).put("task",task).toString()
            val current=session ?: return
            val decision=current.question("align",args)
            val file=requireNotNull(alignmentFile(decision.ticket))
            try {
                file.writeBytes(frame)
                val row=results.append(s.id,action.label,"assistant",direction,action.label,retry=true,replaces=replaces)
                session=decision.copy(card=planBaseCard(current),planPrompt=direction,failedTurn=row,inFlight="")
                // The card now owns this turn. Speak the short instruction directly and end the tool turn.
                guideVoice?.let { turn ->
                    turn.replyHandedOff=true
                    turn.playback?.packets?.cancel()
                    turn.toolOutput=VoiceToolOutput().also { it.receipt=row;it.text=direction }
                }
                stopOutput(notifyGlasses=false)
                eyewear.send("stopReplyAudio")
                eyewear.send("guideActivity","off")
                working="";workingTranscript=""
                voiceMessage=direction
                renderSession(quiet=true)
                if(!speak(direction,rate)) playbackDone(false)
            } finally { if(session?.ticket!=decision.ticket) file.delete() }
            return
        }
        val retry = !savedFrame && r.optBoolean("retry")
        val keep = !retry && (!savedFrame || useCurrentPhoto) && !prefs.getBoolean("text_only",false)
        val credits = if(action==GlassAction.Poster && !r.optBoolean("retry")) r.optString("credits").trim().take(300) else ""
        val text = (if(savedFrame && localDebug && r.optBoolean("retry")) "No text is legible in this photo." else r.getString("text")) +
            (if(credits.isNotBlank()) "\nCredits: $credits" else "")
        val title=r.optString("title",action.displayName)
        val image=frame.takeIf { keep }
        // A later tool in this same turn can now reference the actual reading, even if speech is interrupted.
        val receipt=if(voiceToolOutput!=null && !retry) results.append(s.id,title,"assistant",text,action.label,image,replaces=replaces) else 0L
        if(receipt>0 && action==GlassAction.Person && requestsPeopleSave(task)) {
            val people=runCatching { MeetPerson.fromTool(r) }.getOrDefault(emptyList())
                .filter { it.name.isNotBlank() && text.contains(it.name,ignoreCase=true) }
            if(people.size==1) {
                proposePeople(people,receipt)
                return
            }
        }
        say(text,action.label,title,image,retry,replaces,receipt)
    }

    private fun personal() = prefs.getString("interests","").orEmpty()

    private fun rememberInterest(operation:String,value:String,previous:String=""):String {
        val current=personal()
        val updated=editProfile(current,operation,value,previous)
            ?: return "That preference could not be changed. Read the current profile and quote one unique passage for revisions."
        if(updated!=current) prefs.edit().putString("interests",updated).apply()
        return if(updated==current) "The profile already contains that passage." else "Personal context updated."
    }
    private var liveVisual: GeminiLive? = null

    fun chooseManualVisualVoice(value:Boolean) {
        manualVisualPreference=value
        prefs.edit().putBoolean("visual_two_finger_voice",value).apply()
    }
    private var livePcm: PcmSynthesis? = null

    private var phoneLiveMic:Job?=null
    private val finishLiveMic=AtomicBoolean()
    private var endLiveCue=false

    private fun liveTurn(started:Boolean) {
        val live=liveVisual ?: return
        if(!nativeVisualRunning || !manualVisualRunning) return
        manualVisualRecording=started
        listeningForLiveReply=true
        if(started) {
            stopOutput(notifyGlasses=false)
            if(phoneOnly) phoneCard=PhoneCard("Listening")
            else eyewear.inputCard("Listening","Tap with two fingers to send. Swipe back with two fingers to cancel.")
        } else nativeCard("Thinking")
        live.speechActivity(started)
    }

    private fun toggleHandsetLiveTurn() {
        val live=liveVisual ?: return
        if(!visualCameraReady || !manualVisualRunning) return
        if(manualVisualRecording) {
            if(finishLiveMic.compareAndSet(false,true)) {
                endLiveCue=true
                playCue(InteractionSound.Kind.VOICE_END)
            }
        } else if(phoneLiveMic?.isActive!=true) startHandsetLiveMic(live,manual=true)
    }

    private fun startHandsetLiveMic(live:GeminiLive,manual:Boolean) {
        finishLiveMic.set(false);endLiveCue=false
        if(manual) liveTurn(true)
        phoneLiveMic=scope.launch {
            try {
                VoiceCapture.record(this@PhoneRuntime,false,finishLiveMic,ready={},
                    signal={ opening -> withContext(Dispatchers.Main.immediate) {
                        if(manual && (opening || !endLiveCue)) playCue(if(opening) InteractionSound.Kind.VOICE_START else InteractionSound.Kind.VOICE_END)
                    } },continuous=true,onCaptured={
                        withContext(Dispatchers.Main.immediate) {
                            if(manual && liveVisual===live && manualVisualRecording) liveTurn(false)
                        }
                    }) { bytes -> withContext(Dispatchers.Main.immediate) {
                        if(liveVisual===live) live.sendAudio(bytes)
                    } }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                if(liveVisual===live) {
                    val task=session?.task.orEmpty()
                    stopMode();stopOutput()
                    session=session?.question("resume","Visual assistant")?.copy(task=task)
                    say("The phone microphone stopped. Check microphone access in Device mode.")
                }
            }
        }
    }

    private fun cancelHandsetLiveTurn() {
        liveVisual?.cancelSpeechActivity()
        phoneLiveMic?.cancel()
        manualVisualRecording=false;listeningForLiveReply=false
        nativeCard(session?.card?.ifBlank { visualMicHint(true) } ?: visualMicHint(true))
        sendDecisionFeedback("Voice input canceled. Back to session.")
    }

    private fun nativeCard(text: String) {
        val label=VISUAL
        if(phoneOnly) { phoneCard=PhoneCard(label,text);return }
        lastEyeCard=PhoneCard(label,text)
        eyewear.liveCard(text,if(manualVisualRunning) "manual" else "auto",label)
    }

    private fun beginNativeSpeech(pcm: ByteArray) {
        val stream=livePcm ?: run {
            if(visualPlaybackJobs.any { it.isActive }) {
                stopOutput(notifyGlasses=false)
                if(!phoneOnly) eyewear.send("stopReplyAudio")
            }
            speechStartedAt=android.os.SystemClock.elapsedRealtime()
            val token=++utterance
            listeningForLiveReply=false
            speaking=true
            awaitingFirstSpeech=true
            nativeCard("Responding")
            PcmSynthesis().also { output ->
                output.begin(24000,android.media.AudioFormat.ENCODING_PCM_16BIT,1)
                livePcm=output
                val previous=clipJob
                val next=scope.launch(start=CoroutineStart.LAZY) {
                    previous?.join()
                    val receipt=CompletableDeferred<Boolean>()
                    visualPlaybackReceipt=token to receipt
                    try {
                        if(phoneOnly) playHandsetSpeech(output,token,bufferMs=100) else {
                            check(eyewear.playPcm(token,output,live=true,speed=rate))
                            check(withTimeoutOrNull(30000) { receipt.await() }==true)
                        }
                    } catch(e:CancellationException) { throw e }
                    catch(_:Exception) {
                        if(token==utterance && !receipt.isCompleted) { stopOutput(); audioError() }
                    } finally {
                        if (visualPlaybackReceipt?.second===receipt) visualPlaybackReceipt=null
                        output.packets.cancel()
                    }
                }
                visualPlaybackJobs.add(next)
                next.invokeOnCompletion { visualPlaybackJobs.remove(next) }
                clipJob=next
                next.start()
            }
        }
        stream.audio(pcm)
    }

    private var visualCameraReady by mutableStateOf(false)
    private var listeningForLiveReply by mutableStateOf(false)
    private var liveSpeechAcknowledged=false
    private fun liveHeard(text: String) {
        val current=session ?: return
        results.append(current.id,"Visual assistant","user",text)
        val stop=text.trim().lowercase().trimEnd('.','!','?')
        if(stop in setOf("stop visual assistant","stop listening","结束视觉助手","停止视觉助手")) cancelInteraction()
    }

    private fun liveAnswer(text: String) {
        val current=session ?: return
        working=""
        val stream=livePcm
        val expected=listeningForLiveReply
        listeningForLiveReply=false
        livePcm=null
        if(text.isNotBlank()) {
            val id=results.append(current.id,"Visual assistant","assistant",text,"Visual assistant")
            session=current.copy(card=text,inFlight="")
            if(stream!=null) hearingTurn=id
            nativeCard(text)
        }
        stream?.packets?.close()
        if (stream==null && text.isBlank() && expected) nativeCard(visualMicHint(manualVisualRunning))
    }

    /**
     * The end of this conversation, so a live session that starts or resumes keeps what the wearer
     * already asked for, such as a narrower goal or "only tell me when …".
     */
    private fun recentConversation(thread:String):String {
        val turns=runCatching { results.turns(thread) }.getOrDefault(emptyList())
            .filter { (it.role=="user" || it.role=="assistant") && !it.retry && it.text.isNotBlank() }.takeLast(10)
        if(turns.isEmpty()) return ""
        return " Recent conversation, oldest first. Where the wearer's later requests narrow or change the goal, follow them:\n"+
            turns.joinToString("\n") { (if(it.role=="user") "Wearer: " else "Assistant: ")+it.text.replace(Regex("\\s+")," ").take(300) }
    }
    private fun visualMicHint(manual:Boolean) = if(encounterTarget.isNotBlank()) "Watching for ${encounterTarget}’s badge…"
        else if(manual) "Observing · Mic off" else "Observing · Mic on"
    /** The name on a badge the Visual assistant is watching for, if the wearer named one. */
    private var encounterTarget=""
    @Volatile private var targetFrame:ByteArray?=null

    private var pauseLiveCamera: (() -> Unit)? = null

    private var announcedCamera:Boolean?=null
    /**
     * Asks the Visual assistant to open in its own voice: with what it is watching for, or with a
     * question for a goal when the wearer gave none.
     */
    private fun readyPrompt(task:String,manual:Boolean):String {
        val how=if(manual) " Mention once that they tap with two fingers to talk to you." else if(handsFree) " Mention once that they can say stop to go back to the Guide." else ""
        return when {
            encounterTarget.isNotBlank() -> "Your camera is ready. In one short sentence, tell the wearer you are watching for ${encounterTarget}'s badge.$how"
            task.isBlank() -> "Your camera is ready, and the wearer has not said what to help with. In one short sentence, ask what they would like you to watch for or help with. When they answer, call set_goal with their goal before you reply.$how"
            else -> "Your camera is ready. In one short sentence, tell the wearer what you will watch for.$how"
        }
    }
    /** The live model's instruction: the goal, the device, the wearer's background and the conversation so far. */
    private fun visualInstruction(task:String,person:String,device:String,thread:String):String =
        (if(task.isBlank()) "The wearer has not said what to help with yet. " else "The wearer's current goal: $task. ")+
        (if(person.isBlank()) "" else "A badge detector is watching for $person. ")+
        device+" Use the live view and previous turns as context. "+
        personal().trim().take(1500).let { if(it.isBlank()) "" else "The wearer's background and interests, for judging what matters to them: $it " }+
        recentConversation(thread)

    /** Speaks a short status line in a live camera session, where the HUD cards are silent. */
    private fun liveNotice(text:String) {
        if(!usingGlasses && !phoneOnly) return
        val run=liveVisual
        android.util.Log.i("GuideVoice","Live notice: $text")
        scope.launch {
            val pcm=if(nativeVisualRunning && services.configured("openai")) runCatching { guideVoiceClip(services,text) }.getOrNull() else null
            if(liveVisual!==run) return@launch
            if(pcm!=null && nativeVisualRunning) {
                if(speaking) snapshotFlow { speaking }.first { !it }
                if(liveVisual!==run) return@launch
                beginNativeSpeech(pcm)
                livePcm?.packets?.close(); livePcm=null
            } else if(usingGlasses) sendDecisionFeedback(text)
        }
    }

    private fun stopMode(){announcedCamera=null;encounterTarget="";targetFrame=null;eyewear.sendJson(JSONObject().put("type","arClear"));phoneLiveMic?.cancel();phoneLiveMic=null;scanJob?.cancel(); scanJob=null; liveVisual=null; pauseLiveCamera=null; nativeVisualRunning=false; manualVisualRunning=false; manualVisualRecording=false; listeningForLiveReply=false; liveSpeechAcknowledged=false; mode=""}
    val visualEntry get() = mode
    fun toggleMode(name: String) {
        if (wizard.practicing) { wizard.ui("mode:"+name); return }
        if (visualEntry==name || session?.owner==name && session?.task.isNullOrBlank()) { cancelInteraction(); return }
        if (phonePreview || working.isNotEmpty() || speaking || phase != MicPhase.Idle || eyewear.video) { busyHint(); return }
        promote()
        startMode(name,"")
    }
    /** Starts the Visual assistant with a goal, such as one of the suggestions on the phone. */
    fun startVisual(goal:String) {
        if (wizard.practicing) { wizard.ui("mode:$VISUAL"); return }
        // While it runs, a suggestion changes the goal of the same session.
        val live=liveVisual
        if (visualEntry==VISUAL && live!=null) { live.ask("The wearer tapped a suggestion on the phone. New goal: $goal"); return }
        if (phonePreview || working.isNotEmpty() || speaking || phase != MicPhase.Idle || eyewear.video) { busyHint(); return }
        promote()
        startMode(VISUAL,goal)
    }
    private fun startMode(name: String, requestedTask: String, target:String="") {
        // Poster discovery and People encounters were modes of their own; now they are goals.
        val earlier=when(name) { "People encounters" -> PEOPLE_GOAL; "Poster discovery" -> POSTER_GOAL; else -> null }
        if(earlier!=null) { startMode(VISUAL,requestedTask.ifBlank { earlier },target); return }
        if(name!=VISUAL) { say("This observation mode is unavailable.");return }
        val task=visualGoal(requestedTask)
        if (!cameraReady) {
            say(if(phoneOnly) "Enable the phone camera in Device mode." else "Connect your glasses to use the camera."); return
        }
        val manualPreferred=manualVisualPreference && !handsFree
        val nativeVoice=!localDebug && (phoneOnly || usingGlasses && eyewear.liveVisualVoice)
        val manualVoice=nativeVoice && manualPreferred
        if (!localDebug && !services.configured("gemini")) {
            say(services.missing("gemini")); return
        }
        stopMode()
        encounterTarget=target.trim().take(80)
        val s=session ?: return
        eyewear.send("guideTap","off")
        acknowledgeWork()
        mode=name; working=""
        if(nativeVoice) { if(phoneOnly) nativeCard("Opening camera…") else eyewear.liveCard("Opening camera…","opening") }
        session=s.copy(inFlight=name)
        val deviceContext=if(phoneOnly) "The camera is handheld. Ask the user to point the phone when the view needs adjusting." else "The camera is on the wearer’s glasses."
        val instruction = visualInstruction(task,encounterTarget,deviceContext,s.id)
        fun accepted() {
            session=s.clearQuestion().copy(owner=name,oneShot=false,until=0,inFlight="",task=task,card=visualMicHint(manualVoice))
            if (nativeVoice) nativeCard("Checking camera exposure…")
        }
        scanJob=scope.launch {
            var stream=""
            var guideRequest:String?=null
            var inspectionTool:String?=null
            var inspectionFocus:String?=null
            var greeted=false
            var returnToGuide=false
            var endedWith=""
            var chosenPeople:List<MeetPerson> = emptyList()
            var personSource=0L
            suspend fun drained() { snapshotFlow { speaking }.first { !it }; currentCoroutineContext().ensureActive() }
            suspend fun beginWatch() {
                if (stream.isEmpty()) stream=openCamera(name,nativeVoice,manualVoice)
                accepted(); drained()
                if(phoneOnly && nativeVoice && !manualVoice) liveVisual?.let { startHandsetLiveMic(it,manual=false) }
            }
            try {
                if (!localDebug) {
                    val live = GeminiLive(services)
                    liveVisual = live
                    visualCameraReady=false
                    nativeVisualRunning=nativeVoice
                    manualVisualRunning=manualVoice
                    pauseLiveCamera = { releaseCamera(stream); stream = "" }
                    fun watchFor(person:String) = if(person.isBlank()) null else launch { watchTarget(s,person) {
                        DemoReplay.live() ?: stream.takeIf { it.isNotEmpty() && !it.startsWith("phone-") }?.let { eyewear.latestObservation(it)?.jpeg } ?: targetFrame
                    } }
                    var watcher=watchFor(encounterTarget)
                    try {
                        live.run(instruction,
                            frame={
                                try {
                                    if (stream.isEmpty()) stream = openCamera(name,nativeVoice,manualVoice)
                                    if (phase == MicPhase.Idle) frame(stream)?.jpeg?.also { targetFrame=it } else null
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) {
                                    if (phase == MicPhase.Idle) throw e
                                    null
                                }
                            },
                            prepareCamera=suspend { stream=openCamera(name,nativeVoice,manualVoice) },
                            ready=::beginWatch, canRespond={ !speaking && phase==MicPhase.Idle },
                            answer={ reply ->
                                if(nativeVoice) { if(liveVisual===live) liveAnswer(reply) }
                                else { say(reply.ifBlank { "I couldn’t answer that. Please try again." },name,name); drained() }
                            },
                            nativeAudio=nativeVoice, manualVoice=manualVoice,
                            visualTool={ tool,args,heard,evidence ->
                                val focus=args.optString("context").trim().take(1200)
                                val request=args.optString("request").trim().take(4000)
                                demoLog("Visual tool $tool: ${request.take(120)} (heard: ${heard.take(120)})")
                                when {
                                    session?.id!=s.id || liveVisual!==live -> VisualToolResult("Session closed.")
                                    tool=="add_person_to_meet" -> {
                                        val selected=MeetPerson.fromTool(args)
                                        if (selected.isEmpty() || selected.any { it.name.isBlank() }) VisualToolResult("Ask which person to save.")
                                        else if (evidence==null) VisualToolResult("No frame is available for that reference. Ask which view the wearer means.")
                                        else {
                                            if(heard.isNotBlank()) results.append(s.id,"Visual assistant","user",heard)
                                            personSource=results.append(s.id,"People in view","assistant",
                                                focus.ifBlank { selected.joinToString { it.name } },"Visual assistant",
                                                evidence.takeUnless { prefs.getBoolean("text_only",false) })
                                            chosenPeople=selected
                                            VisualToolResult("Returning to Guide for confirmation.",handoff=true)
                                        }
                                    }
                                    tool=="set_goal" -> {
                                        // A new goal or person keeps the same session: no new mode, camera or voice.
                                        val goal=visualGoal(args.optString("goal")).trim().take(600)
                                        val person=args.optString("watch_for").trim().take(80)
                                        if(goal.isBlank() && person.isBlank()) VisualToolResult("Ask what the wearer wants you to watch for.")
                                        else {
                                            val updated=goal.ifBlank { session?.task.orEmpty() }
                                            session=session?.takeIf { it.id==s.id }?.copy(task=updated)
                                            if(person!=encounterTarget) {
                                                watcher?.cancel()
                                                if(person.isBlank()) eyewear.sendJson(JSONObject().put("type","arClear"))
                                                encounterTarget=person
                                                watcher=watchFor(person)
                                            }
                                            results.append(s.id,VISUAL,"event","Goal: "+updated+(if(person.isBlank()) "" else " (watching for $person)"))
                                            demoLog("Visual goal set: $updated"+(if(person.isBlank()) "" else ", watching for $person"))
                                            if(nativeVoice && !speaking) nativeCard(visualMicHint(manualVoice))
                                            VisualToolResult("Goal set. From now on, follow this goal: $updated."+
                                                (if(person.isBlank()) "" else " A badge detector now watches for $person and reports when their badge is in view; do not announce or guess $person yourself."))
                                        }
                                    }
                                    tool in LIVE_PROGRAM_TOOLS -> {
                                        val query=args.optString("argument").trim().take(400)
                                        val found=withContext(Dispatchers.Default) { lookupGuideTool(GuideDecision("",tool,query)) }
                                        demoLog("Visual lookup $tool: ${query.take(80)} -> ${found?.replace('\n',' ')?.take(160)}")
                                        VisualToolResult(found ?: "No result.")
                                    }
                                    request.isEmpty() -> VisualToolResult("Ask what the wearer wants.")
                                    tool=="save_visual_note" -> {
                                        val record=results.append(s.id,"Visual observation","assistant",focus.ifBlank { request },"Visual assistant",
                                            evidence.takeUnless { prefs.getBoolean("text_only",false) })
                                        val saved=results.saveCollection(s.id,record,request)
                                        if(saved) refineCollectionTitle(s.id,record)
                                        VisualToolResult(if(saved) "Note saved to Collection." else "Could not save the note.")
                                    }
                                    tool=="inspect_current_view" && realtimeGuideAvailable -> {
                                        val selected=when(args.optString("kind")) {
                                            "poster","slide","scene" -> args.optString("kind")
                                            "badge" -> "people"
                                            else -> null
                                        }
                                        if(selected==null) VisualToolResult("Choose poster, slide, badge or scene.")
                                        else {
                                            inspectionTool="look"
                                            inspectionFocus=selected
                                            guideRequest=request
                                            VisualToolResult("Guide will take a fresh photo.",handoff=true)
                                        }
                                    }
                                    tool=="return_to_guide" -> {
                                        returnToGuide=true
                                        endedWith=heard.ifBlank { request }
                                        VisualToolResult("Returning to the same Guide conversation.",handoff=true)
                                    }
                                    tool=="ask_conference_guide" && realtimeGuideAvailable -> {
                                        if(focus.isNotEmpty()) results.append(s.id,"Visual assistant","event","Visual context: "+focus)
                                        guideRequest=heard.ifBlank { request }
                                        VisualToolResult("Transferring to Conference Guide.",handoff=true)
                                    }
                                    else -> VisualToolResult("Conference Guide is unavailable. Check its connection and model settings.")
                                }
                            },
                            cameraStatus={ usable ->
                                if(nativeVoice && liveVisual===live) {
                                    if(usable!=announcedCamera) {
                                        // Cards are silent in a live session: say when the assistant is ready, or why it is not.
                                        announcedCamera=usable
                                        if(!usable) liveNotice("The camera view is too dark. Turn toward the light.")
                                        else if(!greeted) {
                                            // The assistant opens in its own voice: its goal, or a question for one.
                                            greeted=true
                                            live.ask(readyPrompt(session?.task.orEmpty(),manualVoice),fromWearer=false)
                                        } else liveNotice("The camera view is clear now.")
                                    }
                                    visualCameraReady=usable
                                    if(!speaking && !manualVisualRecording && !listeningForLiveReply) {
                                        nativeCard(if(usable) visualMicHint(manualVoice) else "Camera view is too dark to check yet.")
                                        if(usable) playCue(InteractionSound.Kind.ACCEPTED)
                                    }
                                }
                            },
                            audio={pcm -> if(liveVisual===live) beginNativeSpeech(pcm)},
                            interrupted={
                                if(liveVisual===live) {
                                    // The provider can cut off a visual reply while the microphone is still off.
                                    stopOutput(notifyGlasses=false)
                                    if(!phoneOnly) eyewear.send("stopReplyAudio")
                                }
                            },
                            voiceStarted={
                                if(liveVisual===live && !liveSpeechAcknowledged) {
                                    stopOutput(notifyGlasses=false)
                                    liveSpeechAcknowledged=true
                                    listeningForLiveReply=true
                                    if(phoneOnly) { nativeCard("Listening");playCue(InteractionSound.Kind.VOICE_START) }
                                    else eyewear.send("liveListening")
                                }
                            },
                            voiceEnded={
                                if(liveVisual===live && liveSpeechAcknowledged) {
                                    liveSpeechAcknowledged=false
                                    nativeCard("Thinking")
                                }
                            },
                            userSpeech={ text -> if(liveVisual===live) liveHeard(text) })
                    } finally {
                        watcher?.cancel()
                        if (liveVisual === live) {
                            phoneLiveMic?.cancel();phoneLiveMic=null
                            if (nativeVoice) stopOutput()
                            liveVisual = null
                            pauseLiveCamera = null
                            nativeVisualRunning=false
                            manualVisualRunning=false
                            manualVisualRecording=false
                            listeningForLiveReply=false
                            liveSpeechAcknowledged=false
                        }
                    }
                } else {
                    beginWatch()
                    val sample=practiceReading(GlassAction.Scene,services.primaryLanguage)
                    say(sample.getString("text"),name,name)
                    awaitCancellation()

                }
            } catch(e: Exception) {
                if(e is CancellationException && e !is TimeoutCancellationException) throw e
                drained()
                mode=""
                val reason=if(e is TimeoutCancellationException) "Connection timed out." else e.message ?: "Connection failed."
                if(session?.owner==name) {
                    session=session?.question("resume",name)
                    say("$name paused. $reason")
                } else say("$name could not start. $reason")
            } finally { releaseCamera(stream) }
            if((returnToGuide || guideRequest!=null || chosenPeople.isNotEmpty()) && session?.id==s.id && isActive) {
                scanJob=null;mode="";working=""
                session=session?.clearQuestion()?.copy(owner="Guide",task="",inFlight="")
                // A note, not a wearer turn, and last: a stored "stop" with no reply reads to the Guide
                // as a request still waiting, and it closed itself on the wearer's next question.
                if(returnToGuide) results.append(s.id,VISUAL,"event",visualEndedNote(endedWith))
                val request=guideRequest
                if(chosenPeople.isNotEmpty()) proposePeople(chosenPeople,personSource)
                else if(request!=null) submitPhonePrompt(request,firstTool=inspectionTool,visualHandoff=inspectionTool==null,lookRequest=inspectionFocus)
                else acknowledgeResume(s.id)
            }
        }
    }
    /**
     * Watching for a named person's badge. Detection (badges, people, distance) takes about two seconds
     * a frame, so up to three run at once, started about every 0.7 s. Between them, each newest camera frame
     * moves the boxes by frame-to-frame tracking, and a late detection is carried forward through the frames
     * seen since. A person whose badge is briefly unreadable keeps the target while their box overlaps it.
     */
    private suspend fun watchTarget(s:GuideSession,name:String,latest:()->ByteArray?) = withContext(Dispatchers.Default) {
        val watch=TargetWatch(services)
        class Seen(val seq:Int,val luma:Luma)
        val history=ArrayDeque<Seen>()
        val targetAt=HashMap<Int,CamBox>()
        val detections=Channel<Pair<Int,List<SeenPerson>?>>(Channel.UNLIMITED)
        fun clock()=android.os.SystemClock.elapsedRealtime()
        var seq=0; var lastHash=0; var inFlight=0; var lastLaunch=0L; var failures=0; var applied=-1
        var target:SeenPerson?=null; var others=emptyList<SeenPerson>()
        var lastHit=0L; var announced=false; var aspect=16.0/9; var lastSent=0L; var shown=false
        var rateFrom=clock(); var rateFrames=0
        fun carry(p:SeenPerson,frames:List<Seen>):SeenPerson {
            var c=p
            for(k in 1 until frames.size) { val (dx,dy)=BoxTracker.motion(frames[k-1].luma,frames[k].luma,c.box); c=c.shifted(dx,dy) }
            return c
        }
        eyewear.fastSampling=true
        try {
            while(isActive && session?.id==s.id && encounterTarget==name) {
                val jpeg=latest()
                val hash=jpeg?.contentHashCode() ?: 0
                if(jpeg!=null && hash!=lastHash) {
                    lastHash=hash
                    val luma=Luma.of(jpeg)
                    if(luma!=null) {
                        aspect=luma.h.toDouble()/luma.w
                        history.lastOrNull()?.let { prev ->
                            target=target?.let { carry(it,listOf(prev,Seen(0,luma))) }
                            others=others.map { carry(it,listOf(prev,Seen(0,luma))) }
                        }
                        seq++; rateFrames++
                        if(clock()-rateFrom>=5000) {
                            demoLog("Tracking ${"%.1f".format(rateFrames*1000.0/(clock()-rateFrom))} frames/s")
                            rateFrom=clock(); rateFrames=0
                        }
                        history.addLast(Seen(seq,luma)); while(history.size>40) history.removeFirst()
                        target?.let { targetAt[seq]=it.box }; targetAt.keys.removeAll { it<seq-40 }
                        if(inFlight<3 && clock()-lastLaunch>=700) {
                            lastLaunch=clock(); inFlight++
                            val id=seq; val started=clock()
                            launch {
                                val people=try { watch.detect(jpeg,name) }
                                    catch(e:CancellationException) { throw e }
                                    catch(e:Exception) { android.util.Log.w("MoCHI-Demo","Badge detection failed: ${e.message}"); null }
                                if(people!=null) demoLog("Detection frame $id ${clock()-started} ms: "+
                                    people.joinToString { "[${"%.2f,%.2f,%.2f,%.2f".format(it.box.l,it.box.t,it.box.r,it.box.b)} badge='${it.badgeText.replace('\n',' ')}' d=${it.distance}]" })
                                detections.send(id to people)
                            }
                        }
                    }
                }
                while(true) {
                    val (id,people)=detections.tryReceive().getOrNull() ?: break
                    inFlight--
                    if(people==null) { if(++failures>=5) { android.util.Log.w("MoCHI-Demo","Badge detection stopped"); return@withContext };continue }
                    failures=0
                    if(id<=applied) continue
                    applied=id
                    val named=people.filter { TargetWatch.matches(it.badgeText,name) }.maxByOrNull { it.box.h }
                    // Overlap keeps the box on the same person between legible badge reads, but only a badge read extends how long the target lasts.
                    val kept=named ?: targetAt[id]?.let { was -> people.maxByOrNull { it.box.iou(was) }?.takeIf { it.box.iou(was)>0.3f } }
                    val since=history.filter { it.seq>=id }
                    val now=clock()
                    val lost=now-lastHit>15000
                    if(kept!=null && (named!=null || target!=null)) target=carry(kept,since)
                    others=people.filter { it!==kept }.map { carry(it,since) }
                    if(named!=null) lastHit=now
                    val fix=target?.let { TargetWatch.locate(it,aspect) }
                    if(kept!=null) demoLog("Target frame $id -> now (${since.size} frames): ${if(named!=null) "badge" else "overlap"} -> $name: ${fix?.detail}")
                    if(named!=null && fix!=null && (!announced || lost)) {
                        announced=true
                        val photo=jpeg
                        if(photo!=null) launch(Dispatchers.Main) { announceTarget(s,name,fix,photo) }
                    }
                }
                if(target!=null && clock()-lastHit>4000) target=null
                if(usingGlasses && clock()-lastSent>=150 && (target!=null || others.isNotEmpty() || shown)) {
                    lastSent=clock(); shown=target!=null || others.isNotEmpty()
                    val fix=target?.let { TargetWatch.locate(it,aspect) }
                    val track=JSONObject().put("type","arTrack").put("aspect",aspect)
                        .put("people",org.json.JSONArray(others.map { it.box.json() }))
                        .put("badges",org.json.JSONArray(others.mapNotNull { it.badge?.json() }))
                    if(fix!=null) track.put("target",JSONObject().put("box",fix.person.box.json()).put("badge",fix.person.badge?.json())
                        .put("name",name).put("detail",fix.detail.removePrefix("About ")))
                    eyewear.sendJson(track)
                }
                delay(60)
            }
        } finally { eyewear.fastSampling=false; coroutineContext.cancelChildren() }
    }

    private suspend fun announceTarget(s:GuideSession,name:String,fix:TargetFix,jpeg:ByteArray) {
        val spoken="Found $name, ${fix.spoken}."
        runCatching { results.append(s.id,VISUAL,"assistant","Found $name. ${fix.detail}.",VISUAL,
            jpeg.takeUnless { prefs.getBoolean("text_only",false) }) }
        demoLog("Announce: $spoken")
        if(session?.id!=s.id) return
        val live=liveVisual
        // The Visual assistant says it in its own voice, like everything else in the session.
        if(nativeVisualRunning && live!=null) live.ask("The badge detector just found $name's badge: ${fix.spoken}. Tell the wearer in one short sentence.",fromWearer=false)
        else say(spoken,VISUAL,VISUAL)
        lastEyeCard=PhoneCard(name,fix.detail)
        if(phoneOnly) phoneCard=PhoneCard(name,fix.detail)
        else eyewear.liveCard(fix.detail,if(manualVisualRunning) "manual" else "auto",name,icon="PERSON")
    }

    internal suspend fun proposePeople(people:List<MeetPerson>,sourceId:Long) {
        val current=session ?: return
        if(people.isEmpty() || people.any { it.name.isBlank() || it.name.length>150 || it.affiliation.length>240 }) {
            say("Which people would you like to keep? Give a name or a label.");return
        }
        val readings=results.turns(current.id)
        val source=if(sourceId>0) readings.firstOrNull { row ->
            row.id==sourceId && row.role=="assistant" && !row.retry &&
                (row.action=="Visual assistant" || GlassAction.entries.any { it.label==row.action })
        } else readings.lastOrNull { row -> row.role=="assistant" && (row.action==GlassAction.Person.label || row.action==GlassAction.Scene.label) }
            ?.takeIf { !it.retry && people.all { person -> it.text.contains(person.name,ignoreCase=true) } }
        if(sourceId>0 && source==null) { say("That reading is unavailable. Which observation do you mean?");return }
        val entries=people.map { person ->
            val linked=program.firstOrNull { !it.isPresentation && it.id==person.sessionId }
            if(person.sessionId.isNotBlank() && linked==null) { say("Choose an existing session or leave it out.");return }
            person.copy(sourceTurn=source?.id ?: 0,sessionTitle=linked?.title.orEmpty())
        }
        if(phoneOnly) {
            clearHudImage()
            if(source?.hasImage==true) withContext(Dispatchers.IO) { results.image(source.id) }?.let { showHudImage(current.id,it) }
        }
        if(session?.id!=current.id) return
        val prompt=entries.joinToString("\n") { person ->
            listOf(person.name,person.affiliation,person.sessionTitle,person.note).filter(String::isNotBlank).joinToString(" · ")
        }
        val data=JSONObject().put("people",org.json.JSONArray(entries.map { it.toJson() }))
        arm("meet_person",data.toString(),(if(services.primaryLanguage==ReplyLanguage.Mandarin) "保存到待会面的人？" else "Add to People to meet?")+"\n"+prompt)
    }

    private fun planBaseCard(current:GuideSession):String = current.planBaseCard {
        results.turns(current.id).lastOrNull { it.role=="user" }?.text?.trim().orEmpty()
    }

    private fun stageDecision(kind:String,arg:String,question:String) {
        val current=session ?: return
        session=current.question(kind,arg).copy(card=planBaseCard(current),planPrompt=question)
        renderSession(quiet=true)
    }

    private fun arm(kind: String, arg: String, question: String) {
        if(!wizard.practicing) {
            val nativeTurn=guideVoice
            if(nativeTurn!=null && voiceToolOutput!=null) {
                nativeTurn.replyHandedOff=true
                nativeTurn.playback?.packets?.cancel()
                stopOutput(notifyGlasses=false)
                eyewear.send("stopReplyAudio")
                eyewear.send("guideActivity","off")
                working="";workingTranscript=""
                stageDecision(kind,arg,question)
                val current=session ?: return
                val receipt=results.append(current.id,"Guide","assistant",question)
                nativeTurn.toolOutput=VoiceToolOutput().also { it.receipt=receipt;it.text=question }
                voiceMessage=question
                if(!speak(question,rate)) playbackDone(false)
            } else {
                stageDecision(kind,arg,question)
                say(question)
            }
        } else {
            session=session?.question(kind,arg)
            say(question)
        }
    }
    val guideNeedsGlassesDecision get() = usingGlasses && session?.pending?.isNotBlank()==true

    fun confirm(ticket: String) {
        checkWindow()
        val s=session ?: return
        val native = guideTapThread==s.id && s.owner=="Guide"
        if (s.ticket.isEmpty() || s.ticket!=ticket || phase!=MicPhase.Idle) return
        if(s.pending=="align") { resolveAlignment(s,retake=true);return }
        promote(); stopOutput(); session=session?.clearQuestion()
        if (s.pending=="meet_person") {
            cancelWork()
            val people=MeetPerson.fromTool(JSONObject(s.argument))
            val available=people.isNotEmpty() && people.all { it.sourceTurn==0L || results.sourceThread(it.sourceTurn)==s.id }
            val saved=available && try {
                results.savePeople(people);true
            } catch (_:android.database.sqlite.SQLiteException) { false }
            val names=people.joinToString { it.name }
            val zh=services.primaryLanguage==ReplyLanguage.Mandarin
            val message=when {
                saved -> if(zh) "已将 ${names} 保存到待会面的人。" else "Saved $names to People to meet."
                !available -> if(zh) "所选的识读记录已不可用。" else "The selected reading is no longer available."
                else -> if(zh) "未能保存联系人。请检查剩余存储空间。" else "Could not save the contact. Check the available storage."
            }
            if(saved) try { results.append(s.id,"People to meet","event",message) }
            catch (_:android.database.sqlite.SQLiteFullException) { /* The contact has already been saved. */ }
            session=session?.copy(card=planBaseCard(s).ifBlank { message },inFlight="")
            voiceMessage=message
            sendDecisionFeedback(message+if(zh) " 已返回对话。" else " Back to session.",checked=saved)
            renderSession(quiet=true)
            return
        }
        if (s.isPlanDecision) {
            confirmPlanDecision(s)
            return
        }
        launchWork("Thinking") {
            if (native && s.pending in setOf("add_plan_sessions","remove_plan_session","retake","reread")) {
                val output=VoiceToolOutput()
                voiceToolOutput=output
                try { accept(s) } finally { if (voiceToolOutput===output) voiceToolOutput=null }
                if (output.text.isNotBlank()) announceGuideDecision(output)
            } else accept(s)
        }
    }

    private fun resolveAlignment(decision:GuideSession,retake:Boolean) {
        val args=JSONObject(decision.argument)
        val action=GlassAction.entries.first { it.label==args.getString("action") }
        val frame=if(retake) null else runCatching { alignmentFile(decision.ticket)?.readBytes() }.getOrNull()
        promote();cancelWork();stopOutput(notifyGlasses=false)
        eyewear.send("stopReplyAudio")
        session=session?.clearQuestion()
        acknowledgeWork()
        launchWork(if(retake) "Retaking photo" else action.label,transcript=args.getString("task")) {
            if(!retake && frame==null) { say("The original photo is unavailable. Take a new photo.");return@launchWork }
            val native=guideTapThread==decision.id && !localDebug
            val output=if(native) VoiceToolOutput() else null
            voiceToolOutput=output
            try { read(action,args.getString("task"),decision.failedTurn,original=frame,useCurrentPhoto=!retake) }
            finally { if(voiceToolOutput===output) voiceToolOutput=null }
            if(output!=null && output.text.isNotBlank()) announceGuideDecision(output)
        }
    }

    fun rejectGuideProposal(ticket:String) {
        val current=session ?: return
        if (ticket.isBlank() || current.ticket!=ticket || phase!=MicPhase.Idle) return
        if(current.pending=="align") { resolveAlignment(current,retake=false);return }
        cancelWork(); stopOutput()
        session=current.clearQuestion().copy(card=planBaseCard(current).ifBlank {
            if(current.isPlanDecision) "Plan proposal canceled." else "Request canceled."
        },inFlight="")
        results.append(current.id,"Guide","event","Declined the pending Guide action.")
        voiceMessage="Canceled. Back to session."
        sendDecisionFeedback("Canceled. Back to session.")
        renderSession(quiet=true)
    }

    private fun clearFeedbackCue() {
        feedbackTimeout?.cancel()
        feedbackTimeout=null
        feedbackPending=false
        phoneFeedback=null
    }

    private fun sendDecisionFeedback(text:String,checked:Boolean=false) {
        clearFeedbackCue()
        if(!usingGlasses) {
            if(phoneOnly) { phoneFeedback=PhoneCard("Guide",text,checked=checked);feedbackPending=true }
            if(!speak(text,rate)) {
                playCue(if(checked) InteractionSound.Kind.ACCEPTED else InteractionSound.Kind.CANCELED)
                feedbackTimeout=scope.launch { delay(1000);clearFeedbackCue() }
            }
            return
        }
        feedbackPending=true
        eyewear.send(if(checked) "confirmedFeedback" else "turnFeedback",text)
        feedbackTimeout=scope.launch { delay(6500); feedbackPending=false }
    }

    private fun confirmPlanDecision(previous:GuideSession) {
        cancelWork()
        val before=prefs.getStringSet("plan",emptySet()).orEmpty().toSet()
        val output=VoiceToolOutput()
        voiceToolOutput=output
        try {
            when(previous.pending) {
                "add_plan_sessions" -> applyPlanProposal(previous.argument.split(","))
                "replace_plan_sessions" -> {
                    val data=JSONObject(previous.argument)
                    fun ids(key:String)=data.getJSONArray(key).let { list -> (0 until list.length()).map(list::getString) }
                    replacePlan(ids("remove"),ids("add"),confirmed=true)
                }
                else -> removePlannedSessions(previous.argument.split(","))
            }
        } finally { if(voiceToolOutput===output) voiceToolOutput=null }
        val current=session ?: return
        val text=output.text
        if(current.isPlanDecision && current.ticket.isNotBlank()) {
            renderSession(quiet=true)
            sendDecisionFeedback(text)
            return
        }
        val after=prefs.getStringSet("plan",emptySet()).orEmpty()
        if(text.isNotBlank()) results.append(current.id,"Guide","event",text)
        voiceMessage=when {
            before==after -> text.ifBlank { "Plan unchanged." }+" Back to session."
            previous.pending=="replace_plan_sessions" -> "Replaced. Back to session."
            previous.pending=="add_plan_sessions" -> "Added. Back to session."
            else -> "Removed. Back to session."
        }
        session=current.copy(card=planBaseCard(current).ifBlank { text.ifBlank { "Plan unchanged." } })
        sendDecisionFeedback(voiceMessage,checked=before!=after)
        renderSession(quiet=true)
    }

    private fun announceGuideDecision(output:VoiceToolOutput) {
        val current=session ?: return
        if(output.receipt==0L) output.receipt=results.append(current.id,output.title.ifBlank { output.text.take(70) },"assistant",output.text,
            output.action,output.jpeg,output.retry,output.replaces)
        val updated=if (output.retry && current.pending!="align") current.question("retake",output.action,output.receipt).copy(planPrompt=output.text) else current
        session=if(updated.hasDecision) updated else updated.copy(card=output.text)
        renderSession()
        startGuideVoice(updated,output).job?.start()
    }
    private suspend fun accept(s: GuideSession) {
        playCue(InteractionSound.Kind.ACCEPTED)
        when (s.pending) {
            "retake" -> if(isCaptureLabel(s.argument)) GlassAction.entries.firstOrNull { it.label==s.argument }.let { read(it,captureLabel(it),s.failedTurn) }
            "resume" -> startMode(s.argument,s.task)
            "recall" -> resumeResult(s.argument)
            "add_plan_sessions" -> applyPlanProposal(s.argument.split(","))
            "remove_plan_session" -> removePlannedSessions(s.argument.split(","))
            "reread" -> JSONObject(s.argument).let { reread(it.getString("question"),it.getLong("id")) }
            "continue" -> {
                val id=session?.id ?: return
                results.append(id,"Guide","event","Confirmed the Guide’s question.")
                modelTurn("Confirmed",false)
            }
        }
    }
    fun choosePeopleFrom(thread:String,id:Long) {
        if(working.isNotBlank() || speaking || phase!=MicPhase.Idle || mode.isNotEmpty() || session?.hasDecision==true) {
            busyHint();return
        }
        val reading=results.turns(thread).firstOrNull { it.id==id && !it.retry && it.role=="assistant" } ?: return
        cancelWork();followUpJob?.cancel()
        session=GuideSession(id=thread,card=reading.text)
        if(realtimeGuideAvailable) { guideTapThread=thread;eyewear.send("guideTap",if(eyewear.onboardVideo) "fast" else "on") }
        results.append(thread,"Guide","event","The attendee selected people from reading ID $id.")
        scope.launch {
            if(phoneOnly && reading.hasImage) withContext(Dispatchers.IO) { results.image(id) }?.let { showHudImage(thread,it) }
            if(session?.id==thread) say("Who from this view would you like to keep? You can also tell me what to note.")
        }
    }

    fun openResult(id: String) {
        if(wizard.practicing) return
        if (working.isNotEmpty() || speaking || phase!=MicPhase.Idle || mode.isNotEmpty()) { busyHint(); return }
        resumeResult(id)
    }
    private fun resumeResult(id: String) {
        val r=results.record(id) ?: return
        cancelWork(); cancelVoice(); stopOutput(); stopMode(); followUpJob?.cancel()
        session=GuideSession(id=id,card=r.text)
        acknowledgeResume(id)
    }

    private fun acknowledgeResume(id:String) {
        voiceMessage="Conversation resumed."
        if(realtimeGuideAvailable) { guideTapThread=id;eyewear.send("guideTap",if(eyewear.onboardVideo) "fast" else "on") }
        renderSession(quiet=true)
        sendDecisionFeedback(voiceMessage)
    }
    fun removeResult(id: String) {
        if (session?.id==id) endSession()
        if (session?.pending=="recall" && session?.argument==id) {session=session?.clearQuestion(); renderSession()}
        results.delete(id)
    }
    private fun recall(term: String) {
        val candidates = results.items.filter { it.id!=session?.id }
        val words=Regex("""[a-z0-9]+|[\p{IsHan}]+|[\p{L}]+""").findAll(term.lowercase())
            .map { it.value }.filter { it.length>=2 && it !in setOf("continue","about","discussed","talked","conversation","previous","earlier","with","the","that","topic","resume","from","please","what","were","last","let","talk","time","our","before","and","the","of") }.distinct().toList()
        fun score(text:String)=words.count { text.contains(it,ignoreCase=true) }
        val matches=candidates.map { item ->
            val turns=results.turns(item.id)
            val readings=turns.filter { it.role=="assistant" && it.action.isNotBlank() && !it.retry }
            val matchedReadings=score(readings.joinToString(" ") { it.text })
            val total=score(item.title+" "+turns.joinToString(" ") { it.text })
            val source=(readings.ifEmpty { turns.filter { it.role=="assistant" && !it.retry } })
                .flatMap { it.text.split(Regex("[。！？.!?\\n]")) }.map(String::trim)
                .maxByOrNull(::score)?.takeIf { score(it)>0 }
            Triple(item,matchedReadings*2+total,source)
        }
        val hit=if(words.isEmpty()) matches.firstOrNull() else matches.filter { it.second>0 }.maxByOrNull { it.second }
        if(hit==null) say("I couldn't find that conversation. Try another topic.")
        else arm("recall",hit.first.id,"Continue the conversation from "+hit.first.stamp+"? “"+(hit.third ?: hit.first.title).take(180)+"”")
    }
    private fun page(name:String){
        val open=openPage
        if(open!=null)open(name) else {
            pendingPage = if(name=="Video") "camera" else name
            say(if(name=="Video") "Open Settings, Advanced, then Live video." else "Open the companion for $name.")
        }
    }
    /** When and where, short enough for one line on the glasses: "Apr 14 · 9:00–10:30 · P1 - Room 120". */
    private fun planDetails(item: ProgramItem): String {
        val day=(if (localDebug) listOf("Today","Tomorrow","Day 3").getOrNull(item.day)
            else conference.schedule?.dates?.getOrNull(item.day))?.replace(Regex(",\\s*\\d{4}$"),"")
        val time=listOf(item.time,item.endTime).filter(String::isNotBlank).distinct().joinToString("–")
        return listOf(day.orEmpty(),time,item.place).filter(String::isNotBlank).joinToString(" · ")
    }

    /** A plan question for the glasses card: the question with the title, then when and where on its own line. */
    private fun planQuestion(verb: String, items: List<ProgramItem>, place: String): String =
        if (items.size==1) "$verb ${items[0].title}?\n"+planDetails(items[0])
        else "$verb these ${items.size} sessions $place My plan?\n"+items.joinToString("\n") { it.title+" · "+planDetails(it) }

    private fun scheduleLine(item: ProgramItem): String {
        val day=if (localDebug) listOf("Today","Tomorrow","Day 3").getOrNull(item.day)
            else conference.schedule?.dates?.getOrNull(item.day)
        val time=listOf(item.time,item.endTime).filter(String::isNotBlank).distinct().joinToString("–")
        return listOf(item.title,item.topic,day.orEmpty(),time,item.place).filter(String::isNotBlank).joinToString(" · ")
    }

    private fun findProgramSessions(term:String) = rankProgramSessions(program,term)

    private fun existingPlan() = program.planSessions(prefs.getStringSet("plan",emptySet()).orEmpty())

    private fun readPlan(separator: String, includeIds:Boolean=false): String {
        val plan=existingPlan()
        return plan.joinToString(separator) { item ->
            val overlaps=plan.filter(item::overlaps).joinToString(", ") { it.title }
            (if(includeIds) "[${item.id}] " else "")+scheduleLine(item)+if(overlaps.isBlank()) "" else ". Overlaps "+overlaps
        }.ifEmpty { "Your plan is empty." }
    }

    private fun proposedSessions(ids: List<String>): List<ProgramItem> {
        val sessions=program.filterNot { it.isPresentation }.associateBy { it.id }
        return ids.distinct().mapNotNull(sessions::get)
    }

    private fun overlapMessage(proposal: PlanProposal): String =
        proposal.conflicts.joinToString(" ") { (candidate,existing) ->
            "${candidate.title} (${candidate.time}–${candidate.endTime}) overlaps ${existing.title} (${existing.time}–${existing.endTime})."
        }

    private fun confirmPlanProposal(candidates: List<ProgramItem>) {
        if(candidates.isEmpty()) { say("I couldn't find those sessions in the current program."); return }
        val proposal=proposePlan(existingPlan(),candidates)
        val requested=proposal.available
        val conflicts=overlapMessage(proposal)
        if (requested.isEmpty()) {
            say("Those sessions are already in My plan.");return
        }
        val unknown=requested.any { it.time.isBlank() || it.endTime.isBlank() } ||
            existingPlan().any { existing -> existing.endTime.isBlank() && requested.any { it.day==existing.day } }
        val timeNote=if(unknown) "Some times are unpublished, so I couldn't check every overlap." else ""
        arm("add_plan_sessions",requested.joinToString(",") { it.id },
            // The card keeps to what the decision needs; the Guide gives its reasons in the conversation.
            listOf(planQuestion("Add",requested,"to"),listOf(conflicts,timeNote).filter(String::isNotBlank).joinToString(" "))
                .filter(String::isNotBlank).joinToString("\n"))
    }

    private fun applyPlanProposal(ids: List<String>) {
        val candidates=proposedSessions(ids)
        if(candidates.size!=ids.distinct().size) { say("The program changed. Ask me for a new proposal.");return }
        val proposal=proposePlan(existingPlan(),candidates)
        val requested=proposal.available
        if(requested.isEmpty()) { say("Those sessions are already in My plan.");return }
        val original=prefs.getStringSet("plan",emptySet()).orEmpty()
        prefs.edit().putStringSet("plan",program.applyPlanChange(original,emptyList(),requested)).apply()
        say("Added to My plan: "+requested.joinToString(", ") { it.title }+".")
    }

    private fun replacePlan(removeIds:List<String>, addIds:List<String>, confirmed:Boolean=false) {
        val original=prefs.getStringSet("plan",emptySet()).orEmpty().toSet()
        val existing=program.planSessions(original)
        val remove=existing.filter { it.id in removeIds }
        val add=proposedSessions(addIds)
        if(remove.isEmpty() || add.isEmpty() || remove.size!=removeIds.distinct().size ||
            add.size!=addIds.distinct().size || removeIds.any { it in addIds }) {
            say("The replacement could not be matched. Check read_plan and the published session IDs.")
            return
        }
        if(!confirmed) {
            val data=JSONObject().put("remove",org.json.JSONArray(removeIds)).put("add",org.json.JSONArray(addIds))
            val conflicts=overlapMessage(proposePlan(existing-remove.toSet(),add))
            val change="Remove "+remove.joinToString { scheduleLine(it) }+" and add "+add.joinToString { scheduleLine(it) }+"?"
            arm("replace_plan_sessions",data.toString(),listOf(change,conflicts).filter(String::isNotBlank).joinToString(" "))
            return
        }
        val updated=program.applyPlanChange(original,remove,add)
        prefs.edit().putStringSet("plan",updated).apply()
        say("Removed "+remove.joinToString { it.title }+" and added "+add.joinToString { it.title }+".")
    }

    private fun removePlannedSessions(ids:List<String>) {
        val original=prefs.getStringSet("plan",emptySet()).orEmpty()
        val items=program.planSessions(original).filter { it.id in ids }
        if(items.size!=ids.distinct().size) { say("My plan has changed. Ask for a new removal.");return }
        val updated=program.applyPlanChange(original,items,emptyList())
        prefs.edit().putStringSet("plan",updated).apply()
        say("Removed from My plan: "+items.joinToString { it.title }+".")
    }

    private val tools = listOf("look","read_saved_image",
        "add_person_to_meet","read_people_to_meet","find_history","find_author_sessions","search_program","read_program_details","read_plan","read_profile","update_profile","remove_session_from_plan","replace_plan_sessions","add_sessions_to_plan","read_collection","bookmark","ask_confirmation",
        "start_visual_assistant")

    private fun availableGuideTools(s: GuideSession): List<String> {
        val savedImage = results.turns(s.id).any { it.hasImage }
        return tools.filter { name ->
            when (name) {
                "start_visual_assistant" -> cameraReady
                "read_saved_image" -> savedImage
                "look" -> canTakePhoto
                else -> true
            }
        }
    }

    private fun conferenceGuideContext() = if (localDebug) "" else conference.schedule?.let {
            val zone=runCatching { java.time.ZoneId.of(it.event.timeZone) }.getOrDefault(java.time.ZoneOffset.UTC)
            "Published conference: ${it.event.name}. Program dates: ${it.dates.joinToString(", ")}. " +
                "Venue-local time: ${java.time.ZonedDateTime.now(zone).withSecond(0).withNano(0)}. Treat published session times as venue-local."
        } ?: "No published conference program is synced. Ask the wearer to select one in Conference sync for planning."

    private suspend fun modelTurn(input: String, brief: Boolean) {
        val s=session ?: return
        val exchanges = mutableListOf<JSONObject>()
        val seenCalls = mutableMapOf<String,String>()
        val available = availableGuideTools(s)
        val conferenceContext = conferenceGuideContext()
        repeat(7) {
            val r = guide.ask(input,personal(),brief,results.turns(s.id),localDebug,available,exchanges,conferenceContext)
            currentCoroutineContext().ensureActive()
            val toolResult = lookupGuideTool(r)
            if (toolResult != null || r.tool=="bookmark") {
                val message=requireNotNull(r.message)
                val call=message.getJSONArray("tool_calls").getJSONObject(0).getString("id")
                val output = seenCalls.getOrPut(call) { toolResult ?: saveGuideBookmark(s.id,r,input) }
                exchanges.add(message)
                exchanges.add(JSONObject().put("role","tool").put("tool_call_id",call).put("content",output))
                return@repeat
            }
            runGuideAction(routeVisualTool(r,input))
            return
        }
        say("I couldn't complete that request. Try a more specific question.")
    }
    private fun lookupGuideTool(r: GuideDecision): String? = when(r.tool) {
        "find_author_sessions" -> {
            val matches=authorSessions(program,r.argument)
            matches.joinToString("\n") { (session,credits) ->
                session.id+" · "+scheduleLine(session)+" · Published credits: "+credits.joinToString("; ")+
                    timingOf(session).let { if(it.isBlank()) "" else " · Status at venue-local now: $it" }
            }.ifEmpty { "No exact credited name. Check the spelling or ask the wearer to clarify." }
        }
        "read_people_to_meet" -> results.peopleToMeet().joinToString("\n") { listOf(it.name,it.affiliation,it.note,it.sessionTitle).filter(String::isNotBlank).joinToString(" · ") }.ifEmpty { "Your people list is empty." }
        "read_program_details" -> programDetails(program,r.argument)
        "read_profile" -> readProfile(personal(),r.argument,r.profileOffset)
        "update_profile" -> rememberInterest(r.operation,r.argument,r.previousInterest)
        "read_plan" -> readPlan("\n",includeIds=true)
        "read_collection" -> (results.savedSessions().map { it.title }+
            results.savedTurns().map { it.text.take(200) }+
            program.filter { it.id in prefs.getStringSet("saved",emptySet()).orEmpty() }.map { it.title }).take(20).joinToString("\n").ifEmpty { "The collection is empty." }
        "search_program" -> {
            val plan=existingPlan()
            val dateLabel=runCatching { java.time.LocalDate.parse(r.date).format(
                java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy",java.util.Locale.US))
            }.getOrNull()
            val dayIndex=dateLabel?.let { conference.schedule?.dates?.indexOf(it) }
            val terms=programSearchWords(r.argument).toSet()
            val presentations=program.filter { it.parentId!=null }.groupBy { it.parentId }
            findProgramSessions(r.argument).asSequence().filter { dayIndex == null || it.day==dayIndex }
                .take(20).joinToString("\n") { item ->
                    val overlaps=plan.filter(item::overlaps).joinToString(", ") { it.title }
                    val evidence=presentations[item.id].orEmpty().mapNotNull { entry ->
                        val score=entry.programSearchFields().count { it in terms }
                        if(score>0) entry to score else null
                    }.sortedByDescending { it.second }.take(2).joinToString("; ") { (entry,_) ->
                        val credits=(entry.authors+entry.presenters).distinct().filter { credit ->
                            programSearchWords(credit).any { it in terms }
                        }.sortedByDescending { credit -> programSearchWords(credit).count { it in terms } }.take(3)
                        (listOf(entry.title)+credits).joinToString(" · ").take(280)
                    }
                    buildString {
                        append(item.id+" · "+scheduleLine(item))
                        if(overlaps.isNotBlank()) append(" · conflicts with "+overlaps)
                        if(evidence.isNotBlank()) append(" · relevant presentations: "+evidence)
                    }
                }.ifEmpty { "No matching session on that date or topic. Try a published date or individual interest words." }
        }
        else -> null
    }

    private fun timingOf(item:ProgramItem):String {
        if(localDebug) return ""
        val schedule=conference.schedule ?: return ""
        val zone=runCatching { java.time.ZoneId.of(schedule.event.timeZone) }.getOrDefault(java.time.ZoneOffset.UTC)
        return sessionTiming(item,schedule.dates.getOrNull(item.day),zone)
    }

    /** HUD card for an author lookup: where the person is presenting now, or next. */
    private fun authorCard(name:String):PinnedCard? {
        val matches=authorSessions(program,name).map { it to timingOf(it.first) }
        val (hit,status)=matches.firstOrNull { it.second=="in progress now" }
            ?: matches.firstOrNull { it.second.startsWith("starts in") } ?: return null
        val person=hit.second.firstOrNull()?.substringBefore(" · ")?.ifBlank { null } ?: name.trim()
        val session=hit.first
        val text=if(status=="in progress now") "Presenting now · ${session.place}" else "Presenting ${session.time} · ${session.place}"
        return PinnedCard(person,text,"CALENDAR")
    }

    /** The wearer explicitly asked to keep this person, so their request is the confirmation. */
    private fun savePeopleNow(current:GuideSession,people:List<MeetPerson>,sourceId:Long):String {
        if(people.isEmpty() || people.any { it.name.isBlank() || it.name.length>150 || it.affiliation.length>240 })
            return "No contact was saved. Ask which person to keep."
        val source=if(sourceId>0) results.turns(current.id).firstOrNull { it.id==sourceId && it.role=="assistant" && !it.retry } else null
        val entries=people.map { person ->
            val linked=program.firstOrNull { !it.isPresentation && it.id==person.sessionId }
            person.copy(sourceTurn=source?.id ?: 0,sessionId=if(linked==null) "" else person.sessionId,sessionTitle=linked?.title.orEmpty())
        }
        try { results.savePeople(entries) } catch (_:android.database.sqlite.SQLiteException) {
            return "Could not save the contact. Check the available storage."
        }
        val names=entries.joinToString { it.name }
        val zh=services.primaryLanguage==ReplyLanguage.Mandarin
        val message=if(zh) "已将 ${names} 保存到待会面的人。" else "Saved $names to People to meet."
        runCatching { results.append(current.id,"People to meet","event",message) }
        pinnedCard=PinnedCard(if(zh) "已保存到待会面的人" else "Saved to People to meet",
            entries.joinToString("\n") { listOf(it.name,it.note).filter(String::isNotBlank).joinToString(" · ") },"CHECK")
        return "$message Say exactly this sentence and nothing else."
    }

    private suspend fun runGuideAction(r: GuideDecision) {
        when(r.tool) {
            "" -> say(r.text)
            "look" -> read(lookFocus(r.focus),r.argument)
            "add_person_to_meet" -> proposePeople(r.people,r.bookmarkTurn)
            "read_saved_image" -> reread(r.argument,r.photoId)
            "find_history" -> recall(r.argument)
            "replace_plan_sessions" -> replacePlan(r.removeIds,r.sessionIds)
            "remove_session_from_plan" -> {
                val planned=existingPlan()
                val requested=r.sessionIds.ifEmpty { listOf(r.argument) }.distinct()
                val items=requested.mapNotNull { id -> planned.singleOrNull { it.id==id || it.title.equals(id,true) } }
                if(items.isEmpty() || items.size!=requested.size) say("No proposal created. Use the exact IDs from read_plan.")
                else arm("remove_plan_session",items.joinToString(",") { it.id },
                    planQuestion("Remove",items,"from"))
            }
            "add_sessions_to_plan" -> confirmPlanProposal(proposedSessions(r.sessionIds))
            "ask_confirmation" -> arm("continue","",r.argument)
            "start_visual_assistant" -> startMode(VISUAL,r.argument,target=r.watchFor)
        }
    }

    private suspend fun reread(question: String, photoId: Long = 0) {
        val s=session ?: return
        val originals = results.turns(s.id).filter { it.hasImage }
        val turn = when {
            photoId > 0 -> originals.find { it.id==photoId }
            originals.size > 1 -> {
                val candidate=originals.last()
                arm("reread",JSONObject().put("id",candidate.id).put("question",question).toString(),
                    "Use the photo from this reading? "+candidate.text.take(85))
                return
            }
            else -> originals.singleOrNull()
        }
        val bytes=turn?.let { withContext(Dispatchers.IO) { results.image(it.id) } }
        if (turn == null || bytes == null) say("This conversation has no saved original. I can take a new photo.")
        else read(GlassAction.entries.firstOrNull { it.label==turn.action } ?: GlassAction.Scene,question+" This is an earlier saved image. Give no instructions about current head position.",original=bytes)
    }
    /** A typed "yes" or "no" answers the pending question, as the same words do by voice. */
    private fun answerTyped(q:String) {
        val ticket=session?.ticket ?: return
        demoLog("Typed answer to “${session?.decisionTitle}”: “$q”")
        if(explicitGuideConfirmation(q)) confirm(ticket) else rejectGuideProposal(ticket)
    }
    fun execute(input: String, source: String = "Thinking") {
        if (!guideAvailable) return
        if(input.isBlank()) return
        val q=input.lowercase().replace(Regex("[^\\p{L}\\p{N} ]")," ").trim().replace(Regex("\\s+")," ")
            .replace(Regex("^(?:(?:hey guide|guide|please|can you|could you) )+"),"")
        if (realtimeGuideAvailable && (session==null || session?.owner=="Guide")) {
            if(session?.pending?.isNotBlank()==true && (explicitGuideConfirmation(q) || explicitGuideDenial(q))) {
                answerTyped(q); return
            }
            submitPhonePrompt(input)
            return
        }
        promote(); stopOutput()
        if (source=="Briefing" || source=="Write") acknowledgeWork()
        val s=session ?: return
        val gesturePending = s.pending.isNotBlank()
        if (gesturePending && (explicitGuideConfirmation(q) || explicitGuideDenial(q))) {
            answerTyped(q); return
        }
        if (!gesturePending) session=s.clearQuestion()
        try { results.append(s.id,input,"user",input) }
        catch (_: android.database.sqlite.SQLiteFullException) {
            storageUnavailable(); return
        }
        launchWork(if (source == "Write" || source == "Briefing") "Thinking" else source, transcript = input) {
            when {
                s.owner!="Guide" -> {
                    if (q in setOf("stop","cancel","stop scanning","stop people encounters","stop visual assistant","stop poster discovery")) cancelInteraction()
                    else {
                        val live = liveVisual
                        if (live != null) live.ask(input)
                        else startMode(s.owner,if (s.task.isBlank()) input else s.task+"\n"+input)
                    }
                }
                else -> {
                    val capture=when(q) {
                        "read poster","read the poster","read this poster","read this" -> GlassAction.Poster
                        "describe slide","describe the slide","read slide","read the slide" -> GlassAction.Slide
                        "describe scene","describe the scene","what is in front of me" -> GlassAction.Scene
                        "people in view","who is here","who is in view","read name badge" -> GlassAction.Person
                        else -> null
                    }
                    if (capture!=null) read(capture,input,if (capture.label==s.argument) s.failedTurn else 0)
                    else dispatch(q,input)
                }
            }
        }
    }
    private suspend fun dispatch(q: String, input: String) {
        when {
            q in listOf("stop","stop audio","cancel","stop everything") -> {cancelInteraction();eyewear.stopVideo()}
            q=="start people encounters" -> startMode(VISUAL,PEOPLE_GOAL)
            q in listOf("start scanning","scan as i walk","start poster discovery","start poster scan") -> startMode(VISUAL,POSTER_GOAL)
            q in listOf("stop scanning","stop poster discovery","stop poster scan","stop people encounters","stop visual assistant") -> {cancelInteraction()}
            q in listOf("start visual assistant","start the visual assistant") -> startMode("Visual assistant","")
            q in listOf("open device mode","choose device","open device settings") -> page("glasses connection")
            q in listOf("start video","start live video","show live video") -> {check(cameraReady){"Enable the selected camera first."};page("Video")}
            q in listOf("stop video","stop live video") -> {eyewear.stopVideo();say("Video stopped.")}
            q in listOf("repeat","repeat last answer","repeat last result") -> say(results.items.firstOrNull()?.text ?: "No recent results.")
            q in listOf("what is my plan","my plan","show my plan","open my plan") -> {
                say(readPlan(". "))
            }
            q.startsWith("add to plan ") || q.startsWith("remove from plan ") -> {
                val title=q.substringAfter("plan ")
                val item=program.singleOrNull { !it.isPresentation && it.title.contains(title,true) }
                if (item==null) say("Say a unique session title.")
                else if(q.startsWith("add")) confirmPlanProposal(listOf(item))
                else arm("remove_plan_session",item.id,"Remove ${item.title} from My plan?")
            }
            q in listOf("show saved","show collection","show bookmarks","show recent results","show recent activity","show people to meet","show the schedule","show settings","show program") -> page(when(q){
                "show people to meet" -> "people to meet"; "show recent results","show recent activity" -> "recent activity"; "show saved","show bookmarks","show collection" -> "collection"
                "show settings" -> "settings"; "show the schedule" -> "schedule"; else -> "program"
            })
            q.startsWith("search for ") || q.startsWith("find sessions about ") -> {
                val term=q.removePrefix("search for ").removePrefix("find sessions about ")
                val matches=findProgramSessions(term).take(8)
                say(matches.joinToString(". "){"${it.title}, ${it.time}, ${it.place}"}.ifEmpty{"No matching sessions."})
            }
            q in listOf("read my bookmarks","list bookmarks","read collection") -> {
                val ids=prefs.getStringSet("saved",emptySet()).orEmpty()
                val titles=results.savedSessions().map { it.title }+results.savedTurns().map { it.text.take(100) }+program.filter { it.id in ids }.map { it.title }
                say(titles.take(8).joinToString(". ").ifEmpty{"Your collection is empty."})
            }
            q.startsWith("bookmark session ") || q.startsWith("unbookmark session ") -> {
                val item=program.singleOrNull { it.title.contains(q.substringAfter("session "),true) }
                if(item==null)say("Say a unique session title.") else {
                    val ids=prefs.getStringSet("saved",emptySet()).orEmpty()
                    val add=q.startsWith("bookmark")
                    prefs.edit().putStringSet("saved",if(add)ids+item.id else ids-item.id).apply()
                    say(if(add)"Bookmarked ${item.title}." else "Bookmark removed.")
                }
            }
            q in listOf("turn on local debug","enable local debug") -> {changeDebug(true);say("Local debug on.")}
            q in listOf("turn off local debug","disable local debug") -> {page("settings");say("Confirm in Settings to enable server requests.")}
            q.startsWith("my interests are ") -> {
                val prefix=Regex("(?i)\\bmy interests are\\s+").find(input)
                val interest=prefix?.let { input.substring(it.range.last+1) } ?: q.removePrefix("my interests are ")
                say(rememberInterest("add",interest))
            }
            q in listOf("speak faster","speak slower") -> {prefs.edit().putFloat("rate",(rate+if(q.endsWith("faster"))0.25f else -0.25f).coerceIn(.75f,2f)).apply();say("Reading speed updated.")}
            q.startsWith("open ") && q.removePrefix("open ") in listOf("advanced","camera","program","schedule","glasses","settings","saved","collection","recent results","conference guide","interests","speech","glasses connection","model services") -> page(q.removePrefix("open "))
            q in listOf("help","what can i say") -> say("Try read the poster, brief me on today, tell me about posters as I walk, bookmark the last result, open my plan, or ask a conference question.")
            q.startsWith("continue our") || q.startsWith("find our") || q.startsWith("resume our") ||
                q.startsWith("continue the conversation") || q.contains("we talked about") -> recall(input)
            q.contains("saved image") || q.contains("original photo") -> reread(input)
            else -> {
                if (Regex("^(save|bookmark|收藏|保存)").containsMatchIn(q) &&
                    listOf("note","备注","标注").any { q.contains(it) } && !localDebug) {
                    modelTurn(input,false)
                    return
                }
                val saved=results.bookmarkRequest(q,session?.id) { thread,turn -> refineCollectionTitle(thread,turn) }
                if(saved!=null) say(saved) else modelTurn(input,q.contains("briefing") || q.startsWith("brief me"))
            }
        }
    }

    /** Debuggable builds only: drive a scripted demo run from adb. */
    private val demoReceiver=object:android.content.BroadcastReceiver() {
        override fun onReceive(context:Context,intent:android.content.Intent) {
            val cmd=intent.getStringExtra("cmd").orEmpty()
            val arg=intent.getStringExtra("arg").orEmpty()
            demoLog("Command $cmd $arg")
            try {
                when(cmd) {
                    "program" -> conference.useDemo(demoSchedule())
                    "scene" -> DemoReplay.start(File(File(filesDir,"replay"),File(arg).name),intent.getStringExtra("fps")?.toDoubleOrNull() ?: 5.0)
                    "scene_off" -> DemoReplay.stop()
                    "audio_start" -> DemoReplay.startAudio(File(filesDir,"demo/"+arg.ifBlank { "guide-audio.wav" }))
                    "audio_stop" -> DemoReplay.stopAudio()
                    "rate" -> setRate(arg.toFloatOrNull() ?: 1f)
                    "forget" -> results.peopleToMeet().filter { it.name.equals(arg,true) }.forEach(results::removePerson)
                    "end" -> endSession()
                    "handsfree" -> chooseHandsFree(arg!="off")
                    "wizard" -> wizard.demo(arg)
                    "text" -> execute(arg)
                    "voice" -> { VoiceCapture.injectNext=File(getExternalFilesDir("demo"),File(arg).name); phoneVoice(VoiceField.Assistant) }
                    "key" -> {
                        // Re-enter a provider key from a one-time file after reinstalling a debug build.
                        val file=File(getExternalFilesDir("demo"),"key-${File(arg).name}.txt")
                        val key=file.readText().trim(); file.delete()
                        scope.launch {
                            try { services.verify(arg,key); demoLog("Key $arg verified") }
                            catch(e:CancellationException) { throw e }
                            catch(e:Exception) { android.util.Log.w("MoCHI-Demo","Key $arg failed: ${e.message}") }
                        }
                    }
                }
            } catch(e:Exception) { android.util.Log.w("MoCHI-Demo","Command $cmd failed",e) }
        }
    }

    // Restoring may stop media. All session and audio fields must exist first.
    init {
        if(applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // Only adb's shell holds DUMP, so other apps on the phone cannot send demo commands.
            androidx.core.content.ContextCompat.registerReceiver(this,demoReceiver,android.content.IntentFilter("org.mochiapps.glasses.DEMO"),
                android.Manifest.permission.DUMP,null,androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
            logLiveTranscripts=true
        }
        session?.let { s ->
            pauseInterrupted(s)
            if (!s.hasDecision && s.oneShot && s.until == 0L) playbackDone() else deadline()
        }
    }

}
