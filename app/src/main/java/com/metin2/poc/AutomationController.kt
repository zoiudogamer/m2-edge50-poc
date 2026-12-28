package com.metin2.poc

import android.graphics.RectF
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import kotlin.math.hypot
import kotlin.math.max

enum class AutoMode(val shortLabel: String) {
    OFF("OFF"),
    DRY_RUN("DRY"),
    LIVE_SINGLE_TAP("LIVE")
}

enum class CrosshairState {
    HIDDEN,
    PENDING_LOCK,   // Detectou, mas aguardando estabilidade ou cooldown
    LOCKED_DRY,     // Alvo validado em DRY_RUN (pronto p/ tocar, sem toque real)
    TAPPING_LIVE,   // Toque real disparado
    BLOCKED_NO_A11Y // Modo LIVE ativo, mas serviço de acessibilidade desligado
}

data class AutoDecision(
    val mode: AutoMode,
    val action: String, // "OFF" | "SKIP" | "TAP"
    val reason: String,
    val crosshairState: CrosshairState,
    val targetX: Float = -1f,
    val targetY: Float = -1f,
    val targetConf: Float = 0f,
    val tapCount: Int = 0,
    val lastTapSummary: String = "--",
    val a11yActive: Boolean = false
)

class AutomationController(
    private val callbackHandler: Handler? = null
) {
    companion object {
        private const val TAG = "M2POC"
        private val THRESHOLD_PRESETS = floatArrayOf(0.45f, 0.35f, 0.25f, 0.55f)
        private const val OVERLAY_PADDING_PX = 28f
        private const val STABILITY_RADIUS_PX = 140f
    }

    // DESLIGADO por padrão (requisito obrigatório de segurança)
    @Volatile
    var mode: AutoMode = AutoMode.OFF
        private set

    @Volatile
    var confThreshold: Float = THRESHOLD_PRESETS[0] // Padrão seguro inicial: 0.45f
        private set

    @Volatile
    var cooldownMs: Long = 2500L // Cooldown mínimo padrão compensando latência ~2000ms
        private set

    @Volatile
    var requiredStabilityHits: Int = 2 // Exige >= 2 leituras na mesma região (ou 1x p/ teste rápido)
        private set

    @Volatile
    var tapDurationMs: Long = 100L // 100ms (tap simples) ou 2150ms (long press ~2s na pedra)
        private set

    private var thresholdIdx = 0

    // Estado interno de estabilidade, cooldown e contagem
    private var lastCandidateX = -1f
    private var lastCandidateY = -1f
    private var stabilityStreak = 0

    @Volatile
    private var gestureInFlight = false

    @Volatile
    private var lastTapTimestampMs = 0L

    @Volatile
    var tapCount: Int = 0
        private set

    @Volatile
    var lastTapSummary: String = "--"
        private set

    @Synchronized
    fun cycleMode(): AutoMode {
        val next = when (mode) {
            AutoMode.OFF -> AutoMode.DRY_RUN
            AutoMode.DRY_RUN -> AutoMode.LIVE_SINGLE_TAP
            AutoMode.LIVE_SINGLE_TAP -> AutoMode.OFF
        }
        setModeInternal(next, "USER_TOGGLE")
        return next
    }

    @Synchronized
    fun forceOff(reason: String) {
        if (mode != AutoMode.OFF) {
            setModeInternal(AutoMode.OFF, reason)
        }
    }

    private fun setModeInternal(newMode: AutoMode, reason: String) {
        mode = newMode
        resetStability()
        Log.i(
            TAG,
            "[AUTO] mode=${newMode.name} action=MODE_CHANGE reason=$reason " +
                "conf=${"%.2f".format(confThreshold)} x=-1 y=-1 a11y=${PocAccessibilityService.isActive()}"
        )
    }

    @Synchronized
    fun cycleConfThreshold(): Float {
        thresholdIdx = (thresholdIdx + 1) % THRESHOLD_PRESETS.size
        confThreshold = THRESHOLD_PRESETS[thresholdIdx]
        resetStability()
        Log.i(TAG, "[AUTO] mode=${mode.name} action=CONFIG reason=CONF_THR_${"%.2f".format(confThreshold)} conf=${"%.2f".format(confThreshold)} x=-1 y=-1")
        return confThreshold
    }

    @Synchronized
    fun toggleStabilityRequirement(): Int {
        requiredStabilityHits = if (requiredStabilityHits >= 2) 1 else 2
        resetStability()
        Log.i(TAG, "[AUTO] mode=${mode.name} action=CONFIG reason=STABILITY_${requiredStabilityHits}X conf=${"%.2f".format(confThreshold)} x=-1 y=-1")
        return requiredStabilityHits
    }

    @Synchronized
    fun toggleTapDuration(): Long {
        tapDurationMs = if (tapDurationMs < 1000L) 2150L else 100L
        Log.i(TAG, "[AUTO] mode=${mode.name} action=CONFIG reason=TAP_DUR_${tapDurationMs}MS conf=${"%.2f".format(confThreshold)} x=-1 y=-1")
        return tapDurationMs
    }

    private fun resetStability() {
        lastCandidateX = -1f
        lastCandidateY = -1f
        stabilityStreak = 0
    }

    @Synchronized
    fun evaluate(
        res: PocResult,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        val currentMode = mode
        val a11y = PocAccessibilityService.instance
        val a11yActive = a11y != null

        if (currentMode == AutoMode.OFF) {
            return AutoDecision(
                mode = AutoMode.OFF,
                action = "OFF",
                reason = "DISABLED",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // 1) Validação de integridade do frame
        if (res.isBlackFrame || res.errorMsg != null) {
            resetStability()
            val reason = if (res.isBlackFrame) "BLACK_FRAME" else "MODEL_ERROR"
            logDecision(currentMode, "SKIP", reason, 0f, -1f, -1f)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = reason,
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // 2) Candidato acima do limiar confThreshold
        val thr = confThreshold
        val cand = res.stones.firstOrNull { it.conf >= thr }
        if (cand == null) {
            resetStability()
            val reason = "NO_TARGET_GE_${"%.2f".format(thr)}"
            logDecision(currentMode, "SKIP", reason, res.maxRawConf, -1f, -1f)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = reason,
                crosshairState = CrosshairState.HIDDEN,
                targetConf = res.maxRawConf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        val x = cand.screenCenterX
        val y = cand.screenCenterY
        val conf = cand.conf

        // 3) Zona de exclusão do próprio overlay (+ margem de segurança)
        if (!overlayBoundsOnScreen.isEmpty) {
            val safeOverlay = RectF(
                overlayBoundsOnScreen.left - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.top - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.right + OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.bottom + OVERLAY_PADDING_PX
            )
            if (safeOverlay.contains(x, y)) {
                resetStability()
                logDecision(currentMode, "SKIP", "OVERLAY_ZONE", conf, x, y)
                return AutoDecision(
                    mode = currentMode,
                    action = "SKIP",
                    reason = "OVERLAY_ZONE",
                    crosshairState = CrosshairState.HIDDEN,
                    targetX = x,
                    targetY = y,
                    targetConf = conf,
                    tapCount = tapCount,
                    lastTapSummary = lastTapSummary,
                    a11yActive = a11yActive
                )
            }
        }

        // 4) Margem de exclusão das bordas da tela (barra de status, gestos do sistema e cantos do HUD)
        val marginX = max(90f, screenW * 0.045f)
        val marginTop = max(72f, screenH * 0.065f)
        val marginBottom = max(80f, screenH * 0.075f)
        if (x < marginX || x > (screenW - marginX) || y < marginTop || y > (screenH - marginBottom)) {
            resetStability()
            logDecision(currentMode, "SKIP", "EDGE_MARGIN", conf, x, y)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "EDGE_MARGIN",
                crosshairState = CrosshairState.PENDING_LOCK,
                targetX = x,
                targetY = y,
                targetConf = conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // 5) Trava de estabilidade espacial (>= N leituras próximas)
        if (lastCandidateX >= 0f && hypot(x - lastCandidateX, y - lastCandidateY) <= STABILITY_RADIUS_PX) {
            stabilityStreak += 1
        } else {
            stabilityStreak = 1
        }
        lastCandidateX = x
        lastCandidateY = y

        val reqHits = requiredStabilityHits
        if (stabilityStreak < reqHits) {
            val reason = "UNSTABLE_${stabilityStreak}_OF_$reqHits"
            logDecision(currentMode, "SKIP", reason, conf, x, y)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = reason,
                crosshairState = CrosshairState.PENDING_LOCK,
                targetX = x,
                targetY = y,
                targetConf = conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // 6) Modo DRY_RUN: mostra mira travada e registra decisão sem tocar
        if (currentMode == AutoMode.DRY_RUN) {
            lastTapSummary = "DRY(${x.toInt()},${y.toInt()})"
            logDecision(currentMode, "SKIP", "DRY_RUN_LOCKED", conf, x, y)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DRY_RUN_LOCKED",
                crosshairState = CrosshairState.LOCKED_DRY,
                targetX = x,
                targetY = y,
                targetConf = conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // 7) Modo LIVE_SINGLE_TAP: exige serviço de Acessibilidade ativo (nunca falha silenciosamente)
        if (a11y == null) {
            logDecision(currentMode, "SKIP", "ACCESSIBILITY_INACTIVE", conf, x, y)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "ACCESSIBILITY_INACTIVE",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = x,
                targetY = y,
                targetConf = conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = false
            )
        }

        if (gestureInFlight) {
            logDecision(currentMode, "SKIP", "GESTURE_IN_FLIGHT", conf, x, y)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "GESTURE_IN_FLIGHT",
                crosshairState = CrosshairState.TAPPING_LIVE,
                targetX = x,
                targetY = y,
                targetConf = conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val now = SystemClock.elapsedRealtime()
        val elapsedSinceTap = now - lastTapTimestampMs
        if (lastTapTimestampMs > 0L && elapsedSinceTap < cooldownMs) {
            val remMs = cooldownMs - elapsedSinceTap
            val reason = "COOLDOWN_${remMs}MS"
            logDecision(currentMode, "SKIP", reason, conf, x, y)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = reason,
                crosshairState = CrosshairState.PENDING_LOCK,
                targetX = x,
                targetY = y,
                targetConf = conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        // 8) Todas as travas aprovadas -> dispara 1 único toque
        val dur = tapDurationMs
        gestureInFlight = true
        lastTapTimestampMs = now
        resetStability() // Exige nova confirmação visual após o cooldown

        val dispatched = a11y.dispatchTapGesture(
            x = x,
            y = y,
            durationMs = dur,
            callbackHandler = callbackHandler
        ) { completed ->
            gestureInFlight = false
            lastTapTimestampMs = SystemClock.elapsedRealtime()
            Log.i(
                TAG,
                "[AUTO] mode=${mode.name} action=${if (completed) "TAP_DONE" else "TAP_CANCELLED"} " +
                    "reason=CALLBACK_${dur}MS conf=${"%.3f".format(conf)} x=${x.toInt()} y=${y.toInt()}"
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            logDecision(currentMode, "SKIP", "DISPATCH_REJECTED", conf, x, y)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = x,
                targetY = y,
                targetConf = conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        tapCount += 1
        lastTapSummary = "#$tapCount(${x.toInt()},${y.toInt()})"
        val tapReason = "OK_${dur}MS_TAP#$tapCount"
        logDecision(currentMode, "TAP", tapReason, conf, x, y)

        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = tapReason,
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = x,
            targetY = y,
            targetConf = conf,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    private fun logDecision(mode: AutoMode, action: String, reason: String, conf: Float, x: Float, y: Float) {
        Log.i(
            TAG,
            "[AUTO] mode=${mode.name} action=$action reason=$reason " +
                "conf=${"%.3f".format(conf)} x=${x.toInt()} y=${y.toInt()}"
        )
    }
}
