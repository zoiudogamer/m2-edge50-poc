package com.metin2.poc

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot

class VisionPocService : Service() {

    companion object {
        private const val TAG = "M2POC"
        private const val PREFS_NAME = "m2_poc_prefs"
        private const val LOOP_INTERVAL_MS = 330L // ~3.0 FPS (idêntico ao LOOP_DELAY=0.35s do PC)
        private const val TARGET_CAPTURE_MAX_DIM = 960 // Escala leve no VirtualDisplay preservando nitidez da seta verde
        private const val CROSSHAIR_SIZE_PX = 96
        private const val BUBBLE_SIZE_DP = 46
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var automation: AutomationController? = null

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var hudContainer: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var visionTextView: TextView? = null
    private var autoTextView: TextView? = null
    private var modeBtnView: TextView? = null
    private var jewelModeBtnView: TextView? = null
    private var arrowTimeoutBtnView: TextView? = null
    private var thrBtnView: TextView? = null
    private var stabBtnView: TextView? = null
    private var durBtnView: TextView? = null
    private var a11yBtnView: TextView? = null

    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleDrawable: GradientDrawable? = null

    private var crosshairView: CrosshairMarkerView? = null
    private var crosshairParams: WindowManager.LayoutParams? = null

    @Volatile
    private var hudBoundsOnScreen = RectF()

    private var lastRoiResult: GreenArrowRoiResult? = null

    private var curRealW = 0
    private var curRealH = 0
    private var curCapW = 0
    private var curCapH = 0

    @Volatile
    private var running = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection encerrado pelo sistema/usuário.")
            running = false
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        startAsForeground()

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultData: Intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("RESULT_DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra("RESULT_DATA")
        } ?: run {
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        automation = AutomationController(
            callbackHandler = mainHandler,
            prefs = prefs
        )
        PocAccessibilityService.emergencyStopListener = {
            automation?.forceOff("VOLUME_DOWN_EMERGENCY")
            mainHandler.post {
                refreshControlBarUi()
                crosshairView?.visibility = View.GONE
            }
        }

        setupOverlayHud()
        setupFloatingBubble()
        setupCrosshairOverlay()
        startCapturePipeline(resultCode, resultData)
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        workerHandler?.post { syncDisplayGeometryIfNeeded() }
        mainHandler.post {
            clampOverlayWindowToScreen(hudContainer, hudParams)
            clampOverlayWindowToScreen(bubbleView, bubbleParams)
            updateHudBoundsOnUiThread()
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density + 0.5f).toInt()
    }

    private fun startAsForeground() {
        val chId = "m2_edge50_poc"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(chId, "M2 Vision POC", NotificationManager.IMPORTANCE_LOW)
        )

        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, VisionPocService::class.java).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause),
            "PARAR",
            stopIntent
        ).build()

        val notif = Notification.Builder(this, chId)
            .setContentTitle("M2 Edge 50 Pro — POC Fase 1")
            .setContentText("Visão ativa (AUTO inicia OFF; Volume - desliga LIVE)")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .addAction(stopAction)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notif)
        }
    }

    private fun makePillButton(
        label: String,
        bgColor: Int,
        marginEndPx: Int = 10,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            textSize = 10.5f
            setTextColor(Color.WHITE)
            setBackgroundColor(bgColor)
            setPadding(16, 8, 16, 8)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = marginEndPx
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    /**
     * Listener de arraste livre com touchSlop:
     *  - Distingue toque simples (onTap) de arraste (ACTION_MOVE > touchSlop).
     *  - Faz clamp de x/y dentro da resolução real atual da tela (paisagem ou retrato).
     *  - Sincroniza hudBoundsOnScreen (OVERLAY_ZONE) ao soltar o dedo.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragTouchListener(
        dragTriggerView: View,
        windowRootView: View,
        windowLayoutParams: WindowManager.LayoutParams,
        onTap: (() -> Unit)? = null
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var downRawX = 0f
        var downRawY = 0f
        var startParamX = 0
        var startParamY = 0
        var dragging = false

        dragTriggerView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startParamX = windowLayoutParams.x
                    startParamY = windowLayoutParams.y
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && hypot(dx, dy) > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val (screenW, screenH) = readPhysicalScreenSize()
                        val viewW = windowRootView.width.coerceAtLeast(1)
                        val viewH = windowRootView.height.coerceAtLeast(1)
                        val maxX = (screenW - viewW).coerceAtLeast(0)
                        val maxY = (screenH - viewH).coerceAtLeast(0)

                        val newX = (startParamX + dx.toInt()).coerceIn(0, maxX)
                        val newY = (startParamY + dy.toInt()).coerceIn(0, maxY)
                        if (windowLayoutParams.x != newX || windowLayoutParams.y != newY) {
                            windowLayoutParams.x = newX
                            windowLayoutParams.y = newY
                            runCatching { windowManager?.updateViewLayout(windowRootView, windowLayoutParams) }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        updateHudBoundsOnUiThread()
                    } else {
                        onTap?.invoke()
                    }
                    dragging = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        updateHudBoundsOnUiThread()
                    }
                    dragging = false
                    true
                }

                else -> false
            }
        }
    }

    private fun clampOverlayWindowToScreen(view: View?, lp: WindowManager.LayoutParams?) {
        if (view == null || lp == null || view.visibility != View.VISIBLE) return
        val (screenW, screenH) = readPhysicalScreenSize()
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) {
            view.post {
                clampOverlayWindowToScreen(view, lp)
                updateHudBoundsOnUiThread()
            }
            return
        }
        val maxX = (screenW - w).coerceAtLeast(0)
        val maxY = (screenH - h).coerceAtLeast(0)
        val clampedX = lp.x.coerceIn(0, maxX)
        val clampedY = lp.y.coerceIn(0, maxY)
        if (lp.x != clampedX || lp.y != clampedY) {
            lp.x = clampedX
            lp.y = clampedY
            runCatching { windowManager?.updateViewLayout(view, lp) }
        }
    }

    private fun setupOverlayHud() {
        if (hudContainer != null) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val dragHandleLabel = TextView(this).apply {
            text = "⠿ M2 POC (arraste aqui)"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(156, 163, 175))
            setPadding(4, 4, 16, 4)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }

        val minimizeBtn = makePillButton("—", 0xFF4B5563.toInt(), marginEndPx = 0) {
            minimizeHudToBubble()
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 4)
            addView(dragHandleLabel)
            addView(minimizeBtn)
        }

        visionTextView = TextView(this).apply {
            text = "M2 POC: inicializando modelo YOLO11n..."
            textSize = 10.5f
            setTextColor(Color.GREEN)
        }

        autoTextView = TextView(this).apply {
            text = "AUTO:OFF (desligado por padrão)"
            textSize = 10.5f
            setTextColor(Color.LTGRAY)
            setPadding(0, 3, 0, 6)
        }

        modeBtnView = makePillButton("AUTO:OFF", 0xFF374151.toInt()) {
            automation?.cycleMode()
            refreshControlBarUi()
            if (automation?.mode == AutoMode.OFF) {
                crosshairView?.visibility = View.GONE
            }
        }

        jewelModeBtnView = makePillButton("Modo Joia:OFF", 0xFF374151.toInt()) {
            automation?.setJewelModeEnabled(automation?.jewelModeEnabled != true)
            refreshControlBarUi()
        }

        val initialTimeoutSec = automation?.arrowTimeoutSec ?: AutomationController.DEFAULT_ARROW_TIMEOUT_SEC
        arrowTimeoutBtnView = makePillButton("Seta:${initialTimeoutSec}s", 0xFF0F766E.toInt()) {
            automation?.cycleArrowTimeoutSec()
            refreshControlBarUi()
        }

        thrBtnView = makePillButton("Thr:0.45", 0xFF1E3A8A.toInt()) {
            automation?.cycleConfThreshold()
            refreshControlBarUi()
        }

        stabBtnView = makePillButton("Stab:2x", 0xFF1E3A8A.toInt()) {
            automation?.toggleStabilityRequirement()
            refreshControlBarUi()
        }

        durBtnView = makePillButton("Hold:2150ms", 0xFF1E3A8A.toInt()) {
            automation?.toggleTapDuration()
            refreshControlBarUi()
        }

        a11yBtnView = makePillButton("A11Y:OFF", 0xFF7C2D12.toInt()) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }

        val closeBtn = makePillButton("✕ Sair", 0xFF7F1D1D.toInt(), marginEndPx = 0) {
            stopSelf()
        }

        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(modeBtnView)
            addView(jewelModeBtnView)
            addView(arrowTimeoutBtnView)
            addView(thrBtnView)
            addView(stabBtnView)
            addView(durBtnView)
            addView(a11yBtnView)
            addView(closeBtn)
        }

        val controlsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(controlsRow)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xD9000000.toInt())
            setPadding(18, 10, 18, 10)
            addView(headerRow)
            addView(visionTextView)
            addView(autoTextView)
            addView(controlsScroll)
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateHudBoundsOnUiThread()
            }
        }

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
            x = 28
            y = 20
        }

        hudContainer = container
        hudParams = params

        // Permite arrastar pelo cabeçalho, pelos textos informativos ou pelo fundo do painel sem afetar os botões
        attachDragTouchListener(dragHandleLabel, container, params)
        attachDragTouchListener(visionTextView!!, container, params)
        attachDragTouchListener(autoTextView!!, container, params)
        attachDragTouchListener(container, container, params)

        windowManager?.addView(container, params)
        refreshControlBarUi()
    }

    private fun setupFloatingBubble() {
        if (bubbleView != null) return
        val sizePx = dpToPx(BUBBLE_SIZE_DP)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xE61F2937.toInt())
            setStroke(dpToPx(2), Color.WHITE)
        }
        bubbleDrawable = bg

        val bubble = TextView(this).apply {
            text = "M2"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = bg
            visibility = View.GONE
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 28
            y = 20
        }

        bubbleView = bubble
        bubbleParams = params

        attachDragTouchListener(
            dragTriggerView = bubble,
            windowRootView = bubble,
            windowLayoutParams = params,
            onTap = { restoreHudFromBubble() }
        )

        windowManager?.addView(bubble, params)
    }

    private fun minimizeHudToBubble() {
        val hud = hudContainer ?: return
        val hParams = hudParams ?: return
        val bubble = bubbleView ?: return
        val bParams = bubbleParams ?: return

        val (screenW, screenH) = readPhysicalScreenSize()
        val bSize = dpToPx(BUBBLE_SIZE_DP)
        bParams.x = hParams.x.coerceIn(0, (screenW - bSize).coerceAtLeast(0))
        bParams.y = hParams.y.coerceIn(0, (screenH - bSize).coerceAtLeast(0))

        hud.visibility = View.GONE
        bubble.visibility = View.VISIBLE
        runCatching { windowManager?.updateViewLayout(bubble, bParams) }

        updateHudBoundsOnUiThread()
        bubble.post { updateHudBoundsOnUiThread() }
    }

    private fun restoreHudFromBubble() {
        val hud = hudContainer ?: return
        val hParams = hudParams ?: return
        val bubble = bubbleView ?: return
        val bParams = bubbleParams ?: return

        val (screenW, screenH) = readPhysicalScreenSize()
        val knownW = hud.width
        val knownH = hud.height
        if (knownW > 0 && knownH > 0) {
            hParams.x = bParams.x.coerceIn(0, (screenW - knownW).coerceAtLeast(0))
            hParams.y = bParams.y.coerceIn(0, (screenH - knownH).coerceAtLeast(0))
        } else {
            hParams.x = bParams.x.coerceIn(0, screenW)
            hParams.y = bParams.y.coerceIn(0, screenH)
        }

        bubble.visibility = View.GONE
        hud.visibility = View.VISIBLE
        runCatching { windowManager?.updateViewLayout(hud, hParams) }

        updateHudBoundsOnUiThread()
        hud.post {
            clampOverlayWindowToScreen(hud, hParams)
            updateHudBoundsOnUiThread()
        }
    }

    private fun setupCrosshairOverlay() {
        if (crosshairView != null) return
        crosshairView = CrosshairMarkerView(this).apply {
            visibility = View.GONE
        }
        crosshairParams = WindowManager.LayoutParams(
            CROSSHAIR_SIZE_PX,
            CROSSHAIR_SIZE_PX,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        windowManager?.addView(crosshairView, crosshairParams)
    }

    private fun updateHudBoundsOnUiThread() {
        val hud = hudContainer
        val bubble = bubbleView
        val activeOverlay: View? = when {
            hud != null && hud.visibility == View.VISIBLE -> hud
            bubble != null && bubble.visibility == View.VISIBLE -> bubble
            else -> null
        }
        if (activeOverlay == null) {
            hudBoundsOnScreen = RectF()
            return
        }
        if (activeOverlay.width <= 0 || activeOverlay.height <= 0) {
            activeOverlay.post { updateHudBoundsOnUiThread() }
            return
        }
        val loc = IntArray(2)
        activeOverlay.getLocationOnScreen(loc)
        hudBoundsOnScreen = RectF(
            loc[0].toFloat(),
            loc[1].toFloat(),
            (loc[0] + activeOverlay.width).toFloat(),
            (loc[1] + activeOverlay.height).toFloat()
        )
        if (activeOverlay === hud) {
            moveHudAwayFromAttackArrowRoi(hud, hudBoundsOnScreen)
        }
    }

    private fun moveHudAwayFromAttackArrowRoi(hud: View, bounds: RectF) {
        val params = hudParams ?: return
        val (screenW, screenH) = if (curRealW > 0 && curRealH > 0) {
            curRealW to curRealH
        } else {
            readPhysicalScreenSize()
        }
        if (screenW <= 0 || screenH <= 0) return

        val padding = 8f
        val arrowRoi = RectF(
            AutomationController.ARROW_ROI_LEFT_FRAC * screenW - padding,
            AutomationController.ARROW_ROI_TOP_FRAC * screenH - padding,
            AutomationController.ARROW_ROI_RIGHT_FRAC * screenW + padding,
            AutomationController.ARROW_ROI_BOTTOM_FRAC * screenH + padding
        )
        val overlapsArrowRoi = bounds.left < arrowRoi.right &&
            bounds.right > arrowRoi.left &&
            bounds.top < arrowRoi.bottom &&
            bounds.bottom > arrowRoi.top
        if (!overlapsArrowRoi) return

        val rightAlignedX = (screenW - hud.width - 28).coerceAtLeast(0)
        val rightAlignedBounds = RectF(
            rightAlignedX.toFloat(),
            bounds.top,
            (rightAlignedX + hud.width).toFloat(),
            bounds.bottom
        )
        val rightSideStillCoversArrow = rightAlignedBounds.left < arrowRoi.right &&
            rightAlignedBounds.right > arrowRoi.left
        val rightAlignedY = if (rightSideStillCoversArrow) {
            (arrowRoi.bottom + padding).toInt()
        } else {
            params.y
        }
        if (params.x == rightAlignedX && params.y == rightAlignedY) return

        val oldX = params.x
        val oldY = params.y
        params.x = rightAlignedX
        params.y = rightAlignedY
        try {
            windowManager?.updateViewLayout(hud, params)
            Log.i(
                TAG,
                "[HUD] reposition reason=ATTACK_ARROW_ROI from=($oldX,$oldY) to=($rightAlignedX,$rightAlignedY)"
            )
        } catch (e: RuntimeException) {
            params.x = oldX
            params.y = oldY
            Log.e(TAG, "Falha ao reposicionar HUD fora da ROI da seta", e)
        }
    }

    private fun refreshControlBarUi(lastDecision: AutoDecision? = null) {
        val auto = automation ?: return
        val mode = auto.mode
        val a11yOn = PocAccessibilityService.isActive()

        val modeColor = when (mode) {
            AutoMode.OFF -> 0xFF374151.toInt()
            AutoMode.DRY_RUN -> 0xFF0E7490.toInt()
            AutoMode.LIVE_SINGLE_TAP -> if (a11yOn) 0xFF15803D.toInt() else 0xFFB91C1C.toInt()
        }

        modeBtnView?.text = "AUTO:${mode.shortLabel}"
        modeBtnView?.setBackgroundColor(modeColor)
        bubbleDrawable?.setColor(modeColor)

        jewelModeBtnView?.text = if (auto.jewelModeEnabled) "Modo Joia:ON" else "Modo Joia:OFF"
        jewelModeBtnView?.setBackgroundColor(
            if (auto.jewelModeEnabled) 0xFF854D0E.toInt() else 0xFF374151.toInt()
        )

        arrowTimeoutBtnView?.text = "Seta:${auto.arrowTimeoutSec}s"
        thrBtnView?.text = "Thr:${"%.2f".format(auto.confThreshold)}"
        stabBtnView?.text = "Stab:${auto.requiredStabilityHits}x"
        durBtnView?.text = if (auto.tapDurationMs >= 1000L) "Hold:${auto.tapDurationMs}ms" else "Tap:${auto.tapDurationMs}ms"

        a11yBtnView?.text = if (a11yOn) "A11Y:ON" else "A11Y:OFF"
        a11yBtnView?.setBackgroundColor(if (a11yOn) 0xFF166534.toInt() else 0xFF9A3412.toInt())

        val decision = lastDecision
        when {
            mode == AutoMode.OFF -> {
                autoTextView?.setTextColor(Color.LTGRAY)
                autoTextView?.text = "AUTO:OFF | taps:${auto.tapCount} | last:${auto.lastTapSummary}"
            }
            mode == AutoMode.LIVE_SINGLE_TAP && !a11yOn -> {
                autoTextView?.setTextColor(Color.rgb(255, 100, 100))
                autoTextView?.text = "⚠️ AUTO:LIVE BLOQUEADO — Serviço de Acessibilidade INATIVO! Toque em [A11Y:OFF]"
            }
            decision != null -> {
                val color = when (decision.crosshairState) {
                    CrosshairState.TAPPING_LIVE -> Color.rgb(74, 222, 128)
                    CrosshairState.LOCKED_DRY -> Color.CYAN
                    CrosshairState.BLOCKED_NO_A11Y -> Color.rgb(255, 100, 100)
                    CrosshairState.PENDING_LOCK -> Color.YELLOW
                    CrosshairState.HIDDEN -> Color.LTGRAY
                }
                autoTextView?.setTextColor(color)
                val coordStr = if (decision.targetX >= 0f) {
                    "(${decision.targetX.toInt()},${decision.targetY.toInt()}) c=${"%.2f".format(decision.targetConf)}"
                } else "sem-alvo"
                autoTextView?.text = "AUTO:${mode.shortLabel} [${decision.action}:${decision.reason}] " +
                    "alvo:$coordStr | taps:${decision.tapCount} | last:${decision.lastTapSummary}"
            }
            else -> {
                autoTextView?.setTextColor(Color.CYAN)
                autoTextView?.text = "AUTO:${mode.shortLabel} aguardando próximo ciclo... | taps:${auto.tapCount}"
            }
        }
        updateHudBoundsOnUiThread()
    }

    private fun updateCrosshairOnUiThread(decision: AutoDecision) {
        val view = crosshairView ?: return
        val lp = crosshairParams ?: return

        if (decision.crosshairState == CrosshairState.HIDDEN || decision.targetX < 0f || decision.targetY < 0f) {
            if (view.visibility != View.GONE) {
                view.visibility = View.GONE
            }
            return
        }

        val strokeColor = when (decision.crosshairState) {
            CrosshairState.LOCKED_DRY -> Color.CYAN
            CrosshairState.TAPPING_LIVE -> Color.rgb(255, 140, 0)
            CrosshairState.BLOCKED_NO_A11Y -> Color.RED
            CrosshairState.PENDING_LOCK -> Color.YELLOW
            CrosshairState.HIDDEN -> Color.TRANSPARENT
        }
        view.setMarkerColor(strokeColor)

        val half = CROSSHAIR_SIZE_PX / 2
        val newX = (decision.targetX.toInt() - half)
        val newY = (decision.targetY.toInt() - half)
        if (lp.x != newX || lp.y != newY) {
            lp.x = newX
            lp.y = newY
            runCatching { windowManager?.updateViewLayout(view, lp) }
        }
        if (view.visibility != View.VISIBLE) {
            view.visibility = View.VISIBLE
        }
    }

    private fun readPhysicalScreenSize(): Pair<Int, Int> {
        val bounds = windowManager!!.maximumWindowMetrics.bounds
        return bounds.width() to bounds.height()
    }

    private fun computeCaptureSize(realW: Int, realH: Int): Pair<Int, Int> {
        val maxSide = maxOf(realW, realH).coerceAtLeast(1)
        val scale = (TARGET_CAPTURE_MAX_DIM.toFloat() / maxSide).coerceAtMost(1.0f)
        val capW = (((realW * scale).toInt() + 1) and -2).coerceAtLeast(160)
        val capH = (((realH * scale).toInt() + 1) and -2).coerceAtLeast(160)
        return capW to capH
    }

    private fun startCapturePipeline(resultCode: Int, resultData: Intent) {
        val (realW, realH) = readPhysicalScreenSize()
        curRealW = realW
        curRealH = realH
        val (capW, capH) = computeCaptureSize(realW, realH)
        curCapW = capW
        curCapH = capH
        val capDpi = (resources.displayMetrics.densityDpi * curCapW / realW.coerceAtLeast(1)).coerceAtLeast(120)

        workerThread = HandlerThread("M2Edge50Worker", Process.THREAD_PRIORITY_DEFAULT).apply { start() }
        workerHandler = Handler(workerThread!!.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(resultCode, resultData)

        // Obrigatório no Android 14/15 antes de createVirtualDisplay
        projection?.registerCallback(projectionCallback, workerHandler)

        imageReader = ImageReader.newInstance(curCapW, curCapH, PixelFormat.RGBA_8888, 2)
        virtualDisplay = projection?.createVirtualDisplay(
            "M2Edge50Cap",
            curCapW,
            curCapH,
            capDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            workerHandler
        )

        running = true
        lastRoiResult = null
        workerHandler?.post {
            Log.i(
                TAG,
                "[INIT] Pipeline TARGET_MODE iniciado sem YOLO11 (cap=${curCapW}x${curCapH}, screen=${curRealW}x${curRealH})."
            )
            loopTick()
        }
    }

    private fun syncDisplayGeometryIfNeeded() {
        if (!running || virtualDisplay == null) return
        val (newRealW, newRealH) = readPhysicalScreenSize()
        if (newRealW == curRealW && newRealH == curRealH) return

        val (newCapW, newCapH) = computeCaptureSize(newRealW, newRealH)
        val newDpi = (resources.displayMetrics.densityDpi * newCapW / newRealW.coerceAtLeast(1)).coerceAtLeast(120)

        Log.i(TAG, "Rotação detectada: ${curRealW}x${curRealH} -> ${newRealW}x${newRealH}. Redimensionando VirtualDisplay.")
        val oldReader = imageReader
        val newReader = ImageReader.newInstance(newCapW, newCapH, PixelFormat.RGBA_8888, 2)

        virtualDisplay?.resize(newCapW, newCapH, newDpi)
        virtualDisplay?.surface = newReader.surface
        oldReader?.close()

        imageReader = newReader
        curRealW = newRealW
        curRealH = newRealH
        curCapW = newCapW
        curCapH = newCapH
        lastRoiResult = null
    }

    private fun loopTick() {
        if (!running) return
        syncDisplayGeometryIfNeeded()

        if (automation?.shouldSkipInferenceNow() == true) {
            workerHandler?.postDelayed({ loopTick() }, LOOP_INTERVAL_MS)
            return
        }

        val image = imageReader?.acquireLatestImage()
        if (image != null) {
            try {
                lastRoiResult = AutomationController.inspectGreenArrowRoi(
                    image = image,
                    realScreenW = curRealW,
                    realScreenH = curRealH,
                    overlayBoundsOnScreen = hudBoundsOnScreen,
                    includeJewelSignals = automation?.jewelModeEnabled == true &&
                        automation?.mode == AutoMode.LIVE_SINGLE_TAP
                )
            } catch (t: Throwable) {
                lastRoiResult = null
                Log.e(TAG, "Erro ao inspecionar ROI da seta verde", t)
            } finally {
                image.close()
            }
        } else {
            lastRoiResult = null
        }

        val roi = lastRoiResult
        if (roi != null) {
            try {
                val auto = automation!!
                val decision = auto.evaluateTargetCycle(
                    roi = roi,
                    screenW = curRealW,
                    screenH = curRealH,
                    overlayBoundsOnScreen = hudBoundsOnScreen
                )

                val (color, msg) = if (roi.isBlackFrame) {
                    Color.RED to "TELA PRETA (selecione 'Tela inteira' no popup) | TARGET_MODE"
                } else {
                    val arrowLabel = if (roi.greenArrowVisible) "SETA:ON" else "SETA:OFF"
                    val reviveFlag = if (roi.retornarAquiVisible) " | RET:ON" else ""
                    val swarmFlag = if (roi.mobSwarmKeep) " | SWARM:${(roi.mobSwarmRatio * 100f).toInt()}%(${roi.mobSwarmActiveQuadrants}Q)" else ""
                    val txt = "[${auto.currentTargetStateName()}] $arrowLabel (lim:${auto.arrowTimeoutSec}s)$reviveFlag$swarmFlag | " +
                        "greenPx:${roi.greenPx}/${roi.totalRoiPx} | roi:${roi.checkMs}ms"
                    Color.GREEN to txt
                }

                mainHandler.post {
                    visionTextView?.setTextColor(color)
                    visionTextView?.text = msg
                    refreshControlBarUi(decision)
                    updateCrosshairOnUiThread(decision)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Erro no loopTick", t)
            }
        }
        workerHandler?.postDelayed({ loopTick() }, LOOP_INTERVAL_MS)
    }

    override fun onDestroy() {
        running = false
        PocAccessibilityService.emergencyStopListener = null
        PocAccessibilityService.instance?.requestStopContinuousHold("SERVICE_DESTROY")
        automation?.forceOff("SERVICE_DESTROY")
        workerHandler?.removeCallbacksAndMessages(null)
        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        workerThread?.quitSafely()
        lastRoiResult = null
        crosshairView?.let { runCatching { windowManager?.removeView(it) } }
        crosshairView = null
        bubbleView?.let { runCatching { windowManager?.removeView(it) } }
        bubbleView = null
        hudContainer?.let { runCatching { windowManager?.removeView(it) } }
        hudContainer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Mira vazada (centro transparente + FLAG_NOT_TOUCHABLE):
     *  - Permite auditar exatamente o pixel (x, y) em DRY_RUN e LIVE_SINGLE_TAP.
     *  - Não bloqueia cliques reais nem gestos do AccessibilityService.
     *  - Não tampa o miolo da pedra para o próximo frame do YOLO.
     */
    private class CrosshairMarkerView(context: Context) : View(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            color = Color.CYAN
        }

        fun setMarkerColor(color: Int) {
            if (ringPaint.color != color) {
                ringPaint.color = color
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = minOf(cx, cy) - 10f
            canvas.drawCircle(cx, cy, r, ringPaint)
            // 4 traços externos sem cobrir o pixel central da pedra
            canvas.drawLine(cx - r - 8f, cy, cx - r + 6f, cy, ringPaint)
            canvas.drawLine(cx + r - 6f, cy, cx + r + 8f, cy, ringPaint)
            canvas.drawLine(cx, cy - r - 8f, cx, cy - r + 6f, ringPaint)
            canvas.drawLine(cx, cy + r - 6f, cx, cy + r + 8f, ringPaint)
        }
    }
}
