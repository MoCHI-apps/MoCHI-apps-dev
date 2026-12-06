package org.mochiapps.glasses.companion

import android.media.MediaPlayer
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.mochiapps.glasses.shared.InteractionSound
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * The first-run setup and guided practice. Setup happens on the phone: choose glasses or phone, connect,
 * set the Guide's voice and the glasses volume, and choose how to talk (hands-free or tap to talk).
 * Then [WizardEngine] teaches every control on the glasses, and the phone's own pages last.
 *
 * During practice the glasses run in practice mode: they report gestures and speech, and show, say and
 * play what the practice sends. No practice turn reaches the Guide.
 */
internal class Wizard(private val runtime: PhoneRuntime) {
    enum class Stage { WELCOME, CONNECT, VOICE, STYLE, PRACTICE }

    private val prefs get() = runtime.prefs
    var active by mutableStateOf(!prefs.getBoolean(DONE_KEY, false)); private set
    var stage by mutableStateOf(Stage.WELCOME); private set
    var step by mutableStateOf<Step?>(null); private set
    var instruction by mutableStateOf(""); private set
    /** The words being spoken, for the phone screen. */
    var caption by mutableStateOf(""); private set
    var hud by mutableStateOf(WizardCard("")); private set
    /** Practice paused until the glasses reconnect. */
    var waitingForLink by mutableStateOf(false); private set
    var volume by mutableStateOf(-1f); private set
    var style by mutableStateOf(if (prefs.getBoolean("hands_free", true)) TalkStyle.HANDS_FREE else TalkStyle.TAP)

    val practicing get() = active && stage == Stage.PRACTICE
    /** The phone chapter: the learner works in the app itself, guided by the spotlight. */
    val onPhonePages get() = practicing && !waitingForLink && step?.phone == true && step != Step.DONE
    val steps get() = WizardEngine.steps(runtime.phoneOnly)
    val glassesReady get() = runtime.eyewear.identity.isNotEmpty()

    private var job: Job? = null
    private var events = Channel<WizardEvent>(Channel.UNLIMITED)
    private var thread = prefs.getString(THREAD_KEY, "").orEmpty()

    init {
        // Reopened mid-practice: continue at the saved step once the glasses (or the learner) are ready.
        if (active && savedStep() != null) { stage = Stage.PRACTICE; step = savedStep(); waitingForLink = true }
    }

    private fun savedStep() = prefs.getString(STEP_KEY, null)?.let { name -> Step.entries.firstOrNull { it.name == name } }?.takeIf { it in steps }

    /** Continues a paused practice (phone only, or after reopening the app). */
    fun resume() {
        if (!waitingForLink || (!runtime.phoneOnly && !glassesReady)) return
        waitingForLink = false
        if (!runtime.phoneOnly) enterPracticeMode()
        run(step ?: savedStep() ?: Step.WELCOME)
    }

    // Setup ---------------------------------------------------------------------------------------

    fun restart() {
        stop()
        prefs.edit().remove(DONE_KEY).remove(STEP_KEY).remove(THREAD_KEY).apply()
        thread = ""
        stage = Stage.WELCOME; step = null; instruction = ""; caption = ""
        active = true
    }

    fun useGlasses() {
        runtime.selectDevice(false)
        stage = Stage.CONNECT
        if (glassesReady) connected()
    }

    fun usePhone() {
        runtime.selectDevice(true)
        style = TalkStyle.TAP
        startPractice()
    }

    /** The glasses link is up (also after a loss). */
    fun connected() {
        if (!active || runtime.phoneOnly) return
        when (stage) {
            Stage.CONNECT -> { enterPracticeMode(); stage = Stage.VOICE; voiceIntro() }
            Stage.VOICE, Stage.STYLE -> enterPracticeMode()
            Stage.PRACTICE -> if (waitingForLink) resume()
            Stage.WELCOME -> Unit
        }
    }

