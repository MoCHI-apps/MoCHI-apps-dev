@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.mochiapps.glasses.companion

import android.content.SharedPreferences
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray

private enum class Page(val label: String) {
    Program("My plan"), Glasses("Glasses"), Saved("Collection"), Settings("Settings"),
}
private data class Note(val name: String, val text: String)
private val sampleDates = listOf("Today", "Tomorrow", "Day 3")

@Composable
internal fun CompanionScreen(
    prefs: SharedPreferences,
    runtime: PhoneRuntime,
    pairDevice: () -> Unit,
    activeField: VoiceField?,
    micPhase: MicPhase,
    voiceMessage: String,
    dictation: Dictation?,
    eyewear: Eyewear,
    results: Results,
    localDebug: Boolean,
    changeLocalDebug: (Boolean) -> Unit,
    enablePhone:()->Unit,
    allowOverlay:()->Unit,
    findDevices: () -> Unit,
    promptQuestion: (Float) -> Unit,
    onDictate: (VoiceField) -> Unit,
    onCancelDictation: () -> Unit,
    onSpeak: (String, Float) -> Boolean,
    onStopAudio: () -> Unit,
    speaking: Boolean,
) {
    var page by rememberSaveable { mutableStateOf(Page.Program) }
    var detail by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var profileBase by remember { mutableStateOf(prefs.getString("interests", "").orEmpty()) }
    var interests by remember { mutableStateOf(profileBase) }
    var rate by rememberSaveable { mutableFloatStateOf(prefs.getFloat("rate", 1.15f)) }
    var question by rememberSaveable { mutableStateOf("") }
    val program = runtime.program
    val catalog = runtime.conference
    val dates = if(localDebug) sampleDates else catalog.schedule?.dates.orEmpty()
    var day by rememberSaveable { mutableIntStateOf(0) }
    var libraryProgramParent by rememberSaveable { mutableStateOf("") }
    var programFromBrowse by rememberSaveable { mutableStateOf(false) }
    var category by rememberSaveable { mutableStateOf("") }
    val programScroll = rememberLazyListState()
    val planScroll = rememberLazyListState()
    val byParent = remember(program) { program.filter { it.parentId != null }.groupBy { it.parentId } }
    val byId = remember(program) { program.associateBy { it.id } }
    LaunchedEffect(dates) {
        if (dates.isNotEmpty() && day !in dates.indices) day=0
    }
    LaunchedEffect(day,category,search) { programScroll.scrollToItem(0) }
    var plan by remember { mutableStateOf(prefs.getStringSet("plan", emptySet()).orEmpty().toSet()) }
    var saved by remember { mutableStateOf(prefs.getStringSet("saved", emptySet()).orEmpty().toSet()) }
    var existingNotes by remember { mutableStateOf(readNotes(prefs)) }
    val savedTurns = remember(results.revision) { results.savedTurns() }
    val people=remember(results.revision) { results.peopleToMeet() }
    var personName by rememberSaveable { mutableStateOf("") }
    var personAffiliation by rememberSaveable { mutableStateOf("") }
    val selectedPerson=people.firstOrNull { it.name==personName && it.affiliation==personAffiliation }
    val services=runtime.services
    val mode = runtime.mode
    var listExpanded by rememberSaveable { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var owner by remember { mutableStateOf("") }
    val busy = runtime.working.isNotEmpty()
    var spokenThread by rememberSaveable { mutableStateOf<String?>(null) }
    val guideStatus = when {
        runtime.session == null -> ""
        micPhase == MicPhase.Recording || runtime.manualVisualRecording -> "Listening"
        micPhase == MicPhase.Starting -> "Opening mic"
        speaking -> "Speaking"
        busy || micPhase == MicPhase.Transcribing -> "Working"
        else -> "Session open"
    }
    val guideInMotion = guideStatus.isNotEmpty() && guideStatus != "Session open"
    var typing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(activeField,micPhase,runtime.session?.id) {
        if (runtime.phoneOnly && activeField==VoiceField.Question && micPhase==MicPhase.Recording) spokenThread=runtime.session?.id
    }
    val scope = rememberCoroutineScope()
    val appContext = LocalContext.current
    val view = androidx.compose.ui.platform.LocalView.current
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    appContext.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                        val out = StringBuilder()
                        val buf = CharArray(4096)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            require(out.length+n <= 2_000_000) { "Choose a UTF-8 profile under two million characters." }
                            out.append(buf,0,n)
                        }
                        out.toString().removePrefix("\uFEFF")
                    } ?: error("Could not open the selected file.")
                }
                require(text.isNotBlank()) { "The selected file is empty." }
                fun appendDocument(current:String) = when {
                    current.isBlank() -> text
                    current.contains(text) -> current
                    else -> current+"\n\n"+text
                }
                if(interests==profileBase) {
                    val imported=appendDocument(prefs.getString("interests","").orEmpty())
                    profileBase=imported
                    interests=imported
                    prefs.edit().putString("interests",imported).apply()
                    status="Personal context imported."
                } else {
                    interests=appendDocument(interests)
                    status="Profile added to your draft. Save to keep your edits."
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status=e.message ?: "Could not import this file." }
        }
    }
    var consumed by remember { mutableStateOf<Dictation?>(null) }
    fun stop() {
        owner = ""; onCancelDictation(); onStopAudio()
    }
    fun stopByRequest() { if(runtime.session!=null) runtime.cancelInteraction() else stop() }
    val lifecycle = (LocalContext.current as androidx.activity.ComponentActivity).lifecycle
    DisposableEffect(runtime) {
        runtime.dismissScreenTask = { owner=""; status=""; typing=false }
        onDispose { runtime.dismissScreenTask=null }
    }
    fun play(key: String, text: String) {
        owner = key
        if (!onSpeak(text, rate)) { onStopAudio(); owner = ""; status = "Audio unavailable. Open Recent activity to read your result." }
    }
    fun ask(prompt: String, key: String) {
        if (prompt.isBlank() || !runtime.guideAvailable) return
        if (key=="Write" && runtime.phoneOnly && !runtime.wizard.active) {
            if (!runtime.canWriteFromHud) {
                typing=false
                status="Finish the current card first. Your draft is saved here."
                return
            }
            if (busy && runtime.session?.owner=="Guide") runtime.openComposer()
        }
        status=""; owner=key; typing=false; question=""
        runtime.execute(prompt, key)
    }
    LaunchedEffect(dictation) {
        val input = dictation ?: return@LaunchedEffect
        if (input == consumed) return@LaunchedEffect
        consumed = input
        when (input.field) {
            VoiceField.Assistant -> Unit
            VoiceField.Interests -> interests = appendText(interests, input.text)
            VoiceField.Question -> if (owner == "Dictate") ask(input.text, "Dictate")
        }
    }
    val running = mode
    fun toggleCheck(name: String) = runtime.toggleMode(name)
    fun navigate(to: String) {
        listExpanded=false
        if (runtime.session==null && owner.isNotEmpty()) stop()
        typing = false; detail = to; status = ""
        if (to == "Personal context") { profileBase=prefs.getString("interests","").orEmpty(); interests=profileBase }
    }
    fun back() { if (typing) { typing = false; return }; navigate(when {
        detail in listOf("OpenAI","Gemini Live") -> "Model services"
        detail == "Personal context" -> ""
        detail=="Person details" -> "People to meet"
        detail=="Phone shortcut" -> "Advanced"
        detail == "Interaction sounds" -> "Speech"
        detail.startsWith("recent/") -> "Recent activity"
        page == Page.Program && byId[detail]?.parentId != null -> byId[detail]?.parentId.orEmpty()
        page == Page.Program && byId[detail] != null && programFromBrowse -> "Browse sessions"
        page == Page.Saved && detail.startsWith("program/") && byId[detail.removePrefix("program/")]?.parentId != null ->
            "program/" + byId[detail.removePrefix("program/")]?.parentId
        page==Page.Saved && detail.startsWith("program/") -> libraryProgramParent
        else -> ""
    }) }
    LaunchedEffect(page, detail) { if(page!=Page.Settings || detail!="Advanced") {if(eyewear.video) eyewear.closePreview();runtime.stopPhonePreview()} }
    var overlay by remember { mutableStateOf(android.provider.Settings.canDrawOverlays(appContext)) }
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME) overlay=android.provider.Settings.canDrawOverlays(appContext)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Guided practice: setup and the glasses lessons have their own screen (WizardScreen); the phone
    // chapter happens in the app itself, with the spotlight on the control to use.
    val wizard=runtime.wizard
    val coaching=wizard.onPhonePages
    val target=when(wizard.step) {
        Step.PHONE_TAB -> "tabGlasses"; Step.PHONE_READ -> "poster"; Step.PHONE_COLLECTION -> "tabSaved"
        Step.PHONE_RECENT -> "recent"; Step.PHONE_PLAN -> "tabProgram"; else -> ""
    }
    LaunchedEffect(coaching,wizard.step) {
        if(coaching) when(wizard.step) {
            // Each step opens where its control is, so a reopened app continues at the same place.
            Step.PHONE_TAB -> {page=Page.Program;detail=""}
            Step.PHONE_READ, Step.PHONE_COLLECTION -> {page=Page.Glasses;detail=""}
            Step.PHONE_RECENT -> {page=Page.Saved;detail=""}
            Step.PHONE_PLAN -> if(page!=Page.Saved) {page=Page.Saved;detail="Recent activity"}
            else -> Unit
        }
    }
    // Practice ends on My plan, where what is left to set up is listed, even when its last steps were skipped.
    LaunchedEffect(wizard.step) { if(wizard.step==Step.DONE) {page=Page.Program;detail=""} }
    var leaveWizard by remember { mutableStateOf(false) }
    BackHandler(wizard.active || detail.isNotEmpty()) { if(wizard.active && (!coaching || detail.isEmpty())) leaveWizard=true else back() }
    if(leaveWizard) AlertDialog(onDismissRequest={leaveWizard=false},title={Text("Leave the practice?")},
        text={Text("You can practice again from Settings, Guided practice.")},
        confirmButton={TextButton(onClick={leaveWizard=false;wizard.finish()}){Text("Leave practice")}},
        dismissButton={TextButton(onClick={leaveWizard=false}){Text("Keep practicing")}})
    fun active(key: String): String = when {
        owner != key -> ""
        key == "Dictate" && micPhase != MicPhase.Idle -> when (micPhase) {
            MicPhase.Recording -> "Listening"; MicPhase.Transcribing -> "Transcribing"; else -> "Opening mic"
        }
        busy -> "Working"
        speaking -> "Playing"
        else -> ""
    }

    fun writeQuestion() {
        if (runtime.phoneOnly) runtime.preparePhoneQuestion() else runtime.openComposer()
        typing=true
    }
    val openVoicePage by rememberUpdatedState<(String)->Unit> { name ->
        if (name=="official program") {
            runtime.openOfficialVoiceProgram()
            return@rememberUpdatedState
        }
        val target=when(name){
            "glasses" -> Page.Glasses
            "Video","camera","advanced" -> Page.Settings
            "saved","collection","recent results","recent activity","people to meet" -> Page.Saved
            "settings","interests","speech","glasses connection","model services","device mode" -> Page.Settings
            else -> Page.Program
        }
        page=target
        navigate(when(name) {
            "Video","advanced","camera" -> "Advanced"
            "recent results","recent activity" -> "Recent activity"
            "people to meet" -> "People to meet"; "conference guide","write question" -> "Conference guide"
            "schedule" -> "Browse sessions"
            "interests" -> "Personal context"; "speech" -> "Speech"; "glasses connection" -> "Glasses connection"
            "device mode" -> "Glasses connection"; "model services" -> "Model services";else -> ""
        })
        if (name=="write question" && runtime.canWriteFromHud) writeQuestion()
        if(name=="Video") eyewear.startVideo()
    }
    DisposableEffect(lifecycle) {
        fun activate(){
            runtime.openPage={openVoicePage(it)}
            runtime.pendingPage?.let {runtime.pendingPage=null; openVoicePage(it)}
            plan=prefs.getStringSet("plan",emptySet()).orEmpty().toSet()
            rate=prefs.getFloat("rate",1.15f)
        }
        val listener=SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
            if(k=="plan")plan=prefs.getStringSet("plan",emptySet()).orEmpty().toSet()
            if(k=="interests" && interests==profileBase) {
                profileBase=prefs.getString("interests","").orEmpty()
                interests=profileBase
            }
            if(k=="notes") existingNotes=readNotes(prefs)
            if(k=="saved")saved=prefs.getStringSet("saved",emptySet()).orEmpty().toSet()
            if(k=="rate")rate=prefs.getFloat("rate",1.15f)
        }
        val observer=LifecycleEventObserver { _, e -> if(e==Lifecycle.Event.ON_RESUME)activate() else if(e==Lifecycle.Event.ON_PAUSE)runtime.openPage=null }
        lifecycle.addObserver(observer);prefs.registerOnSharedPreferenceChangeListener(listener)
        if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))activate()
        onDispose{runtime.openPage=null;lifecycle.removeObserver(observer);prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }

    val entryId = detail.substringAfter('/', "").substringBefore('/')
    val record = remember(entryId,results.revision) { results.record(entryId) }
    val collectionTurn=detail.substringAfter('/',"").substringAfter('/',"").toLongOrNull()
    val collectionRecord=remember(detail,runtime.wizard.active,results.revision) {
        if(page==Page.Saved && detail.startsWith("collection/") && !runtime.wizard.active)
            results.collectionRecord(entryId,collectionTurn)?.takeIf { it.saved } else null
    }
    LaunchedEffect(detail,page) {
        if(page==Page.Saved && !runtime.wizard.active) {
            if(detail=="Recent activity") results.items.take(5).forEach { runtime.refineSessionTitle(it.id) }
            else if(detail.startsWith("recent/")) runtime.refineSessionTitle(entryId)
            else if(collectionRecord!=null) runtime.refineCollectionTitle(collectionRecord.thread,collectionRecord.turn)
        }
    }
    val title = when {
        detail.isEmpty() -> when {
            page==Page.Program -> Page.Program.label
            page==Page.Glasses && runtime.phoneOnly -> "Camera"
            else -> page.label
        }
        detail == "Conference guide" && !runtime.usingGlasses -> "Talk to Guide"
        detail == "Glasses connection" || detail=="Device mode" -> "Device mode"
        detail=="Phone shortcut" -> "Phone shortcut"
        detail == "Sync program and plan" -> "Program and plan"
        detail == "Speech" -> "Voice and conversation"
        detail.startsWith("program/") || byId[detail]!=null ->
            if(byId[detail.removePrefix("program/")]?.isPresentation==true) "Presentation" else "Session"
        detail=="Person details" -> selectedPerson?.name ?: "Person details"
        detail.startsWith("note/") -> "Note"
        collectionRecord!=null -> collectionRecord.title
        entryId.isNotEmpty() -> "Conversation"
        else -> program.find { it.id == detail }?.title ?: detail
    }
    fun openOfficial(url: String) {
        runCatching { appContext.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(url))) }
            .onFailure { status="No app could open the conference program." }
    }
    val officialUrl = catalog.schedule?.event?.takeUnless { localDebug }?.let {
        "https://programs.sigchi.org/" + android.net.Uri.encode(it.shortName.lowercase()) + "/" + it.year + "/program"
    }
    val planned = remember(program,plan) { program.planSessions(plan) }
    val plannedIds = remember(planned) { planned.mapTo(hashSetOf()) { it.id } }
    val conflictingPlanIds=remember(planned) {
        planned.filter { item -> planned.any(item::overlaps) }.mapTo(hashSetOf()) { it.id }
    }
    val showProgramItem: @Composable (ProgramItem) -> Unit = { item ->
        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Top) {
                Text(item.title,Modifier.weight(1f).padding(top=4.dp).semantics { heading() },
                    style=MaterialTheme.typography.headlineSmall)
                BookmarkIcon(item.id in saved,if(item.isPresentation) "presentation" else "session") {
                    saved = if (item.id in saved) saved - item.id else saved + item.id
                    prefs.edit().putStringSet("saved", saved).apply()
                }
            }
            if(item.isPresentation) {
                val categoryWords=item.topic.lowercase().split(Regex("[^a-z0-9]+")).map { it.trimEnd('s') }
                val related=(listOf(item.track)+item.keywords).filter { label ->
                    val token=label.lowercase().trim().trimEnd('s')
                    token.isNotEmpty() && token !in categoryWords && !label.equals(item.topic,true)
                }
                ProgramTags(listOf(item.topic,item.recognition)+related)
            } else {
                Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    val day=dates.getOrNull(item.day).orEmpty()
                    val time=listOf(day,item.timeRange()).filter(String::isNotBlank).joinToString(" · ")
                    if(time.isNotBlank()) MetaLine(MochiIcons.Schedule,time)
                    if(item.place.isNotBlank()) MetaLine(MochiIcons.Room,item.place)
                    if(item.topic.isNotBlank()) MetaLine(MochiIcons.Article,item.topic)
                }
                val selected=item.id in plannedIds
                val overlaps=planned.filter(item::overlaps)
                var showConflicts by remember(item.id) { mutableStateOf(false) }
                fun savePlan(add:Boolean) {
                    plan=program.updatedPlan(plan,item.id,add)
                    prefs.edit().putStringSet("plan",plan).apply()
                    status=if(add) "Added "+item.title+" to My plan." else "Removed "+item.title+" from My plan."
                    runtime.playCue(org.mochiapps.glasses.shared.InteractionSound.Kind.ACCEPTED)
                }
                if(selected && overlaps.isNotEmpty()) Banner("Overlaps "+overlaps.joinToString(", ") { it.title }+".",tone=Tone.Warning)
                if(selected) TonalButton("In My plan · Remove",icon=MochiIcons.Check) { savePlan(false) }
                else PrimaryButton("Add to My plan",icon=MochiIcons.Add) { if(overlaps.isNotEmpty()) showConflicts=true else savePlan(true) }
                if (showConflicts) AlertDialog(
                    onDismissRequest={showConflicts=false},
                    icon={ Icon(MochiIcons.WarningAmber,null,tint=MaterialTheme.mochi.gold) },
                    title={Text("Time conflict")},
                    text={
                        Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Text("This session overlaps your plan:")
                            overlaps.forEach { other ->
                                Text(other.timeRange()+" · "+other.title,style=MaterialTheme.typography.bodyMedium)
                            }
                        }
                    },
                    confirmButton={ TextButton(onClick={showConflicts=false;savePlan(true)}) { Text("Add anyway") } },
                    dismissButton={ TextButton(onClick={showConflicts=false}) { Text("Cancel") } }
                )
            }
        }

        val children=byParent[item.id].orEmpty()
        if (children.isNotEmpty()) ListGroup("Presentations") {
            children.forEach { child ->
                ProgramRow(child,child.authors.take(3).joinToString(", ") { author -> author.substringBefore(" · ") },showTime=false) {
                    navigate(if(page==Page.Saved) "program/"+child.id else child.id)
                }
            }
        }
        if (item.authors.isNotEmpty() || item.presenters.isNotEmpty()) {
            ProgramDetailText(if(item.isPresentation) "Authors" else "Presenters",
                (item.authors+item.presenters).joinToString("\n"))
        }
        if(item.description.isNotBlank()) {
            ProgramDetailText(if(item.isPresentation) "Abstract" else "About this session",
                androidx.core.text.HtmlCompat.fromHtml(item.description, androidx.core.text.HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim())
        }
        val sessionUrl=item.officialSessionUrl.ifBlank { officialUrl.orEmpty() }
        val links=item.links.toList()+listOfNotNull((if(item.officialSessionUrl.isNotBlank()) "Open in SIGCHI Programs" else "Open official program")
            .takeIf { !item.isPresentation && sessionUrl.isNotBlank() }?.let { it to sessionUrl })
        if(links.isNotEmpty()) ListGroup("Links") {
            links.forEach { (label,url) -> ListRow(label,icon=MochiIcons.OpenInNew) { openOfficial(url) } }
        }
    }
    SpotlightHost(coaching, target, instruction = {
        TourInstruction(wizard.instruction, wizard::finish, repeat = wizard::repeat, skipStep = wizard::skipStep)
    }) {
    Box(Modifier.fillMaxSize()) {
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
        Surface(color = MaterialTheme.colorScheme.background) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 64.dp)
                .padding(start = if (detail.isEmpty()) 20.dp else 4.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (detail.isNotEmpty()) IconButton(modifier = Modifier.coachTarget("back"), onClick = { back() }) {
                    Icon(MochiIcons.ArrowBack, "Back")
                }
                Text(title, Modifier.weight(1f).padding(end = 8.dp).semantics { heading() },
                    style = when {
                        detail.isEmpty() -> MaterialTheme.typography.headlineSmall
                        collectionRecord != null -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleLarge
                    },
                    maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                val settingsPage = page == Page.Settings && detail.isNotEmpty()
                if (!runtime.usingGlasses && !wizard.active && !settingsPage) {
                    if (detail != "Conference guide") FilledTonalButton(
                        onClick = { page = Page.Program; navigate("Conference guide") },
                        contentPadding = PaddingValues(start = 14.dp, end = 16.dp),
                        modifier = Modifier.heightIn(min = 40.dp).semantics { stateDescription = guideStatus.ifEmpty { "Ready" } }
                    ) {
                        GuideMark(guideInMotion, MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(if (guideStatus.isEmpty()) "Talk to Guide" else guideStatus, maxLines = 1)
                    } else if (guideStatus.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            GuideMark(guideInMotion, MaterialTheme.colorScheme.primary)
                            Text(guideStatus, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else if (!wizard.active && !settingsPage) GuideVoiceButton(activeField, micPhase, runtime, voiceMessage, onDictate)
            }
        }
    }, snackbarHost = {
        val open = runtime.session
        if (!wizard.active && (!runtime.phoneOnly || runtime.notice.isNotEmpty()) && (open != null || runtime.notice.isNotEmpty())) {
            // The session bar follows Material's snackbar: an inverse-colored strip with text actions.
            val ink = MaterialTheme.colorScheme.inverseOnSurface
            val action = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)
            Surface(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.inverseSurface, contentColor = ink, shadowElevation = 3.dp) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val state = runtime.notice.ifEmpty {
                        when {
                            runtime.working.isNotEmpty() -> runtime.working
                            speaking -> "Playing"
                            open?.oneShot == true -> "Open for follow-up"
                            else -> runtime.visualEntry.ifBlank { open?.owner.orEmpty() }
                        }
                    }
                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = ink, strokeWidth = 2.dp)
                    else Icon(MochiIcons.GraphicEq, null, Modifier.size(20.dp))
                    Text(state, Modifier.weight(1f).padding(start = 8.dp).then(if (speaking) Modifier else Modifier.polite()),
                        style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if ((runtime.usingGlasses || runtime.phoneOnly) && !runtime.guideNeedsGlassesDecision && open?.ticket?.isNotEmpty() == true && !busy && micPhase == MicPhase.Idle)
                        TextButton(modifier = Modifier.coachTarget("remoteConfirm"), colors = action, onClick = { open?.let { runtime.confirm(it.ticket) } }) { Text("Confirm") }
                    if (open != null) TextButton(modifier = Modifier.coachTarget("remoteEnd"), colors = action, onClick = {
                        if (runtime.phoneOnly && open.hasDecision) runtime.hudEnd(open.ticket)
                        else runtime.cancelInteraction()
                    }) { Text(if(runtime.phoneOnly && open.hasDecision) "Cancel" else "End") }
                }
            }
        }
    }, bottomBar = {
        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow, tonalElevation = 0.dp) {
            Page.entries.forEach { entry ->
                NavigationBarItem(modifier=Modifier.coachTarget("tab"+entry.name), selected = page == entry,
                    enabled=!coaching || target=="tab"+entry.name, onClick = {
                        navigate(""); page=entry
                        wizard.ui("tab:"+entry.label)
                    },
                    colors = NavigationBarItemDefaults.colors(selectedIconColor = MaterialTheme.colorScheme.primary,
                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                        indicatorColor = MaterialTheme.colorScheme.secondaryContainer),
                    icon = { Icon(entry.icon(page == entry, runtime.phoneOnly), null) },
                    label = { Text(if(entry==Page.Glasses && runtime.phoneOnly) "Camera" else entry.label) })
            }
        }
    }) { padding ->
        if (page==Page.Program && detail in setOf("","Browse sessions") && !coaching) {
            val browse=detail=="Browse sessions"
            val daily=remember(program,day) { program.filter { !it.isPresentation && it.day==day } }
            val categories=remember(daily) { daily.map { it.topic }.distinct().filter(String::isNotBlank).sorted() }
            val visible=remember(daily,category,search,byParent) {
                val query=search.trim()
                daily.filter { session ->
                    (category.isEmpty() || category !in categories || session.topic==category) &&
                        (query.isEmpty() || (listOf(session)+byParent[session.id].orEmpty()).any { entry ->
                            entry.title.contains(query,true) || entry.topic.contains(query,true) ||
                                entry.authors.any { it.contains(query,true) } || entry.keywords.any { it.contains(query,true) }
                        })
                }
            }
            val listState=if(browse) programScroll else planScroll
            val panel=MaterialTheme.colorScheme.surfaceContainer
            Column(Modifier.padding(padding).imePadding().fillMaxSize()) {
            val keyReady=remember(services.revision) { services.configured("openai") }
            val needsKey=!localDebug && !keyReady
            val needsProgram=!localDebug && catalog.schedule==null
            LazyColumn(Modifier.fillMaxWidth().weight(1f),state=listState,
                contentPadding=PaddingValues(start=PagePadding,end=PagePadding,top=4.dp,bottom=24.dp)) {
                if (!browse) {
                    if (localDebug || needsKey || needsProgram) item {
                        SetupCard(if(localDebug) "Sample answers are on" else "Finish setting up",Modifier.padding(top=4.dp,bottom=24.dp)) {
                            if (localDebug) ListRow("Use the live Guide",subtitle="Add your OpenAI key. Sample answers turn off when you do.",
                                icon=MochiIcons.Key,iconTint=MaterialTheme.colorScheme.primary,chevron=true) { page=Page.Settings;navigate("OpenAI") }
                            if (needsKey) ListRow("Add your OpenAI key",subtitle="The Guide needs it to answer. The key stays on this phone.",
                                icon=MochiIcons.Key,iconTint=MaterialTheme.colorScheme.primary,chevron=true) { page=Page.Settings;navigate("OpenAI") }
                            if (needsProgram) ListRow("Choose your conference",subtitle="So the Guide knows the program and your plan.",
                                icon=MochiIcons.CalendarMonth,chevron=true) { page=Page.Settings;navigate("Sync program and plan") }
                            if (needsKey) ListRow("Try sample answers first",subtitle="Explore with built-in examples. No key needed.",
                                icon=MochiIcons.AutoAwesome) { changeLocalDebug(true) }
                        }
                    }
                    if (!runtime.phoneOnly) item {
                        ListGroup(modifier=Modifier.padding(bottom=12.dp)) {
                            ListRow("Conference guide",subtitle="Today’s briefing and questions",icon=MochiIcons.AutoAwesome,
                                iconTint=MaterialTheme.colorScheme.primary,chevron=true) { navigate("Conference guide") }
                        }
                    }
                    item {
                        Row(Modifier.fillMaxWidth().padding(start=4.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(if(localDebug) "Sample conference" else catalog.schedule?.event?.name ?: "Planned sessions",
                                    Modifier.semantics { heading() },style=MaterialTheme.typography.titleMedium)
                                if(planned.isNotEmpty()) Text(if(planned.size==1) "1 session planned" else "${planned.size} sessions planned",
                                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(enabled=program.isNotEmpty(),onClick={navigate("Browse sessions")}) {
                                Icon(MochiIcons.Search,null,Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Browse sessions")
                            }
                        }
                    }
                    if (planned.isEmpty()) item {
                        // Importing needs a SIGCHI sign-in, which only builds with a SIGCHI client ID offer.
                        if(catalog.configured) EmptyState(MochiIcons.CalendarMonth,"Your plan is empty","Import your SIGCHI schedule, or ask the Guide to help plan your day.",
                            primary="Ask Guide" to { navigate("Conference guide");writeQuestion() },
                            secondary="Import plan" to { page=Page.Settings;navigate("Sync program and plan") },enabled=runtime.guideAvailable)
                        else EmptyState(MochiIcons.CalendarMonth,"Your plan is empty","Ask the Guide to help plan your day, or add sessions from Browse sessions.",
                            primary="Ask Guide" to { navigate("Conference guide");writeQuestion() },enabled=runtime.guideAvailable)
                    }
                    if(conflictingPlanIds.isNotEmpty()) item {
                        Banner("Some sessions overlap. Open a marked session to review it.",Modifier.padding(bottom=4.dp),tone=Tone.Warning)
                    }
                    for ((dateIndex,entries) in planned.groupBy { it.day }) {
                        item { SectionLabel(dates.getOrNull(dateIndex).orEmpty(),Modifier.padding(top=if(dateIndex==planned.first().day) 4.dp else 16.dp,bottom=6.dp)) }
                        itemsIndexed(entries,key={_,it->it.id}) { index,entry ->
                            Surface(Modifier.padding(bottom=2.dp),shape=panelItemShape(index,entries.size),color=panel,border=panelBorder()) {
                                ProgramRow(entry,subtitle=entry.place,showTime=true,conflict=entry.id in conflictingPlanIds) {
                                    programFromBrowse=false;navigate(entry.id)
                                }
                            }
                        }
                    }
                    if(officialUrl!=null) item {
                        Box(Modifier.fillMaxWidth().padding(top=12.dp),contentAlignment=Alignment.Center) {
                            TextButton(onClick={openOfficial(officialUrl)},
                                colors=ButtonDefaults.textButtonColors(contentColor=MaterialTheme.colorScheme.onSurfaceVariant)) {
                                Text("Full program on programs.sigchi.org",style=MaterialTheme.typography.labelLarge)
                                Spacer(Modifier.width(6.dp)); Icon(MochiIcons.OpenInNew,null,Modifier.size(16.dp))
                            }
                        }
                    }
                } else {
                    item {
                        Column(Modifier.fillMaxWidth().padding(bottom=12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            ScheduleSearch(search,{search=it})
                            ScheduleFilters(dates.indices.toList(),day,{ dates[it] }) { day=it;category="" }
                            if(categories.size>1) ScheduleFilters(listOf("")+categories,category,{ it.ifBlank { "All topics" } }) { category=it }
                        }
                    }
                    if (visible.isEmpty()) item {
                        EmptyState(MochiIcons.Search,"No matching sessions","Try another day, topic or search.")
                    }
                    itemsIndexed(visible,key={_,it->it.id}) { index,entry ->
                        Surface(Modifier.padding(bottom=2.dp),shape=panelItemShape(index,visible.size),color=panel,border=panelBorder()) {
                            ProgramRow(entry,subtitle=entry.place,showTime=true) {
                                programFromBrowse=true;navigate(entry.id)
                            }
                        }
                    }
                }
                if(running.isNotEmpty()) item { TonalButton("Stop "+running.lowercase(),Modifier.padding(top=16.dp),icon=MochiIcons.Stop) { toggleCheck(running) } }
            }
            }
        } else key(page, detail) {
            val conversation = record?.takeIf { page==Page.Saved && collectionRecord==null &&
                (detail.startsWith("recent/") || detail.startsWith("collection/") && coaching) }
            val scroll = rememberScrollState()
            val turns = remember(conversation?.id, results.revision) { conversation?.let { results.turns(it.id) }.orEmpty() }
            val openedReading = rememberSaveable(detail) {
                detail.substringAfter('/', "").substringAfter('/', "").toLongOrNull()
                    ?: savedTurns.firstOrNull { conversation != null && detail.startsWith("collection/") && !conversation.pinned && it.thread == conversation.id }?.id ?: 0L
            }.takeIf { it > 0 }
            var readingPosition by remember(conversation?.id,openedReading) { mutableStateOf<Int?>(null) }
            if(conversation!=null) LaunchedEffect(conversation.id,openedReading) {
                androidx.compose.runtime.snapshotFlow { scroll.maxValue }.first { it!=Int.MAX_VALUE }
                if(openedReading!=null && turns.any { it.id==openedReading }) {
                    val position=androidx.compose.runtime.snapshotFlow { readingPosition }.first { it!=null } ?: 0
                    scroll.scrollTo(position.coerceIn(0,scroll.maxValue))
                } else scroll.scrollTo(scroll.maxValue)
            }
            Column(Modifier.padding(padding).fillMaxSize()) {
            if (conversation != null) Box(Modifier.tourVisible(!coaching).padding(horizontal = 16.dp, vertical = 6.dp)) {
                ConversationHeader(conversation, turns.firstOrNull { it.id == openedReading }, results, coaching,
                    onSaved=runtime::refineCollectionTitle) {
                    runtime.removeResult(conversation.id); back()
                }
            }
            Column(Modifier.tourVisible(!coaching || target in setOf("poster","recent"))
                .imePadding().fillMaxSize().verticalScroll(scroll)
                .padding(start = PagePadding, end = PagePadding, top = 4.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (detail in setOf("Device mode","Glasses connection")) {
                    ListGroup("Use MoCHI with",Modifier.coachTarget("device")) {
                        Column(Modifier.selectableGroup()) {
                            RadioRow("Glasses",!runtime.phoneOnly,"The Guide speaks and listens on your glasses") {
                                runtime.selectDevice(false)
                                navigate("Device mode")
                            }
                            RadioRow("Phone only",runtime.phoneOnly,"Use the phone’s camera, microphone and speaker") {
                                runtime.selectDevice(true)
                                enablePhone()
                            }
                        }
                    }
                    if(runtime.phoneOnly) ListGroup("Permissions") {
                        Box(Modifier.coachTarget("media")) {
                            val allowed=runtime.handset!=null
                            ListRow("Camera and microphone",subtitle=if(allowed) "Allowed" else "Needed to see and hear for the Guide",
                                icon=MochiIcons.CameraAlt,trailing={ PermissionState(allowed) },onClick=if(allowed) null else enablePhone)
                        }
                        Box(Modifier.coachTarget("overlay")) {
                            ListRow("Guide card over other apps",subtitle=if(overlay) "Allowed" else "Keep the Guide on screen while you use other apps",
                                icon=MochiIcons.Smartphone,trailing={ PermissionState(overlay) },onClick=if(overlay) null else allowOverlay)
                        }
                    } else Box(Modifier.coachTarget("link")) {
                        Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        LinkTroubleBanner(eyewear)
                        ListGroup("Glasses") {
                            val connected=eyewear.identity.isNotEmpty()
                            val connecting=eyewear.status in setOf("Connecting…","Reconnecting…","Waiting for glasses")
                            ListRow(if (connected) eyewear.identity else eyewear.status,Modifier.polite(),
                                subtitle=if (connected) "Connected over Bluetooth" else "Choose paired glasses",
                                icon=MochiIcons.Glasses,iconTint=if(connected) MaterialTheme.mochi.saved else MaterialTheme.colorScheme.onSurfaceVariant,
                                trailing=if(connecting) {{ CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp) }} else null)
                            if (connected) {
                                ListRow("Disconnect",icon=MochiIcons.Close,onClick=eyewear::disconnect)
                            } else {
                                if(connecting) ListRow("Cancel connection",icon=MochiIcons.Close,onClick=eyewear::disconnect)
                                ListRow(if(listExpanded) "Hide paired glasses" else "Show paired glasses",icon=MochiIcons.Bluetooth,
                                    trailing={ Icon(MochiIcons.ExpandMore,null,Modifier.size(20.dp).graphicsLayer { rotationZ=if(listExpanded) 180f else 0f },
                                        tint=MaterialTheme.colorScheme.onSurfaceVariant) }) {
                                    listExpanded=!listExpanded
                                    if (listExpanded) findDevices()
                                }
                                if(listExpanded) {
                                    val devices=eyewear.choices
                                    if(eyewear.needsNearby) NearbyPermission(eyewear,findDevices)
                                    else if(devices.isEmpty()) PanelText("No paired glasses yet. Pair them in Bluetooth settings first.")
                                    devices.forEach { device ->
                                        ListRow(device.name ?: "Glasses",subtitle="Ends in "+device.address.takeLast(5),
                                            leading={ Spacer(Modifier.width(24.dp)) }) {
                                            eyewear.connect(device);listExpanded=false
                                        }
                                    }
                                }
                                ListRow("Pair new glasses",subtitle="Opens Bluetooth settings",icon=MochiIcons.Add,onClick=pairDevice)
                            }
                        }
                        }
                    }
                } else when (page) {
                    Page.Program -> when (detail) {
                        "" -> {
                            ListGroup(modifier=Modifier.coachTarget("conference")) {
                                ListRow("Conference guide",subtitle="Today’s briefing and questions",icon=MochiIcons.AutoAwesome,
                                    iconTint=MaterialTheme.colorScheme.primary,chevron=true) { navigate("Conference guide") }
                            }
                        }
                        "Conference guide" -> {
                            if (runtime.phoneOnly) {
                                val recording = activeField in setOf(VoiceField.Assistant,VoiceField.Question) &&
                                    micPhase in setOf(MicPhase.Starting,MicPhase.Recording)
                                val stopThread = recording || (spokenThread != null && spokenThread == runtime.session?.id)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                    FilledTonalButton(onClick={writeQuestion()},enabled=runtime.canWriteFromHud,
                                        modifier=Modifier.weight(1f).heightIn(min=56.dp)) {
                                        Icon(MochiIcons.Edit,null,Modifier.size(20.dp))
                                        Spacer(Modifier.width(8.dp)); Text("Write")
                                    }
                                    Button(onClick={
                                        if(stopThread) { runtime.cancelInteraction(); spokenThread=null }
                                        else { status="";owner="Dictate";promptQuestion(rate);spokenThread=runtime.session?.id }
                                    },modifier=Modifier.weight(1f).heightIn(min=56.dp),
                                        enabled=stopThread || (micPhase==MicPhase.Idle && runtime.session?.hasDecision!=true)) {
                                        if (stopThread && guideInMotion)
                                            CircularProgressIndicator(Modifier.size(18.dp),color=MaterialTheme.colorScheme.onPrimary,strokeWidth=2.dp)
                                        else Icon(if(stopThread) MochiIcons.Stop else MochiIcons.Mic,null,Modifier.size(20.dp))
                                        Spacer(Modifier.width(8.dp)); Text(if(stopThread) "End session" else "Speak")
                                    }
                                }
                                ListGroup("Quick access") {
                                    val enabled = !recording && runtime.session?.hasDecision!=true && !runtime.nativeVisualRunning
                                    ActionRow("Today’s briefing",active("Briefing"),MochiIcons.EventNote,enabled=enabled) {
                                        if (active("Briefing").isNotEmpty()) runtime.cancelInteraction()
                                        else ask("Brief me on today's conference program.", "Briefing")
                                    }
                                    ActionRow("Plan my next hour",active("Plan"),MochiIcons.Schedule,enabled=enabled) {
                                        if (active("Plan").isNotEmpty()) runtime.cancelInteraction()
                                        else ask("Suggest a plan for my next hour at the conference using my schedule and preferences.", "Plan")
                                    }
                                }
                            } else ListGroup("Ask the Guide") {
                                ActionRow("Get today’s briefing", active("Briefing"),MochiIcons.EventNote,Modifier.tourVisible(!coaching),enabled=runtime.guideAvailable) {
                                    if (active("Briefing").isNotEmpty()) stopByRequest() else ask("Brief me on today's conference program.", "Briefing")
                                }
                                ActionRow(if(runtime.manualVisualRecording || micPhase==MicPhase.Recording && activeField==VoiceField.Question) "Finish and send" else "Speak a question",
                                    active("Dictate"),MochiIcons.Mic,Modifier.tourVisible(!coaching),enabled=runtime.guideAvailable) {
                                    if(!runtime.usingGlasses) {
                                        status=""; owner="Dictate"; promptQuestion(rate)
                                    } else if (active("Dictate").isNotEmpty()) {
                                        if (micPhase == MicPhase.Recording) onDictate(VoiceField.Question) else stop()
                                    } else { stop(); status = ""; owner = "Dictate"; promptQuestion(rate) }
                                }
                                ActionRow("Write a question", active("Write"),MochiIcons.Edit,Modifier.coachTarget("write"),enabled=runtime.guideAvailable) {
                                    runtime.openComposer(); typing = true
                                }
                            }
                            if (localDebug) Banner("Sample answers are on: the Guide replies with built-in examples. Add your OpenAI key in Settings, Model services, to use the live Guide.")
                            if(!runtime.usingGlasses && !runtime.phoneOnly) {
                                val open=runtime.session
                                val reply=open?.card.orEmpty()
                                if(reply.isNotBlank() && open?.hasDecision==false) ListGroup("Guide reply") { PanelText(reply,muted=false,style=MaterialTheme.typography.bodyLarge) }
                                if(voiceMessage.isNotBlank() && voiceMessage!=reply && open!=null && !open.hasDecision)
                                    Text(voiceMessage,Modifier.polite(),color=MaterialTheme.colorScheme.onSurfaceVariant)
                            } else if (!runtime.phoneOnly && activeField == VoiceField.Question && voiceMessage.isNotBlank() && !speaking && !busy)
                                Text(voiceMessage, Modifier.polite(),color=MaterialTheme.colorScheme.onSurfaceVariant)
                            if (typing) QuestionEditor(question, { question = it }, { typing = false }) { ask(question.trim(), "Write") }
                        }
                        else -> program.find { it.id == detail }?.let { showProgramItem(it) }
                    }
                    Page.Glasses -> {
                        TourRegion(!coaching) {
                            val connected=runtime.phoneOnly || eyewear.identity.isNotEmpty()
                            Surface(Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.large,color=MaterialTheme.colorScheme.surfaceContainer,border=panelBorder()) {
                                if(runtime.phoneOnly) ListRow("Phone camera",subtitle=if(runtime.cameraReady) "Using the back camera" else "Camera and microphone are off",
                                    leading={ DeviceBadge(MochiIcons.Smartphone,runtime.cameraReady) },chevron=true) { navigate("Device mode") }
                                else ListRow(eyewear.identity.ifEmpty { if (eyewear.reconnecting) eyewear.peer.ifEmpty { "Glasses" } else "No glasses connected" },
                                    subtitle=if (eyewear.reconnecting) eyewear.status else if (!connected) "Tap to connect your glasses" else eyewear.battery.takeIf { it in 0..100 }?.let { "Connected · battery $it%" } ?: "Connected",
                                    leading={ DeviceBadge(MochiIcons.Glasses,connected) },chevron=true) { navigate("Glasses connection") }
                            }
                            if(runtime.phoneOnly && !runtime.cameraReady)
                                Banner("Allow the camera and microphone so the Guide can see and hear.",tone=Tone.Warning,
                                    action="Allow access" to enablePhone)
                            if(!runtime.phoneOnly) LinkTroubleBanner(eyewear)
                        }
                        // The camera works two ways: one look, or the Visual assistant watching with a goal.
                        LookCard(runtime::captureState,enabled=runtime.canTakePhoto || coaching,coaching=coaching) { action ->
                            if (!runtime.singleCapture(action)) view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        }
                        TourRegion(!coaching) {
                            val active = runtime.visualEntry
                            val available = !eyewear.video && runtime.cameraReady
                            VisualAssistantCard(active, runtime.session?.task.orEmpty().takeIf { active.isNotEmpty() }.orEmpty(), available, running, coaching,
                                toggle=::toggleCheck, start=runtime::startVisual)
                        }
                    }
                    Page.Saved -> when {
                        detail.isEmpty() || detail == "Collection" -> {
                            ListGroup {
                                Box(Modifier.coachTarget("recent")) {
                                    ListRow("Recent activity",subtitle=countLabel(results.items.size,"conversation"),icon=MochiIcons.History,chevron=true) {
                                        navigate("Recent activity");wizard.ui("page:Recent activity")
                                    }
                                }
                                TourRegion(!coaching) {
                                    ListRow("People to meet",subtitle=if(people.isEmpty()) "Names, notes and photos" else countLabel(people.size,"person","people"),
                                        icon=MochiIcons.Groups,chevron=true) { navigate("People to meet") }
                                }
                            }
                            val sessions=results.savedSessions()
                            val programSaved=program.filter { it.id in saved }
                            if (sessions.isEmpty() && savedTurns.isEmpty() && programSaved.isEmpty() && existingNotes.isEmpty())
                                Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                    SectionLabel("Saved")
                                    EmptyState(MochiIcons.BookmarkBorder,"Nothing saved yet","Bookmark a Guide reply, a conversation or a session to keep it here.")
                                }
                            else ListGroup("Saved") {
                                TourRegion(!coaching) {
                                    sessions.forEach { item ->
                                        val entry=results.collectionRecord(item.id,null)
                                        ListRow(entry?.title ?: item.title,subtitle=entry?.note?.ifBlank { results.savedSessionLabel(item)+" · "+item.stamp }.orEmpty(),
                                            icon=MochiIcons.Forum,subtitleLines=2) { navigate("collection/"+item.id) }
                                    }
                                }
                                savedTurns.forEach { item ->
                                    TourRegion(!coaching) {
                                        ListRow(item.title,subtitle=preview(item.note.ifBlank { item.text }),icon=MochiIcons.Bookmark,
                                            iconTint=MaterialTheme.colorScheme.primary,subtitleLines=2) {
                                            navigate("collection/"+item.thread+"/"+item.id)
                                        }
                                    }
                                }
                                TourRegion(!coaching) {
                                    programSaved.forEach { item ->
                                        ListRow(item.title,subtitle=listOf(dates.getOrNull(item.day).orEmpty(),item.time,item.place).filter(String::isNotBlank).joinToString(" · "),
                                            icon=MochiIcons.EventNote,subtitleLines=2) { libraryProgramParent="";navigate("program/"+item.id) }
                                    }
                                    existingNotes.forEachIndexed { index, note ->
                                        ListRow(note.name,subtitle=preview(note.text),icon=MochiIcons.EditNote,subtitleLines=2) { navigate("note/"+index) }
                                    }
                                }
                            }
                        }
                        detail=="People to meet" -> {
                            PeopleToMeet(people,runtime.canTakePhoto,
                                onLook={runtime.singleCapture(GlassAction.Person)},
                                onOpen={ person ->
                                    personName=person.name;personAffiliation=person.affiliation;navigate("Person details")
                                })
                        }
                        detail=="Person details" -> selectedPerson?.let { person ->
                            PersonDetail(person,results,onRemove={results.removePerson(person);navigate("People to meet")},
                                onSource={ thread -> navigate("recent/"+thread+"/"+person.sourceTurn) },
                                onProgram=if(byId[person.sessionId]!=null) ({
                                    libraryProgramParent="Person details";navigate("program/"+person.sessionId)
                                }) else null)
                        }
                        detail.startsWith("program/") -> program.firstOrNull { it.id == detail.removePrefix("program/") }?.let { showProgramItem(it) }
                        detail.startsWith("note/") -> existingNotes.getOrNull(entryId.toIntOrNull() ?: -1)?.let { note ->
                            var deleting by remember { mutableStateOf(false) }
                            ListGroup(note.name) { PanelText(note.text,muted=false,style=MaterialTheme.typography.bodyLarge) }
                            TextButton(onClick={ deleting=true }) {
                                Icon(MochiIcons.DeleteOutline,null,Modifier.size(18.dp),tint=MaterialTheme.colorScheme.error)
                                Spacer(Modifier.width(8.dp)); Text("Delete note",color=MaterialTheme.colorScheme.error)
                            }
                            if(deleting) AlertDialog(onDismissRequest={deleting=false},title={Text("Delete this note?")},
                                confirmButton={TextButton(onClick={
                                    deleting=false
                                    val notes=JSONArray(prefs.getString("notes","[]"))
                                    notes.remove(entryId.toInt())
                                    prefs.edit().putString("notes",notes.toString()).apply()
                                    navigate("Collection")
                                }){Text("Delete")}},
                                dismissButton={TextButton(onClick={deleting=false}){Text("Cancel")}})
                        }
                        collectionRecord!=null -> {
                            val entry=collectionRecord
                            CollectionDetail(entry,results,
                                onNotesSaved={ runtime.refineCollectionTitle(entry.thread,entry.turn) },
                                onRemoved={ navigate("Collection") },
                                onDiscover={ navigate("recent/"+entry.thread+(entry.turn?.let { "/$it" } ?: "")) })
                            if(runtime.session!=null) Spacer(Modifier.height(60.dp))
                        }
                        conversation!=null -> {
                            ConversationDetail(conversation,turns,openedReading,detail.startsWith("recent/"),results,
                                onResume={runtime.openResult(conversation.id)},onSaved=runtime::refineCollectionTitle,
                                onReadingPosition={readingPosition=it},onPeople={turn -> runtime.choosePeopleFrom(conversation.id,turn)})
                        }
                        detail == "Recent activity" -> {
                            if (results.items.isEmpty()) EmptyState(MochiIcons.History,"No conversations yet","Your conversations with the Guide and your captures appear here.")
                            results.items.groupBy { dayLabel(it.time) }.forEach { (day,items) ->
                                ListGroup(day) {
                                    items.forEach { item ->
                                        ListRow(item.title,subtitle=item.action+" · "+timeLabel(item.time),icon=activityIcon(item.action),subtitleLines=1) {
                                            navigate("recent/"+item.id)
                                        }
                                    }
                                }
                            }
                        }
                        else -> EmptyState(MochiIcons.History,"Not found","This item is no longer in your history.")
                    }
                    Page.Settings -> when (detail) {
                        "" -> {
                            ListGroup("Conference") {
                                ListRow("Program and plan",subtitle=if (localDebug) "Sample program" else catalog.schedule?.event?.name ?: "Choose a conference",
                                    icon=MochiIcons.CalendarMonth,chevron=true) { navigate("Sync program and plan") }
                            }
                            ListGroup("You") {
                                ListRow("Personal context",subtitle="What the Guide knows about your interests",icon=MochiIcons.Person,chevron=true) { navigate("Personal context") }
                                ListRow("Reply language",subtitle=services.primaryLanguage.label,icon=MochiIcons.Translate,chevron=true) { navigate("Reply language") }
                            }
                            ListGroup("Guide") {
                                ListRow("Voice and conversation",subtitle=if(runtime.handsFreePreference) "Hands-free" else "Tap to talk",
                                    icon=MochiIcons.RecordVoiceOver,chevron=true) { navigate("Speech") }
                                ListRow("Guided practice",subtitle="Learn the gestures and sounds, hands-on",icon=MochiIcons.School,chevron=true) { runtime.wizard.restart() }
                            }
                            ListGroup("Device") {
                                ListRow("Device mode",subtitle=if(runtime.phoneOnly) "Phone only" else eyewear.identity.ifEmpty { "Glasses · "+eyewear.status },
                                    icon=if(runtime.phoneOnly) MochiIcons.Smartphone else MochiIcons.Glasses,chevron=true) { navigate("Device mode") }
                                ListRow("Model services",subtitle="The Guide and the Visual assistant",icon=MochiIcons.Cloud,chevron=true) { navigate("Model services") }
                                ListRow("Advanced",subtitle="Camera, capture and debugging",icon=MochiIcons.Tune,chevron=true) { navigate("Advanced") }
                            }
                            ListGroup("App") {
                                ListRow("Appearance",subtitle=Look.appearance.label+if(Look.highContrast) " · High contrast" else "",
                                    icon=MochiIcons.Palette,chevron=true) { navigate("Appearance") }
                                ListRow("Data and storage",subtitle="Export or clear conversations and Collection",icon=MochiIcons.Storage,chevron=true) { navigate("Data and storage") }
                                ListRow("Open-source licenses",subtitle="GNU AGPL 3.0 and included software",icon=MochiIcons.Info,chevron=true) { navigate("Open-source licenses") }
                            }
                            AboutFooter()
                        }
                        "Open-source licenses" -> OpenSourceLicenses()
                        "Appearance" -> {
                            ListGroup("Theme") {
                                Column(Modifier.selectableGroup()) {
                                    Appearance.entries.forEach { choice -> RadioRow(choice.label,Look.appearance==choice) { Look.choose(choice) } }
                                }
                            }
                            ListGroup("Accessibility",footer="Text size follows your phone’s font size setting.") {
                                SwitchRow("High contrast","Pure black or white backgrounds, stronger outlines",Look.highContrast,MochiIcons.Contrast) { Look.contrast(it) }
                            }
                        }
                        "Data and storage" -> {
                            LibrarySettings(results,program,onClear={collection ->
                                if(!collection && runtime.session!=null) runtime.endSession()
                                results.clearLibrary(collection)
                            },onStatus={status=it})
                            ListGroup("Photos") {
                                var textOnly by remember { mutableStateOf(prefs.getBoolean("text_only", false)) }
                                SwitchRow("Text-only history", "Keep the text of new visual readings without their photos", textOnly, MochiIcons.Image) { enabled ->
                                    textOnly = enabled
                                    prefs.edit().putBoolean("text_only", enabled).apply()
                                }
                            }
                        }
                        "Phone shortcut" -> ListGroup("Talk to Guide from anywhere") {
                            PanelText("Assign Talk to Guide to an Android accessibility shortcut, or use it from the phone controls notification.")
                            ListRow("Accessibility settings",icon=MochiIcons.OpenInNew) { appContext.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        }
                        "Advanced" -> {
                            ListGroup("Controls") { ListRow("Phone shortcut",subtitle="Open the Guide card from another app",icon=MochiIcons.Smartphone,chevron=true) { navigate("Phone shortcut") } }
                            ListGroup("Camera") {
                                if(runtime.phoneOnly) {
                                    ActionRow("Live video",if(runtime.phonePreview) "On" else "",MochiIcons.Videocam,enabled=runtime.cameraReady && running.isEmpty() && !busy) {
                                        if(runtime.phonePreview) runtime.stopPhonePreview() else runtime.startPhonePreview()
                                    }
                                    runtime.previewFrame?.let { Image(it.asImageBitmap(),"Phone camera preview",Modifier.padding(horizontal=16.dp,vertical=8.dp).fillMaxWidth().heightIn(max=250.dp)) }
                                } else {
                                    ActionRow("Live video", if (eyewear.video) "On" else "",MochiIcons.Videocam, enabled = eyewear.identity.isNotEmpty() && running.isEmpty() && !busy) { if (eyewear.video) eyewear.closePreview() else eyewear.startVideo() }
                                    if (eyewear.identity.isEmpty()) PanelText("Connect glasses to preview the camera.")
                                    if (eyewear.video) Box(Modifier.padding(horizontal=16.dp,vertical=8.dp)) { NativePreview(eyewear) }
                                    if (eyewear.videoStatus.isNotEmpty()) PanelText(eyewear.videoStatus, Modifier.polite())
                                }
                            }
                            ListGroup("Glasses capture") {
                                val pov=eyewear.pov
                                var native by rememberSaveable { mutableStateOf(false) }
                                val editable=!pov.videoActive && !pov.saving && !pov.takingPhoto && !pov.importing
                                if(eyewear.supportsRokidAR && !runtime.phoneOnly)
                                    Row(Modifier.padding(horizontal=16.dp,vertical=4.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                        FilterChip(selected=!native,onClick={native=false},enabled=editable,label={Text("Multitrack")})
                                        FilterChip(selected=native,onClick={native=true},enabled=editable,label={Text("Rokid AR")})
                                    }
                                if(native && eyewear.supportsRokidAR && !runtime.phoneOnly) {
                                    ActionRow("AR screenshot", "",MochiIcons.CameraAlt) {eyewear.rokidCapture("photo")}
                                    ActionRow("Start AR recording", "",MochiIcons.Videocam) {eyewear.rokidCapture("start")}
                                    ActionRow("Stop AR recording", "",MochiIcons.Stop) {eyewear.rokidCapture("stop")}
                                    if(eyewear.nativeStatus.isNotEmpty()) PanelText(eyewear.nativeStatus,Modifier.polite())
                                } else {
                                listOf(Triple("camera","First-person camera",pov.camera),Triple("hud",if(eyewear.systemDisplayCapture) "System display" else "MoCHI HUD",pov.hud),
                                    Triple("output","Assistant audio",pov.output),Triple("mic","Glasses microphone",pov.mic)).forEach { (key,label,on) ->
                                    val icon=when(key) { "camera" -> MochiIcons.CameraAlt; "hud" -> MochiIcons.Glasses; "output" -> MochiIcons.VolumeUp; else -> MochiIcons.Mic }
                                    SwitchRow(label,checked=on,icon=icon,enabled=editable) { pov.option(key,it) }
                                }
                                if(eyewear.identity.isNotEmpty() && !eyewear.systemDisplayCapture && !runtime.phoneOnly)
                                    ListRow("Enable full glasses display",icon=MochiIcons.Tune,enabled=editable) { eyewear.send("displayCaptureSettings") }
                                ActionRow("Take screenshot",if(pov.takingPhoto) "Saving" else "",MochiIcons.CameraAlt,
                                    enabled=!runtime.phoneOnly && eyewear.identity.isNotEmpty() && !pov.importing && (pov.camera || pov.hud) && !pov.takingPhoto && !pov.saving) { eyewear.photographPov() }
                                ActionRow(if(pov.videoActive) "Stop HUD recording" else if(!pov.camera && !pov.hud) "Record audio" else if(pov.camera && eyewear.onboardVideo) "Record on glasses" else "Start recording",
                                    if(pov.saving) "Saving" else if(pov.videoActive) "Recording" else "",if(pov.videoActive) MochiIcons.Stop else MochiIcons.Videocam,
                                    enabled=!runtime.phoneOnly && eyewear.identity.isNotEmpty() && !pov.importing && (pov.camera || pov.hud || pov.mic || pov.output) && !pov.saving && !pov.takingPhoto) {
                                    if(pov.videoActive) eyewear.stopPov() else eyewear.recordPov()
                                }
                                if(eyewear.onboardVideo && !runtime.phoneOnly)
                                    ListRow(if(pov.importing) "Cancel import" else "Import latest glasses recording",icon=MochiIcons.Download,
                                        enabled=!pov.videoActive && !pov.saving) { if(pov.importing) pov.cancelImport() else pov.importMaster() }
                                if(runtime.phoneOnly) PanelText("Choose Glasses in Device mode to capture the glasses view.")
                                else if(pov.status.isNotEmpty()) PanelText(pov.status,Modifier.polite())
                                }
                            }
                            ListGroup("Developer") {
                                SwitchRow("Sample answers", "The Guide replies with built-in examples, without a key", localDebug, MochiIcons.Tune) { enabled ->
                                    stop()
                                    changeLocalDebug(enabled)
                                }
                            }
                        }
                        "Sync program and plan" -> {
                            val current=catalog.schedule
                            var choosing by rememberSaveable { mutableStateOf(false) }
                            val format=remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT) }
                            val planTime=current?.let { prefs.getLong("plan_sync_"+it.event.id,0) } ?: 0L
                            if(localDebug) Banner("Sample answers use a built-in program. Turn them off in Advanced to load your conference.",tone=Tone.Warning)
                            ListGroup("Conference") {
                                ListRow(current?.event?.name ?: "Choose a conference",subtitle="ACM SIGCHI",icon=MochiIcons.Event,
                                    enabled=!catalog.busy && !localDebug,trailing={ Text(if(current==null) "Choose" else "Change",
                                        style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary) }) {
                                    choosing=true
                                    if(catalog.events.isEmpty()) scope.launch { catalog.loadEvents() }
                                }
                            }
                            if(current!=null) {
                                ListGroup("Program") {
                                    ListRow(if(catalog.busy) "Syncing…" else "Sync program",subtitle="Last updated "+format.format(java.util.Date(current.synced)),
                                        icon=MochiIcons.Sync,enabled=!localDebug && !catalog.busy,
                                        trailing=if(catalog.busy) {{ CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp) }} else null) {
                                        scope.launch { catalog.sync(current.event) }
                                    }
                                }
                                ListGroup("My plan") {
                                    if(catalog.configured) ListRow("Connect SIGCHI account",
                                        subtitle=if(planTime>0) "Last synced "+format.format(java.util.Date(planTime)) else "Sign in to import your SIGCHI schedule",
                                        icon=MochiIcons.Key,enabled=!catalog.busy && !localDebug,chevron=true) {
                                        appContext.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,catalog.loginUrl()))
                                    } else PanelText("Add sessions from Browse sessions on My plan, or ask the Guide to plan your day.")
                                }
                            }
                            val message=catalog.message
                            if(message.isNotBlank() && message !in listOf("Select a conference.","Program synced.","Program and My plan are synced.")) {
                                Banner(message,Modifier.polite(),tone=Tone.Error)
                            }
                            if(choosing) ConferencePicker(catalog.events,current?.event?.id,catalog.busy,localDebug,
                                close={choosing=false}, choose={event -> choosing=false;scope.launch { catalog.sync(event) }})
                        }
                        "Personal context" -> {
                            val dictating=activeField==VoiceField.Interests && micPhase==MicPhase.Recording
                            ListGroup("About you",footer="The Guide uses this to tailor briefings, plans and suggestions.") {
                                PanelContent {
                                    OutlinedTextField(interests,{interests=it},Modifier.fillMaxWidth(),
                                        placeholder={Text("Your background, goals, interests and questions, in your own words")},minLines=5,maxLines=12)
                                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                        TextButton(enabled=dictating || micPhase==MicPhase.Idle,onClick={onDictate(VoiceField.Interests)}) {
                                            Icon(if(dictating) MochiIcons.Stop else MochiIcons.Mic,null,Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                                            Text(if(dictating) "Finish" else "Dictate")
                                        }
                                        TextButton(onClick={importer.launch(arrayOf("text/plain","text/markdown"))}) {
                                            Icon(MochiIcons.Download,null,Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Import")
                                        }
                                        Spacer(Modifier.weight(1f))
                                        Button(enabled=micPhase==MicPhase.Idle && interests!=profileBase,onClick={
                                            val latest=prefs.getString("interests","").orEmpty()
                                            val merged=mergeProfileDraft(profileBase,interests,latest)
                                            if(merged!=null) {
                                                prefs.edit().putString("interests",merged).apply()
                                                profileBase=merged; interests=merged; status="Profile saved."
                                            } else status="Guide updated this passage. Copy your draft and reopen Personal context to review the saved version."
                                        }) { Text("Save") }
                                    }
                                    if (activeField==VoiceField.Interests && voiceMessage.isNotBlank()) Text(voiceMessage,Modifier.polite(),
                                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        "Reply language" -> ListGroup("The Guide replies in") {
                            Column(Modifier.selectableGroup()) {
                                ReplyLanguage.entries.forEach { language ->
                                    RadioRow(language.label,services.primaryLanguage==language) { runtime.chooseLanguage(language) }
                                }
                            }
                        }
                        "Speech" -> {
                            ListGroup("Voice",Modifier.coachTarget("speechSetup")) {
                                VoiceChoice(runtime)
                                SpeechRate(rate, { rate = it; prefs.edit().putFloat("rate", it).apply() },
                                    { if (speaking) stopByRequest() else play("Rate", "Welcome to the conference. This is your Guide voice.") })
                                if (!runtime.ttsReady) {
                                    PanelText("An installed offline voice is required.")
                                    ListRow("Voice settings",icon=MochiIcons.OpenInNew) {
                                        val data = android.content.Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                                        appContext.startActivity(if (data.resolveActivity(appContext.packageManager) != null) data else
                                            android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    }
                                    ListRow("Check voices again",icon=MochiIcons.Refresh,onClick=runtime::initializeVoice)
                                }
                            }
                            if (!coaching) ListGroup("Conversation") {
                                SwitchRow("Hands-free conversation",
                                    "Hold two fingers once to start, then just talk. Pause to send, talk over the Guide to interrupt, and answer with yes or no. Off: tap and swipe with two fingers.",
                                    runtime.handsFreePreference, MochiIcons.Hearing, change=runtime::chooseHandsFree)
                                if (!runtime.handsFreePreference || runtime.phoneOnly) SwitchRow("Manual turns in Visual assistant",
                                    if(runtime.phoneOnly) "Double-tap the phone card to speak or send. Applies next time." else "Tap with two fingers to speak or send. Applies next time.",
                                    runtime.manualVisualPreference, MochiIcons.Visibility, change=runtime::chooseManualVisualVoice)
                                ListRow("Interaction sounds",subtitle="Hear what each sound means",icon=MochiIcons.VolumeUp,chevron=true) { navigate("Interaction sounds") }
                            }
                        }
                        "Interaction sounds" -> ListGroup("Tap a sound to hear it") {
                            org.mochiapps.glasses.shared.InteractionSound.Kind.entries.forEach { sound ->
                                ListRow(sound.label,subtitle=sound.description,icon=MochiIcons.PlayArrow,subtitleLines=Int.MAX_VALUE) { runtime.playCue(sound, preview = true) }
                            }
                        }
                        "Model services" -> {
                            if(localDebug) Banner("Sample answers are on. Add your OpenAI key to use the live Guide; sample answers then turn off.")
                            ListGroup("Providers") {
                                ListRow("OpenAI",subtitle=services.openModel+" · "+keyStatus(services,"openai"),icon=MochiIcons.Cloud,chevron=true) { navigate("OpenAI") }
                                ListRow("Gemini Live",subtitle="Visual assistant · "+keyStatus(services,"gemini"),icon=MochiIcons.Visibility,chevron=true) { navigate("Gemini Live") }
                            }
                        }
                        "OpenAI" -> ProviderEditor(services,"openai",listOf("gpt-5.4-mini","gpt-6.2-sol"),runtime::serviceChanged)
                        "Gemini Live" -> ProviderEditor(services,"gemini",emptyList(),runtime::serviceChanged)

                    }
                }
                if (status.isNotEmpty()) Text(status, Modifier.polite(), style=MaterialTheme.typography.bodyMedium, color=MaterialTheme.colorScheme.onSurfaceVariant)
                if (page != Page.Glasses && running.isNotEmpty()) TonalButton("Stop ${running.lowercase()}",icon=MochiIcons.Stop) { toggleCheck(running) }
            }
            }
        }
    }
        runtime.visiblePhoneCard?.takeIf { runtime.phoneAppVisible && !typing }?.let { card ->
            androidx.compose.ui.viewinterop.AndroidView(
                modifier=Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                    .padding(start=12.dp,end=12.dp,bottom=PhoneHudControls.BOTTOM_DP.dp)
                    .widthIn(max=PhoneHudControls.WIDTH_DP.dp).fillMaxWidth().coachTarget("hud"),
                factory={ ctx -> PhoneHudControls(ctx,runtime).let { it.view.apply { tag=it } } },
                update={ view -> (view.tag as PhoneHudControls).update(card) })
        }
    }
    }
    val phoneDecision=runtime.session?.takeIf { !runtime.usingGlasses && !wizard.active && it.hasDecision && !runtime.phoneOnly && micPhase==MicPhase.Idle }
    if(phoneDecision!=null) key(phoneDecision.ticket) {
        val reject={ runtime.rejectGuideProposal(phoneDecision.ticket) }
        AlertDialog(onDismissRequest=reject,title={Text(phoneDecision.decisionTitle)},
            text={ Column(Modifier.verticalScroll(rememberScrollState())) { Text(phoneDecision.planPrompt.ifBlank { phoneDecision.card }) } },
            confirmButton={TextButton(onClick={runtime.confirm(phoneDecision.ticket)}) { Text("Confirm") }},
            dismissButton={TextButton(onClick=reject) { Text("Cancel") }})
    }
    if(wizard.active && !coaching) WizardScreen(runtime, pairDevice=pairDevice, findDevices=findDevices,
        openGlassesSettings={ wizard.finish(); page=Page.Settings; navigate("Device mode") },
        voiceSettings={ VoiceChoice(runtime) },
        speedSettings={ SpeechRate(rate, { rate = it; prefs.edit().putFloat("rate", it).apply() }, { wizard.sample() }) })
}

@Composable
private fun TourRegion(accessible:Boolean,content:@Composable ()->Unit) {
    if(accessible) content() else Column(Modifier.tourVisible(false),verticalArrangement=Arrangement.spacedBy(8.dp)) { content() }
}

private fun Page.icon(selected: Boolean, phoneOnly: Boolean) = when (this) {
    Page.Program -> MochiIcons.EventNote
    Page.Glasses -> if (phoneOnly) MochiIcons.CameraAlt else MochiIcons.Glasses
    Page.Saved -> if (selected) MochiIcons.Bookmark else MochiIcons.BookmarkBorder
    Page.Settings -> MochiIcons.Settings
}

private val TouchHeight = 48.dp

@Composable
private fun GuideMark(busy: Boolean, ink: Color) {
    if (busy) CircularProgressIndicator(Modifier.size(18.dp),color=ink,strokeWidth=2.dp)
    else Icon(MochiIcons.AutoAwesome,null,Modifier.size(18.dp),tint=ink)
}

/** One line of session facts: an icon and a short text. */
@Composable
private fun MetaLine(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun PermissionState(allowed: Boolean) {
    if (allowed) Icon(MochiIcons.CheckCircle, "Allowed", Modifier.size(22.dp), tint = MaterialTheme.mochi.saved)
    else Text("Allow", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

/** The device on the Glasses tab: its icon in a circle, with a dot that shows it is connected. */
@Composable
private fun DeviceBadge(icon: androidx.compose.ui.graphics.vector.ImageVector, ready: Boolean) {
    Box {
        Surface(shape = androidx.compose.foundation.shape.CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Icon(icon, null, Modifier.padding(10.dp).size(24.dp),
                tint = if (ready) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(Modifier.align(Alignment.BottomEnd).size(12.dp), shape = androidx.compose.foundation.shape.CircleShape,
            color = if (ready) MaterialTheme.mochi.saved else MaterialTheme.colorScheme.outline,
            border = androidx.compose.foundation.BorderStroke(2.dp, MaterialTheme.colorScheme.surfaceContainer)) {}
    }
}

private val GlassAction.icon get() = when (this) {
    GlassAction.Poster -> MochiIcons.Article
    GlassAction.Slide -> MochiIcons.Slideshow
    GlassAction.Scene -> MochiIcons.Visibility
    GlassAction.Person -> MochiIcons.Groups
}
// One line each, short enough to fit beside the icon at large text sizes.
private val GlassAction.hint get() = when (this) {
    GlassAction.Poster -> "Title, authors and main finding"
    GlassAction.Slide -> "Its text, with charts explained"
    GlassAction.Scene -> "Layout, people and paths ahead"
    GlassAction.Person -> "Name badges in this one photo"
}

/**
 * The main action of a camera group: one large filled button with its title and what it does, so
 * it reads as the thing to press, above the more specific choices.
 */
@Composable
private fun MainCameraAction(title: String, subtitle: String, icon: androidx.compose.ui.graphics.vector.ImageVector,
                             enabled: Boolean, working: Boolean = false, stop: Boolean = false, tour: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val view = androidx.compose.ui.platform.LocalView.current
    val container = if (stop) colors.surfaceContainerHighest else colors.primary
    val content = if (stop) colors.onSurface else colors.onPrimary
    Surface(onClick = { view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); onClick() }, enabled = enabled,
        modifier = Modifier.fillMaxWidth().tourVisible(tour).semantics { role = Role.Button; if (working) { stateDescription = "Working"; liveRegion = LiveRegionMode.Polite } },
        shape = MaterialTheme.shapes.large, color = if (enabled) container else colors.surfaceContainerHigh,
        contentColor = if (enabled) content else colors.onSurfaceVariant) {
        Row(Modifier.heightIn(min = 68.dp).padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (working) CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.5.dp, color = LocalContentColor.current)
            else Icon(if (stop) MochiIcons.Stop else icon, null, Modifier.size(28.dp), tint = if (stop && enabled) colors.primary else LocalContentColor.current)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = LocalContentColor.current.copy(alpha = 0.85f), maxLines = 2)
            }
        }
    }
}

/** A more specific choice under a main action: a compact list row, with a check when it is the current goal. */
@Composable
private fun CameraChoice(title: String, subtitle: String, icon: androidx.compose.ui.graphics.vector.ImageVector,
                         enabled: Boolean, state: String = "", coach: String = "other", tour: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val view = androidx.compose.ui.platform.LocalView.current
    Row(Modifier.fillMaxWidth().tourVisible(tour).coachTarget(coach)
        .clickable(enabled = enabled, role = Role.Button) { view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); onClick() }
        .semantics { if (state.isNotEmpty()) { stateDescription = if (state == "On") "Current goal" else state; liveRegion = LiveRegionMode.Polite } }
        .heightIn(min = RowHeight).padding(horizontal = 20.dp, vertical = 6.dp).alpha(if (enabled) 1f else 0.45f),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            if (state == "Working") CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            else Icon(icon, null, Modifier.size(24.dp), tint = colors.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 2)
        }
        if (state == "On") Icon(MochiIcons.Check, null, Modifier.size(22.dp), tint = colors.primary)
    }
}

