package io.conduit.features

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import io.conduit.logging.ConduitLog
import io.conduit.network.VideoRequest
import io.conduit.network.VideoSession
import io.conduit.network.VideoTransport
import io.conduit.protocol.Packet
import io.conduit.service.ConduitService
import kotlin.concurrent.thread

/**
 * Streams the phone's camera to the PC as H.264 so it can appear there as a webcam.
 * The camera renders straight into the encoder's input Surface (no manual YUV copy),
 * the encoder's H.264 output is encrypted over a dedicated TCP socket, and
 * the PC decodes it into its virtual camera. Uses Camera2 directly so it can run from
 * the foreground service without a UI LifecycleOwner.
 */
class WebcamStreamer(private val context: Context) {
    private val log = ConduitLog.tag("Webcam")

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val FPS = 30
        const val BITRATE = 4_000_000
    }

    @Volatile private var running = false
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var request: VideoRequest? = null
    private var transport: VideoTransport? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var fpsRange: Range<Int>? = null

    // Which camera to open: LENS_FACING_FRONT (selfie) or LENS_FACING_BACK. Switchable live.
    @Volatile private var lensFacing = CameraCharacteristics.LENS_FACING_FRONT

    val isRunning get() = running

    @Synchronized
    internal fun start(request: VideoRequest, host: String, port: Int, facing: String) {
        if (this.request != null || !request.active) return
        lensFacing = facingFromString(facing)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            log.w("Camera permission not granted; cannot start webcam")
            return
        }
        try {
            this.request = request
            val stream = VideoTransport.connect(host, port, request)
            transport = stream
            // Android 14+ blocks camera access from a plain dataSync foreground service, so add the
            // camera type to the running service before opening the camera (removed again in stop()).
            ConduitService.instance?.setCameraActive(true)

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { codec ->
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // keyframe each second
                    // Low-latency encoding: constant bitrate for even pacing, and no B-frames so
                    // the encoder never holds a frame back to reorder (B-frames need future frames).
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    if (android.os.Build.VERSION.SDK_INT >= 29) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    // Ask the encoder to emit each frame with minimal internal queueing (API 30+).
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                    }
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = codec.createInputSurface()
                codec.start()
            }

            running = true
            val codec = encoder!!
            thread(name = "webcam-drain") { drainLoop(request, stream, codec) }
            openCamera()
            log.i("Webcam streaming to $host:$port")
        } catch (e: Exception) {
            log.e(e, "Failed to start webcam stream")
            stop()
        }
    }

    /**
     * Flips the live stream between the front and back camera without tearing down the encoder
     * or the video socket: it closes the current capture session/device and reopens the other
     * lens onto the same encoder input surface, so the PC sees one continuous stream.
     */
    @Synchronized
    internal fun switchCamera(video: VideoSession?, packet: Packet, facing: String) {
        val owner = request ?: return
        if (!running || !owner.matches(video, packet)) return
        val next = facingFromString(facing)
        if (next == lensFacing) return
        lensFacing = next
        val handler = cameraHandler ?: return
        handler.post {
            if (request !== owner || owner.session.closed) return@post
            try { session?.close() } catch (_: Exception) {}
            try { camera?.close() } catch (_: Exception) {}
            session = null; camera = null
            // Ask the encoder for an immediate keyframe so the PC can start decoding the new
            // camera at once instead of waiting up to a second for the next scheduled one.
            try {
                encoder?.setParameters(android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            } catch (_: Exception) {}
            openCamera()
            log.i("Switched to ${if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) "front" else "back"} camera")
        }
    }

    private fun openCamera() {
        val owner = request ?: return
        if (owner.session.closed) return
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = pickCamera(manager, lensFacing)
        fpsRange = pickFpsRange(manager, cameraId)
        // Reuse the camera thread across switches; only create it the first time.
        if (cameraThread == null) {
            cameraThread = HandlerThread("webcam-camera").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }

        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (request !== owner || owner.session.closed) { device.close(); return }
                    camera = device
                    startSession(device, owner)
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); stop(owner) }
                override fun onError(device: CameraDevice, error: Int) {
                    log.e(RuntimeException("camera error $error"), "Camera open error")
                    device.close()
                    stop(owner)
                }
            }, cameraHandler)
        } catch (e: SecurityException) {
            log.e(e, "Camera permission missing at open")
            stop(owner)
        }
    }

    private fun startSession(device: CameraDevice, owner: VideoRequest) {
        val surface = inputSurface ?: return
        val captureRequest = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(surface)
            // Pin the frame rate so it can't drop to ~15 fps in low light (which reads as lag),
            // and turn off video stabilization, which delays frames by a few frames to smooth them.
            fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
        }
        @Suppress("DEPRECATION")
        device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (request !== owner || owner.session.closed) { configured.close(); return }
                session = configured
                configured.setRepeatingRequest(captureRequest.build(), null, cameraHandler)
            }
            override fun onConfigureFailed(configured: CameraCaptureSession) {
                log.e(RuntimeException("session config failed"), "Capture session failed")
                stop(owner)
            }
        }, cameraHandler)
    }

    private fun facingFromString(facing: String): Int =
        if (facing.equals("back", ignoreCase = true)) CameraCharacteristics.LENS_FACING_BACK
        else CameraCharacteristics.LENS_FACING_FRONT

    private fun pickCamera(manager: CameraManager, wantFacing: Int): String {
        val ids = manager.cameraIdList
        // Prefer a camera on the requested side; fall back to the other side, then anything.
        for (id in ids) {
            if (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wantFacing) return id
        }
        return ids.firstOrNull() ?: throw IllegalStateException("No camera available")
    }

    /**
     * Picks a steady capture frame-rate range. Prefers a fixed [30,30] (no variance → smoothest,
     * lowest jitter); otherwise the fixed range with the highest fps ≤ target, else the widest
     * range topping out at the target. Falls back to null (device default) if none are advertised.
     */
    private fun pickFpsRange(manager: CameraManager, cameraId: String): Range<Int>? {
        val ranges = try {
            manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        } catch (e: Exception) {
            log.v(e, "Could not read AE fps ranges")
            null
        } ?: return null

        val target = FPS
        return ranges.filter { it.upper <= target }
            .maxWithOrNull(
                compareBy<Range<Int>> { it.lower == it.upper } // prefer fixed ranges
                    .thenBy { it.lower },                        // then highest floor
            )
            ?: ranges.filter { it.upper == target }.minByOrNull { it.lower } // any range that hits target
    }

    private fun drainLoop(owner: VideoRequest, stream: VideoTransport, codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (request === owner && !owner.session.closed) {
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
            if (request === owner && !owner.session.closed) log.w(e, "Encoder drain ended")
        } finally {
            stop(owner)
        }
    }

    @Synchronized
    internal fun stop(video: VideoSession?, packet: Packet) {
        if (request?.matches(video, packet) == true) stop()
    }

    @Synchronized
    private fun stop(owner: VideoRequest) {
        if (request === owner) stop()
    }

    @Synchronized
    fun stop() {
        if (request == null) return
        running = false
        request = null
        try { transport?.close() } catch (e: java.io.IOException) { log.v(e, "Closing webcam video") }
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        cameraThread?.quitSafely()
        session = null; camera = null; encoder = null; inputSurface = null
        transport = null; cameraThread = null; cameraHandler = null
        ConduitService.instance?.setCameraActive(false)
        log.i("Webcam streaming stopped")
    }
}
