package org.mochiapps.glasses.companion

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import android.view.Surface
import android.os.SystemClock
import org.mochiapps.glasses.shared.VideoProtocol
import org.mochiapps.glasses.shared.RemoteLink
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.UUID

internal data class ObservationFrame(val jpeg:ByteArray, val time:Long)

@SuppressLint("MissingPermission")
/** A clock sample older than this is replaced by the next one, even with a slower round trip. */
private const val CLOCK_FRESH_MS = 60_000L
/** How long a consumer waits for a frame encoded on request: a frame interval at 15 fps, plus encoding. */
private const val FRESH_FRAME_WAIT_MS = 150L
/** Retries never stop while glasses are chosen; this caps the wait between them. */
private const val MAX_RETRY_MS = 8_000L

/** Failing faster than this, the glasses answered the radio but no app on them listened. */
private const val QUICK_FAILURE_MS = 2_500L

internal enum class LinkTrouble { BluetoothOff, Unreachable, AppClosed, OtherPhone }

internal class Eyewear(private val context: Context, private val results: Results) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    var identity by mutableStateOf(""); private set
    var battery by mutableIntStateOf(-1); private set
    var status by mutableStateOf("Not connected"); private set
    var choices by mutableStateOf<List<BluetoothDevice>>(emptyList()); private set
    var liveVisualVoice = false; private set
    var onLiveVoiceTurn: ((Boolean)->Unit)? = null
    var onLiveVoiceCanceled: (() -> Unit)? = null
    /** The glasses heard the wearer start speaking in a live session and stopped the reply. */
    var onLiveWearerStart: (() -> Unit)? = null
    var onLiveVoice: ((ByteArray?) -> Unit)? = null
    fun workCue() {
        link.send(JSONObject().put("type","interactionCue").put("text","WORKING")
            .put("feedbackAt",android.os.SystemClock.elapsedRealtime()))
    }
    var onSetupWords:((String,JSONObject)->Unit)?=null
    fun setupVoice(profile:String,rate:Float) {
        if(identity.isNotEmpty()) link.send(JSONObject().put("type","setupVoiceProfile").put("profile",profile).put("rate",rate.toDouble()))
    }
    suspend fun setupWord(profile: String, id: String, data: ByteArray, waitForIdle: suspend () -> Unit) {
        var offset = 0
        while (offset < data.size) {
            waitForIdle()
            val n = minOf(4096, data.size - offset)
            link.sendAndWait(JSONObject().put("type","setupPart").put("profile",profile).put("name",id)
                .put("offset",offset).put("size",data.size)
                .put("data",android.util.Base64.encodeToString(data, offset, n, android.util.Base64.NO_WRAP)))
            offset += n
            delay(65)
        }
    }
    var onReadHud: ((Long,String)->Unit)?=null
    var onSpeechCanceled:((Long)->Unit)?=null
    var onCancelHudRead:(()->Unit)?=null
    fun spokenCard(label:String,body:String,ticket:String,token:Long,held:Boolean,handoff:Boolean=false,gestures:Boolean=false,speechHint:String="") {
        playback=token
        link.send(JSONObject().put("type","spokenCard").put("label",label).put("text",body.take(6000))
            .put("ticket",ticket).put("token",token).put("held",held).put("handoff",handoff).put("gesturePractice",gestures).put("speechHint",speechHint))
    }
    fun hudFailed(id:Long) { link.send(JSONObject().put("type","hudFailed").put("token",id)) }
    var onPlaying: ((Long) -> Unit)? = null
    var onFinished: ((Long, Boolean) -> Unit)? = null
    private var playback: Long? = null
    var onBookmarkReply: ((String) -> Unit)? = null
    var peer = ""; private set
    /** Some TTS engines only finish the WAV file. Its PCM can still play before the last Bluetooth block. */
    suspend fun playWavePcm(file: java.io.File, id: Long): Boolean = coroutineScope {
        java.io.RandomAccessFile(file, "r").use { input ->
            if (input.length() !in 44..6L*1024*1024 || input.readInt() != 0x52494646) return@coroutineScope false
            input.skipBytes(4)
            if (input.readInt() != 0x57415645) return@coroutineScope false
            var rate = 0
            var channels = 0
            while (input.filePointer + 8 <= input.length()) {
                val tag = input.readInt()
                val size = Integer.reverseBytes(input.readInt())
                val offset = input.filePointer
                if (size < 0 || offset + size > input.length()) return@coroutineScope false
                if (tag == 0x666d7420 && size >= 16) { // fmt
                    val format = java.lang.Short.reverseBytes(input.readShort()).toInt()
                    channels = java.lang.Short.reverseBytes(input.readShort()).toInt()
                    rate = Integer.reverseBytes(input.readInt())
                    input.skipBytes(6)
                    val bits = java.lang.Short.reverseBytes(input.readShort()).toInt()
                    if (format != 1 || bits != 16 || channels !in 1..2 || rate !in 8000..48000) return@coroutineScope false
                } else if (tag == 0x64617461 && rate != 0 && size > 0 && size % (2*channels) == 0) { // data
                    val stream = PcmSynthesis(capacity = 1)
                    stream.begin(rate, android.media.AudioFormat.ENCODING_PCM_16BIT, channels)
                    val producer = launch(Dispatchers.IO) {
                        var remaining = size
                        try {
                            while (remaining > 0) {
                                val part = ByteArray(minOf(8192, remaining))
                                input.readFully(part)
                                stream.packets.send(part)
                                remaining -= part.size
                            }
                        } finally { stream.packets.close() }
                    }
                    try { return@coroutineScope playPcm(id, stream) }
                    finally { producer.cancelAndJoin() }
                }
                input.seek(offset + size + (size and 1))
            }
            false
        }
    }

    suspend fun playPcm(id: Long, stream: PcmSynthesis, live: Boolean = false, speed:Float=1f): Boolean {
        if(live) playback=id
        val tempo=speed.coerceIn(.75f,2f)
        var started = false
        var beganAt = 0L
        var sentBytes = 0L
        var wireBytes = 0L
        // A live reply shares the radio with the video, so μ-law halves it; deflate saved about a tenth.
        // Other speech keeps full 16-bit samples.
        val encoder = if (live) null else java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED, true)
        var carry: Byte? = null
        try {
            for (packet in stream.packets) {
                // μ-law codes whole 16-bit samples; a network chunk may end halfway through one.
                val pcm = if (!live) packet else {
                    val joined = carry?.let { byteArrayOf(it) + packet } ?: packet
                    carry = if (joined.size % 2 == 1) joined.last() else null
                    if (carry != null) joined.copyOf(joined.size - 1) else joined
                }
                if (!started) {
                    link.sendAndWait(JSONObject().put("type","pcmStart").put("token",id)
                        .put("rate",stream.rate).put("channels",stream.channels).put("live",live).put("speed",tempo.toDouble()))
                    started = true
                    beganAt = android.os.SystemClock.elapsedRealtime()
                }
                var offset = 0
                while (offset < pcm.size) {
                    val size = minOf(if(live) 4096 else 8192, pcm.size - offset)
                    wireBytes += if (encoder == null) link.sendSpeechUlaw(id, pcm, offset, size)
                        else link.sendSpeechBlock(id, pcm, offset, size, encoder)
                    offset += size
                    sentBytes += size
                    // Keep room on the shared link for a cancellation or the next gesture.
                    val lead = (sentBytes * 1000.0 / (stream.rate * 2 * stream.channels) / tempo).toLong() -
                        (android.os.SystemClock.elapsedRealtime() - beganAt)
                    val leadLimit=if(live) 200L else 450L
                    if (lead > leadLimit) delay(lead - leadLimit)
                }
            }
        } finally { encoder?.end() }
        if (started) link.sendAndWait(JSONObject().put("type","pcmEnd").put("token",id))
        if (wireBytes > 0) android.util.Log.d("GuideSpeech","PCM bytes=$sentBytes block wire bytes=$wireBytes")
        return started
    }
    /** Sends a HUD narration as a whole audio file, for engines that stream no PCM and write no plain WAV. */
    suspend fun playHudClip(file: java.io.File, token: Long) {
        val size = file.length()
        check(identity.isNotEmpty() && size in 1..6L*1024*1024) { "Local audio unavailable" }
        withContext(Dispatchers.IO) {
            fun packet(type: String) = JSONObject().put("type",type).put("token",token)
            link.sendAndWait(packet("hudStart").put("size",size))
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    link.sendAndWait(packet("hudData").put("data",android.util.Base64.encodeToString(buf,0,n,android.util.Base64.NO_WRAP)))
                }
            }
            link.sendAndWait(packet("hudEnd"))
        }
    }
    var onPractice: ((JSONObject) -> Unit)? = null
    private var request = ""
    private var waiting: CompletableDeferred<JSONObject>? = null
    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("glasses_connection",Context.MODE_PRIVATE)
    private var desired: String? = null
    private var retries = 0
    private var attempt = false
    /** Why the phone cannot reach the glasses, once retrying alone has not helped. */
    var trouble by mutableStateOf<LinkTrouble?>(null); private set
    private var failures = 0
    private var refusals = 0
    private var quickFailures = 0
    private var attemptStarted = 0L
    var onVoice: ((JSONObject)->Unit)? = null
    var onDismiss: (() -> Unit)? = null
    var onConfirm: ((String) -> Unit)? = null
    var onReject: ((String) -> Unit)? = null
    var onFeedbackEnded: (() -> Unit)? = null
    var onReady: (() -> Unit)? = null
    var onLoss: (()->Unit)? = null
    fun sendVoice(type: String, id: String, ticket: String? = null, hint:String? = null, continuousVoice:Boolean=false) {
        if (identity.isNotEmpty()) link.send(JSONObject().put("type",type).put("id",id).putOpt("ticket",ticket).putOpt("hint",hint).put("continuousVoice",continuousVoice))
    }
    private var lastReport = 0L
    private val checkLink = object : Runnable {
        override fun run() {
            if (identity.isEmpty() || desired==null) return
            if (SystemClock.elapsedRealtime()-lastReport>65000) { link.stop();lost() }
            else main.postDelayed(this,15000)
        }
    }
    private val retry = Runnable { attemptConnection() }
    private val timeout = Runnable { link.stop(); failed(refused=false) }
    /** Retry at once, instead of waiting out the backoff: the person asked, or the radio just became able to connect. */
    val reconnecting get() = desired!=null && identity.isEmpty()
    fun retryNow() {
        if (desired==null || identity.isNotEmpty() || !linkAllowed()) return
        link.stop(); main.removeCallbacks(retry); main.removeCallbacks(timeout)
        // The advice stays up while retrying; it clears once the glasses report, or changes with the next failure.
        attempt=false; retries=0
        attemptConnection()
    }
    /** Coming back to the app retries a link that is only waiting out its backoff. */
    fun nudge() { if (!attempt) retryNow() }
    private val radio = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, intent: android.content.Intent) {
            when (intent.action) {
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> when (intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                    android.bluetooth.BluetoothAdapter.STATE_ON -> retryNow()
                    android.bluetooth.BluetoothAdapter.STATE_OFF -> if (desired!=null) { link.stop(); lost() }
                }
                // The glasses came into range or turned on: their radio linked to this phone.
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                    if (device?.address==desired && !attempt) retryNow()
                }
            }
        }
    }
    init {
        val filter = android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            .apply { addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED) }
        androidx.core.content.ContextCompat.registerReceiver(context, radio, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
    }
    /** True while the Nearby devices permission is missing; [nearbyBlocked] once Android no longer asks for it. */
    var needsNearby by mutableStateOf(false); private set
    var nearbyBlocked by mutableStateOf(false); private set
    fun permissionDenied(blocked: Boolean) {
        needsNearby=true; nearbyBlocked=blocked
        status="Nearby devices permission is required to list paired devices."
    }
    var linkAllowed:()->Boolean = {true}
    fun resumeSelection() {
        if(!linkAllowed())return
        if (desired==null && prefs.getString("peer",null)!=null &&
            (android.os.Build.VERSION.SDK_INT<31 || context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)==android.content.pm.PackageManager.PERMISSION_GRANTED)) {
            androidx.core.content.ContextCompat.startForegroundService(context,android.content.Intent(context,PhoneLinkService::class.java))
        }
    }
    fun restore():Boolean {
        if(!linkAllowed())return false
        if(desired==null) desired=prefs.getString("peer",null)
        if(desired==null)return false
        if (!attempt && identity.isEmpty())attemptConnection()
        return desired!=null
    }
    var videoRotation by mutableIntStateOf(0); private set
    var video by mutableStateOf(false); private set
    var videoStatus by mutableStateOf(""); private set
    @Volatile private var videoId = ""
    @Volatile private var decoder: LiveVideoPreviewRenderer? = null
    @Volatile private var lastFrame = 0L
    /** The glasses camera video stopped (true) or came back (false) while a live mode watches it. */
    var onVideoStall: ((Boolean) -> Unit)? = null
    private var stalled = false
    private val watchdog = object : Runnable {
        override fun run() {
            if (!video && !observing && !recorderOwnsCamera) { stalled = false; return }
            val silent = SystemClock.elapsedRealtime() - lastFrame
            if (silent > 10000) { stalled = false; failVideo("No frames received. Try again.") }
            else {
                val now = observing && silent > 3000
                if (now != stalled) { stalled = now; onVideoStall?.invoke(now) }
                main.postDelayed(this, 1000)
            }
        }
    }
    @Volatile private var streamHd=false
    private var hdPreview by mutableStateOf(false)
    val previewAspect:Float get() {
        val landscape=if(hdPreview) VideoProtocol.HD_WIDTH.toFloat()/VideoProtocol.HD_HEIGHT else VideoProtocol.WIDTH.toFloat()/VideoProtocol.HEIGHT
        return if(videoRotation%180==0) landscape else 1f/landscape
    }
    var supportsRokidAR by mutableStateOf(false);private set
    var nativeStatus by mutableStateOf("");private set
    fun rokidCapture(action:String) {
        if(action!="stop" && (videoId.isNotEmpty() || pov.videoActive || waiting!=null)) {
            nativeStatus="Stop the MoCHI camera before using Rokid AR.";return
        }
        nativeStatus=""
        send("rokidCapture",action)
    }
    var systemDisplayCapture by mutableStateOf(false); private set
    @Volatile private var clockOffset:Long?=null
    private var lastAgeLog=0L
    private var bestClockRtt=Long.MAX_VALUE
    private var clockAt=0L
    private var onboardStill=false
    var onboardVideo by mutableStateOf(false);private set
    /** The glasses can listen for the wearer's voice between turns. */
    private fun captureFinished(id:String) { if(recorderOwnsCamera && id==videoId && !pov.videoActive) stopVideo() }
    val pov:PovCapture=PovCapture(context,::captureFinished) { command -> if(identity.isNotEmpty()) link.send(command) }
    private var recorderOwnsCamera=false
    private var previewSurface:Surface?=null
    @Volatile private var cachedConfig:Pair<String,ByteArray>?=null
    @Volatile private var needsKeyframe=false
    @Volatile private var latestCamera:Pair<String,ObservationFrame>?=null

    private fun prepareCaptureCamera():String {
        check(identity.isNotEmpty() && waiting==null) { "Camera is busy." }
        val id=UUID.randomUUID().toString()
        streamHd=hdPreview && !onboardVideo
        syncClock()
        decoder=observationDecoder(id).also { it.sampleInterval=if(fastSampling) 200L else OBSERVATION_SAMPLE_MS }
        recorderOwnsCamera=true;videoId=id;lastFrame=SystemClock.elapsedRealtime()
        return id
    }
    private fun startCaptureCamera(id:String) {
        link.send(JSONObject().put("type","startVideo").put("hd",streamHd).put("id",id).put("task","Recording"))
        main.postDelayed(watchdog,2000)
    }
    fun recordPov() {
        if(identity.isEmpty() || pov.videoActive || pov.saving || pov.importing) return
        try {
            val open=pov.camera && videoId.isEmpty()
            val id=if(open) prepareCaptureCamera() else videoId
            if(pov.camera) send("povCameraLease","on")
            if(onboardVideo && pov.camera) pov.recordOnboard(id) else pov.record(id,videoRotation)
            if(open) startCaptureCamera(id)
        } catch(e:Exception) { if(recorderOwnsCamera) stopVideo();pov.unavailable("Camera unavailable.") }
    }
    fun stopPov() { pov.stop();if(recorderOwnsCamera) stopVideo() }
    /** Sample live frames five times a second instead of once (frame-to-frame tracking needs them). */
    @Volatile var fastSampling=false
        set(value) { field=value; decoder?.sampleInterval=if(value) 200L else OBSERVATION_SAMPLE_MS }
    private fun sendFrameClock() = link.send(JSONObject().put("type","frameClock").put("echo",SystemClock.elapsedRealtime()))
    /** The glasses may have slept since the last sample, so measure again before frames are judged by age. */
    private fun syncClock() { clockAt=0L;sendFrameClock() }
    private fun observationDecoder(id:String)=LiveVideoPreviewRenderer(null,videoRotation,hd=streamHd) { jpeg,pts ->
        if(id==videoId) {
            val now=SystemClock.elapsedRealtime()
            val at=clockOffset?.let {pts/1000+it} ?: now
            // Legacy peers do not report the sensor clock. New peers timestamp at capture.
            val age=(now-at).coerceAtLeast(0)
            if(age>1500) {android.util.Log.d("GuideFrameAge","Skipped frame age=${age}ms");return@LiveVideoPreviewRenderer}
            if(now-lastAgeLog>5000) {lastAgeLog=now;android.util.Log.i("GuideFrameAge","Camera to decoded frame age=${age}ms rtt=${bestClockRtt}ms")}
            val frame=ObservationFrame(jpeg,now-age)
            sample.set(frame);latestCamera=id to frame;samples++
        }
    }
    fun photographPov() {
        if(identity.isEmpty()) return
        val temporary=pov.camera && videoId.isEmpty() && waiting==null
        val id=try { if(temporary) prepareCaptureCamera() else videoId } catch(e:Exception) {
            pov.unavailable("Camera unavailable.");return
        }
        val fresh=latestCamera?.takeIf { it.first==id && SystemClock.elapsedRealtime()-it.second.time<800 }?.second?.jpeg
        val surface=previewSurface?.takeIf { video && it.isValid }
        pov.photograph(id,videoRotation,fresh,if(surface==null) null else suspend {
            val landscape=videoRotation%180==0
            val w=if(hdPreview) VideoProtocol.HD_WIDTH else VideoProtocol.WIDTH
            val h=if(hdPreview) VideoProtocol.HD_HEIGHT else VideoProtocol.HEIGHT
            val bitmap=android.graphics.Bitmap.createBitmap(if(landscape) w else h,if(landscape) h else w,android.graphics.Bitmap.Config.ARGB_8888)
            val copied=CompletableDeferred<Int>()
            android.view.PixelCopy.request(surface,bitmap,{ copied.complete(it) },main)
            check(withTimeout(2000){copied.await()}==android.view.PixelCopy.SUCCESS) { "Preview frame unavailable" }
            bitmap
        }) { photo(GlassAction.Scene) }
        if(temporary) startCaptureCamera(id)
    }

    fun startVideo() {
        if (identity.isEmpty() || video || observing || recorderOwnsCamera || waiting != null) return
        videoStatus = "Opening camera…"
        lastFrame = SystemClock.elapsedRealtime()
        videoId = UUID.randomUUID().toString()
        video = true
        main.postDelayed(watchdog, 2000)
    }
    fun attachSurface(surface: Surface?) {
        previewSurface=surface
        if (surface == null) { closePreview(); return }
        if (!video || decoder != null) return
        try {
            streamHd=hdPreview
            decoder = LiveVideoPreviewRenderer(surface, videoRotation, hd=streamHd)
            link.send(JSONObject().put("type","startVideo").put("hd",streamHd).put("id",videoId))
        } catch (_: Exception) { failVideo("Video decoder unavailable.") }
    }
    @Synchronized fun closePreview() {
        if(!video) return
        if(!pov.videoActive || !pov.camera) { stopVideo();return }
        val id=videoId
        try {
            val replacement=observationDecoder(id).also { it.sampleInterval=if(fastSampling) 200L else OBSERVATION_SAMPLE_MS }
            val old=decoder
            needsKeyframe=true
            decoder=replacement
            old?.close()
            video=false;recorderOwnsCamera=true;previewSurface=null
            link.send(JSONObject().put("type","videoMode").put("id",id).put("task","Recording"))
        } catch(e:Exception) { failVideo("Could not detach preview.") }
    }
    fun stopVideo() {
        val id = videoId
        videoId = ""
        previewSurface=null;latestCamera=null;cachedConfig=null;needsKeyframe=false;recorderOwnsCamera=false
        pov.streamEnded(id)
        main.removeCallbacks(watchdog)
        if (id.isNotEmpty()) link.send(JSONObject().put("type","stopVideo").put("id",id))
        decoder?.close(); decoder = null; observing=false; sample.set(null)
        video = false; videoStatus = ""
    }
    private fun failVideo(message: String) { val wasRecording=recorderOwnsCamera;stopVideo();videoStatus=message;if(wasRecording) pov.unavailable(message) }

    @Synchronized private fun onVideo(id: String, pts: Long, flags: Int, bytes: ByteArray) {
        if (id != videoId) return
        if(flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG!=0) cachedConfig=id to bytes
        pov.packet(id,pts,flags,bytes,streamHd)
        try {
            if(needsKeyframe) {
                val config=cachedConfig?.takeIf { it.first==id } ?: return
                if(flags and android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME==0) return
                decoder?.feed(config.second,0,android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                needsKeyframe=false
            }
            if (decoder?.feed(bytes, pts, flags) == true) {
                lastFrame = SystemClock.elapsedRealtime()
                if (firstDecoded != id) {
                    firstDecoded = id
                    main.post { if (videoId == id) videoStatus = "Receiving live video" }
                }
            }
        } catch (_: Exception) {
            main.post { if (videoId == id) failVideo("Could not decode video. Try again.") }
        }
    }
    private val sample = java.util.concurrent.atomic.AtomicReference<ObservationFrame?>()
    private var observing=false
    suspend fun openObservation(label:String, liveVoice:Boolean=false, manualVoice:Boolean=false):String {
        check(!video && !observing && waiting==null && identity.isNotEmpty()) { "Glasses video is unavailable." }
        if(recorderOwnsCamera) {
            val id=videoId
            recorderOwnsCamera=false;observing=true
            link.send(JSONObject().put("type","videoMode").put("id",id).put("task",label).put("liveVoice",liveVoice).put("manualVoice",manualVoice).put("packedVoice",true))
            return id
        }
        val id=UUID.randomUUID().toString()
        videoId=id; observing=true;streamHd=hdPreview && !onboardVideo; sample.set(null); lastFrame=SystemClock.elapsedRealtime()
        try {
            syncClock()
            decoder=observationDecoder(id).also { it.sampleInterval=if(fastSampling) 200L else OBSERVATION_SAMPLE_MS }
            link.send(JSONObject().put("type","startVideo").put("hd",streamHd).put("id",id).put("task",label).put("liveVoice",liveVoice).put("manualVoice",manualVoice).put("packedVoice",true))
            main.postDelayed(watchdog,2000)
            withTimeout(10000) {
                while(sample.get()==null) { check(id==videoId) { "Observation camera stopped." }; delay(50) }
            }
            return id
        } catch(e:Exception) { closeObservation(id); throw e }
    }
    @Volatile private var samples=0L
    /**
     * The next frame the decoder produces, encoded on request: the model sees the newest view
     * rather than one up to a sampling interval old. Falls back to the held sample.
     */
    suspend fun freshObservation(id:String):ObservationFrame? {
        check(observing && id==videoId) { "Observation camera stopped." }
        val before=samples
        decoder?.wanted=true
        withTimeoutOrNull(FRESH_FRAME_WAIT_MS) { while(samples==before) delay(8) }
        return nextObservation(id)
    }
    fun nextObservation(id:String):ObservationFrame? {
        check(observing && id==videoId) { "Observation camera stopped." }
        return sample.getAndSet(null)?.takeIf { SystemClock.elapsedRealtime()-it.time in 0..1500 }
    }
    /** The newest decoded live frame, without taking it from the observation queue. */
    fun latestObservation(id:String):ObservationFrame? =
        latestCamera?.takeIf { it.first==id && SystemClock.elapsedRealtime()-it.second.time<1500 }?.second
    fun closeObservation(id:String) {
        if(!observing || id!=videoId) return
        if(pov.videoActive && pov.camera) {
            observing=false;recorderOwnsCamera=true
            link.send(JSONObject().put("type","videoMode").put("id",id).put("task","Recording"))
        } else stopVideo()
    }
    private var firstDecoded = ""
    private val link: RemoteLink = RemoteLink(adapter, { status = "Waiting for glasses" }, ::message, ::closed, videoPacket = ::onVideo) { id, bytes ->
        if (identity.isNotEmpty() && id == request) waiting?.complete(JSONObject().put("jpeg", bytes))
    }
    /**
     * Paired devices that look like glasses: named so, or offering the HUD's service. Rokid glasses report
     * the same Bluetooth class as headphones, so the class cannot tell them apart.
     */
    fun looksLikeGlasses(d: BluetoothDevice): Boolean = runCatching {
        val name = d.name.orEmpty()
        name.contains("glass", true) || name.contains("rokid", true) || d.uuids?.any { it.uuid == RemoteLink.SERVICE } == true
    }.getOrDefault(false)
    fun devices() {
        if (needsNearby) status="Not connected"
        needsNearby=false; nearbyBlocked=false
        choices = runCatching { adapter?.bondedDevices.orEmpty().filter { it.type != BluetoothDevice.DEVICE_TYPE_LE }
            .sortedWith(compareBy({ !looksLikeGlasses(it) }, { it.name ?: it.address })) }.getOrDefault(emptyList())
        if (choices.isEmpty() && identity.isEmpty() && desired==null) status = "Pair the glasses in Android Bluetooth settings first."
    }
    fun connect(d: BluetoothDevice) {
        if(!linkAllowed())return
        link.stop(); main.removeCallbacks(retry); main.removeCallbacks(timeout)
        desired = d.address; retries = 0; attempt = false; failures = 0; refusals = 0; quickFailures = 0; trouble = null
        prefs.edit().putString("peer", d.address).apply()
        androidx.core.content.ContextCompat.startForegroundService(context,android.content.Intent(context,PhoneLinkService::class.java))
        attemptConnection()
    }
    private fun attemptConnection() {
        if(!linkAllowed())return
        main.removeCallbacks(retry)
        val addr=desired ?: return
        if (adapter?.isEnabled != true) { lost();return }
        val d=adapter.bondedDevices.firstOrNull { it.address==addr }
        if(d==null){disconnect();status="Pair the glasses again in Bluetooth settings.";return}
        attempt=true
        peer = "${d.name ?: "Glasses"} · ${d.address.takeLast(5)}"
        status = if(retries==0)"Connecting…" else "Reconnecting…"
        attemptStarted = SystemClock.elapsedRealtime()
        link.connect(d);main.removeCallbacks(timeout);main.postDelayed(timeout,15000)
    }
    fun disconnect() { prefs.edit().remove("peer").apply(); pauseSelection() }
    fun pauseSelection() {
        desired=null;main.removeCallbacks(retry);trouble=null;failures=0;refusals=0;quickFailures=0
        link.stop();lost()
        PhoneLinkService.stopIfRunning()
    }
    private fun lost() {
        main.removeCallbacks(checkLink)
        attempt=false;onLoss?.invoke()
        clockOffset=null;bestClockRtt=Long.MAX_VALUE
        pov.disconnected()
        stopVideo()
        main.removeCallbacks(timeout)
        onCancelHudRead?.invoke(); liveVisualVoice=false; identity = ""; battery = -1; status = "Not connected"
        playback?.let { onFinished?.invoke(it, false) }; playback = null
        waiting?.completeExceptionally(IllegalStateException("Glasses disconnected."))
        if(desired!=null) {
            main.removeCallbacks(retry)
            if (adapter?.isEnabled != true) {
                // Nothing to try until Bluetooth is back on; the radio receiver retries then.
                status="Bluetooth is off";trouble=LinkTrouble.BluetoothOff
            } else {
                if (trouble==LinkTrouble.BluetoothOff) trouble=null
                status="Reconnecting…"
                main.postDelayed(retry,(1000L shl retries.coerceAtMost(3)).coerceAtMost(MAX_RETRY_MS));retries=(retries+1).coerceAtMost(4)
            }
        }
    }
    /** The link closed by itself. A link that never reached a device report counts toward [trouble]. */
    private fun closed() {
        if (identity.isNotEmpty()) { lost();return }
        val took = SystemClock.elapsedRealtime()-attemptStarted
        android.util.Log.i("GlassesLink","Attempt failed after ${took} ms (opened=${link.lastOpened}): ${link.lastError}")
        // Glasses out of reach fail only after the radio's page timeout, several seconds. A refusal well
        // before that means they answered, but nothing on them listens: the HUD app is not running.
        failed(refused=link.lastOpened, answered=!link.lastOpened && took<QUICK_FAILURE_MS)
    }
    private fun failed(refused: Boolean, answered: Boolean = false) {
        failures++
        if (refused) refusals++
        quickFailures = if (answered) quickFailures+1 else 0
        lost()
        if (desired!=null && adapter?.isEnabled==true) trouble = when {
            // The glasses accepted the radio link and then closed it before reporting: they belong to another phone.
            refusals>=2 -> LinkTrouble.OtherPhone
            quickFailures>=2 -> LinkTrouble.AppClosed
            failures>=3 -> LinkTrouble.Unreachable
            else -> trouble
        }
    }
    private fun message(j: JSONObject) {
        when (j.optString("type")) {
            "voiceGesture","voicePcm","voiceEnd","voiceReady","voiceError","voiceCanceled" -> if(identity.isNotEmpty())onVoice?.invoke(j)
            "workHeard" -> android.util.Log.i("GuideSpeech","Working cue completed and acknowledged after "+
                (android.os.SystemClock.elapsedRealtime() - j.getLong("feedbackAt"))+" ms")
            "setupWords" -> if(identity.isNotEmpty()) onSetupWords?.invoke(j.getString("profile"),j.getJSONObject("words"))
            "readHud" -> if(identity.isNotEmpty()) onReadHud?.invoke(j.getLong("id"),j.getString("text"))
            "cancelHudRead" -> onCancelHudRead?.invoke()
            "practiceGesture","practiceSpeech","practicePcm","practiceSaid","practiceCueDone","volume" -> if(identity.isNotEmpty()) onPractice?.invoke(j)
            "liveVoiceStart","liveVoiceEnd" -> if(observing && j.optString("id")==videoId) {
                onLiveVoiceTurn?.invoke(j.optString("type")=="liveVoiceStart")
            }
            "liveVoicePcm" -> if(observing && j.optString("id")==videoId) {
                val bytes=runCatching { android.util.Base64.decode(j.optString("pcm"),android.util.Base64.NO_WRAP) }.getOrNull()
                if(bytes!=null && bytes.size in 2..3200) onLiveVoice?.invoke(bytes)
            }
            "liveVoiceUlaw" -> if(observing && j.optString("token")==videoId) {
                val bytes=j.opt("bytes") as? ByteArray
                if(bytes!=null && bytes.size in 1..1600) onLiveVoice?.invoke(org.mochiapps.glasses.shared.MuLaw.decode(bytes))
            }
            "liveWearerStart" -> if(observing && j.optString("id")==videoId) onLiveWearerStart?.invoke()
            "liveVoiceCancel" -> if(observing && j.optString("id")==videoId) onLiveVoiceCanceled?.invoke()
            "liveVoiceError" -> if(observing && j.optString("id")==videoId) onLiveVoice?.invoke(null)
            "confirmed" -> if (identity.isNotEmpty()) onConfirm?.invoke(j.optString("ticket"))
            "rejected" -> if (identity.isNotEmpty()) onReject?.invoke(j.optString("ticket"))
            "turnFeedbackEnded" -> if(identity.isNotEmpty()) onFeedbackEnded?.invoke()
            "frameClockReply" -> {
                val now=SystemClock.elapsedRealtime()
                val rtt=now-j.optLong("echo")
                // Video timestamps follow the encoder clock, which stops while the glasses sleep; older peers only send "glass".
                if(rtt in 0..1000 && (rtt<=bestClockRtt || now-clockAt>CLOCK_FRESH_MS)) {
                    bestClockRtt=rtt;clockAt=now;clockOffset=now-rtt/2-j.optLong("video",j.getLong("glass"))
                }
            }
            "masterBegin","masterChunk","masterEnd" -> pov.importMessage(j)
            "onboardStatus" -> pov.onboardStatus(j)
            "povAudioChunk","povAudioReady","povAudioDone" -> pov.audioMessage(j)
            "rokidCaptureStatus" -> nativeStatus=j.optString("text")
            "povLayer" -> if(identity.isNotEmpty()) pov.overlay(j.optString("token"),j.get("bytes") as ByteArray)
            "device" -> {
                hdPreview=j.optBoolean(VideoProtocol.HD_CAPABILITY)
                systemDisplayCapture=j.optBoolean("systemDisplayCapture")
                supportsRokidAR=j.optBoolean("rokidAR")
                onboardStill=j.optBoolean("onboardStill")
                onboardVideo=j.optBoolean("onboard1080")
                if(onboardVideo) sendFrameClock()
                val firstReport = identity.isEmpty()
                lastReport=SystemClock.elapsedRealtime();main.removeCallbacks(checkLink);main.postDelayed(checkLink,15000)
                main.removeCallbacks(timeout);attempt=false; retries=0; failures=0; refusals=0; quickFailures=0; trouble=null; identity = peer; battery = j.optInt("battery", -1)
                videoRotation = j.optInt("videoRotation", 0).takeIf { it in setOf(0, 90, 180, 270) } ?: 0
                liveVisualVoice=j.optBoolean("liveVisualVoice"); status = "Connected"
                if (firstReport) onReady?.invoke()
            }
            "videoEnded" -> if ((video || observing || recorderOwnsCamera) && videoId == j.optString("id")) failVideo(j.optString("error", "Video ended."))
            "dismissed" -> if (identity.isNotEmpty()) {
                if(!(pov.videoActive && pov.camera)) stopVideo()
                waiting?.cancel()
                onDismiss?.invoke()
                link.send(JSONObject().put("type", "dismissAck").put("id",j.optString("id")))
            }
            "playing" -> if (j.optLong("token")==playback) onPlaying?.invoke(j.getLong("token"))
            "speechCanceled" -> {
                val token=j.optLong("token")
                if(token==playback){playback=null;onSpeechCanceled?.invoke(token)}
            }
            "finished" -> if (j.optLong("token") == playback) {
                playback = null; onFinished?.invoke(j.optLong("token"), j.optBoolean("ok"))
            }
            "result" -> if (identity.isNotEmpty() && request == j.optString("id")) waiting?.complete(j)
            "poster" -> if (identity.isNotEmpty()) results.add(GlassAction.Poster.label, j.optString("title"), j.optString("text"))
            "bookmark" -> if (identity.isNotEmpty()) results.bookmarkRequest(j.optString("text"))?.let {
                onBookmarkReply?.invoke(it)
            }
        }
    }
    fun send(type: String, text: String = "") {
        if (identity.isNotEmpty()) link.send(JSONObject().put("type", type).put("text", text.take(6000)))
    }
    fun liveCard(body:String,controls:String,label:String="Visual assistant",icon:String="") {
        if(identity.isNotEmpty()) link.send(JSONObject().put("type","liveCard").put("label",label).put("text",body.take(6000)).put("controls",controls).put("icon",icon))
    }
    fun sendJson(message:JSONObject) { if(identity.isNotEmpty()) link.send(message) }
    fun inputCard(label:String,body:String) {
        if(identity.isNotEmpty()) link.send(JSONObject().put("type","inputCard").put("label",label).put("text",body))
    }

    fun sessionCard(label: String, body: String, ticket: String, handoff: Boolean = false, checked: Boolean = false, gestures: Boolean = false, tip: String = "", visualOnly:Boolean=false, icon:String="") {
        if (identity.isNotEmpty()) link.send(JSONObject().put("type","sessionCard")
            .put("label",label).put("text",body.take(6000)).put("ticket",ticket).put("checked",checked).put("tip",tip).put("handoff",handoff).put("gesturePractice",gestures).put("visualOnly",visualOnly).put("icon",icon))
    }
    /** One photo; [action] tells the glasses what is being read, null for a general look. */
    suspend fun photo(action: GlassAction?): ByteArray {
        if((recorderOwnsCamera || observing) && pov.camera && pov.videoActive && onboardStill)
            return request(JSONObject().put("type","photo").put("subject",action?.name ?: LOOK_LABEL).put("onboardStill",true)).get("jpeg") as ByteArray
        if(recorderOwnsCamera) {
            val id=videoId
            return withTimeout(3000) {
                var frame=latestCamera
                while(frame?.first!=id || SystemClock.elapsedRealtime()-frame.second.time>=1200) {
                    check(videoId==id) { "Recording camera closed" };delay(30);frame=latestCamera
                }
                frame.second.jpeg
            }
        }
        check(!video) { "Stop live video before taking a photo." }
        return request(JSONObject().put("type","photo").put("subject",action?.name ?: LOOK_LABEL)).get("jpeg") as ByteArray
    }

    private val requestLock = kotlinx.coroutines.sync.Mutex()
    private suspend fun request(command: JSONObject): JSONObject = requestLock.withLock { requestLocked(command) }
    private suspend fun requestLocked(command: JSONObject): JSONObject {
        check(identity.isNotEmpty()) { "Glasses disconnected." }
        val id = UUID.randomUUID().toString()
        request = id
        val reply = CompletableDeferred<JSONObject>()
        waiting = reply
        link.send(command.put("id",id))
        try {
            val j = withTimeoutOrNull(55000) { reply.await() } ?: error("Glasses did not respond. Try again.")
            if (j.has("error")) error(j.optString("error"))
            return j
        } finally {
            if (!reply.isCompleted) link.send(JSONObject().put("type","cancel").put("id",id))
            if (waiting === reply) waiting = null
        }
    }
    fun dispose() { disconnect(); link.dispose() }
}
