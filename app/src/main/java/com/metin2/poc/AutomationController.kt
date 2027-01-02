package com.metin2.poc

import android.content.SharedPreferences
import android.graphics.RectF
import android.media.Image
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class AutoMode(val shortLabel: String) {
    OFF("OFF"),
    DRY_RUN("DRY"),
    LIVE_SINGLE_TAP("LIVE")
}

enum class CrosshairState {
    HIDDEN,
    PENDING_LOCK,   // Aguardando seta verde ou transição do ciclo
    LOCKED_DRY,     // Ponto validado em DRY_RUN (pronto p/ tocar, sem toque real)
    TAPPING_LIVE,   // Toque/hold real disparado
    BLOCKED_NO_A11Y // Modo LIVE ativo, mas serviço de acessibilidade desligado
}

enum class TargetAttackState {
    CLICK_TARGET_BTN,
    WAIT_ARROW_APPEAR,
    CLICK_ATTACK_ARROW,
    WAIT_ARROW_GONE
}

enum class ReviveStep {
    NONE,
    WAIT_5000MS_BEFORE_TAP,
    TAP_RETORNAR_AQUI,
    WAIT_RESPAWN_LOAD,
    CLICK_FURIA,
    WAIT_3000MS_AFTER_FURIA,
    CLICK_LAMINA,
    WAIT_3000MS_AFTER_LAMINA,
    CLICK_MONTARIA,
    WAIT_AFTER_MONTARIA,
    CLICK_BUFF
}

enum class SwarmHoldState {
    IDLE,
    HOLDING,
    PROBING_TARGET,
    WAIT_PROBE_ARROW,
    RELEASING
}

enum class JewelTeleportStep {
    NONE,
    PREPARING,
    WAIT_RING_TAP,
    WAIT_PORTAL_SCREEN,
    WAIT_JEWEL_TAP,
    WAIT_TELEPORT_BUTTON,
    WAIT_TELEPORT_TAP,
    WAIT_TELEPORT_CONFIRM,
    WAIT_RESUME
}

enum class PostMoveBuffStep {
    NONE,
    NORMAL_RETURN_SCROLL_PREPARING,
    WAIT_TAP_CALLBACK,
    WAIT_MOVE_SETTLE,
    CHECK_NORMAL_RETURN_MAP,
    CLOSE_FULL_MAP,
    WAIT_FULL_MAP_CLOSE,
    UNMOUNT,
    LAMINA,
    WAIT_AFTER_LAMINA,
    WAIT_AFTER_FURIA,
    FURIA,
    MOUNT,
    JEWEL_MOUNT_FINAL,
    NORMAL_MOUNT_FINAL,
    BUFF,
    WAIT_BUFF_CALLBACK
}

data class GreenArrowRoiResult(
    val greenArrowVisible: Boolean,
    val greenPx: Int,
    val totalRoiPx: Int,
    val greenRatio: Float,
    val minRequiredPx: Int,
    val isBlackFrame: Boolean,
    val retornarAquiVisible: Boolean = false,
    val retornarSlateRatio: Float = 0f,
    val retornarTextRatio: Float = 0f,
    val mobSwarmEnter: Boolean = false,
    val mobSwarmKeep: Boolean = false,
    val mobSwarmRatio: Float = 0f,
    val mobSwarmActiveQuadrants: Int = 0,
    val checkMs: Long = 0L,
    val jewelUiSignature: IntArray = intArrayOf(),
    val teleportButtonEnabled: Boolean = false,
    val teleportButtonXFrac: Float = -1f,
    val teleportButtonYFrac: Float = -1f,
    val fullMapVisible: Boolean = false,
    val frameReadAtMs: Long = 0L
)

