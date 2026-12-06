package org.mochiapps.glasses.companion

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ComparableTimeMark
import kotlin.time.TimeSource

/*
 * Guided practice. One script teaches every control by function, with the real sounds of the system:
 * start a conversation, send, interrupt, answer yes or no, keep a conversation and close it, what the
 * Guide can do, the Visual assistant, and the phone. Each step explains, asks the learner to act, and
 * answers each attempt: a "done" sound and the next step, or a "try again" sound and what to do instead.
 *
 * The engine has no Android code. A host (Wizard) connects it to the glasses or the phone.
 */

/** How the learner talks to the Guide: the hands-free setting. */
internal enum class TalkStyle { HANDS_FREE, TAP }

internal enum class Touch { HOLD, TAP, FORWARD, BACK }

/** Sound names match InteractionSound.Kind. */
internal enum class Sound { VOICE_START, VOICE_END, THINKING, WORKING, WAITING, LISTENING, ACCEPTED, CANCELED, PRACTICE_DONE, PRACTICE_RETRY }

/**
 * The glasses microphone: OFF; TURN, a held turn that the tap ends; AUTO, a turn that a pause ends;
 * LISTEN, waiting for the wearer to start talking (hands-free); SEND, closing a held turn as sent.
 */
internal enum class Mic { OFF, TURN, AUTO, LISTEN, SEND }

internal sealed interface WizardEvent {
    data class Gesture(val touch: Touch, val voicedMs: Int = 0) : WizardEvent
    data class Speech(val kind: Kind, val voicedMs: Int = 0, val bargeIn: Boolean = false) : WizardEvent {
        enum class Kind { START, END, NO_SPEECH, DISCARD }
    }
    /** What a turn said, when the step asked to recognize it. Empty when nothing was understood. */
    data class Heard(val text: String) : WizardEvent
    /** A narration finished ([ok]) or was cut off. */
    data class Said(val id: Int, val ok: Boolean) : WizardEvent
    /** A phone screen event, such as "tab:Glasses", or "repeat". */
    data class Ui(val name: String) : WizardEvent
}

internal data class WizardCard(
    val label: String, val text: String = "", val gestures: List<Pair<Touch, String>> = emptyList(),
    val listening: Boolean = false, val checked: Boolean = false,
)

internal enum class Step(val title: String, val phone: Boolean = false) {
    WELCOME("Welcome"), START("Start a conversation"), SEND("Send your words"), INTERRUPT("Interrupt the Guide"),
    YES("Answer yes"), NO("Answer no"), KEEP("Keep talking"), CLOSE("Close a conversation"),
    SKILLS("What the Guide can do"), VISUAL("Visual assistant"),
    PHONE_TAB("Glasses tab", true), PHONE_READ("Read a poster", true), PHONE_COLLECTION("Collection", true),
    PHONE_RECENT("Recent activity", true), PHONE_PLAN("My plan", true), DONE("All set", true),
}

internal interface WizardIo {
    val events: ReceiveChannel<WizardEvent>
    fun card(card: WizardCard)
    /** Starts speaking; a [WizardEvent.Said] with the same id follows. */
    fun say(id: Int, text: String)
    /** Stops the narration at once. */
    fun hush()
    /** Plays a sound and returns when it has played. */
    suspend fun cue(sound: Sound)
    /** [recognize]: null, no recognition; empty, any words; else the phrases to listen for. */
    fun mic(mode: Mic, recognize: List<String>? = null)
    /** Counts the open turn's voice from now on, after a narration over an open microphone. */
    fun micReset()
    /** Progress for the phone screen: the step, and the instruction to show for it. */
    fun step(step: Step, instruction: String)
    fun record(role: String, text: String)
    fun log(text: String)
}

