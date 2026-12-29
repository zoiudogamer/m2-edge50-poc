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
        private const val OVERLAY_PADDING_PX = 28f
        private const val STABILITY_RADIUS_PX = 140f
        private const val TOP_CONF_BAND_DELTA = 0.08f

        // Parâmetros do giro automático de câmera (somente em LIVE + A11Y + sem gesto em voo)
        private const val NO_TARGET_SWIPE_CYCLES = 3
        private const val STUCK_RECOVERY_CYCLES = 4
        private const val STUCK_RADIUS_PX = 140f
        private const val CAMERA_SWIPE_DURATION_MS = 250L
        private const val CAMERA_SWIPE_ESCALATED_DURATION_MS = 350L
        private const val CAMERA_SWIPE_COOLDOWN_MS = 5000L
        private const val CAMERA_SETTLE_AFTER_SWIPE_MS = 600L
        private const val SWIPE_CLEARANCE_HALF_H_PX = 24f

        // Quarentena temporária (blacklist com TTL) para regiões travadas
        private const val QUARANTINE_RADIUS_PX = 140f
        private const val QUARANTINE_TTL_MS = 30_000L
        private const val QUARANTINE_MERGE_DIST_PX = 48f
        private const val MAX_QUARANTINE_ZONES = 16

        // Timeout defensivo caso o Android interrompa um callback de gesto
        private const val MAX_GESTURE_IN_FLIGHT_SAFETY_MS = 12_000L
    }

    private data class SwipeSegment(
        val startX: Float,
        val endX: Float,
        val y: Float
    )

    private data class QuarantineZone(
        val x: Float,
        val y: Float,
        val radiusPx: Float = QUARANTINE_RADIUS_PX,
        val expiresAtMs: Long
    )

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

    // Estado interno do giro automático de câmera (NO_TARGET e STUCK_RECOVERY) e quarentena
    private var noTargetStreak = 0
    private var stuckAnchorX = -1f
    private var stuckAnchorY = -1f
    private var stuckTargetAttempts = 0
    private var consecutiveStuckRecoveries = 0
    private var nextCameraSwipeLeft = true
    private val quarantineZones = ArrayDeque<QuarantineZone>()

    @Volatile
    private var gestureInFlight = false

    @Volatile
    private var gestureStartedAtMs = 0L

    @Volatile
    private var lastTapTimestampMs = 0L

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

    /**
     * Indica ao loop de visão se a inferência pesada deve ser pulada no momento:
     *  - Enquanto houver gesto em execução (tap longo ou swipe de câmera), ou
     *  - Durante a janela curta (~600ms) após CAMERA_SWIPE para a câmera assentar.
     */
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
        if (mode != AutoMode.OFF) {
            setModeInternal(AutoMode.OFF, reason)
        }
    }

    private fun setModeInternal(newMode: AutoMode, reason: String) {
        mode = newMode
        resetStability()
        resetCameraTracking()
        consecutiveStuckRecoveries = 0
        cameraSettleUntilMs = 0L
        if (newMode == AutoMode.OFF) {
            quarantineZones.clear()
        }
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

    private fun resetStuckTracking() {
        stuckAnchorX = -1f
        stuckAnchorY = -1f
        stuckTargetAttempts = 0
    }

    private fun resetCameraTracking() {
        noTargetStreak = 0
        resetStuckTracking()
    }

    private fun purgeExpiredQuarantineZones(nowMs: Long) {
        if (quarantineZones.isEmpty()) return
        val it = quarantineZones.iterator()
        while (it.hasNext()) {
            if (it.next().expiresAtMs <= nowMs) {
                it.remove()
            }
        }
    }

    private fun findActiveQuarantineZone(x: Float, y: Float, nowMs: Long): QuarantineZone? {
        for (zone in quarantineZones) {
            if (zone.expiresAtMs > nowMs && hypot(x - zone.x, y - zone.y) <= zone.radiusPx) {
                return zone
            }
        }
        return null
    }

    private fun addQuarantineZone(x: Float, y: Float, nowMs: Long) {
        val expiresAt = nowMs + QUARANTINE_TTL_MS
        val it = quarantineZones.iterator()
        while (it.hasNext()) {
            val existing = it.next()
            if (hypot(x - existing.x, y - existing.y) <= QUARANTINE_MERGE_DIST_PX) {
                it.remove()
            }
        }
        while (quarantineZones.size >= MAX_QUARANTINE_ZONES) {
            quarantineZones.removeFirst()
        }
        quarantineZones.addLast(
            QuarantineZone(
                x = x,
                y = y,
                radiusPx = QUARANTINE_RADIUS_PX,
                expiresAtMs = expiresAt
            )
        )
        Log.i(
            TAG,
            "[AUTO] QUARANTINE_ADD x=${x.toInt()} y=${y.toInt()} " +
                "radius=${QUARANTINE_RADIUS_PX.toInt()} ttl=${QUARANTINE_TTL_MS}ms active=${quarantineZones.size}"
        )
    }

    @Synchronized
    fun evaluate(
        res: PocResult,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        val evalNowMs = SystemClock.elapsedRealtime()
        purgeExpiredQuarantineZones(evalNowMs)

        val currentMode = mode
        val a11y = PocAccessibilityService.instance
        val a11yActive = a11y != null

        if (currentMode == AutoMode.OFF) {
            quarantineZones.clear()
            consecutiveStuckRecoveries = 0
            cameraSettleUntilMs = 0L
            resetCameraTracking()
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

        if (currentMode != AutoMode.LIVE_SINGLE_TAP || !a11yActive) {
            consecutiveStuckRecoveries = 0
            cameraSettleUntilMs = 0L
            resetCameraTracking()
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

        val safeOverlay = if (!overlayBoundsOnScreen.isEmpty) {
            RectF(
                overlayBoundsOnScreen.left - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.top - OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.right + OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.bottom + OVERLAY_PADDING_PX
            )
        } else null

        // 2) Candidatos acima do limiar confThreshold (respeitando piso mínimo 0.05f)
        val thr = confThreshold.coerceAtLeast(MIN_DETECTION_FLOOR)
        val aboveThr = res.stones.filter { it.conf >= thr }
        if (aboveThr.isEmpty()) {
            resetStability()
            onNoValidTargetReading(
                currentMode = currentMode,
                a11y = a11y,
                screenW = screenW,
                screenH = screenH,
                safeOverlay = safeOverlay,
                targetConf = res.maxRawConf
            )?.let { return it }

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

        // 3 & 4) Filtra candidatos contra OVERLAY_ZONE, EDGE_MARGIN e QUARANTINE_ACTIVE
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
            val qZone = findActiveQuarantineZone(ix, iy, evalNowMs)
            if (qZone != null) {
                val remSec = ((qZone.expiresAtMs - evalNowMs).coerceAtLeast(0L) + 999L) / 1000L
                Log.i(
                    TAG,
                    "[AUTO] QUARANTINE_ACTIVE x=${ix.toInt()} y=${iy.toInt()} " +
                        "conf=${"%.2f".format(item.conf)} rem=${remSec}s"
                )
                if (firstRejected == null) {
                    firstRejected = item
                    firstRejectReason = "QUARANTINE_ACTIVE"
                }
                continue
            }
            playableCandidates.add(item)
        }

        if (playableCandidates.isEmpty()) {
            resetStability()
            val rej = firstRejected!!
            onNoValidTargetReading(
                currentMode = currentMode,
                a11y = a11y,
                screenW = screenW,
                screenH = screenH,
                safeOverlay = safeOverlay,
                targetConf = rej.conf
            )?.let { return it }

            val rejReason = firstRejectReason ?: "EDGE_MARGIN"
            val chState = if (rejReason == "OVERLAY_ZONE" || rejReason == "QUARANTINE_ACTIVE") {
                CrosshairState.HIDDEN
            } else {
                CrosshairState.PENDING_LOCK
            }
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

        // Há pelo menos uma pedra válida fora da quarentena no frame atual
        noTargetStreak = 0

        // Em thresholds muito baixos (0.10/0.05), prioriza a faixa de maior confiança e desempata pelo mais próximo do centro
        val maxPlayableConf = playableCandidates.maxOf { it.conf }
        val cand = playableCandidates.first { it.conf >= maxPlayableConf - TOP_CONF_BAND_DELTA }

        val x = cand.screenCenterX
        val y = cand.screenCenterY
        val conf = cand.conf

        // Alívio imediato de ponto travado caso já tenhamos esgotado 4 tentativas seguidas no mesmo raio de 140px
        if (currentMode == AutoMode.LIVE_SINGLE_TAP && a11y != null && !gestureInFlight) {
            val nowPreCheck = SystemClock.elapsedRealtime()
            val postTapCooldownDone = lastTapTimestampMs == 0L || (nowPreCheck - lastTapTimestampMs) >= cooldownMs
            val isSameStuckRegion = stuckAnchorX >= 0f &&
                hypot(x - stuckAnchorX, y - stuckAnchorY) <= STUCK_RADIUS_PX

            if (postTapCooldownDone && isSameStuckRegion && stuckTargetAttempts >= STUCK_RECOVERY_CYCLES) {
                resetStability()
                val swipeCooldownDone = lastCameraSwipeTimestampMs == 0L ||
                    (nowPreCheck - lastCameraSwipeTimestampMs) >= CAMERA_SWIPE_COOLDOWN_MS

                if (swipeCooldownDone) {
                    val nextStuckSeq = consecutiveStuckRecoveries + 1
                    val useEscalatedSwipe = nextStuckSeq >= 2

                    // Coloca a região travada em quarentena por 30s antes de executar CAMERA_SWIPE_L/R
                    addQuarantineZone(x = x, y = y, nowMs = nowPreCheck)
                    consecutiveStuckRecoveries = nextStuckSeq

                    tryDispatchCameraSwipe(
                        currentMode = currentMode,
                        a11y = a11y,
                        screenW = screenW,
                        screenH = screenH,
                        safeOverlay = safeOverlay,
                        triggerReason = "STUCK_RECOVERY",
                        streakCount = stuckTargetAttempts,
                        targetConf = conf,
                        escalated = useEscalatedSwipe
                    )?.let { return it }

                    // Caso o swipe não possa ser despachado (ex.: overlay cobrindo o centro), a quarentena já isola o alvo
                    resetCameraTracking()
                }

                val remSwipeMs = (CAMERA_SWIPE_COOLDOWN_MS - (nowPreCheck - lastCameraSwipeTimestampMs)).coerceAtLeast(0L)
                val waitReason = if (remSwipeMs > 0L) "SWIPE_COOLDOWN_${remSwipeMs}MS" else "STUCK_SWIPE_BLOCKED"
                logDecision(currentMode, "SKIP", waitReason, conf, x, y)
                return AutoDecision(
                    mode = currentMode,
                    action = "SKIP",
                    reason = waitReason,
                    crosshairState = CrosshairState.HIDDEN,
                    targetX = x,
                    targetY = y,
                    targetConf = conf,
                    tapCount = tapCount,
                    lastTapSummary = lastTapSummary,
                    a11yActive = true
                )
            }
        }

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
        gestureStartedAtMs = now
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
            gestureStartedAtMs = 0L
            lastTapTimestampMs = SystemClock.elapsedRealtime()
            Log.i(
                TAG,
                "[AUTO] mode=${mode.name} action=${if (completed) "TAP_DONE" else "TAP_CANCELLED"} " +
                    "reason=CALLBACK_${dur}MS conf=${"%.3f".format(conf)} x=${x.toInt()} y=${y.toInt()}"
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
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

        // Contabiliza tentativa consecutiva na mesma região para detecção de ponto travado (STUCK_RECOVERY)
        if (stuckAnchorX >= 0f && hypot(x - stuckAnchorX, y - stuckAnchorY) <= STUCK_RADIUS_PX) {
            stuckTargetAttempts += 1
        } else {
            if (stuckAnchorX >= 0f && stuckTargetAttempts in 1 until STUCK_RECOVERY_CYCLES) {
                // Progrediu para outra região/alvo fora da quarentena sem travar -> volta swipe p/ 250ms
                consecutiveStuckRecoveries = 0
            } else if (consecutiveStuckRecoveries >= 2) {
                // Já executou o swipe escalonado (350ms) e agora engajou um alvo novo fora da quarentena -> volta p/ 250ms
                consecutiveStuckRecoveries = 0
            }
            stuckAnchorX = x
            stuckAnchorY = y
            stuckTargetAttempts = 1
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

    private fun onNoValidTargetReading(
        currentMode: AutoMode,
        a11y: PocAccessibilityService?,
        screenW: Int,
        screenH: Int,
        safeOverlay: RectF?,
        targetConf: Float
    ): AutoDecision? {
        if (currentMode != AutoMode.LIVE_SINGLE_TAP || a11y == null || gestureInFlight) {
            return null
        }

        noTargetStreak += 1
        if (noTargetStreak < NO_TARGET_SWIPE_CYCLES) {
            return null
        }

        if (stuckTargetAttempts in 1 until STUCK_RECOVERY_CYCLES) {
            // Alvo anterior fora da quarentena foi destruído/limpo sem travar -> reseta escalonamento p/ 250ms
            consecutiveStuckRecoveries = 0
        }
        resetStuckTracking()

        val now = SystemClock.elapsedRealtime()
        if (lastTapTimestampMs > 0L && (now - lastTapTimestampMs) < cooldownMs) {
            return null
        }

        return tryDispatchCameraSwipe(
            currentMode = currentMode,
            a11y = a11y,
            screenW = screenW,
            screenH = screenH,
            safeOverlay = safeOverlay,
            triggerReason = "NO_TARGET",
            streakCount = noTargetStreak,
            targetConf = targetConf,
            escalated = consecutiveStuckRecoveries >= 2
        )
    }

    private fun tryDispatchCameraSwipe(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        screenW: Int,
        screenH: Int,
        safeOverlay: RectF?,
        triggerReason: String,
        streakCount: Int,
        targetConf: Float,
        escalated: Boolean = false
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
            swipeLeft = swipeLeft,
            escalated = escalated
        ) ?: return null

        val swipeDurationMs = if (escalated) CAMERA_SWIPE_ESCALATED_DURATION_MS else CAMERA_SWIPE_DURATION_MS
        val swipeAction = if (swipeLeft) "CAMERA_SWIPE_L" else "CAMERA_SWIPE_R"
        gestureStartedAtMs = now
        gestureInFlight = true
        lastCameraSwipeTimestampMs = now
        cameraSettleUntilMs = now + swipeDurationMs + CAMERA_SETTLE_AFTER_SWIPE_MS

        val dispatched = a11y.dispatchSwipeGesture(
            startX = segment.startX,
            startY = segment.y,
            endX = segment.endX,
            endY = segment.y,
            durationMs = swipeDurationMs,
            callbackHandler = callbackHandler
        ) { completed ->
            val finishedAt = SystemClock.elapsedRealtime()
            gestureInFlight = false
            gestureStartedAtMs = 0L
            lastCameraSwipeTimestampMs = finishedAt
            cameraSettleUntilMs = if (completed) finishedAt + CAMERA_SETTLE_AFTER_SWIPE_MS else 0L
            Log.i(
                TAG,
                "[AUTO] ${swipeAction}_${if (completed) "DONE" else "CANCELLED"} " +
                    "reason=$triggerReason dur=${swipeDurationMs}ms settle=${CAMERA_SETTLE_AFTER_SWIPE_MS}ms"
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            cameraSettleUntilMs = 0L
            return null
        }

        nextCameraSwipeLeft = !swipeLeft
        resetCameraTracking()
        resetStability()

        Log.i(
            TAG,
            "[AUTO] $swipeAction reason=$triggerReason mode=${currentMode.name} " +
                "from=(${segment.startX.toInt()},${segment.y.toInt()}) " +
                "to=(${segment.endX.toInt()},${segment.y.toInt()}) " +
                "dur=${swipeDurationMs}ms streak=$streakCount escalated=$escalated"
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
        swipeLeft: Boolean,
        escalated: Boolean = false
    ): SwipeSegment? {
        if (screenW < 320 || screenH < 320) return null

        val corridorLeft = screenW * 0.35f
        val corridorRight = screenW * 0.63f
        val corridorWidth = corridorRight - corridorLeft
        if (corridorWidth < 120f) return null

        val spanFraction = if (escalated) 0.12f else 0.085f
        val maxCorridorRatio = if (escalated) 0.48f else 0.46f
        val halfSpan = (screenW * spanFraction).coerceIn(70f, corridorWidth * maxCorridorRatio)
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

    private fun logDecision(mode: AutoMode, action: String, reason: String, conf: Float, x: Float, y: Float) {
        Log.i(
            TAG,
            "[AUTO] mode=${mode.name} action=$action reason=$reason " +
                "conf=${"%.3f".format(conf)} x=${x.toInt()} y=${y.toInt()}"
        )
    }
}