    fun linkLost() {
        if (!active || stage != Stage.PRACTICE || runtime.phoneOnly) return
        if (step?.phone == true || job == null) return // The phone pages carry on; only the narration is missing.
        log("Link lost at $step")
        job?.cancel(); job = null
        waitingForLink = true
        runtime.playCue(InteractionSound.Kind.CANCELED)
    }

    private fun enterPracticeMode() {
        runtime.eyewear.sendJson(JSONObject().put("type", "practice").put("on", true))
        runtime.eyewear.sendJson(JSONObject().put("type", "volume"))
    }

    private fun voiceIntro() = sample("This is the Guide's voice. On your phone, set the voice, the speed and the volume, then choose Next.")

    /** Speaks [text] on the glasses, outside the practice script (setup). */
    fun sample(text: String = "This is the Guide's voice, at this speed and volume.") {
        if (!glassesReady) return
        runtime.eyewear.sendJson(JSONObject().put("type", "practiceHush"))
        runtime.eyewear.sendJson(JSONObject().put("type", "practiceSay").put("id", "sample").put("text", text))
        caption = text
    }

    fun changeVolume(level: Float) {
        volume = level
        runtime.eyewear.sendJson(JSONObject().put("type", "volume").put("level", level.toDouble()))
    }

    fun voiceDone() {
        stage = Stage.STYLE
        sample("Now choose how you want to talk to the Guide: hands-free, or tap to talk. Hands-free is recommended.")
    }

    fun chooseStyle(value: TalkStyle) {
        style = value
        runtime.chooseHandsFree(value == TalkStyle.HANDS_FREE)
    }

    fun startPractice() {
        runtime.chooseHandsFree(style == TalkStyle.HANDS_FREE)
        stage = Stage.PRACTICE
        if (thread.isEmpty() || savedStep() == null) {
            thread = "practice-" + System.currentTimeMillis()
            prefs.edit().putString(THREAD_KEY, thread).apply()
        }
        run(savedStep() ?: Step.WELCOME)
    }

    /** Leaves the practice now. It can be repeated from Settings. */
    fun finish() {
        log("Practice finished at $step")
        stop()
        prefs.edit().putBoolean(DONE_KEY, true).remove(STEP_KEY).remove(THREAD_KEY).apply()
        active = false
        step = null
        runtime.wizardEnded()
    }

    private fun stop() {
        job?.cancel(); job = null
        player?.release(); player = null
        if (runtime.eyewear.identity.isNotEmpty()) runtime.eyewear.sendJson(JSONObject().put("type", "practice").put("on", false))
        waitingForLink = false
    }

    // Practice ----------------------------------------------------------------------------------

    fun repeat() { events.trySend(WizardEvent.Ui("repeat")) }

    fun skipStep() {
        val current = step ?: return
        val next = steps.getOrNull(steps.indexOf(current) + 1)
        log("Skipped $current")
        if (next == null) { finish(); return }
        run(next)
    }

    /** A tap in the app during the phone chapter, such as "tab:Glasses". */
    fun ui(name: String) { if (practicing) events.trySend(WizardEvent.Ui(name)) }

    private fun run(from: Step) {
        job?.cancel()
        events = Channel(Channel.UNLIMITED)
        val io = Io(events)
        val engine = WizardEngine(io, style, runtime.phoneOnly, guideReady = { runtime.guideReady })
        job = runtime.scope.launch {
            try {
                io.mic(Mic.OFF)
                engine.run(from)
                finish()
            } finally { io.close() }
        }
    }

