package com.daher.recorder

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {

    private var isArabic = true

    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var recordButton: Button
    private lateinit var languageButton: Button
    private lateinit var qualityLabel: TextView
    private lateinit var qualitySpinner: Spinner
    private lateinit var fpsLabel: TextView
    private lateinit var fpsSpinner: Spinner

    private val permissionRequestCode = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUi()
        updateTexts()
    }

    private fun setupUi() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 30, 24, 30)
            setBackgroundColor(Color.rgb(12, 12, 12))
        }

        titleView = TextView(this).apply {
            text = "DAHER RECORDER"
            textSize = 28f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        subtitleView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        }

        languageButton = Button(this).apply {
            setOnClickListener {
                isArabic = !isArabic
                updateTexts()
            }
        }

        qualityLabel = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        qualitySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("360p", "480p", "720p", "1080p", "1440p")
            )
        }

        fpsLabel = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        fpsSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("24 FPS", "30 FPS", "60 FPS", "90 FPS", "120 FPS")
            )
        }

        recordButton = Button(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(190, 20, 35))
            setOnClickListener {
                if (hasRequiredPermissions()) {
                    startRecordingFlow()
                } else {
                    requestRequiredPermissions()
                }
            }
        }

        layout.addView(titleView)
        layout.addView(subtitleView)
        layout.addView(languageButton)
        layout.addView(qualityLabel)
        layout.addView(qualitySpinner)
        layout.addView(fpsLabel)
        layout.addView(fpsSpinner)
        layout.addView(recordButton)

        setContentView(layout)
    }

    private fun updateTexts() {
        subtitleView.text = if (isArabic) "مسجل الشاشة للألعاب" else "GAME SCREEN RECORDER"
        languageButton.text = if (isArabic) "English" else "العربية"
        qualityLabel.text = if (isArabic) "جودة التسجيل" else "Recording quality"
        fpsLabel.text = if (isArabic) "معدل الإطارات" else "Frame rate"
        recordButton.text = if (isArabic) "بدء التسجيل" else "START RECORDING"
    }

    private fun getRequiredPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions.toTypedArray()
    }

    private fun hasRequiredPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return getRequiredPermissions().all { permission ->
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestRequiredPermissions() {
        val permissions = getRequiredPermissions()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && permissions.isNotEmpty()) {
            requestPermissions(permissions, permissionRequestCode)
        } else {
            startRecordingFlow()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permissionRequestCode) {
            if (hasRequiredPermissions()) {
                startRecordingFlow()
            } else {
                Toast.makeText(
                    this,
                    if (isArabic) "يلزم منح الأذونات للمتابعة" else "Permissions are required to continue",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun startRecordingFlow() {
        val selectedQuality = qualitySpinner.selectedItem?.toString() ?: "720p"
        val selectedFps = fpsSpinner.selectedItem?.toString() ?: "60 FPS"

        Toast.makeText(
            this,
            if (isArabic) {
                "جاهز للتسجيل بجودة $selectedQuality و $selectedFps"
            } else {
                "Ready to record at $selectedQuality, $selectedFps"
            },
            Toast.LENGTH_LONG
        ).show()
    }
}
