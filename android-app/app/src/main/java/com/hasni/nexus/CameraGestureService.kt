package com.hasni.nexus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

class CameraGestureService : LifecycleService() {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var landmarker: HandLandmarker? = null
    @Volatile private var cameraReady = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var anchorY: Float? = null
    private var lastGestureAt = 0L
    private var noHandSince = 0L
    private var foregroundStarted = false

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        startVisibleNotification("يتم تجهيز محرك تتبّع اليد")
        if (!cameraReady) {
            cameraReady = true
            worker.execute { prepareLandmarker() }
        }
        return START_STICKY
    }

    private fun startVisibleNotification(message: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "HASNI NEXUS Camera", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("HASNI NEXUS")
            .setContentText(message)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("HASNI NEXUS")
            .setContentText(message)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun prepareLandmarker() {
        try {
            val model = File(filesDir, MODEL_FILE)
            if (!model.exists() || model.length() < 1_000_000L) {
                updateNotification("يتم تنزيل نموذج اليد لأول مرة")
                val temp = File(filesDir, "$MODEL_FILE.part")
                val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                }
                try {
                    connection.connect()
                    if (connection.responseCode !in 200..299) {
                        throw IllegalStateException("تعذّر تنزيل نموذج اليد: HTTP \${connection.responseCode}")
                    }
                    connection.inputStream.use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (temp.length() < 1_000_000L) {
                        throw IllegalStateException("ملف نموذج اليد غير مكتمل")
                    }
                    if (!temp.renameTo(model)) {
                        temp.copyTo(model, overwrite = true)
                        temp.delete()
                    }
                } finally {
                    connection.disconnect()
                }
            }

            val mappedModel = FileInputStream(model).channel.use { channel ->
                channel.map(FileChannel.MapMode.READ_ONLY, 0, model.length())
            }
            val baseOptions = BaseOptions.builder()
                .setModelAssetBuffer(mappedModel)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.55f)
                .setMinTrackingConfidence(0.55f)
                .build()
            landmarker = HandLandmarker.createFromOptions(this, options)
            ContextCompat.getMainExecutor(this).execute { bindCamera() }
        } catch (error: Exception) {
            updateNotification("تعذّر تشغيل محرك اليد: " + (error.message ?: "خطأ غير معروف"))
            cameraReady = false
        }
    }

    private fun bindCamera() {
        try {
            val providerFuture = ProcessCameraProvider.getInstance(this)
            providerFuture.addListener({
                try {
                    val provider = providerFuture.get()
                    cameraProvider = provider
                    val resolution = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(640, 480),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        )
                        .build()
                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resolution)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(worker) { image -> analyzeFrame(image) }
                    provider.unbindAll()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                    updateNotification("الكاميرا نشطة — حرّك يدك للأعلى أو للأسفل")
                } catch (error: Exception) {
                    updateNotification("تعذّر فتح الكاميرا: " + (error.message ?: "تحقق من الإذن"))
                    cameraReady = false
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (_: Exception) {
            updateNotification("تعذّر بدء الكاميرا")
            cameraReady = false
        }
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        try {
            val detector = landmarker ?: return
            val bitmap = imageProxyToBitmap(proxy) ?: return
            val rotated = rotate(bitmap, proxy.imageInfo.rotationDegrees)
            val mpImage = BitmapImageBuilder(rotated).build()
            val result = detector.detect(mpImage)
            val hands = result.landmarks()
            if (hands.isEmpty() || hands[0].isEmpty()) {
                if (noHandSince == 0L) noHandSince = SystemClock.elapsedRealtime()
                if (SystemClock.elapsedRealtime() - noHandSince > 500) anchorY = null
                return
            }
            noHandSince = 0L
            detectVerticalSwipe(hands[0][0].y())
        } catch (_: Exception) {
            // Ignore a damaged camera frame; the analysis stream remains alive.
        } finally {
            proxy.close()
        }
    }

    private fun detectVerticalSwipe(y: Float) {
        val now = SystemClock.elapsedRealtime()
        val previous = anchorY
        if (previous == null) {
            anchorY = y
            return
        }
        val delta = y - previous
        if (abs(delta) >= SWIPE_THRESHOLD && now - lastGestureAt >= GESTURE_COOLDOWN_MS) {
            val accepted = if (delta < 0f) {
                GestureAccessibilityService.swipeUp()
            } else {
                GestureAccessibilityService.swipeDown()
            }
            if (accepted) {
                lastGestureAt = now
                anchorY = y
            }
        } else if (now - lastGestureAt < GESTURE_COOLDOWN_MS) {
            anchorY = y
        } else if (abs(delta) < 0.035f && now - lastGestureAt > 2_000L) {
            anchorY = (previous * 0.92f) + (y * 0.08f)
        }
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap? {
        if (image.planes.size < 3) return null
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer.duplicate()
        val uBuffer = uPlane.buffer.duplicate()
        val vBuffer = vPlane.buffer.duplicate()
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val pixels = IntArray(width * height)

        for (row in 0 until height) {
            val yRow = row * yRowStride
            val uvRowU = (row shr 1) * uRowStride
            val uvRowV = (row shr 1) * vRowStride
            for (col in 0 until width) {
                val yy = max(0, (yBuffer.get(yRow + col * yPixelStride).toInt() and 0xff) - 16)
                val uu = (uBuffer.get(uvRowU + (col shr 1) * uPixelStride).toInt() and 0xff) - 128
                val vv = (vBuffer.get(uvRowV + (col shr 1) * vPixelStride).toInt() and 0xff) - 128
                val y1192 = 1192 * yy
                val r = (y1192 + 1634 * vv).coerceIn(0, 262143)
                val g = (y1192 - 833 * vv - 400 * uu).coerceIn(0, 262143)
                val b = (y1192 + 2066 * uu).coerceIn(0, 262143)
                pixels[row * width + col] =
                    (0xff shl 24) or ((r shl 6) and 0x00ff0000) or
                    ((g shr 2) and 0x0000ff00) or ((b shr 10) and 0x000000ff)
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun rotate(source: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return source
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    override fun onDestroy() {
        try {
            cameraProvider?.unbindAll()
            landmarker?.close()
        } catch (_: Exception) {
        }
        worker.shutdown()
        if (foregroundStarted) {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else stopForeground(true)
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "hasni_nexus_camera"
        private const val NOTIFICATION_ID = 6201
        private const val MODEL_FILE = "hand_landmarker.task"
        private const val MODEL_URL =
            "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
        private const val SWIPE_THRESHOLD = 0.13f
        private const val GESTURE_COOLDOWN_MS = 1_100L
    }
}