    /** Messages from the glasses in practice mode. */
    fun message(j: JSONObject) {
        when (j.optString("type")) {
            "practiceGesture" -> Touch.entries.firstOrNull { it.name == j.optString("gesture") }?.let {
                events.trySend(WizardEvent.Gesture(it, j.optInt("voicedMs")))
            }
            "practiceSpeech" -> {
                val kind = WizardEvent.Speech.Kind.entries.firstOrNull { it.name == j.optString("event") } ?: return
                if (kind == WizardEvent.Speech.Kind.NO_SPEECH || kind == WizardEvent.Speech.Kind.DISCARD) synchronized(pcm) { pcm.reset() }
                events.trySend(WizardEvent.Speech(kind, j.optInt("voicedMs"), j.optBoolean("bargeIn")))
                if (kind == WizardEvent.Speech.Kind.END) recognize()
            }
            "practicePcm" -> runCatching { android.util.Base64.decode(j.optString("pcm"), android.util.Base64.NO_WRAP) }.getOrNull()
                ?.let { synchronized(pcm) { if (pcm.size() < MAX_PCM) pcm.write(it) } }
            "practiceSaid" -> {
                val id = j.optString("id")
                if (id == "sample") caption = ""
                id.toIntOrNull()?.let { events.trySend(WizardEvent.Said(it, j.optBoolean("ok"))) }
            }
            "practiceCueDone" -> cues.remove(j.optString("id"))?.complete(Unit)
            "volume" -> { val max = j.optInt("max", 0); if (max > 0) volume = j.optInt("level") / max.toFloat() }
        }
    }

    // Speech recognition: the turn's audio, matched on the phone against what the step listens for.
    private val pcm = ByteArrayOutputStream()
    private var phrases: List<String>? = null

    private fun recognize() {
        val wanted = phrases ?: return
        val audio = synchronized(pcm) { pcm.toByteArray().also { pcm.reset() } }
        val target = events
        runtime.scope.launch {
            fun clean(raw: String) = raw.replace("[unk]", "").trim().replace(Regex("\\s+"), " ")
            var text = clean(runCatching { runtime.transcribeOffline(audio, wanted) }.getOrDefault(""))
            // The phrase list can miss a word said quickly or softly; then listen to the words freely.
            if (text.isEmpty() && wanted.isNotEmpty()) {
                text = clean(runCatching { runtime.transcribeOffline(audio, emptyList()) }.getOrDefault(""))
                log("Heard \"$text\" freely (${audio.size / 32} ms of audio)")
            } else log("Heard \"$text\" (${audio.size / 32} ms of audio)")
            target.trySend(WizardEvent.Heard(text))
        }
    }

    private val cues = mutableMapOf<String, CompletableDeferred<Unit>>()
    private var cueId = 0
    private var player: MediaPlayer? = null

