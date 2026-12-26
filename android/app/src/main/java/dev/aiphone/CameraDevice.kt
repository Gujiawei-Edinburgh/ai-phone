package dev.aiphone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice as Camera
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer

/** Camera2, upright portrait YUV, one Annex B access unit per submission. */
class CameraDevice(
    private val context: Context,
    private val front: Boolean,
    private val capture: (Int, ByteArray) -> Unit,
    private val fail: () -> Unit
) {
    private val thread = HandlerThread("phone-camera").apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile private var closed = false
    @Volatile private var device: Camera? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var codec: MediaCodec? = null
    private var lastTimestamp = -1L
    private var headers = ByteArray(0)
    private val info = MediaCodec.BufferInfo()

    fun start(fps: Int, kbps: Int, intervalMs: Int) {
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        val cameras = context.getSystemService(CameraManager::class.java)
        val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = cameras.cameraIdList.first {
            val spec = cameras.getCameraCharacteristics(it)
            spec[CameraCharacteristics.LENS_FACING] == facing &&
                spec[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
                    ?.getOutputSizes(ImageFormat.YUV_420_888)?.contains(Size(640, 480)) == true
        }
        val angle = cameras.getCameraCharacteristics(id)[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0
        val swap = angle == 90 || angle == 270
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
            if (swap) 480 else 640, if (swap) 640 else 480).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, intervalMs / 1000f)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec = encoder
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val source = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3)
        reader = source
        source.setOnImageAvailableListener({ images ->
            guarded {
                images.acquireLatestImage()?.use { image ->
                    if (lastTimestamp < 0 || image.timestamp - lastTimestamp >= 990_000_000L / fps) {
                        encode(encoder, image, angle)
                        lastTimestamp = image.timestamp
                    }
                    drain(encoder)
                }
            }
        }, handler)
        // Opening can complete after stop. Always receive the callback on a
        // looper that survives the session, so a late camera can be closed.
        cameras.openCamera(id, context.mainExecutor, object : Camera.StateCallback() {
            override fun onOpened(camera: Camera) {
                device = camera
                if (closed) return camera.close()
                configure(camera)
            }
            override fun onDisconnected(camera: Camera) {
                camera.close()
                if (!closed) fail()
            }
            override fun onError(camera: Camera, error: Int) = onDisconnected(camera)
        })
    }

    // Main looper. Keep encoding to the ImageReader when the UI disappears.
    private var preview: Surface? = null
    private var revision = 0

    fun preview(surface: Surface?) {
        preview = surface
        device?.let { configure(it) }
    }

    private fun configure(camera: Camera) = guarded {
        val version = ++revision
        val targets = listOfNotNull(checkNotNull(reader).surface, preview?.takeIf { it.isValid })
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
            targets.map { OutputConfiguration(it) }, context.mainExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed || version != revision) return s.close()
                    session = s
                    guarded {
                        val request = camera.createCaptureRequest(Camera.TEMPLATE_RECORD)
                        targets.forEach { request.addTarget(it) }
                        s.setRepeatingRequest(request.build(), null, handler)
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    s.close()
                    if (!closed && version == revision) fail()
                }
            })
        camera.createCaptureSession(config)
    }

    private inline fun guarded(block: () -> Unit) {
        if (closed) return
        try { block() } catch (_: Exception) { if (!closed) fail() }
    }

    private fun encode(encoder: MediaCodec, frame: Image, angle: Int) {
        val index = encoder.dequeueInputBuffer(0)
        if (index < 0) return
        val target = checkNotNull(encoder.getInputImage(index))
        for (i in 0..2) {
            val divisor = if (i == 0) 1 else 2
            rotate(frame.planes[i], target.planes[i], 640 / divisor, 480 / divisor, angle)
        }
        encoder.queueInputBuffer(index, 0, 640 * 480 * 3 / 2, frame.timestamp / 1000, 0)
    }

    private fun drain(encoder: MediaCodec) {
        while (!closed) {
            val index = encoder.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = encoder.outputFormat
                headers = listOf("csd-0", "csd-1").mapNotNull { format.getByteBuffer(it) }
                    .fold(ByteArray(0)) { bytes, buffer -> bytes + annexB(buffer.copyBytes()) }
                continue
            }
            if (index < 0) return
            try {
                if (info.size <= 0) continue
                val data = annexB(checkNotNull(encoder.getOutputBuffer(index)).copyBytes())
                when {
                    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> headers = data
                    info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 -> capture(2, headers + data)
                    else -> capture(1, data)
                }
            } finally {
                encoder.releaseOutputBuffer(index, false)
            }
        }
    }

    fun close() {
        closed = true
        handler.post {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { codec?.release() }
            thread.quitSafely()
        }
        thread.join(2000)
    }

    private fun ByteBuffer.copyBytes() = ByteArray(remaining()).also { get(it) }

    private fun rotate(src: Image.Plane, dst: Image.Plane, width: Int, height: Int, angle: Int) {
        val input = src.buffer
        val output = dst.buffer
        val inputStride = src.rowStride
        val step = src.pixelStride
        val row = dst.rowStride
        val pixel = dst.pixelStride
        val dx = when (angle) { 90 -> row; 180 -> -pixel; 270 -> -row; else -> pixel }
        for (y in 0 until height) {
            var from = input.position() + y * inputStride
            var to = output.position() + when (angle) {
                90 -> (height - 1 - y) * pixel
                180 -> (height - 1 - y) * row + (width - 1) * pixel
                270 -> (width - 1) * row + y * pixel
                else -> y * row
            }
            repeat(width) {
                output.put(to, input.get(from))
                from += step
                to += dx
            }
        }
    }
}
