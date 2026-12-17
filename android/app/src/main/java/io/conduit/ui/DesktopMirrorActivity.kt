package io.conduit.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import io.conduit.logging.ConduitLog
import io.conduit.network.VideoKind
import io.conduit.network.SendStatus
import io.conduit.network.VideoRequest
import io.conduit.network.VideoTransport
import kotlinx.coroutines.runBlocking
import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import io.conduit.runtime.ConduitRuntime
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen viewer for the PC's desktop, with direct-touch control. Sends `desktop-start`, listens
 * on port 5466 for the PC's H.264 stream (the PC connects out to us), decodes it into a SurfaceView,
 * and turns touches into absolute `pc-input` packets: tap = click there, drag = press-move-release,
 * long-press = right-click, two-finger drag = scroll. The inverse of ScreenStreamer (which mirrors
 * this phone's screen to the PC).
 */
class DesktopMirrorActivity : Activity() {
    private val log = ConduitLog.tag("Desktop")

    companion object {
        const val EXTRA_DEVICE_ID = "deviceId"
        const val EXTRA_DEVICE_NAME = "deviceName"
        private const val PORT = 5466
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val LONG_PRESS_MS = 450L
        private const val TOUCH_SLOP = 16f
        private const val SCROLL_STEP = 40f   // px per wheel notch
        private const val TRACKPAD_SENS = 2.2f // relative-move multiplier on the trackpad pad
    }

    private var deviceId: String? = null
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var pcKeyboard: PcKeyboardView
    private lateinit var trackpad: View

    @Volatile private var surface: Surface? = null
    private val surfaceLatch = CountDownLatch(1)
    @Volatile private var running = false

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var stream: VideoTransport? = null
    @Volatile private var request: VideoRequest? = null
    private var codec: MediaCodec? = null
    private var receiver: Thread? = null

    // ---- lifecycle ----------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deviceId = intent.getStringExtra(EXTRA_DEVICE_ID)
        val id = deviceId
        val video = id?.let { ConduitRuntime.node?.createVideoRequest(it, VideoKind.DESKTOP) }
        if (video == null) { finish(); return }
        request = video

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        goImmersive()

        buildUi()
        setContentView(root)

        running = true
        startReceiver(video)
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface = holder.surface
                surfaceLatch.countDown()
            }
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { surface = null }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        surfaceView.setOnTouchListener { _, e -> onTouch(e); true }

        // Optional relative trackpad: a small translucent pad you drag like a laptop touchpad for
        // precise cursor control (direct-touch on the picture stays available when it's hidden).
        val pad = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.argb(96, 12, 22, 34))       // translucent navy
                setStroke(dp(1), Color.argb(140, 0, 200, 220)) // cyan brand edge
            }
            visibility = View.GONE
            setOnTouchListener { _, e -> onTrackpadTouch(e); true }
        }
        pad.addView(TextView(this).apply {
            text = "🖱 trackpad"
            setTextColor(Color.argb(130, 255, 255, 255))
            textSize = 12f
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(pad, FrameLayout.LayoutParams(dp(300), dp(168), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(16); bottomMargin = dp(16)
        })
        trackpad = pad

        // Corner toggles: trackpad on the left, keyboard on the right.
        val padBtn = Button(this).apply {
            text = "🖱"
            setOnClickListener {
                trackpad.visibility = if (trackpad.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        root.addView(padBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START))

        val kbBtn = Button(this).apply {
            text = "⌨"
            setOnClickListener { toggleKeyboard() }
        }
        root.addView(kbBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END))

        // A full laptop-style keyboard along the bottom: function row, real modifiers and arrows so
        // chords (Ctrl+C, Alt+Tab, Ctrl+Alt+Del) reach the PC — things the Android IME can't send.
        pcKeyboard = PcKeyboardView(this).apply {
            visibility = View.GONE
            listener = object : PcKeyboardView.Listener {
                override fun onText(text: String) { pc { put("action", "text"); put("text", text) } }
                override fun onKey(key: String) { pc { put("action", "key"); put("key", key) } }
                override fun onCombo(mods: String, key: String) {
                    pc { put("action", "combo"); put("mods", mods); put("key", key) }
                }
            }
        }
        root.addView(pcKeyboard, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(215), Gravity.BOTTOM))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        running = false
        cancelLongPress()
        cancelTpLongPress()
        if (leftDown) pc { put("action", "up"); put("button", "left") }
        request?.let {
            ConduitRuntime.node?.sendVideo(it, Packet.create(PacketType.DESKTOP_STOP))?.onComplete { result ->
                if (result != SendStatus.TRANSMITTED) log.d("Desktop stop send ended (result=$result)")
            }
        }
        try { serverSocket?.close() } catch (_: Exception) {}
        try { stream?.close() } catch (_: IOException) {}
        receiver?.interrupt()
    }

    private fun goImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
    }

    // ---- receive + decode ---------------------------------------------------

    private fun startReceiver(request: VideoRequest) {
        receiver = thread(name = "desktop-recv") {
            try {
                val server = ServerSocket()
                serverSocket = server
                server.reuseAddress = true
                server.bind(InetSocketAddress(PORT))

                // Now that we're listening, ask the PC to connect and stream.
                if (!running || !request.active) return@thread
                val sent = ConduitRuntime.node?.sendVideo(request,
                    Packet.create(PacketType.DESKTOP_START) { put("port", PORT) })
                if (sent == null || runBlocking { sent.await() } != SendStatus.TRANSMITTED) {
                    finishWithToast("Couldn't request desktop sharing")
                    return@thread
                }

                VideoTransport.accept(server, request).use { video ->
                    stream = video
                    if (!running || !surfaceLatch.await(5, TimeUnit.SECONDS)) return@thread
                    decodeLoop(video)
                }
            } catch (e: java.net.SocketTimeoutException) {
                log.w("PC never connected for desktop mirror")
                finishWithToast("PC didn't start sharing its screen")
            } catch (e: Exception) {
                if (running) log.e(e, "Desktop receive failed")
            } finally {
                try { serverSocket?.close() } catch (_: IOException) {}
                runCatching { codec?.stop() }.onFailure { log.v(it, "Stopping desktop decoder") }
                runCatching { codec?.release() }.onFailure { log.v(it, "Releasing desktop decoder") }
                if (running) ui.post { finish() }
            }
        }
    }

    private fun decodeLoop(video: VideoTransport) {
        val info = MediaCodec.BufferInfo()
        var configured = false
        var ptsUs = 0L

        while (running) video.readFrame { au, length ->
            if (!running) return@readFrame
            if (!configured) {
                // The first access unit is an IDR carrying SPS/PPS; hand those to the codec as
                // codec-specific data, then feed the rest as the first frame.
                val (csd, frame) = splitCsd(au, length)
                val format = MediaFormat.createVideoFormat(MIME, 1920, 1080)
                if (csd != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                val decoder = MediaCodec.createDecoderByType(MIME)
                codec = decoder
                decoder.apply {
                    configure(format, surface, null, 0)
                    start()
                }
                configured = true
                feed(frame, frame.size, ptsUs)
            } else {
                feed(au, length, ptsUs)
            }
            ptsUs += 33_333
            drain(info)
        }
    }

    private fun feed(au: ByteArray, length: Int, ptsUs: Long) {
        val c = codec ?: return
        val index = c.dequeueInputBuffer(10_000)
        if (index >= 0) {
            val buf = c.getInputBuffer(index) ?: return
            buf.clear()
            if (length > buf.remaining()) throw IOException("Video access unit exceeds decoder capacity")
            buf.put(au, 0, length)
            c.queueInputBuffer(index, 0, length, ptsUs, 0)
        }
    }

    private fun drain(info: MediaCodec.BufferInfo) {
        val c = codec ?: return
        var index = c.dequeueOutputBuffer(info, 0)
        while (index >= 0) {
            c.releaseOutputBuffer(index, true) // render to the surface
            index = c.dequeueOutputBuffer(info, 0)
        }
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val f = c.outputFormat
            fitSurface(f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT))
        }
    }

    /** Resize the SurfaceView to the video's aspect so touch coords map 1:1 over the picture. */
    private fun fitSurface(vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0) return
        ui.post {
            val cw = root.width; val ch = root.height
            if (cw == 0 || ch == 0) return@post
            val scale = min(cw.toFloat() / vw, ch.toFloat() / vh)
            val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
            lp.width = (vw * scale).toInt()
            lp.height = (vh * scale).toInt()
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    /** Split an access unit into (SPS/PPS as csd, everything else). csd is null if no SPS is present. */
    private fun splitCsd(au: ByteArray, length: Int): Pair<ByteArray?, ByteArray> {
        var begin = nextStartCode(au, 0, length)
        if (begin == length) return null to au.copyOf(length)
        val csd = ByteArray(length)
        var csdLen = 0
        val frame = ByteArray(length)
        var frameLen = 0
        while (begin < length) {
            val header = begin + if (au[begin + 2] == 1.toByte()) 3 else 4
            val end = nextStartCode(au, header + 1, length)
            val nalType = au[header].toInt() and 0x1F
            if (nalType == 7 || nalType == 8) { // SPS / PPS
                System.arraycopy(au, begin, csd, csdLen, end - begin); csdLen += end - begin
            } else {
                System.arraycopy(au, begin, frame, frameLen, end - begin); frameLen += end - begin
            }
            begin = end
        }
        val csdOut = if (csdLen == 0) null else csd.copyOf(csdLen)
        val frameOut = if (frameLen == 0) au.copyOf(length) else frame.copyOf(frameLen)
        return csdOut to frameOut
    }

    /** Returns the next Annex-B start code with a NAL header inside the access unit. */
    private fun nextStartCode(data: ByteArray, from: Int, length: Int): Int {
        for (i in from until length - 3) {
            if (data[i] != 0.toByte() || data[i + 1] != 0.toByte()) continue
            if (data[i + 2] == 1.toByte() ||
                (i + 4 < length && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte())) return i
        }
        return length
    }

    // ---- touch -> pc-input --------------------------------------------------

    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var leftDown = false
    private var rightDone = false
    private var scrolling = false
    private var scrollAccum = 0f
    private var lastScrollY = 0f
    private var longPress: Runnable? = null

    private fun onTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                moved = false; leftDown = false; rightDone = false; scrolling = false
                val nx = nx(e.x); val ny = ny(e.y)
                pc { put("action", "moveabs"); put("x", nx); put("y", ny) }
                longPress = Runnable {
                    if (!moved && !scrolling) {
                        rightDone = true
                        pc { put("action", "tap"); put("x", nx(downX)); put("y", ny(downY)); put("button", "right") }
                    }
                }
                ui.postDelayed(longPress!!, LONG_PRESS_MS)
            }

            MotionEvent.ACTION_POINTER_DOWN -> { // second finger => scroll gesture
                cancelLongPress()
                if (leftDown) { pc { put("action", "up"); put("button", "left") }; leftDown = false }
                scrolling = true
                scrollAccum = 0f
                lastScrollY = avgY(e)
            }

            MotionEvent.ACTION_MOVE -> {
                if (scrolling && e.pointerCount >= 2) {
                    val y = avgY(e)
                    scrollAccum += y - lastScrollY
                    lastScrollY = y
                    while (abs(scrollAccum) >= SCROLL_STEP) {
                        // Natural direct-touch scrolling: dragging the content up (fingers up,
                        // negative dy) moves the view down = wheel down (negative notch), and
                        // vice-versa. This matches how the page follows your fingers on the phone.
                        val notch = if (scrollAccum > 0) 120 else -120
                        pc { put("action", "scroll"); put("amount", notch) }
                        scrollAccum -= if (scrollAccum > 0) SCROLL_STEP else -SCROLL_STEP
                    }
                } else if (!scrolling && e.pointerCount == 1) {
                    if (!moved && abs(e.x - downX) + abs(e.y - downY) > TOUCH_SLOP) {
                        moved = true
                        cancelLongPress()
                        if (!rightDone) { pc { put("action", "down"); put("button", "left") }; leftDown = true }
                    }
                    pc { put("action", "moveabs"); put("x", nx(e.x)); put("y", ny(e.y)) }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPress()
                if (leftDown) {
                    pc { put("action", "up"); put("button", "left") }
                    leftDown = false
                } else if (!rightDone && !scrolling && !moved) {
                    pc { put("action", "tap"); put("x", nx(e.x)); put("y", ny(e.y)); put("button", "left") }
                }
                scrolling = false
            }
        }
    }

    // ---- relative trackpad (the optional pad) -------------------------------

    private var tpDownX = 0f
    private var tpDownY = 0f
    private var tpLastX = 0f
    private var tpLastY = 0f
    private var tpMoved = false
    private var tpRightDone = false
    private var tpScrolling = false
    private var tpScrollAccum = 0f
    private var tpLastScrollY = 0f
    private var tpRemX = 0f   // sub-pixel carry so slow drags aren't lost to rounding
    private var tpRemY = 0f
    private var tpLongPress: Runnable? = null

    private fun onTrackpadTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tpDownX = e.x; tpDownY = e.y; tpLastX = e.x; tpLastY = e.y
                tpMoved = false; tpRightDone = false; tpScrolling = false
                tpRemX = 0f; tpRemY = 0f
                tpLongPress = Runnable {
                    if (!tpMoved && !tpScrolling) {
                        tpRightDone = true
                        pc { put("action", "click"); put("button", "right") }
                    }
                }
                ui.postDelayed(tpLongPress!!, LONG_PRESS_MS)
            }

            MotionEvent.ACTION_POINTER_DOWN -> { // second finger => scroll
                cancelTpLongPress()
                tpScrolling = true
                tpScrollAccum = 0f
                tpLastScrollY = avgY(e)
            }

            MotionEvent.ACTION_MOVE -> {
                if (tpScrolling && e.pointerCount >= 2) {
                    val y = avgY(e)
                    tpScrollAccum += y - tpLastScrollY
                    tpLastScrollY = y
                    while (abs(tpScrollAccum) >= SCROLL_STEP) {
                        val notch = if (tpScrollAccum > 0) 120 else -120
                        pc { put("action", "scroll"); put("amount", notch) }
                        tpScrollAccum -= if (tpScrollAccum > 0) SCROLL_STEP else -SCROLL_STEP
                    }
                } else if (!tpScrolling && e.pointerCount == 1) {
                    val rawDx = (e.x - tpLastX) * TRACKPAD_SENS + tpRemX
                    val rawDy = (e.y - tpLastY) * TRACKPAD_SENS + tpRemY
                    val dx = rawDx.roundToInt(); val dy = rawDy.roundToInt()
                    tpRemX = rawDx - dx; tpRemY = rawDy - dy
                    tpLastX = e.x; tpLastY = e.y
                    if (!tpMoved && abs(e.x - tpDownX) + abs(e.y - tpDownY) > TOUCH_SLOP) {
                        tpMoved = true; cancelTpLongPress()
                    }
                    if (dx != 0 || dy != 0) pc { put("action", "move"); put("dx", dx); put("dy", dy) }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelTpLongPress()
                // A quick, still tap (that didn't become a drag, scroll, or long-press) is a left click.
                if (!tpMoved && !tpScrolling && !tpRightDone) {
                    pc { put("action", "click"); put("button", "left") }
                }
                tpScrolling = false
            }
        }
    }

    private fun cancelTpLongPress() { tpLongPress?.let { ui.removeCallbacks(it) }; tpLongPress = null }

    private fun avgY(e: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until e.pointerCount) sum += e.getY(i)
        return sum / e.pointerCount
    }

    private fun nx(x: Float): Double =
        (x / surfaceView.width.coerceAtLeast(1)).toDouble().coerceIn(0.0, 1.0)

    private fun ny(y: Float): Double =
        (y / surfaceView.height.coerceAtLeast(1)).toDouble().coerceIn(0.0, 1.0)

    private fun cancelLongPress() { longPress?.let { ui.removeCallbacks(it) }; longPress = null }

    // ---- keyboard -----------------------------------------------------------

    private fun toggleKeyboard() {
        pcKeyboard.visibility =
            if (pcKeyboard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    // ---- control packets ----------------------------------------------------

    private fun pc(build: JSONObject.() -> Unit) {
        val id = deviceId ?: return
        ConduitRuntime.send(id, Packet.create(PacketType.PC_INPUT, build))
    }

    private fun finishWithToast(msg: String) {
        ui.post {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            finish()
        }
    }
}