/** A camera group: its name, the main action, then a small heading over the specific choices. */
@Composable
private fun CameraGroup(title: String, choices: String, coaching: Boolean, main: @Composable () -> Unit, rows: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TourRegion(!coaching) { SectionLabel(title) }
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainer, border = panelBorder()) {
            Column(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
                Box(Modifier.padding(horizontal = 8.dp)) { main() }
                TourRegion(!coaching) {
                    Text(choices, Modifier.padding(start = 20.dp, top = 10.dp, bottom = 0.dp).semantics { heading() },
                        style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                }
                rows()
            }
        }
    }
}

/**
 * Look once: Take a look reads whatever is in view; below it, the same look with one request
 * filled in, so one tap needs no words.
 */
@Composable
private fun LookCard(state: (GlassAction?) -> String, enabled: Boolean, coaching: Boolean, look: (GlassAction?) -> Unit) {
    val general = state(null)
    CameraGroup("Look once", "Or ask for one thing", coaching, main = {
        MainCameraAction("Take a look", if (general == "Working") "Looking…" else "One photo; the Guide says what it is",
            MochiIcons.PhotoCamera, enabled, working = general == "Working", tour = !coaching) { look(null) }
    }) {
        GlassAction.entries.forEach { action ->
            val busy = state(action)
            CameraChoice(action.displayName, if (busy == "Working") "Reading…" else action.hint, action.icon, enabled, state = busy,
                coach = if (action == GlassAction.Poster) "poster" else "other", tour = action == GlassAction.Poster || !coaching) { look(action) }
        }
    }
}

