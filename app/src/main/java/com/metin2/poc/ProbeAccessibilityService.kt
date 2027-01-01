package com.metin2.poc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.roundToInt

private data class ProbeTouch(
    val px: Int,
    val py: Int,
    val width: Int,
    val height: Int
) {
    val xFrac: Double get() = px.toDouble() / width
    val yFrac: Double get() = py.toDouble() / height

    fun displayText(): String = String.format(
        Locale.US,
        "x=%.4f y=%.4f\npx=%d py=%d  %d x %d",
        xFrac,
        yFrac,
        px,
        py,
        width,
        height
    )

    fun copyText(): String = String.format(Locale.US, "%.4f, %.4f", xFrac, yFrac)

    fun logText(): String = String.format(
        Locale.US,
        "px=%d py=%d w=%d h=%d xFrac=%.6f yFrac=%.6f",
        px,
        py,
        width,
        height,
        xFrac,
        yFrac
    )
}

private object ProbeState {
    @Volatile var latest: ProbeTouch? = null
    @Volatile var frozen: Boolean = false
    @Volatile var overlayBounds: Rect? = null
}

class ProbeAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private var pill: LinearLayout? = null
    private var coordinates: TextView? = null
    private var freezeButton: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (Build.VERSION.SDK_INT >= 34) {
            val info = serviceInfo ?: AccessibilityServiceInfo()
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_SEND_MOTION_EVENTS
            info.setMotionEventSources(InputDevice.SOURCE_TOUCHSCREEN)
            serviceInfo = info
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Settings.canDrawOverlays(this)) showOverlay()
        Log.i(TAG, "touch inspection connected; gesture automation is not present")
    }

    override fun onMotionEvent(event: MotionEvent) {
        if (Build.VERSION.SDK_INT < 34 ||
            event.actionMasked != MotionEvent.ACTION_DOWN ||
            ProbeState.frozen
        ) {
            return
        }

        val (width, height) = realScreenSize()
        val px = event.rawX.roundToInt().coerceIn(0, width - 1)
        val py = event.rawY.roundToInt().coerceIn(0, height - 1)
        if (ProbeState.overlayBounds?.contains(px, py) == true) return

        val sample = ProbeTouch(px, py, width, height)
        ProbeState.latest = sample
        Log.i(TAG, sample.logText())
        mainHandler.post { updateCoordinates() }
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Permita o overlay nas configuracoes do Android.", Toast.LENGTH_SHORT).show()
            return
        }
        if (pill != null) {
            pill?.visibility = View.VISIBLE
            return
        }

        val readout = TextView(this).apply {
            text = ProbeState.latest?.displayText() ?: "Toque no jogo\nAguardando coordenadas"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        coordinates = readout

        val copy = controlButton("COPIAR") {
            val sample = ProbeState.latest
            if (sample == null) {
                Toast.makeText(this, "Ainda nao ha coordenada capturada.", Toast.LENGTH_SHORT).show()
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("XY probe", sample.copyText()))
                Toast.makeText(this, "Copiado: ${sample.copyText()}", Toast.LENGTH_SHORT).show()
            }
        }
        val freeze = controlButton(freezeLabel()) {
            ProbeState.frozen = !ProbeState.frozen
            freezeButton?.text = freezeLabel()
            updateCoordinates()
        }
        freezeButton = freeze

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 24, 28, 36))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.rgb(104, 220, 180))
            }
            setPadding(dp(8), dp(5), dp(8), dp(5))
            addView(readout, LinearLayout.LayoutParams(dp(190), dp(46)))
            addView(copy, LinearLayout.LayoutParams(dp(68), dp(42)))
            addView(freeze, LinearLayout.LayoutParams(dp(76), dp(42)))
        }
        pill = overlay
        installDrag(readout)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(12)
            title = "XY Probe"
        }
        layoutParams = params
        try {
            windowManager.addView(overlay, params)
            overlay.post { updateOverlayBounds() }
            updateCoordinates()
        } catch (error: SecurityException) {
            Log.e(TAG, "OVERLAY_PERMISSION_REJECTED", error)
            pill = null
            Toast.makeText(this, "Permissao de overlay negada.", Toast.LENGTH_LONG).show()
        } catch (error: WindowManager.BadTokenException) {
            Log.e(TAG, "OVERLAY_WINDOW_REJECTED", error)
            pill = null
            Toast.makeText(this, "Nao foi possivel abrir a bolha.", Toast.LENGTH_LONG).show()
        }
    }

    fun hideOverlay() {
        pill?.let { window ->
            windowManager.removeView(window)
        }
        pill = null
        coordinates = null
        freezeButton = null
        layoutParams = null
        ProbeState.overlayBounds = null
    }

    override fun onDestroy() {
        hideOverlay()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun updateCoordinates() {
        coordinates?.text = ProbeState.latest?.displayText() ?: "Toque no jogo\nAguardando coordenadas"
        freezeButton?.text = freezeLabel()
    }

    private fun freezeLabel(): String = if (ProbeState.frozen) "RETOMAR" else "CONGELAR"

    private fun controlButton(label: String, action: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 10f
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(104, 220, 180))
        setPadding(dp(3), 0, dp(3), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun installDrag(dragHandle: View) {
        dragHandle.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragStartX = params.x
                    dragStartY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (width, height) = realScreenSize()
                    val view = pill ?: return@setOnTouchListener true
                    val safeMaxY = (height * 0.80f).roundToInt() - view.height
                    params.x = (dragStartX + event.rawX - dragStartRawX)
                        .roundToInt().coerceIn(0, width - view.width)
                    params.y = (dragStartY + event.rawY - dragStartRawY)
                        .roundToInt().coerceIn(0, safeMaxY.coerceAtLeast(0))
                    windowManager.updateViewLayout(view, params)
                    updateOverlayBounds()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }
    }

    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartX = 0
    private var dragStartY = 0

    private fun updateOverlayBounds() {
        val view = pill ?: return
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        ProbeState.overlayBounds = Rect(
            location[0],
            location[1],
            location[0] + view.width,
            location[1] + view.height
        )
    }

    @Suppress("DEPRECATION")
    private fun realScreenSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val TAG = "XY_PROBE"

        @Volatile
        var instance: ProbeAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val expected = ComponentName(context, ProbeAccessibilityService::class.java).flattenToString()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
