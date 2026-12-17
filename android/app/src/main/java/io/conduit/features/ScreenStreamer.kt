package io.conduit.features

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import io.conduit.logging.ConduitLog
import io.conduit.network.VideoRequest
import io.conduit.network.VideoSession
import io.conduit.network.VideoTransport
import io.conduit.protocol.Packet
import io.conduit.service.ConduitService
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Mirrors the phone screen to the PC as H.264. MediaProjection renders the display straight into
 * the encoder's input Surface (via a VirtualDisplay — no manual pixel copy), the encoder's output
 * is encrypted over a dedicated TCP socket, and the PC decodes it into a window. Shares
 * the same wire format as the webcam feature; the PC just displays it instead of exposing a camera.
 */
class ScreenStreamer(private val context: Context) {
    private val log = ConduitLog.tag("Screen")

    private companion object {
        const val FPS = 30
        const val BITRATE = 8_000_000
        const val MAX_DIM = 1280 // cap the long edge to keep latency/bitrate sane
    }

    private data class Pending(val request: VideoRequest, val host: String, val port: Int, val prompt: String)
    private var pending: Pending? = null
    @Volatile private var active: VideoRequest? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var transport: VideoTransport? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    @Synchronized
    internal fun prepare(request: VideoRequest, host: String, port: Int): String? {
        if (active != null || pending?.request?.active == true || !request.active) return null
        return UUID.randomUUID().toString().also { pending = Pending(request, host, port, it) }
    }

    @Synchronized
    fun isPending(prompt: String) = pending?.let { it.prompt == prompt && it.request.active } == true

    /** Handles the result of the system screen-capture consent dialog. */
    fun onPermissionResult(prompt: String, resultCode: Int, data: Intent?) {
        // This runs on the main thread (the consent activity's result callback), but start() opens
        // a TCP socket — do it off the main thread to avoid NetworkOnMainThreadException.
        thread(name = "screen-start") { start(prompt, resultCode, data) }
    }

    @Synchronized
    private fun start(prompt: String, resultCode: Int, data: Intent?) {
        val target = pending?.takeIf { it.prompt == prompt } ?: return
        pending = null
        if (resultCode != Activity.RESULT_OK || data == null || !target.request.active || active != null) return
        val owner = target.request
        active = owner
        try {
            val stream = VideoTransport.connect(target.host, target.port, owner)
            transport = stream
            // Android 14+ requires the mediaProjection FGS type to be active before the projection
            // is granted, so promote the service first (dropped again in stop()).
            ConduitService.instance?.setMediaProjectionActive(true)

            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("getMediaProjection returned null")
            projection = proj

            handlerThread = HandlerThread("screen-capture").apply { start() }
            handler = Handler(handlerThread!!.looper)
            // Registering a callback is mandatory on Android 14+ before createVirtualDisplay.
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stop(owner) }
            }, handler)

            val (w, h, dpi) = screenSize()

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { codec ->
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = codec.createInputSurface()
                codec.start()
            }

            virtualDisplay = proj.createVirtualDisplay(
                "conduit-screen", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
                inputSurface, null, handler,
            )

            val codec = encoder!!
            thread(name = "screen-drain") { drainLoop(owner, stream, codec) }
            log.i("Screen mirroring at ${w}x$h")
        } catch (e: Exception) {
            log.e(e, "Failed to start screen mirror")
            stop()
        }
    }

    /** Real display size scaled so the long edge is <= MAX_DIM, both dimensions even. */
    private fun screenSize(): Triple<Int, Int, Int> {
        val metrics = DisplayMetrics()
        var w: Int
        var h: Int
        val dpi: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width()
            h = bounds.height()
            dpi = context.resources.configuration.densityDpi
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
                .getRealMetrics(metrics)
            w = metrics.widthPixels
            h = metrics.heightPixels
            dpi = metrics.densityDpi
        }
        val longEdge = maxOf(w, h)
        if (longEdge > MAX_DIM) {
            val scale = MAX_DIM.toFloat() / longEdge
            w = (w * scale).toInt()
            h = (h * scale).toInt()
        }
        // Round to a multiple of 16. The H.264 encoder pads the coded frame up to 16-pixel
        // macroblocks; any padding columns/rows are uninitialized and show up on the PC as a
        // green edge. Matching 16 means coded size == display size, so there's no padding.
        return Triple((w / 16) * 16, (h / 16) * 16, dpi)
    }

    private fun drainLoop(owner: VideoRequest, stream: VideoTransport, codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (active === owner && !owner.session.closed) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index >= 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        stream.writeFrame(buffer)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            }
        } catch (e: Exception) {
            if (active === owner && !owner.session.closed) log.w(e, "Encoder drain ended")
        } finally {
            stop(owner)
        }
    }

    @Synchronized
    internal fun stop(video: VideoSession?, packet: Packet) {
        if (pending?.request?.matches(video, packet) == true) pending = null
        if (active?.matches(video, packet) == true) stop()
    }

    @Synchronized
    private fun stop(owner: VideoRequest) {
        if (active === owner) stop()
    }

    @Synchronized
    fun stop() {
        pending = null
        if (active == null) return
        active = null
        try { transport?.close() } catch (e: java.io.IOException) { log.v(e, "Closing screen video") }
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        handlerThread?.quitSafely()
        virtualDisplay = null; encoder = null; inputSurface = null; projection = null
        transport = null; handlerThread = null; handler = null
        ConduitService.instance?.setMediaProjectionActive(false)
        log.i("Screen mirroring stopped")
    }
}
