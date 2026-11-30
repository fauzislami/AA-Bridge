package dev.caraalink.link

import android.hardware.usb.UsbAccessory
import android.os.Process
import android.view.MotionEvent
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.usb.UsbAccessoryConnection
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * WebLink (Abalta) wire format, as used by Pioneer AVH/DMH and other WebLink head units.
 * Every message is `"WL"`, int16 command, int32 payload length, payload; all little-endian.
 * Layouts from MeowPlay (github.com/scasia/meowplay, GPL-3.0), com.weblink.sdk.WebLinkProtocol.
 */
object WlFrames {
    const val HEADER = 8
    const val MAGIC_W: Byte = 0x57
    const val MAGIC_L: Byte = 0x4C

    const val CMD_FILL_RECTANGLE = 1
    const val CMD_VIDEO_CONFIG = 32
    const val CMD_VIDEO_CONTROL = 33
    const val CMD_STATUS_QUERY = 49
    const val CMD_CHANNEL_CONTROL = 71
    const val CMD_TOUCH = 72
    const val CMD_CLIENT_FEATURES = 75
    const val CMD_PING = 76
    const val CMD_AUDIO_CHANNEL_CONFIG = 82
    const val CMD_AUDIO_CONTROL = 83
    const val CMD_DEVICE_IDENTITY = 128

    const val PING_RESPONSE = 1
    const val PING_REGULAR = 2

    /** Codec id for H.264 in VideoConfig and FillRectangle. */
    const val CODEC_H264 = 2
    /** FillRectangle's app id for the primary, active application. */
    const val APP_PRIMARY = 1

    const val TOUCH_DOWN = 1
    const val TOUCH_MOVE = 2
    /** Pioneer units end a touch with 3. */
    const val TOUCH_UP = 3
    /** JVC units (KW-M540BT) end a touch with 8. */
    const val TOUCH_UP_JVC = 8

    /** Anything that isn't a press or a move lifts the finger; the end state differs by brand. */
    fun endsTouch(state: Int) = state != TOUCH_DOWN && state != TOUCH_MOVE

    const val DEFAULT_ENCODER_PARAMS = "2:bitrate=2500000,maxKeyFrameInterval=30"

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    fun frame(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        le(HEADER + payload.size).put(MAGIC_W).put(MAGIC_L).putShort(cmd.toShort()).putInt(payload.size).put(payload).array()

    fun ping(flag: Int): ByteArray = frame(CMD_PING, byteArrayOf(flag.toByte(), 0))

    /** A list of (int16 id, int32 length, UTF-8 value) string properties, as WebLink Host announces itself. */
    fun deviceIdentity(appName: String, clientVersion: String, osVersion: String): ByteArray {
        val props = listOf(
            1 to "WebLinkHost", 2 to appName, 4 to "Android", 5 to "Automotive Adapter",
            8 to "Android", 9 to osVersion, 10 to appName, 11 to "WebLink", 12 to clientVersion, 13 to "2.4.6",
        )
        val out = ByteArrayOutputStream()
        for ((id, value) in props) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out.write(le(6).putShort(id.toShort()).putInt(bytes.size).array())
            out.write(bytes)
        }
        return frame(CMD_DEVICE_IDENTITY, out.toByteArray())
    }

    class VideoConfig(
        val sourceWidth: Int, val sourceHeight: Int,
        val clientWidth: Int, val clientHeight: Int,
        val encoding: Int, val encoderParams: String?,
    )

    fun videoConfig(srcW: Int, srcH: Int, clientW: Int, clientH: Int, codec: Int, params: String?): ByteArray {
        val p = params?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        return frame(CMD_VIDEO_CONFIG, le(20 + p.size).putInt(srcW).putInt(srcH).putInt(clientW).putInt(clientH).putInt(codec).put(p).array())
    }

    fun parseVideoConfig(p: ByteArray): VideoConfig? {
        if (p.size < 20) return null
        val bb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        val params = if (p.size > 20) String(p, 20, p.size - 20, Charsets.UTF_8).trimEnd('\u0000') else null
        return VideoConfig(bb.getInt(0), bb.getInt(4), bb.getInt(8), bb.getInt(12), bb.getInt(16), params)
    }

    /** One H.264 access unit (Annex B) for the car's decoder: width, height, codec, app id, then the bytes. */
    fun fillRectangle(width: Int, height: Int, au: ByteArray, prefix: ByteArray? = null): ByteArray {
        val extra = prefix?.size ?: 0
        val payloadLen = 16 + extra + au.size
        return le(HEADER + payloadLen).put(MAGIC_W).put(MAGIC_L).putShort(CMD_FILL_RECTANGLE.toShort()).putInt(payloadLen)
            .putInt(width).putInt(height).putInt(CODEC_H264).putInt(APP_PRIMARY)
            .apply { if (prefix != null) put(prefix) }.put(au).array()
    }

