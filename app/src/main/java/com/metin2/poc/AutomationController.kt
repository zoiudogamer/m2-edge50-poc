package com.metin2.poc

import android.graphics.RectF
import android.media.Image
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import kotlin.math.max

enum class AutoMode(val shortLabel: String) {
    OFF("OFF"),
    DRY_RUN("DRY"),
    LIVE_SINGLE_TAP("LIVE")
}

enum class CrosshairState {
    HIDDEN,
    PENDING_LOCK,   // Aguardando seta verde ou transição do ciclo
    LOCKED_DRY,     // Ponto validado em DRY_RUN (pronto p/ tocar, sem toque real)
    TAPPING_LIVE,   // Toque real disparado
    BLOCKED_NO_A11Y // Modo LIVE ativo, mas serviço de acessibilidade desligado
}

enum class TargetAttackState {
    CLICK_TARGET_BTN,
    WAIT_ARROW_APPEAR,
    CLICK_ATTACK_ARROW,
    WAIT_ARROW_GONE
}

data class GreenArrowRoiResult(
    val greenArrowVisible: Boolean,
    val greenPx: Int,
    val totalRoiPx: Int,
    val greenRatio: Float,
    val minRequiredPx: Int,
    val isBlackFrame: Boolean,
    val checkMs: Long = 0L
)

