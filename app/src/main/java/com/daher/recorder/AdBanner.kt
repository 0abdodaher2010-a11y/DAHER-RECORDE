package com.daher.recorder

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import com.daher.recorder.RecorderState.Phase
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.MobileAds

/** A test banner that is hidden while recording. */
fun adBanner(activity: Activity): View {
    val app = activity.applicationContext
    Thread { MobileAds.initialize(app) }.start()

    val ad = AdView(activity)
    ad.setAdSize(AdSize.BANNER)
    ad.adUnitId = "ca-app-pub-3940256099942544/6300978111"

    val box = FrameLayout(activity)
    box.addView(ad, FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT,
        FrameLayout.LayoutParams.WRAP_CONTENT,
        Gravity.CENTER_HORIZONTAL
    ))

    val listener: () -> Unit = {
        box.visibility = if (RecorderState.phase == Phase.IDLE) View.VISIBLE else View.GONE
    }
    box.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            RecorderState.addListener(listener)
            listener()
        }

        override fun onViewDetachedFromWindow(v: View) {
            RecorderState.removeListener(listener)
            ad.destroy()
        }
    })

    ad.loadAd(AdRequest.Builder().build())
    return box
}