    class Touch(val id: Int, val x: Int, val y: Int, val state: Int, val pressure: Float)

    /** int32 (unknown), int32 count, then count × (id, x, y, state, float pressure). */
    fun parseTouches(p: ByteArray): List<Touch> {
        if (p.size < 8) return emptyList()
        val bb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        val count = bb.getInt(4)
        val out = ArrayList<Touch>()
        var off = 8
        var i = 0
        while (i < count && off + 20 <= p.size) {
            out += Touch(bb.getInt(off), bb.getInt(off + 4), bb.getInt(off + 8), bb.getInt(off + 12), bb.getFloat(off + 16))
            off += 20
            i++
        }
        return out
    }

    fun nalType(au: ByteArray): Int {
        val i = if (au.size > 3 && au[2].toInt() == 1) 3 else 4
        return if (au.size > i) au[i].toInt() and 0x1F else -1
    }
}

/** Splits the car's byte stream into WebLink messages, skipping anything before a `WL` magic. */
class WlReader(
    private val onMessage: (cmd: Int, payload: ByteArray) -> Unit,
    private val onJunk: (ByteArray) -> Unit = {},
) {
    private var buf = ByteArray(0)

    fun feed(data: ByteArray, len: Int) {
        buf += data.copyOf(len)
        var pos = 0
        while (buf.size - pos >= WlFrames.HEADER) {
            if (buf[pos] != WlFrames.MAGIC_W || buf[pos + 1] != WlFrames.MAGIC_L) {
                val next = indexOfMagic(pos + 1)
                onJunk(buf.copyOfRange(pos, if (next < 0) buf.size - 1 else next))
                pos = if (next < 0) buf.size - 1 else next
                continue
            }
            val bb = ByteBuffer.wrap(buf, pos, WlFrames.HEADER).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = bb.getShort(pos + 2).toInt() and 0xFFFF
            val len2 = bb.getInt(pos + 4)
            if (len2 < 0 || len2 > MAX_PAYLOAD) {
                onJunk(buf.copyOfRange(pos, pos + 2))
                pos += 2
                continue
            }
            if (buf.size - pos < WlFrames.HEADER + len2) break
            val payload = buf.copyOfRange(pos + WlFrames.HEADER, pos + WlFrames.HEADER + len2)
            pos += WlFrames.HEADER + len2
            onMessage(cmd, payload)
        }
        buf = buf.copyOfRange(pos, buf.size)
    }

    private fun indexOfMagic(from: Int): Int {
        for (i in from until buf.size - 1) if (buf[i] == WlFrames.MAGIC_W && buf[i + 1] == WlFrames.MAGIC_L) return i
        return -1
    }

    companion object {
        private const val MAX_PAYLOAD = 10 * 1024 * 1024
    }
}

/**
 * WebLink's cable protocol on the accessory fd, feeding the same [MirrorHost] as CarbitLink and QDLink.
 * The phone opens with ping, identity and a video proposal; the car answers with its own VideoConfig,
 * after which Android Auto's frames go out as FillRectangle messages and touches come back.
 */
