package app.pillion.android.aa

import android.os.SystemClock
import android.view.Surface
import app.pillion.aa.AaChannel
import app.pillion.aa.AaIdentity
import app.pillion.aa.AaMessages
import app.pillion.aa.AaOutgoing
import app.pillion.aa.AaSessionLogic
import app.pillion.aa.AaType
import app.pillion.aa.AaVideoConfig
import app.pillion.aa.AapFrame
import app.pillion.aa.AapReassembler
import app.pillion.core.Logger
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus

/**
 * Pillion as an Android Auto head unit. Dials Android Auto's developer "head unit server" on
 * 127.0.0.1:5277, runs the version exchange and the TLS handshake tunnelled in AAP frames, then
 * serves the session ([AaSessionLogic]) and decodes the projected video onto [surface].
 *
 * Runs on its own thread and reconnects with backoff until [stop]: the head unit server only accepts
 * connections while the user has started it in Android Auto's developer settings.
 */
class AaHeadUnitSession(
    private val ssl: SSLContext,
    private val surface: Surface,
    private val video: AaVideoConfig,
    private val identity: AaIdentity,
    private val listener: Listener,
    initialNight: Boolean,
) {
    enum class Phase { WaitingForServer, Handshaking, Connected, Projecting, Stopped }

    interface Listener {
        fun onPhase(phase: Phase, detail: String)
    }

    @Volatile private var stopped = false
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var engine: SSLEngine? = null
    @Volatile private var logic: AaSessionLogic? = null
    @Volatile private var night = initialNight
    private var thread: Thread? = null
    private val sendLock = Any()
    // All encrypted sends go through one writer thread: keeps their order, and callers on the main
    // thread (bike buttons, preview buttons) never touch the socket themselves.
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "aa-writer") }
    private var lastKeyframeRequest = 0L

    val isProjecting: Boolean get() = phase == Phase.Projecting
    @Volatile var phase: Phase = Phase.WaitingForServer
        private set

    fun start() {
        thread = Thread(::run, "aa-session").also { it.start() }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        // Polite goodbye so Android Auto returns to its idle state instead of showing an error, then
        // close the socket, which unblocks the reader; the session thread releases the decoder.
        runCatching {
            writer.execute {
                if (engine != null) sendNow(AaMessages.byeByeRequest())
                closeSocket()
            }
            writer.shutdown()
        }.onFailure { closeSocket() }
        setPhase(Phase.Stopped, "stopped")
    }

    fun setNight(isNight: Boolean) {
        night = isNight
        logic?.setNight(isNight)
    }

    /** Tap a key (down + up). */
    fun key(code: Int, longPress: Boolean = false) {
        if (!isProjecting) return
        val t = SystemClock.elapsedRealtimeNanos() / 1000
        send(AaMessages.keyEvent(code, down = true, longPress = longPress, timestampUs = t))
        send(AaMessages.keyEvent(code, down = false, longPress = longPress, timestampUs = t + 1000))
    }

    /** One rotary detent (-1 previous, +1 next). */
    fun rotate(delta: Int) {
        if (!isProjecting) return
        send(AaMessages.rotary(delta, SystemClock.elapsedRealtimeNanos() / 1000))
    }

    private fun setPhase(p: Phase, detail: String) {
        phase = p
        listener.onPhase(p, detail)
    }

    // ---- connection loop ----

    private fun run() {
        var backoffMs = 1500L
        var attempt = 0
        while (!stopped) {
            attempt++
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(HOST, PORT), 1000)
            } catch (e: IOException) {
                runCatching { s.close() }
                if (attempt == 1 || attempt % 10 == 0) {
                    Logger.d("aa: head unit server $HOST:$PORT not reachable (${e.javaClass.simpleName}: ${e.message}) — attempt $attempt")
                }
                setPhase(
                    Phase.WaitingForServer,
                    if (e is ConnectException) "Start the head unit server in Android Auto" else "Can't reach Android Auto: ${e.message}",
                )
                sleep(backoffMs)
                backoffMs = (backoffMs * 3 / 2).coerceAtMost(12_000)
                continue
            }
            socket = s
            backoffMs = 1500
            attempt = 0
            var userExit = false
            try {
                userExit = runSession(s)
            } catch (e: Throwable) {
                if (!stopped) Logger.e("aa: session failed", e)
            } finally {
                closeSocket()
                logic = null
                engine = null
            }
            if (!stopped) {
                setPhase(Phase.WaitingForServer, if (userExit) "Exited Android Auto — reconnecting" else "Disconnected — reconnecting")
                sleep(if (userExit) 5000 else 2000)
            }
        }
    }

    /** Returns true when the session ended because the user tapped Exit in Android Auto. */
    private fun runSession(s: Socket): Boolean {
        setPhase(Phase.Handshaking, "Connecting to Android Auto")
        val input = DataInputStream(s.getInputStream().buffered(64 * 1024))
        out = s.getOutputStream()

        // 1. Version exchange (clear text).
        writeRaw(AapFrame.plain(AaChannel.CONTROL, AaType.VERSION_REQUEST, AaMessages.VERSION_REQUEST_PAYLOAD))
        s.soTimeout = 10_000
        val version = readPlain(input, AaType.VERSION_RESPONSE)
        val v = AaMessages.parseVersionResponse(version)
        Logger.d("aa: phone protocol version ${v?.major}.${v?.minor} status=${v?.status}")
        if (v == null || v.status < 0) throw IOException("version mismatch: $v")

        // 2. TLS handshake, records carried in clear SSL_HANDSHAKE frames. We're the TLS client.
        val e = ssl.createSSLEngine().apply { useClientMode = true }
        handshake(e, input)
        engine = e
        Logger.d("aa: TLS up (${e.session.protocol}, ${e.session.cipherSuite})")

        // 3. Auth complete, then everything is encrypted.
        writeRaw(AapFrame.plain(AaChannel.CONTROL, AaType.AUTH_COMPLETE, AaMessages.AUTH_COMPLETE_PAYLOAD))
        setPhase(Phase.Connected, "Connected — waiting for Android Auto's screen")

        val decoder = AaVideoDecoder(surface, video.width, video.height) { requestKeyframe() }
        var ended = false
        userExitFlag = false
        val l = AaSessionLogic(video, identity, object : AaSessionLogic.Sink {
            override fun send(message: AaOutgoing) = this@AaHeadUnitSession.send(message)
            override fun onVideo(data: ByteArray, offset: Int, length: Int, codecConfig: Boolean) =
                decoder.feed(data, offset, length, codecConfig)
            override fun onProjecting() = setPhase(Phase.Projecting, "Android Auto on the dash")
            override fun onEnded(reason: String, userExit: Boolean) {
                Logger.d("aa: session ended — $reason")
                ended = true
                if (userExit) userExitFlag = true
            }
            override fun log(message: String) = Logger.d("aa: $message")
        })
        l.setNight(night)
        logic = l

        s.soTimeout = 0 // the phone pings; a dead peer shows up as EOF/reset
        val reassembler = AapReassembler()
        val header = ByteArray(AapFrame.HEADER_SIZE)
        try {
            decoder.start()
            while (!stopped && !ended) {
                input.readFully(header)
                val h = AapFrame.parseHeader(header)
                if (h.extraHeader > 0) input.readFully(ByteArray(h.extraHeader))
                val body = ByteArray(h.length)
                input.readFully(body)
                val plain = if (h.isEncrypted) decrypt(e, body) else body
                val msg = reassembler.accept(h, plain) ?: continue
                l.handle(msg)
            }
        } finally {
            decoder.release()
        }
        return userExitFlag
    }

    @Volatile private var userExitFlag = false

    // ---- TLS ----

    private fun handshake(e: SSLEngine, input: DataInputStream) {
        val session = e.session
        val netOut = ByteBuffer.allocate(session.packetBufferSize)
        var appIn = ByteBuffer.allocate(session.applicationBufferSize)
        var netIn = ByteBuffer.allocate(0)
        e.beginHandshake()
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (true) {
            if (SystemClock.elapsedRealtime() > deadline) throw IOException("TLS handshake timed out")
            when (e.handshakeStatus) {
                HandshakeStatus.NEED_WRAP -> {
                    netOut.clear()
                    val r = e.wrap(ByteBuffer.allocate(0), netOut)
                    runTasks(e, r)
                    netOut.flip()
                    if (netOut.hasRemaining()) {
                        val bytes = ByteArray(netOut.remaining()).also { netOut.get(it) }
                        writeRaw(AapFrame.plain(AaChannel.CONTROL, AaType.SSL_HANDSHAKE, bytes))
                    }
                    if (r.status == SSLEngineResult.Status.CLOSED) throw IOException("TLS closed during handshake")
                }
                HandshakeStatus.NEED_UNWRAP -> {
                    if (!netIn.hasRemaining()) netIn = ByteBuffer.wrap(readPlain(input, AaType.SSL_HANDSHAKE))
                    val r = e.unwrap(netIn, appIn)
                    runTasks(e, r)
                    when (r.status) {
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                            val more = readPlain(input, AaType.SSL_HANDSHAKE)
                            netIn = ByteBuffer.allocate(netIn.remaining() + more.size).put(netIn).put(more).also { it.flip() }
                        }
                        SSLEngineResult.Status.BUFFER_OVERFLOW ->
                            appIn = ByteBuffer.allocate(appIn.capacity() * 2)
                        SSLEngineResult.Status.CLOSED -> throw IOException("TLS closed by phone (certificate rejected?)")
                        SSLEngineResult.Status.OK -> Unit
                    }
                }
                HandshakeStatus.NEED_TASK -> runTasks(e, null)
                else -> return // FINISHED / NOT_HANDSHAKING
            }
        }
    }

    private fun runTasks(e: SSLEngine, r: SSLEngineResult?) {
        if (r != null && r.handshakeStatus != HandshakeStatus.NEED_TASK) return
        while (true) (e.delegatedTask ?: return).run()
    }

    private fun decrypt(e: SSLEngine, body: ByteArray): ByteArray {
        val netIn = ByteBuffer.wrap(body)
        var appOut = ByteBuffer.allocate(maxOf(e.session.applicationBufferSize, body.size + 1024))
        while (netIn.hasRemaining()) {
            val r = e.unwrap(netIn, appOut)
            when (r.status) {
                SSLEngineResult.Status.OK -> if (r.bytesConsumed() == 0 && r.bytesProduced() == 0) break
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    val bigger = ByteBuffer.allocate(appOut.capacity() * 2)
                    appOut.flip()
                    bigger.put(appOut)
                    appOut = bigger
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> throw IOException("truncated TLS record (${body.size} B)")
                SSLEngineResult.Status.CLOSED -> throw IOException("TLS closed by phone")
            }
        }
        appOut.flip()
        return ByteArray(appOut.remaining()).also { appOut.get(it) }
    }

    // ---- I/O ----

    /** Read clear frames until one of [type] arrives on the control channel; return its payload. */
    private fun readPlain(input: DataInputStream, type: Int): ByteArray {
        val header = ByteArray(AapFrame.HEADER_SIZE)
        repeat(20) {
            input.readFully(header)
            val h = AapFrame.parseHeader(header)
            if (h.extraHeader > 0) input.readFully(ByteArray(h.extraHeader))
            val body = ByteArray(h.length)
            input.readFully(body)
            if (!h.isEncrypted && body.size >= 2 && AapFrame.readType(body) == type) {
                return body.copyOfRange(2, body.size)
            }
            Logger.d("aa: ignoring frame ch=${h.channel} flags=${h.flags} len=${h.length} while waiting for type $type")
        }
        throw IOException("no message of type $type from the phone")
    }

    /** Encrypt and send one message, asynchronously and in order. Safe from any thread. */
    fun send(message: AaOutgoing) {
        if (stopped) return
        runCatching { writer.execute { sendNow(message) } }
    }

    private fun sendNow(message: AaOutgoing) {
        val e = engine ?: return
        val plain = AapFrame.typed(message.type, message.payload)
        synchronized(sendLock) {
            try {
                val netOut = ByteBuffer.allocate(e.session.packetBufferSize + plain.size)
                val r = e.wrap(ByteBuffer.wrap(plain), netOut)
                if (r.status != SSLEngineResult.Status.OK) throw IOException("wrap: ${r.status}")
                netOut.flip()
                val enc = ByteArray(netOut.remaining()).also { netOut.get(it) }
                val o = out ?: return
                o.write(AapFrame.frame(message.channel, AapFrame.encryptedFlags(message.channel, message.type), enc))
                o.flush()
            } catch (t: Throwable) {
                Logger.d("aa: send $message failed: ${t.message}")
            }
        }
    }

    private fun writeRaw(frame: ByteArray) {
        synchronized(sendLock) {
            val o = out ?: throw IOException("not connected")
            o.write(frame)
            o.flush()
        }
    }

    /** Make the phone send a fresh IDR by cycling video focus (throttled to 1/s). */
    private fun requestKeyframe() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyframeRequest < 1000) return
        lastKeyframeRequest = now
        Logger.d("aa: requesting a keyframe (video focus cycle)")
        send(AaMessages.videoFocus(projected = false, unsolicited = false))
        Thread {
            sleep(100)
            send(AaMessages.videoFocus(projected = true, unsolicited = true))
        }.start()
    }

    private fun closeSocket() {
        runCatching { socket?.close() }
        socket = null
        out = null
    }

    private fun sleep(ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        while (!stopped && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 5277
    }
}