data class AutoDecision(
    val mode: AutoMode,
    val action: String, // "OFF" | "SKIP" | "TAP" | "HOLD" | "CAMERA_SWIPE_L" | "CAMERA_SWIPE_R"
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
    private val callbackHandler: Handler? = null,
    private val prefs: SharedPreferences? = null
) {
    companion object {
        private const val TAG = "M2POC"
        const val MIN_DETECTION_FLOOR = 0.05f
        private val THRESHOLD_PRESETS = floatArrayOf(0.45f, 0.35f, 0.25f, 0.10f, 0.05f)

        const val PREF_KEY_ARROW_TIMEOUT_SEC = "arrow_timeout_sec"
        const val MIN_ARROW_TIMEOUT_SEC = 1
        const val MAX_ARROW_TIMEOUT_SEC = 20
        const val MAX_JEWEL_ARROW_TIMEOUT_SEC = 20
        const val DEFAULT_ARROW_TIMEOUT_SEC = 5

        // Frações normalizadas calibráveis para Motorola Edge 50 Pro em paisagem; não são coordenadas do Poco F1.
        private const val JEWEL_RING_X_FRAC = 0.805f
        private const val JEWEL_RING_Y_FRAC = 0.805f
        private const val JEWEL_SELECT_X_FRAC = 0.405f
        private const val JEWEL_SELECT_Y_FRAC = 0.525f
        private const val JEWEL_TELEPORT_X_FRAC = 0.845f
        private const val JEWEL_TELEPORT_Y_FRAC = 0.875f
        private val JEWEL_RING_CANDIDATES = arrayOf(
            JEWEL_RING_X_FRAC to JEWEL_RING_Y_FRAC,
            0.785f to 0.805f,
            0.825f to 0.805f,
            0.805f to 0.785f,
            0.805f to 0.825f
        )
        private val JEWEL_SELECT_CANDIDATES = arrayOf(
            JEWEL_SELECT_X_FRAC to JEWEL_SELECT_Y_FRAC,
            0.385f to 0.525f,
            0.425f to 0.525f,
            0.405f to 0.505f,
            0.405f to 0.545f
        )
        private val JEWEL_TELEPORT_CANDIDATES = arrayOf(
            JEWEL_TELEPORT_X_FRAC to JEWEL_TELEPORT_Y_FRAC,
            0.810f to 0.875f,
            0.880f to 0.875f,
            0.845f to 0.855f,
            0.845f to 0.895f
        )
        private const val JEWEL_UI_SIGNATURE_COLUMNS = 8
        private const val JEWEL_UI_SIGNATURE_ROWS = 6
        private const val JEWEL_UI_CHANGED_CELLS = 14
        private const val JEWEL_UI_CHANGE_CONFIRM_READINGS = 2
        private const val JEWEL_TELEPORT_CLOSE_CONFIRM_READINGS = 4
        private const val JEWEL_TELEPORT_CLOSE_MIN_CHANGED_CELLS = 22
        private const val JEWEL_TELEPORT_CLOSE_MAX_STABLE_CHANGED_CELLS = 5
        private const val JEWEL_PREPARE_TIMEOUT_MS = 5_000L
        private const val JEWEL_PORTAL_TIMEOUT_MS = 2_500L
        private const val JEWEL_TELEPORT_TIMEOUT_MS = 4_000L
        private const val JEWEL_TELEPORT_CONFIRM_TIMEOUT_MS = 8_000L
        private const val JEWEL_TELEPORT_RETRY_DELAY_MS = 250L
        private const val JEWEL_RESUME_WAIT_MS = 5_000L
        private const val JEWEL_RESUME_VERIFY_TIMEOUT_MS = 5_000L
        private const val JEWEL_TP_ABORT_CONTAINMENT_TIMEOUT_MS = 15_000L
        private const val JEWEL_TP_BUTTON_CONFIRM_READINGS = 2
        private var lastTeleportButtonDiagnosticAtMs = 0L
        private const val FULL_MAP_CLOSE_X_FRAC = 0.978f
        private const val FULL_MAP_CLOSE_Y_FRAC = 0.068f
        private const val FULL_MAP_CLOSE_SETTLE_MS = 500L
        private const val FULL_MAP_DEBOUNCE_READINGS = 2
        private const val NORMAL_RETURN_MAP_APPEAR_TIMEOUT_MS = 1_800L
        private val FULL_MAP_CLOSE_DETECT_CANDIDATES = arrayOf(
            0.978f to 0.048f,
            0.970f to 0.048f,
            0.986f to 0.048f,
            0.978f to 0.068f,
            0.978f to 0.088f
        )

        // ==================== COORDENADAS NORMALIZADAS (PAISAGEM) ====================
        // Ciclo normal: Botão "Alvo" e seta verde de ataque na barra superior do alvo
        const val TARGET_BTN_X_FRAC = 0.230f
        const val TARGET_BTN_Y_FRAC = 0.760f
        const val ATTACK_ARROW_X_FRAC = 0.330f
        const val ATTACK_ARROW_Y_FRAC = 0.190f

        // Pergaminho de Retorno, separado do botão de revive "Retornar aqui"
        const val NORMAL_RETURN_X_FRAC = 0.815f
        const val NORMAL_RETURN_Y_FRAC = 0.695f

        // Revive ("Retornar aqui" no canto superior esquerdo)
        const val RETORNAR_AQUI_X_FRAC = 0.133f
        const val RETORNAR_AQUI_Y_FRAC = 0.139f

        // Sequência pós-revive: Fúria (círculo lilás 1), Lâmina (círculo lilás 2), Montaria (círculo vermelho) e Buff
        const val SKILL_FURIA_X_FRAC = 0.897f
        const val SKILL_FURIA_Y_FRAC = 0.589f
        const val SKILL_LAMINA_X_FRAC = 0.950f
        const val SKILL_LAMINA_Y_FRAC = 0.580f
        const val MOUNT_BTN_X_FRAC = 0.753f
        const val MOUNT_BTN_Y_FRAC = 0.770f
        const val SKILL_BUFF_X_FRAC = 0.852f
        const val SKILL_BUFF_Y_FRAC = 0.625f

        // Combate em aglomerado: Espada (círculo amarelo)
        const val SWORD_BTN_X_FRAC = 0.917f
        const val SWORD_BTN_Y_FRAC = 0.734f

        // Candidatos internos a cada botão (primário + fallbacks seguros caso o HUD cubra parte do botão)
        private val TARGET_BTN_CANDIDATES = arrayOf(
            TARGET_BTN_X_FRAC to TARGET_BTN_Y_FRAC,
            0.222f to 0.750f,
            0.238f to 0.770f
        )
        private val ATTACK_ARROW_CANDIDATES = arrayOf(
            ATTACK_ARROW_X_FRAC to ATTACK_ARROW_Y_FRAC,
            0.324f to 0.184f,
            0.336f to 0.196f
        )
        private val RETORNAR_AQUI_CANDIDATES = arrayOf(
            RETORNAR_AQUI_X_FRAC to RETORNAR_AQUI_Y_FRAC,
            0.188f to 0.139f,
            0.078f to 0.139f,
            0.205f to 0.146f
        )
        private val NORMAL_RETURN_CANDIDATES = arrayOf(
            NORMAL_RETURN_X_FRAC to NORMAL_RETURN_Y_FRAC,
            0.807f to 0.695f,
            0.823f to 0.695f,
            0.815f to 0.687f,
            0.815f to 0.703f
        )
        private val FULL_MAP_CLOSE_CANDIDATES = arrayOf(
            FULL_MAP_CLOSE_X_FRAC to FULL_MAP_CLOSE_Y_FRAC,
            0.974f to 0.068f,
            0.982f to 0.068f,
            0.978f to 0.062f,
            0.978f to 0.074f
        )
        private val SKILL_FURIA_CANDIDATES = arrayOf(
            SKILL_FURIA_X_FRAC to SKILL_FURIA_Y_FRAC,
            0.890f to 0.582f,
            0.904f to 0.596f
        )
        private val SKILL_LAMINA_CANDIDATES = arrayOf(
            SKILL_LAMINA_X_FRAC to SKILL_LAMINA_Y_FRAC,
            0.943f to 0.573f,
            0.957f to 0.587f
        )
        private val MOUNT_BTN_CANDIDATES = arrayOf(
            MOUNT_BTN_X_FRAC to MOUNT_BTN_Y_FRAC,
            0.746f to 0.760f,
            0.760f to 0.780f
        )
        private val SKILL_BUFF_CANDIDATES = arrayOf(
            SKILL_BUFF_X_FRAC to SKILL_BUFF_Y_FRAC,
            0.845f to 0.618f,
            0.859f to 0.632f
        )
        private val SWORD_BTN_CANDIDATES = arrayOf(
            SWORD_BTN_X_FRAC to SWORD_BTN_Y_FRAC,
            0.900f to 0.708f,
            0.934f to 0.760f,
            0.934f to 0.708f,
            0.900f to 0.760f
        )

        // ==================== ROIs LEVES (SEM INFERÊNCIA PESADA) ====================
        // 1) ROI da seta verde de ataque
        const val ARROW_ROI_LEFT_FRAC = 0.30f
        const val ARROW_ROI_RIGHT_FRAC = 0.37f
        const val ARROW_ROI_TOP_FRAC = 0.14f
        const val ARROW_ROI_BOTTOM_FRAC = 0.24f

        const val GREEN_MIN_G = 110
        const val GREEN_DOMINANCE_DELTA = 35
        private const val GREEN_MIN_RATIO = 0.008f
        private const val GREEN_MIN_PIXELS = 12

        // 2) ROI dupla da janela de morte ("Retornar aqui" + "Retornar na cidade") à direita da bolinha M2 padrão
        private const val RETORNAR_ROI_LEFT_FRAC = 0.095f
        private const val RETORNAR_ROI_RIGHT_FRAC = 0.220f
        private const val RETORNAR_BAND1_TOP_FRAC = 0.118f
        private const val RETORNAR_BAND1_BOTTOM_FRAC = 0.158f
        private const val RETORNAR_BAND2_TOP_FRAC = 0.184f
        private const val RETORNAR_BAND2_BOTTOM_FRAC = 0.226f
        private const val RETORNAR_MIN_SLATE_RATIO = 0.45f
        private const val RETORNAR_MIN_TEXT_RATIO = 0.018f
        private const val RETORNAR_MAX_TEXT_RATIO = 0.32f

        // 3) ROI central estreita (raio 0.05 da tela) para mobs próximos, ignorando o anel externo
        private const val SWARM_ROI_LEFT_FRAC = 0.475f
        private const val SWARM_ROI_RIGHT_FRAC = 0.525f
        private const val SWARM_ROI_TOP_FRAC = 0.470f
        private const val SWARM_ROI_BOTTOM_FRAC = 0.530f
        // Exclui o miolo estrito do próprio personagem/montaria no centro da câmera
        private const val PLAYER_CORE_LEFT_FRAC = 0.484f
        private const val PLAYER_CORE_RIGHT_FRAC = 0.516f
        private const val PLAYER_CORE_TOP_FRAC = 0.472f
        private const val PLAYER_CORE_BOTTOM_FRAC = 0.546f
        // Patches de referência do chão (esquerda e direita, fora da UI)
        private const val BG_LEFT_PATCH_X0 = 0.260f
        private const val BG_LEFT_PATCH_X1 = 0.340f
        private const val BG_RIGHT_PATCH_X0 = 0.660f
        private const val BG_RIGHT_PATCH_X1 = 0.740f
        private const val BG_PATCH_Y0 = 0.360f
        private const val BG_PATCH_Y1 = 0.580f

        private const val SWARM_ENTER_TOTAL_RATIO = 0.22f
        private const val SWARM_ENTER_QUAD_RATIO = 0.15f
        private const val SWARM_ENTER_MIN_QUADRANTS = 3
        private const val SWARM_KEEP_TOTAL_RATIO = 0.14f
        private const val SWARM_KEEP_QUAD_RATIO = 0.14f
        private const val SWARM_KEEP_MIN_QUADRANTS = 2

        // ==================== TEMPOS E DEBOUNCES ====================
        private const val SHORT_TAP_DURATION_MS = 80L
        private const val SWORD_HOLD_CHUNK_MS = 550L
        private const val SWARM_HOLD_MAX_MS = 8_000L
        private const val SWARM_HOLD_REENTRY_COOLDOWN_MS = 4_000L
        private const val SWARM_TARGET_PROBE_INTERVAL_MS = 1_000L
        private const val SWARM_ARROW_CLICK_GRACE_MS = 1_000L
        private const val POST_HOLD_RELEASE_SETTLE_MS = 280L

        private const val WAIT_ARROW_APPEAR_TIMEOUT_MS = 1500L
        private const val NORMAL_NO_ARROW_RETURN_TIMEOUT_MS = 10_000L
        private const val NORMAL_NO_ARROW_RETURN_COOLDOWN_MS = 30_000L
        private const val ARROW_GONE_DEBOUNCE_READINGS = 2
        private const val ARROW_FAILS_BEFORE_SWIPE = 3
        private const val MAX_CAMERA_SWIPES_WITHOUT_ARROW = 2

        private const val REVIVE_DETECT_DEBOUNCE_READINGS = 2
        private const val REVIVE_PRE_TAP_WAIT_MS = 5_000L
        private const val REVIVE_POST_TAP_MIN_SETTLE_MS = 1_200L
        private const val REVIVE_RESPAWN_CLEAR_READINGS = 3
        private const val REVIVE_RETRY_TAP_AFTER_MS = 1_800L
        private const val REVIVE_MAX_TAP_RETRIES = 4
        private const val REVIVE_MAX_LOAD_WAIT_MS = 10_000L
        private const val REVIVE_SKILL_WAIT_MS = 3_000L
        private const val REVIVE_AFTER_MOUNT_WAIT_MS = 2_000L
        private const val REVIVE_POST_BUFF_SETTLE_MS = 600L

        private const val SWARM_ENTER_DEBOUNCE_READINGS = 2
        private const val SWARM_EXIT_DEBOUNCE_READINGS = 5

        // Parâmetros de proteção de overlay e giro automático de câmera
        private const val TAP_OVERLAY_PADDING_PX = 8f
        private const val OVERLAY_PADDING_PX = 28f
        private const val CAMERA_SWIPE_DURATION_MS = 250L
        private const val CAMERA_SWIPE_COOLDOWN_MS = 2000L
        private const val CAMERA_SETTLE_AFTER_SWIPE_MS = 600L
        private const val SWIPE_CLEARANCE_HALF_H_PX = 24f
        private const val ROAM_STICK_AFTER_ATTEMPTS = 5
        private const val ROAM_STICK_AFTER_MS = 5_000L
        private const val ROAM_STICK_DURATION_MS = 500L
        private const val ROAM_STICK_SETTLE_MS = 700L
        private const val ROAM_STICK_REENTRY_COOLDOWN_MS = 3_000L
        private const val ROAM_STICK_CENTER_X_FRAC = 0.135f
        private const val ROAM_STICK_CENTER_Y_FRAC = 0.790f
        private val ROAM_STICK_ANGLES_DEGREES = intArrayOf(0, 55, 125, 180, 235, 305)

        // Timeout defensivo caso o Android interrompa um callback de gesto
        private const val MAX_GESTURE_IN_FLIGHT_SAFETY_MS = 5_000L

        /**
         * Inspeciona em passagem única e leve (< 0.3ms, sem YOLO11):
         *  1) Integridade do frame (tela preta do MediaProjection)
         *  2) ROI da seta verde de ataque (x: 0.30..0.37, y: 0.14..0.24)
         *  3) ROI dupla da janela de morte "Retornar aqui" (canto superior esquerdo, ignorando área coberta pelo HUD)
         *  4) ROI central de aglomerado de mobs/elites comparada ao terreno local (4 quadrantes ao redor do personagem)
         */
        fun inspectGreenArrowRoi(
            image: Image,
            realScreenW: Int = 0,
            realScreenH: Int = 0,
            overlayBoundsOnScreen: RectF? = null,
            includeJewelSignals: Boolean = false
        ): GreenArrowRoiResult {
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
                    checkMs = 0L,
                    frameReadAtMs = t0
                )
            }

            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val bufLimit = buf.limit()

            // Mapeia bounds atuais do HUD/bolinha para coordenadas da imagem capturada, evitando falsos positivos da própria UI
            val hasHudRect = overlayBoundsOnScreen != null && !overlayBoundsOnScreen.isEmpty && realScreenW > 0 && realScreenH > 0
            val hudImgLeft = if (hasHudRect) (overlayBoundsOnScreen!!.left * imgW / realScreenW).toInt() - 2 else -1
            val hudImgTop = if (hasHudRect) (overlayBoundsOnScreen!!.top * imgH / realScreenH).toInt() - 2 else -1
            val hudImgRight = if (hasHudRect) (overlayBoundsOnScreen!!.right * imgW / realScreenW).toInt() + 2 else -1
            val hudImgBottom = if (hasHudRect) (overlayBoundsOnScreen!!.bottom * imgH / realScreenH).toInt() + 2 else -1

            fun isCoveredByHud(ix: Int, iy: Int): Boolean {
                return hasHudRect && ix in hudImgLeft..hudImgRight && iy in hudImgTop..hudImgBottom
            }

            // 1) Amostragem esparsa rápida para identificar captura bloqueada/tela preta do Android 14/15
            val stepX = max(1, imgW / 32)
            val stepY = max(1, imgH / 18)
            var sampledPx = 0
            var nonBlackPx = 0
            var sy = 0
            while (sy < imgH) {
                val rowBase = sy * rowStride
                var sx = 0
                while (sx < imgW) {
                    if (!isCoveredByHud(sx, sy)) {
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
                    }
                    sx += stepX
                }
                sy += stepY
            }
            val isBlackFrame = sampledPx > 0 && nonBlackPx <= 2

            // 2) ROI da seta verde
            val ax0 = (ARROW_ROI_LEFT_FRAC * imgW).toInt().coerceIn(0, imgW - 1)
            val ax1 = (ARROW_ROI_RIGHT_FRAC * imgW).toInt().coerceIn(ax0 + 1, imgW)
            val ay0 = (ARROW_ROI_TOP_FRAC * imgH).toInt().coerceIn(0, imgH - 1)
            val ay1 = (ARROW_ROI_BOTTOM_FRAC * imgH).toInt().coerceIn(ay0 + 1, imgH)

            var greenPx = 0
            var totalRoiPx = 0
            if (!isBlackFrame) {
                for (y in ay0 until ay1) {
                    val rowBase = y * rowStride
                    for (x in ax0 until ax1) {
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
                totalRoiPx = (ax1 - ax0) * (ay1 - ay0)
            }

            val minRequiredPx = max(GREEN_MIN_PIXELS, (totalRoiPx * GREEN_MIN_RATIO).toInt())
            val greenRatio = if (totalRoiPx > 0) greenPx.toFloat() / totalRoiPx.toFloat() else 0f
            val greenArrowVisible = !isBlackFrame && totalRoiPx > 0 && greenPx >= minRequiredPx

            if (isBlackFrame || imgW < imgH) {
                val checkMs = SystemClock.elapsedRealtime() - t0
                return GreenArrowRoiResult(
                    greenArrowVisible = greenArrowVisible,
                    greenPx = greenPx,
                    totalRoiPx = totalRoiPx,
                    greenRatio = greenRatio,
                    minRequiredPx = minRequiredPx,
                    isBlackFrame = isBlackFrame,
                    checkMs = checkMs,
                    frameReadAtMs = t0
                )
            }

            val fullMapVisible = detectFullMapCloseX(
                buf = buf,
                bufLimit = bufLimit,
                rowStride = rowStride,
                pixelStride = pixelStride,
                imgW = imgW,
                imgH = imgH
            )
            val jewelUiSignature = if (includeJewelSignals) {
                sampleJewelUiSignature(buf, bufLimit, rowStride, pixelStride, imgW, imgH)
            } else {
                intArrayOf()
            }
            val teleportButton = if (includeJewelSignals) {
                findTeleportButton(buf, bufLimit, rowStride, pixelStride, imgW, imgH)
            } else {
                null
            }

            // 3) Detecção leve da caixa "Retornar aqui" / "Retornar na cidade" (duas faixas horizontais)
            fun evalRetornarBand(topFrac: Float, bottomFrac: Float): Triple<Int, Float, Float> {
                val rx0 = (RETORNAR_ROI_LEFT_FRAC * imgW).toInt().coerceIn(0, imgW - 1)
                val rx1 = (RETORNAR_ROI_RIGHT_FRAC * imgW).toInt().coerceIn(rx0 + 1, imgW)
                val ry0 = (topFrac * imgH).toInt().coerceIn(0, imgH - 1)
                val ry1 = (bottomFrac * imgH).toInt().coerceIn(ry0 + 1, imgH)
                var valid = 0
                var slate = 0
                var brightText = 0
                for (y in ry0 until ry1) {
                    val rowBase = y * rowStride
                    for (x in rx0 until rx1) {
                        if (isCoveredByHud(x, y)) continue
                        val off = rowBase + x * pixelStride
                        if (off >= 0 && off + 2 < bufLimit) {
                            val r = buf.get(off).toInt() and 0xFF
                            val g = buf.get(off + 1).toInt() and 0xFF
                            val b = buf.get(off + 2).toInt() and 0xFF
                            val maxC = max(r, max(g, b))
                            val minC = min(r, min(g, b))
                            val sat = maxC - minC
                            valid++
                            if (r in 28..85 && g in 30..88 && b in 24..82 && sat <= 18) {
                                slate++
                            } else if (r >= 130 && g >= 130 && b >= 120 && sat <= 28) {
                                brightText++
                            }
                        }
                    }
                }
                if (valid <= 0) return Triple(0, 0f, 0f)
                return Triple(valid, slate.toFloat() / valid.toFloat(), brightText.toFloat() / valid.toFloat())
            }

            val (b1Valid, b1Slate, b1Text) = evalRetornarBand(RETORNAR_BAND1_TOP_FRAC, RETORNAR_BAND1_BOTTOM_FRAC)
            val (b2Valid, b2Slate, b2Text) = evalRetornarBand(RETORNAR_BAND2_TOP_FRAC, RETORNAR_BAND2_BOTTOM_FRAC)
            val b1Match = b1Valid >= 80 && b1Slate >= RETORNAR_MIN_SLATE_RATIO &&
                b1Text in RETORNAR_MIN_TEXT_RATIO..RETORNAR_MAX_TEXT_RATIO
            val b2Match = b2Valid >= 80 && b2Slate >= RETORNAR_MIN_SLATE_RATIO &&
                b2Text in RETORNAR_MIN_TEXT_RATIO..RETORNAR_MAX_TEXT_RATIO
            val retornarVisible = when {
                b1Valid >= 80 && b2Valid >= 80 -> b1Match && b2Match
                b1Valid >= 80 -> b1Match && b1Slate >= 0.58f
                b2Valid >= 80 -> b2Match && b2Slate >= 0.58f
                else -> false
            }
            val avgSlate = if (b1Valid + b2Valid > 0) {
                (b1Slate * b1Valid + b2Slate * b2Valid) / (b1Valid + b2Valid)
            } else 0f
            val avgText = if (b1Valid + b2Valid > 0) {
                (b1Text * b1Valid + b2Text * b2Valid) / (b1Valid + b2Valid)
            } else 0f

            // 4) Detecção leve de aglomerado de mobs/elites no centro comparada ao terreno lateral
            fun sampleTerrainPatch(x0Frac: Float, x1Frac: Float): IntArray {
                val px0 = (x0Frac * imgW).toInt().coerceIn(0, imgW - 1)
                val px1 = (x1Frac * imgW).toInt().coerceIn(px0 + 1, imgW)
                val py0 = (BG_PATCH_Y0 * imgH).toInt().coerceIn(0, imgH - 1)
                val py1 = (BG_PATCH_Y1 * imgH).toInt().coerceIn(py0 + 1, imgH)
                var sumR = 0L
                var sumG = 0L
                var sumB = 0L
                var sumLuma = 0L
                var sumLumaSq = 0L
                var cnt = 0
                var y = py0
                while (y < py1) {
                    val rowBase = y * rowStride
                    var x = px0
                    while (x < px1) {
                        if (!isCoveredByHud(x, y)) {
                            val off = rowBase + x * pixelStride
                            if (off >= 0 && off + 2 < bufLimit) {
                                val r = buf.get(off).toInt() and 0xFF
                                val g = buf.get(off + 1).toInt() and 0xFF
                                val b = buf.get(off + 2).toInt() and 0xFF
                                val luma = (r * 77 + g * 150 + b * 29) shr 8
                                sumR += r
                                sumG += g
                                sumB += b
                                sumLuma += luma
                                sumLumaSq += (luma * luma).toLong()
                                cnt++
                            }
                        }
                        x += 3
                    }
                    y += 3
                }
                if (cnt <= 0) return intArrayOf(128, 110, 80, Int.MAX_VALUE, 0)
                val meanL = (sumLuma / cnt).toInt()
                val variance = ((sumLumaSq / cnt) - (meanL.toLong() * meanL.toLong())).toInt().coerceAtLeast(0)
                return intArrayOf((sumR / cnt).toInt(), (sumG / cnt).toInt(), (sumB / cnt).toInt(), variance, cnt)
            }

            val patchL = sampleTerrainPatch(BG_LEFT_PATCH_X0, BG_LEFT_PATCH_X1)
            val patchR = sampleTerrainPatch(BG_RIGHT_PATCH_X0, BG_RIGHT_PATCH_X1)
            val bgR: Int
            val bgG: Int
            val bgB: Int
            if (patchL[4] >= 30 && patchR[4] >= 30 && abs(patchL[3] - patchR[3]) < 120) {
                bgR = (patchL[0] + patchR[0]) shr 1
                bgG = (patchL[1] + patchR[1]) shr 1
                bgB = (patchL[2] + patchR[2]) shr 1
            } else if (patchL[3] <= patchR[3]) {
                bgR = patchL[0]; bgG = patchL[1]; bgB = patchL[2]
            } else {
                bgR = patchR[0]; bgG = patchR[1]; bgB = patchR[2]
            }

            val sx0 = (SWARM_ROI_LEFT_FRAC * imgW).toInt().coerceIn(0, imgW - 3)
            val sx1 = (SWARM_ROI_RIGHT_FRAC * imgW).toInt().coerceIn(sx0 + 1, imgW - 2)
            val sy0 = (SWARM_ROI_TOP_FRAC * imgH).toInt().coerceIn(0, imgH - 3)
            val sy1 = (SWARM_ROI_BOTTOM_FRAC * imgH).toInt().coerceIn(sy0 + 1, imgH - 2)
            val cx0 = (PLAYER_CORE_LEFT_FRAC * imgW).toInt()
            val cx1 = (PLAYER_CORE_RIGHT_FRAC * imgW).toInt()
            val cy0 = (PLAYER_CORE_TOP_FRAC * imgH).toInt()
            val cy1 = (PLAYER_CORE_BOTTOM_FRAC * imgH).toInt()
            val midX = (sx0 + sx1) shr 1
            val midY = (sy0 + sy1) shr 1

            val qHits = IntArray(4)
            val qTot = IntArray(4)
            var y = sy0
            while (y < sy1) {
                val rowBase = y * rowStride
                val nextRowBase = (y + 2) * rowStride
                var x = sx0
                while (x < sx1) {
                    val inPlayerCore = x in cx0..cx1 && y in cy0..cy1
                    if (!inPlayerCore && !isCoveredByHud(x, y)) {
                        val off = rowBase + x * pixelStride
                        val offRight = rowBase + (x + 2) * pixelStride
                        val offDown = nextRowBase + x * pixelStride
                        if (off >= 0 && offDown + 2 < bufLimit && offRight + 2 < bufLimit) {
                            val r = buf.get(off).toInt() and 0xFF
                            val g = buf.get(off + 1).toInt() and 0xFF
                            val b = buf.get(off + 2).toInt() and 0xFF
                            val gRight = buf.get(offRight + 1).toInt() and 0xFF
                            val gDown = buf.get(offDown + 1).toInt() and 0xFF

                            val qIdx = (if (x < midX) 0 else 1) + (if (y < midY) 0 else 2)
                            qTot[qIdx]++
                            val colorDiff = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
                            val edgeGrad = abs(gRight - g) + abs(gDown - g)
                            if (colorDiff > 58 || edgeGrad > 42) {
                                qHits[qIdx]++
                            }
                        }
                    }
                    x += 2
                }
                y += 2
            }

            val totalSwarmSamples = qTot[0] + qTot[1] + qTot[2] + qTot[3]
            val totalSwarmHits = qHits[0] + qHits[1] + qHits[2] + qHits[3]
            val swarmRatio = if (totalSwarmSamples > 0) {
                totalSwarmHits.toFloat() / totalSwarmSamples.toFloat()
            } else 0f

            var enterQuads = 0
            var keepQuads = 0
            for (qi in 0..3) {
                if (qTot[qi] >= 12) {
                    val qr = qHits[qi].toFloat() / qTot[qi].toFloat()
                    if (qr >= SWARM_ENTER_QUAD_RATIO) enterQuads++
                    if (qr >= SWARM_KEEP_QUAD_RATIO) keepQuads++
                }
            }
            val swarmEnter = totalSwarmSamples >= 80 &&
                swarmRatio >= SWARM_ENTER_TOTAL_RATIO &&
                enterQuads >= SWARM_ENTER_MIN_QUADRANTS
            val swarmKeep = totalSwarmSamples >= 80 &&
                (swarmRatio >= SWARM_KEEP_TOTAL_RATIO || keepQuads >= SWARM_KEEP_MIN_QUADRANTS)

            val checkMs = SystemClock.elapsedRealtime() - t0
            return GreenArrowRoiResult(
                greenArrowVisible = greenArrowVisible,
                greenPx = greenPx,
                totalRoiPx = totalRoiPx,
                greenRatio = greenRatio,
                minRequiredPx = minRequiredPx,
                isBlackFrame = false,
                retornarAquiVisible = retornarVisible,
                retornarSlateRatio = avgSlate,
                retornarTextRatio = avgText,
                mobSwarmEnter = swarmEnter,
                mobSwarmKeep = swarmKeep,
                mobSwarmRatio = swarmRatio,
                mobSwarmActiveQuadrants = max(enterQuads, keepQuads),
                checkMs = checkMs,
                jewelUiSignature = jewelUiSignature,
                teleportButtonEnabled = teleportButton != null,
                teleportButtonXFrac = teleportButton?.first ?: -1f,
                teleportButtonYFrac = teleportButton?.second ?: -1f,
                fullMapVisible = fullMapVisible,
                frameReadAtMs = t0
            )
        }

        private fun detectFullMapCloseX(
            buf: java.nio.ByteBuffer,
            bufLimit: Int,
            rowStride: Int,
            pixelStride: Int,
            imgW: Int,
            imgH: Int
        ): Boolean {
            val radius = max(2, (min(imgW, imgH) * 0.018f).toInt())

            fun lumaAt(x: Int, y: Int): Int? {
                if (x !in 0 until imgW || y !in 0 until imgH) return null
                val offset = y * rowStride + x * pixelStride
                if (offset < 0 || offset + 2 >= bufLimit) return null
                val r = buf.get(offset).toInt() and 0xFF
                val g = buf.get(offset + 1).toInt() and 0xFF
                val b = buf.get(offset + 2).toInt() and 0xFF
                return (r * 77 + g * 150 + b * 29) shr 8
            }

            fun resemblesCloseX(centerXFrac: Float, centerYFrac: Float): Boolean {
                val centerX = (centerXFrac * imgW).toInt()
                val centerY = (centerYFrac * imgH).toInt()
                var diagOneTotal = 0
                var diagTwoTotal = 0
                var axisTotal = 0
                var diagSamples = 0
                var axisSamples = 0

                for (index in -4..4) {
                    val offset = index * radius / 4
                    val diagOne = lumaAt(centerX + offset, centerY + offset)
                    val diagTwo = lumaAt(centerX + offset, centerY - offset)
                    if (diagOne != null && diagTwo != null) {
                        diagOneTotal += diagOne
                        diagTwoTotal += diagTwo
                        diagSamples++
                    }
                    if (index != 0) {
                        val horizontal = lumaAt(centerX + offset, centerY)
                        val vertical = lumaAt(centerX, centerY + offset)
                        if (horizontal != null && vertical != null) {
                            axisTotal += horizontal + vertical
                            axisSamples += 2
                        }
                    }
                }

                if (diagSamples < 7 || axisSamples < 8) return false
                val diagOneMean = diagOneTotal / diagSamples
                val diagTwoMean = diagTwoTotal / diagSamples
                val axisMean = axisTotal / axisSamples
                return abs(diagOneMean - axisMean) >= 24 &&
                    abs(diagTwoMean - axisMean) >= 24 &&
                    abs(diagOneMean - diagTwoMean) <= 48
            }

            return FULL_MAP_CLOSE_DETECT_CANDIDATES.any { (x, y) ->
                resemblesCloseX(x, y)
            }
        }

        private fun sampleJewelUiSignature(
            buf: java.nio.ByteBuffer,
            bufLimit: Int,
            rowStride: Int,
            pixelStride: Int,
            imgW: Int,
            imgH: Int
        ): IntArray {
            val signature = IntArray(JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS)
            val left = (0.20f * imgW).toInt()
            val right = (0.80f * imgW).toInt()
            val top = (0.12f * imgH).toInt()
            val bottom = (0.88f * imgH).toInt()
            val cellW = ((right - left) / JEWEL_UI_SIGNATURE_COLUMNS).coerceAtLeast(1)
            val cellH = ((bottom - top) / JEWEL_UI_SIGNATURE_ROWS).coerceAtLeast(1)

            for (row in 0 until JEWEL_UI_SIGNATURE_ROWS) {
                for (column in 0 until JEWEL_UI_SIGNATURE_COLUMNS) {
                    var sumR = 0
                    var sumG = 0
                    var sumB = 0
                    var count = 0
                    val x0 = left + column * cellW
                    val y0 = top + row * cellH
                    val xStep = (cellW / 4).coerceAtLeast(1)
                    val yStep = (cellH / 4).coerceAtLeast(1)
                    var y = y0 + yStep / 2
                    while (y < min(imgH, y0 + cellH)) {
                        var x = x0 + xStep / 2
                        while (x < min(imgW, x0 + cellW)) {
                            val offset = y * rowStride + x * pixelStride
                            if (offset >= 0 && offset + 2 < bufLimit) {
                                sumR += buf.get(offset).toInt() and 0xFF
                                sumG += buf.get(offset + 1).toInt() and 0xFF
                                sumB += buf.get(offset + 2).toInt() and 0xFF
                                count++
                            }
                            x += xStep
                        }
                        y += yStep
                    }
                    if (count > 0) {
                        val red = sumR / count
                        val green = sumG / count
                        val blue = sumB / count
                        signature[row * JEWEL_UI_SIGNATURE_COLUMNS + column] =
                            (red shl 16) or (green shl 8) or blue
                    }
                }
            }
            return signature
        }

        private fun findTeleportButton(
            buf: java.nio.ByteBuffer,
            bufLimit: Int,
            rowStride: Int,
            pixelStride: Int,
            imgW: Int,
            imgH: Int
        ): Pair<Float, Float>? {
            val step = 3
            val x0 = (0.73f * imgW).toInt()
            val x1 = (0.96f * imgW).toInt()
            val y0 = (0.82f * imgH).toInt()
            val y1 = (0.93f * imgH).toInt()
            val diagnosticX0 = (0.74f * imgW).toInt()
            val diagnosticX1 = (0.94f * imgW).toInt()
            val diagnosticY0 = (0.83f * imgH).toInt()
            val diagnosticY1 = (0.92f * imgH).toInt()
            val columns = ((x1 - x0 + step - 1) / step).coerceAtLeast(1)
            val rows = ((y1 - y0 + step - 1) / step).coerceAtLeast(1)
            val green = BooleanArray(columns * rows)
            var greenSamples = 0
            var sampledPixels = 0

            for (row in 0 until rows) {
                val y = y0 + row * step
                if (y >= imgH) continue
                for (column in 0 until columns) {
                    val x = x0 + column * step
                    if (x >= imgW) continue
                    val offset = y * rowStride + x * pixelStride
                    if (offset >= 0 && offset + 2 < bufLimit) {
                        val red = buf.get(offset).toInt() and 0xFF
                        val greenValue = buf.get(offset + 1).toInt() and 0xFF
                        val blue = buf.get(offset + 2).toInt() and 0xFF
                        val isOliveGreen = greenValue >= 40 &&
                            greenValue >= red + 4 &&
                            greenValue >= blue + 6
                        green[row * columns + column] = isOliveGreen
                        if (x in diagnosticX0 until diagnosticX1 &&
                            y in diagnosticY0 until diagnosticY1
                        ) {
                            sampledPixels++
                            if (isOliveGreen) greenSamples++
                        }
                    }
                }
            }
            val greenRatio = if (sampledPixels > 0) {
                greenSamples.toFloat() / sampledPixels
            } else {
                0f
            }

            val visited = BooleanArray(green.size)
            val queue = IntArray(green.size)
            var bestArea = 0
            var bestLeft = 0
            var bestRight = 0
            var bestTop = 0
            var bestBottom = 0
            var rejectedArea = 0
            var rejectedWidthFrac = 0f
            var rejectedHeightFrac = 0f
            var rejectedAspect = 0f
            var rejectedFill = 0f
            var rejectedMinPixels = 0

            for (start in green.indices) {
                if (!green[start] || visited[start]) continue
                var head = 0
                var tail = 0
                queue[tail++] = start
                visited[start] = true
                var area = 0
                var left = columns
                var right = 0
                var top = rows
                var bottom = 0

                while (head < tail) {
                    val index = queue[head++]
                    val row = index / columns
                    val column = index % columns
                    area++
                    left = min(left, column)
                    right = max(right, column)
                    top = min(top, row)
                    bottom = max(bottom, row)

                    if (column > 0 && green[index - 1] && !visited[index - 1]) {
                        visited[index - 1] = true
                        queue[tail++] = index - 1
                    }
                    if (column + 1 < columns && green[index + 1] && !visited[index + 1]) {
                        visited[index + 1] = true
                        queue[tail++] = index + 1
                    }
                    if (row > 0 && green[index - columns] && !visited[index - columns]) {
                        visited[index - columns] = true
                        queue[tail++] = index - columns
                    }
                    if (row + 1 < rows && green[index + columns] && !visited[index + columns]) {
                        visited[index + columns] = true
                        queue[tail++] = index + columns
                    }
                }

                val componentW = right - left + 1
                val componentH = bottom - top + 1
                val componentWidthPx = componentW * step
                val componentHeightPx = componentH * step
                val widthFrac = componentWidthPx.toFloat() / imgW
                val heightFrac = componentHeightPx.toFloat() / imgH
                val aspectRatio = componentWidthPx.toFloat() / componentHeightPx.coerceAtLeast(1)
                val boundingArea = componentW * componentH
                val minComponentPixels = (green.size * 0.015f).toInt().coerceAtLeast(30)
                val fill = area.toFloat() / boundingArea
                val componentAccepted = widthFrac in 0.08f..0.23f &&
                    heightFrac in 0.018f..0.11f &&
                    aspectRatio in 1.8f..8.0f &&
                    area >= minComponentPixels &&
                    fill >= 0.12f
                if (componentAccepted && area > bestArea) {
                    bestArea = area
                    bestLeft = left
                    bestRight = right
                    bestTop = top
                    bestBottom = bottom
                } else if (!componentAccepted && area > rejectedArea) {
                    rejectedArea = area
                    rejectedWidthFrac = widthFrac
                    rejectedHeightFrac = heightFrac
                    rejectedAspect = aspectRatio
                    rejectedFill = fill
                    rejectedMinPixels = minComponentPixels
                }
            }

            val detected = if (bestArea == 0) {
                null
            } else {
                val centerX = x0 + ((bestLeft + bestRight) / 2f) * step
                val centerY = y0 + ((bestTop + bestBottom) / 2f) * step
                (centerX / imgW) to (centerY / imgH)
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastTeleportButtonDiagnosticAtMs >= 1_000L) {
                lastTeleportButtonDiagnosticAtMs = now
                Log.d(
                    TAG,
                    "[AUTO] JEWEL_TP_GREEN_RATIO box=0.74..0.94,0.83..0.92 " +
                        "ratio=$greenRatio samples=$greenSamples/$sampledPixels " +
                        "detected=${detected != null} center=${detected ?: "none"} " +
                        "img=${imgW}x$imgH bestArea=$bestArea " +
                        "rejected=(area=$rejectedArea w=$rejectedWidthFrac h=$rejectedHeightFrac " +
                        "aspect=$rejectedAspect fill=$rejectedFill minPx=$rejectedMinPixels)"
                )
            }
            return detected
        }
    }

    private data class SwipeSegment(
        val startX: Float,
        val endX: Float,
        val y: Float
    )

    private data class RoamStickSegment(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val angleDegrees: Int
    )

    // DESLIGADO por padrão (requisito obrigatório de segurança)
    @Volatile
    var mode: AutoMode = AutoMode.OFF
        private set

    @Volatile
    var jewelModeEnabled: Boolean = false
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

    @Volatile
    var arrowTimeoutSec: Int = (prefs?.getInt(PREF_KEY_ARROW_TIMEOUT_SEC, DEFAULT_ARROW_TIMEOUT_SEC)
        ?: DEFAULT_ARROW_TIMEOUT_SEC).coerceIn(MIN_ARROW_TIMEOUT_SEC, MAX_ARROW_TIMEOUT_SEC)
        private set

    private var thresholdIdx = 0

    // 1) Estado de prioridade máxima: Morte / Revive ("Retornar aqui" -> Fúria -> Lâmina -> Montaria)
    @Volatile
    private var reviveStep: ReviveStep = ReviveStep.NONE
    private var reviveDetectStreak: Int = 0
    private var reviveStepDeadlineMs: Long = 0L
    private var reviveRespawnClearStreak: Int = 0
    private var reviveTapSentAtMs: Long = 0L
    private var reviveTapRetries: Int = 0

    // 2) Estado de prioridade intermediária: Combate em aglomerado (hold renovável na "espada")
    @Volatile
    private var swarmHoldState: SwarmHoldState = SwarmHoldState.IDLE
    private var swarmEnterStreak: Int = 0
    private var swarmExitClearStreak: Int = 0
    private var swarmNextTargetProbeAtMs: Long = 0L
    private var swarmArrowSkipLogged: Boolean = false

    @Volatile
    private var swordHoldInFlight: Boolean = false

    @Volatile
    private var swordHoldKeepAlive: Boolean = false

    @Volatile
    private var swordHoldHeartbeatAtMs: Long = 0L

    @Volatile
    private var swordHoldStartedAtMs: Long = 0L

    @Volatile
    private var swarmHoldReentryAllowedAtMs: Long = 0L

    private var activeSwordX: Float = -1f
    private var activeSwordY: Float = -1f

    // 3) Estado normal: Ciclo de botões (Alvo -> Seta Verde)
    @Volatile
    private var targetState: TargetAttackState = TargetAttackState.CLICK_TARGET_BTN

    private var waitArrowDeadlineMs: Long = 0L
    private var normalRedTargetNoArrowStartedAtMs: Long = 0L
    private var normalNoArrowReturnCooldownUntilMs: Long = 0L
    private var waitArrowGoneStartedAtMs: Long = 0L
    private var lastArrowClickAtMs: Long = 0L
    private var arrowClickGraceUntilMs: Long = 0L
    private var arrowGoneStreak: Int = 0
    private var arrowAppearFailures: Int = 0
    private var noTargetAttempts: Int = 0
    private var noTargetStartedAtMs: Long = 0L
    private var noTargetCameraSwipeAttempted: Boolean = false
    private var cameraSwipesWithoutArrow: Int = 0
    private var nextCameraSwipeLeft: Boolean = true

    @Volatile
    private var gestureInFlight = false

    @Volatile
    private var roamStickInFlight = false

    @Volatile
    private var gestureStartedAtMs = 0L

    @Volatile
    private var lastCameraSwipeTimestampMs = 0L

    @Volatile
    private var cameraSettleUntilMs = 0L

    @Volatile
    private var roamStickReentryAllowedAtMs = 0L

    private var nextRoamStickAngleIndex = 0
    @Volatile
    private var postMoveBuffStep: PostMoveBuffStep = PostMoveBuffStep.NONE
    private var postMoveBuffOrigin: String = ""
    private var postMoveNextStep: PostMoveBuffStep = PostMoveBuffStep.NONE
    private var postMoveStepDeadlineMs: Long = 0L
    private var postMoveTapInFlight: Boolean = false
    private var fullMapVisibleReadings: Int = 0
    private var fullMapAbsentReadings: Int = 0
    private var lastFullMapFrameReadAtMs: Long = 0L
    @Volatile
    private var jewelTeleportStep: JewelTeleportStep = JewelTeleportStep.NONE
    private var jewelStepDeadlineMs: Long = 0L
    private var jewelUiBaseline: IntArray = intArrayOf()
    private var jewelUiCandidateSignature: IntArray = intArrayOf()
    private var jewelUiChangeStreak: Int = 0
    private var jewelTeleportSelectionStreak: Int = 0
    private var jewelTeleportPortalSignature: IntArray = intArrayOf()
    private var jewelTeleportConfirmCandidateSignature: IntArray = intArrayOf()
    private var jewelTeleportConfirmStreak: Int = 0
    private var jewelTeleportPortalClosedConfirmed: Boolean = false
    private var jewelTeleportClosedSignature: IntArray = intArrayOf()
    private var jewelTeleportResumeVerifyDeadlineMs: Long = 0L
    private var jewelLastFrameReadAtMs: Long = 0L
    private var jewelTeleportTapCandidates: Array<Pair<Float, Float>> = emptyArray()
    private var jewelTeleportTapAttemptIndex: Int = 0
    private var jewelTeleportRetryAtMs: Long = 0L
    private var jewelTapInFlight: Boolean = false
    private var jewelTeleportActiveTapX: Float = 0f
    private var jewelTeleportActiveTapY: Float = 0f
    private var jewelTeleportAbortContainmentActive: Boolean = false
    private var jewelTeleportAbortSignature: IntArray = intArrayOf()
    private var jewelTeleportAbortCandidateSignature: IntArray = intArrayOf()
    private var jewelTeleportAbortConfirmStreak: Int = 0
    private var jewelTeleportAbortLastFrameReadAtMs: Long = 0L
    private var jewelTeleportAbortStartedAtMs: Long = 0L
    private var jewelTeleportButtonStreak: Int = 0
    private var jewelTeleportButtonNewFrames: Int = 0
    private var jewelTeleportLastChangedCells: Int = -1
    private var jewelTapDispatchedAtMs: Long = 0L
    private var jewelWaitGestureLogAtMs: Long = 0L

    init {
        Log.i(TAG, "[AUTO] MODE=NORMAL")
    }

    @Volatile
    var tapCount: Int = 0
        private set

    @Volatile
    var lastTapSummary: String = "--"
        private set

    fun currentTargetStateName(): String {
        return when {
            postMoveBuffStep != PostMoveBuffStep.NONE -> "POST_MOVE:${postMoveBuffStep.name}"
            jewelTeleportStep != JewelTeleportStep.NONE -> "JEWEL:${jewelTeleportStep.name}"
            reviveStep != ReviveStep.NONE -> "REV:${reviveStep.name}"
            swarmHoldState != SwarmHoldState.IDLE -> "SWARM:${swarmHoldState.name}"
            else -> targetState.name
        }
    }

    /**
     * Indica ao loop de captura se o frame atual deve aguardar conclusão de um toque curto ou swipe.
     * Importante: NÃO pula captura durante o hold renovável da espada, permitindo monitorar "Retornar aqui"
     * e o fim do aglomerado em tempo real.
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
        return false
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

    @Synchronized
    fun setJewelModeEnabled(enabled: Boolean): Boolean {
        if (jewelModeEnabled == enabled) return jewelModeEnabled
        jewelModeEnabled = enabled
        normalRedTargetNoArrowStartedAtMs = 0L
        // Limpeza explícita ao alternar de modo (entrada no JOIA ou retorno ao NORMAL).
        clearJewelTeleportAbortContainment(if (enabled) "JEWEL_MODE_ENABLED" else "JEWEL_MODE_DISABLED")
        if (!enabled) {
            abortJewelTeleport("JEWEL_MODE_DISABLED")
            clearJewelTeleportAbortContainment("NORMAL_MODE_ENTERED")
            if (arrowTimeoutSec > MAX_ARROW_TIMEOUT_SEC) {
                setArrowTimeoutSec(MAX_ARROW_TIMEOUT_SEC, "JEWEL_MODE_DISABLED")
            }
        }
        Log.i(TAG, "[AUTO] MODE=${if (enabled) "JEWEL" else "NORMAL"}")
        return jewelModeEnabled
    }

    private fun setModeInternal(newMode: AutoMode, reason: String) {
        val prevMode = mode
        mode = newMode
        if (newMode != AutoMode.LIVE_SINGLE_TAP || reason == "VOLUME_DOWN_EMERGENCY") {
            clearJewelTeleportAbortContainment(reason)
            abortJewelTeleport(reason)
            abortPostMoveBuffSeq(reason)
        }
        if (prevMode != newMode || prevMode == AutoMode.LIVE_SINGLE_TAP || newMode != AutoMode.LIVE_SINGLE_TAP) {
            interruptRoamStickImmediate(reason)
            interruptSwordHoldImmediate(reason)
            resetReviveStateMachine(logAbort = prevMode == AutoMode.LIVE_SINGLE_TAP && reviveStep != ReviveStep.NONE, reason = reason)
            resetTargetStateMachine()
        }
        cameraSettleUntilMs = 0L
        roamStickReentryAllowedAtMs = 0L
        if (prevMode != newMode || reason == "VOLUME_DOWN_EMERGENCY") {
            Log.i(
                TAG,
                "[AUTO] mode=${newMode.name} action=MODE_CHANGE reason=$reason " +
                    "state=${targetState.name} arrowTimeoutSec=$arrowTimeoutSec a11y=${PocAccessibilityService.isActive()}"
            )
        }
    }

    private fun resetTargetStateMachine() {
        targetState = TargetAttackState.CLICK_TARGET_BTN
        waitArrowDeadlineMs = 0L
        normalRedTargetNoArrowStartedAtMs = 0L
        waitArrowGoneStartedAtMs = 0L
        lastArrowClickAtMs = 0L
        arrowClickGraceUntilMs = 0L
        arrowGoneStreak = 0
        arrowAppearFailures = 0
        cameraSwipesWithoutArrow = 0
        roamStickReentryAllowedAtMs = 0L
        resetNoTargetTracking()
    }

    private fun resetNoTargetTracking() {
        noTargetAttempts = 0
        noTargetStartedAtMs = 0L
        noTargetCameraSwipeAttempted = false
    }

    private fun resetJewelTeleportState() {
        jewelTeleportStep = JewelTeleportStep.NONE
        jewelStepDeadlineMs = 0L
        jewelUiBaseline = intArrayOf()
        jewelUiCandidateSignature = intArrayOf()
        jewelUiChangeStreak = 0
        jewelTeleportSelectionStreak = 0
        jewelTeleportPortalSignature = intArrayOf()
        jewelTeleportConfirmCandidateSignature = intArrayOf()
        jewelTeleportConfirmStreak = 0
        jewelTeleportPortalClosedConfirmed = false
        jewelTeleportClosedSignature = intArrayOf()
        jewelTeleportResumeVerifyDeadlineMs = 0L
        jewelLastFrameReadAtMs = 0L
        jewelTeleportTapCandidates = emptyArray()
        jewelTeleportTapAttemptIndex = 0
        jewelTeleportRetryAtMs = 0L
        jewelTeleportActiveTapX = 0f
        jewelTeleportActiveTapY = 0f
        jewelTeleportButtonStreak = 0
        jewelTeleportButtonNewFrames = 0
        jewelTeleportLastChangedCells = -1
        jewelTapDispatchedAtMs = 0L
        jewelWaitGestureLogAtMs = 0L
    }

    private fun resetPostMoveBuffState() {
        postMoveBuffStep = PostMoveBuffStep.NONE
        postMoveBuffOrigin = ""
        postMoveNextStep = PostMoveBuffStep.NONE
        postMoveStepDeadlineMs = 0L
        postMoveTapInFlight = false
        resetFullMapReadings()
    }

    private fun resetFullMapReadings() {
        fullMapVisibleReadings = 0
        fullMapAbsentReadings = 0
        lastFullMapFrameReadAtMs = 0L
    }

    private fun observeFullMapVisibility(roi: GreenArrowRoiResult): Boolean? {
        if (roi.isBlackFrame || roi.frameReadAtMs <= 0L ||
            roi.frameReadAtMs == lastFullMapFrameReadAtMs
        ) {
            return null
        }
        lastFullMapFrameReadAtMs = roi.frameReadAtMs
        if (roi.fullMapVisible) {
            fullMapVisibleReadings++
            fullMapAbsentReadings = 0
        } else {
            fullMapAbsentReadings++
            fullMapVisibleReadings = 0
        }
        return when {
            fullMapVisibleReadings >= FULL_MAP_DEBOUNCE_READINGS -> true
            fullMapAbsentReadings >= FULL_MAP_DEBOUNCE_READINGS -> false
            else -> null
        }
    }

    private fun abortPostMoveBuffSeq(reason: String) {
        if (postMoveBuffStep == PostMoveBuffStep.NONE) return
        Log.w(
            TAG,
            "[AUTO] POST_MOVE_BUFF_SEQ state=ABORT origem=$postMoveBuffOrigin " +
                "step=${postMoveBuffStep.name} reason=$reason"
        )
        resetPostMoveBuffState()
        interruptSwordHoldImmediate(reason)
        interruptRoamStickImmediate(reason)
        PocAccessibilityService.instance?.requestStopContinuousHold(reason)
        PocAccessibilityService.instance?.requestStopRoamStickGesture(reason)
        cameraSettleUntilMs = 0L
        resetTargetStateMachine()
    }

    private fun startPostMoveBuffSeq(
        origin: String,
        now: Long,
        step: PostMoveBuffStep,
        settleMs: Long = JEWEL_RESUME_WAIT_MS
    ) {
        resetPostMoveBuffState()
        postMoveBuffOrigin = origin
        postMoveBuffStep = step
        postMoveStepDeadlineMs = if (step == PostMoveBuffStep.WAIT_MOVE_SETTLE) {
            now + settleMs
        } else {
            0L
        }
        Log.i(TAG, "[AUTO] POST_MOVE_BUFF_SEQ (origem=$origin, includeBuff=true)")
    }

    private fun abortJewelTeleport(reason: String) {
        if (jewelTeleportStep == JewelTeleportStep.NONE) return
        Log.w(TAG, "[AUTO] MODO_JOIA_TELEPORT state=ABORT step=${jewelTeleportStep.name} reason=$reason")
        resetJewelTeleportState()
        swordHoldKeepAlive = false
        swarmEnterStreak = 0
        swarmExitClearStreak = 0
        swarmNextTargetProbeAtMs = 0L
        PocAccessibilityService.instance?.requestStopContinuousHold(reason)
        interruptRoamStickImmediate(reason)
        resetTargetStateMachine()
        cameraSettleUntilMs = 0L
    }

    private fun abortJewelTeleportNotClicked(reason: String) {
        beginJewelTeleportAbortContainment(reason)
        Log.w(TAG, "[AUTO] JEWEL_TP_ABORT_TELEPORT_NOT_CLICKED reason=$reason")
        abortJewelTeleport("TELEPORT_NOT_CLICKED_$reason")
    }

    private fun beginJewelTeleportAbortContainment(reason: String) {
        if (jewelTeleportStep !in setOf(
                JewelTeleportStep.WAIT_PORTAL_SCREEN,
                JewelTeleportStep.WAIT_JEWEL_TAP,
                JewelTeleportStep.WAIT_TELEPORT_BUTTON,
                JewelTeleportStep.WAIT_TELEPORT_TAP,
                JewelTeleportStep.WAIT_TELEPORT_CONFIRM,
                JewelTeleportStep.WAIT_RESUME
            )
        ) {
            return
        }
        val signatureSize = JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS
        val signature = when {
            jewelTeleportPortalSignature.size == signatureSize -> jewelTeleportPortalSignature
            jewelUiCandidateSignature.size == signatureSize -> jewelUiCandidateSignature
            jewelUiBaseline.size == signatureSize -> jewelUiBaseline
            else -> intArrayOf()
        }
        jewelTeleportAbortContainmentActive = true
        jewelTeleportAbortSignature = signature.copyOf()
        jewelTeleportAbortCandidateSignature = intArrayOf()
        jewelTeleportAbortConfirmStreak = 0
        jewelTeleportAbortLastFrameReadAtMs = jewelLastFrameReadAtMs
        jewelTeleportAbortStartedAtMs = SystemClock.elapsedRealtime()
        Log.w(
            TAG,
            "[AUTO] JEWEL_TP_ABORT_CONTAINMENT active=true reason=$reason " +
                "signatureValid=${signature.size == signatureSize}"
        )
    }

    private fun clearJewelTeleportAbortContainment(reason: String) {
        if (jewelTeleportAbortContainmentActive) {
            Log.i(TAG, "[AUTO] JEWEL_TP_ABORT_CONTAINMENT active=false reason=$reason")
        }
        jewelTeleportAbortContainmentActive = false
        jewelTeleportAbortSignature = intArrayOf()
        jewelTeleportAbortCandidateSignature = intArrayOf()
        jewelTeleportAbortConfirmStreak = 0
        jewelTeleportAbortLastFrameReadAtMs = 0L
        jewelTeleportAbortStartedAtMs = 0L
    }

    private fun interruptRoamStickImmediate(reason: String) {
        if (roamStickInFlight) {
            PocAccessibilityService.instance?.requestStopRoamStickGesture(reason)
        }
        resetNoTargetTracking()
    }

    private fun resetReviveStateMachine(logAbort: Boolean = false, reason: String = "RESET") {
        if (logAbort && reviveStep != ReviveStep.NONE) {
            Log.i(TAG, "[AUTO] REVIVE_SEQ step=ABORTED prevStep=${reviveStep.name} reason=$reason")
        }
        reviveStep = ReviveStep.NONE
        reviveDetectStreak = 0
        reviveStepDeadlineMs = 0L
        reviveRespawnClearStreak = 0
        reviveTapSentAtMs = 0L
        reviveTapRetries = 0
    }

    private fun interruptSwordHoldImmediate(reason: String) {
        val wasActive = swarmHoldState != SwarmHoldState.IDLE || swordHoldInFlight || swordHoldKeepAlive
        swordHoldKeepAlive = false
        swordHoldStartedAtMs = 0L
        swarmNextTargetProbeAtMs = 0L
        swarmEnterStreak = 0
        swarmExitClearStreak = 0
        PocAccessibilityService.instance?.requestStopContinuousHold(reason)
        if (wasActive) {
            val nextState = if (swordHoldInFlight) SwarmHoldState.RELEASING else SwarmHoldState.IDLE
            if (mode != AutoMode.LIVE_SINGLE_TAP) {
                swarmHoldState = SwarmHoldState.IDLE
            } else {
                swarmHoldState = nextState
            }
            Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=STOPPED reason=$reason inFlight=$swordHoldInFlight")
        } else {
            swarmHoldState = SwarmHoldState.IDLE
        }
    }

    @Synchronized
    fun cycleArrowTimeoutSec(): Int {
        val maxTimeout = if (jewelModeEnabled) MAX_JEWEL_ARROW_TIMEOUT_SEC else MAX_ARROW_TIMEOUT_SEC
        val next = if (arrowTimeoutSec >= maxTimeout) {
            MIN_ARROW_TIMEOUT_SEC
        } else {
            arrowTimeoutSec + 1
        }
        return setArrowTimeoutSec(next, "HUD_CYCLE")
    }

    @Synchronized
    fun setArrowTimeoutSec(newSec: Int, source: String = "CONFIG"): Int {
        val maxTimeout = if (jewelModeEnabled) MAX_JEWEL_ARROW_TIMEOUT_SEC else MAX_ARROW_TIMEOUT_SEC
        val clamped = newSec.coerceIn(MIN_ARROW_TIMEOUT_SEC, maxTimeout)
        arrowTimeoutSec = clamped
        prefs?.edit()?.putInt(PREF_KEY_ARROW_TIMEOUT_SEC, clamped)?.apply()
        if (mode == AutoMode.LIVE_SINGLE_TAP &&
            targetState == TargetAttackState.WAIT_ARROW_GONE &&
            waitArrowGoneStartedAtMs > 0L
        ) {
            waitArrowGoneStartedAtMs = SystemClock.elapsedRealtime()
        }
        Log.i(
            TAG,
            "[AUTO] mode=${mode.name} action=CONFIG reason=ARROW_TIMEOUT_${clamped}S source=$source state=${targetState.name}"
        )
        return clamped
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

    /**
     * Escolhe o primeiro candidato dentro da área útil do botão que NÃO esteja coberto pelo safeOverlay do HUD.
     */
    private fun resolveSafeTapPoint(
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF,
        candidates: Array<Pair<Float, Float>>
    ): Pair<Float, Float>? {
        val tapGuardRect = if (!overlayBoundsOnScreen.isEmpty) {
            RectF(
                overlayBoundsOnScreen.left - TAP_OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.top - TAP_OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.right + TAP_OVERLAY_PADDING_PX,
                overlayBoundsOnScreen.bottom + TAP_OVERLAY_PADDING_PX
            )
        } else null

        for ((fx, fy) in candidates) {
            val px = fx * screenW
            val py = fy * screenH
            if (tapGuardRect == null || !tapGuardRect.contains(px, py)) {
                return px to py
            }
        }
        return null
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
            interruptRoamStickImmediate("MODE_OFF")
            interruptSwordHoldImmediate("MODE_OFF")
            resetReviveStateMachine()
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

        // Modo DRY_RUN: pré-visualiza o ponto prioritário sem executar toques reais
        if (currentMode == AutoMode.DRY_RUN) {
            interruptRoamStickImmediate("DRY_RUN")
            interruptSwordHoldImmediate("DRY_RUN")
            resetReviveStateMachine()
            resetTargetStateMachine()
            if (roi.isBlackFrame) {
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
            val (previewX, previewY, dryReason) = when {
                roi.retornarAquiVisible -> Triple(
                    RETORNAR_AQUI_X_FRAC * screenW,
                    RETORNAR_AQUI_Y_FRAC * screenH,
                    "DRY_RETORNAR_AQUI"
                )
                roi.mobSwarmEnter -> Triple(
                    SWORD_BTN_X_FRAC * screenW,
                    SWORD_BTN_Y_FRAC * screenH,
                    "DRY_MOB_SWARM_ESPADA"
                )
                roi.greenArrowVisible -> Triple(
                    ATTACK_ARROW_X_FRAC * screenW,
                    ATTACK_ARROW_Y_FRAC * screenH,
                    "DRY_ARROW_VISIBLE"
                )
                else -> Triple(
                    TARGET_BTN_X_FRAC * screenW,
                    TARGET_BTN_Y_FRAC * screenH,
                    "DRY_TARGET_BTN"
                )
            }
            lastTapSummary = "DRY(${previewX.toInt()},${previewY.toInt()})"
            logTargetMode(targetState, roi, "mode=DRY_RUN reason=$dryReason")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = dryReason,
                crosshairState = CrosshairState.LOCKED_DRY,
                targetX = previewX,
                targetY = previewY,
                targetConf = if (roi.mobSwarmEnter) roi.mobSwarmRatio else roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = a11yActive
            )
        }

        // Modo LIVE_SINGLE_TAP: exige Acessibilidade ativa
        if (a11y == null) {
            abortJewelTeleport("A11Y_INACTIVE")
            interruptRoamStickImmediate("A11Y_INACTIVE")
            interruptSwordHoldImmediate("A11Y_INACTIVE")
            resetReviveStateMachine()
            resetTargetStateMachine()
            cameraSettleUntilMs = 0L
            logTargetMode(targetState, roi, "action=SKIP reason=ACCESSIBILITY_INACTIVE")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "ACCESSIBILITY_INACTIVE",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = TARGET_BTN_X_FRAC * screenW,
                targetY = TARGET_BTN_Y_FRAC * screenH,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = false
            )
        }

        // Pontos calibrados para paisagem; se o aparelho sair p/ retrato, encerra hold e pausa toques
        if (screenW < screenH) {
            abortJewelTeleport("WAIT_LANDSCAPE")
            interruptRoamStickImmediate("WAIT_LANDSCAPE")
            interruptSwordHoldImmediate("WAIT_LANDSCAPE")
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

        val now = SystemClock.elapsedRealtime()
        if (checkWatchdogs(now, a11y)) {
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "JEWEL_ABORT_WATCHDOG",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        if (postMoveBuffStep != PostMoveBuffStep.NONE && roi.retornarAquiVisible) {
            abortPostMoveBuffSeq("REVIVE_SEQ")
        }
        if (jewelTeleportStep != JewelTeleportStep.NONE && roi.retornarAquiVisible) {
            abortJewelTeleport("REVIVE_SEQ")
        }

        // Se não estivermos aguardando tela de carregamento pós-revive e o frame estiver preto, apenas aguarda
        if (roi.isBlackFrame && reviveStep != ReviveStep.WAIT_RESPAWN_LOAD &&
            postMoveBuffStep != PostMoveBuffStep.WAIT_MOVE_SETTLE &&
            postMoveBuffStep != PostMoveBuffStep.CHECK_NORMAL_RETURN_MAP &&
            postMoveBuffStep != PostMoveBuffStep.CLOSE_FULL_MAP &&
            postMoveBuffStep != PostMoveBuffStep.WAIT_FULL_MAP_CLOSE &&
            jewelTeleportStep != JewelTeleportStep.WAIT_JEWEL_TAP &&
            jewelTeleportStep != JewelTeleportStep.WAIT_TELEPORT_BUTTON &&
            jewelTeleportStep != JewelTeleportStep.WAIT_TELEPORT_TAP &&
            jewelTeleportStep != JewelTeleportStep.WAIT_TELEPORT_CONFIRM &&
            jewelTeleportStep != JewelTeleportStep.WAIT_RESUME
        ) {
            abortJewelTeleport("BLACK_FRAME")
            abortPostMoveBuffSeq("BLACK_FRAME")
            interruptRoamStickImmediate("BLACK_FRAME")
            interruptSwordHoldImmediate("BLACK_FRAME")
            logTargetMode(targetState, roi, "action=SKIP reason=BLACK_FRAME")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "BLACK_FRAME",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        // ==================== PRIORIDADE 1: MORTE / REVIVE ("Retornar aqui") ====================
        if (reviveStep == ReviveStep.NONE) {
            if (roi.retornarAquiVisible) {
                interruptRoamStickImmediate("REVIVE_SEQ")
                interruptSwordHoldImmediate("REVIVE_SEQ_DETECT")
                reviveDetectStreak += 1
                if (reviveDetectStreak >= REVIVE_DETECT_DEBOUNCE_READINGS) {
                    // Interrompe imediatamente ciclo normal e qualquer hold da espada
                    if (swarmHoldState != SwarmHoldState.IDLE || swordHoldInFlight || swordHoldKeepAlive) {
                        swordHoldKeepAlive = false
                        swordHoldStartedAtMs = 0L
                        swarmEnterStreak = 0
                        swarmExitClearStreak = 0
                        swarmHoldState = SwarmHoldState.IDLE
                        a11y.requestStopContinuousHold("DEATH_DETECTED")
                        Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=INTERRUPTED_BY_DEATH")
                    }
                    resetTargetStateMachine()
                    cameraSettleUntilMs = 0L

                    reviveDetectStreak = 0
                    reviveTapRetries = 0
                    reviveRespawnClearStreak = 0
                    reviveStep = ReviveStep.WAIT_5000MS_BEFORE_TAP
                    reviveStepDeadlineMs = now + REVIVE_PRE_TAP_WAIT_MS
                    Log.i(
                        TAG,
                        "[AUTO] REVIVE_SEQ step=DETECTED_WAIT_5000MS " +
                            "slate=${"%.2f".format(roi.retornarSlateRatio)} text=${"%.2f".format(roi.retornarTextRatio)}"
                    )
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_WAIT_5000MS",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = RETORNAR_AQUI_X_FRAC * screenW,
                        targetY = RETORNAR_AQUI_Y_FRAC * screenH,
                        targetConf = roi.retornarSlateRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    // No 1º frame suspeito de "Retornar aqui", evita iniciar novos cliques até confirmar no próximo tick
                    Log.i(
                        TAG,
                        "[AUTO] REVIVE_SEQ step=CONFIRM_DETECT_${reviveDetectStreak}_OF_$REVIVE_DETECT_DEBOUNCE_READINGS " +
                            "slate=${"%.2f".format(roi.retornarSlateRatio)}"
                    )
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_CONFIRM_${reviveDetectStreak}",
                        crosshairState = CrosshairState.HIDDEN,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
            } else {
                reviveDetectStreak = 0
            }
        }

        if (reviveStep != ReviveStep.NONE) {
            return evaluateReviveSequence(
                currentMode = currentMode,
                a11y = a11y,
                roi = roi,
                now = now,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )
        }

        if (postMoveBuffStep != PostMoveBuffStep.NONE) {
            return runPostMoveMountBuffSeq(
                currentMode = currentMode,
                a11y = a11y,
                roi = roi,
                now = now,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )
        }

        if (jewelTeleportStep != JewelTeleportStep.NONE) {
            return evaluateJewelTeleport(
                currentMode = currentMode,
                a11y = a11y,
                roi = roi,
                now = now,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )
        }

        if (jewelTeleportAbortContainmentActive) {
            if (jewelModeEnabled) {
                return evaluateJewelTeleportAbortContainment(currentMode, roi)
            }
            clearJewelTeleportAbortContainment("NORMAL_MODE_GATE")
        }

        val normalNoArrowReturnEligible =
            currentMode == AutoMode.LIVE_SINGLE_TAP &&
                !jewelModeEnabled &&
                jewelTeleportStep == JewelTeleportStep.NONE &&
                !jewelTeleportAbortContainmentActive &&
                reviveStep == ReviveStep.NONE &&
                postMoveBuffStep == PostMoveBuffStep.NONE
        if (!normalNoArrowReturnEligible) {
            normalRedTargetNoArrowStartedAtMs = 0L
        } else if (roi.greenArrowVisible) {
            normalRedTargetNoArrowStartedAtMs = 0L
        } else if (
            normalRedTargetNoArrowStartedAtMs > 0L &&
            targetState in setOf(TargetAttackState.CLICK_TARGET_BTN, TargetAttackState.WAIT_ARROW_APPEAR)
        ) {
            val elapsedMs = (now - normalRedTargetNoArrowStartedAtMs).coerceAtLeast(0L)
            if (elapsedMs >= NORMAL_NO_ARROW_RETURN_TIMEOUT_MS &&
                now >= normalNoArrowReturnCooldownUntilMs
            ) {
                normalRedTargetNoArrowStartedAtMs = 0L
                normalNoArrowReturnCooldownUntilMs = now + NORMAL_NO_ARROW_RETURN_COOLDOWN_MS
                Log.w(
                    TAG,
                    "[AUTO] NORMAL_RED_TARGET_NO_ARROW_TIMEOUT_RETURN_SCROLL elapsedMs=$elapsedMs"
                )
                interruptRoamStickImmediate("NORMAL_RED_TARGET_NO_ARROW_TIMEOUT")
                interruptSwordHoldImmediate("NORMAL_RED_TARGET_NO_ARROW_TIMEOUT")
                resetTargetStateMachine()
                startPostMoveBuffSeq(
                    origin = "NORMAL_RETURN",
                    now = now,
                    step = PostMoveBuffStep.NORMAL_RETURN_SCROLL_PREPARING
                )
                return runPostMoveMountBuffSeq(
                    currentMode = currentMode,
                    a11y = a11y,
                    roi = roi,
                    now = now,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen
                )
            }
        }

        // ==================== PRIORIDADE 2: COMBATE EM AGLOMERADO (HOLD NA ESPADA) ====================
        val swarmCandidate = roi.mobSwarmEnter ||
            swarmEnterStreak > 0 ||
            swarmHoldState != SwarmHoldState.IDLE ||
            swordHoldInFlight ||
            swordHoldKeepAlive ||
            a11y.isContinuousHoldRunning()
        val arrowRecentlyClicked = now < arrowClickGraceUntilMs
        val arrowFlowProtected = targetState == TargetAttackState.WAIT_ARROW_GONE || arrowRecentlyClicked
        val probeFoundNewArrow = swarmHoldState == SwarmHoldState.WAIT_PROBE_ARROW &&
            roi.greenArrowVisible &&
            !arrowFlowProtected
        val skipSwarmForArrow = (roi.greenArrowVisible || arrowFlowProtected) && !probeFoundNewArrow

        if (roi.mobSwarmEnter || swarmEnterStreak > 0 || swarmHoldState != SwarmHoldState.IDLE) {
            interruptRoamStickImmediate("MOB_SWARM_HOLD")
        }
        if (skipSwarmForArrow) {
            if (swarmCandidate || roi.greenArrowVisible) {
                stopSwarmForArrowActive(a11y)
            }
            if (swarmCandidate) {
                val reason = when {
                    roi.greenArrowVisible && arrowRecentlyClicked -> "ARROW_VISIBLE_AFTER_RECENT_CLICK"
                    roi.greenArrowVisible -> "ARROW_VISIBLE"
                    targetState == TargetAttackState.WAIT_ARROW_GONE -> "WAIT_ARROW_GONE"
                    else -> "ARROW_CLICK_GRACE"
                }
                if (!swarmArrowSkipLogged) {
                    Log.i(
                        TAG,
                        "[AUTO] SWARM_SKIP_ARROW_ACTIVE reason=$reason targetState=${targetState.name} " +
                            "graceRemainingMs=${(arrowClickGraceUntilMs - now).coerceAtLeast(0L)}"
                    )
                }
                swarmArrowSkipLogged = true
            } else {
                swarmArrowSkipLogged = false
            }

            if (arrowRecentlyClicked && targetState != TargetAttackState.WAIT_ARROW_GONE) {
                targetState = TargetAttackState.WAIT_ARROW_GONE
                waitArrowGoneStartedAtMs = lastArrowClickAtMs.takeIf { it > 0L } ?: now
                arrowGoneStreak = 0
            } else if (roi.greenArrowVisible &&
                !arrowRecentlyClicked &&
                targetState == TargetAttackState.CLICK_TARGET_BTN
            ) {
                targetState = TargetAttackState.CLICK_ATTACK_ARROW
            }
        } else {
            swarmArrowSkipLogged = false
        }

        if (!skipSwarmForArrow &&
            (swarmHoldState != SwarmHoldState.IDLE || roi.mobSwarmEnter || swarmEnterStreak > 0)
        ) {
            val swarmDecision = evaluateMobSwarmHold(
                currentMode = currentMode,
                a11y = a11y,
                roi = roi,
                now = now,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )
            if (swarmDecision != null) {
                return swarmDecision
            }
        }

        // ==================== PRIORIDADE 3: CICLO NORMAL (ALVO -> SETA VERDE) ====================
        if (gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning()) {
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

        if (now < roamStickReentryAllowedAtMs) {
            val remCooldown = (roamStickReentryAllowedAtMs - now).coerceAtLeast(0L)
            logTargetMode(targetState, roi, "action=SKIP reason=ROAM_REENTRY_${remCooldown}MS")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "ROAM_REENTRY_${remCooldown}MS",
                crosshairState = CrosshairState.HIDDEN,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val attackArrowPreviewX = ATTACK_ARROW_X_FRAC * screenW
        val attackArrowPreviewY = ATTACK_ARROW_Y_FRAC * screenH
        val targetBtnPreviewX = TARGET_BTN_X_FRAC * screenW
        val targetBtnPreviewY = TARGET_BTN_Y_FRAC * screenH

        return when (targetState) {
            TargetAttackState.CLICK_TARGET_BTN -> {
                executeClickTargetBtn(
                    currentMode = currentMode,
                    a11y = a11y,
                    roi = roi,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen
                )
            }

            TargetAttackState.WAIT_ARROW_APPEAR -> {
                if (roi.greenArrowVisible) {
                    arrowAppearFailures = 0
                    cameraSwipesWithoutArrow = 0
                    resetNoTargetTracking()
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
                        screenW = screenW,
                        screenH = screenH,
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
                        targetX = attackArrowPreviewX,
                        targetY = attackArrowPreviewY,
                        targetConf = roi.greenRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    arrowAppearFailures += 1
                    val failCount = arrowAppearFailures
                    noTargetAttempts += 1
                    if (noTargetStartedAtMs == 0L) {
                        noTargetStartedAtMs = now
                    }
                    targetState = TargetAttackState.CLICK_TARGET_BTN
                    logTargetMode(
                        state = TargetAttackState.WAIT_ARROW_APPEAR,
                        roi = roi,
                        extra = "event=TIMEOUT fail=$failCount/$ARROW_FAILS_BEFORE_SWIPE " +
                            "noTarget=$noTargetAttempts elapsed=${(now - noTargetStartedAtMs).coerceAtLeast(0L)}ms " +
                            "next=CLICK_TARGET_BTN"
                    )

                    val noTargetElapsedMs = (now - noTargetStartedAtMs).coerceAtLeast(0L)
                    val roamThresholdReached =
                        noTargetAttempts >= ROAM_STICK_AFTER_ATTEMPTS || noTargetElapsedMs >= ROAM_STICK_AFTER_MS
                    if (noTargetCameraSwipeAttempted && roamThresholdReached) {
                        // Roam muda a posição do personagem: libera novos giros de câmera depois.
                        cameraSwipesWithoutArrow = 0
                        val safeOverlay = buildSafeOverlayRect(overlayBoundsOnScreen)
                        tryDispatchRoamStick(
                            currentMode = currentMode,
                            a11y = a11y,
                            screenW = screenW,
                            screenH = screenH,
                            safeOverlay = safeOverlay,
                            attempts = noTargetAttempts,
                            elapsedMs = noTargetElapsedMs,
                            targetConf = roi.greenRatio
                        )?.let { return it }
                    }

                    if (failCount >= ARROW_FAILS_BEFORE_SWIPE &&
                        cameraSwipesWithoutArrow >= MAX_CAMERA_SWIPES_WITHOUT_ARROW
                    ) {
                        // Cap atingido: não gira de novo; volta a CLICK_TARGET_BTN para revalidar a seta.
                        arrowAppearFailures = 0
                        noTargetCameraSwipeAttempted = true
                        Log.w(
                            TAG,
                            "[AUTO] CAMERA_SWIPE_CAPPED swipes=$cameraSwipesWithoutArrow/" +
                                "$MAX_CAMERA_SWIPES_WITHOUT_ARROW next=REVALIDATE_ARROW"
                        )
                    } else if (failCount >= ARROW_FAILS_BEFORE_SWIPE) {
                        arrowAppearFailures = 0
                        val safeOverlay = buildSafeOverlayRect(overlayBoundsOnScreen)
                        noTargetCameraSwipeAttempted = true
                        cameraSwipesWithoutArrow += 1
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
                        targetX = targetBtnPreviewX,
                        targetY = targetBtnPreviewY,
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
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen
                )
            }

            TargetAttackState.WAIT_ARROW_GONE -> {
                if (roi.greenArrowVisible) {
                    arrowGoneStreak = 0
                    if (waitArrowGoneStartedAtMs <= 0L) {
                        waitArrowGoneStartedAtMs = now
                    }
                    val timeoutMaxSec = if (jewelModeEnabled) {
                        MAX_JEWEL_ARROW_TIMEOUT_SEC
                    } else {
                        MAX_ARROW_TIMEOUT_SEC
                    }
                    val timeoutSec = arrowTimeoutSec.coerceIn(MIN_ARROW_TIMEOUT_SEC, timeoutMaxSec)
                    val timeoutLimitMs = timeoutSec * 1000L
                    val elapsedMs = (now - waitArrowGoneStartedAtMs).coerceAtLeast(0L)

                    if (elapsedMs >= timeoutLimitMs) {
                        val modeName = if (jewelModeEnabled) "JEWEL" else "NORMAL"
                        Log.i(TAG, "[AUTO] STONE_TIMEOUT_ARROW_PERSIST (mode=$modeName)")
                        interruptRoamStickImmediate("STONE_TIMEOUT_ARROW_PERSIST")
                        interruptSwordHoldImmediate("STONE_TIMEOUT_ARROW_PERSIST")

                        if (jewelModeEnabled) {
                            startJewelTeleport(now)
                            return evaluateJewelTeleport(
                                currentMode = currentMode,
                                a11y = a11y,
                                roi = roi,
                                now = now,
                                screenW = screenW,
                                screenH = screenH,
                                overlayBoundsOnScreen = overlayBoundsOnScreen
                            )
                        }

                        resetTargetStateMachine()
                        startPostMoveBuffSeq(
                            origin = "NORMAL_RETURN",
                            now = now,
                            step = PostMoveBuffStep.NORMAL_RETURN_SCROLL_PREPARING
                        )
                        return runPostMoveMountBuffSeq(
                            currentMode = currentMode,
                            a11y = a11y,
                            roi = roi,
                            now = now,
                            screenW = screenW,
                            screenH = screenH,
                            overlayBoundsOnScreen = overlayBoundsOnScreen
                        )
                    } else {
                        logTargetMode(
                            state = TargetAttackState.WAIT_ARROW_GONE,
                            roi = roi,
                            extra = "monitoring=ATTACKING elapsedMs=$elapsedMs/${timeoutLimitMs}"
                        )
                        AutoDecision(
                            mode = currentMode,
                            action = "SKIP",
                            reason = "WAIT_ARROW_GONE_${elapsedMs / 1000L}S_OF_${timeoutSec}S",
                            crosshairState = CrosshairState.HIDDEN,
                            targetX = attackArrowPreviewX,
                            targetY = attackArrowPreviewY,
                            targetConf = roi.greenRatio,
                            tapCount = tapCount,
                            lastTapSummary = lastTapSummary,
                            a11yActive = true
                        )
                    }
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
                            targetX = attackArrowPreviewX,
                            targetY = attackArrowPreviewY,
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
                        waitArrowGoneStartedAtMs = 0L
                        arrowGoneStreak = 0
                        arrowAppearFailures = 0
                        targetState = TargetAttackState.CLICK_TARGET_BTN
                        executeClickTargetBtn(
                            currentMode = currentMode,
                            a11y = a11y,
                            roi = roi,
                            screenW = screenW,
                            screenH = screenH,
                            overlayBoundsOnScreen = overlayBoundsOnScreen
                        )
                    }
                }
            }
        }
    }

    private fun startJewelTeleport(now: Long) {
        val elapsedMs = (now - waitArrowGoneStartedAtMs).coerceAtLeast(0L)
        jewelTeleportStep = JewelTeleportStep.PREPARING
        jewelStepDeadlineMs = now + JEWEL_PREPARE_TIMEOUT_MS
        jewelUiBaseline = intArrayOf()
        jewelUiCandidateSignature = intArrayOf()
        jewelUiChangeStreak = 0
        jewelTeleportSelectionStreak = 0
        jewelTeleportPortalSignature = intArrayOf()
        jewelTeleportConfirmCandidateSignature = intArrayOf()
        jewelTeleportConfirmStreak = 0
        jewelTeleportPortalClosedConfirmed = false
        jewelTeleportClosedSignature = intArrayOf()
        jewelTeleportResumeVerifyDeadlineMs = 0L
        jewelLastFrameReadAtMs = 0L
        jewelTeleportTapCandidates = emptyArray()
        jewelTeleportTapAttemptIndex = 0
        jewelTeleportRetryAtMs = 0L
        jewelTeleportActiveTapX = 0f
        jewelTeleportActiveTapY = 0f
        jewelTeleportButtonStreak = 0
        jewelTeleportButtonNewFrames = 0
        jewelTeleportLastChangedCells = -1
        jewelTapDispatchedAtMs = 0L
        jewelWaitGestureLogAtMs = 0L
        interruptRoamStickImmediate("MODO_JOIA_TELEPORT")
        interruptSwordHoldImmediate("MODO_JOIA_TELEPORT")
        resetTargetStateMachine()
        Log.i(
            TAG,
            "[AUTO] JEWEL_MODE_TRIGGER state=MODO_JOIA_TELEPORT timeoutSec=$arrowTimeoutSec elapsedMs=$elapsedMs"
        )
    }

    private fun evaluateJewelTeleport(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        fun decision(reason: String): AutoDecision {
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = reason,
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        if (!jewelModeEnabled || currentMode != AutoMode.LIVE_SINGLE_TAP) {
            abortJewelTeleport("MODE_CHANGED")
            return decision("JEWEL_ABORT_MODE_CHANGED")
        }
        if (jewelTeleportStep == JewelTeleportStep.WAIT_TELEPORT_TAP &&
            jewelTapInFlight && now >= jewelStepDeadlineMs
        ) {
            Log.w(
                TAG,
                "[AUTO] JEWEL_TP_CALLBACK result=TIMEOUT " +
                    "attempt=${jewelTeleportTapAttemptIndex + 1}/${jewelTeleportTapCandidates.size} " +
                    "x=$jewelTeleportActiveTapX y=$jewelTeleportActiveTapY"
            )
            jewelTapInFlight = false
            gestureInFlight = false
            gestureStartedAtMs = 0L
            abortJewelTeleportNotClicked("GESTURE_CALLBACK_TIMEOUT")
            return decision("JEWEL_ABORT_GESTURE_CALLBACK_TIMEOUT")
        }
        if ((jewelTeleportStep == JewelTeleportStep.WAIT_RING_TAP ||
                jewelTeleportStep == JewelTeleportStep.WAIT_JEWEL_TAP) &&
            jewelTapInFlight && jewelTapDispatchedAtMs > 0L &&
            now - jewelTapDispatchedAtMs >= MAX_GESTURE_IN_FLIGHT_SAFETY_MS
        ) {
            val stuckStep = jewelTeleportStep
            Log.w(
                TAG,
                "[AUTO] JEWEL_TAP_CALLBACK result=TIMEOUT step=${stuckStep.name} " +
                    "dispatchAgeMs=${now - jewelTapDispatchedAtMs} gestureInFlight=$gestureInFlight " +
                    "gestureStartedAtMs=$gestureStartedAtMs"
            )
            jewelTapInFlight = false
            gestureInFlight = false
            gestureStartedAtMs = 0L
            jewelTapDispatchedAtMs = 0L
            if (stuckStep == JewelTeleportStep.WAIT_JEWEL_TAP) {
                abortJewelTeleportNotClicked("JEWEL_SELECT_CALLBACK_TIMEOUT")
            } else {
                abortJewelTeleport("RING_TAP_CALLBACK_TIMEOUT")
            }
            return decision("JEWEL_ABORT_${stuckStep.name}_CALLBACK_TIMEOUT")
        }
        if (jewelTeleportStep == JewelTeleportStep.WAIT_TELEPORT_CONFIRM &&
            now >= jewelStepDeadlineMs
        ) {
            val validSignature = roi.jewelUiSignature.size == jewelTeleportPortalSignature.size &&
                jewelTeleportPortalSignature.size == JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS
            val changedCells = if (validSignature) {
                countJewelUiChangedCells(jewelTeleportPortalSignature, roi.jewelUiSignature)
            } else {
                -1
            }
            val buttonStillPresent = isTeleportButtonPresent(roi)
            val portalStillVisible = buttonStillPresent ||
                (!roi.isBlackFrame && validSignature &&
                    changedCells < JEWEL_TELEPORT_CLOSE_MIN_CHANGED_CELLS)
            val timeoutReason = when {
                roi.isBlackFrame -> "BLACK_FRAME"
                buttonStillPresent -> "BUTTON_PRESENT"
                !validSignature -> "INVALID_SIGNATURE"
                changedCells < JEWEL_TELEPORT_CLOSE_MIN_CHANGED_CELLS -> "PORTAL_SIGNATURE_UNCHANGED"
                else -> "CLOSE_STATE_NOT_STABLE"
            }
            Log.w(
                TAG,
                "[AUTO] JEWEL_TP_CONFIRM_TIMEOUT reason=$timeoutReason " +
                    "changedCells=$changedCells buttonPresent=$buttonStillPresent " +
                    "attempt=${jewelTeleportTapAttemptIndex + 1}/${jewelTeleportTapCandidates.size}"
            )
            if (portalStillVisible && scheduleNextJewelTeleportTapRetry("PORTAL_CLOSE_NOT_CONFIRMED")) {
                return decision("JEWEL_RETRY_TELEPORT_TAP")
            }
            abortJewelTeleportNotClicked("PORTAL_CLOSE_NOT_CONFIRMED")
            return decision("JEWEL_ABORT_PORTAL_CLOSE_NOT_CONFIRMED")
        }
        if (now >= jewelStepDeadlineMs &&
            (jewelTeleportStep == JewelTeleportStep.PREPARING ||
                jewelTeleportStep == JewelTeleportStep.WAIT_PORTAL_SCREEN ||
                jewelTeleportStep == JewelTeleportStep.WAIT_TELEPORT_BUTTON)
        ) {
            val reason = when (jewelTeleportStep) {
                JewelTeleportStep.PREPARING -> "RELEASE_TIMEOUT"
                JewelTeleportStep.WAIT_PORTAL_SCREEN -> "PORTAL_NOT_OPEN"
                else -> "TELEPORT_NOT_CLICKED_BUTTON_TIMEOUT"
            }
            if (jewelTeleportStep == JewelTeleportStep.WAIT_TELEPORT_BUTTON) {
                Log.w(
                    TAG,
                    "[AUTO] JEWEL_TP_BUTTON_TIMEOUT lastChangedCells=$jewelTeleportLastChangedCells " +
                        "newFrames=$jewelTeleportButtonNewFrames selStreak=$jewelTeleportSelectionStreak " +
                        "btnStreak=$jewelTeleportButtonStreak btnEnabled=${roi.teleportButtonEnabled} " +
                        "btn=(${roi.teleportButtonXFrac},${roi.teleportButtonYFrac}) blackFrame=${roi.isBlackFrame}"
                )
                abortJewelTeleportNotClicked(reason)
            } else {
                abortJewelTeleport(reason)
            }
            return decision("JEWEL_ABORT_$reason")
        }

        if (roi.isBlackFrame &&
            (jewelTeleportStep == JewelTeleportStep.WAIT_JEWEL_TAP ||
                jewelTeleportStep == JewelTeleportStep.WAIT_TELEPORT_BUTTON)
        ) {
            return decision("JEWEL_WAIT_BLACK_FRAME_${jewelTeleportStep.name}")
        }

        val isNewJewelFrame = roi.frameReadAtMs > 0L &&
            roi.frameReadAtMs != jewelLastFrameReadAtMs
        if (isNewJewelFrame) jewelLastFrameReadAtMs = roi.frameReadAtMs

        return when (jewelTeleportStep) {
            JewelTeleportStep.PREPARING -> {
                interruptRoamStickImmediate("MODO_JOIA_TELEPORT")
                interruptSwordHoldImmediate("MODO_JOIA_TELEPORT")
                if (gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning() || roamStickInFlight) {
                    decision("JEWEL_WAIT_RELEASE")
                } else if (roi.jewelUiSignature.size != JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS) {
                    decision("JEWEL_WAIT_VISION")
                } else {
                    swarmHoldState = SwarmHoldState.IDLE
                    swordHoldStartedAtMs = 0L
                    jewelUiBaseline = roi.jewelUiSignature.copyOf()
                    return dispatchJewelTap(
                        step = JewelTeleportStep.WAIT_RING_TAP,
                        label = "JEWEL_RING_TAP",
                        candidates = JEWEL_RING_CANDIDATES,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen,
                        a11y = a11y,
                        roi = roi
                    )
                }
            }

            JewelTeleportStep.WAIT_RING_TAP,
            JewelTeleportStep.WAIT_JEWEL_TAP,
            JewelTeleportStep.WAIT_TELEPORT_TAP -> {
                if (jewelTapInFlight) {
                    if (now - jewelWaitGestureLogAtMs >= 1_000L) {
                        jewelWaitGestureLogAtMs = now
                        Log.i(
                            TAG,
                            "[AUTO] JEWEL_WAIT_GESTURE step=${jewelTeleportStep.name} " +
                                "jewelTapInFlight=$jewelTapInFlight gestureInFlight=$gestureInFlight " +
                                "gestureStartedAtMs=$gestureStartedAtMs " +
                                "dispatchAgeMs=${if (jewelTapDispatchedAtMs > 0L) now - jewelTapDispatchedAtMs else -1L}"
                        )
                    }
                    decision("JEWEL_WAIT_GESTURE")
                } else {
                    if (jewelTeleportStep == JewelTeleportStep.WAIT_JEWEL_TAP) {
                        abortJewelTeleportNotClicked("JEWEL_SELECT_CALLBACK_MISSING")
                    } else {
                        abortJewelTeleport("TAP_CALLBACK_MISSING")
                    }
                    decision("JEWEL_ABORT_TAP_CALLBACK_MISSING")
                }
            }

            JewelTeleportStep.WAIT_PORTAL_SCREEN -> {
                val validSignature =
                    roi.jewelUiSignature.size == JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS &&
                        jewelUiBaseline.size == roi.jewelUiSignature.size
                val changedFromBaseline = validSignature &&
                    hasJewelUiChanged(jewelUiBaseline, roi.jewelUiSignature)
                if (!changedFromBaseline) {
                    jewelUiChangeStreak = 0
                    jewelUiCandidateSignature = intArrayOf()
                } else {
                    val candidateStable = jewelUiCandidateSignature.size == roi.jewelUiSignature.size &&
                        !hasJewelUiChanged(jewelUiCandidateSignature, roi.jewelUiSignature)
                    jewelUiChangeStreak = if (candidateStable) jewelUiChangeStreak + 1 else 1
                    jewelUiCandidateSignature = roi.jewelUiSignature.copyOf()
                }
                if (jewelUiChangeStreak >= JEWEL_UI_CHANGE_CONFIRM_READINGS) {
                    jewelUiBaseline = roi.jewelUiSignature.copyOf()
                    jewelUiCandidateSignature = intArrayOf()
                    jewelUiChangeStreak = 0
                    dispatchJewelTap(
                        step = JewelTeleportStep.WAIT_JEWEL_TAP,
                        label = "JEWEL_SELECT_TAP",
                        candidates = JEWEL_SELECT_CANDIDATES,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen,
                        a11y = a11y,
                        roi = roi
                    )
                } else {
                    decision("JEWEL_WAIT_PORTAL_SCREEN")
                }
            }

            JewelTeleportStep.WAIT_TELEPORT_BUTTON -> {
                if (now < jewelTeleportRetryAtMs) {
                    decision("JEWEL_WAIT_TELEPORT_RETRY")
                } else {
                    jewelTeleportRetryAtMs = 0L
                    val selectionChanged = roi.jewelUiSignature.size == jewelUiBaseline.size &&
                        jewelUiBaseline.isNotEmpty() &&
                        hasJewelUiChanged(jewelUiBaseline, roi.jewelUiSignature)
                    if (isNewJewelFrame && selectionChanged) {
                        val candidateStable = jewelUiCandidateSignature.size == roi.jewelUiSignature.size &&
                            !hasJewelUiChanged(jewelUiCandidateSignature, roi.jewelUiSignature)
                        jewelTeleportSelectionStreak =
                            if (candidateStable) jewelTeleportSelectionStreak + 1 else 1
                        jewelUiCandidateSignature = roi.jewelUiSignature.copyOf()
                    } else if (isNewJewelFrame) {
                        jewelTeleportSelectionStreak = 0
                        jewelUiCandidateSignature = intArrayOf()
                    }
                    val buttonPresent = isTeleportButtonPresent(roi)
                    if (isNewJewelFrame) {
                        jewelTeleportButtonNewFrames++
                        jewelTeleportButtonStreak = if (buttonPresent) jewelTeleportButtonStreak + 1 else 0
                        jewelTeleportLastChangedCells =
                            if (jewelUiBaseline.isNotEmpty() && roi.jewelUiSignature.size == jewelUiBaseline.size) {
                                countJewelUiChangedCells(jewelUiBaseline, roi.jewelUiSignature)
                            } else {
                                -1
                            }
                        Log.i(
                            TAG,
                            "[AUTO] JEWEL_TP_WAIT_BUTTON changedCells=$jewelTeleportLastChangedCells " +
                                "selStreak=$jewelTeleportSelectionStreak btnStreak=$jewelTeleportButtonStreak " +
                                "isNewFrame=$isNewJewelFrame btn=${roi.teleportButtonEnabled}@" +
                                "(${roi.teleportButtonXFrac},${roi.teleportButtonYFrac}) btnInArea=$buttonPresent " +
                                "frames=$jewelTeleportButtonNewFrames " +
                                "deadlineRemMs=${(jewelStepDeadlineMs - now).coerceAtLeast(0L)}"
                        )
                    }
                    val releasedBySelection =
                        jewelTeleportSelectionStreak >= JEWEL_UI_CHANGE_CONFIRM_READINGS
                    val releasedByButton =
                        jewelTeleportButtonStreak >= JEWEL_TP_BUTTON_CONFIRM_READINGS
                    if (releasedBySelection || releasedByButton) {
                        if (jewelTeleportTapCandidates.isEmpty()) {
                            Log.i(
                                TAG,
                                "[AUTO] JEWEL_TP_RELEASE bySelection=$releasedBySelection " +
                                    "byButton=$releasedByButton changedCells=$jewelTeleportLastChangedCells " +
                                    "btnStreak=$jewelTeleportButtonStreak"
                            )
                            val detectedButtonIsInExpectedArea =
                                roi.teleportButtonXFrac in 0.73f..0.96f &&
                                    roi.teleportButtonYFrac in 0.82f..0.93f
                            val detectedButton: Array<Pair<Float, Float>> =
                                if (roi.teleportButtonEnabled && detectedButtonIsInExpectedArea) {
                                    arrayOf(roi.teleportButtonXFrac to roi.teleportButtonYFrac)
                                } else {
                                    emptyArray()
                                }
                            jewelTeleportTapCandidates =
                                (detectedButton + JEWEL_TELEPORT_CANDIDATES).distinct().toTypedArray()
                            jewelTeleportTapAttemptIndex = 0
                            jewelTeleportPortalSignature = roi.jewelUiSignature.copyOf()
                            jewelTeleportConfirmCandidateSignature = intArrayOf()
                            jewelTeleportConfirmStreak = 0
                        }
                        dispatchNextJewelTeleportTap(
                            currentMode = currentMode,
                            a11y = a11y,
                            roi = roi,
                            screenW = screenW,
                            screenH = screenH,
                            overlayBoundsOnScreen = overlayBoundsOnScreen
                        )
                    } else {
                        decision("JEWEL_WAIT_TELEPORT_ENABLED")
                    }
                }
            }

            JewelTeleportStep.WAIT_TELEPORT_CONFIRM -> {
                val validSignature =
                    roi.jewelUiSignature.size == JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS &&
                        jewelTeleportPortalSignature.size == roi.jewelUiSignature.size
                val changedCells = if (validSignature) {
                    countJewelUiChangedCells(jewelTeleportPortalSignature, roi.jewelUiSignature)
                } else {
                    -1
                }
                val buttonPresent = isTeleportButtonPresent(roi)
                val changedEnough = validSignature &&
                    changedCells >= JEWEL_TELEPORT_CLOSE_MIN_CHANGED_CELLS
                val stableDelta = if (
                    jewelTeleportConfirmCandidateSignature.size == roi.jewelUiSignature.size &&
                    validSignature
                ) {
                    countJewelUiChangedCells(
                        jewelTeleportConfirmCandidateSignature,
                        roi.jewelUiSignature
                    )
                } else {
                    -1
                }
                val stableAgainstPrevious =
                    stableDelta in 0..JEWEL_TELEPORT_CLOSE_MAX_STABLE_CHANGED_CELLS
                var readingReason = "NO_NEW_FRAME"
                if (isNewJewelFrame) {
                    readingReason = when {
                        roi.isBlackFrame -> "BLACK_FRAME"
                        !validSignature -> "INVALID_SIGNATURE"
                        !changedEnough -> "PORTAL_SIGNATURE_NOT_CHANGED"
                        buttonPresent -> "TELEPORT_BUTTON_STILL_PRESENT"
                        jewelTeleportConfirmCandidateSignature.size != roi.jewelUiSignature.size -> {
                            jewelTeleportConfirmStreak = 1
                            jewelTeleportConfirmCandidateSignature = roi.jewelUiSignature.copyOf()
                            "EXIT_CANDIDATE_STARTED"
                        }
                        stableAgainstPrevious -> {
                            jewelTeleportConfirmStreak += 1
                            jewelTeleportConfirmCandidateSignature = roi.jewelUiSignature.copyOf()
                            "EXIT_STATE_STABLE"
                        }
                        else -> {
                            jewelTeleportConfirmStreak = 1
                            jewelTeleportConfirmCandidateSignature = roi.jewelUiSignature.copyOf()
                            "EXIT_STATE_CHANGED_RESET"
                        }
                    }
                    if (readingReason == "BLACK_FRAME" ||
                        readingReason == "INVALID_SIGNATURE" ||
                        readingReason == "PORTAL_SIGNATURE_NOT_CHANGED" ||
                        readingReason == "TELEPORT_BUTTON_STILL_PRESENT"
                    ) {
                        jewelTeleportConfirmStreak = 0
                        jewelTeleportConfirmCandidateSignature = intArrayOf()
                    }
                    Log.i(
                        TAG,
                        "[AUTO] JEWEL_TP_CONFIRM_READING reason=$readingReason " +
                            "changedCells=$changedCells stableDelta=$stableDelta " +
                            "buttonPresent=$buttonPresent streak=$jewelTeleportConfirmStreak"
                    )
                }
                if (jewelTeleportConfirmStreak >= JEWEL_TELEPORT_CLOSE_CONFIRM_READINGS &&
                    !roi.isBlackFrame && validSignature && changedEnough && !buttonPresent
                ) {
                    jewelTeleportPortalClosedConfirmed = true
                    jewelTeleportClosedSignature = roi.jewelUiSignature.copyOf()
                    jewelTeleportStep = JewelTeleportStep.WAIT_RESUME
                    jewelStepDeadlineMs = now + JEWEL_RESUME_WAIT_MS
                    jewelTeleportResumeVerifyDeadlineMs =
                        jewelStepDeadlineMs + JEWEL_RESUME_VERIFY_TIMEOUT_MS
                    Log.i(
                        TAG,
                        "[AUTO] JEWEL_TP_PORTAL_CLOSED confirmed=true " +
                            "changedCells=$changedCells stableDelta=$stableDelta " +
                            "buttonPresent=$buttonPresent"
                    )
                    decision("JEWEL_WAIT_RESUME")
                } else {
                    decision("JEWEL_WAIT_TELEPORT_CONFIRM")
                }
            }

            JewelTeleportStep.WAIT_RESUME -> {
                if (!jewelTeleportPortalClosedConfirmed ||
                    jewelTeleportClosedSignature.size != JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS
                ) {
                    Log.w(TAG, "[AUTO] JEWEL_TP_RESUME_RECHECK reason=NO_CLOSE_CONFIRMATION")
                    abortJewelTeleportNotClicked("RESUME_WITHOUT_CLOSE_CONFIRMATION")
                    decision("JEWEL_ABORT_RESUME_WITHOUT_CLOSE_CONFIRMATION")
                } else if (now < jewelStepDeadlineMs) {
                    decision("JEWEL_WAIT_RESUME_${(jewelStepDeadlineMs - now).coerceAtLeast(0L)}MS")
                } else if (now >= jewelTeleportResumeVerifyDeadlineMs) {
                    Log.w(TAG, "[AUTO] JEWEL_TP_RESUME_RECHECK reason=TIMEOUT")
                    abortJewelTeleportNotClicked("RESUME_CLOSE_RECHECK_TIMEOUT")
                    decision("JEWEL_ABORT_RESUME_CLOSE_RECHECK_TIMEOUT")
                } else if (!isNewJewelFrame) {
                    decision("JEWEL_WAIT_RESUME_NEW_FRAME")
                } else if (roi.isBlackFrame ||
                    roi.jewelUiSignature.size != JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS
                ) {
                    val reason = if (roi.isBlackFrame) "BLACK_FRAME" else "INVALID_SIGNATURE"
                    Log.i(TAG, "[AUTO] JEWEL_TP_RESUME_RECHECK reason=$reason")
                    decision("JEWEL_WAIT_RESUME_VALID_FRAME")
                } else {
                    val changedFromPortal = countJewelUiChangedCells(
                        jewelTeleportPortalSignature,
                        roi.jewelUiSignature
                    )
                    val deltaFromConfirmed = countJewelUiChangedCells(
                        jewelTeleportClosedSignature,
                        roi.jewelUiSignature
                    )
                    val buttonPresent = isTeleportButtonPresent(roi)
                    val recheckValid = changedFromPortal >= JEWEL_TELEPORT_CLOSE_MIN_CHANGED_CELLS &&
                        deltaFromConfirmed <= JEWEL_TELEPORT_CLOSE_MAX_STABLE_CHANGED_CELLS &&
                        !buttonPresent
                    val reason = when {
                        buttonPresent -> "TELEPORT_BUTTON_STILL_PRESENT"
                        changedFromPortal < JEWEL_TELEPORT_CLOSE_MIN_CHANGED_CELLS ->
                            "PORTAL_SIGNATURE_RETURNED"
                        deltaFromConfirmed > JEWEL_TELEPORT_CLOSE_MAX_STABLE_CHANGED_CELLS ->
                            "CLOSED_STATE_UNSTABLE"
                        else -> "CLOSED_STATE_RECONFIRMED"
                    }
                    Log.i(
                        TAG,
                        "[AUTO] JEWEL_TP_RESUME_RECHECK reason=$reason " +
                            "changedCells=$changedFromPortal stableDelta=$deltaFromConfirmed " +
                            "buttonPresent=$buttonPresent"
                    )
                    if (!recheckValid) {
                        abortJewelTeleportNotClicked("RESUME_CLOSE_RECHECK_FAILED")
                        decision("JEWEL_ABORT_RESUME_CLOSE_RECHECK_FAILED")
                    } else {
                        resetJewelTeleportState()
                        startPostMoveBuffSeq(
                            origin = "JEWEL_TP",
                            now = now,
                            step = PostMoveBuffStep.WAIT_MOVE_SETTLE,
                            settleMs = 0L
                        )
                        runPostMoveMountBuffSeq(
                            currentMode = currentMode,
                            a11y = a11y,
                            roi = roi,
                            now = now,
                            screenW = screenW,
                            screenH = screenH,
                            overlayBoundsOnScreen = overlayBoundsOnScreen
                        )
                    }
                }
            }

            JewelTeleportStep.NONE -> decision("JEWEL_IDLE")
        }
    }

    private fun evaluateJewelTeleportAbortContainment(
        currentMode: AutoMode,
        roi: GreenArrowRoiResult
    ): AutoDecision {
        fun decision(reason: String): AutoDecision {
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = reason,
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = PocAccessibilityService.isActive()
            )
        }

        val containmentNow = SystemClock.elapsedRealtime()
        if (jewelTeleportAbortStartedAtMs > 0L &&
            containmentNow - jewelTeleportAbortStartedAtMs >= JEWEL_TP_ABORT_CONTAINMENT_TIMEOUT_MS
        ) {
            Log.w(
                TAG,
                "[AUTO] JEWEL_TP_ABORT_CONTAINMENT_TIMEOUT " +
                    "elapsedMs=${containmentNow - jewelTeleportAbortStartedAtMs} " +
                    "buttonPresent=${isTeleportButtonPresent(roi)} streak=$jewelTeleportAbortConfirmStreak " +
                    "blackFrame=${roi.isBlackFrame} next=RESUME_CYCLE"
            )
            clearJewelTeleportAbortContainment("TIMEOUT")
            return decision("JEWEL_ABORT_CONTAINMENT_TIMEOUT")
        }

        if (roi.isBlackFrame || roi.frameReadAtMs <= 0L ||
            roi.frameReadAtMs == jewelTeleportAbortLastFrameReadAtMs
        ) {
            return decision("JEWEL_ABORT_CONTAINMENT_WAIT_FRAME")
        }
        jewelTeleportAbortLastFrameReadAtMs = roi.frameReadAtMs

        val signatureSize = JEWEL_UI_SIGNATURE_COLUMNS * JEWEL_UI_SIGNATURE_ROWS
        if (jewelTeleportAbortSignature.size != signatureSize ||
            roi.jewelUiSignature.size != signatureSize
        ) {
            Log.i(TAG, "[AUTO] JEWEL_TP_ABORT_HOLD reason=INVALID_SIGNATURE")
            return decision("JEWEL_ABORT_CONTAINMENT_WAIT_SIGNATURE")
        }

        val changedFromPortal = countJewelUiChangedCells(
            jewelTeleportAbortSignature,
            roi.jewelUiSignature
        )
        val buttonPresent = isTeleportButtonPresent(roi)
        val stableDelta = if (jewelTeleportAbortCandidateSignature.size == signatureSize) {
            countJewelUiChangedCells(
                jewelTeleportAbortCandidateSignature,
                roi.jewelUiSignature
            )
        } else {
            -1
        }
        val exitedPortal = changedFromPortal >= JEWEL_TELEPORT_CLOSE_MIN_CHANGED_CELLS &&
            !buttonPresent
        val stableAgainstPrevious =
            stableDelta in 0..JEWEL_TELEPORT_CLOSE_MAX_STABLE_CHANGED_CELLS

        val reason = when {
            buttonPresent -> "TELEPORT_BUTTON_PRESENT"
            !exitedPortal -> "PORTAL_SIGNATURE_UNCHANGED"
            jewelTeleportAbortCandidateSignature.size != signatureSize -> {
                jewelTeleportAbortConfirmStreak = 1
                jewelTeleportAbortCandidateSignature = roi.jewelUiSignature.copyOf()
                "EXIT_CANDIDATE_STARTED"
            }
            stableAgainstPrevious -> {
                jewelTeleportAbortConfirmStreak++
                jewelTeleportAbortCandidateSignature = roi.jewelUiSignature.copyOf()
                "EXIT_STATE_STABLE"
            }
            else -> {
                jewelTeleportAbortConfirmStreak = 1
                jewelTeleportAbortCandidateSignature = roi.jewelUiSignature.copyOf()
                "EXIT_STATE_CHANGED_RESET"
            }
        }
        if (!exitedPortal || buttonPresent) {
            jewelTeleportAbortConfirmStreak = 0
            jewelTeleportAbortCandidateSignature = intArrayOf()
        }
        Log.i(
            TAG,
            "[AUTO] JEWEL_TP_ABORT_HOLD reason=$reason changedCells=$changedFromPortal " +
                "stableDelta=$stableDelta buttonPresent=$buttonPresent " +
                "streak=$jewelTeleportAbortConfirmStreak"
        )

        if (jewelTeleportAbortConfirmStreak >= JEWEL_TELEPORT_CLOSE_CONFIRM_READINGS) {
            clearJewelTeleportAbortContainment("PORTAL_EXIT_CONFIRMED")
            return decision("JEWEL_ABORT_CONTAINMENT_EXIT_CONFIRMED")
        }
        return decision("JEWEL_ABORT_CONTAINMENT_WAIT_PORTAL_EXIT")
    }

    private fun dispatchNextJewelTeleportTap(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        while (jewelTeleportTapAttemptIndex < jewelTeleportTapCandidates.size) {
            val candidate = jewelTeleportTapCandidates[jewelTeleportTapAttemptIndex]
            val safePoint = resolveSafeTapPoint(
                screenW,
                screenH,
                overlayBoundsOnScreen,
                arrayOf(candidate)
            )
            if (safePoint == null) {
                Log.w(
                    TAG,
                    "[AUTO] JEWEL_TP_CANDIDATE_BLOCKED " +
                        "attempt=${jewelTeleportTapAttemptIndex + 1}/${jewelTeleportTapCandidates.size} " +
                        "candidateFrac=(${candidate.first},${candidate.second}) x=BLOCKED y=BLOCKED " +
                        "reason=HUD_OVER overlay=${overlayBoundsOnScreen.toShortString()} " +
                        "pad=$TAP_OVERLAY_PADDING_PX screen=${screenW}x$screenH"
                )
                jewelTeleportTapAttemptIndex++
                continue
            }
            jewelTeleportRetryAtMs = 0L
            return dispatchJewelTap(
                step = JewelTeleportStep.WAIT_TELEPORT_TAP,
                label = "JEWEL_TP_TAP",
                candidates = arrayOf(candidate),
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen,
                a11y = a11y,
                roi = roi
            )
        }

        abortJewelTeleportNotClicked("NO_SAFE_TELEPORT_CANDIDATE")
        return AutoDecision(
            mode = currentMode,
            action = "SKIP",
            reason = "JEWEL_TP_ABORT_NO_SAFE_CANDIDATE",
            crosshairState = CrosshairState.HIDDEN,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    private fun scheduleNextJewelTeleportTapRetry(reason: String): Boolean {
        val nextIndex = jewelTeleportTapAttemptIndex + 1
        if (nextIndex >= jewelTeleportTapCandidates.size) return false

        jewelTeleportTapAttemptIndex = nextIndex
        jewelTeleportStep = JewelTeleportStep.WAIT_TELEPORT_BUTTON
        val now = SystemClock.elapsedRealtime()
        jewelTeleportRetryAtMs = now + JEWEL_TELEPORT_RETRY_DELAY_MS
        jewelStepDeadlineMs = now + JEWEL_TELEPORT_TIMEOUT_MS
        jewelTeleportSelectionStreak = JEWEL_UI_CHANGE_CONFIRM_READINGS
        Log.w(
            TAG,
            "[AUTO] JEWEL_TP_RETRY_TELEPORT " +
                "attempt=${jewelTeleportTapAttemptIndex + 1}/${jewelTeleportTapCandidates.size} reason=$reason"
        )
        return true
    }

    private fun dispatchJewelTap(
        step: JewelTeleportStep,
        label: String,
        candidates: Array<Pair<Float, Float>>,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult
    ): AutoDecision {
        val safePoint = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, candidates)
        val teleportAttemptIndex =
            if (step == JewelTeleportStep.WAIT_TELEPORT_TAP) jewelTeleportTapAttemptIndex + 1 else null
        val teleportCandidate = candidates.firstOrNull()
        if (safePoint == null) {
            if (teleportAttemptIndex != null) {
                Log.w(
                    TAG,
                    "[AUTO] JEWEL_TP_DISPATCH attempt=$teleportAttemptIndex/" +
                        "${jewelTeleportTapCandidates.size} " +
                        "candidateFrac=${teleportCandidate?.first},${teleportCandidate?.second} " +
                        "x=BLOCKED y=BLOCKED dispatchAccepted=false reason=HUD_OVER_BUTTON"
                )
            }
            val retryScheduled = step == JewelTeleportStep.WAIT_TELEPORT_TAP &&
                scheduleNextJewelTeleportTapRetry("HUD_OVER_BUTTON")
            if (step == JewelTeleportStep.WAIT_TELEPORT_TAP && !retryScheduled) {
                abortJewelTeleportNotClicked("HUD_OVER_BUTTON")
            } else if (step == JewelTeleportStep.WAIT_JEWEL_TAP) {
                abortJewelTeleportNotClicked("HUD_OVER_${label}")
            } else if (step != JewelTeleportStep.WAIT_TELEPORT_TAP) {
                abortJewelTeleport("HUD_OVER_${label}")
            }
            return AutoDecision(
                mode = mode,
                action = "SKIP",
                reason = if (retryScheduled) "JEWEL_RETRY_TELEPORT_TAP" else "JEWEL_ABORT_HUD_OVER_${label}",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val (x, y) = safePoint
        val now = SystemClock.elapsedRealtime()
        jewelTeleportStep = step
        jewelTapInFlight = true
        gestureInFlight = true
        gestureStartedAtMs = now
        jewelTapDispatchedAtMs = now
        if (teleportAttemptIndex != null) {
            jewelTeleportActiveTapX = x
            jewelTeleportActiveTapY = y
            jewelStepDeadlineMs = now + MAX_GESTURE_IN_FLIGHT_SAFETY_MS
            Log.i(
                TAG,
                "[AUTO] JEWEL_TP_DISPATCH attempt=$teleportAttemptIndex/" +
                    "${jewelTeleportTapCandidates.size} " +
                    "candidateFrac=${teleportCandidate?.first},${teleportCandidate?.second} " +
                    "x=${x.toInt()} y=${y.toInt()} screen=${screenW}x$screenH"
            )
        }
        val accepted = a11y.dispatchTapGesture(
            x = x,
            y = y,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onJewelTapFinished(completed, step, x, y, teleportAttemptIndex)
        }
        if (teleportAttemptIndex != null) {
            Log.i(
                TAG,
                "[AUTO] JEWEL_TP_DISPATCH_RESULT attempt=$teleportAttemptIndex/" +
                    "${jewelTeleportTapCandidates.size} x=${x.toInt()} y=${y.toInt()} " +
                    "dispatchAccepted=$accepted"
            )
        }
        if (!accepted) {
            jewelTapInFlight = false
            jewelTapDispatchedAtMs = 0L
            gestureInFlight = false
            gestureStartedAtMs = 0L
            val retryScheduled = step == JewelTeleportStep.WAIT_TELEPORT_TAP &&
                scheduleNextJewelTeleportTapRetry("DISPATCH_REJECTED")
            if (step == JewelTeleportStep.WAIT_TELEPORT_TAP && !retryScheduled) {
                abortJewelTeleportNotClicked("DISPATCH_REJECTED")
            } else if (step != JewelTeleportStep.WAIT_TELEPORT_TAP) {
                if (step == JewelTeleportStep.WAIT_JEWEL_TAP) {
                    abortJewelTeleportNotClicked("${label}_DISPATCH_REJECTED")
                } else {
                    abortJewelTeleport("${label}_DISPATCH_REJECTED")
                }
            }
            return AutoDecision(
                mode = mode,
                action = "SKIP",
                reason = if (retryScheduled) "JEWEL_RETRY_TELEPORT_TAP" else "JEWEL_ABORT_DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = x,
                targetY = y,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        tapCount++
        lastTapSummary = "#$tapCount $label(${x.toInt()},${y.toInt()})"
        Log.i(TAG, "[AUTO] $label x=${x.toInt()} y=${y.toInt()}")
        return AutoDecision(
            mode = mode,
            action = "TAP",
            reason = label,
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = x,
            targetY = y,
            targetConf = if (label == "JEWEL_TP_TAP") 1f else roi.greenRatio,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    @Synchronized
    private fun onJewelTapFinished(
        completed: Boolean,
        dispatchedStep: JewelTeleportStep,
        x: Float,
        y: Float,
        teleportAttemptIndex: Int?
    ) {
        val finishedAt = SystemClock.elapsedRealtime()
        jewelTapInFlight = false
        jewelTapDispatchedAtMs = 0L
        gestureInFlight = false
        gestureStartedAtMs = 0L
        if (teleportAttemptIndex != null) {
            Log.i(
                TAG,
                "[AUTO] JEWEL_TP_CALLBACK attempt=$teleportAttemptIndex/" +
                    "${jewelTeleportTapCandidates.size} " +
                    "result=${if (completed) "COMPLETED" else "CANCELLED"} " +
                    "x=${x.toInt()} y=${y.toInt()}"
            )
        }
        if (jewelTeleportStep != dispatchedStep) {
            if (teleportAttemptIndex != null) {
                Log.w(TAG, "[AUTO] JEWEL_TP_CALLBACK result=IGNORED reason=STEP_CHANGED")
            }
            return
        }
        if (!completed || mode != AutoMode.LIVE_SINGLE_TAP || !jewelModeEnabled) {
            val reason = if (completed) "MODE_CHANGED_DURING_TAP" else "GESTURE_CANCELLED"
            val retryScheduled = dispatchedStep == JewelTeleportStep.WAIT_TELEPORT_TAP &&
                !completed &&
                mode == AutoMode.LIVE_SINGLE_TAP &&
                jewelModeEnabled &&
                scheduleNextJewelTeleportTapRetry(reason)
            if (dispatchedStep == JewelTeleportStep.WAIT_TELEPORT_TAP && !completed && !retryScheduled) {
                abortJewelTeleportNotClicked(reason)
            } else if (dispatchedStep == JewelTeleportStep.WAIT_JEWEL_TAP && !completed &&
                mode == AutoMode.LIVE_SINGLE_TAP && jewelModeEnabled
            ) {
                abortJewelTeleportNotClicked(reason)
            } else if (!retryScheduled) {
                abortJewelTeleport(reason)
            }
            return
        }

        when (dispatchedStep) {
            JewelTeleportStep.WAIT_RING_TAP -> {
                jewelTeleportStep = JewelTeleportStep.WAIT_PORTAL_SCREEN
                jewelStepDeadlineMs = finishedAt + JEWEL_PORTAL_TIMEOUT_MS
            }
            JewelTeleportStep.WAIT_JEWEL_TAP -> {
                jewelTeleportStep = JewelTeleportStep.WAIT_TELEPORT_BUTTON
                jewelStepDeadlineMs = finishedAt + JEWEL_TELEPORT_TIMEOUT_MS
                jewelTeleportSelectionStreak = 0
                jewelUiCandidateSignature = intArrayOf()
                jewelTeleportButtonStreak = 0
                jewelTeleportButtonNewFrames = 0
                jewelTeleportLastChangedCells = -1
            }
            JewelTeleportStep.WAIT_TELEPORT_TAP -> {
                jewelTeleportStep = JewelTeleportStep.WAIT_TELEPORT_CONFIRM
                jewelStepDeadlineMs = finishedAt + JEWEL_TELEPORT_CONFIRM_TIMEOUT_MS
                jewelTeleportConfirmCandidateSignature = intArrayOf()
                jewelTeleportConfirmStreak = 0
            }
            else -> Unit
        }
        Log.i(
            TAG,
            "[AUTO] MODO_JOIA_TELEPORT gesture=${if (completed) "DONE" else "CANCELLED"} " +
                "step=${dispatchedStep.name} x=${x.toInt()} y=${y.toInt()}"
        )
    }

    private fun hasJewelUiChanged(previous: IntArray, current: IntArray): Boolean {
        return countJewelUiChangedCells(previous, current) >= JEWEL_UI_CHANGED_CELLS
    }

    private fun countJewelUiChangedCells(previous: IntArray, current: IntArray): Int {
        if (previous.size != current.size) return -1
        var changedCells = 0
        for (index in previous.indices) {
            val old = previous[index]
            val new = current[index]
            val redDelta = abs(((old shr 16) and 0xFF) - ((new shr 16) and 0xFF))
            val greenDelta = abs(((old shr 8) and 0xFF) - ((new shr 8) and 0xFF))
            val blueDelta = abs((old and 0xFF) - (new and 0xFF))
            if (redDelta + greenDelta + blueDelta >= 42) changedCells++
        }
        return changedCells
    }

    private fun isTeleportButtonPresent(roi: GreenArrowRoiResult): Boolean {
        return roi.teleportButtonEnabled &&
            roi.teleportButtonXFrac in 0.73f..0.96f &&
            roi.teleportButtonYFrac in 0.82f..0.93f
    }

    private fun runPostMoveMountBuffSeq(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        fun skip(reason: String): AutoDecision {
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = reason,
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        if (postMoveBuffStep == PostMoveBuffStep.NONE) return skip("POST_MOVE_IDLE")
        if (currentMode != AutoMode.LIVE_SINGLE_TAP) {
            abortPostMoveBuffSeq("MODE_CHANGED")
            return skip("POST_MOVE_ABORT_MODE_CHANGED")
        }

        return when (postMoveBuffStep) {
            PostMoveBuffStep.NORMAL_RETURN_SCROLL_PREPARING -> dispatchPostMoveTap(
                currentMode = currentMode,
                a11y = a11y,
                label = "NORMAL_RETURN_SCROLL",
                candidates = NORMAL_RETURN_CANDIDATES,
                fallbackPreview = NORMAL_RETURN_X_FRAC to NORMAL_RETURN_Y_FRAC,
                nextStep = PostMoveBuffStep.WAIT_MOVE_SETTLE,
                waitAfterMs = JEWEL_RESUME_WAIT_MS,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )

            PostMoveBuffStep.WAIT_TAP_CALLBACK -> {
                if (postMoveTapInFlight) skip("POST_MOVE_WAIT_GESTURE")
                else {
                    abortPostMoveBuffSeq("TAP_CALLBACK_MISSING")
                    skip("POST_MOVE_ABORT_TAP_CALLBACK_MISSING")
                }
            }

            PostMoveBuffStep.WAIT_MOVE_SETTLE -> {
                if (now < postMoveStepDeadlineMs || roi.isBlackFrame) {
                    if (roi.isBlackFrame && now >= postMoveStepDeadlineMs + JEWEL_TELEPORT_TIMEOUT_MS) {
                        abortPostMoveBuffSeq("RETURN_LOAD_TIMEOUT")
                        skip("POST_MOVE_ABORT_RETURN_LOAD_TIMEOUT")
                    } else {
                        skip("POST_MOVE_WAIT_RETURN_${(postMoveStepDeadlineMs - now).coerceAtLeast(0L)}MS")
                    }
                } else {
                    postMoveBuffStep = when (postMoveBuffOrigin) {
                        "NORMAL_RETURN" -> {
                            resetFullMapReadings()
                            postMoveStepDeadlineMs = now + NORMAL_RETURN_MAP_APPEAR_TIMEOUT_MS
                            PostMoveBuffStep.CHECK_NORMAL_RETURN_MAP
                        }
                        "JEWEL_TP" -> PostMoveBuffStep.MOUNT
                        else -> PostMoveBuffStep.UNMOUNT
                    }
                    runPostMoveMountBuffSeq(
                        currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                    )
                }
            }

            PostMoveBuffStep.CHECK_NORMAL_RETURN_MAP -> {
                if (postMoveBuffOrigin != "NORMAL_RETURN") {
                    postMoveBuffStep = PostMoveBuffStep.MOUNT
                    runPostMoveMountBuffSeq(
                        currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                    )
                } else {
                    when (observeFullMapVisibility(roi)) {
                        true -> {
                            fullMapVisibleReadings = 0
                            fullMapAbsentReadings = 0
                            postMoveBuffStep = PostMoveBuffStep.CLOSE_FULL_MAP
                            Log.i(TAG, "[AUTO] NORMAL_RETURN_MAP visible=true action=CLOSE")
                            runPostMoveMountBuffSeq(
                                currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                            )
                        }
                        false, null -> {
                            if (now >= postMoveStepDeadlineMs) {
                                postMoveBuffStep = PostMoveBuffStep.MOUNT
                                Log.i(TAG, "[AUTO] NORMAL_RETURN_MAP visible=false action=SKIP_CLOSE")
                                runPostMoveMountBuffSeq(
                                    currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                                )
                            } else {
                                skip("POST_MOVE_WAIT_FULL_MAP_OPEN")
                            }
                        }
                    }
                }
            }

            PostMoveBuffStep.CLOSE_FULL_MAP -> {
                if (postMoveBuffOrigin != "NORMAL_RETURN") {
                    postMoveBuffStep = PostMoveBuffStep.MOUNT
                    runPostMoveMountBuffSeq(
                        currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                    )
                } else if (roi.isBlackFrame) {
                    skip("POST_MOVE_WAIT_FULL_MAP_FRAME")
                } else {
                    dispatchPostMoveTap(
                        currentMode = currentMode,
                        a11y = a11y,
                        label = "CLOSE_FULL_MAP",
                        candidates = FULL_MAP_CLOSE_CANDIDATES,
                        fallbackPreview = FULL_MAP_CLOSE_X_FRAC to FULL_MAP_CLOSE_Y_FRAC,
                        nextStep = PostMoveBuffStep.WAIT_FULL_MAP_CLOSE,
                        waitAfterMs = FULL_MAP_CLOSE_SETTLE_MS,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen
                    )
                }
            }

            PostMoveBuffStep.WAIT_FULL_MAP_CLOSE -> {
                if (postMoveBuffOrigin != "NORMAL_RETURN") {
                    postMoveBuffStep = PostMoveBuffStep.MOUNT
                    runPostMoveMountBuffSeq(
                        currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                    )
                } else {
                    val mapVisibility = observeFullMapVisibility(roi)
                    if (mapVisibility == false && now >= postMoveStepDeadlineMs) {
                        postMoveBuffStep = PostMoveBuffStep.MOUNT
                        Log.i(TAG, "[AUTO] NORMAL_RETURN_MAP visible=false action=RESUME_BUFF")
                        runPostMoveMountBuffSeq(
                            currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                        )
                    } else if (mapVisibility == false) {
                        skip("POST_MOVE_WAIT_FULL_MAP_SETTLE")
                    } else {
                        skip("POST_MOVE_WAIT_FULL_MAP_CLOSE")
                    }
                }
            }

            PostMoveBuffStep.UNMOUNT -> dispatchPostMoveTap(
                currentMode = currentMode,
                a11y = a11y,
                label = "MOUNT_UNMOUNT",
                candidates = MOUNT_BTN_CANDIDATES,
                fallbackPreview = MOUNT_BTN_X_FRAC to MOUNT_BTN_Y_FRAC,
                nextStep = PostMoveBuffStep.LAMINA,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )

            PostMoveBuffStep.LAMINA -> dispatchPostMoveTap(
                currentMode = currentMode,
                a11y = a11y,
                label = "LAMINA",
                candidates = SKILL_LAMINA_CANDIDATES,
                fallbackPreview = SKILL_LAMINA_X_FRAC to SKILL_LAMINA_Y_FRAC,
                nextStep = PostMoveBuffStep.WAIT_AFTER_LAMINA,
                waitAfterMs = REVIVE_SKILL_WAIT_MS,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )

            PostMoveBuffStep.WAIT_AFTER_LAMINA -> {
                if (now < postMoveStepDeadlineMs) {
                    skip("POST_MOVE_WAIT_LAMINA_${(postMoveStepDeadlineMs - now).coerceAtLeast(0L)}MS")
                } else {
                    postMoveBuffStep = if (
                        postMoveBuffOrigin == "JEWEL_TP" ||
                        postMoveBuffOrigin == "NORMAL_RETURN"
                    ) {
                        PostMoveBuffStep.BUFF
                    } else {
                        PostMoveBuffStep.FURIA
                    }
                    runPostMoveMountBuffSeq(
                        currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                    )
                }
            }

            PostMoveBuffStep.WAIT_AFTER_FURIA -> {
                if (now < postMoveStepDeadlineMs) {
                    skip("POST_MOVE_WAIT_FURIA_${(postMoveStepDeadlineMs - now).coerceAtLeast(0L)}MS")
                } else {
                    postMoveBuffStep = PostMoveBuffStep.LAMINA
                    runPostMoveMountBuffSeq(
                        currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen
                    )
                }
            }

            PostMoveBuffStep.FURIA -> dispatchPostMoveTap(
                currentMode = currentMode,
                a11y = a11y,
                label = "FURIA",
                candidates = SKILL_FURIA_CANDIDATES,
                fallbackPreview = SKILL_FURIA_X_FRAC to SKILL_FURIA_Y_FRAC,
                nextStep = if (
                    postMoveBuffOrigin == "JEWEL_TP" ||
                    postMoveBuffOrigin == "NORMAL_RETURN"
                ) {
                    PostMoveBuffStep.WAIT_AFTER_FURIA
                } else {
                    PostMoveBuffStep.MOUNT
                },
                waitAfterMs = if (
                    postMoveBuffOrigin == "JEWEL_TP" ||
                    postMoveBuffOrigin == "NORMAL_RETURN"
                ) REVIVE_SKILL_WAIT_MS else 0L,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )

            PostMoveBuffStep.MOUNT -> dispatchPostMoveTap(
                currentMode = currentMode,
                a11y = a11y,
                label = "MOUNT",
                candidates = MOUNT_BTN_CANDIDATES,
                fallbackPreview = MOUNT_BTN_X_FRAC to MOUNT_BTN_Y_FRAC,
                nextStep = if (
                    postMoveBuffOrigin == "JEWEL_TP" ||
                    postMoveBuffOrigin == "NORMAL_RETURN"
                ) {
                    PostMoveBuffStep.FURIA
                } else {
                    PostMoveBuffStep.BUFF
                },
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )

            PostMoveBuffStep.JEWEL_MOUNT_FINAL -> dispatchPostMoveTap(
                currentMode = currentMode,
                a11y = a11y,
                label = "MOUNT",
                candidates = MOUNT_BTN_CANDIDATES,
                fallbackPreview = MOUNT_BTN_X_FRAC to MOUNT_BTN_Y_FRAC,
                nextStep = PostMoveBuffStep.NONE,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )

            PostMoveBuffStep.NORMAL_MOUNT_FINAL -> dispatchPostMoveTap(
                currentMode = currentMode,
                a11y = a11y,
                label = "MOUNT",
                candidates = MOUNT_BTN_CANDIDATES,
                fallbackPreview = MOUNT_BTN_X_FRAC to MOUNT_BTN_Y_FRAC,
                nextStep = PostMoveBuffStep.NONE,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )

            PostMoveBuffStep.BUFF -> {
                if (gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning()) {
                    skip("POST_MOVE_WAIT_GESTURE")
                } else {
                    postMoveBuffStep = PostMoveBuffStep.WAIT_BUFF_CALLBACK
                    postMoveTapInFlight = true
                    val result = dispatchReviveBuffAndComplete(
                        currentMode = currentMode,
                        a11y = a11y,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen,
                        busyWithGesture = false,
                        logScope = "POST_MOVE_BUFF_SEQ",
                        resetReviveOnDispatch = false,
                        onTapFinished = { completed -> onPostMoveBuffFinished(completed) }
                    )
                    if (result.reason == "DISPATCH_REJECTED" || result.reason == "HUD_OVER_BUFF") {
                        abortPostMoveBuffSeq("BUFF_${result.reason}")
                    }
                    result
                }
            }

            PostMoveBuffStep.WAIT_BUFF_CALLBACK -> {
                if (postMoveTapInFlight) skip("POST_MOVE_WAIT_BUFF")
                else {
                    abortPostMoveBuffSeq("BUFF_CALLBACK_MISSING")
                    skip("POST_MOVE_ABORT_BUFF_CALLBACK_MISSING")
                }
            }

            PostMoveBuffStep.NONE -> skip("POST_MOVE_IDLE")
        }
    }

    private fun dispatchPostMoveTap(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        label: String,
        candidates: Array<Pair<Float, Float>>,
        fallbackPreview: Pair<Float, Float>,
        nextStep: PostMoveBuffStep,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF,
        waitAfterMs: Long = 0L
    ): AutoDecision {
        if (gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning()) {
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "POST_MOVE_WAIT_GESTURE",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }
        val safePt = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, candidates)
        if (safePt == null) {
            abortPostMoveBuffSeq("HUD_OVER_$label")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "HUD_OVER_$label",
                crosshairState = CrosshairState.HIDDEN,
                targetX = fallbackPreview.first * screenW,
                targetY = fallbackPreview.second * screenH,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val (x, y) = safePt
        val now = SystemClock.elapsedRealtime()
        postMoveBuffStep = PostMoveBuffStep.WAIT_TAP_CALLBACK
        postMoveNextStep = nextStep
        postMoveStepDeadlineMs = waitAfterMs
        postMoveTapInFlight = true
        gestureInFlight = true
        gestureStartedAtMs = now
        val accepted = a11y.dispatchTapGesture(
            x = x,
            y = y,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onPostMoveTapFinished(completed, label, x, y, waitAfterMs)
        }
        if (!accepted) {
            postMoveTapInFlight = false
            gestureInFlight = false
            gestureStartedAtMs = 0L
            abortPostMoveBuffSeq("${label}_DISPATCH_REJECTED")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = x,
                targetY = y,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        tapCount++
        lastTapSummary = "#$tapCount $label(${x.toInt()},${y.toInt()})"
        Log.i(TAG, "[AUTO] POST_MOVE_BUFF_SEQ step=$label x=${x.toInt()} y=${y.toInt()}")
        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = "POST_MOVE_$label",
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = x,
            targetY = y,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    @Synchronized
    private fun onPostMoveTapFinished(
        completed: Boolean,
        label: String,
        x: Float,
        y: Float,
        waitAfterMs: Long
    ) {
        gestureInFlight = false
        gestureStartedAtMs = 0L
        if (postMoveBuffStep != PostMoveBuffStep.WAIT_TAP_CALLBACK || !postMoveTapInFlight) return
        postMoveTapInFlight = false
        if (!completed || mode != AutoMode.LIVE_SINGLE_TAP) {
            abortPostMoveBuffSeq(if (completed) "MODE_CHANGED" else "${label}_GESTURE_CANCELLED")
            return
        }
        val completesPostMoveSequence =
            (postMoveBuffOrigin == "JEWEL_TP" || postMoveBuffOrigin == "NORMAL_RETURN") &&
                postMoveNextStep == PostMoveBuffStep.NONE
        postMoveBuffStep = postMoveNextStep
        postMoveNextStep = PostMoveBuffStep.NONE
        postMoveStepDeadlineMs = if (waitAfterMs > 0L) {
            SystemClock.elapsedRealtime() + waitAfterMs
        } else {
            0L
        }
        Log.i(
            TAG,
            "[AUTO] POST_MOVE_BUFF_SEQ step=${label}_DONE x=${x.toInt()} y=${y.toInt()} " +
                "waitAfterMs=$waitAfterMs"
        )
        if (completesPostMoveSequence) {
            completePostMoveBuffSeq()
        }
    }

    @Synchronized
    private fun onPostMoveBuffFinished(completed: Boolean) {
        if (postMoveBuffStep != PostMoveBuffStep.WAIT_BUFF_CALLBACK || !postMoveTapInFlight) return
        postMoveTapInFlight = false
        if (!completed || mode != AutoMode.LIVE_SINGLE_TAP) {
            abortPostMoveBuffSeq(if (completed) "MODE_CHANGED" else "BUFF_GESTURE_CANCELLED")
            return
        }
        if (postMoveBuffOrigin == "JEWEL_TP") {
            postMoveBuffStep = PostMoveBuffStep.JEWEL_MOUNT_FINAL
            postMoveStepDeadlineMs = 0L
            Log.i(TAG, "[AUTO] POST_MOVE_BUFF_SEQ step=BUFF_DONE next=MOUNT")
            return
        }
        if (postMoveBuffOrigin == "NORMAL_RETURN") {
            postMoveBuffStep = PostMoveBuffStep.NORMAL_MOUNT_FINAL
            postMoveStepDeadlineMs = 0L
            Log.i(TAG, "[AUTO] POST_MOVE_BUFF_SEQ step=BUFF_DONE next=MOUNT")
            return
        }
        completePostMoveBuffSeq()
    }

    private fun completePostMoveBuffSeq() {
        val origin = postMoveBuffOrigin
        resetPostMoveBuffState()
        resetTargetStateMachine()
        resetNoTargetTracking()
        swarmHoldState = SwarmHoldState.IDLE
        swarmEnterStreak = 0
        swarmExitClearStreak = 0
        swarmNextTargetProbeAtMs = 0L
        swordHoldStartedAtMs = 0L
        tapCount = 0
        lastTapSummary = "--"
        cameraSettleUntilMs = SystemClock.elapsedRealtime() + REVIVE_POST_BUFF_SETTLE_MS
        Log.i(TAG, "[AUTO] POST_MOVE_BUFF_DONE origem=$origin")
        if (origin == "JEWEL_TP") {
            Log.i(TAG, "[AUTO] JEWEL_RESUME state=NORMAL_ATTACK")
        }
    }

    private fun checkWatchdogs(now: Long, a11y: PocAccessibilityService): Boolean {
        var jewelTeleportAborted = false
        if (jewelTapInFlight && gestureStartedAtMs > 0L &&
            (now - gestureStartedAtMs) > MAX_GESTURE_IN_FLIGHT_SAFETY_MS
        ) {
            val jewelWasActive = jewelTeleportStep != JewelTeleportStep.NONE
            if (jewelTeleportStep == JewelTeleportStep.WAIT_TELEPORT_TAP) {
                Log.w(
                    TAG,
                    "[AUTO] JEWEL_TP_CALLBACK result=TIMEOUT " +
                        "attempt=${jewelTeleportTapAttemptIndex + 1}/${jewelTeleportTapCandidates.size} " +
                        "x=${jewelTeleportActiveTapX.toInt()} y=${jewelTeleportActiveTapY.toInt()} " +
                        "elapsedMs=${now - gestureStartedAtMs}"
                )
            }
            jewelTapInFlight = false
            gestureInFlight = false
            gestureStartedAtMs = 0L
            if (jewelTeleportStep == JewelTeleportStep.WAIT_TELEPORT_TAP ||
                jewelTeleportStep == JewelTeleportStep.WAIT_JEWEL_TAP
            ) {
                abortJewelTeleportNotClicked("GESTURE_CALLBACK_TIMEOUT")
            } else {
                abortJewelTeleport("TAP_TIMEOUT")
            }
            jewelTeleportAborted = jewelWasActive && jewelTeleportStep == JewelTeleportStep.NONE
        }
        if (gestureInFlight && gestureStartedAtMs > 0L && (now - gestureStartedAtMs) > MAX_GESTURE_IN_FLIGHT_SAFETY_MS) {
            Log.w(TAG, "[AUTO] Timeout defensivo em evaluateTargetCycle; liberando gestureInFlight.")
            gestureInFlight = false
            gestureStartedAtMs = 0L
        }
        if (swordHoldInFlight && swordHoldHeartbeatAtMs > 0L && (now - swordHoldHeartbeatAtMs) > MAX_GESTURE_IN_FLIGHT_SAFETY_MS) {
            Log.w(TAG, "[AUTO] Watchdog do hold da espada atingido; forçando liberação segura.")
            swordHoldKeepAlive = false
            swordHoldInFlight = false
            swordHoldHeartbeatAtMs = 0L
            a11y.requestStopContinuousHold("WATCHDOG_TIMEOUT")
        }
        if (roamStickInFlight && gestureStartedAtMs > 0L && (now - gestureStartedAtMs) > MAX_GESTURE_IN_FLIGHT_SAFETY_MS) {
            Log.w(TAG, "[AUTO] Watchdog da caminhada pelo analógico atingido; solicitando liberação.")
            a11y.requestStopRoamStickGesture("WATCHDOG_TIMEOUT")
            roamStickInFlight = false
            gestureInFlight = false
            gestureStartedAtMs = 0L
        }
        return jewelTeleportAborted
    }

    // ==================== LÓGICA DA SEQUÊNCIA DE REVIVE ====================
    private fun evaluateReviveSequence(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        // Caso o personagem morra novamente durante os buffs pós-revive, reinicia a sequência de 5000ms
        val isPostReviveBuffPhase = reviveStep == ReviveStep.CLICK_FURIA ||
            reviveStep == ReviveStep.WAIT_3000MS_AFTER_FURIA ||
            reviveStep == ReviveStep.CLICK_LAMINA ||
            reviveStep == ReviveStep.WAIT_3000MS_AFTER_LAMINA ||
            reviveStep == ReviveStep.CLICK_MONTARIA ||
            reviveStep == ReviveStep.WAIT_AFTER_MONTARIA ||
            reviveStep == ReviveStep.CLICK_BUFF

        if (isPostReviveBuffPhase) {
            if (roi.retornarAquiVisible) {
                reviveDetectStreak += 1
                if (reviveDetectStreak >= REVIVE_DETECT_DEBOUNCE_READINGS) {
                    reviveDetectStreak = 0
                    reviveTapRetries = 0
                    reviveRespawnClearStreak = 0
                    reviveStep = ReviveStep.WAIT_5000MS_BEFORE_TAP
                    reviveStepDeadlineMs = now + REVIVE_PRE_TAP_WAIT_MS
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=RESTART_DEATH_DETECTED waitMs=$REVIVE_PRE_TAP_WAIT_MS")
                }
            } else {
                reviveDetectStreak = 0
            }
        }

        // Qualquer gesto ainda em voo (ex.: cauda final de 40ms do hold da espada) conclui antes do próximo clique
        val busyWithGesture = gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning()

        return when (reviveStep) {
            ReviveStep.WAIT_5000MS_BEFORE_TAP -> {
                if (now < reviveStepDeadlineMs) {
                    val remMs = (reviveStepDeadlineMs - now).coerceAtLeast(0L)
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=WAIT_5000MS remMs=$remMs")
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_WAIT_${remMs}MS",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = RETORNAR_AQUI_X_FRAC * screenW,
                        targetY = RETORNAR_AQUI_Y_FRAC * screenH,
                        targetConf = roi.retornarSlateRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    reviveStep = ReviveStep.TAP_RETORNAR_AQUI
                    executeReviveTapRetornar(currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen, busyWithGesture)
                }
            }

            ReviveStep.TAP_RETORNAR_AQUI -> {
                executeReviveTapRetornar(currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen, busyWithGesture)
            }

            ReviveStep.WAIT_RESPAWN_LOAD -> {
                val sinceTapMs = (now - reviveTapSentAtMs).coerceAtLeast(0L)
                // Se a caixa "Retornar aqui" permaneceu aberta após 1.8s (ex.: cooldown residual do servidor), toca novamente
                if (!roi.isBlackFrame && roi.retornarAquiVisible) {
                    reviveRespawnClearStreak = 0
                    if (sinceTapMs >= REVIVE_RETRY_TAP_AFTER_MS && reviveTapRetries < REVIVE_MAX_TAP_RETRIES) {
                        reviveTapRetries += 1
                        reviveStep = ReviveStep.TAP_RETORNAR_AQUI
                        Log.i(TAG, "[AUTO] REVIVE_SEQ step=RETRY_TAP_RETORNAR_AQUI attempt=$reviveTapRetries sinceTapMs=$sinceTapMs")
                        return executeReviveTapRetornar(currentMode, a11y, roi, now, screenW, screenH, overlayBoundsOnScreen, busyWithGesture)
                    }
                } else if (!roi.isBlackFrame && sinceTapMs >= REVIVE_POST_TAP_MIN_SETTLE_MS) {
                    reviveRespawnClearStreak += 1
                } else {
                    reviveRespawnClearStreak = 0
                }

                val loadReady = reviveRespawnClearStreak >= REVIVE_RESPAWN_CLEAR_READINGS ||
                    (!roi.isBlackFrame && !roi.retornarAquiVisible && sinceTapMs >= REVIVE_MAX_LOAD_WAIT_MS)

                if (loadReady) {
                    reviveRespawnClearStreak = 0
                    reviveStep = ReviveStep.CLICK_FURIA
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=RESPAWN_READY sinceTapMs=$sinceTapMs next=CLICK_FURIA")
                    dispatchReviveSkillTap(
                        currentMode = currentMode,
                        a11y = a11y,
                        stepName = "CLICK_FURIA",
                        summaryTag = "FURIA",
                        candidates = SKILL_FURIA_CANDIDATES,
                        fallbackPreview = SKILL_FURIA_X_FRAC to SKILL_FURIA_Y_FRAC,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen,
                        busyWithGesture = busyWithGesture
                    ) { tapNow ->
                        reviveStep = ReviveStep.WAIT_3000MS_AFTER_FURIA
                        reviveStepDeadlineMs = tapNow + SHORT_TAP_DURATION_MS + REVIVE_SKILL_WAIT_MS
                    }
                } else {
                    Log.i(
                        TAG,
                        "[AUTO] REVIVE_SEQ step=WAIT_RESPAWN_READY clearStreak=$reviveRespawnClearStreak/$REVIVE_RESPAWN_CLEAR_READINGS " +
                            "black=${roi.isBlackFrame} retornarVisible=${roi.retornarAquiVisible} sinceTapMs=$sinceTapMs"
                    )
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_LOADING_${reviveRespawnClearStreak}_OF_$REVIVE_RESPAWN_CLEAR_READINGS",
                        crosshairState = CrosshairState.HIDDEN,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
            }

            ReviveStep.CLICK_FURIA -> {
                if (roi.isBlackFrame) {
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=CLICK_FURIA_WAIT_LOAD black=true")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_LOAD_FURIA",
                        crosshairState = CrosshairState.HIDDEN,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
                dispatchReviveSkillTap(
                    currentMode = currentMode,
                    a11y = a11y,
                    stepName = "CLICK_FURIA",
                    summaryTag = "FURIA",
                    candidates = SKILL_FURIA_CANDIDATES,
                    fallbackPreview = SKILL_FURIA_X_FRAC to SKILL_FURIA_Y_FRAC,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen,
                    busyWithGesture = busyWithGesture
                ) { tapNow ->
                    reviveStep = ReviveStep.WAIT_3000MS_AFTER_FURIA
                    reviveStepDeadlineMs = tapNow + SHORT_TAP_DURATION_MS + REVIVE_SKILL_WAIT_MS
                }
            }

            ReviveStep.WAIT_3000MS_AFTER_FURIA -> {
                if (now < reviveStepDeadlineMs) {
                    val remMs = (reviveStepDeadlineMs - now).coerceAtLeast(0L)
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=WAIT_AFTER_FURIA_3000MS remMs=$remMs")
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "WAIT_FURIA_${remMs}MS",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = SKILL_LAMINA_X_FRAC * screenW,
                        targetY = SKILL_LAMINA_Y_FRAC * screenH,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    reviveStep = ReviveStep.CLICK_LAMINA
                    dispatchReviveSkillTap(
                        currentMode = currentMode,
                        a11y = a11y,
                        stepName = "CLICK_LAMINA",
                        summaryTag = "LAMINA",
                        candidates = SKILL_LAMINA_CANDIDATES,
                        fallbackPreview = SKILL_LAMINA_X_FRAC to SKILL_LAMINA_Y_FRAC,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen,
                        busyWithGesture = busyWithGesture
                    ) { tapNow ->
                        reviveStep = ReviveStep.WAIT_3000MS_AFTER_LAMINA
                        reviveStepDeadlineMs = tapNow + SHORT_TAP_DURATION_MS + REVIVE_SKILL_WAIT_MS
                    }
                }
            }

            ReviveStep.CLICK_LAMINA -> {
                if (roi.isBlackFrame) {
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=CLICK_LAMINA_WAIT_LOAD black=true")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_LOAD_LAMINA",
                        crosshairState = CrosshairState.HIDDEN,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
                dispatchReviveSkillTap(
                    currentMode = currentMode,
                    a11y = a11y,
                    stepName = "CLICK_LAMINA",
                    summaryTag = "LAMINA",
                    candidates = SKILL_LAMINA_CANDIDATES,
                    fallbackPreview = SKILL_LAMINA_X_FRAC to SKILL_LAMINA_Y_FRAC,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen,
                    busyWithGesture = busyWithGesture
                ) { tapNow ->
                    reviveStep = ReviveStep.WAIT_3000MS_AFTER_LAMINA
                    reviveStepDeadlineMs = tapNow + SHORT_TAP_DURATION_MS + REVIVE_SKILL_WAIT_MS
                }
            }

            ReviveStep.WAIT_3000MS_AFTER_LAMINA -> {
                if (now < reviveStepDeadlineMs) {
                    val remMs = (reviveStepDeadlineMs - now).coerceAtLeast(0L)
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=WAIT_AFTER_LAMINA_3000MS remMs=$remMs")
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "WAIT_LAMINA_${remMs}MS",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = MOUNT_BTN_X_FRAC * screenW,
                        targetY = MOUNT_BTN_Y_FRAC * screenH,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    reviveStep = ReviveStep.CLICK_MONTARIA
                    dispatchReviveSkillTap(
                        currentMode = currentMode,
                        a11y = a11y,
                        stepName = "CLICK_MONTARIA",
                        summaryTag = "MONTARIA",
                        candidates = MOUNT_BTN_CANDIDATES,
                        fallbackPreview = MOUNT_BTN_X_FRAC to MOUNT_BTN_Y_FRAC,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen,
                        busyWithGesture = busyWithGesture,
                        waitAfterMs = REVIVE_AFTER_MOUNT_WAIT_MS
                    ) { tapNow ->
                        reviveStep = ReviveStep.WAIT_AFTER_MONTARIA
                        reviveStepDeadlineMs = tapNow + SHORT_TAP_DURATION_MS + REVIVE_AFTER_MOUNT_WAIT_MS
                    }
                }
            }

            ReviveStep.CLICK_MONTARIA -> {
                if (roi.isBlackFrame) {
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=CLICK_MONTARIA_WAIT_LOAD black=true")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_LOAD_MONTARIA",
                        crosshairState = CrosshairState.HIDDEN,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
                dispatchReviveSkillTap(
                    currentMode = currentMode,
                    a11y = a11y,
                    stepName = "CLICK_MONTARIA",
                    summaryTag = "MONTARIA",
                    candidates = MOUNT_BTN_CANDIDATES,
                    fallbackPreview = MOUNT_BTN_X_FRAC to MOUNT_BTN_Y_FRAC,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen,
                    busyWithGesture = busyWithGesture,
                    waitAfterMs = REVIVE_AFTER_MOUNT_WAIT_MS
                ) { tapNow ->
                    reviveStep = ReviveStep.WAIT_AFTER_MONTARIA
                    reviveStepDeadlineMs = tapNow + SHORT_TAP_DURATION_MS + REVIVE_AFTER_MOUNT_WAIT_MS
                }
            }

            ReviveStep.WAIT_AFTER_MONTARIA -> {
                if (now < reviveStepDeadlineMs) {
                    val remMs = (reviveStepDeadlineMs - now).coerceAtLeast(0L)
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=WAIT_AFTER_MONTARIA_${REVIVE_AFTER_MOUNT_WAIT_MS}MS remMs=$remMs")
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "WAIT_MONTARIA_${remMs}MS",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = SKILL_BUFF_X_FRAC * screenW,
                        targetY = SKILL_BUFF_Y_FRAC * screenH,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    reviveStep = ReviveStep.CLICK_BUFF
                    dispatchReviveBuffAndComplete(
                        currentMode = currentMode,
                        a11y = a11y,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen,
                        busyWithGesture = busyWithGesture
                    )
                }
            }

            ReviveStep.CLICK_BUFF -> {
                if (roi.isBlackFrame) {
                    Log.i(TAG, "[AUTO] REVIVE_SEQ step=BUFF_WAIT_LOAD black=true")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "REVIVE_LOAD_BUFF",
                        crosshairState = CrosshairState.HIDDEN,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
                dispatchReviveBuffAndComplete(
                    currentMode = currentMode,
                    a11y = a11y,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen,
                    busyWithGesture = busyWithGesture
                )
            }

            ReviveStep.NONE -> {
                AutoDecision(
                    mode = currentMode,
                    action = "SKIP",
                    reason = "REVIVE_IDLE",
                    crosshairState = CrosshairState.HIDDEN,
                    tapCount = tapCount,
                    lastTapSummary = lastTapSummary,
                    a11yActive = true
                )
            }
        }
    }

    private fun executeReviveTapRetornar(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF,
        busyWithGesture: Boolean
    ): AutoDecision {
        if (busyWithGesture) {
            Log.i(TAG, "[AUTO] REVIVE_SEQ step=TAP_RETORNAR_WAIT_GESTURE")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "REVIVE_WAIT_GESTURE",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val safePt = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, RETORNAR_AQUI_CANDIDATES)
        if (safePt == null) {
            Log.w(TAG, "[AUTO] REVIVE_SEQ step=TAP_RETORNAR_BLOCKED_HUD")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "HUD_OVER_RETORNAR_AQUI",
                crosshairState = CrosshairState.HIDDEN,
                targetX = RETORNAR_AQUI_X_FRAC * screenW,
                targetY = RETORNAR_AQUI_Y_FRAC * screenH,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val (tx, ty) = safePt
        gestureStartedAtMs = now
        gestureInFlight = true
        val dispatched = a11y.dispatchTapGesture(
            x = tx,
            y = ty,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onShortTapFinished(
                completed = completed,
                label = "REVIVE_RETORNAR_AQUI",
                x = tx,
                y = ty,
                refreshWaitDeadline = false,
                refreshWaitGoneStart = false
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            Log.w(TAG, "[AUTO] REVIVE_SEQ step=TAP_RETORNAR_DISPATCH_REJECTED")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = tx,
                targetY = ty,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        reviveTapSentAtMs = now
        reviveRespawnClearStreak = 0
        reviveStep = ReviveStep.WAIT_RESPAWN_LOAD
        tapCount += 1
        lastTapSummary = "#$tapCount REVIVE(${tx.toInt()},${ty.toInt()})"
        Log.i(
            TAG,
            "[AUTO] REVIVE_SEQ step=TAP_RETORNAR_AQUI x=${tx.toInt()} y=${ty.toInt()} " +
                "slate=${"%.2f".format(roi.retornarSlateRatio)} next=WAIT_RESPAWN_READY"
        )

        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = "TAP_RETORNAR_AQUI",
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = tx,
            targetY = ty,
            targetConf = roi.retornarSlateRatio,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    private fun dispatchReviveSkillTap(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        stepName: String,
        summaryTag: String,
        candidates: Array<Pair<Float, Float>>,
        fallbackPreview: Pair<Float, Float>,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF,
        busyWithGesture: Boolean,
        waitAfterMs: Long = REVIVE_SKILL_WAIT_MS,
        onDispatched: (tapNowMs: Long) -> Unit
    ): AutoDecision {
        if (busyWithGesture) {
            Log.i(TAG, "[AUTO] REVIVE_SEQ step=${stepName}_WAIT_GESTURE")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "${stepName}_WAIT_GESTURE",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val safePt = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, candidates)
        if (safePt == null) {
            Log.w(TAG, "[AUTO] REVIVE_SEQ step=${stepName}_BLOCKED_HUD")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "HUD_OVER_$summaryTag",
                crosshairState = CrosshairState.HIDDEN,
                targetX = fallbackPreview.first * screenW,
                targetY = fallbackPreview.second * screenH,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val (tx, ty) = safePt
        val tapNow = SystemClock.elapsedRealtime()
        gestureStartedAtMs = tapNow
        gestureInFlight = true
        val dispatched = a11y.dispatchTapGesture(
            x = tx,
            y = ty,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onReviveSkillTapFinished(
                completed = completed,
                stepName = stepName,
                x = tx,
                y = ty,
                waitAfterMs = waitAfterMs
            )
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            Log.w(TAG, "[AUTO] REVIVE_SEQ step=${stepName}_DISPATCH_REJECTED")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = tx,
                targetY = ty,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        onDispatched(tapNow)
        tapCount += 1
        lastTapSummary = "#$tapCount $summaryTag(${tx.toInt()},${ty.toInt()})"
        Log.i(TAG, "[AUTO] REVIVE_SEQ step=$stepName x=${tx.toInt()} y=${ty.toInt()} waitAfterMs=$waitAfterMs")

        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = stepName,
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = tx,
            targetY = ty,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    private fun dispatchReviveBuffAndComplete(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF,
        busyWithGesture: Boolean,
        logScope: String = "REVIVE_SEQ",
        resetReviveOnDispatch: Boolean = true,
        onTapFinished: ((completed: Boolean) -> Unit)? = null
    ): AutoDecision {
        if (busyWithGesture) {
            Log.i(TAG, "[AUTO] $logScope step=BUFF_WAIT_GESTURE")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "BUFF_WAIT_GESTURE",
                crosshairState = CrosshairState.HIDDEN,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val safePt = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, SKILL_BUFF_CANDIDATES)
        if (safePt == null) {
            Log.w(TAG, "[AUTO] $logScope step=BUFF_BLOCKED_HUD")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "HUD_OVER_BUFF",
                crosshairState = CrosshairState.HIDDEN,
                targetX = SKILL_BUFF_X_FRAC * screenW,
                targetY = SKILL_BUFF_Y_FRAC * screenH,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val (tx, ty) = safePt
        val tapNow = SystemClock.elapsedRealtime()
        gestureStartedAtMs = tapNow
        gestureInFlight = true
        cameraSettleUntilMs = tapNow + SHORT_TAP_DURATION_MS + REVIVE_POST_BUFF_SETTLE_MS

        val dispatched = a11y.dispatchTapGesture(
            x = tx,
            y = ty,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onShortTapFinished(
                completed = completed,
                label = if (resetReviveOnDispatch) "REVIVE_BUFF" else "POST_MOVE_BUFF",
                x = tx,
                y = ty,
                refreshWaitDeadline = false,
                refreshWaitGoneStart = false
            )
            onTapFinished?.invoke(completed)
        }

        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            cameraSettleUntilMs = 0L
            Log.w(TAG, "[AUTO] $logScope step=BUFF_DISPATCH_REJECTED")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "DISPATCH_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = tx,
                targetY = ty,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        if (resetReviveOnDispatch) {
            resetReviveStateMachine()
        }
        resetTargetStateMachine()
        tapCount += 1
        lastTapSummary = "#$tapCount BUFF(${tx.toInt()},${ty.toInt()})"
        Log.i(TAG, "[AUTO] $logScope step=BUFF x=${tx.toInt()} y=${ty.toInt()}")
        if (resetReviveOnDispatch) {
            Log.i(TAG, "[AUTO] REVIVE_SEQ step=COMPLETED next=NORMAL_CYCLE settleMs=$REVIVE_POST_BUFF_SETTLE_MS")
        }

        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = if (resetReviveOnDispatch) "REVIVE_BUFF" else "POST_MOVE_BUFF",
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = tx,
            targetY = ty,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    @Synchronized
    private fun onReviveSkillTapFinished(
        completed: Boolean,
        stepName: String,
        x: Float,
        y: Float,
        waitAfterMs: Long
    ) {
        val finishedAt = SystemClock.elapsedRealtime()
        gestureInFlight = false
        gestureStartedAtMs = 0L
        if (mode == AutoMode.LIVE_SINGLE_TAP) {
            if ((stepName == "CLICK_FURIA" && reviveStep == ReviveStep.WAIT_3000MS_AFTER_FURIA) ||
                (stepName == "CLICK_LAMINA" && reviveStep == ReviveStep.WAIT_3000MS_AFTER_LAMINA) ||
                (stepName == "CLICK_MONTARIA" && reviveStep == ReviveStep.WAIT_AFTER_MONTARIA)
            ) {
                reviveStepDeadlineMs = finishedAt + waitAfterMs
            }
        }
        Log.i(
            TAG,
            "[AUTO] mode=${mode.name} action=${if (completed) "TAP_DONE" else "TAP_CANCELLED"} " +
                "reason=REVIVE_${stepName}_${SHORT_TAP_DURATION_MS}MS x=${x.toInt()} y=${y.toInt()}"
        )
    }

    // ==================== LÓGICA DO HOLD NA ESPADA (AGLOMERADO) ====================
    private fun evaluateMobSwarmHold(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision? {
        return when (swarmHoldState) {
            SwarmHoldState.IDLE -> {
                if (!roi.mobSwarmEnter) {
                    swarmEnterStreak = 0
                    return null
                }

                if (now < swarmHoldReentryAllowedAtMs) {
                    swarmEnterStreak = 0
                    return null
                }

                swarmEnterStreak += 1
                if (swarmEnterStreak < SWARM_ENTER_DEBOUNCE_READINGS) {
                    Log.i(
                        TAG,
                        "[AUTO] MOB_SWARM_HOLD state=DEBOUNCE_ENTER streak=$swarmEnterStreak/$SWARM_ENTER_DEBOUNCE_READINGS " +
                            "ratio=${"%.2f".format(roi.mobSwarmRatio)} quads=${roi.mobSwarmActiveQuadrants}"
                    )
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "SWARM_CONFIRM_${swarmEnterStreak}_OF_$SWARM_ENTER_DEBOUNCE_READINGS",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = SWORD_BTN_X_FRAC * screenW,
                        targetY = SWORD_BTN_Y_FRAC * screenH,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }

                if (gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning()) {
                    Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=WAIT_PREV_GESTURE")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "SWARM_WAIT_GESTURE",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = SWORD_BTN_X_FRAC * screenW,
                        targetY = SWORD_BTN_Y_FRAC * screenH,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }

                val safeSword = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, SWORD_BTN_CANDIDATES)
                if (safeSword == null) {
                    Log.w(TAG, "[AUTO] MOB_SWARM_HOLD state=BLOCKED_HUD")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "HUD_OVER_ESPADA",
                        crosshairState = CrosshairState.HIDDEN,
                        targetX = SWORD_BTN_X_FRAC * screenW,
                        targetY = SWORD_BTN_Y_FRAC * screenH,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }

                // Pausa o ciclo Alvo/seta verde e inicia o hold renovável na espada
                resetTargetStateMachine()
                cameraSettleUntilMs = 0L
                swarmEnterStreak = 0
                swarmExitClearStreak = 0

                startOrRenewSwordHold(
                    currentMode = currentMode,
                    a11y = a11y,
                    roi = roi,
                    now = now,
                    swordX = safeSword.first,
                    swordY = safeSword.second,
                    isRenewal = false
                )
            }

            SwarmHoldState.HOLDING -> {
                if (swordHoldStartedAtMs > 0L && now - swordHoldStartedAtMs >= SWARM_HOLD_MAX_MS) {
                    return stopSwarmHoldAtMax(currentMode, a11y, roi, now)
                }

                val safeSword = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, SWORD_BTN_CANDIDATES)
                if (safeSword == null) {
                    swordHoldKeepAlive = false
                    a11y.requestStopContinuousHold("HUD_OVER_ESPADA")
                    swarmHoldState = if (swordHoldInFlight || a11y.isContinuousHoldRunning()) {
                        SwarmHoldState.RELEASING
                    } else {
                        SwarmHoldState.IDLE
                    }
                    if (swarmHoldState == SwarmHoldState.IDLE) {
                        swordHoldStartedAtMs = 0L
                    }
                    Log.w(TAG, "[AUTO] MOB_SWARM_HOLD state=BLOCKED_HUD_RELEASE")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "HUD_OVER_ESPADA",
                        crosshairState = CrosshairState.HIDDEN,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }

                if (roi.mobSwarmKeep) {
                    swarmExitClearStreak = 0
                } else {
                    swarmExitClearStreak += 1
                    if (swarmExitClearStreak >= SWARM_EXIT_DEBOUNCE_READINGS) {
                        swordHoldKeepAlive = false
                        swarmExitClearStreak = 0
                        a11y.requestStopContinuousHold("SWARM_CLEARED")
                        return if (swordHoldInFlight || a11y.isContinuousHoldRunning()) {
                            swarmHoldState = SwarmHoldState.RELEASING
                            Log.i(
                                TAG,
                                "[AUTO] MOB_SWARM_HOLD state=RELEASING reason=SWARM_CLEARED " +
                                    "ratio=${"%.2f".format(roi.mobSwarmRatio)}"
                            )
                            AutoDecision(
                                mode = currentMode,
                                action = "SKIP",
                                reason = "SWARM_RELEASING",
                                crosshairState = CrosshairState.HIDDEN,
                                targetX = activeSwordX,
                                targetY = activeSwordY,
                                targetConf = roi.mobSwarmRatio,
                                tapCount = tapCount,
                                lastTapSummary = lastTapSummary,
                                a11yActive = true
                            )
                        } else {
                            swarmHoldState = SwarmHoldState.IDLE
                            swordHoldStartedAtMs = 0L
                            resetTargetStateMachine()
                            cameraSettleUntilMs = now + POST_HOLD_RELEASE_SETTLE_MS
                            Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=RELEASED next=CLICK_TARGET_BTN")
                            AutoDecision(
                                mode = currentMode,
                                action = "SKIP",
                                reason = "SWARM_RELEASED",
                                crosshairState = CrosshairState.HIDDEN,
                                targetConf = roi.mobSwarmRatio,
                                tapCount = tapCount,
                                lastTapSummary = lastTapSummary,
                                a11yActive = true
                            )
                        }
                    } else {
                        Log.i(
                            TAG,
                            "[AUTO] MOB_SWARM_HOLD state=DEBOUNCE_EXIT clearStreak=$swarmExitClearStreak/$SWARM_EXIT_DEBOUNCE_READINGS " +
                                "ratio=${"%.2f".format(roi.mobSwarmRatio)}"
                        )
                    }
                }

                if (swarmNextTargetProbeAtMs > 0L && now >= swarmNextTargetProbeAtMs) {
                    swordHoldKeepAlive = false
                    swarmHoldState = SwarmHoldState.PROBING_TARGET
                    a11y.requestStopContinuousHold("SWARM_TARGET_PROBE")
                    Log.i(TAG, "[AUTO] SWARM_PROBE_TARGET state=RELEASING_HOLD")
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "SWARM_PROBE_RELEASE_HOLD",
                        crosshairState = CrosshairState.PENDING_LOCK,
                        targetX = TARGET_BTN_X_FRAC * screenW,
                        targetY = TARGET_BTN_Y_FRAC * screenH,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }

                // Se a sessão contínua caiu por qualquer interrupção do sistema enquanto o aglomerado persiste, renova
                if (!swordHoldInFlight && !a11y.isContinuousHoldRunning() && !gestureInFlight) {
                    return startOrRenewSwordHold(
                        currentMode = currentMode,
                        a11y = a11y,
                        roi = roi,
                        now = now,
                        swordX = safeSword.first,
                        swordY = safeSword.second,
                        isRenewal = true
                    )
                }

                Log.i(
                    TAG,
                    "[AUTO] MOB_SWARM_HOLD state=HOLDING ratio=${"%.2f".format(roi.mobSwarmRatio)} " +
                        "quads=${roi.mobSwarmActiveQuadrants} x=${activeSwordX.toInt()} y=${activeSwordY.toInt()}"
                )
                AutoDecision(
                    mode = currentMode,
                    action = "HOLD",
                    reason = "MOB_SWARM_HOLD",
                    crosshairState = CrosshairState.TAPPING_LIVE,
                    targetX = activeSwordX,
                    targetY = activeSwordY,
                    targetConf = roi.mobSwarmRatio,
                    tapCount = tapCount,
                    lastTapSummary = lastTapSummary,
                    a11yActive = true
                )
            }

            SwarmHoldState.PROBING_TARGET -> {
                if (swordHoldStartedAtMs > 0L && now - swordHoldStartedAtMs >= SWARM_HOLD_MAX_MS) {
                    return stopSwarmHoldAtMax(currentMode, a11y, roi, now)
                }
                if (swordHoldInFlight || a11y.isContinuousHoldRunning() || gestureInFlight) {
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "SWARM_PROBE_WAIT_RELEASE",
                        crosshairState = CrosshairState.HIDDEN,
                        targetX = TARGET_BTN_X_FRAC * screenW,
                        targetY = TARGET_BTN_Y_FRAC * screenH,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
                startSwarmTargetProbe(
                    currentMode = currentMode,
                    a11y = a11y,
                    roi = roi,
                    now = now,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen
                )
            }

            SwarmHoldState.WAIT_PROBE_ARROW -> {
                if (gestureInFlight) {
                    return AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "SWARM_PROBE_WAIT_TAP",
                        crosshairState = CrosshairState.HIDDEN,
                        targetConf = roi.greenRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
                if (roi.greenArrowVisible) {
                    swordHoldKeepAlive = false
                    a11y.requestStopContinuousHold("SWARM_EXIT_ARROW_FOUND")
                    swarmHoldState = SwarmHoldState.IDLE
                    swarmHoldReentryAllowedAtMs = now + SWARM_HOLD_REENTRY_COOLDOWN_MS
                    swarmNextTargetProbeAtMs = 0L
                    swordHoldStartedAtMs = 0L
                    swarmEnterStreak = 0
                    swarmExitClearStreak = 0
                    targetState = TargetAttackState.CLICK_ATTACK_ARROW
                    Log.i(TAG, "[AUTO] SWARM_EXIT_ARROW_FOUND next=CLICK_ATTACK_ARROW")
                    return executeClickAttackArrow(
                        currentMode = currentMode,
                        a11y = a11y,
                        roi = roi,
                        screenW = screenW,
                        screenH = screenH,
                        overlayBoundsOnScreen = overlayBoundsOnScreen
                    )
                }
                if (swordHoldStartedAtMs > 0L && now - swordHoldStartedAtMs >= SWARM_HOLD_MAX_MS) {
                    return stopSwarmHoldAtMax(currentMode, a11y, roi, now)
                }

                if (roi.mobSwarmKeep) {
                    swarmExitClearStreak = 0
                } else {
                    swarmExitClearStreak += 1
                    if (swarmExitClearStreak >= SWARM_EXIT_DEBOUNCE_READINGS) {
                        swarmHoldState = SwarmHoldState.IDLE
                        swordHoldStartedAtMs = 0L
                        swarmNextTargetProbeAtMs = 0L
                        swarmEnterStreak = 0
                        swarmExitClearStreak = 0
                        resetTargetStateMachine()
                        cameraSettleUntilMs = now + POST_HOLD_RELEASE_SETTLE_MS
                        Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=RELEASED reason=SWARM_CLEARED_DURING_PROBE")
                        return AutoDecision(
                            mode = currentMode,
                            action = "SKIP",
                            reason = "SWARM_RELEASED",
                            crosshairState = CrosshairState.HIDDEN,
                            targetConf = roi.mobSwarmRatio,
                            tapCount = tapCount,
                            lastTapSummary = lastTapSummary,
                            a11yActive = true
                        )
                    }
                }

                return resumeSwarmSwordHold(
                    currentMode = currentMode,
                    a11y = a11y,
                    roi = roi,
                    now = now,
                    screenW = screenW,
                    screenH = screenH,
                    overlayBoundsOnScreen = overlayBoundsOnScreen
                )
            }

            SwarmHoldState.RELEASING -> {
                if (swordHoldInFlight || a11y.isContinuousHoldRunning()) {
                    Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=RELEASING_WAIT_CALLBACK")
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "SWARM_RELEASING",
                        crosshairState = CrosshairState.HIDDEN,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                } else {
                    swarmHoldState = SwarmHoldState.IDLE
                    swordHoldStartedAtMs = 0L
                    swarmEnterStreak = 0
                    swarmExitClearStreak = 0
                    resetTargetStateMachine()
                    cameraSettleUntilMs = now + POST_HOLD_RELEASE_SETTLE_MS
                    Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=RELEASED next=CLICK_TARGET_BTN")
                    AutoDecision(
                        mode = currentMode,
                        action = "SKIP",
                        reason = "SWARM_RELEASED",
                        crosshairState = CrosshairState.HIDDEN,
                        targetConf = roi.mobSwarmRatio,
                        tapCount = tapCount,
                        lastTapSummary = lastTapSummary,
                        a11yActive = true
                    )
                }
            }
        }
    }

    private fun stopSwarmHoldAtMax(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long
    ): AutoDecision {
        swordHoldKeepAlive = false
        swarmEnterStreak = 0
        swarmExitClearStreak = 0
        swarmNextTargetProbeAtMs = 0L
        swarmHoldReentryAllowedAtMs = now + SWARM_HOLD_REENTRY_COOLDOWN_MS
        a11y.requestStopContinuousHold("SWARM_HOLD_MAX_DURATION")

        val holdStillActive = swordHoldInFlight || a11y.isContinuousHoldRunning()
        swarmHoldState = if (holdStillActive) SwarmHoldState.RELEASING else SwarmHoldState.IDLE
        if (!holdStillActive) {
            swordHoldStartedAtMs = 0L
            resetTargetStateMachine()
            cameraSettleUntilMs = now + POST_HOLD_RELEASE_SETTLE_MS
        }

        Log.i(
            TAG,
            "[AUTO] MOB_SWARM_HOLD state=MAX_DURATION_RELEASE cooldownMs=$SWARM_HOLD_REENTRY_COOLDOWN_MS"
        )
        return AutoDecision(
            mode = currentMode,
            action = "SKIP",
            reason = "SWARM_HOLD_MAX_DURATION",
            crosshairState = CrosshairState.HIDDEN,
            targetX = activeSwordX,
            targetY = activeSwordY,
            targetConf = roi.mobSwarmRatio,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    private fun stopSwarmForArrowActive(a11y: PocAccessibilityService) {
        swordHoldKeepAlive = false
        a11y.requestStopContinuousHold("SWARM_ARROW_ACTIVE")
        swarmHoldState = SwarmHoldState.IDLE
        swarmEnterStreak = 0
        swarmExitClearStreak = 0
        swarmNextTargetProbeAtMs = 0L
        swordHoldStartedAtMs = 0L
    }

    private fun startSwarmTargetProbe(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        if (gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning()) {
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "SWARM_PROBE_WAIT_GESTURE",
                crosshairState = CrosshairState.HIDDEN,
                targetConf = roi.mobSwarmRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val safeTarget = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, TARGET_BTN_CANDIDATES)
        if (safeTarget == null) {
            Log.w(TAG, "[AUTO] SWARM_PROBE_TARGET blocked=HUD")
            return resumeSwarmSwordHold(
                currentMode = currentMode,
                a11y = a11y,
                roi = roi,
                now = now,
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )
        }

        val (targetX, targetY) = safeTarget
        gestureStartedAtMs = now
        gestureInFlight = true
        val dispatched = a11y.dispatchTapGesture(
            x = targetX,
            y = targetY,
            durationMs = SHORT_TAP_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onSwarmTargetProbeFinished(completed)
        }
        if (!dispatched) {
            gestureInFlight = false
            gestureStartedAtMs = 0L
            Log.w(TAG, "[AUTO] SWARM_PROBE_TARGET dispatch=rejected")
            return resumeSwarmSwordHold(
                currentMode = currentMode,
                a11y = a11y,
                roi = roi,
                now = SystemClock.elapsedRealtime(),
                screenW = screenW,
                screenH = screenH,
                overlayBoundsOnScreen = overlayBoundsOnScreen
            )
        }

        tapCount += 1
        lastTapSummary = "#$tapCount SWARM_PROBE_TARGET(${targetX.toInt()},${targetY.toInt()})"
        Log.i(
            TAG,
            "[AUTO] SWARM_PROBE_TARGET x=${targetX.toInt()} y=${targetY.toInt()} " +
                "dur=${SHORT_TAP_DURATION_MS}ms"
        )
        return AutoDecision(
            mode = currentMode,
            action = "TAP",
            reason = "SWARM_PROBE_TARGET",
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = targetX,
            targetY = targetY,
            targetConf = roi.mobSwarmRatio,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    @Synchronized
    private fun onSwarmTargetProbeFinished(completed: Boolean) {
        val finishedAt = SystemClock.elapsedRealtime()
        gestureInFlight = false
        gestureStartedAtMs = 0L
        if (mode != AutoMode.LIVE_SINGLE_TAP ||
            reviveStep != ReviveStep.NONE ||
            swarmHoldState != SwarmHoldState.PROBING_TARGET
        ) {
            return
        }

        if (completed) {
            swarmHoldState = SwarmHoldState.WAIT_PROBE_ARROW
            Log.i(TAG, "[AUTO] SWARM_PROBE_TARGET state=WAIT_GREEN_ARROW")
        } else {
            swarmHoldState = SwarmHoldState.HOLDING
            swordHoldKeepAlive = true
            swarmNextTargetProbeAtMs = finishedAt + SWARM_TARGET_PROBE_INTERVAL_MS
            Log.w(TAG, "[AUTO] SWARM_PROBE_TARGET tap=cancelled resume=HOLD")
        }
    }

    private fun resumeSwarmSwordHold(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        if (swordHoldStartedAtMs > 0L && now - swordHoldStartedAtMs >= SWARM_HOLD_MAX_MS) {
            return stopSwarmHoldAtMax(currentMode, a11y, roi, now)
        }

        val safeSword = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, SWORD_BTN_CANDIDATES)
        if (safeSword == null) {
            swordHoldKeepAlive = false
            swarmHoldState = SwarmHoldState.IDLE
            swordHoldStartedAtMs = 0L
            swarmNextTargetProbeAtMs = 0L
            swarmEnterStreak = 0
            swarmExitClearStreak = 0
            resetTargetStateMachine()
            cameraSettleUntilMs = now + POST_HOLD_RELEASE_SETTLE_MS
            Log.w(TAG, "[AUTO] MOB_SWARM_HOLD state=BLOCKED_HUD_AFTER_PROBE")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "HUD_OVER_ESPADA",
                crosshairState = CrosshairState.HIDDEN,
                targetConf = roi.mobSwarmRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        swarmNextTargetProbeAtMs = now + SWARM_TARGET_PROBE_INTERVAL_MS
        swordHoldKeepAlive = true
        return startOrRenewSwordHold(
            currentMode = currentMode,
            a11y = a11y,
            roi = roi,
            now = now,
            swordX = safeSword.first,
            swordY = safeSword.second,
            isRenewal = true
        )
    }

    private fun startOrRenewSwordHold(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        now: Long,
        swordX: Float,
        swordY: Float,
        isRenewal: Boolean
    ): AutoDecision {
        activeSwordX = swordX
        activeSwordY = swordY
        if (!isRenewal || swordHoldStartedAtMs <= 0L) {
            swordHoldStartedAtMs = now
            swarmNextTargetProbeAtMs = now + SWARM_TARGET_PROBE_INTERVAL_MS
        } else if (swarmNextTargetProbeAtMs <= 0L) {
            swarmNextTargetProbeAtMs = now + SWARM_TARGET_PROBE_INTERVAL_MS
        }
        swordHoldKeepAlive = true
        swordHoldInFlight = true
        swordHoldHeartbeatAtMs = now
        swarmHoldState = SwarmHoldState.HOLDING

        val started = a11y.startContinuousHoldGesture(
            x = swordX,
            y = swordY,
            chunkDurationMs = SWORD_HOLD_CHUNK_MS,
            callbackHandler = callbackHandler,
            shouldContinue = { shouldContinueSwordHoldCallback() },
            onChunkHeartbeat = { onSwordHoldHeartbeat() },
            onReleased = { completed: Boolean -> onSwordHoldReleased(completed) }
        )

        if (!started) {
            swordHoldKeepAlive = false
            swordHoldInFlight = false
            swordHoldHeartbeatAtMs = 0L
            swordHoldStartedAtMs = 0L
            swarmNextTargetProbeAtMs = 0L
            swarmHoldState = SwarmHoldState.IDLE
            Log.w(TAG, "[AUTO] MOB_SWARM_HOLD state=DISPATCH_REJECTED x=${swordX.toInt()} y=${swordY.toInt()}")
            return AutoDecision(
                mode = currentMode,
                action = "SKIP",
                reason = "SWARM_HOLD_REJECTED",
                crosshairState = CrosshairState.BLOCKED_NO_A11Y,
                targetX = swordX,
                targetY = swordY,
                targetConf = roi.mobSwarmRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        if (!isRenewal) {
            tapCount += 1
        }
        lastTapSummary = "#$tapCount ESPADA_HOLD(${swordX.toInt()},${swordY.toInt()})"
        val logState = if (isRenewal) "RENEW" else "START"
        Log.i(
            TAG,
            "[AUTO] MOB_SWARM_HOLD state=$logState x=${swordX.toInt()} y=${swordY.toInt()} " +
                "chunkMs=$SWORD_HOLD_CHUNK_MS ratio=${"%.2f".format(roi.mobSwarmRatio)} quads=${roi.mobSwarmActiveQuadrants}"
        )

        return AutoDecision(
            mode = currentMode,
            action = "HOLD",
            reason = "MOB_SWARM_HOLD_$logState",
            crosshairState = CrosshairState.TAPPING_LIVE,
            targetX = swordX,
            targetY = swordY,
            targetConf = roi.mobSwarmRatio,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    @Synchronized
    private fun shouldContinueSwordHoldCallback(): Boolean {
        return mode == AutoMode.LIVE_SINGLE_TAP &&
            reviveStep == ReviveStep.NONE &&
            swarmHoldState == SwarmHoldState.HOLDING &&
            swordHoldKeepAlive
    }

    @Synchronized
    private fun onSwordHoldHeartbeat() {
        swordHoldHeartbeatAtMs = SystemClock.elapsedRealtime()
    }

    @Synchronized
    private fun onSwordHoldReleased(completed: Boolean) {
        val finishedAt = SystemClock.elapsedRealtime()
        swordHoldInFlight = false
        swordHoldHeartbeatAtMs = 0L
        if (swarmHoldState == SwarmHoldState.RELEASING) {
            swarmHoldState = SwarmHoldState.IDLE
            swordHoldStartedAtMs = 0L
            swarmNextTargetProbeAtMs = 0L
            swarmEnterStreak = 0
            swarmExitClearStreak = 0
            if (mode == AutoMode.LIVE_SINGLE_TAP && reviveStep == ReviveStep.NONE) {
                resetTargetStateMachine()
                cameraSettleUntilMs = finishedAt + POST_HOLD_RELEASE_SETTLE_MS
            }
            Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=RELEASED completed=$completed next=CLICK_TARGET_BTN")
        } else {
            Log.i(TAG, "[AUTO] MOB_SWARM_HOLD state=CHUNK_ENDED completed=$completed keepAlive=$swordHoldKeepAlive")
        }
    }

    // ==================== AÇÕES DO CICLO NORMAL (ALVO -> SETA VERDE) ====================
    private fun executeClickTargetBtn(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        roi: GreenArrowRoiResult,
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        val safePt = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, TARGET_BTN_CANDIDATES)
        if (safePt == null) {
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
                targetX = TARGET_BTN_X_FRAC * screenW,
                targetY = TARGET_BTN_Y_FRAC * screenH,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val (targetBtnX, targetBtnY) = safePt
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
                refreshWaitDeadline = true,
                refreshWaitGoneStart = false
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
        if (
            currentMode == AutoMode.LIVE_SINGLE_TAP &&
            !jewelModeEnabled &&
            jewelTeleportStep == JewelTeleportStep.NONE &&
            !jewelTeleportAbortContainmentActive &&
            reviveStep == ReviveStep.NONE &&
            postMoveBuffStep == PostMoveBuffStep.NONE &&
            !roi.greenArrowVisible &&
            now >= normalNoArrowReturnCooldownUntilMs &&
            normalRedTargetNoArrowStartedAtMs == 0L
        ) {
            normalRedTargetNoArrowStartedAtMs = now
        }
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
        screenW: Int,
        screenH: Int,
        overlayBoundsOnScreen: RectF
    ): AutoDecision {
        val safePt = resolveSafeTapPoint(screenW, screenH, overlayBoundsOnScreen, ATTACK_ARROW_CANDIDATES)
        if (safePt == null) {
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
                targetX = ATTACK_ARROW_X_FRAC * screenW,
                targetY = ATTACK_ARROW_Y_FRAC * screenH,
                targetConf = roi.greenRatio,
                tapCount = tapCount,
                lastTapSummary = lastTapSummary,
                a11yActive = true
            )
        }

        val (attackArrowX, attackArrowY) = safePt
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
                refreshWaitDeadline = false,
                refreshWaitGoneStart = true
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
        waitArrowGoneStartedAtMs = now
        lastArrowClickAtMs = now
        arrowClickGraceUntilMs = now + SWARM_ARROW_CLICK_GRACE_MS
        targetState = TargetAttackState.WAIT_ARROW_GONE
        tapCount += 1
        lastTapSummary = "#$tapCount SETA(${attackArrowX.toInt()},${attackArrowY.toInt()})"

        logTargetMode(
            state = TargetAttackState.CLICK_ATTACK_ARROW,
            roi = roi,
            extra = "action=TAP x=${attackArrowX.toInt()} y=${attackArrowY.toInt()} dur=${SHORT_TAP_DURATION_MS}ms next=WAIT_ARROW_GONE"
        )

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
        refreshWaitDeadline: Boolean,
        refreshWaitGoneStart: Boolean
    ) {
        val finishedAt = SystemClock.elapsedRealtime()
        gestureInFlight = false
        gestureStartedAtMs = 0L
        if (mode == AutoMode.LIVE_SINGLE_TAP && reviveStep == ReviveStep.NONE) {
            if (refreshWaitDeadline && targetState == TargetAttackState.WAIT_ARROW_APPEAR) {
                waitArrowDeadlineMs = finishedAt + WAIT_ARROW_APPEAR_TIMEOUT_MS
            }
            if (refreshWaitGoneStart && targetState == TargetAttackState.WAIT_ARROW_GONE) {
                waitArrowGoneStartedAtMs = finishedAt
            }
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

    private fun tryDispatchRoamStick(
        currentMode: AutoMode,
        a11y: PocAccessibilityService,
        screenW: Int,
        screenH: Int,
        safeOverlay: RectF?,
        attempts: Int,
        elapsedMs: Long,
        targetConf: Float
    ): AutoDecision? {
        if (currentMode != AutoMode.LIVE_SINGLE_TAP ||
            gestureInFlight ||
            swordHoldInFlight ||
            a11y.isContinuousHoldRunning() ||
            SystemClock.elapsedRealtime() < roamStickReentryAllowedAtMs
        ) {
            return null
        }

        val segment = computeSafeRoamStickSegment(screenW, screenH, safeOverlay) ?: return null
        val now = SystemClock.elapsedRealtime()
        gestureStartedAtMs = now
        gestureInFlight = true
        roamStickInFlight = true
        cameraSettleUntilMs = now + ROAM_STICK_DURATION_MS + ROAM_STICK_SETTLE_MS

        val dispatched = a11y.dispatchRoamStickGesture(
            startX = segment.startX,
            startY = segment.startY,
            endX = segment.endX,
            endY = segment.endY,
            durationMs = ROAM_STICK_DURATION_MS,
            callbackHandler = callbackHandler
        ) { completed ->
            onRoamStickFinished(completed, segment.angleDegrees)
        }

        if (!dispatched) {
            roamStickInFlight = false
            gestureInFlight = false
            gestureStartedAtMs = 0L
            cameraSettleUntilMs = 0L
            return null
        }

        nextRoamStickAngleIndex = (nextRoamStickAngleIndex + 1) % ROAM_STICK_ANGLES_DEGREES.size
        Log.i(
            TAG,
            "[AUTO] ROAM_STICK angle=${segment.angleDegrees} dur=${ROAM_STICK_DURATION_MS}ms " +
                "attempts=$attempts elapsed=${elapsedMs}ms from=(${segment.startX.toInt()},${segment.startY.toInt()}) " +
                "to=(${segment.endX.toInt()},${segment.endY.toInt()})"
        )
        return AutoDecision(
            mode = currentMode,
            action = "ROAM_STICK",
            reason = "NO_TARGET_${attempts}_ATTEMPTS",
            crosshairState = CrosshairState.HIDDEN,
            targetConf = targetConf,
            tapCount = tapCount,
            lastTapSummary = lastTapSummary,
            a11yActive = true
        )
    }

    private fun computeSafeRoamStickSegment(
        screenW: Int,
        screenH: Int,
        safeOverlay: RectF?
    ): RoamStickSegment? {
        if (screenW < 320 || screenH < 320) return null

        val startX = screenW * ROAM_STICK_CENTER_X_FRAC
        val startY = screenH * ROAM_STICK_CENTER_Y_FRAC
        val radius = (screenH * 0.055f).coerceIn(28f, 64f)
        val angleDegrees = ROAM_STICK_ANGLES_DEGREES[nextRoamStickAngleIndex]
        val angleRadians = Math.toRadians(angleDegrees.toDouble())
        val endX = startX + (cos(angleRadians) * radius).toFloat()
        val endY = startY + (sin(angleRadians) * radius).toFloat()
        val pathBounds = RectF(
            min(startX, endX) - 16f,
            min(startY, endY) - 16f,
            max(startX, endX) + 16f,
            max(startY, endY) + 16f
        )

        if (pathBounds.left < 0f || pathBounds.top < 0f ||
            pathBounds.right > screenW || pathBounds.bottom > screenH
        ) {
            return null
        }
        if (safeOverlay != null &&
            safeOverlay.left < pathBounds.right &&
            safeOverlay.right > pathBounds.left &&
            safeOverlay.top < pathBounds.bottom &&
            safeOverlay.bottom > pathBounds.top
        ) {
            return null
        }

        return RoamStickSegment(startX, startY, endX, endY, angleDegrees)
    }

    @Synchronized
    private fun onRoamStickFinished(completed: Boolean, angleDegrees: Int) {
        if (!roamStickInFlight) return

        val finishedAt = SystemClock.elapsedRealtime()
        roamStickInFlight = false
        gestureInFlight = false
        gestureStartedAtMs = 0L
        cameraSettleUntilMs = if (
            completed &&
            mode == AutoMode.LIVE_SINGLE_TAP &&
            reviveStep == ReviveStep.NONE &&
            swarmHoldState == SwarmHoldState.IDLE
        ) {
            roamStickReentryAllowedAtMs = finishedAt + ROAM_STICK_REENTRY_COOLDOWN_MS
            resetNoTargetTracking()
            finishedAt + ROAM_STICK_SETTLE_MS
        } else {
            roamStickReentryAllowedAtMs = 0L
            0L
        }
        Log.i(
            TAG,
            "[AUTO] ROAM_STICK_${if (completed) "DONE" else "CANCELLED"} angle=$angleDegrees " +
                "settle=${if (completed) ROAM_STICK_SETTLE_MS else 0L}ms"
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
        targetConf: Float
    ): AutoDecision? {
        if (currentMode != AutoMode.LIVE_SINGLE_TAP || gestureInFlight || swordHoldInFlight || a11y.isContinuousHoldRunning()) {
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
        cameraSettleUntilMs = if (completed && mode == AutoMode.LIVE_SINGLE_TAP && reviveStep == ReviveStep.NONE) {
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
