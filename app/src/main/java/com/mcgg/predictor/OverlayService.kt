package com.mcgg.predictor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class OverlayService : Service() {

    private val channelId = "mcgg_overlay_channel"
    private var windowManager: WindowManager? = null
    private var overlayView: LinearLayout? = null
    private lateinit var webView: WebView
    private lateinit var statusText: TextView
    private var isMinimized = false

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var screenWidth = 2720
    private var screenHeight = 1224
    private var screenDensity = 480

    private var isScanning = false
    private var isServiceDestroyed = false
    private var lastDetectedName = ""
    private var lastScanTime = 0L
    private var consecutiveFailures = 0
    private var retryRunnable: Runnable? = null

    private val handler = Handler(Looper.getMainLooper())
    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            handler.post {
                stopScreenCaptureResources()
                if (!isServiceDestroyed) {
                    try {
                        statusText.text = "OCR Nonaktif"
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        try {
            val resultCode = intent?.getIntExtra("RESULT_CODE", 0) ?: 0
            @Suppress("DEPRECATION")
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent?.getParcelableExtra("RESULT_DATA", Intent::class.java)
            } else {
                intent?.getParcelableExtra("RESULT_DATA")
            }

            if (resultCode != 0 && resultData != null) {
                startMediaProjection(resultCode, resultData)
            } else if (mediaProjection != null && imageReader != null) {
                consecutiveFailures = 0
                statusText.text = "OCR Aktif"
                startAutoScanLoop()
            } else {
                statusText.text = "OCR Ready"
            }
        } catch (_: Exception) {
            isScanning = false
            scheduleRetryScan("Scan Gagal -> Ulang...")
        }
        return START_STICKY
    }

    private fun startForegroundNotification() {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "MCGG Predictor OCR Service",
                    NotificationManager.IMPORTANCE_LOW
                )
                manager.createNotificationChannel(channel)
            }

            val notification: Notification = NotificationCompat.Builder(this, channelId)
                .setContentTitle("MCGG Predictor OCR")
                .setContentText("Layanan overlay dan pemindaian layar aktif")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    101,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(101, notification)
            }
        } catch (_: Exception) {
        }
    }

    private fun startMediaProjection(resultCode: Int, data: Intent) {
        stopScreenCaptureResources()
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager)
        windowManager = wm

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        screenWidth = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1280)
        screenHeight = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(720)
        screenDensity = metrics.densityDpi.coerceAtLeast(160)

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data) ?: return
        mediaProjection = projection
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projection.registerCallback(projectionCallback, handler)
        } else {
            try {
                projection.registerCallback(projectionCallback, handler)
            } catch (_: Exception) {
            }
        }

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "MCGGScoreboardCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        consecutiveFailures = 0
        statusText.text = "OCR Aktif"
        startAutoScanLoop()
    }

    private fun stopScreenCaptureResources() {
        isScanning = false
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
    }

    private fun scheduleRetryScan(reasonLabel: String) {
        if (isServiceDestroyed) return
        consecutiveFailures++
        val retryDelay = if (consecutiveFailures >= 3) 3500L else 1500L
        try {
            statusText.text = reasonLabel
        } catch (_: Exception) {
        }
        retryRunnable?.let { handler.removeCallbacks(it) }
        val nextTask = Runnable {
            if (isServiceDestroyed) return@Runnable
            if (mediaProjection == null || imageReader == null) {
                try {
                    statusText.text = "OCR Ready"
                } catch (_: Exception) {
                }
                return@Runnable
            }
            if (!isScanning) {
                captureAndScan()
            }
        }
        retryRunnable = nextTask
        handler.postDelayed(nextTask, retryDelay)
    }

    private fun startAutoScanLoop() {
        retryRunnable?.let { handler.removeCallbacks(it) }
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isServiceDestroyed) return
                try {
                    if (!isScanning && mediaProjection != null && imageReader != null) {
                        captureAndScan()
                    }
                } catch (_: Exception) {
                    isScanning = false
                    scheduleRetryScan("Scan Gagal -> Ulang...")
                }
                if (!isServiceDestroyed) {
                    handler.postDelayed(this, 2200)
                }
            }
        }, 1200)
    }

    private fun captureAndScan() {
        if (isServiceDestroyed) return
        val reader = imageReader
        if (reader == null) {
            isScanning = false
            scheduleRetryScan("Scan Gagal -> Ulang...")
            return
        }
        var image: Image? = null
        isScanning = true

        try {
            image = reader.acquireLatestImage()
            if (image == null) {
                isScanning = false
                scheduleRetryScan("Scan Gagal -> Ulang...")
                return
            }

            val planes = image.planes
            if (planes.isEmpty()) {
                image.close()
                isScanning = false
                scheduleRetryScan("Scan Gagal -> Ulang...")
                return
            }

            val buffer = planes[0].buffer
            buffer.rewind()
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val imgW = image.width.coerceAtLeast(1)
            val imgH = image.height.coerceAtLeast(1)
            val rowPadding = (rowStride - pixelStride * imgW).coerceAtLeast(0)
            val bitmapWidth = imgW + (if (pixelStride > 0) rowPadding / pixelStride else 0)

            val rawBitmap = Bitmap.createBitmap(
                bitmapWidth.coerceAtLeast(1),
                imgH,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)
            image.close()
            image = null

            val fullBitmap = if (rawBitmap.width != imgW) {
                val clean = Bitmap.createBitmap(rawBitmap, 0, 0, imgW, imgH)
                rawBitmap.recycle()
                clean
            } else {
                rawBitmap
            }

            // Crop area scoreboard kanan khusus 1.5K landscape (2720x1224)
            // x: 78% - 97%, y: 6% - 80% agar nama & status scoreboard terbaca penuh
            val cropX = (fullBitmap.width * 0.78).toInt().coerceIn(0, (fullBitmap.width - 1).coerceAtLeast(0))
            val cropY = (fullBitmap.height * 0.06).toInt().coerceIn(0, (fullBitmap.height - 1).coerceAtLeast(0))
            val cropW = (fullBitmap.width * 0.19).toInt().coerceAtLeast(1).coerceAtMost(fullBitmap.width - cropX)
            val cropH = (fullBitmap.height * 0.74).toInt().coerceAtLeast(1).coerceAtMost(fullBitmap.height - cropY)

            val croppedBitmap = if (cropW > 10 && cropH > 10) {
                val cropped = Bitmap.createBitmap(fullBitmap, cropX, cropY, cropW, cropH)
                fullBitmap.recycle()
                cropped
            } else {
                fullBitmap
            }

            val inputImage = InputImage.fromBitmap(croppedBitmap, 0)
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    try {
                        croppedBitmap.recycle()
                    } catch (_: Exception) {
                    }
                    try {
                        if (!isServiceDestroyed) {
                            val rawText = visionText.text.trim()
                            if (rawText.isNotEmpty()) {
                                processOcrResult(rawText)
                            } else {
                                scheduleRetryScan("Scan Gagal -> Ulang...")
                            }
                        }
                    } catch (_: Exception) {
                        scheduleRetryScan("Scan Gagal -> Ulang...")
                    } finally {
                        isScanning = false
                    }
                }
                .addOnFailureListener {
                    try {
                        croppedBitmap.recycle()
                    } catch (_: Exception) {
                    }
                    isScanning = false
                    scheduleRetryScan("Scan Gagal -> Ulang...")
                }
        } catch (_: Exception) {
            try {
                image?.close()
            } catch (_: Exception) {
            }
            isScanning = false
            scheduleRetryScan("Scan Gagal -> Ulang...")
        }
    }

    private fun processOcrResult(text: String) {
        val ignoredTokens = setOf("hp", "lv", "lvl", "win", "lose", "pvp", "ghost", "mirror", "100")
        val lines = text.split("\n")
            .map { it.trim() }
            .filter { line ->
                val cleanLower = line.lowercase()
                line.length >= 2 &&
                    line.any { it.isLetter() } &&
                    cleanLower !in ignoredTokens &&
                    !line.all { it.isDigit() || it == '-' || it == '+' }
            }
        if (lines.isEmpty()) {
            scheduleRetryScan("Scan Gagal -> Ulang...")
            return
        }

        val candidate = lines.firstOrNull()
        if (candidate.isNullOrBlank()) {
            scheduleRetryScan("Scan Gagal -> Ulang...")
            return
        }

        consecutiveFailures = 0
        lastDetectedName = candidate
        lastScanTime = System.currentTimeMillis()
        statusText.text = "OCR: $candidate"

        val safeJsName = candidate
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\"", "\\\"")
            .replace("\n", " ")

        try {
            val jsCode = """
                (function() {
                    var input = document.getElementById('opponentNameInput');
                    if (input) {
                        input.value = '$safeJsName';
                        input.dispatchEvent(new Event('input', { bubbles: true }));
                    }
                })();
            """.trimIndent()
            webView.evaluateJavascript(jsCode, null)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        overlayView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6070B14"))
                cornerRadius = 24f
                setStroke(3, Color.parseColor("#F59E0B"))
            }
            setPadding(8, 8, 8, 8)
        }

        val headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 6, 12, 6)
        }

        statusText = TextView(this).apply {
            text = "MCGG OCR"
            setTextColor(Color.parseColor("#F59E0B"))
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val minBtn = Button(this).apply {
            text = " [ - ] "
            setTextColor(Color.WHITE)
            textSize = 10f
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(12, 4, 12, 4)
        }

        headerBar.addView(statusText)
        headerBar.addView(minBtn)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.textZoom = 65
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (isServiceDestroyed) return
                    try {
                        val miniCssJs = """
                            (function() {
                                if (document.getElementById('mcgg-mini-style')) return;
                                var style = document.createElement('style');
                                style.id = 'mcgg-mini-style';
                                style.innerHTML = `
                                    header, footer { display: none !important; }
                                    main { padding: 8px !important; max-width: 100% !important; }
                                    main > * + * { margin-top: 8px !important; }
                                    section { padding: 10px !important; border-radius: 12px !important; }
                                    #predictionCardsContainer > div:nth-child(n+2) { display: none !important; }
                                    #predictionCardsContainer { grid-template-columns: 1fr !important; gap: 6px !important; }
                                    #allAliveGrid { grid-template-columns: repeat(4, minmax(0, 1fr)) !important; gap: 4px !important; }
                                    #historyTimelineContainer, #accuracySummaryBadge { font-size: 10px !important; }
                                `;
                                document.head.appendChild(style);
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(miniCssJs, null)
                    } catch (_: Exception) {
                    }
                }
            }
            setBackgroundColor(Color.TRANSPARENT)
            try {
                loadUrl("file:///android_asset/index.html")
            } catch (_: Exception) {
            }
            layoutParams = LinearLayout.LayoutParams(560, 680)
        }

        minBtn.setOnClickListener {
            isMinimized = !isMinimized
            webView.visibility = if (isMinimized) View.GONE else View.VISIBLE
            minBtn.text = if (isMinimized) " [ + ] " else " [ - ] "
        }

        overlayView?.addView(headerBar)
        overlayView?.addView(webView)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 180
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        headerBar.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    try {
                        windowManager?.updateViewLayout(overlayView, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(overlayView, params)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        super.onDestroy()
        retryRunnable?.let { handler.removeCallbacks(it) }
        handler.removeCallbacksAndMessages(null)
        stopScreenCaptureResources()
        try {
            textRecognizer.close()
        } catch (_: Exception) {
        }
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Exception) {
        }
        overlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
    }
}
