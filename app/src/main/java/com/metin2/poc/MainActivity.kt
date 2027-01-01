package com.metin2.poc

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var touchResult: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        val (width, height) = realScreenSize()
        val heading = TextView(this).apply {
            text = "XY Probe — captura de toque em paisagem"
            textSize = 23f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val instructions = TextView(this).apply {
            text = "Toque em qualquer ponto. Coordenadas e frações aparecem abaixo e no Logcat (tag XY_PROBE)."
            textSize = 16f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 32)
        }
        touchResult = TextView(this).apply {
            text = "Tela real: w=$width px, h=$height px\nAguardando toque..."
            textSize = 20f
            setTextColor(Color.rgb(104, 220, 180))
            gravity = Gravity.CENTER
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 24, 32, 24)
            setBackgroundColor(Color.rgb(18, 22, 28))
            addView(heading)
            addView(instructions)
            addView(touchResult)
        })
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            recordTouch(event)
        }
        return true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun recordTouch(event: MotionEvent) {
        val (width, height) = realScreenSize()
        val px = event.rawX.roundToInt()
        val py = event.rawY.roundToInt()
        val xFrac = px.toDouble() / width
        val yFrac = py.toDouble() / height
        val xText = String.format(Locale.US, "%.6f", xFrac)
        val yText = String.format(Locale.US, "%.6f", yFrac)

        touchResult.text = "px=$px   py=$py\nw=$width   h=$height\nxFrac=$xText\nyFrac=$yText"
        Log.i("XY_PROBE", "px=$px py=$py w=$width h=$height xFrac=$xText yFrac=$yText")
    }

    @Suppress("DEPRECATION")
    private fun realScreenSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            )
    }
}
