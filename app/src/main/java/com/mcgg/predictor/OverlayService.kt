package com.mcgg.predictor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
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
                    statusText.text = "Scan Off"
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundServiceNotification()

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
            }
        } catch (_: Exception) {
            if (!isServiceDestroyed) {
                statusText.text = "OCR Ready"
            }
        }

        return START_STICKY
    }

    private fun startForegroundServiceNotification() {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
                val channel = NotificationChannel(
                    channelId,
                    "MCGG Predictor Auto-Scan",
                    NotificationManager.IMPORTANCE_LOW
                )
                manager.createNotificationChannel(channel)
            }

            val notification: Notification = NotificationCompat.Builder(this, channelId)
                .setContentTitle("MCGG Predictor OCR Aktif")
                .setContentText("Memantau ronde dan memprediksi lawan berikutnya")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build()

            startForeground(101, notification)
        } catch (_: Exception) {
        }
    }

    private fun startMediaProjection(resultCode: Int, data: Intent) {
        try {
            stopScreenCaptureResources()

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            val display = windowManager?.defaultDisplay
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
            } else {
                resources.displayMetrics.let {
                    metrics.widthPixels = it.widthPixels
                    metrics.heightPixels = it.heightPixels
                    metrics.densityDpi = it.densityDpi
                }
            }

            // Orientasi landscape untuk layar 1.5K (2720 x 1224)
            screenWidth = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(640)
            screenHeight = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(360)
            screenDensity = if (metrics.densityDpi > 0) metrics.densityDpi else 480

            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            val projection = projectionManager?.getMediaProjection(resultCode, data) ?: return
            mediaProjection = projection

            // Wajib pada Android 14+ sebelum memanggil createVirtualDisplay
            projection.registerCallback(projectionCallback, handler)

            val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            imageReader = reader

            virtualDisplay = projection.createVirtualDisplay(
                "MCGGScreenCapture",
                screenWidth,
                screenHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )

            startAutoScanLoop()
        } catch (_: Exception) {
            isScanning = false
            if (!isServiceDestroyed) {
                statusText.text = "Scan Gagal"
            }
        }
    }

    private fun startAutoScanLoop() {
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
                }
                if (!isServiceDestroyed) {
                    handler.postDelayed(this, 2200)
                }
            }
        }, 1800)
    }

    private fun captureAndScan() {
        if (isServiceDestroyed) return
        val reader = imageReader ?: return
        var image: Image? = null
        isScanning = true

        try {
            image = reader.acquireLatestImage()
            if (image == null) {
                isScanning = false
                return
            }

            val planes = image.planes
            if (planes.isEmpty()) {
                image.close()
                isScanning = false
                return
            }

            val buffer = planes[0].buffer
            buffer.rewind()
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = (rowStride - pixelStride * screenWidth).coerceAtLeast(0)
            val bitmapWidth = screenWidth + (if (pixelStride > 0) rowPadding / pixelStride else 0)

            val fullBitmap = Bitmap.createBitmap(
                bitmapWidth.coerceAtLeast(1),
                screenHeight.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)
            image.close()
            image = null

            // Crop area scoreboard kanan khusus 1.5K landscape (2720x1224)
            // x: 80% - 96%, y: 7% - 76%
            val cropX = (screenWidth * 0.80).toInt().coerceIn(0, (fullBitmap.width - 1).coerceAtLeast(0))
            val cropY = (screenHeight * 0.07).toInt().coerceIn(0, (fullBitmap.height - 1).coerceAtLeast(0))
            val cropW = (screenWidth * 0.16).toInt().coerceAtLeast(1).coerceAtMost(fullBitmap.width - cropX)
            val cropH = (screenHeight * 0.69).toInt().coerceAtLeast(1).coerceAtMost(fullBitmap.height - cropY)

            val croppedBitmap = if (cropW > 10 && cropH > 10) {
                Bitmap.createBitmap(fullBitmap, cropX, cropY, cropW, cropH)
            } else {
                fullBitmap
            }

            val inputImage = InputImage.fromBitmap(croppedBitmap, 0)
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    try {
                        if (!isServiceDestroyed) {
                            val rawText = visionText.text.trim()
                            if (rawText.isNotEmpty()) {
                                processOcrResult(rawText)
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        isScanning = false
                    }
                }
                .addOnFailureListener {
                    isScanning = false
                }
        } catch (_: Exception) {
            try {
                image?.close()
            } catch (_: Exception) {
            }
            isScanning = false
        }
    }

    private fun processOcrResult(text: String) {
        val lines = text.split("\n").map { it.trim() }.filter { it.length >= 2 }
        if (lines.isEmpty()) return

        val candidate = lines.firstOrNull { line ->
            line.any { it.isLetter() }
        } ?: return

        val now = System.currentTimeMillis()
        if (candidate != lastDetectedName || (now - lastScanTime) > 8000) {
            lastDetectedName = candidate
            lastScanTime = now

            handler.post {
                if (isServiceDestroyed) return@post
                try {
                    statusText.text = "OCR: $candidate"
                    val safeName = candidate.replace("\\", "\\\\").replace("'", "\\'").replace("\"", "\\\"")
                    webView.evaluateJavascript(
                        "if(typeof recordFightByName === 'function'){ recordFightByName('$safeName'); }",
                        null
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun stopScreenCaptureResources() {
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
        isScanning = false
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
