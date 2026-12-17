package com.mcgg.predictor

import android.annotation.SuppressLint
import android.app.Activity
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
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class OverlayService : Service() {

        // WebView mode mini & ramping khusus overlay HP (langsung fokus Prediksi #1 + 1-Klik)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.textZoom = 65
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // Sembunyikan header besar, footer, HUD sekunder, & rapatkan padding agar pas di layar MCGG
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
                }
            }
            setBackgroundColor(Color.TRANSPARENT)
            loadUrl("file:///android_asset/index.html")
            layoutParams = LinearLayout.LayoutParams(560, 680)
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "mcgg_ocr_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "MCGG Predictor OCR",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("MCGG Predictor OCR Aktif")
            .setContentText("Auto-scan layar & overlay sedang berjalan")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()

        startForeground(1001, notification)
    }

    private fun startMediaProjection(resultCode: Int, data: Intent) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        // Paksa orientasi landscape (sesuai layar game MCGG 1.5K: 2720 x 1224)
        screenWidth = maxOf(metrics.widthPixels, metrics.heightPixels)
        screenHeight = minOf(metrics.widthPixels, metrics.heightPixels)
        screenDensity = metrics.densityDpi

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)

        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MCGGScreenCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )

        startAutoScanLoop()
    }

    private fun startAutoScanLoop() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!isScanning && mediaProjection != null) {
                    captureAndScan()
                }
                handler.postDelayed(this, 1800) // Scan setiap 1.8 detik
            }
        }, 1500)
    }

    private fun captureAndScan() {
        val image: Image = imageReader?.acquireLatestImage() ?: return
        isScanning = true

        try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            val fullBitmap = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)
            image.close()

            // Crop area scoreboard kanan khusus 1.5K landscape (2720x1224)
            // x: 80% - 96%, y: 7% - 76%
            val cropX = (screenWidth * 0.80).toInt().coerceAtLeast(0)
            val cropY = (screenHeight * 0.07).toInt().coerceAtLeast(0)
            val cropW = (screenWidth * 0.16).toInt().coerceAtMost(fullBitmap.width - cropX)
            val cropH = (screenHeight * 0.69).toInt().coerceAtMost(fullBitmap.height - cropY)

            val croppedBitmap = if (cropW > 10 && cropH > 10) {
                Bitmap.createBitmap(fullBitmap, cropX, cropY, cropW, cropH)
            } else {
                fullBitmap
            }

            val inputImage = InputImage.fromBitmap(croppedBitmap, 0)
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val rawText = visionText.text.trim()
                    if (rawText.isNotEmpty()) {
                        processOcrResult(rawText)
                    }
                    isScanning = false
                }
                .addOnFailureListener {
                    isScanning = false
                }
        } catch (e: Exception) {
            try { image.close() } catch (_: Exception) {}
            isScanning = false
        }
    }

    private fun processOcrResult(text: String) {
        val lines = text.split("\n").map { it.trim() }.filter { it.length >= 2 }
        if (lines.isEmpty()) return

        // Ambil kandidat nama/baris pertama yang terbaca jelas
        val candidate = lines.firstOrNull { line ->
            line.any { it.isLetter() }
        } ?: return

        val now = System.currentTimeMillis()
        if (candidate != lastDetectedName || (now - lastScanTime) > 8000) {
            lastDetectedName = candidate
            lastScanTime = now

            handler.post {
                statusText.text = "OCR: $candidate"
                val safeName = candidate.replace("'", "\\'").replace("\"", "\\\"")
                webView.evaluateJavascript(
                    "if(typeof recordFightByName === 'function'){ recordFightByName('$safeName'); }",
                    null
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Container Utama Overlay
        overlayView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60E1628"))
                setStroke(3, Color.parseColor("#F59E0B"))
                cornerRadius = 24f
            }
            setPadding(8, 8, 8, 8)
        }

        // Header Bar (Bisa digeser / drag)
        val headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 10, 16, 10)
        }

        val titleText = TextView(this).apply {
            text = "MCGG OCR"
            textSize = 11f
            setTextColor(Color.parseColor("#F59E0B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        statusText = TextView(this).apply {
            text = "Scan..."
            textSize = 10f
            setTextColor(Color.parseColor("#34D399"))
            setPadding(8, 0, 12, 0)
        }

        val minBtn = TextView(this).apply {
            text = " [ - ] "
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
        }

        val closeBtn = TextView(this).apply {
            text = " [ X ] "
            textSize = 12f
            setTextColor(Color.parseColor("#F87171"))
            setOnClickListener { stopSelf() }
        }

        headerBar.addView(titleText)
        headerBar.addView(statusText)
        headerBar.addView(minBtn)
        headerBar.addView(closeBtn)

        // WebView lebih ramping & pas untuk layar 1.5K (1224x2720)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.textZoom = 70
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = WebViewClient()
            setBackgroundColor(Color.TRANSPARENT)
            loadUrl("file:///android_asset/index.html")
            layoutParams = LinearLayout.LayoutParams(680, 820)
        }

        // Tombol Minimize / Expand agar tidak menghalangi layar saat war
        minBtn.setOnClickListener {
            isMinimized = !isMinimized
            webView.visibility = if (isMinimized) View.GONE else View.VISIBLE
            minBtn.text = if (isMinimized) " [ + ] " else " [ - ] "
        }

        overlayView.addView(headerBar)
        overlayView.addView(webView)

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

        // Logika Geser (Drag) Jendela Overlay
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
                    windowManager.updateViewLayout(overlayView, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(overlayView, params)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        textRecognizer.close()
        if (::overlayView.isInitialized) {
            windowManager.removeView(overlayView)
        }
    }
}