internal class WizardEngine(private val io: WizardIo, private val style: TalkStyle, private val phoneOnly: Boolean = false,
                            /** The clock that spaces sounds apart; tests pass their virtual one. */
                            private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
                            /** False while the Guide still needs an OpenAI key (or sample answers) to reply. */
                            private val guideReady: () -> Boolean = { true }) {
    private val handsFree = style == TalkStyle.HANDS_FREE
    private var sayId = 0
    /** Opening words of the next step: praise for the last one. */
    private var lead = ""

    companion object {
        const val MIN_VOICED_MS = 360
        const val IDLE_MS = 20_000L
        const val AMBIENT_MS = 3_000L
        const val HEARD_MS = 4_000L
        /** Silence between two sounds in a row, so each is heard on its own. */
        val CUE_GAP = 650.milliseconds
        val YES = listOf("yes", "yeah", "yep", "yup", "yah", "sure", "okay", "ok", "yes please", "confirm")
        // "know" is how a quick "no" is often transcribed when the words are not limited to the answers.
        val NO = listOf("no", "nope", "nah", "know", "no thanks", "cancel", "don't")
        val CLOSE = listOf("that's all", "that is all", "stop", "close", "goodbye", "bye", "i'm done", "done", "we're done", "end", "thanks that's all")
        val VISUAL = listOf("start the visual assistant", "start visual assistant", "visual assistant", "the visual assistant", "turn on the visual assistant")
        val NEXT = listOf("next", "next part", "next one", "continue", "go on", "okay", "ok", "yes")
        val AGAIN = listOf("again", "repeat", "say again", "say that again", "one more time", "go back", "back")
        val STOP = listOf("stop", "stop it", "go back", "end", "that's all", "stop the visual assistant")
        fun steps(phoneOnly: Boolean) = if (phoneOnly) Step.entries.filter { it.phone || it == Step.WELCOME } else Step.entries
        private fun words(text: String) = text.lowercase().replace(Regex("[^a-z' ]"), " ").trim().replace(Regex("\\s+"), " ")
        fun matches(text: String, phrases: List<String>): Boolean {
            val said = " " + words(text) + " "
            return phrases.any { said.contains(" " + words(it) + " ") }
        }
    }

    private sealed interface Verdict<out T> {
        data class Accept<T>(val value: T) : Verdict<T>
        data class Retry(val line: String) : Verdict<Nothing>
        object Ignore : Verdict<Nothing>
    }
    private fun <T> accept(value: T) = Verdict.Accept(value)
    private fun retry(line: String) = Verdict.Retry(line)
    private val ignore = Verdict.Ignore

    suspend fun run(from: Step = Step.WELCOME) {
        val all = steps(phoneOnly)
        val start = all.indexOf(from).coerceAtLeast(0)
        if (start > 0) lead = "Let's continue. "
        for (step in all.drop(start)) {
            io.log("Step ${step.name}")
            drain()
            lesson(step)
        }
        io.mic(Mic.OFF)
    }

    private fun drain() { while (io.events.tryReceive().isSuccess) Unit }

    private var lastCue: ComparableTimeMark? = null

    /** Plays a sound; one that follows another sound with nothing said between waits a moment first. */
    private suspend fun cue(sound: Sound) {
        lastCue?.elapsedNow()?.let { if (it < CUE_GAP) delay(CUE_GAP - it) }
        io.cue(sound)
        lastCue = clock.markNow()
    }

    private fun startSay(text: String): Int {
        lastCue = null
        val id = ++sayId
        io.log("Say #$id: $text")
        io.say(id, text)
        return id
    }

    /** Speaks [text] to the end. Actions during it are not judged. */
    private suspend fun say(text: String) {
        if (text.isBlank()) return
        val id = startSay(text)
        while (true) {
            val e = withTimeoutOrNull(60_000) { io.events.receive() } ?: return
            if (e is WizardEvent.Said && e.id == id) return
        }
    }

    private suspend fun done(praise: String) {
        cue(Sound.PRACTICE_DONE)
        lead = if (praise.isEmpty()) "" else "$praise "
    }

    private fun takeLead(): String = lead.also { lead = "" }

    /**
     * Speaks [prompt] and waits for the learner. [judge] decides each event; a retry plays the "try again"
     * sound and speaks its line. With no action for a while, [reprompt] is spoken. [ambient] plays every
     * few seconds while nothing is spoken (the Guide waiting for the learner). [narrated] runs each time a
     * narration ends, for example to stop counting its echo as the learner's voice.
     */
    private suspend fun <T> ask(
        prompt: String, reprompt: String, ambient: Sound? = null, narrated: (suspend () -> Unit)? = null,
        finished: T? = null, judge: suspend (WizardEvent) -> Verdict<T>,
    ): T {
        var current = if (prompt.isNotBlank()) startSay(prompt) else 0
        var quietMs = 0L
        var reprompts = 0
        // While the learner talks, nothing waits for them: no pulses, no reminder.
        var talking = false
        while (true) {
            val wait = when {
                current != 0 || talking -> 60_000L
                ambient != null -> AMBIENT_MS
                else -> IDLE_MS * (1 + reprompts)
            }
            val e = withTimeoutOrNull(wait) { io.events.receive() }
            if (e == null) {
                if (current != 0) { current = 0; continue }
                if (talking) { talking = false; continue }
                quietMs += wait
                if (quietMs >= IDLE_MS * (1 + reprompts)) {
                    quietMs = 0; reprompts++
                    current = startSay(reprompt)
                } else if (ambient != null) cue(ambient)
                continue
            }
            if (e is WizardEvent.Said) {
                if (e.id == current) {
                    current = 0; quietMs = 0
                    if (finished != null && e.ok) return finished
                    narrated?.invoke()
                }
                continue
            }
            if (e is WizardEvent.Ui && e.name == "repeat") {
                if (current != 0) io.hush()
                current = startSay(reprompt)
                continue
            }
            io.log("Event $e")
            if (e is WizardEvent.Speech) { talking = e.kind == WizardEvent.Speech.Kind.START; quietMs = 0 }
            when (val v = judge(e)) {
                is Verdict.Accept -> { if (current != 0) io.hush(); return v.value }
                is Verdict.Retry -> {
                    if (current != 0) io.hush()
                    cue(Sound.PRACTICE_RETRY)
                    current = startSay(v.line)
                    quietMs = 0
                }
                Verdict.Ignore -> Unit
            }
        }
    }

    private suspend fun lesson(step: Step) {
        when (step) {
            Step.WELCOME -> welcome()
            Step.START -> start(step)
            Step.SEND -> send()
            Step.INTERRUPT -> interrupt()
            Step.YES -> answer(yes = true)
            Step.NO -> answer(yes = false)
            Step.KEEP -> keep()
            Step.CLOSE -> close()
            Step.SKILLS -> skills()
            Step.VISUAL -> visual()
            // Phone only, the Glasses tab is labeled Camera.
            Step.PHONE_TAB -> phoneStep(step, if (phoneOnly) "Tap Camera at the bottom of the screen." else "Tap Glasses at the bottom of the screen.",
                if (phoneOnly) "Tap Camera at the bottom of the screen." else
                    "That's everything on your glasses. Some things are quicker on your phone. Take out your phone, open MoCHI, and tap Glasses at the bottom of the screen.",
                "tab:Glasses", "From this page, you can start things without speaking.")
            Step.PHONE_READ -> readPoster()
            Step.PHONE_COLLECTION -> phoneStep(step, "Tap Collection at the bottom of the screen.",
                "Now tap Collection at the bottom of the screen.", "tab:Collection",
                "Your Collection keeps what you save, and your People to meet list.")
            Step.PHONE_RECENT -> phoneStep(step, "Tap Recent activity.", "Now tap Recent activity.", "page:Recent activity",
                "Every conversation is kept here, including the ones you just practiced. Open one to read it, or to continue it.")
            Step.PHONE_PLAN -> phoneStep(step, "Tap My plan at the bottom of the screen.",
                "Last, tap My plan at the bottom of the screen.", "tab:My plan",
                "My plan lists the talks you add. To bring in a plan you made on the official conference website, go to Settings, then Program and plan.")
            Step.DONE -> finish()
        }
    }

    // Glasses wording ---------------------------------------------------------------------------

    private val sendHow get() = if (handsFree) "When you pause, your words are sent." else "Tap with two fingers to send."
    private fun listeningCard() = if (handsFree) WizardCard("Listening", "Pause to send.", listening = true)
        else WizardCard("Listening", "Tap with two fingers to send.", listOf(Touch.TAP to "Send", Touch.BACK to "Cancel"))
    private fun conversationCard(text: String) = if (handsFree) WizardCard("Guide", text, listening = true)
        else WizardCard("Guide", text, listOf(Touch.TAP to "Speak", Touch.BACK to "End"))

    private suspend fun welcome() {
        io.step(Step.WELCOME, "Listen on your glasses.")
        if (phoneOnly) {
            io.card(WizardCard("Practice", "Welcome"))
            say("Welcome. Let's take a short look around the app.")
            return
        }
        io.card(WizardCard("Practice", "Welcome. Every gesture uses two fingers on the touchpad."))
        say("Welcome. Let's practice using your glasses. It takes about eight minutes. " +
            "Every gesture uses two fingers on the touchpad, on the arm of your glasses. " +
            "When you get a step right, you'll hear this:")
        cue(Sound.PRACTICE_DONE)
        say("When something needs another try, you'll hear this:")
        cue(Sound.PRACTICE_RETRY)
    }

    /** Waits for the hold that opens the microphone, then opens it. */
    private suspend fun start(step: Step, prompt: String? = null, recognize: List<String>? = emptyList(), held: Boolean = true) {
        val instruction = "Hold two fingers on the touchpad until the tone."
        if (step == Step.START) io.step(step, instruction)
        io.card(WizardCard(step.title, instruction, listOf(Touch.HOLD to "Start")))
        ask(prompt ?: (takeLead() + "Your assistant is called the Guide. To start a conversation, hold two fingers on the touchpad until you hear a rising tone. Try it now."),
            "Hold two fingers on the touchpad until the tone.") { e ->
            when (e) {
                is WizardEvent.Gesture -> when (e.touch) {
                    Touch.HOLD -> accept(Unit)
                    Touch.TAP -> retry("That was a quick tap. Keep two fingers on the touchpad until the tone.")
                    else -> retry("That was a swipe. Hold two fingers still on the touchpad until the tone.")
                }
                else -> ignore
            }
        }
        openTurn(recognize, held)
    }

    /**
     * Opens the microphone with the start tone. Tap to talk always holds the turn until a tap. Hands-free
     * holds it only while an instruction is spoken over it ([held]), so the narration cannot end it;
     * [awaitMessage] then lets a pause end it.
     */
    private suspend fun openTurn(recognize: List<String>?, held: Boolean = false) {
        io.mic(if (!handsFree || held) Mic.TURN else Mic.AUTO, recognize)
        cue(Sound.VOICE_START)
        io.card(listeningCard())
    }

    private enum class Sent { SENT, CANCELED, QUIET }

    /**
     * Waits until the open turn is sent: a tap (tap to talk) or a pause (hands-free). A swipe back cancels
     * it, as in a real conversation.
     */
    private suspend fun awaitMessage(prompt: String, reprompt: String = if (handsFree) "Say something. $sendHow" else "Say something, then tap with two fingers to send.",
                                     recognize: List<String>? = emptyList()): Sent {
        var silent = 0
        var closed = false
        // The narration's echo is not the learner's voice: count from its end, and in hands-free let a pause send from then on.
        // A turn that ended on silence opens again, with the start tone, once the correction has been spoken.
        val result = ask(prompt, reprompt, narrated = {
            when {
                !handsFree -> io.micReset()
                closed -> { closed = false; io.mic(Mic.AUTO, recognize); cue(Sound.VOICE_START) }
                else -> io.mic(Mic.AUTO, recognize)
            }
        }) { e ->
            when (e) {
                is WizardEvent.Gesture -> when {
                    e.touch == Touch.BACK -> accept(Sent.CANCELED)
                    !handsFree && e.touch == Touch.TAP ->
                        if (e.voicedMs >= MIN_VOICED_MS) accept(Sent.SENT) else retry("I didn't hear anything yet. Say a few words, then tap with two fingers.")
                    !handsFree && e.touch == Touch.HOLD -> retry("The microphone is already open. Say something, then tap with two fingers to send.")
                    !handsFree -> retry("Swiping forward doesn't send. Say something, then tap with two fingers.")
                    // Hands-free: a hold or a tap sends at once, as in a real conversation.
                    e.touch == Touch.FORWARD -> retry("Just talk. $sendHow")
                    e.voicedMs >= MIN_VOICED_MS -> accept(Sent.SENT)
                    else -> retry("Say something first. $sendHow")
                }
                is WizardEvent.Speech -> when (e.kind) {
                    WizardEvent.Speech.Kind.END -> accept(Sent.SENT)
                    WizardEvent.Speech.Kind.DISCARD -> { closed = true; retry("I only heard a short sound. Say a few words, like hello.") }
                    WizardEvent.Speech.Kind.NO_SPEECH ->
                        if (++silent >= 2) accept(Sent.QUIET) else { closed = true; retry("I didn't hear anything. Say something, like hello.") }
                    WizardEvent.Speech.Kind.START -> ignore
                }
                else -> ignore
            }
        }
        when (result) {
            Sent.SENT -> {
                io.mic(Mic.SEND)
                cue(Sound.VOICE_END)
            }
            Sent.CANCELED, Sent.QUIET -> { io.mic(Mic.OFF); cue(Sound.CANCELED) }
        }
        return result
    }

    /** The learner's words, if the turn was recognized. */
    private suspend fun heard(): String = withTimeoutOrNull(HEARD_MS) {
        while (true) {
            val e = io.events.receive()
            if (e is WizardEvent.Heard) return@withTimeoutOrNull e.text
        }
        @Suppress("UNREACHABLE_CODE") ""
    } ?: ""

    /** The Guide's simulated reply: thinking, then its words. Actions during it are ignored. */
    private suspend fun reply(text: String, card: WizardCard = conversationCard(text)) {
        io.card(WizardCard("Thinking"))
        cue(Sound.THINKING)
        delay(500)
        io.card(card)
        say(text)
        io.record("assistant", text)
    }

    private suspend fun send() {
        io.step(Step.SEND, if (handsFree) "Say something. Pause to send." else "Say something, then tap with two fingers to send.")
        while (true) {
            val prompt = if (handsFree) "Great. That rising tone means the Guide is listening. Now just talk. When you pause, your words are sent. Say something, like hello."
                else "Great. That rising tone means the microphone is open. Everything you say now goes into your message, until you tap with two fingers to send it. Say something, like hello, then tap with two fingers."
            cue(Sound.PRACTICE_DONE)
            when (awaitMessage(prompt)) {
                Sent.SENT -> break
                Sent.CANCELED -> start(Step.SEND, "That swipe back canceled your message. Let's start again. Hold two fingers until the tone.")
                Sent.QUIET -> start(Step.SEND, "Listening stopped because it was quiet. Hold two fingers to try again.")
            }
        }
        io.record("user", heard().ifBlank { "Hello" })
        reply("Hello! I'm your Guide. I can help you with the conference, from the program to posters and people.")
        done("Well done. The falling tone means your message was sent, and the bubbling sound means the Guide is thinking.")
    }

    private val programReply = "Here is today's program. The opening keynote starts at nine in Hall A. At ten thirty, four paper sessions begin: " +
        "Designing for Access in Room 302, Health and Wellbeing in Room 310, Learning at Scale in Room 214, and Creative Tools in Room 120. " +
        "Lunch is at twelve thirty, followed by the poster reception in the exhibition hall from one to three. " +
        "In the afternoon there are panels on research methods and on accessibility in industry, and the day ends with the town hall at five."

    private enum class Cut { INTERRUPTED, MISSED, CLOSED, WRONG }

    private suspend fun interrupt() {
        val instruction = if (handsFree) "Start talking while the Guide talks." else "Tap with two fingers while the Guide talks."
        val how = if (handsFree) "To cut in, just start talking while it talks." else "To cut in, tap with two fingers while it talks."
        io.step(Step.INTERRUPT, instruction)
        io.card(WizardCard(Step.INTERRUPT.title, instruction, if (handsFree) emptyList() else listOf(Touch.TAP to "Interrupt")))
        say(takeLead() + if (handsFree) "The Guide may talk for a while. To cut in, just start talking. It stops and listens. Let's try. I'll ask the Guide about today's program. While it's talking, say something."
            else "The Guide may talk for a while. To cut in, tap with two fingers. It stops, and the microphone opens. Let's try. I'll ask the Guide about today's program. While it's talking, tap, say something, and then tap again to send.")
        while (true) {
            drain()
            io.card(WizardCard("Thinking"))
            cue(Sound.THINKING)
            delay(400)
            io.card(conversationCard("Today's program"))
            if (handsFree) io.mic(Mic.LISTEN, emptyList())
            var opened = false
            var wrong = ""
            val cut = ask(programReply, "", finished = Cut.MISSED) { e ->
                when (e) {
                    is WizardEvent.Gesture -> when (e.touch) {
                        Touch.BACK -> accept(Cut.CLOSED)
                        Touch.TAP -> accept(Cut.INTERRUPTED)
                        Touch.HOLD -> if (handsFree) accept(Cut.INTERRUPTED) else { wrong = "That was a hold. To cut in, tap with two fingers instead."; accept(Cut.WRONG) }
                        Touch.FORWARD -> { wrong = "That was a swipe. $how"; accept(Cut.WRONG) }
                    }
                    is WizardEvent.Speech -> if (e.kind == WizardEvent.Speech.Kind.START) { opened = true; accept(Cut.INTERRUPTED) } else ignore
                    else -> ignore
                }
            }
            if (cut != Cut.INTERRUPTED) {
                io.mic(Mic.OFF)
                if (cut == Cut.CLOSED) cue(Sound.CANCELED)
                cue(Sound.PRACTICE_RETRY)
                say(when (cut) {
                    Cut.CLOSED -> "That swipe back closed the conversation. $how Let's try again."
                    Cut.MISSED -> "The Guide finished before you cut in. $how Let's try again."
                    else -> "$wrong Let's try again."
                })
                continue
            }
            if (!opened) openTurn(emptyList()) else io.card(listeningCard())
            when (awaitMessage("")) {
                Sent.SENT -> {
                    io.record("user", heard().ifBlank { "Can I ask something?" })
                    reply("Sure. In short: the keynote is at nine, and the paper sessions start at ten thirty.")
                    done("Great. You cut in and asked something new.")
                    return
                }
                else -> {
                    cue(Sound.PRACTICE_RETRY)
                    say("That canceled your message. Let's try again.")
                }
            }
        }
    }

    private suspend fun answer(yes: Boolean) {
        val step = if (yes) Step.YES else Step.NO
        val want = if (yes) "yes" else "no"
        val gesture = if (yes) Touch.FORWARD else Touch.BACK
        val instruction = when {
            handsFree -> "Say $want."
            yes -> "Swipe forward with two fingers for yes."
            else -> "Swipe back with two fingers for no."
        }
        io.step(step, instruction)
        val intro = when {
            !yes -> "Now answer no. Here's another question."
            handsFree -> "Sometimes the Guide asks before it does something, like adding a talk to your plan. Just say yes or no. Swiping works too: forward for yes, back for no. Here's a question. Answer yes."
            else -> "Sometimes the Guide asks before it does something, like adding a talk to your plan. Swipe forward with two fingers for yes, or back for no. Here's a question. Answer yes."
        }
        io.card(WizardCard(step.title, instruction))
        say(takeLead() + intro)
        val (label, body, question) = if (yes) Triple("Add to My plan?", "Designing for Access · 10:30 · Room 302", "Designing for Access starts at ten thirty in Room 302. Add it to My plan?")
            else Triple("Save to Collection?", "Practice poster: Audio Cues for Poster Halls", "Save this poster to your Collection?")
        val controls = if (handsFree) "Say yes to confirm, or no to cancel." else "Swipe forward with two fingers to confirm, or backward with two fingers to cancel."
        io.card(if (handsFree) WizardCard(label, body, listening = true) else WizardCard(label, body, listOf(Touch.FORWARD to "Confirm", Touch.BACK to "Cancel")))
        val phrases = YES + NO
        if (handsFree) io.mic(Mic.LISTEN, phrases)
        val wrongSwipe = when {
            handsFree && yes -> "That was a swipe back, which means no. This time, say yes."
            handsFree -> "That was a swipe forward, which means yes. This time, say no."
            yes -> "That was a swipe back, which means no. This time, answer yes: swipe forward."
            else -> "That was a swipe forward, which means yes. This time, answer no: swipe back."
        }
        ask("$question $controls", if (handsFree) "Say $want." else instruction) { e ->
            when (e) {
                is WizardEvent.Gesture -> when {
                    e.touch == gesture -> accept(Unit)
                    e.touch == Touch.FORWARD || e.touch == Touch.BACK -> retry(wrongSwipe)
                    handsFree -> { io.mic(Mic.AUTO, phrases); cue(Sound.VOICE_START); ignore }
                    e.touch == Touch.TAP -> retry("Tapping doesn't answer a question. ${instruction}")
                    else -> retry("To answer, ${instruction.replaceFirstChar { it.lowercase() }}")
                }
                is WizardEvent.Speech -> { listenAgain(e, phrases); ignore }
                is WizardEvent.Heard -> {
                    io.mic(Mic.LISTEN, phrases)
                    when {
                        matches(e.text, if (yes) YES else NO) -> accept(Unit)
                        matches(e.text, if (yes) NO else YES) -> retry(if (yes) "You said no. This time, say yes." else "You said yes. This time, say no.")
                        else -> retry("I didn't catch that. Say yes or no.")
                    }
                }
                else -> ignore
            }
        }
        io.mic(Mic.OFF)
        if (yes) {
            cue(Sound.ACCEPTED)
            io.card(WizardCard("Added to My plan", "Practice only. Your plan is unchanged.", checked = true))
            io.record("event", "Practice: confirmed adding Designing for Access to My plan.")
            done("That bright chord means confirmed.")
        } else {
            cue(Sound.CANCELED)
            io.card(WizardCard("Canceled", "Nothing was saved."))
            io.record("event", "Practice: canceled saving the poster.")
            done("That low knock means canceled.")
        }
    }

    /** A spoken answer: the sent tone when it ends; a turn too short to use goes back to listening. */
    private suspend fun listenAgain(e: WizardEvent.Speech, phrases: List<String>) {
        when (e.kind) {
            WizardEvent.Speech.Kind.END -> cue(Sound.VOICE_END)
            WizardEvent.Speech.Kind.NO_SPEECH, WizardEvent.Speech.Kind.DISCARD -> io.mic(Mic.LISTEN, phrases)
            WizardEvent.Speech.Kind.START -> Unit
        }
    }

    private suspend fun keep() {
        if (handsFree) {
            // Hands-free: the conversation continues by voice alone.
            io.step(Step.KEEP, "Ask the Guide something else.")
            io.card(conversationCard("Keep talking."))
            say(takeLead() + "After the Guide answers, the conversation stays open, so it remembers what you talked about. When the Guide finishes, you'll hear this soft note:")
            cue(Sound.LISTENING)
            say("It means the Guide is listening. Just keep talking, no gesture needed. While the conversation stays open, you'll also hear two soft pulses every few seconds:")
            cue(Sound.WAITING)
            var prompt = "They mean the Guide is still here. If you stay quiet for a while, listening pauses: hold two fingers to start again. Try it now: ask the Guide something else."
            while (true) {
                io.mic(Mic.LISTEN, emptyList())
                var opened = false
                ask(prompt, "Ask the Guide something else. Just start talking.", ambient = Sound.WAITING) { e ->
                    when (e) {
                        is WizardEvent.Speech -> if (e.kind == WizardEvent.Speech.Kind.START) { opened = true; accept(Unit) } else ignore
                        is WizardEvent.Gesture -> when (e.touch) {
                            Touch.HOLD, Touch.TAP -> accept(Unit)
                            Touch.BACK -> retry("That swipe back would close the conversation. You'll practice that next. For now, just start talking.")
                            Touch.FORWARD -> retry("No gesture needed. Just start talking.")
                        }
                        else -> ignore
                    }
                }
                if (!opened) openTurn(emptyList()) else io.card(listeningCard())
                if (awaitMessage("") == Sent.SENT) break
                prompt = "Let's try again. Just start talking."
            }
            io.record("user", heard().ifBlank { "One more question." })
            reply("Sure. Anything else?")
            cue(Sound.LISTENING)
            done("Great. You kept the conversation going.")
            return
        }
        val instruction = "Tap with two fingers, say something, then tap again to send."
        io.step(Step.KEEP, instruction)
        io.card(conversationCard("Tap with two fingers to keep talking."))
        say(takeLead() + "After the Guide answers, the conversation stays open, so it remembers what you talked about. While it's open, you'll hear two soft pulses every few seconds:")
        cue(Sound.WAITING)
        var prompt = "They mean the conversation is still open, and it's your turn. To keep talking, tap with two fingers, say something, and tap again to send. Try it."
        while (true) {
            val closed = ask(prompt, "Tap with two fingers to keep talking.", ambient = Sound.WAITING) { e ->
                when (e) {
                    is WizardEvent.Gesture -> when (e.touch) {
                        Touch.TAP -> accept(false)
                        Touch.BACK -> accept(true)
                        Touch.HOLD -> retry("While a conversation is open, tap instead of holding.")
                        Touch.FORWARD -> retry("To keep talking, tap with two fingers.")
                    }
                    else -> ignore
                }
            }
            if (closed) {
                cue(Sound.CANCELED)
                cue(Sound.PRACTICE_RETRY)
                io.card(conversationCard("Tap with two fingers to keep talking."))
                prompt = "That swipe back closed the conversation. You'll practice that next. First, keep talking: tap with two fingers."
                continue
            }
            openTurn(emptyList())
            when (awaitMessage("")) {
                Sent.SENT -> {
                    io.record("user", heard().ifBlank { "One more question." })
                    reply("Sure. Anything else?")
                    done("Great.")
                    return
                }
                else -> {
                    io.card(conversationCard("Tap with two fingers to keep talking."))
                    prompt = "That canceled your message, and the conversation is still open. Tap with two fingers to try again."
                }
            }
        }
    }

    private suspend fun close() {
        val instruction = if (handsFree) "Swipe back with two fingers, or say: that's all." else "Swipe back with two fingers."
        io.step(Step.CLOSE, instruction)
        io.card(conversationCard(if (handsFree) "Swipe back, or say: that's all." else "Swipe back to close."))
        if (handsFree) io.mic(Mic.LISTEN, CLOSE)
        var prompt = takeLead() + if (handsFree) "When you're done, swipe back with two fingers to close the conversation, or say: that's all. Try it now."
            else "When you're done, swipe back with two fingers to close the conversation. Try it now."
        while (true) {
            // 0: closed by a swipe; 1: closed by voice; 2: the learner said something else.
            val how = ask(prompt, instruction, ambient = Sound.WAITING) { e ->
                when (e) {
                    is WizardEvent.Gesture -> when {
                        e.touch == Touch.BACK -> accept(0)
                        handsFree && e.touch != Touch.FORWARD -> { io.mic(Mic.AUTO, CLOSE); cue(Sound.VOICE_START); ignore }
                        else -> retry("To close, swipe back with two fingers${if (handsFree) ", or say: that's all" else ""}.")
                    }
                    is WizardEvent.Speech -> { listenAgain(e, CLOSE); ignore }
                    is WizardEvent.Heard -> when {
                        matches(e.text, CLOSE) -> accept(1)
                        e.text.isNotBlank() -> accept(2)
                        else -> { io.mic(Mic.LISTEN, CLOSE); retry("I didn't catch that. To close, say: that's all, or swipe back.") }
                    }
                    else -> ignore
                }
            }
            when (how) {
                2 -> {
                    reply("Sure.")
                    cue(Sound.LISTENING)
                    io.mic(Mic.LISTEN, CLOSE)
                    prompt = "To close the conversation, swipe back with two fingers, or say: that's all."
                    continue
                }
                1 -> reply("Okay. Talk soon.", WizardCard("Guide", "Okay. Talk soon."))
            }
            break
        }
        io.mic(Mic.OFF)
        cue(Sound.CANCELED)
        io.card(WizardCard("Practice", "Conversation closed"))
        io.record("event", "Practice: conversation closed.")
        done("Great. The conversation is closed, so the pulses stop. It's saved: later, you can ask the Guide to find it and pick up where you left off.")
    }

    private val pages = listOf(
        "The program" to "The Guide knows the whole conference program. Ask what's on now, find talks on a topic, or find where an author is presenting. It can plan your day and add talks to My plan.",
        "Reading" to "Face a poster or a slide and say: read this poster, or: what's on this slide. The Guide takes a photo and reads it to you. While it works, you'll hear this tick:",
        "Saving" to "Say: save this, to keep a reading, a talk or a note in your Collection. Say: remember this person, to add someone to People to meet. The Guide can use what you saved in later conversations.",
        "Picking up" to "Every conversation is kept. To continue one, start a new conversation and say, for example: continue our conversation about posters.",
    )

    private suspend fun skills() {
        // Hands-free stays hands-free: the tour is paced by voice, and two-finger swipes work too.
        val instruction = if (handsFree) "Say next for the next part, or again to hear it again."
            else "Swipe forward with two fingers for the next part. Swipe back with two fingers to hear it again."
        io.step(Step.SKILLS, instruction)
        val gestures = listOf(Touch.FORWARD to "Next", Touch.BACK to "Again")
        fun card(label: String, text: String) = io.card(if (handsFree) WizardCard(label, text, listening = true) else WizardCard(label, text, gestures))
        card(Step.SKILLS.title, if (handsFree) "Say next to begin." else "Swipe forward with two fingers to begin.")
        val intro = if (handsFree) "Next, a quick tour of what the Guide can do, in four parts. After each part, say next to go on, or again to hear it again. " +
            "Swiping forward or back with two fingers works too. Say next now."
            else "Next, a quick tour of what the Guide can do, in four parts. Swipe forward with two fingers to hear each part, or back with two fingers to hear a part again. Swipe forward now."
        val goOn = if (handsFree) "Say next" else "Swipe forward with two fingers"
        val phrases = NEXT + AGAIN
        if (handsFree) io.mic(Mic.LISTEN, phrases)
        var page = -1
        var prompt = takeLead() + intro
        while (true) {
            val forward = ask(prompt, if (page < 0) "$goOn to hear the first part." else "$goOn for the next part.") { e ->
                when (e) {
                    is WizardEvent.Gesture -> when (e.touch) {
                        Touch.FORWARD -> accept(true)
                        Touch.BACK -> accept(false)
                        else -> if (handsFree) { io.mic(Mic.AUTO, phrases); cue(Sound.VOICE_START); ignore }
                            else retry("That was a ${if (e.touch == Touch.TAP) "tap" else "hold"}. Swipe forward with two fingers for the next part.")
                    }
                    is WizardEvent.Speech -> { listenAgain(e, phrases); ignore }
                    is WizardEvent.Heard -> {
                        io.mic(Mic.LISTEN, phrases)
                        when {
                            matches(e.text, AGAIN) -> accept(false)
                            matches(e.text, NEXT) -> accept(true)
                            else -> retry("I didn't catch that. Say next, or again.")
                        }
                    }
                    else -> ignore
                }
            }
            if (forward) page++
            if (page >= pages.size) break
            if (page < 0) { prompt = intro; continue }
            val (title, text) = pages[page]
            card("${page + 1} of ${pages.size} · $title", text.substringBefore(". ") + ".")
            val last = page == pages.size - 1
            val next = if (last) "That's all four. $goOn to continue." else "$goOn for the next part."
            if (page == 1) {
                // The working tick belongs in this part: play it, then let the learner move on.
                say("$title. $text")
                cue(Sound.WORKING)
                prompt = next
            } else prompt = "$title. $text $next"
        }
        io.mic(Mic.OFF)
        done("Great.")
    }

    private suspend fun visual() {
        val instruction = "Hold two fingers, then say: start the Visual assistant."
        io.step(Step.VISUAL, instruction)
        io.card(WizardCard(Step.VISUAL.title, instruction, listOf(Touch.HOLD to "Start")))
        var prompt = takeLead() + "The Guide can also watch through your camera, continuously. This is called the Visual assistant. While it's on, you can ask about what's around you at any time. " +
            "Tell it what to watch for, and it speaks up on its own, for example when a poster matches your interests, or when someone you're looking for comes near. " +
            "To start it, ask the Guide. Try it now: hold two fingers, and say: start the Visual assistant."
        var misses = 0
        while (true) {
            start(Step.VISUAL, prompt, VISUAL, held = false)
            val sent = awaitMessage("", if (handsFree) "Say: start the Visual assistant." else "Say: start the Visual assistant, then tap with two fingers.", VISUAL)
            if (sent != Sent.SENT) { prompt = "Let's try again. Hold two fingers, and say: start the Visual assistant."; continue }
            val text = heard()
            io.record("user", text.ifBlank { "Start the Visual assistant." })
            if (matches(text, VISUAL) || ++misses >= 2) break
            cue(Sound.PRACTICE_RETRY)
            prompt = "I didn't catch that. Hold two fingers, and say: start the Visual assistant."
        }
        reply("Starting the Visual assistant.", WizardCard("Guide", "Starting the Visual assistant."))
        cue(Sound.WORKING)
        io.card(if (handsFree) WizardCard("Visual assistant", "Observing · Mic on", listening = true)
            else WizardCard("Visual assistant", "Observing · Mic off", listOf(Touch.TAP to "Speak", Touch.BACK to "End")))
        say(if (handsFree) "What would you like me to watch for? Say stop to go back to the Guide." else "What would you like me to watch for? Tap with two fingers to answer.")
        cue(Sound.PRACTICE_DONE)
        val stop = if (handsFree) "Say stop, or swipe back with two fingers." else "Swipe back with two fingers."
        io.step(Step.VISUAL, stop)
        if (handsFree) io.mic(Mic.LISTEN, STOP)
        ask("Great, it's on. When you're finished, ${stop.replaceFirstChar { it.lowercase() }} Try it now.", stop) { e ->
            when (e) {
                is WizardEvent.Gesture -> when {
                    e.touch == Touch.BACK -> accept(Unit)
                    !handsFree && e.touch == Touch.TAP -> retry("Tapping asks a question. To stop, swipe back with two fingers.")
                    handsFree && e.touch != Touch.FORWARD -> { io.mic(Mic.AUTO, STOP); cue(Sound.VOICE_START); ignore }
                    else -> retry("To stop, ${stop.replaceFirstChar { it.lowercase() }}")
                }
                is WizardEvent.Speech -> { listenAgain(e, STOP); ignore }
                is WizardEvent.Heard -> {
                    io.mic(Mic.LISTEN, STOP)
                    if (matches(e.text, STOP)) accept(Unit) else retry("To stop, say stop, or swipe back with two fingers.")
                }
                else -> ignore
            }
        }
        io.mic(Mic.OFF)
        cue(Sound.CANCELED)
        io.card(WizardCard("Practice", "Visual assistant stopped"))
        done("Great. You can also start it with a goal, such as: tell me about posters that match my interests, or tell me when someone I want to meet is near. " +
            "To change the goal while it's on, just say the new one.")
    }

    // Phone ---------------------------------------------------------------------------------------

    private suspend fun phoneStep(step: Step, instruction: String, prompt: String, event: String, after: String) {
        io.step(step, instruction)
        io.card(WizardCard("On your phone", instruction))
        ask(takeLead() + prompt, instruction) { e ->
            when (e) {
                is WizardEvent.Ui -> if (e.name == event) accept(Unit) else ignore
                is WizardEvent.Gesture -> retry("This part happens on your phone. $instruction")
                else -> ignore
            }
        }
        done(after)
    }

    private suspend fun readPoster() {
        val instruction = "Tap Read poster."
        io.step(Step.PHONE_READ, instruction)
        io.card(WizardCard("On your phone", instruction))
        ask(takeLead() + instruction, instruction) { e ->
            when (e) {
                is WizardEvent.Ui -> if (e.name == "action:Read poster") accept(Unit) else ignore
                is WizardEvent.Gesture -> retry("This part happens on your phone. $instruction")
                else -> ignore
            }
        }
        cue(Sound.WORKING)
        io.card(WizardCard("Reading poster"))
        delay(1200)
        val reading = "Practice poster. Audio Cues for Poster Halls, poster 12. It tests short sounds that help visitors decide which posters to stop at."
        io.record("reading", reading)
        io.card(WizardCard("Guide", reading))
        say(reading)
        done("Great. Take a look reads whatever is in front of you, and Keep watching, below it, starts the Visual assistant.")
    }

    private suspend fun finish() {
        val done = if (guideReady()) "You're all set." else "Practice done. Next, add your OpenAI key on the phone."
        io.step(Step.DONE, done)
        io.card(WizardCard("Practice", done, checked = true))
        val switch = when {
            phoneOnly -> ""
            handsFree -> "You chose hands-free conversation. To use taps instead, go to Settings, then Voice and conversation. "
            else -> "You chose tap to talk. To talk hands-free instead, go to Settings, then Voice and conversation. "
        }
        val start = when {
            !guideReady() -> "That's the practice. One step is left before the Guide can answer: on your phone, add your OpenAI key. The home screen shows how. "
            phoneOnly -> "You're all set. Use Talk to Guide whenever you need it. "
            else -> "You're all set. Hold two fingers on your glasses whenever you want the Guide. "
        }
        say(takeLead() + start + switch + "To hear the sounds again, or to repeat this practice, go to Settings.")
    }
}
