package com.mcgg.predictor

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val REQUEST_MEDIA_PROJECTION = 1001
    private var mediaProjectionManager: MediaProjectionManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            mediaProjectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        } catch (e: Exception) {
            Toast.makeText(this, "Error init: ${e.message}", Toast.LENGTH_LONG).show()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#070B14"))
            setPadding(64, 64, 64, 64)
        }

        val title = TextView(this).apply {
            text = "MCGG PREDICTOR OCR"
            textSize = 24f
            setTextColor(Color.parseColor("#F59E0B"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 16)
        }

        val subtitle = TextView(this).apply {
            text = "Mode Auto-Scan Layar (MediaProjection + ML Kit OCR).\nTidak perlu mengetik manual saat bertanding."
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 48)
        }

        val startBtn = Button(this).apply {
            text = "AKTIFKAN AUTO-SCAN & OVERLAY"
            setTextColor(Color.parseColor("#070B14"))
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F59E0B"))
                cornerRadius = 24f
            }
            setPadding(48, 32, 48, 32)
            setOnClickListener {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this@MainActivity)) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                        Toast.makeText(this@MainActivity, "Izinkan 'Tampilkan di atas aplikasi lain' dulu", Toast.LENGTH_LONG).show()
                    } else {
                        val captureIntent = mediaProjectionManager?.createScreenCaptureIntent()
                        if (captureIntent != null) {
                            startActivityForResult(captureIntent, REQUEST_MEDIA_PROJECTION)
                        } else {
                            Toast.makeText(this@MainActivity, "MediaProjection tidak tersedia di HP ini", Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Error tombol: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        val stopBtn = Button(this).apply {
            text = "MATIKAN OVERLAY"
            setTextColor(Color.parseColor("#F87171"))
            textSize = 13f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 24f
            }
            setPadding(48, 24, 48, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 32
            }
            setOnClickListener {
                try {
                    stopService(Intent(this@MainActivity, OverlayService::class.java))
                    Toast.makeText(this@MainActivity, "Overlay & Auto-Scan Dimatikan", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Error stop: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(startBtn)
        root.addView(stopBtn)
        setContentView(root)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_MEDIA_PROJECTION && resultCode == Activity.RESULT_OK && data != null) {
            try {
                val serviceIntent = Intent(this, OverlayService::class.java).apply {
                    putExtra("RESULT_CODE", resultCode)
                    putExtra("RESULT_DATA", data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
                Toast.makeText(this, "Auto-Scan OCR Aktif! Silakan buka MCGG.", Toast.LENGTH_SHORT).show()
                moveTaskToBack(true)
            } catch (e: Exception) {
                Toast.makeText(this, "Gagal menjalankan service: ${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Izin tangkap layar dibatalkan", Toast.LENGTH_SHORT).show()
        }
    }
}