/**
 * Keep watching: the Visual assistant asks what to watch for; below it, the same assistant with a
 * goal filled in. While it runs, a goal row changes its goal in the same session.
 */
@Composable
private fun VisualAssistantCard(active: String, goal: String, available: Boolean, running: String, coaching: Boolean,
                                toggle: (String) -> Unit, start: (String) -> Unit) {
    val on = active == VISUAL_NAME
    val canStart = on || available && running.isEmpty()
    val watching = when (goal) { POSTER_GOAL -> "posters you'd like"; PEOPLE_GOAL -> "people to meet nearby"; else -> goal }
    CameraGroup("Keep watching", if (on) "Change the goal" else "Or start with a goal", coaching, main = {
        MainCameraAction(if (on) "Stop Visual assistant" else "Start Visual assistant",
            when { !on -> "Watches live; say what to look for"; goal.isBlank() -> "Asking what to watch for"; else -> "Watching for $watching" },
            MochiIcons.AutoAwesome, canStart, stop = on, tour = !coaching) { toggle(VISUAL_NAME) }
    }) {
        CameraChoice("Find posters for me", "Speaks up at posters you'd like", MochiIcons.Explore, canStart,
            state = if (on && goal == POSTER_GOAL) "On" else "", tour = !coaching) { start(POSTER_GOAL) }
        CameraChoice("Find people to meet", "Speaks up when one is nearby", MochiIcons.Groups, canStart,
            state = if (on && goal == PEOPLE_GOAL) "On" else "", tour = !coaching) { start(PEOPLE_GOAL) }
    }
}