data class AutoDecision(
    val mode: AutoMode,
    val action: String, // "OFF" | "SKIP" | "TAP" | "CAMERA_SWIPE_L" | "CAMERA_SWIPE_R"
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

        // 1) Pontos fixos de toque em fração da tela em paisagem
        const val TARGET_BTN_X_FRAC = 0.23f
        const val TARGET_BTN_Y_FRAC = 0.76f
        const val ATTACK_ARROW_X_FRAC = 0.33f
        const val ATTACK_ARROW_Y_FRAC = 0.19f

        // 2) ROI leve ao redor da seta verde de ataque (sem inferência YOLO11)
        const val ARROW_ROI_LEFT_FRAC = 0.30f
        const val ARROW_ROI_RIGHT_FRAC = 0.37f
        const val ARROW_ROI_TOP_FRAC = 0.14f
        const val ARROW_ROI_BOTTOM_FRAC = 0.24f

        const val GREEN_MIN_G = 110
        const val GREEN_DOMINANCE_DELTA = 35
        private const val GREEN_MIN_RATIO = 0.008f // >= 0.8% dos pixels da ROI
        private const val GREEN_MIN_PIXELS = 12    // Piso absoluto contra ruído isolado

        // 3) Tempos e contadores da máquina de estados por botões
        private const val SHORT_TAP_DURATION_MS = 80L
        private const val WAIT_ARROW_APPEAR_TIMEOUT_MS = 1500L
        private const val ARROW_GONE_DEBOUNCE_READINGS = 2
        private const val ARROW_FAILS_BEFORE_SWIPE = 3

        // Parâmetros do giro automático de câmera após falhas seguidas sem seta verde
        private const val OVERLAY_PADDING_PX = 28f
        private const val CAMERA_SWIPE_DURATION_MS = 250L
        private const val CAMERA_SWIPE_COOLDOWN_MS = 2000L
        private const val CAMERA_SETTLE_AFTER_SWIPE_MS = 600L
        private const val SWIPE_CLEARANCE_HALF_H_PX = 24f

        // Timeout defensivo caso o Android interrompa um callback de gesto
        private const val MAX_GESTURE_IN_FLIGHT_SAFETY_MS = 5_000L

        /**
         * Verifica apenas a pequena ROI da seta verde (x: 0.30..0.37, y: 0.14..0.24)
         * diretamente no buffer RGBA_8888 capturado pelo MediaProjection, sem rodar YOLO11.
         */
        fun inspectGreenArrowRoi(image: Image): GreenArrowRoiResult {
            val t0 = SystemClock.elapsedRealtime()
            val imgW = image.width
            val imgH = image.height
            if (imgW <= 0 || imgH <= 0 || image.planes.isEmpty()) {
                return GreenArrowRoiResult(
                    greenArrowVisible = false,
                    greenPx = 0,
                    totalRoiPx = 0,
                    greenRatio = 0f,
                    minRequiredPx = GREEN_MIN_PIXELS,
                    isBlackFrame = true,
                    checkMs = 0L
                )
            }

            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val bufLimit = buf.limit()

            // Amostragem esparsa rápida para identificar captura bloqueada/tela preta do Android 14/15
            val stepX = max(1, imgW / 32)
            val stepY = max(1, imgH / 18)
            var sampledPx = 0
            var nonBlackPx = 0
            var sy = 0
            while (sy < imgH) {
                val rowBase = sy * rowStride
                var sx = 0
                while (sx < imgW) {
                    val off = rowBase + sx * pixelStride
                    if (off >= 0 && off + 2 < bufLimit) {
                        val r = buf.get(off).toInt() and 0xFF
                        val g = buf.get(off + 1).toInt() and 0xFF
                        val b = buf.get(off + 2).toInt() and 0xFF
                        sampledPx++
                        if ((r or g or b) > 10) {
                            nonBlackPx++
                        }
                    }
                    sx += stepX
                }
                sy += stepY
            }
            val isBlackFrame = sampledPx > 0 && nonBlackPx <= 2

            val x0 = (ARROW_ROI_LEFT_FRAC * imgW).toInt().coerceIn(0, imgW - 1)
            val x1 = (ARROW_ROI_RIGHT_FRAC * imgW).toInt().coerceIn(x0 + 1, imgW)
            val y0 = (ARROW_ROI_TOP_FRAC * imgH).toInt().coerceIn(0, imgH - 1)
            val y1 = (ARROW_ROI_BOTTOM_FRAC * imgH).toInt().coerceIn(y0 + 1, imgH)

            var greenPx = 0
            var totalRoiPx = 0
            if (!isBlackFrame) {
                for (y in y0 until y1) {
                    val rowBase = y * rowStride
                    for (x in x0 until x1) {
                        val off = rowBase + x * pixelStride
                        if (off >= 0 && off + 2 < bufLimit) {
                            val r = buf.get(off).toInt() and 0xFF
                            val g = buf.get(off + 1).toInt() and 0xFF
                            val b = buf.get(off + 2).toInt() and 0xFF
                            totalRoiPx++
                            if (g > GREEN_MIN_G && g > r + GREEN_DOMINANCE_DELTA && g > b + GREEN_DOMINANCE_DELTA) {
                                greenPx++
                            }
                        }
                    }
                }
            } else {
                totalRoiPx = (x1 - x0) * (y1 - y0)
            }

            val minRequiredPx = max(GREEN_MIN_PIXELS, (totalRoiPx * GREEN_MIN_RATIO).toInt())
            val greenRatio = if (totalRoiPx > 0) greenPx.toFloat() / totalRoiPx.toFloat() else 0f
            val greenArrowVisible = !isBlackFrame && totalRoiPx > 0 && greenPx >= minRequiredPx
            val checkMs = SystemClock.elapsedRealtime() - t0

            return GreenArrowRoiResult(
                greenArrowVisible = greenArrowVisible,
                greenPx = greenPx,
                totalRoiPx = totalRoiPx,
                greenRatio = greenRatio,
                minRequiredPx = minRequiredPx,
                isBlackFrame = isBlackFrame,
                checkMs = checkMs
            )
        }
    }

    private data class SwipeSegment(
        val startX: Float,
        val endX: Float,
        val y: Float
    )

    // DESLIGADO por padrão (requisito obrigatório de segurança)
    @Volatile
    var mode: AutoMode = AutoMode.OFF
        private set

    // Mantidos para compatibilidade total com os botões existentes do HUD atual
    @Volatile
    var confThreshold: Float = THRESHOLD_PRESETS[0]
        private set

    @Volatile
    var requiredStabilityHits: Int = 2
        private set

    @Volatile
    var tapDurationMs: Long = 2150L
        private set

    private var thresholdIdx = 0

    // Estado interno da máquina de estados por ciclo de botões (Alvo -> Seta Verde)
    @Volatile
    private var targetState: TargetAttackState = TargetAttackState.CLICK_TARGET_BTN

    private var waitArrowDeadlineMs: Long = 0L
    private var arrowGoneStreak: Int = 0
    private var arrowAppearFailures: Int = 0
    private var nextCameraSwipeLeft: Boolean = true

    @Volatile
    private var gestureInFlight = false

    @Volatile
    private var gestureStartedAtMs = 0L

    @Volatile
    private var lastCameraSwipeTimestampMs = 0L

    @Volatile
    private var cameraSettleUntilMs = 0L

    @Volatile
    var tapCount: Int = 0
        private set

    @Volatile
    var lastTapSummary: String = "--"
        private set

    fun currentTargetStateName(): String = targetState.name

    /**
     * Indica ao loop de captura se o ciclo deve aguardar:
     *  - Enquanto houver gesto curto ou swipe em execução, ou
     *  - Durante a janela curta (~600ms) após CAMERA_SWIPE para a câmera assentar.
     */
    @Synchronized
    fun shouldSkipInferenceNow(): Boolean {
        if (mode != AutoMode.LIVE_SINGLE_TAP) return false
        val now = SystemClock.elapsedRealtime()
        if (gestureInFlight) {
            val started = gestureStartedAtMs
            if (started > 0L && (now - started) > MAX_GESTURE_IN_FLIGHT_SAFETY_MS) {
                Log.w(TAG, "[AUTO] Timeout defensivo atingido; liberando gestureInFlight.")
                gestureInFlight = false
                gestureStartedAtMs = 0L
            } else {
                return true
            }
        }
        return now < cameraSettleUntilMs
    }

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
        setModeInternal(AutoMode.OFF, reason)
    }

    private fun setModeInternal(newMode: AutoMode, reason: String) {
        val prevMode = mode
        mode = newMode
        if (prevMode == AutoMode.LIVE_SINGLE_TAP || newMode != AutoMode.LIVE_SINGLE_TAP) {
            resetTargetStateMachine()
        }
        cameraSettleUntilMs = 0L
        if (prevMode != newMode || reason == "VOLUME_DOWN_EMERGENCY") {
            Log.i(
                TAG,
                "[AUTO] mode=${newMode.name} action=MODE_CHANGE reason=$reason " +
                    "state=${targetState.name} a11y=${PocAccessibilityService.isActive()}"
            )
        }
    }

    private fun resetTargetStateMachine() {
        targetState = TargetAttackState.CLICK_TARGET_BTN
        waitArrowDeadlineMs = 0L
        arrowGoneStreak = 0
        arrowAppearFailures = 0
    }

    @Synchronized
    fun cycleConfThreshold(): Float {
        thresholdIdx = (thresholdIdx + 1) % THRESHOLD_PRESETS.size
        confThreshold = THRESHOLD_PRESETS[thresholdIdx]
        Log.i(TAG, "[AUTO] mode=${mode.name} action=CONFIG reason=CONF_THR_${"%.2f".format(confThreshold)}")
        return confThreshold
    }

    @Synchronized
    fun toggleStabilityRequirement(): Int {
        requiredStabilityHits = if (requiredStabilityHits >= 2) 1 else 2
        Log.i(TAG, "[AUTO] mode=${mode.name} action=CONFIG reason=STABILITY_${requiredStabilityHits}X")
        return requiredStabilityHits
    }

    @Synchronized
    fun toggleTapDuration(): Long {
        tapDurationMs = if (tapDurationMs < 1000L) 2150L else 100L
        Log.i(TAG, "[AUTO] mode=${mode.name} action=CONFIG reason=TAP_DUR_${tapDurationMs}MS")
        return tapDurationMs
    }

    @Synchronized
    fun evaluateTargetCycle(
        roi: GreenArrowRoiResult,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        val currentMode = mode
        val a11y = PocAccessibilityService.instance
        val a11yActive = a11y != null

        if (currentMode == AutoMode.OFF) {
            resetTargetStateMachine()
            cameraSettleUntilMs = 0L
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

        val targetBtnX = TARGET_BTN_X_FRAC * screenW
        val targetBtnY = TARGET_BTN_Y_FRAC * screenH
        val attackArrowX = ATTACK_ARROW_X_FRAC * screenW
        val attackArrowY = ATTACK_ARROW_Y_FRAC * screenH

        if (roi.isBlackFrame) {
            logTargetMode(targetState, roi, "action=SKIP reason=BLACK_FRAME")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "BLACK_FRAME",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // Modo DRY_RUN: não dispara toques; posiciona a mira no ponto ativo (Alvo ou Seta) para auditoria visual
        if (currentMode == AutoMode.DRY_RUN) {
            resetTargetStateMachine()
            val previewX = if (roi.greenArrowVisible) attackArrowX else targetBtnX
            val previewY = if (roi.greenArrowVisible) attackArrowY else targetBtnY
            val dryReason = if (roi.greenArrowVisible) "DRY_ARROW_VISIBLE" else "DRY_TARGET_BTN"
            lastTapSummary = "DRY(${previewX.toInt()},${previewY.toInt()})"
            logTargetMode(targetState, roi, "mode=DRY_RUN reason=$dryReason")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = dryReason,
                crosshairState = CrosshairState.LOCKED_DRY,
                targetX = previewX,
                targetY = previewY,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // Modo LIVE_SINGLE_TAP: exige Acessibilidade ativa
        if (a11y == null) {
            resetTargetStateMachine()
            cameraSettleUntilMs = 0L
            logTargetMode(targetState, roi, "action=SKIP reason=ACCESSIBILITY_INACTIVE")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "ACCESSIBILITY_INACTIVE",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = targetBtnX,
                targetY = targetBtnY,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = false
            )
        }

        val now = SystemClock.elapsedRealtime()
        if (gestureInFlight) {
            val started = gestureStartedAtMs
            if (started > 0L && (now - started) > MAX_GESTURE_IN_FLIGHT_SAFETY_MS) {
                Log.w(TAG, "[AUTO] Timeout defensivo em evaluateTargetCycle; liberando gestureInFlight.")
                gestureInFlight = false
                gestureStartedAtMs = 0L
            } else {
                logTargetMode(targetState, roi, "action=SKIP reason=GESTURE_IN_FLIGHT")
                return AutoDecision(
                    mode = currentMode,
                    action = "SKIP",
                    reason = "GESTURE_IN_FLIGHT",
                    crosshairState = CrosshairState.HIDDEN,
                    targetConf = roi.greenRatio,
                    tapCount = tapCount,
                    lastTapSummary = lastTapSummary,
                    a11yActive = true
                )
            }
        }

        if (now < cameraSettleUntilMs) {
            val remSettle = (cameraSettleUntilMs - now).coerceAtLeast(0L)
            logTargetMode(targetState, roi, "action=SKIP reason=CAMERA_SETTLE_${remSettle}MS")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "CAMERA_SETTLE_${remSettle}MS",
                crosshairState = CrosshairState.HIDDEN,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        // Pontos foram calibrados em paisagem; pausa toques caso o aparelho saia p/ tela em retrato
        if (screenW < screenH) {
            logTargetMode(targetState, roi, "action=SKIP reason=WAIT_LANDSCAPE")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "WAIT_LANDSCAPE",
                crosshairState = CrosshairState.HIDDEN,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        return when (targetState) {
            TargetAttackState.CLICK_TARGET_BTN -> {
                executeClickTargetBtn(
                    currentMode = currentMode,
                    a11y = a11y,
                    roi = roi,
                    targetBtnX = targetBtnX,
                    targetBtnY = targetBtnY,
                    overlayBoundsOnScreen = overlayBoundsOnScreen
                )
            }

            TargetAttackState.WAIT_ARROW_APPEAR -> {
                if (roi.greenArrowVisible) {
                    arrowAppearFailures = 0
                    logTargetMode(
                        state = TargetAttackState.WAIT_ARROW_APPEAR,
                        roi = roi,
                        extra = "transition=CLICK_ATTACK_ARROW"
                    )
                    targetState = TargetAttackState.CLICK_ATTACK_ARROW
                    executeClickAttackArrow(
                        currentMode = currentMode,
                        a11y = a11y,
                        roi = roi,
                        attackArrowX = attackArrowX,
                        attackArrowY = attackArrowY,
                        overlayBoundsOnScreen = overlayBoundsOnScreen
                    )
                } else if (now < waitArrowDeadlineMs) {
                    val remMs = (waitArrowDeadlineMs - now).coerceAtLeast(0L)
                    logTargetMode(
                        state = TargetAttackState.WAIT_ARROW_APPEAR,
                        roi = roi,
                        extra = "waitRemMs=$remMs"
                    )
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "WAIT_ARROW_${remMs}MS",
                        crosshairState = CrosshairState.HIDDEN,
                        targetX = attackArrowX,
                        targetY = attackArrowY,
                        targetConf = roi.greenRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    arrowAppearFailures += 1
                    val failCount = arrowAppearFailures
                    targetState = TargetAttackState.CLICK_TARGET_BTN
                    logTargetMode(
                        state = TargetAttackState.WAIT_ARROW_APPEAR,
                        roi = roi,
                        extra = "event=TIMEOUT fail=$failCount/$ARROW_FAILS_BEFORE_SWIPE next=CLICK_TARGET_BTN"
                    )

                    if (failCount >= ARROW_FAILS_BEFORE_SWIPE) {
                        arrowAppearFailures = 0
                        val safeOverlay = buildSafeOverlayRect(overlayBoundsOnScreen)
                        tryDispatchCameraSwipe(
                            currentMode = currentMode,
                            a11y = a11y,
                            screenW = screenW,
                            screenH = screenH,
                            safeOverlay = safeOverlay,
                            triggerReason = "ARROW_TIMEOUT_${failCount}X",
                            streakCount = failCount,
                            targetConf = roi.greenRatio
                        )?.let { return it }
                    }

                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "ARROW_TIMEOUT_${failCount}_OF_$ARROW_FAILS_BEFORE_SWIPE",
                        crosshairState = CrosshairState.HIDDEN,
                        targetX = targetBtnX,
                        targetY = targetBtnY,
                        targetConf = roi.greenRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
            }

            TargetAttackState.CLICK_ATTACK_ARROW -> {
                executeClickAttackArrow(
                    currentMode = currentMode,
                    a11y = a11y,
                    roi = roi,
                    attackArrowX = attackArrowX,
                    attackArrowY = attackArrowY,
                    overlayBoundsOnScreen = overlayBoundsOnScreen
                )
            }

            TargetAttackState.WAIT_ARROW_GONE -> {
                if (roi.greenArrowVisible) {
                    arrowGoneStreak = 0
                    logTargetMode(
                        state = TargetAttackState.WAIT_ARROW_GONE,
                        roi = roi,
                        extra = "monitoring=ATTACKING"
                    )
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "WAIT_ARROW_GONE",
                        crosshairState = CrosshairState.HIDDEN,
                        targetX = attackArrowX,
                        targetY = attackArrowY,
                        targetConf = roi.greenRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    arrowGoneStreak += 1
                    val streak = arrowGoneStreak
                    if (streak < ARROW_GONE_DEBOUNCE_READINGS) {
                        logTargetMode(
                            state = TargetAttackState.WAIT_ARROW_GONE,
                            roi = roi,
                            extra = "goneStreak=$streak/$ARROW_GONE_DEBOUNCE_READINGS"
                        )
                        AutoDecision(
                            mode = currentMode,
                            action = "SKIP",
                            reason = "WAIT_ARROW_GONE_${streak}_OF_$ARROW_GONE_DEBOUNCE_READINGS",
                            crosshairState = CrosshairState.HIDDEN,
                            targetX = attackArrowX,
                            targetY = attackArrowY,
                            targetConf = roi.greenRatio,
                            tapCount = tapCount,
                            lastTapSummary = lastTapSummary,
                            a11yActive = true
                        )
                    } else {
                        logTargetMode(
                            state = TargetAttackState.WAIT_ARROW_GONE,
                            roi = roi,
                            extra = "goneStreak=$streak/$ARROW_GONE_DEBOUNCE_READINGS transition=CLICK_TARGET_BTN"
                        )
                        arrowGoneStreak = 0
                        arrowAppearFailures = 0
                        targetState = TargetAttackState.CLICK_TARGET_BTN
                        executeClickTargetBtn(
                            currentMode = currentMode,
                            a11y = a11y,
                            roi = roi,
                            targetBtnX = targetBtnX,
                            targetBtnY = targetBtnY,
                            overlayBoundsOnScreen = overlayBoundsOnScreen
                        )
                    }
                }
            }
        }
    }

    private fun executeClickTargetBtn(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        targetBtnX: Float,
        targetBtnY: Float,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        if (!overlayBoundsOnScreen.isEmpty && overlayBoundsOnScreen.contains(targetBtnX, targetBtnY)) {
            logTargetMode(
                state = TargetAttackState.CLICK_TARGET_BTN,
                roi = roi,
                extra = "action=SKIP reason=HUD_OVER_TARGET_BTN"
            )
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "HUD_OVER_TARGET_BTN",
                crosshairState = CrosshairState.HIDDEN,
                targetX = targetBtnX,
                targetY = targetBtnY,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val now = SystemClock.elapsedRealtime()
        gestureStartedAtMs = now
        gestureInFlight = true

        val dispatched = a11y.dispatchTapGesture(
            x = targetBtnX,
            y = targetBtnY,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onShortTapFinished(
                completed = completed,
                label = "CLICK_TARGET_BTN",
                x = targetBtnX,
                y = targetBtnY,
                refreshWaitDeadline = true
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            logTargetMode(
                state = TargetAttackState.CLICK_TARGET_BTN,
                roi = roi,
                extra = "action=SKIP reason=DISPATCH_REJECTED"
            )
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = targetBtnX,
                targetY = targetBtnY,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        targetState = TargetAttackState.WAIT_ARROW_APPEAR
        waitArrowDeadlineMs = now + SHORT_TAP_DURATION_MS + WAIT_ARROW_APPEAR_TIMEOUT_MS
        tapCount += 1
        lastTapSummary = "#$tapCount ALVO(${targetBtnX.toInt()},${targetBtnY.toInt()})"

        logTargetMode(
            state = TargetAttackState.CLICK_TARGET_BTN,
            roi = roi,
            extra = "action=TAP x=${targetBtnX.toInt()} y=${targetBtnY.toInt()} dur=${SHORT_TAP_DURATION_MS}ms next=WAIT_ARROW_APPEAR"
        )

        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = "CLICK_TARGET_BTN",
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = targetBtnX,
            targetY = targetBtnY,
            targetConf = roi.greenRatio,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    private fun executeClickAttackArrow(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        attackArrowX: Float,
        attackArrowY: Float,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        if (!overlayBoundsOnScreen.isEmpty && overlayBoundsOnScreen.contains(attackArrowX, attackArrowY)) {
            logTargetMode(
                state = TargetAttackState.CLICK_ATTACK_ARROW,
                roi = roi,
                extra = "action=SKIP reason=HUD_OVER_ATTACK_ARROW"
            )
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "HUD_OVER_ATTACK_ARROW",
                crosshairState = CrosshairState.HIDDEN,
                targetX = attackArrowX,
                targetY = attackArrowY,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val now = SystemClock.elapsedRealtime()
        gestureStartedAtMs = now
        gestureInFlight = true

        val dispatched = a11y.dispatchTapGesture(
            x = attackArrowX,
            y = attackArrowY,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onShortTapFinished(
                completed = completed,
                label = "CLICK_ATTACK_ARROW",
                x = attackArrowX,
                y = attackArrowY,
                refreshWaitDeadline = false
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            logTargetMode(
                state = TargetAttackState.CLICK_ATTACK_ARROW,
                roi = roi,
                extra = "action=SKIP reason=DISPATCH_REJECTED"
            )
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = attackArrowX,
                targetY = attackArrowY,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        arrowGoneStreak = 0
        targetState = TargetAttackState.WAIT_ARROW_GONE
        tapCount += 1
        lastTapSummary = "#$tapCount SETA(${attackArrowX.toInt()},${attackArrowY.toInt()})"

        logTargetMode(
            state = TargetAttackState.CLICK_ATTACK_ARROW,
            roi = roi,
            extra = "action=TAP x=${attackArrowX.toInt()} y=${attackArrowY.toInt()} dur=${SHORT_TAP_DURATION_MS}ms next=WAIT_ARROW_GONE"
        )

        // Mantém mira oculta sobre a ROI da seta verde para não interferir na leitura de WAIT_ARROW_GONE
        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = "CLICK_ATTACK_ARROW",
            crosshairState = CrosshairState.HIDDEN,
            targetX = attackArrowX,
            targetY = attackArrowY,
            targetConf = roi.greenRatio,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    @Synchronized
    private fun onShortTapFinished(
        completed: Boolean,
        label: String,
        x: Float,
        y: Float,
        refreshWaitDeadline: Boolean
    ) {
        val finishedAt = SystemClock.elapsedRealtime()
        gestureInFlight = false
        gestureStartedAtMs = 0L
        if (refreshWaitDeadline &&
            mode == AutoMode.LIVE_SINGLE_TAP &&
            targetState == TargetAttackState.WAIT_ARROW_APPEAR
        ) {
            waitArrowDeadlineMs = finishedAt + WAIT_ARROW_APPEAR_TIMEOUT_MS
        }
        Log.i(
            TAG,
            "[AUTO] mode=${mode.name} action=${if (completed) "TAP_DONE" else "TAP_CANCELLED"} " +
                "reason=${label}_${SHORT_TAP_DURATION_MS}MS x=${x.toInt()} y=${y.toInt()}"
        )
    }

    private fun buildSafeOverlayRect(overlayBoundsOnScreen: RectF): RectF? {
        return if (!overlayBoundsOnScreen.isEmpty) {
            RectF(
                overlayBoundsOnScreen.left - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.top - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.right + OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.bottom + OVERLAY_PADDING_PX
            )
        } else {
            null
        }
    }

    private fun tryDispatchCameraSwipe(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        screenW: Int,
        screenH: Int,
        safeOverlay: RectF?,
        triggerReason: String,
        streakCount: Int,
        targetConf: Float
    ): AutoDecision? {
        if (currentMode != AutoMode.LIVE_SINGLE_TAP || gestureInFlight) {
            return null
        }

        val now = SystemClock.elapsedRealtime()
        if (lastCameraSwipeTimestampMs > 0L && (now - lastCameraSwipeTimestampMs) < CAMERA_SWIPE_COOLDOWN_MS) {
            return null
        }

        val swipeLeft = nextCameraSwipeLeft
        val segment = computeSafeCameraSwipeSegment(
            screenW = screenW,
            screenH = screenH,
            safeOverlay = safeOverlay,
            swipeLeft = swipeLeft
        ) ?: return null

        val swipeAction = if (swipeLeft) "CAMERA_SWIPE_L" else "CAMERA_SWIPE_R"
        gestureStartedAtMs = now
        gestureInFlight = true
        lastCameraSwipeTimestampMs = now
        cameraSettleUntilMs = now + CAMERA_SWIPE_DURATION_MS + CAMERA_SETTLE_AFTER_SWIPE_MS

        val dispatched = a11y.dispatchSwipeGesture(
            startX = segment.startX,
            startY = segment.y,
            endX = segment.endX,
            endY = segment.y,
            durationMs = CAMERA_SWIPE_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onCameraSwipeFinished(
                completed = completed,
                swipeAction = swipeAction,
                triggerReason = triggerReason
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            cameraSettleUntilMs = 0L
            return null
        }

        nextCameraSwipeLeft = !swipeLeft

        Log.i(
            TAG,
            "[AUTO] $swipeAction reason=$triggerReason mode=${currentMode.name} " +
                "from=(${segment.startX.toInt()},${segment.y.toInt()}) " +
                "to=(${segment.endX.toInt()},${segment.y.toInt()}) " +
                "dur=${CAMERA_SWIPE_DURATION_MS}ms streak=$streakCount"
        )

        return AutoDecision(
            mode = currentMode,
            action = swipeAction,
            reason = triggerReason,
            crosshairState = CrosshairState.HIDDEN,
            targetConf = targetConf,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    @Synchronized
    private fun onCameraSwipeFinished(
        completed: Boolean,
        swipeAction: String,
        triggerReason: String
    ) {
        val finishedAt = SystemClock.elapsedRealtime()
        gestureInFlight = false
        gestureStartedAtMs = 0L
        lastCameraSwipeTimestampMs = finishedAt
        cameraSettleUntilMs = if (completed && mode == AutoMode.LIVE_SINGLE_TAP) {
            finishedAt + CAMERA_SETTLE_AFTER_SWIPE_MS
        } else {
            0L
        }
        Log.i(
            TAG,
            "[AUTO] ${swipeAction}_${if (completed) "DONE" else "CANCELLED"} " +
                "reason=$triggerReason dur=${CAMERA_SWIPE_DURATION_MS}ms settle=${CAMERA_SETTLE_AFTER_SWIPE_MS}ms"
        )
    }

    /**
     * Calcula um segmento horizontal curto na área central livre da tela, evitando:
     *  - Analógico esquerdo (< 35% da largura)
     *  - Coluna direita de skills/quests/minimapa (> 63% da largura)
     *  - Barra superior de buffs/menus (< 31% da altura)
     *  - Chat inferior e barra rápida (> 60% da altura)
     *  - Bolinha M2 / painel HUD do overlay (safeOverlay)
     */
    private fun computeSafeCameraSwipeSegment(
        screenW: Int,
        screenH: Int,
        safeOverlay: RectF?,
        swipeLeft: Boolean
    ): SwipeSegment? {
        if (screenW < 320 || screenH < 320) return null

        val corridorLeft = screenW * 0.35f
        val corridorRight = screenW * 0.63f
        val corridorWidth = corridorRight - corridorLeft
        if (corridorWidth < 120f) return null

        val halfSpan = (screenW * 0.085f).coerceIn(70f, corridorWidth * 0.46f)
        val minCenterX = corridorLeft + halfSpan
        val maxCenterX = corridorRight - halfSpan
        val midCenterX = (minCenterX + maxCenterX) * 0.5f

        val candidateCentersX = floatArrayOf(midCenterX, maxCenterX, minCenterX)
        val candidateFractionsY = floatArrayOf(0.44f, 0.52f, 0.36f, 0.58f, 0.32f)

        for (cx in candidateCentersX) {
            val leftX = cx - halfSpan
            val rightX = cx + halfSpan
            for (fy in candidateFractionsY) {
                val y = screenH * fy
                if (safeOverlay != null) {
                    val pathBounds = RectF(
                        leftX,
                        y - SWIPE_CLEARANCE_HALF_H_PX,
                        rightX,
                        y + SWIPE_CLEARANCE_HALF_H_PX
                    )
                    if (RectF.intersects(safeOverlay, pathBounds)) {
                        continue
                    }
                }
                val startX = if (swipeLeft) rightX else leftX
                val endX = if (swipeLeft) leftX else rightX
                return SwipeSegment(startX = startX, endX = endX, y = y)
            }
        }
        return null
    }

    private fun logTargetMode(state: TargetAttackState, roi: GreenArrowRoiResult, extra: String = "") {
        val suffix = if (extra.isNotEmpty()) " $extra" else ""
        Log.i(
            TAG,
            "[AUTO] TARGET_MODE state=${state.name} arrowVisible=${roi.greenArrowVisible} greenPx=${roi.greenPx}$suffix"
        )
    }
}
