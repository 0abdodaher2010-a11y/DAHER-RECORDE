package com.daher.recorder

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.*
import android.content.Context

class MainActivity : Activity() {

    private var isArabic = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showHome()
    }

    private fun showHome() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 30, 24, 30)
            setBackgroundColor(Color.rgb(12, 12, 12))
        }

        val title = TextView(this).apply {
            text = "DAHER RECORDER"
            textSize = 28f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = if (isArabic) "مسجل الشاشة للألعاب" else "GAME SCREEN RECORDER"
            textSize = 16f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        }

        val record = Button(this).apply {
            text = if (isArabic) "بدء التسجيل" else "START RECORDING"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(190, 20, 35))
            setOnClickListener {
                Toast.makeText(
                    this@MainActivity,
                    if (isArabic) "سيتم تفعيل التسجيل في الخطوة القادمة" else "Recording will be enabled in the next step",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        val language = Button(this).apply {
            text = if (isArabic) "English" else "العربية"
            setOnClickListener {
                isArabic = !isArabic
                showHome()
            }
        }

        val quality = TextView(this).apply {
            text = if (isArabic) "جودة التسجيل" else "Recording quality"
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val qualityList = Spinner(this)
        qualityList.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("360p", "480p", "720p", "1080p", "1440p")
        )

        val fps = TextView(this).apply {
            text = if (isArabic) "معدل الإطارات" else "Frame rate"
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val fpsList = Spinner(this)
        fpsList.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("24 FPS", "30 FPS", "60 FPS", "90 FPS", "120 FPS")
        )

        layout.addView(title)
        layout.addView(subtitle)
        layout.addView(language)
        layout.addView(quality)
        layout.addView(qualityList)
        layout.addView(fps)
        layout.addView(fpsList)
        layout.addView(record)

        setContentView(layout)
    }
}