private const val VISUAL_NAME = "Visual assistant"

private fun countLabel(count: Int, one: String, many: String = one + "s") = if (count == 1) "1 $one" else "$count $many"

private fun preview(text: String) = text.replace(Regex("\\s+"), " ").trim().let { if (it.length > 140) it.take(140).trimEnd() + "…" else it }

private fun dayLabel(time: Long): String {
    val today = java.time.LocalDate.now()
    val day = java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    return when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> day.format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM))
    }
}

private fun timeLabel(time: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(time))

private fun activityIcon(action: String) = when {
    action.contains("poster", true) -> MochiIcons.Article
    action.contains("slide", true) -> MochiIcons.Slideshow
    action.contains("scene", true) -> MochiIcons.Visibility
    action.contains("badge", true) || action.contains("people", true) || action.contains("person", true) -> MochiIcons.Groups
    action.contains("practice", true) -> MochiIcons.School
    action.contains("visual", true) -> MochiIcons.AutoAwesome
    else -> MochiIcons.Forum
}

/** The app's name, mark and version at the foot of Settings. */
@Composable
private fun AboutFooter() {
    val context = LocalContext.current
    val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty() }
    Column(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp).semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MochiMark(Modifier.width(88.dp))
        Text("MoCHI Glasses", style = MaterialTheme.typography.titleSmall)
        if (version.isNotBlank()) Text("Version $version", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun QuestionEditor(value: String, change: (String) -> Unit, dismiss: () -> Unit, send: () -> Unit) {
    val focus = remember { FocusRequester() }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Write a question") }, text = {
        OutlinedTextField(value, change, Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent {
            if ((it.key == Key.Enter || it.key == Key.NumPadEnter) && value.isNotBlank()) {
                if (it.type == KeyEventType.KeyUp) send()
                true
            } else false
        }, singleLine = true,
            label = { Text("Your question") }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (value.isNotBlank()) send() }))
        LaunchedEffect(Unit) { focus.requestFocus() }
    }, confirmButton = { TextButton(onClick = send, enabled = value.isNotBlank()) { Text("Send") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

private fun Modifier.polite() = semantics { liveRegion = LiveRegionMode.Polite }

@Composable
private fun VoiceChoice(runtime: PhoneRuntime) {
    var open by remember { mutableStateOf(false) }
    val labels = remember(runtime.voices) {
        buildMap {
            for ((locale, group) in runtime.voices.groupBy { it.locale }) {
                group.forEachIndexed { index, voice ->
                    val name = when {
                        voice.name.matches(Regex("[A-Z][a-zA-Z ]+")) -> voice.name + " · " + locale.displayName
                        group.size == 1 -> locale.displayName
                        else -> locale.displayName + " · Voice " + (index + 1)
                    }
                    put(voice.name, name)
                }
            }
        }
    }
    val current = labels[runtime.voiceName]
    Box {
        ListRow("Voice", subtitle = current ?: "Device default", icon = MochiIcons.RecordVoiceOver, enabled = runtime.ttsReady,
            trailing = { Icon(MochiIcons.ExpandMore, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.heightIn(max = 320.dp)) {
            DropdownMenuItem(text = { Text("Device default") }, onClick = { runtime.chooseVoice(""); open = false },
                trailingIcon = if (current == null) {{ Icon(MochiIcons.Check, "Selected") }} else null)
            runtime.voices.forEach { v ->
                DropdownMenuItem(text = { Text(labels.getValue(v.name)) }, onClick = { runtime.chooseVoice(v.name); open = false },
                    trailingIcon = if (v.name == runtime.voiceName) {{ Icon(MochiIcons.Check, "Selected") }} else null)
            }
        }
    }
}

@Composable
private fun SpeechRate(rate: Float, change: (Float) -> Unit, preview: () -> Unit) {
    val formatted = String.format(java.util.Locale.US, "%.2f", rate).trimEnd('0').trimEnd('.')
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            RowIcon(MochiIcons.GraphicEq)
            Text("Speed", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text("${formatted}×", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            TextButton(onClick = preview) {
                Icon(MochiIcons.PlayArrow, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Preview")
            }
        }
        // Continuous, in steps of 0.05×, without the clutter of 24 tick marks.
        Slider(value = rate, onValueChange = { change(Math.round(it * 20) / 20f) }, valueRange = 0.75f..2.0f,
            modifier = Modifier.padding(start = 40.dp, end = 8.dp).semantics { contentDescription = "Speech speed"; stateDescription = "${formatted} times" })
    }
}

private fun appendText(current: String, extra: String) =
    if (current.isBlank()) extra else current.trimEnd() + " " + extra

private fun readNotes(prefs: SharedPreferences): List<Note> = runCatching {
    val array = JSONArray(prefs.getString("notes", "[]"))
    (0 until array.length()).map { index ->
        val item = array.getJSONObject(index)
        Note(item.getString("name"), item.getString("text"))
    }
}.getOrDefault(emptyList())


@Composable
private fun LibrarySettings(results:Results,program:List<ProgramItem>,onClear:(Boolean)->Unit,onStatus:(String)->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var collectionExport by rememberSaveable { mutableStateOf(false) }
    var clear by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var exporting by remember { mutableStateOf(false) }
    val exporter=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if(uri!=null) {
            val collection=collectionExport
            exporting=true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val output=context.contentResolver.openOutputStream(uri,"wt") ?: error("Cannot open the selected file.")
                        results.exportLibrary(output,collection,program)
                    }
                    onStatus("Export complete.")
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) { onStatus("Export failed. Choose a file and try again.") }
                finally { exporting=false }
            }
        }
    }
    for(collection in listOf(false,true)) {
        val name=if(collection) "Collection" else "Conversations"
        ListGroup(name) {
            ListRow("Export "+name.lowercase(),subtitle=if(collection) "Bookmarks, notes and people, as a ZIP file" else "Recent activity with photos, as a ZIP file",
                icon=MochiIcons.Download,enabled=!exporting,
                trailing=if(exporting && collectionExport==collection) {{ CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp) }} else null) {
                collectionExport=collection;exporter.launch("MoCHI-Glasses-"+name.lowercase()+".zip")
            }
            ListRow("Clear "+name.lowercase(),icon=MochiIcons.DeleteOutline,iconTint=MaterialTheme.colorScheme.error,
                titleColor=MaterialTheme.colorScheme.error,enabled=!exporting) { clear=collection }
        }
    }
    clear?.let { collection ->
        AlertDialog(onDismissRequest={clear=null},icon={Icon(MochiIcons.DeleteOutline,null)},
            title={Text(if(collection) "Clear Collection?" else "Clear all conversations?")},
            text={Text(if(collection) "Delete all bookmarks, Collection notes and people to meet. Recent activity stays."
                else "Close the active conversation and clear Recent activity. Items saved in Collection keep their content.")},
            confirmButton={TextButton(onClick={onClear(collection);clear=null;onStatus(if(collection) "Collection cleared." else "Conversations cleared.")}){
                Text("Clear",color=MaterialTheme.colorScheme.error)}},
            dismissButton={TextButton(onClick={clear=null}){Text("Cancel")}})
    }
}

