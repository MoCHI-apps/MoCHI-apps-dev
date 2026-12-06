package org.mochiapps.glasses.shared

import android.annotation.SuppressLint
import android.bluetooth.*
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlinx.coroutines.CompletableDeferred
import java.util.UUID
import java.util.concurrent.Executors

/** Foreground, authenticated Bluetooth Classic link between two bonded devices. UI callbacks run on main. */
@SuppressLint("MissingPermission")
class RemoteLink(private val adapter: BluetoothAdapter?,
    private val opened: (BluetoothDevice) -> Unit,
    private val received: (JSONObject) -> Unit,
    private val closed: () -> Unit,
    private val videoPacket: ((String, Long, Int, ByteArray) -> Unit)? = null,
    private val picture: ((String, ByteArray) -> Unit)? = null) {
    companion object {
        const val MAX_IMAGE = 1024 * 1024
        /** The RFCOMM service the glasses offer to their phone. */
        val SERVICE: UUID = UUID.fromString("3924bc82-d522-40da-89dc-0aee99e6a131")
    }
    private val uuid = SERVICE
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var server: BluetoothServerSocket? = null
    /** Why the last connection closed, read from the closed callback: whether it had opened, and the error. */
    @Volatile var lastOpened = false; private set
    @Volatile var lastError: String? = null; private set

    fun connect(device: BluetoothDevice) = run(device)
    fun listen() = run(null)

    private fun run(device: BluetoothDevice?) {
        stop()
        val gen = generation
        Thread {
            val speechDecoder = java.util.zip.Inflater(true)
            var didOpen = false
            var error: String? = null
            try {
                val s = if (device != null) {
                    device.createRfcommSocketToServiceRecord(uuid).also {
                        synchronized(this) { if (gen != generation) { it.close(); return@Thread }; socket = it }
                        it.connect()
                    }
                } else {
                    val listener = adapter?.listenUsingRfcommWithServiceRecord("MoCHI-Glasses", uuid) ?: return@Thread
                    synchronized(this) { if (gen != generation) { listener.close(); return@Thread }; server = listener }
                    listener.use { it.accept() }
                }
                s.use {
                    if (it.remoteDevice.bondState != BluetoothDevice.BOND_BONDED) return@Thread
                    synchronized(this) { if (gen != generation) return@Thread; socket = it }
                    didOpen = true
                    main.post { if (gen == generation) opened(it.remoteDevice) }
                    val input = DataInputStream(it.inputStream)
                    while (gen == generation) {
                        val message = JSONObject(input.readUTF())
                        if (message.optString("type") == "pcmBlock") {
                            val pcmSize = message.getInt("pcmSize")
                            val size = message.getInt("size")
                            require(pcmSize in 1..SpeechBlock.LIMIT && size in 1..pcmSize)
                            val packet = ByteArray(size)
                            input.readFully(packet)
                            val block = SpeechBlock.decode(packet, pcmSize, speechDecoder)
                            val pcm = if (message.optBoolean("ulaw")) MuLaw.decode(block) else block
                            main.post { if (gen == generation) received(message.put("bytes", pcm)) }
                        } else if (message.optString("type") in setOf("povLayer","povAudioChunk","masterChunk","liveVoiceUlaw")) {
                            val size=message.getInt("size")
                            require(size in 0..MAX_IMAGE)
                            val bytes=ByteArray(size)
                            input.readFully(bytes)
                            main.post { if(gen==generation) received(message.put("bytes",bytes)) }
                        } else if (message.optString("type") == "jpeg") {
                            val size = message.getInt("size")
                            require(picture != null && size in 1..MAX_IMAGE)
                            val bytes = ByteArray(size)
                            input.readFully(bytes)
                            main.post { if (gen == generation) picture.invoke(message.getString("id"), bytes) }
                        } else if (message.optString("type") == "avc") {
                            val size = message.getInt("size")
                            require(videoPacket != null && size in 1..VideoProtocol.MAX_PACKET)
                            val bytes = ByteArray(size)
                            input.readFully(bytes)
                            if (gen == generation) videoPacket.invoke(message.getString("id"), message.getLong("pts"), message.getInt("flags"), bytes)
                        } else main.post { if (gen == generation) received(message) }
                    }
                }
            } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName } finally {
                speechDecoder.end()
                main.post { if (gen == generation) { lastOpened = didOpen; lastError = error; stop(); closed() } }
            }
        }.start()
    }

    suspend fun sendHud(token:String,png:ByteArray) {
        sendCaptureBytes("povLayer",token,png,"")
    }
    suspend fun sendCaptureBytes(type:String,token:String,png:ByteArray,track:String) {
        require(png.size<=MAX_IMAGE)
        val sent=CompletableDeferred<Unit>()
        write(JSONObject().put("type",type).put("track",track).put("token",token).put("size",png.size),png,sent)
        sent.await()
    }
    fun sendImage(id: String, bytes: ByteArray) {
        require(bytes.size in 1..MAX_IMAGE)
        write(JSONObject().put("type","jpeg").put("size",bytes.size).put("id",id), bytes)
    }

    suspend fun sendSpeechBlock(id: Long, input: ByteArray, offset: Int, size: Int, encoder: java.util.zip.Deflater): Int {
        val packet = SpeechBlock.encode(input, offset, size, encoder)
        val header = JSONObject().put("type","pcmBlock").put("token",id).put("pcmSize",size).put("size",packet.size)
        val sent = CompletableDeferred<Unit>()
        write(header, packet, sent)
        sent.await()
        return packet.size + header.toString().length + 2
    }

    /** One block of speech as μ-law: half the bytes of PCM16, and no compression work on either side. */
    suspend fun sendSpeechUlaw(id: Long, input: ByteArray, offset: Int, size: Int): Int {
        val packet = MuLaw.encode(input, offset, size)
        val header = JSONObject().put("type","pcmBlock").put("token",id).put("pcmSize",packet.size).put("size",packet.size).put("ulaw",true)
        val sent = CompletableDeferred<Unit>()
        write(header, packet, sent)
        sent.await()
        return packet.size + header.toString().length + 2
    }

    suspend fun sendAndWait(message: JSONObject) {
        val sent = CompletableDeferred<Unit>()
        write(message, null, sent)
        sent.await()
    }

    fun send(message: JSONObject) = write(message, null)

    // Wait for each socket write. A slow radio must not accumulate old camera frames in the writer queue.
    suspend fun sendVideo(id: String, pts: Long, flags: Int, bytes: ByteArray) {
        require(bytes.size in 1..VideoProtocol.MAX_PACKET)
        val sent = CompletableDeferred<Unit>()
        write(JSONObject().put("type", "avc").put("id", id).put("pts", pts)
            .put("flags", flags).put("size", bytes.size), bytes, sent)
        sent.await()
    }

    private fun write(message: JSONObject, payload: ByteArray?, sent: CompletableDeferred<Unit>? = null) {
        val s = socket
        val data = message.toString()
        if (s == null || data.length > 16000) {
            sent?.completeExceptionally(java.io.IOException("Connection unavailable"))
            return
        }
        writer.execute {
            try {
                check(socket === s) { "Connection changed" }
                DataOutputStream(s.outputStream).apply { writeUTF(data); if (payload != null) write(payload); flush() }
                count(message.optString("type"), data.length + 2 + (payload?.size ?: 0))
                sent?.complete(Unit)
            } catch (e: Exception) {
                sent?.completeExceptionally(e)
                runCatching { s.close() }
            }
        }
    }
    // Bytes written per message type, logged every 10 s (writer thread only).
    private val sentBytes = HashMap<String, Long>()
    private var statsSince = 0L
    private fun count(type: String, bytes: Int) {
        sentBytes[type] = (sentBytes[type] ?: 0L) + bytes
        val now = android.os.SystemClock.elapsedRealtime()
        if (statsSince == 0L) statsSince = now
        if (now - statsSince >= 10000) {
            val seconds = (now - statsSince) / 1000.0
            android.util.Log.d("LinkStats", "Sent %.1f KB/s: ".format(sentBytes.values.sum() / 1024.0 / seconds) +
                sentBytes.entries.sortedByDescending { it.value }.joinToString { "%s %.1f".format(it.key, it.value / 1024.0 / seconds) })
            sentBytes.clear(); statsSince = now
        }
    }

    @Synchronized fun stop() {
        generation++
        runCatching { server?.close() }; server = null
        runCatching { socket?.close() }; socket = null
    }
    fun dispose() { stop(); writer.shutdownNow() }
}
