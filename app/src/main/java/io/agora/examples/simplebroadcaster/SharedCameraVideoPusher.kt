package io.agora.examples.simplebroadcaster

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.video.AgoraVideoFrame
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One front-camera capture pushed to every custom video track (same idea as iOS [SharedCameraVideoPusher]).
 */
class SharedCameraVideoPusher(
    private val engine: RtcEngine,
    private val trackIds: IntArray
) {
    private val running = AtomicBoolean(false)
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    fun start(
        context: Context,
        longestEdgeHint: Int,
        onError: (String) -> Unit
    ) {
        if (trackIds.isEmpty()) {
            onError("No custom video track IDs.")
            return
        }
        if (!running.compareAndSet(false, true)) return

        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        } ?: cm.cameraIdList.firstOrNull()

        if (cameraId == null) {
            running.set(false)
            onError("No camera available.")
            return
        }

        val sizes: Array<Size> = cm.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?: emptyArray()

        val sorted = sizes.sortedBy { maxOf(it.width, it.height) }
        val target = sorted.lastOrNull { maxOf(it.width, it.height) <= longestEdgeHint }
            ?: sorted.lastOrNull()
        if (target == null) {
            running.set(false)
            onError("No suitable preview size.")
            return
        }

        val thread = HandlerThread("shared-camera").also { it.start() }
        cameraThread = thread
        cameraHandler = Handler(thread.looper)

        imageReader = ImageReader.newInstance(target.width, target.height, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val nv21 = yuv420888ToNv21(image)
                    val frame = AgoraVideoFrame().apply {
                        format = AgoraVideoFrame.FORMAT_NV21
                        buf = nv21
                        stride = image.width
                        height = image.height
                        timeStamp = System.nanoTime()
                    }
                    for (tid in trackIds) {
                        engine.pushExternalVideoFrameById(frame, tid)
                    }
                } finally {
                    image.close()
                }
            }, cameraHandler)
        }

        cameraHandler?.post {
            try {
                cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        cameraDevice = device
                        val surface = imageReader!!.surface
                        device.createCaptureSession(
                            listOf(surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surface)
                                    }.build()
                                    session.setRepeatingRequest(req, null, cameraHandler)
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    Log.e(TAG, "Capture session configure failed")
                                }
                            },
                            cameraHandler
                        )
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                    }
                }, cameraHandler)
            } catch (e: Exception) {
                running.set(false)
                onError("openCamera failed: ${e.message}")
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            imageReader?.close()
            imageReader = null
        } catch (_: Exception) { }
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private fun yuv420888ToNv21(image: android.media.Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        yBuffer.rewind()
        var yPos = 0
        val yRowStride = yPlane.rowStride
        if (yRowStride == width) {
            yBuffer.get(nv21, 0, ySize)
        } else {
            val rowBytes = ByteArray(width)
            for (row in 0 until height) {
                yBuffer.position(row * yRowStride)
                yBuffer.get(rowBytes, 0, width)
                System.arraycopy(rowBytes, 0, nv21, yPos, width)
                yPos += width
            }
        }

        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        var pos = ySize
        val halfH = height / 2
        val halfW = width / 2
        for (row in 0 until halfH) {
            for (col in 0 until halfW) {
                val offset = row * uvRowStride + col * uvPixelStride
                nv21[pos++] = vBuffer.get(offset)
                nv21[pos++] = uBuffer.get(offset)
            }
        }
        return nv21
    }

    companion object {
        private const val TAG = "SharedCamera"
    }
}