@Composable
private fun NativePreview(eyewear: Eyewear) {
    androidx.compose.ui.viewinterop.AndroidView(modifier = Modifier.fillMaxWidth().aspectRatio(eyewear.previewAspect), factory = { context ->
        android.view.SurfaceView(context).apply {
            contentDescription = "Live view from the glasses"
            holder.addCallback(object : android.view.SurfaceHolder.Callback {
                override fun surfaceCreated(holder: android.view.SurfaceHolder) = eyewear.attachSurface(holder.surface)
                override fun surfaceDestroyed(holder: android.view.SurfaceHolder) = eyewear.attachSurface(null)
                override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, height: Int) = Unit
            })
        }
    })
}

@Composable
internal fun OriginalPhoto(results: Results, id: Long, title: String) {
    var expanded by remember(id) { mutableStateOf(false) }
    var remove by remember(id) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 0.dp)) {
        Icon(MochiIcons.Image, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
        Text(if(expanded) "Hide original photo" else "View original photo")
    }
    if (expanded) {
        val bitmap by produceState<android.graphics.Bitmap?>(null,id) {
            value=withContext(Dispatchers.IO) { results.image(id)?.let { BitmapFactory.decodeByteArray(it,0,it.size) } }
        }
        bitmap?.let { Image(it.asImageBitmap(),"Original capture of "+title,
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)) }
        TextButton(onClick={ remove=true }, contentPadding = PaddingValues(horizontal = 0.dp)) { Text("Delete original photo",color=MaterialTheme.colorScheme.error) }
    }
    if (remove) AlertDialog(onDismissRequest={remove=false},title={Text("Delete original photo?")},
        text={Text("The conversation stays in Recent activity.")},
        confirmButton={TextButton(onClick={results.deleteImage(id);remove=false}){Text("Delete photo",color=MaterialTheme.colorScheme.error)}},
        dismissButton={TextButton(onClick={remove=false}){Text("Keep photo")}})
}