    private inner class Io(override val events: Channel<WizardEvent>) : WizardIo {
        private val glasses get() = !runtime.phoneOnly
        private var speaking = 0

        override fun card(card: WizardCard) {
            hud = card
            if (!glasses) return
            val gestures = JSONArray()
            card.gestures.forEach { (touch, label) -> gestures.put(JSONArray().put(touch.name).put(label)) }
            runtime.eyewear.sendJson(JSONObject().put("type", "practiceCard").put("label", card.label).put("text", card.text)
                .put("gestures", gestures).put("listening", card.listening).put("checked", card.checked))
        }

        override fun say(id: Int, text: String) {
            caption = text
            speaking = id
            if (glasses) {
                runtime.eyewear.sendJson(JSONObject().put("type", "practiceSay").put("id", id.toString()).put("text", text))
                return
            }
            // Phone only: the Guide's voice on the phone speaker.
            runtime.scope.launch {
                val ok = runCatching {
                    runtime.synthesizeVoice(text) { file ->
                        suspendCancellableCoroutine { done: CancellableContinuation<Boolean> ->
                            val media = MediaPlayer()
                            player?.release(); player = media
                            media.setDataSource(file.absolutePath)
                            media.setOnCompletionListener { if (done.isActive) done.resume(true) }
                            media.setOnErrorListener { _, _, _ -> if (done.isActive) done.resume(false); true }
                            media.prepare(); media.start()
                            done.invokeOnCancellation { runCatching { media.stop() } }
                        }
                    }
                }.getOrDefault(false)
                if (speaking == id) { speaking = 0; events.trySend(WizardEvent.Said(id, ok)) }
            }
        }

        override fun hush() {
            val id = speaking
            speaking = 0
            if (glasses) runtime.eyewear.sendJson(JSONObject().put("type", "practiceHush"))
            else { player?.release(); player = null; if (id != 0) events.trySend(WizardEvent.Said(id, false)) }
        }

        override suspend fun cue(sound: Sound) {
            val kind = InteractionSound.Kind.valueOf(sound.name)
            if (glasses) {
                val id = "c" + ++cueId
                val done = CompletableDeferred<Unit>().also { cues[id] = it }
                runtime.eyewear.sendJson(JSONObject().put("type", "practiceCue").put("id", id).put("kind", kind.name))
                withTimeoutOrNull(4000) { done.await() }
                cues.remove(id)
            } else suspendCancellableCoroutine { done: CancellableContinuation<Unit> ->
                InteractionSound.play(kind) { if (done.isActive) done.resume(Unit) }
            }
        }

        override fun mic(mode: Mic, recognize: List<String>?) {
            when (mode) {
                Mic.TURN, Mic.AUTO, Mic.LISTEN -> { phrases = recognize; synchronized(pcm) { pcm.reset() } }
                Mic.SEND -> recognize()
                Mic.OFF -> phrases = null
            }
            if (glasses) runtime.eyewear.sendJson(JSONObject().put("type", "practiceMic").put("mode", mode.name.lowercase())
                .put("stream", recognize != null || (mode == Mic.SEND && phrases != null))
                .put("answers", mode != Mic.SEND && mode != Mic.OFF && !recognize.isNullOrEmpty()))
            if (mode == Mic.SEND) phrases = null
        }

        override fun micReset() {
            synchronized(pcm) { pcm.reset() }
            if (glasses) runtime.eyewear.sendJson(JSONObject().put("type", "practiceMicReset"))
        }

        override fun step(step: Step, instruction: String) {
            this@Wizard.step = step
            this@Wizard.instruction = instruction
            prefs.edit().putString(STEP_KEY, step.name).apply()
        }

        override fun record(role: String, text: String) {
            when (role) {
                "user", "assistant" -> runtime.results.append(thread, "Practice conversation", role, text)
                "reading" -> runtime.results.append(thread, "Practice conversation", "assistant", text, GlassActionPoster)
                else -> log(text)
            }
        }

        override fun log(text: String) { this@Wizard.log(text) }

        fun close() {
            if (glasses && runtime.eyewear.identity.isNotEmpty())
                runtime.eyewear.sendJson(JSONObject().put("type", "practiceMic").put("mode", "off"))
            player?.release(); player = null
        }
    }

    /** Test hook (debuggable builds): drives the practice as the phone screen would. */
    fun demo(arg: String) {
        val (cmd, value) = arg.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        when (cmd) {
            "restart" -> restart()
            "glasses" -> useGlasses()
            "phone" -> usePhone()
            "next" -> voiceDone()
            "style" -> chooseStyle(if (value == "tap") TalkStyle.TAP else TalkStyle.HANDS_FREE)
            "start" -> startPractice()
            "from" -> Step.entries.firstOrNull { it.name == value }?.let { prefs.edit().putString(STEP_KEY, it.name).apply() }
            "repeat" -> repeat()
            "skip" -> skipStep()
            "ui" -> ui(value)
            "finish" -> finish()
        }
        log("Demo $arg → stage $stage, step $step")
    }

    private fun log(text: String) = Log.i(TAG, text)

    companion object {
        const val TAG = "MoCHI-Wizard"
        private const val DONE_KEY = "wizard_done"
        private const val STEP_KEY = "wizard_step"
        private const val THREAD_KEY = "wizard_thread"
        private const val MAX_PCM = 16000 * 2 * 30
        private val GlassActionPoster = GlassAction.Poster.label
    }
}