class WebLinkTransport(
    private val conn: UsbAccessoryConnection,
    private val logger: DiagnosticLogger,
    private val host: MirrorHost,
    private val onClosed: (String) -> Unit,
) : CarTransport {

    private val queue = LinkedBlockingQueue<Queued>()
    private val closed = AtomicBoolean()
    private var writer: Thread? = null
    private var timer: Thread? = null
    private val startedAt = System.currentTimeMillis()
    @Volatile private var lastReadAt = startedAt
    @Volatile private var writeSince = 0L
    @Volatile private var reads = 0
    @Volatile private var carSpoke = false
    @Volatile private var configured = false
    @Volatile private var carW = DEFAULT_W
    @Volatile private var carH = DEFAULT_H
    @Volatile private var framesSent = 0L
    private var touches = 0
    private var activeFinger: Int? = null
    private var other = 0
    private val video = VideoStream()

    fun start() {
        val a = conn.accessory
        logger.log("WL accessory: manufacturer=${a.manufacturer} model=${a.model} version=${a.version} " +
            "description=${a.description} uri=${a.uri}")
        writer = thread(name = "WebLink-writer", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            writeLoop()
        }
        logger.log("WL TX: ping, identity, video proposal ${carW}x$carH")
        send(WlFrames.ping(WlFrames.PING_REGULAR))
        send(identity())
        send(WlFrames.videoConfig(carW, carH, carW, carH, WlFrames.CODEC_H264, WlFrames.DEFAULT_ENCODER_PARAMS))
        thread(name = "WebLink-reader", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            readLoop()
        }
        timer = thread(name = "WebLink-timer", isDaemon = true) { timerLoop() }
    }

    override fun stop(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        logger.log("WL session closed: $reason (reads=$reads videoFrames=$framesSent)")
        host.onDataStreamClosed(video)
        writer?.interrupt()
        timer?.interrupt()
        conn.close()
        onClosed(reason)
    }

    private fun identity() = WlFrames.deviceIdentity(APP_NAME, CLIENT_VERSION, android.os.Build.VERSION.RELEASE ?: "11")

    private fun send(frame: ByteArray, video: Boolean = false) {
        if (closed.get()) return
        queue.put(Queued(frame, video))
    }

    private fun writeLoop() {
        try {
            while (!closed.get()) {
                val f = queue.take()
                writeSince = System.currentTimeMillis()
                conn.output.write(f.bytes)
                writeSince = 0L
            }
        } catch (_: InterruptedException) {
        } catch (e: IOException) {
            stop("write failed: ${e.message}")
        }
    }

    private fun readLoop() {
        val buf = ByteArray(16 * 1024)
        val reader = WlReader(::onMessage) { junk -> logger.logBytes("WL RX junk", junk, minOf(junk.size, 64)) }
        try {
            while (!closed.get()) {
                val n = conn.input.read(buf)
                if (n < 0) {
                    stop("read failed: end of stream")
                    return
                }
                if (n == 0) continue
                lastReadAt = System.currentTimeMillis()
                carSpoke = true
                if (++reads <= RAW_READS_LOGGED) logger.logBytes("WL RX raw #$reads", buf, minOf(n, 128))
                reader.feed(buf, n)
            }
        } catch (e: IOException) {
            stop("read failed: ${e.message}")
        }
    }

    /** Heartbeat every 500 ms, as WebLink Host does; start anyway on the proposal if the car never sends VideoConfig. */
    private fun timerLoop() {
        try {
            while (!closed.get()) {
                Thread.sleep(PING_MS)
                send(WlFrames.ping(WlFrames.PING_REGULAR))
                val now = System.currentTimeMillis()
                if (!configured && now - startedAt >= CONFIG_FALLBACK_MS) {
                    logger.log("WL: no VideoConfig from the car after ${CONFIG_FALLBACK_MS}ms, streaming at the proposed ${carW}x$carH")
                    configure()
                }
                watchdog(now, startedAt, lastReadAt, carSpoke, writeSince)?.let { stop(it); return }
            }
        } catch (_: InterruptedException) {
        }
    }

    private fun onMessage(cmd: Int, p: ByteArray) {
        when (cmd) {
            WlFrames.CMD_PING -> {
                // Bit 0 marks a response; answer anything else.
                if (p.isEmpty() || p[0].toInt() and 1 == 0) send(WlFrames.ping(WlFrames.PING_RESPONSE))
            }
            WlFrames.CMD_DEVICE_IDENTITY -> {
                logger.log("WL RX: car identity (${p.size} bytes)")
                send(identity())
            }
            WlFrames.CMD_VIDEO_CONFIG -> {
                val vc = WlFrames.parseVideoConfig(p) ?: run { logger.logBytes("WL RX short VideoConfig", p, p.size); return }
                logger.log("WL RX: VideoConfig source=${vc.sourceWidth}x${vc.sourceHeight} client=${vc.clientWidth}x${vc.clientHeight} " +
                    "encoding=${vc.encoding} params=${vc.encoderParams}")
                if (vc.clientWidth > 0 && vc.clientHeight > 0) {
                    carW = vc.clientWidth and 1.inv()
                    carH = vc.clientHeight and 1.inv()
                }
                val params = vc.encoderParams?.takeIf { it.isNotBlank() } ?: WlFrames.DEFAULT_ENCODER_PARAMS
                send(WlFrames.videoConfig(carW, carH, carW, carH, WlFrames.CODEC_H264, params))
                configure(bitRateFrom(params))
            }
            WlFrames.CMD_VIDEO_CONTROL -> {
                val action = if (p.size >= 4) ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN).getInt(0) else 0
                logger.log("WL RX: VideoControl $action (${if (action == 0) "start" else "stop"})")
                if (action == 0) {
                    if (!configured) configure()
                    host.onStartVideo()
                }
            }
            WlFrames.CMD_TOUCH -> onTouch(p)
            else -> if (other++ < OTHER_LOGGED) logger.logBytes("WL RX cmd=$cmd len=${p.size}", p, minOf(p.size, 32))
        }
    }

    private fun configure(bitRate: Int = 0) {
        val first = !configured
        configured = true
        logger.log("WL video: ${carW}x$carH fps=$FPS bitRate=${bitRate.takeIf { it > 0 } ?: "app setting"}")
        host.onCaptureConfig(CaptureConfig(carW, carH, FPS, 1, bitRate, 0, 0, 0, align = 2))
        if (first) host.onDataStreamOpen(video) else host.onStartVideo()
    }

    private fun onTouch(p: ByteArray) {
        for (t in WlFrames.parseTouches(p)) {
            if (touches++ < TOUCHES_LOGGED) logger.log("WL touch id=${t.id} state=${t.state} x=${t.x} y=${t.y}")
            // The car display is single-touch; follow the finger that went down first.
            val ev = when {
                t.state == WlFrames.TOUCH_DOWN -> {
                    val held = activeFinger
                    if (held != null && held != t.id) continue
                    // A press on a finger we still think is down means its lift was lost: end that one first.
                    if (held != null) host.onTouch(MotionEvent.ACTION_UP, t.x, t.y)
                    activeFinger = t.id
                    MotionEvent.ACTION_DOWN
                }
                activeFinger != t.id -> continue
                t.state == WlFrames.TOUCH_MOVE -> MotionEvent.ACTION_MOVE
                else -> {
                    activeFinger = null
                    MotionEvent.ACTION_UP
                }
            }
            host.onTouch(ev, t.x, t.y)
        }
    }

    /** CarSession hands over int32 LE length + Annex-B access units, as on CarbitLink's data channel. */
    private inner class VideoStream : MirrorStream {
        override val localId = 0
        override val closed get() = this@WebLinkTransport.closed.get()
        private var parameterSets: ByteArray? = null

        override fun write(data: ByteArray) {
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            while (bb.remaining() >= 4) {
                val n = bb.int
                if (n <= 0 || n > bb.remaining()) return
                val au = ByteArray(n).also { bb.get(it) }
                val nal = WlFrames.nalType(au)
                if (nal == 7) {
                    // The car's decoder starts from SPS/PPS sent on their own, then again ahead of each key frame.
                    parameterSets = au
                    send(WlFrames.fillRectangle(carW, carH, au), video = true)
                    continue
                }
                val prefix = if (nal != 1) parameterSets else null
                send(WlFrames.fillRectangle(carW, carH, au, prefix), video = true)
                framesSent++
                if (framesSent <= 3) logger.log("WL video frame #$framesSent ($n bytes, nal $nal)")
            }
        }

        override fun backlogAgeMs() = queue.peek()?.ageMs() ?: 0L

        // Pings and replies stay queued; only video is dropped.
        override fun clearBacklog() {
            queue.removeIf { it.video }
        }
    }

    companion object {
        private val MANUFACTURERS = setOf("Abalta Technologies", "com.foryouge", "com.jvckenwood")
        private val MODELS = setOf("WebLinkHost", "XL_AVH", "weblinkClient", "smartlinkClient")

        fun matches(accessory: UsbAccessory): Boolean = matches(accessory.manufacturer, accessory.model)

        fun matches(manufacturer: String?, model: String?): Boolean =
            manufacturer in MANUFACTURERS || model in MODELS

        private const val APP_NAME = "AA Bridge"
        private const val CLIENT_VERSION = "1.0.0"
        private const val DEFAULT_W = 1024
        private const val DEFAULT_H = 600
        private const val FPS = 30
        private const val PING_MS = 500L
        private const val CONFIG_FALLBACK_MS = 2_000L
        private const val RAW_READS_LOGGED = 12
        private const val TOUCHES_LOGGED = 200
        private const val OTHER_LOGGED = 50
        private const val SILENT_CLOSE_MS = 10_000L
        private const val STUCK_CLOSE_MS = 10_000L
        private const val NEVER_SPOKE_CLOSE_MS = 15_000L

        /** `bitrate=N` from the car's encoder parameters, e.g. "2:bitrate=2500000,maxKeyFrameInterval=30"; 0 if absent. */
        internal fun bitRateFrom(params: String): Int =
            Regex("""bitrate=(\d+)""").find(params)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        /** Why to end a session the car stopped serving, so the service can reopen it; null while it's healthy. */
        internal fun watchdog(now: Long, startedAt: Long, lastReadAt: Long, carSpoke: Boolean, writeSince: Long): String? {
            val silent = now - lastReadAt
            val stuck = if (writeSince == 0L) 0L else now - writeSince
            return when {
                carSpoke && silent >= SILENT_CLOSE_MS -> "watchdog: no bytes from the car for ${silent / 1000}s"
                stuck >= STUCK_CLOSE_MS -> "watchdog: a write has been stuck for ${stuck / 1000}s"
                !carSpoke && now - startedAt >= NEVER_SPOKE_CLOSE_MS -> "watchdog: the car sent nothing for ${NEVER_SPOKE_CLOSE_MS / 1000}s"
                else -> null
            }
        }
    }
}