@Composable
internal fun DeleteResult(delete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    IconButton(onClick = { confirm = true }) { Icon(MochiIcons.DeleteOutline, "Delete conversation", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (confirm) AlertDialog(onDismissRequest={confirm=false},icon={Icon(MochiIcons.DeleteOutline,null)},title={Text("Delete conversation?")},
        text={Text("This removes its turns, original photos and bookmark from this phone.")},
        confirmButton={TextButton(onClick={confirm=false;delete()}) { Text("Delete",color=MaterialTheme.colorScheme.error) }},
        dismissButton={TextButton(onClick={confirm=false}) { Text("Keep conversation") }})
}

@Composable
private fun keyStatus(services: ModelServices, slot: String): String = remember(services.revision,slot) {
    when { services.verified(slot) -> "Verified"; services.configured(slot) -> "Verify saved key"; else -> "Set up key" }
}

@Composable
private fun SecureEditorWindow() {
    val window=(LocalContext.current as androidx.activity.ComponentActivity).window
    DisposableEffect(window) {
        val flag=android.view.WindowManager.LayoutParams.FLAG_SECURE
        val already=window.attributes.flags and flag != 0
        window.addFlags(flag)
        onDispose { if (!already) window.clearFlags(flag) }
    }
}

@Composable
private fun ProviderEditor(services: ModelServices, slot:String, choices:List<String>, changed:(String)->Unit) {
    SecureEditorWindow()
    ListGroup("API access") { PanelContent { CredentialEditor(services,slot,"API key",changed) } }
    if(slot=="gemini") {
        // The Visual assistant relies on proactive video, so its model is fixed rather than chosen.
        ListGroup("Live visual assistance") { ListRow(GEMINI_NATIVE_VIDEO_MODEL,subtitle="Proactive video",icon=MochiIcons.Visibility) }
        return
    }
    val current=remember(services.revision) { services.openModel }
    var selection by remember(slot,current) { mutableStateOf(current) }
    var modelMessage by remember(slot) { mutableStateOf("") }
    ListGroup("Model") {
        PanelContent {
            if(choices.size>1) HorizontalChoices(choices,selection,{ it }) { selection=it;modelMessage="" }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                OutlinedTextField(selection,{selection=it;modelMessage=""},Modifier.weight(1f),singleLine=true,label={Text("Model ID")})
                Button(enabled=selection.isNotBlank() && selection.trim()!=current,onClick={
                    try { services.saveModel(selection);changed(slot);modelMessage="Model saved." }
                    catch(e:IllegalArgumentException) { modelMessage="Check the model ID." }
                }) { Text("Save") }
            }
            if(modelMessage.isNotBlank()) Text(modelMessage,Modifier.polite(),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GuideVoiceButton(activeField:VoiceField?,micPhase:MicPhase,runtime:PhoneRuntime,voiceMessage:String,onDictate:(VoiceField)->Unit,modifier:Modifier=Modifier) {
    val assistant = activeField == VoiceField.Assistant
    val view = androidx.compose.ui.platform.LocalView.current
    val label = when {
        runtime.manualVisualRunning -> if(runtime.manualVisualRecording) "Listening" else "Mic off"
        runtime.nativeVisualRunning -> "Live mic on"
        micPhase == MicPhase.Idle && runtime.session!=null -> "Continue"
        !assistant || micPhase == MicPhase.Idle -> "Talk to Guide"
        micPhase == MicPhase.Recording -> "Finish and send"
        micPhase == MicPhase.Starting -> "Opening mic…"
        else -> "Recognizing…"
    }
    val enabled = runtime.guideAvailable && !runtime.nativeVisualRunning && (micPhase == MicPhase.Idle || (assistant && micPhase == MicPhase.Recording))
    val recording = assistant && micPhase == MicPhase.Recording
    val config = androidx.compose.ui.platform.LocalConfiguration.current
    val slot = (156 * config.fontScale).dp.coerceAtMost((config.screenWidthDp * .54f).dp)
    val colors = if (recording) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
    Button(onClick = {
        view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        onDictate(VoiceField.Assistant)
    }, enabled = enabled, colors = colors, contentPadding = PaddingValues(start = 14.dp, end = 16.dp),
        modifier = modifier.widthIn(max = slot).heightIn(min = 40.dp).semantics {
            if (assistant && micPhase != MicPhase.Idle) stateDescription = voiceMessage
        }) {
        Icon(if (recording) MochiIcons.Stop else MochiIcons.Mic, null, Modifier.size(18.dp),
            tint = if (recording || !enabled) LocalContentColor.current else MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(6.dp))
        Text(label, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
private fun CredentialEditor(services: ModelServices, slot: String, label: String, changed: (String)->Unit) {
    val scope=rememberCoroutineScope()
    val saved=remember(services.revision,slot) { services.configured(slot) }
    val verified=remember(services.revision,slot) { services.verified(slot) }
    var replacing by remember(slot) { mutableStateOf(false) }
    var draft by remember(slot) { mutableStateOf("") }
    var checking by remember(slot) { mutableStateOf(false) }
    var message by remember(slot) { mutableStateOf("") }
    val locked=verified && !replacing
    val good=MaterialTheme.mochi.saved
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
        OutlinedTextField(if(locked) "••••••••" else draft,{draft=it;message=""},Modifier.weight(1f),
            enabled=!locked && !checking,singleLine=true,label={Text(if(locked) "$label · verified" else label)},
            placeholder={if(saved && !replacing) Text("Saved key")},
            trailingIcon=if(locked) {{ Icon(MochiIcons.CheckCircle,"Verified",tint=good) }} else null,
            colors=if(locked) OutlinedTextFieldDefaults.colors(disabledBorderColor=good,disabledTextColor=MaterialTheme.colorScheme.onSurface,
                disabledLabelColor=good) else OutlinedTextFieldDefaults.colors(),
            keyboardOptions=KeyboardOptions(keyboardType=androidx.compose.ui.text.input.KeyboardType.Password),
            visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation())
        val verify={
            checking=true
            scope.launch {
                try {
                    val newKey=draft.isNotBlank()
                    services.verify(slot,draft)
                    if(newKey) changed(slot)
                    draft="";replacing=false;message=""
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) { message=e.message ?: "Verification failed. Try again." }
                finally { checking=false }
            }
            Unit
        }
        if(locked) OutlinedButton(onClick={ replacing=true;message="" }) { Text("Replace") }
        else Button(enabled=!checking && (draft.isNotBlank() || saved && !replacing),onClick=verify) { Text(if(checking) "Checking…" else "Verify") }
    }
    if(message.isNotBlank()) Text(message,Modifier.polite(),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
    if(saved && !locked && !checking) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        if(replacing) TextButton(onClick={replacing=false;draft="";message=""}) { Text("Cancel") }
        TextButton(onClick={services.forget(slot);changed(slot);draft="";replacing=false;message=""}) { Text("Remove key",color=MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun ConferencePicker(events:List<Conference>, current:String?, busy:Boolean, localDebug:Boolean,
                             close:()->Unit, choose:(Conference)->Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val matches=remember(events,query) { events.filter { it.name.contains(query.trim(),true) } }
    AlertDialog(onDismissRequest=close,title={Text("Choose conference")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,placeholder={Text("Search conferences")},
                leadingIcon={ Icon(MochiIcons.Search,null) })
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if(matches.isEmpty()) Text("No conferences found.")
            LazyColumn(Modifier.heightIn(max=340.dp).selectableGroup()) {
                items(matches,key={it.id}) { event ->
                    Row(Modifier.fillMaxWidth().selectable(selected=event.id==current,
                        enabled=!busy && !localDebug,role=Role.RadioButton,onClick={choose(event)})
                        .heightIn(min=TouchHeight),verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(selected=event.id==current,onClick=null,enabled=!localDebug)
                        Text(event.name,Modifier.padding(start=12.dp))
                    }
                }
            }
        }
    },confirmButton={TextButton(onClick=close){Text("Close")}})
}

@Composable
private fun <T> HorizontalChoices(options:List<T>, selected:T, label:(T)->String, choose:(T)->Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
        horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        options.forEach { option -> FilterChip(selected=selected==option,onClick={choose(option)},label={Text(label(option),maxLines=1)},
            leadingIcon=if(selected==option) {{ Icon(MochiIcons.Check,null,Modifier.size(18.dp)) }} else null) }
    }
}

@Composable
private fun ProgramDetailText(title:String,value:String) {
    if (value.isBlank()) return
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
        SectionLabel(title)
        Text(value,Modifier.padding(horizontal=4.dp),style=MaterialTheme.typography.bodyLarge)
    }
}

private fun ProgramItem.timeRange() = listOf(time,endTime.takeUnless { it==time }.orEmpty())
    .filter(String::isNotBlank).joinToString("–")

@Composable
private fun <T> ScheduleFilters(choices:List<T>, selected:T, label:(T)->String, select:(T)->Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
        horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        choices.forEach { item ->
            FilterChip(selected=item==selected,onClick={select(item)},label={Text(label(item),maxLines=1)},
                modifier=Modifier.semantics { role=Role.RadioButton },
                leadingIcon=if(item==selected) {{ Icon(MochiIcons.Check,null,Modifier.size(18.dp)) }} else null)
        }
    }
}

@Composable
private fun ScheduleSearch(query:String, change:(String)->Unit) {
    val colors=MaterialTheme.colorScheme
    BasicTextField(query,change,Modifier.fillMaxWidth().heightIn(min=52.dp).semantics { contentDescription="Search sessions" },
        textStyle=MaterialTheme.typography.bodyLarge.copy(color=colors.onSurface),
        singleLine=true,cursorBrush=SolidColor(colors.primary),
        keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),
        decorationBox={ input ->
            Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(26.dp),color=colors.surfaceContainerHigh,border=panelBorder()) {
                Row(Modifier.padding(horizontal=16.dp,vertical=14.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Icon(MochiIcons.Search,null,Modifier.size(20.dp),tint=colors.onSurfaceVariant)
                    Box(Modifier.weight(1f)) {
                        if(query.isBlank()) Text("Search titles, authors, topics",style=MaterialTheme.typography.bodyLarge,color=colors.onSurfaceVariant)
                        input()
                    }
                    if(query.isNotEmpty()) Icon(MochiIcons.Close,"Clear search",Modifier.size(20.dp).clickable(role=Role.Button) { change("") },tint=colors.onSurfaceVariant)
                }
            }
        })
}

@Composable
private fun ProgramTags(labels:List<String>) {
    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        labels.filter(String::isNotBlank).distinctBy { it.trim().lowercase().trimEnd('s') }.forEach { label -> Tag(label) }
    }
}

@Composable
private fun ProgramRow(entry:ProgramItem, subtitle:String, showTime:Boolean, conflict:Boolean=false, open:()->Unit) {
    Row(Modifier.fillMaxWidth().clickable(role=Role.Button,onClick=open).heightIn(min=56.dp)
        .padding(horizontal=16.dp,vertical=10.dp),horizontalArrangement=Arrangement.spacedBy(14.dp),verticalAlignment=Alignment.CenterVertically) {
        if(showTime && entry.time.isNotBlank()) Column(Modifier.widthIn(min=44.dp)) {
            Text(entry.time,style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
            if(entry.endTime.isNotBlank() && entry.endTime!=entry.time) Text(entry.endTime,style=MaterialTheme.typography.labelSmall,
                color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
            Text(entry.title,style=MaterialTheme.typography.bodyLarge,maxLines=3,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            val meta=listOf(if(showTime) entry.topic else "",subtitle).filter(String::isNotBlank).joinToString(" · ")
            if(conflict || meta.isNotBlank()) Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                if (conflict) Tag("Overlaps",Tone.Warning)
                if(meta.isNotBlank()) Text(meta,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
        Icon(MochiIcons.ChevronRight,null,Modifier.size(20.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The AGPL notice: copyright, no warranty, and where the source code is. */
private const val LICENSE_NOTICE = "Copyright © 2026 MoCHI Glasses contributors.\n\n" +
    "MoCHI Glasses is free software: you can redistribute it and/or modify it under the terms of the GNU Affero " +
    "General Public License, version 3, as published by the Free Software Foundation. It comes with no warranty; " +
    "see the license for details.\n\nLicense: www.gnu.org/licenses/agpl-3.0.html\nSource code: github.com/MoCHI-apps/MoCHI-apps-dev/tree/main/glasses"

/** The app's license notice and the third-party list. The full license text ships in the APK under assets/licenses. */
@Composable
private fun OpenSourceLicenses() {
    val context = LocalContext.current
    fun asset(name: String) = runCatching { context.assets.open("licenses/$name").bufferedReader().use { it.readText() } }.getOrDefault("")
    val notices = remember { asset("THIRD_PARTY_NOTICES.md") }
    val link = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    val rows = remember(notices) {
        notices.lines().filter { it.startsWith("| [") }.map { line ->
            line.trim('|').split(" | ").map { cell -> cell.trim().replace(link, "$1").replace("`", "") }
        }.filter { it.size == 4 }
    }
    ListGroup("MoCHI Glasses") {
        PanelText(LICENSE_NOTICE, muted = false)
    }
    ListGroup("Included software", footer = "Each is used under the Apache License 2.0: www.apache.org/licenses/LICENSE-2.0") {
        rows.forEach { (name, version, owner, terms) ->
            ListRow(name, subtitle = listOf(version.takeUnless { it.startsWith("see ") }.orEmpty(), owner, terms).filter(String::isNotBlank).joinToString(" · "),
                subtitleLines = Int.MAX_VALUE)
        }
    }
}

/** Steps left before the app is ready: outlined in the accent colour and titled inside, so it stands apart from the home content below. */
@Composable
internal fun SetupCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer,
        border = androidx.compose.foundation.BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)) {
        Column(Modifier.padding(top = 14.dp, bottom = 4.dp)) {
            Text(title, Modifier.padding(horizontal = 16.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

/** Shown in place of the device list while the Nearby devices permission is missing. */
@Composable
internal fun NearbyPermission(eyewear: Eyewear, request: () -> Unit) {
    PanelText("Allow Nearby devices, so this phone can find your glasses.", muted = false)
    if (eyewear.nearbyBlocked) ListRow("Open app settings", subtitle = "Then Permissions, Nearby devices, Allow", icon = MochiIcons.Bluetooth, chevron = true, onClick = request)
    else ListRow("Allow nearby devices", icon = MochiIcons.Bluetooth, onClick = request)
}

/** What to do when retrying alone has not reached the glasses. The phone keeps retrying meanwhile. */
@Composable
internal fun LinkTroubleBanner(eyewear: Eyewear) {
    val context = LocalContext.current
    when (eyewear.trouble ?: return) {
        LinkTrouble.BluetoothOff -> Banner("Turn on Bluetooth so the phone can reach your glasses.", title="Bluetooth is off",
            tone=Tone.Warning, action="Turn on" to {
                runCatching { context.startActivity(android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                    .onFailure { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
            })
        LinkTrouble.Unreachable -> Banner("Check that the glasses are on, charged and near this phone. " +
            "The phone keeps trying and connects as soon as they are back.",
            title="Can’t reach your glasses", tone=Tone.Warning, action="Try again" to eyewear::retryNow)
        LinkTrouble.AppClosed -> Banner("The glasses are nearby, but MoCHI Glasses HUD on them is not ready. " +
            "On the glasses, open MoCHI Glasses HUD from the app list, allow what it asks for, and choose this phone.",
            title="Open the app on your glasses", tone=Tone.Warning, action="Try again" to eyewear::retryNow)
        LinkTrouble.OtherPhone -> Banner("The glasses answered but are set up for another phone. On the glasses, " +
            "open MoCHI Glasses HUD and choose this phone.",
            title="Glasses are set up for another phone", tone=Tone.Warning, action="Try again" to eyewear::retryNow)
    }
}
