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
        const val MIN_DETECTION_FLOOR = 0.05f
        private val THRESHOLD_PRESETS = floatArrayOf(0.45f, 0.35f, 0.25f, 0.10f, 0.05f)
        private const val OVERLAY_PADDING_PX = 28f
        private const val STABILITY_RADIUS_PX = 140f
        private const val TOP_CONF_BAND_DELTA = 0.08f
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
    var tapDurationMs: Long = 2150L // Padrão: Hold:2150ms (long press ~2s na pedra); alternável p/ 100ms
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

        // 2) Candidatos acima do limiar confThreshold (respeitando piso mínimo 0.05f)
        val thr = confThreshold.coerceAtLeast(MIN_DETECTION_FLOOR)
        val aboveThr = res.stones.filter { it.conf >= thr }
        if (aboveThr.isEmpty()) {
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

        // 3 & 4) Filtra candidatos contra OVERLAY_ZONE e EDGE_MARGIN (não descarta o frame se outro candidato for válido)
        val safeOverlay = if (!overlayBoundsOnScreen.isEmpty) {
            RectF(
                overlayBoundsOnScreen.left - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.top - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.right + OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.bottom + OVERLAY_PADDING_PX
            )
        } else null

        val marginX = max(90f, screenW * 0.045f)
        val marginTop = max(72f, screenH * 0.065f)
        val marginBottom = max(80f, screenH * 0.075f)

        val playableCandidates = ArrayList<StoneBox>(aboveThr.size)
        var firstRejected: StoneBox? = null
        var firstRejectReason: String? = null

        for (item in aboveThr) {
            val ix = item.screenCenterX
            val iy = item.screenCenterY
            if (safeOverlay != null && safeOverlay.contains(ix, iy)) {
                if (firstRejected == null) {
                    firstRejected = item
                    firstRejectReason = "OVERLAY_ZONE"
                }
                continue
            }
            if (ix < marginX || ix > (screenW - marginX) || iy < marginTop || iy > (screenH - marginBottom)) {
                if (firstRejected == null) {
                    firstRejected = item
                    firstRejectReason = "EDGE_MARGIN"
                }
                continue
            }
            playableCandidates.add(item)
        }

        if (playableCandidates.isEmpty()) {
            resetStability()
            val rej = firstRejected!!
            val rejReason = firstRejectReason ?: "EDGE_MARGIN"
            val chState = if (rejReason == "OVERLAY_ZONE") CrosshairState.HIDDEN else CrosshairState.PENDING_LOCK
            logDecision(currentMode, "SKIP", rejReason, rej.conf, rej.screenCenterX, rej.screenCenterY)
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = rejReason,
                crosshairState = chState,
                targetX = rej.screenCenterX,
                targetY = rej.screenCenterY,
                targetConf = rej.conf,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // Em thresholds muito baixos (0.10/0.05), prioriza a faixa de maior confiança e desempata pelo mais próximo do centro
        val maxPlayableConf = playableCandidates.maxOf { it.conf }
        val cand = playableCandidates.first { it.conf >= maxPlayableConf - TOP_CONF_BAND_DELTA }

        val x = cand.screenCenterX
        val y = cand.screenCenterY
        val conf = cand.conf

        // 5) Trava de estabilidade espacial (quando Stab:1x, reqHits == 1 -> primeiro candidato válido já passa direto)
        if (lastCandidateX >= 0f && hypot(x - lastCandidateX, y - lastCandidateY) <= STABILITY_RADIUS_PX) {
            stabilityStreak += 1
        } else {
            stabilityStreak = 1
        }
        lastCandidateX = x
        lastCandidateY = y

        val reqHits = requiredStabilityHits
        if (reqHits > 1 && stabilityStreak < reqHits) {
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
