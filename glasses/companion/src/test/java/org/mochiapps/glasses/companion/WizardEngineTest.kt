package org.mochiapps.glasses.companion

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runs the whole practice against a simulated pair of glasses and a simulated learner. The learner acts
 * whenever the Guide goes quiet, as a person would after an instruction; mistakes can be scripted per step.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WizardEngineTest {
    @get:org.junit.Rule val name = org.junit.rules.TestName()

    private class FakeIo(val scope: CoroutineScope, val now: () -> Long, val handsFree: Boolean) : WizardIo {
        override val events = Channel<WizardEvent>(Channel.UNLIMITED)
        val log = mutableListOf<String>()
        var step: Step? = null
        var instruction = ""
        var card = WizardCard("")
        var mic = Mic.OFF
        var recognize: List<String>? = null
        var speaking = 0
        var spoken: String? = null
        var lastOutput = 0L
        var session = 0
        var busy = false
        /** Mistakes to make, in order, the next times the learner acts in a step. */
        val mistakes = mutableMapOf<Step, ArrayDeque<suspend FakeIo.() -> Unit>>()
        /** How many times to let the Guide's long reply finish before cutting in. */
        var missInterrupts = 0
        var interruptBy: Touch? = null
        var lazyOnce = mutableSetOf<Step>()
        var words = mutableMapOf<Step, String>()
        val records = mutableListOf<Pair<String, String>>()

        fun mistake(step: Step, action: suspend FakeIo.() -> Unit) { mistakes.getOrPut(step) { ArrayDeque() }.add(action) }

        override fun card(card: WizardCard) { this.card = card; log += "card ${card.label}${if (card.checked) " ✓" else ""}" }
        override fun say(id: Int, text: String) {
            log += "say $text"
            lastOutput = now()
            speaking = id
            if (text.startsWith("Here is today's program")) scope.launch { longReply() }
            scope.launch {
                delay(400L + 40L * text.split(" ").size)
                if (speaking == id) { speaking = 0; events.send(WizardEvent.Said(id, true)); quiet() }
            }
        }
        override fun hush() {
            log += "hush"
            if (speaking != 0) { events.trySend(WizardEvent.Said(speaking, false)); speaking = 0 }
        }
        /** When each sound started: its line in [log], and the time. */
        val cueAt = mutableListOf<Pair<Int, Long>>()
        override suspend fun cue(sound: Sound) {
            cueAt += log.size to now()
            log += "cue $sound"
            lastOutput = now()
            delay(300)
            scope.launch { quiet() }
        }
        override fun mic(mode: Mic, recognize: List<String>?) {
            log += "mic $mode"
            session++
            when (mode) {
                Mic.SEND -> { spoken?.let { if (this.recognize != null) events.trySend(WizardEvent.Heard(recognized(it))) }; mic = Mic.OFF; spoken = null }
                Mic.OFF -> { mic = Mic.OFF; spoken = null }
                Mic.LISTEN -> { mic = Mic.LISTEN; spoken = null; this.recognize = recognize }
                Mic.TURN, Mic.AUTO -> {
                    mic = mode; spoken = null; this.recognize = recognize
                    if (mode == Mic.AUTO) autoTimeout()
                }
            }
        }
        override fun micReset() { log += "micReset"; spoken = null }
        override fun step(step: Step, instruction: String) { this.step = step; this.instruction = instruction; log += "step $step: $instruction" }
        override fun record(role: String, text: String) { records += role to text }
        override fun log(text: String) {}

        private fun recognized(text: String): String {
            val phrases = recognize ?: return ""
            if (phrases.isEmpty()) return text
            return phrases.firstOrNull { WizardEngine.matches(text, listOf(it)) } ?: ""
        }

        private fun autoTimeout() {
            val mine = session
            scope.launch {
                delay(8000)
                if (session == mine && mic == Mic.AUTO && spoken == null) { mic = Mic.OFF; log += "speech NO_SPEECH"; events.send(WizardEvent.Speech(WizardEvent.Speech.Kind.NO_SPEECH)) }
            }
        }

        // The learner -------------------------------------------------------------------------------

        suspend fun touch(t: Touch) {
            val voiced = if ((mic == Mic.TURN || mic == Mic.AUTO) && spoken != null) 1200 else 0
            log += "LEARNER $t"
            events.send(WizardEvent.Gesture(t, voiced))
        }

        suspend fun speak(text: String) {
            log += "LEARNER says \"$text\" (mic $mic)"
            when (mic) {
                Mic.LISTEN -> {
                    // The glasses stop the narration and open a turn at once.
                    val bargeIn = speaking != 0
                    if (speaking != 0) { events.send(WizardEvent.Said(speaking, false)); speaking = 0 }
                    mic = Mic.AUTO; session++; spoken = text
                    events.send(WizardEvent.Speech(WizardEvent.Speech.Kind.START, 400, bargeIn))
                    endAuto()
                }
                Mic.AUTO -> { spoken = text; endAuto() }
                Mic.TURN -> spoken = text
                else -> Unit
            }
        }

        private fun endAuto() {
            val mine = session
            scope.launch {
                delay(1500)
                if (session != mine || mic != Mic.AUTO) return@launch
                val said = spoken ?: return@launch
                mic = Mic.OFF; spoken = null
                log += "speech END"
                events.send(WizardEvent.Speech(WizardEvent.Speech.Kind.END, 1200))
                if (recognize != null) events.send(WizardEvent.Heard(recognized(said)))
            }
        }

        suspend fun message(text: String) {
            speak(text)
            if (!handsFree) { delay(500); touch(Touch.TAP) }
        }

        suspend fun ui(name: String) { log += "LEARNER ui $name"; events.send(WizardEvent.Ui(name)) }

        private suspend fun longReply() {
            delay(1200)
            if (missInterrupts > 0) { missInterrupts--; return }
            when (val t = interruptBy) {
                null -> if (handsFree) speak("wait, when is lunch") else { touch(Touch.TAP); delay(1000); message("when is lunch") }
                else -> { interruptBy = null; touch(t) }
            }
        }

        /** Acts if the Guide stays quiet for a second: it is waiting for the learner. */
        private suspend fun quiet() {
            val at = now()
            delay(1000)
            if (lastOutput >= at || speaking != 0 || busy) return
            busy = true
            try { act() } finally { busy = false }
        }

        private suspend fun act() {
            val step = step ?: return
            if (lazyOnce.remove(step)) { log += "LEARNER waits"; return }
            mistakes[step]?.removeFirstOrNull()?.let { it(); return }
            val open = mic == Mic.TURN || mic == Mic.AUTO
            if (open && spoken == null) { message(words[step] ?: "hello"); return }
            when (step) {
                Step.START, Step.SEND -> if (mic == Mic.OFF) touch(Touch.HOLD)
                Step.YES -> if (handsFree) speak("yes") else touch(Touch.FORWARD)
                Step.NO -> if (handsFree) speak("no") else touch(Touch.BACK)
                Step.KEEP -> if (handsFree) speak("what about dinner") else touch(Touch.TAP)
                Step.CLOSE -> if (handsFree) speak("that's all") else touch(Touch.BACK)
                Step.SKILLS -> if (handsFree) speak("next") else touch(Touch.FORWARD)
                Step.VISUAL -> if (instruction.startsWith("Hold")) touch(Touch.HOLD) else if (handsFree) speak("stop") else touch(Touch.BACK)
                Step.PHONE_TAB -> ui("tab:Glasses")
                Step.PHONE_READ -> ui("action:Read poster")
                Step.PHONE_COLLECTION -> ui("tab:Collection")
                Step.PHONE_RECENT -> ui("page:Recent activity")
                Step.PHONE_PLAN -> ui("tab:My plan")
                else -> Unit
            }
        }
    }

    private fun TestScope.practice(style: TalkStyle, phoneOnly: Boolean = false, from: Step = Step.WELCOME, setup: FakeIo.() -> Unit = {}, ready: Boolean = true): FakeIo {
        val io = FakeIo(backgroundScope, { testScheduler.currentTime }, style == TalkStyle.HANDS_FREE)
        io.words[Step.VISUAL] = "start the visual assistant"
        io.setup()
        return io.also { fake ->
            backgroundScope.launch { } // keeps the scope in use
            fake.log += "start"
            fake.runEngine = { withTimeout(30 * 60_000) { WizardEngine(fake, style, phoneOnly, testScheduler.timeSource, guideReady = { ready }).run(from) } }
        }
    }

    private var FakeIo.runEngine: suspend () -> Unit
        get() = engines[this]!!
        set(v) { engines[this] = v }
    private val engines = mutableMapOf<FakeIo, suspend () -> Unit>()

    private fun FakeIo.text() = log.joinToString("\n")
    private fun FakeIo.count(line: String) = log.count { it == line }
    private fun FakeIo.saidAfterRetry(): List<String> = log.indices.filter { log[it] == "cue PRACTICE_RETRY" }.map { i -> log.drop(i + 1).firstOrNull { it.startsWith("say ") } ?: "" }

    /** The checks that hold on every path: each step ends with the "done" sound; each retry is explained. */
    private fun FakeIo.assertAudible(phoneOnly: Boolean = false) {
        val steps = WizardEngine.steps(phoneOnly)
        val entered = log.filter { it.startsWith("step ") }.map { it.removePrefix("step ").substringBefore(":") }.distinct()
        assertEquals(text(), steps.map { it.name }, entered)
        // Between entering one step and the next, the success sound played.
        val starts = steps.drop(1).map { s -> log.indexOfFirst { it.startsWith("step ${s.name}:") } }
        val firstPractice = if (phoneOnly) 1 else 2 // the welcome has no task; START is answered inside SEND
        for (i in firstPractice until starts.size) {
            val between = log.subList(starts[i - 1], starts[i])
            assertTrue("No success sound before ${steps[i + 1]}\n${text()}", "cue PRACTICE_DONE" in between)
        }
        saidAfterRetry().forEach { assertTrue("A retry without a spoken reason\n${text()}", it.isNotBlank()) }
        // The microphone opens with the start tone, whenever a gesture opened it.
        log.indices.filter { log[it] == "mic TURN" || (log[it] == "mic AUTO" && log.getOrNull(it - 1)?.startsWith("say ") != true) }.forEach { i ->
            if (log.getOrNull(i + 1) != "cue VOICE_START" && log.subList(0, i).lastOrNull { it.startsWith("cue") || it.startsWith("LEARNER") }?.startsWith("LEARNER") == true)
                assertTrue("Mic opened at $i without the start tone\n${text()}", false)
        }
        // Two sounds in a row, with nothing said between them, never run together.
        cueAt.zipWithNext().forEach { (a, b) ->
            if (log.subList(a.first, b.first).none { it.startsWith("say ") })
                assertTrue("${log[a.first]} and ${log[b.first]} (line ${b.first}) run together\n${text()}", b.second - (a.second + 300) >= WizardEngine.CUE_GAP.inWholeMilliseconds)
        }
        assertEquals(Mic.OFF, mic)
        assertTrue(text(), log.last { it.startsWith("say ") }.contains("all set"))
    }

    private fun runPractice(style: TalkStyle, phoneOnly: Boolean = false, from: Step = Step.WELCOME, setup: FakeIo.() -> Unit = {}, check: FakeIo.() -> Unit = {}) = runTest {
        val io = practice(style, phoneOnly, from, setup)
        io.runEngine()
        System.getProperty("wizard.log")?.let { dir -> java.io.File(dir, "${name.methodName}.log").writeText(io.text()) }
        io.check()
    }

    // Straight runs ---------------------------------------------------------------------------------

    @Test fun handsFreeStraightRun() = runPractice(TalkStyle.HANDS_FREE) {
        assertAudible()
        assertEquals(0, count("cue PRACTICE_RETRY") - 1) // the one in the welcome
        assertTrue(text(), log.any { it.contains("When you pause, your words are sent") })
        assertTrue(text(), "cue LISTENING" in log)
        // The pulses are taught, and they play while the conversation is open.
        assertTrue(text(), log.any { it.contains("two soft pulses") } && "cue WAITING" in log)
        assertTrue(text(), log.any { it.contains("the pulses stop") })
        assertTrue(text(), log.none { it.contains("tap with two fingers to send") })
        assertTrue(records.toString(), records.any { it == "user" to "start the visual assistant" })
    }

    @Test fun handsFreePulsesWhileTheConversationIsOpen() = runPractice(TalkStyle.HANDS_FREE, setup = { lazyOnce += Step.KEEP; lazyOnce += Step.CLOSE }) {
        assertAudible()
        for (step in listOf(Step.KEEP, Step.CLOSE)) {
            val from = log.indexOfFirst { it.startsWith("step ${step.name}:") }
            val to = log.indexOfFirst { it.startsWith("step ${Step.entries[step.ordinal + 1].name}:") }
            val waiting = log.subList(from, to).dropWhile { it != "LEARNER waits" }
            assertTrue("$step: the pulses play while the learner is quiet\n${text()}", "cue WAITING" in waiting)
        }
    }

    @Test fun handsFreeSkillsArePacedByVoice() = runPractice(TalkStyle.HANDS_FREE, setup = {
        mistake(Step.SKILLS) { speak("banana") }   // not understood
        mistake(Step.SKILLS) { speak("again") }    // hears the intro again
        mistake(Step.SKILLS) { touch(Touch.FORWARD) } // a two-finger swipe also works
        mistake(Step.SKILLS) { speak("say that again") }
    }) {
        assertAudible()
        val from = log.indexOfFirst { it.startsWith("step SKILLS:") }
        val to = log.indexOfFirst { it.startsWith("step VISUAL:") }
        val skills = log.subList(from, to)
        assertTrue(text(), skills.none { it.startsWith("say") && it.contains("Swipe forward with two fingers to") && !it.contains("works too") })
        assertTrue(text(), skills.any { it.contains("Say next now.") } && skills.any { it.contains("two fingers works too") })
        assertTrue(text(), "say I didn't catch that. Say next, or again." in skills)
        assertEquals(text(), 2, skills.count { it.startsWith("say The program.") })
        assertTrue(text(), skills.count { it.startsWith("say Picking up.") } == 1 && skills.last { it.startsWith("mic") } == "mic OFF")
    }

    @Test fun tapStraightRun() = runPractice(TalkStyle.TAP) {
        assertAudible()
        assertEquals(1, count("cue PRACTICE_RETRY"))
        assertTrue(text(), "cue WAITING" in log && log.any { it.contains("the conversation is still open") })
        assertTrue(text(), log.any { it.contains("until you tap with two fingers to send it") })
        assertTrue(text(), "card Added to My plan ✓" in log)
        assertTrue(text(), "cue ACCEPTED" in log && "cue CANCELED" in log && "cue VOICE_END" in log && "cue THINKING" in log && "cue WORKING" in log)
    }

    @Test fun phoneOnlyRun() = runPractice(TalkStyle.TAP, phoneOnly = true) {
        assertAudible(phoneOnly = true)
        assertTrue(text(), log.none { it.startsWith("mic TURN") || it.startsWith("mic AUTO") })
        assertTrue(text(), "step PHONE_TAB: Tap Camera at the bottom of the screen." in log)
        assertTrue(text(), log.none { it.contains("Glasses at the bottom") || it.contains("two fingers") })
    }

    @Test fun endingNamesTheMissingKey() = runTest {
        val io = practice(TalkStyle.TAP, from = Step.CLOSE, ready = false)
        io.runEngine()
        val last = io.log.last { it.startsWith("say ") }
        assertTrue(io.text(), "add your OpenAI key" in last && "all set" !in last)
    }

    @Test fun resumeStartsAtTheStep() = runPractice(TalkStyle.TAP, from = Step.CLOSE) {
        assertTrue(text(), log.first { it.startsWith("say ") }.startsWith("say Let's continue."))
        assertEquals("step CLOSE: Swipe back with two fingers.", log.first { it.startsWith("step") })
    }

    // Mistakes, tap to talk ---------------------------------------------------------------------------

    @Test fun tapWrongGesturesAreCorrected() = runPractice(TalkStyle.TAP, setup = {
        mistake(Step.START) { touch(Touch.TAP) }
        mistake(Step.START) { touch(Touch.FORWARD) }
        mistake(Step.SEND) { touch(Touch.TAP) }            // sends with nothing said
        mistake(Step.YES) { touch(Touch.BACK) }
        mistake(Step.NO) { touch(Touch.FORWARD) }
        mistake(Step.NO) { touch(Touch.TAP) }
        mistake(Step.KEEP) { touch(Touch.HOLD) }
        mistake(Step.CLOSE) { touch(Touch.FORWARD) }
        mistake(Step.SKILLS) { touch(Touch.TAP) }
        mistake(Step.PHONE_TAB) { touch(Touch.HOLD) }
    }) {
        assertAudible()
        val reasons = saidAfterRetry()
        listOf("That was a quick tap", "That was a swipe. Hold", "I didn't hear anything yet", "which means no. This time, answer yes",
            "which means yes. This time, answer no", "Tapping doesn't answer", "tap instead of holding", "To close, swipe back",
            "Swipe forward with two fingers for the next part", "This part happens on your phone").forEach { want ->
            assertTrue("Missing correction: $want\n${text()}", reasons.any { it.contains(want) })
        }
        // A "yes" swiped as "no" must not count as confirmed.
        assertEquals(1, count("card Added to My plan ✓"))
    }

    @Test fun tapCancelsAndMissedInterrupt() = runPractice(TalkStyle.TAP, setup = {
        mistake(Step.SEND) { touch(Touch.BACK) }           // cancels the open message
        missInterrupts = 1
        mistake(Step.KEEP) { touch(Touch.BACK) }           // closes instead of continuing
    }) {
        assertAudible()
        assertTrue(text(), log.any { it.contains("That swipe back canceled your message") })
        assertTrue(text(), log.any { it.contains("The Guide finished before you cut in") })
        assertTrue(text(), log.any { it.contains("That swipe back closed the conversation. You'll practice that next") })
        assertEquals(2, count("say " + "Here is today's program".let { p -> log.first { it.startsWith("say $p") }.removePrefix("say ") }))
    }

    @Test fun tapWrongInterruptGestures() = runPractice(TalkStyle.TAP, setup = { interruptBy = Touch.HOLD }) {
        assertAudible()
        assertTrue(text(), log.any { it.contains("That was a hold. To cut in, tap") })
    }

    @Test fun tapBackDuringReplyCloses() = runPractice(TalkStyle.TAP, setup = { interruptBy = Touch.BACK }) {
        assertAudible()
        assertTrue(text(), log.any { it.contains("That swipe back closed the conversation. To cut in") })
    }

    @Test fun skillsBackRepeatsAPage() = runPractice(TalkStyle.TAP, setup = {
        mistake(Step.SKILLS) { touch(Touch.FORWARD) }
        mistake(Step.SKILLS) { touch(Touch.BACK) }
    }) {
        assertAudible()
        val program = log.count { it.startsWith("say The program.") }
        assertEquals(text(), 2, program)
        assertEquals(4, log.count { it.startsWith("card ") && it.contains(" of 4 · ") }.coerceAtMost(4))
    }

    @Test fun skillsBackBeforeTheFirstPageRepeatsOnlyTheInstruction() = runPractice(TalkStyle.TAP, setup = {
        mistake(Step.SKILLS) { touch(Touch.BACK) }
    }) {
        assertAudible()
        assertEquals(text(), 1, log.count { it.startsWith("say Great. The conversation is closed") })
        assertEquals(text(), 1, log.count { it.startsWith("say Next, a quick tour") })
    }

    @Test fun idleLearnerHearsReprompt() = runPractice(TalkStyle.TAP, setup = { lazyOnce += Step.START; lazyOnce += Step.YES }) {
        assertAudible()
        assertTrue(text(), "say Hold two fingers on the touchpad until the tone." in log)
        assertTrue(text(), "say Swipe forward with two fingers for yes." in log)
    }

    @Test fun repeatButtonRepeatsInstruction() = runPractice(TalkStyle.TAP, setup = { mistake(Step.CLOSE) { ui("repeat") } }) {
        assertAudible()
        assertTrue(text(), "say Swipe back with two fingers." in log)
    }

    // Mistakes, hands-free --------------------------------------------------------------------------

    @Test fun handsFreeWrongAnswersAndSilence() = runPractice(TalkStyle.HANDS_FREE, setup = {
        mistake(Step.START) { touch(Touch.TAP) }
        mistake(Step.SEND) { log += "LEARNER silent" }     // the turn times out once
        mistake(Step.YES) { speak("no") }
        mistake(Step.YES) { speak("purple elephant") }
        mistake(Step.NO) { touch(Touch.FORWARD) }
        mistake(Step.CLOSE) { speak("tell me more") }      // keeps talking instead of closing
        mistake(Step.VISUAL) { touch(Touch.FORWARD) }
        words[Step.VISUAL] = "start visual"                // not understood the first time
    }) {
        assertAudible()
        val reasons = saidAfterRetry()
        listOf("That was a quick tap", "I didn't hear anything", "You said no. This time, say yes", "I didn't catch that. Say yes or no",
            "which means yes. This time, say no", "I didn't catch that. To close, say: that's all", "I didn't catch that. Hold two fingers").forEach { want ->
            assertTrue("Missing correction: $want\n${text()}", reasons.any { it.contains(want) })
        }
        // Every spoken answer ends with the sent tone.
        assertTrue(text(), log.indices.filter { log[it] == "speech END" }.all { i -> log.subList(i + 1, minOf(i + 4, log.size)).contains("cue VOICE_END") })
    }

    @Test fun handsFreeSwipesStillAnswer() = runPractice(TalkStyle.HANDS_FREE, setup = {
        mistake(Step.YES) { touch(Touch.FORWARD) }
        mistake(Step.NO) { touch(Touch.BACK) }
        mistake(Step.CLOSE) { touch(Touch.BACK) }
    }) {
        assertAudible()
        assertEquals(1, count("cue PRACTICE_RETRY"))
    }

    @Test fun handsFreeQuietTwiceCancels() = runPractice(TalkStyle.HANDS_FREE, setup = {
        mistake(Step.SEND) { log += "LEARNER silent" }
        mistake(Step.SEND) { log += "LEARNER silent" }
    }) {
        assertAudible()
        assertTrue(text(), log.any { it.contains("Listening stopped because it was quiet") })
    }

    @Test fun handsFreeMissedInterrupt() = runPractice(TalkStyle.HANDS_FREE, setup = { missInterrupts = 2 }) {
        assertAudible()
        assertEquals(text(), 2, log.count { it.contains("The Guide finished before you cut in. To cut in, just start talking") })
    }

    @Test fun phrases() {
        assertTrue(WizardEngine.matches("Yes, please.", WizardEngine.YES))
        assertTrue(WizardEngine.matches("ok", WizardEngine.YES))
        assertTrue(!WizardEngine.matches("not now", WizardEngine.YES))
        assertTrue(WizardEngine.matches("That's all, thanks", WizardEngine.CLOSE))
        assertTrue(WizardEngine.matches("Could you start the Visual Assistant?", WizardEngine.VISUAL))
        assertTrue(!WizardEngine.matches("start visual", WizardEngine.VISUAL))
        assertTrue(WizardEngine.matches("Stop.", WizardEngine.STOP))
    }
}
