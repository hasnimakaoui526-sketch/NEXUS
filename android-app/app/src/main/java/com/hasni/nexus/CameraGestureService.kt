package com.hasni.nexus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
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
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

class CameraGestureService : LifecycleService() {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var landmarker: HandLandmarker? = null
    @Volatile private var faceLandmarker: FaceLandmarker? = null
    private var eyeClosedSince = 0L
    private var eyeWasClosed = false
    private var lastEyeGestureAt = 0L
    private var filteredLeftEar: Float? = null
    private var filteredRightEar: Float? = null
    @Volatile private var cameraReady = false
    private var cameraProvider: ProcessCameraProvider? = null
    private val palmSamples = ArrayDeque<HandSample>()
    private var filteredPalmY: Float? = null
    private var lastGestureAt = 0L
    private var noHandSince = 0L
    private var lastFrameErrorAt = 0L
    private var foregroundStarted = false

    private data class HandSample(val timeMs: Long, val y: Float)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        startVisibleNotification("يجري تجهيز محرك تتبّع اليد")
        publishStatus("يجري تجهيز محرك تتبّع اليد")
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

    private fun publishStatus(message: String) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_STATUS, message)
            .apply()
        val intent = Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, message)
        sendBroadcast(intent)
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
            if (!model.exists() || model.length() < MIN_MODEL_BYTES) {
                publishStatus("يتم تنزيل نموذج التعرّف على اليد لأول مرة")
                val temp = File(filesDir, "$MODEL_FILE.part")
                val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 25_000
                    readTimeout = 45_000
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                }
                try {
                    connection.connect()
                    if (connection.responseCode !in 200..299) {
                        throw IllegalStateException("فشل تنزيل النموذج (HTTP ${connection.responseCode})")
                    }
                    connection.inputStream.use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (temp.length() < MIN_MODEL_BYTES) {
                        throw IllegalStateException("النموذج الذي تم تنزيله غير مكتمل")
                    }
                    if (!temp.renameTo(model)) {
                        temp.copyTo(model, overwrite = true)
                        temp.delete()
                    }
                } finally {
                    connection.disconnect()
                }
            }

            val modelBuffer = ByteBuffer.allocateDirect(model.length().toInt())
            FileInputStream(model).use { input ->
                val channel = input.channel
                while (modelBuffer.hasRemaining()) {
                    if (channel.read(modelBuffer) < 0) break
                }
            }
            modelBuffer.rewind()

            val baseOptions = BaseOptions.builder()
                .setModelAssetBuffer(modelBuffer)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.50f)
                .setMinHandPresenceConfidence(0.50f)
                .setMinTrackingConfidence(0.50f)
                .build()
            landmarker = HandLandmarker.createFromOptions(this, options)
            prepareFaceLandmarker()
            ContextCompat.getMainExecutor(this).execute { bindCamera() }
        } catch (error: Exception) {
            cameraReady = false
            publishStatus("تعذّر تشغيل التعرّف على اليد: ${error.message ?: "خطأ غير معروف"}")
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
                    publishStatus("الكاميرا تعمل — ضع يدك أمامها وحرّكها عمودياً")
                } catch (error: Exception) {
                    cameraReady = false
                    publishStatus("فشل تشغيل الكاميرا: ${error.message ?: "تحقق من إذن الكاميرا"}")
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (error: Exception) {
            cameraReady = false
            publishStatus("تعذّر الوصول إلى الكاميرا: ${error.message ?: "خطأ غير معروف"}")
        }
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        var source: Bitmap? = null
        var input: Bitmap? = null
        try {
            val detector = landmarker ?: return
            source = imageProxyToBitmap(proxy) ?: return
            val frameBitmap = rotate(source, proxy.imageInfo.rotationDegrees)
            input = frameBitmap
            val mpImage = BitmapImageBuilder(frameBitmap).build()
            if (getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_EYE_CONTROL, false)) {
                val face = faceLandmarker?.detect(mpImage)?.faceLandmarks()?.firstOrNull()
                if (face != null) detectEyeBlink(face) else resetEyeTracking()
            }
            val result = detector.detect(mpImage)
            val hand = result.landmarks().firstOrNull()
            if (hand == null || hand.size < 18) {
                val now = SystemClock.elapsedRealtime()
                if (noHandSince == 0L) noHandSince = now
                if (now - noHandSince > NO_HAND_RESET_MS) resetTracking()
                return
            }

            noHandSince = 0L
            // Palm centre is steadier than the wrist or a single fingertip.
            val palmY = listOf(0, 5, 9, 13, 17).map { hand[it].y() }.average().toFloat()
            val previous = filteredPalmY
            val smooth = if (previous == null) palmY else previous + (palmY - previous) * SMOOTHING
            filteredPalmY = smooth
            detectVerticalSwipe(smooth)
        } catch (error: Exception) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameErrorAt > 5_000L) {
                lastFrameErrorAt = now
                publishStatus("خطأ أثناء تحليل صورة الكاميرا: ${error.message ?: "تعذّر تحليل الإطار"}")
            }
        } finally {
            if (input != null && input !== source) input?.recycle()
            source?.recycle()
            proxy.close()
        }
    }

    private fun prepareFaceLandmarker() {
        try {
            publishStatus("يتم تجهيز نموذج تتبّع العين لأول مرة")
            val model = File(filesDir, FACE_MODEL_FILE)
            if (!model.exists() || model.length() < MIN_FACE_MODEL_BYTES) {
                val temp = File(filesDir, "$FACE_MODEL_FILE.part")
                val connection = (URL(FACE_MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 25_000
                    readTimeout = 60_000
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                }
                try {
                    connection.connect()
                    if (connection.responseCode !in 200..299) {
                        throw IllegalStateException("فشل تنزيل نموذج العين")
                    }
                    connection.inputStream.use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (temp.length() < MIN_FACE_MODEL_BYTES) {
                        throw IllegalStateException("ملف نموذج العين غير مكتمل")
                    }
                    if (!temp.renameTo(model)) {
                        temp.copyTo(model, overwrite = true)
                        temp.delete()
                    }
                } finally {
                    connection.disconnect()
                }
            }
            val buffer = ByteBuffer.allocateDirect(model.length().toInt())
            FileInputStream(model).use { input ->
                val channel = input.channel
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) break
                }
            }
            buffer.rewind()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(buffer).build())
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.50f)
                .setMinFacePresenceConfidence(0.50f)
                .setMinTrackingConfidence(0.50f)
                .build()
            faceLandmarker = FaceLandmarker.createFromOptions(this, options)
        } catch (error: Exception) {
            faceLandmarker = null
            publishStatus("تعذّر تجهيز التحكم بالعين، وسيبقى التحكم باليد متاحاً")
        }
    }

    private fun detectEyeBlink(points: List<NormalizedLandmark>) {
        if (points.size < 264) {
            resetEyeTracking()
            return
        }

        fun distance(a: Int, b: Int): Float {
            val dx = points[a].x() - points[b].x()
            val dy = points[a].y() - points[b].y()
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }

        // Eye Aspect Ratio (EAR): vertical eyelid opening divided by eye width.
        val leftEar = (distance(385, 380) + distance(387, 373)) /
            (2f * distance(362, 263).coerceAtLeast(0.0001f))
        val rightEar = (distance(160, 144) + distance(158, 153)) /
            (2f * distance(33, 133).coerceAtLeast(0.0001f))

        // Smooth landmark noise while keeping a natural blink detectable.
        val smoothLeft = filteredLeftEar?.let { it + (leftEar - it) * EYE_EAR_SMOOTHING } ?: leftEar
        val smoothRight = filteredRightEar?.let { it + (rightEar - it) * EYE_EAR_SMOOTHING } ?: rightEar
        filteredLeftEar = smoothLeft
        filteredRightEar = smoothRight

        val bothClosed = smoothLeft < EYE_CLOSED_THRESHOLD && smoothRight < EYE_CLOSED_THRESHOLD
        val bothOpen = smoothLeft > EYE_OPEN_THRESHOLD && smoothRight > EYE_OPEN_THRESHOLD
        val now = SystemClock.elapsedRealtime()

        if (!eyeWasClosed && bothClosed) {
            eyeWasClosed = true
            eyeClosedSince = now
            return
        }

        // Trigger once, only after the eyes reopen. Long eye closures are ignored.
        if (eyeWasClosed && bothOpen) {
            val duration = now - eyeClosedSince
            eyeWasClosed = false
            eyeClosedSince = 0L

            if (duration in EYE_BLINK_MIN_MS..EYE_BLINK_MAX_MS &&
                now - lastEyeGestureAt >= EYE_GESTURE_COOLDOWN_MS) {
                lastEyeGestureAt = now
                if (GestureAccessibilityService.swipeUp()) {
                    publishStatus("تم اكتشاف رمشة — الانتقال إلى الفيديو التالي")
                } else {
                    publishStatus("تم رصد الرمش، لكن خدمة التمرير غير جاهزة")
                }
            }
            return
        }

        // Do not interpret a long eye closure as a blink.
        if (eyeWasClosed && now - eyeClosedSince > EYE_BLINK_MAX_MS) {
            eyeWasClosed = false
            eyeClosedSince = 0L
        }
    }

    private fun resetEyeTracking() {
        eyeWasClosed = false
        eyeClosedSince = 0L
        filteredLeftEar = null
        filteredRightEar = null
    }

    private fun detectVerticalSwipe(y: Float) {
        val now = SystemClock.elapsedRealtime()
        palmSamples.addLast(HandSample(now, y))
        while (palmSamples.isNotEmpty() && now - palmSamples.first.timeMs > SAMPLE_WINDOW_MS) {
            palmSamples.removeFirst()
        }

        if (now - lastGestureAt < GESTURE_COOLDOWN_MS) return
        val reference = palmSamples.firstOrNull { now - it.timeMs >= MIN_SAMPLE_AGE_MS } ?: return
        val delta = y - reference.y
        if (abs(delta) < SWIPE_THRESHOLD) return

        val accepted = if (delta < 0f) {
            GestureAccessibilityService.swipeUp()
        } else {
            GestureAccessibilityService.swipeDown()
        }

        if (accepted) {
            lastGestureAt = now
            publishStatus(if (delta < 0f) "تم اكتشاف حركة للأعلى وتنفيذ التمرير" else "تم اكتشاف حركة للأسفل وتنفيذ التمرير")
        } else {
            publishStatus("تم رصد حركة اليد، لكن خدمة إمكانية الوصول غير جاهزة. أعد تفعيل صلاحية التحكم.")
            lastGestureAt = now
        }
        palmSamples.clear()
        palmSamples.addLast(HandSample(now, y))
    }

    private fun resetTracking() {
        palmSamples.clear()
        filteredPalmY = null
        noHandSince = 0L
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
            faceLandmarker?.close()
        } catch (_: Exception) {
        }
        worker.shutdown()
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_STATUS, "تم إيقاف التحكم")
            .apply()
        if (foregroundStarted) {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else stopForeground(true)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STATUS = "com.hasni.nexus.ACTION_STATUS"
        const val EXTRA_STATUS = "status"
        const val PREFS = "nexus_runtime"
        const val KEY_STATUS = "runtime_status"
        const val KEY_EYE_CONTROL = "eye_control_enabled"

        private const val CHANNEL_ID = "hasni_nexus_camera"
        private const val NOTIFICATION_ID = 6201
        private const val MODEL_FILE = "hand_landmarker.task"
        private const val FACE_MODEL_FILE = "face_landmarker.task"
        private const val MIN_FACE_MODEL_BYTES = 1_000_000L
        private const val FACE_MODEL_URL = "https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task"
        private const val EYE_CLOSED_THRESHOLD = 0.19f
        private const val EYE_OPEN_THRESHOLD = 0.24f
        private const val EYE_EAR_SMOOTHING = 0.55f
        private const val EYE_BLINK_MIN_MS = 60L
        private const val EYE_BLINK_MAX_MS = 650L
        private const val EYE_GESTURE_COOLDOWN_MS = 850L
        private const val MIN_MODEL_BYTES = 1_000_000L
        private const val MODEL_URL =
            "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
        private const val SWIPE_THRESHOLD = 0.14f
        private const val SMOOTHING = 0.42f
        private const val MIN_SAMPLE_AGE_MS = 320L
        private const val SAMPLE_WINDOW_MS = 760L
        private const val NO_HAND_RESET_MS = 550L
        private const val GESTURE_COOLDOWN_MS = 950L
    }
}
