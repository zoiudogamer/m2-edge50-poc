package com.metin2.poc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

class PocAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "M2POC"

        @Volatile
        var instance: PocAccessibilityService? = null
            private set

        @Volatile
        var emergencyStopListener: (() -> Unit)? = null

        fun isActive(): Boolean = instance != null
    }

    private val holdLock = Any()
    private var activeHoldSessionId = 0
    private var holdRunning = false
    private var holdStopRequested = false
    private val roamLock = Any()
    private var activeRoamSessionId = 0
    private var roamGestureRunning = false
    private var roamStopRequested = false
    private var roamStartX = 0f
    private var roamStartY = 0f

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "[A11Y] PocAccessibilityService conectado e pronto para gestos.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Não inspeciona árvore de views (privacidade e zero custo de CPU)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        // Kill-switch físico: Volume Down desliga a automação e interrompe holds e gestos ativos
        if (event?.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            requestStopContinuousHold("VOLUME_DOWN_EMERGENCY")
            requestStopRoamStickGesture("VOLUME_DOWN_EMERGENCY")
            emergencyStopListener?.invoke()
        }
        return false // Não consome o botão de volume do sistema
    }

    fun dispatchRoamStickGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        callbackHandler: Handler?,
        onFinished: (completed: Boolean) -> Unit
    ): Boolean {
        val sessionId: Int
        synchronized(roamLock) {
            if (roamGestureRunning) {
                return false
            }
            activeRoamSessionId += 1
            sessionId = activeRoamSessionId
            roamGestureRunning = true
            roamStopRequested = false
            roamStartX = startX
            roamStartY = startY
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 1_000L)))
            .build()

        return try {
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        finishRoamSession(sessionId, true, onFinished)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        finishRoamSession(sessionId, false, onFinished)
                    }
                },
                callbackHandler
            )
            if (!accepted) {
                finishRoamSession(sessionId, false, onFinished)
                Log.w(TAG, "[A11Y] dispatchRoamStickGesture retornou false.")
            }
            accepted
        } catch (t: Throwable) {
            finishRoamSession(sessionId, false, onFinished)
            Log.e(TAG, "[A11Y] Exceção ao disparar gesto de caminhada pelo analógico.", t)
            false
        }
    }

    fun requestStopRoamStickGesture(reason: String = "STOP"): Boolean {
        val releasePoint = synchronized(roamLock) {
            if (!roamGestureRunning || roamStopRequested) {
                return false
            }
            roamStopRequested = true
            Pair(roamStartX, roamStartY)
        }

        val releasePath = Path().apply {
            moveTo(releasePoint.first, releasePoint.second)
            lineTo(releasePoint.first + 1f, releasePoint.second)
        }
        val releaseGesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(releasePath, 0L, 60L))
            .build()

        val accepted = try {
            dispatchGesture(releaseGesture, null, null)
        } catch (t: Throwable) {
            Log.e(TAG, "[A11Y] Exceção ao interromper gesto de caminhada (reason=$reason).", t)
            false
        }
        if (accepted) {
            Log.i(TAG, "[A11Y] Gesto de caminhada interrompido (reason=$reason).")
        } else {
            synchronized(roamLock) {
                if (roamGestureRunning) {
                    roamStopRequested = false
                }
            }
            Log.w(TAG, "[A11Y] Não foi possível despachar a liberação do analógico (reason=$reason).")
        }
        return accepted
    }

    private fun finishRoamSession(
        sessionId: Int,
        completed: Boolean,
        onFinished: (completed: Boolean) -> Unit
    ) {
        val shouldNotify = synchronized(roamLock) {
            if (activeRoamSessionId == sessionId && roamGestureRunning) {
                roamGestureRunning = false
                roamStopRequested = false
                true
            } else {
                false
            }
        }
        if (shouldNotify) {
            onFinished(completed)
        }
    }

    fun isContinuousHoldRunning(): Boolean = synchronized(holdLock) { holdRunning }

    fun requestStopContinuousHold(reason: String = "STOP") {
        val wasRunning = synchronized(holdLock) {
            if (holdRunning && !holdStopRequested) {
                holdStopRequested = true
                true
            } else {
                false
            }
        }
        if (wasRunning) {
            Log.i(TAG, "[A11Y] Solicitação de término do hold contínuo (reason=$reason)")
        }
    }

    /**
     * Mantém pressionado o ponto (x, y) por janelas curtas renováveis (~550ms) usando StrokeDescription
     * contínuo (continueStroke) com fallback p/ chunks renovados, permitindo liberação rápida e segura
     * sem bloquear VOLUME_DOWN nem travar gestureInFlight.
     */
    fun startContinuousHoldGesture(
        x: Float,
        y: Float,
        chunkDurationMs: Long = 550L,
        callbackHandler: Handler?,
        shouldContinue: () -> Boolean,
        onChunkHeartbeat: () -> Unit,
        onReleased: (completed: Boolean) -> Unit
    ): Boolean {
        val sessionId: Int
        synchronized(holdLock) {
            if (holdRunning) {
                return false
            }
            activeHoldSessionId += 1
            sessionId = activeHoldSessionId
            holdRunning = true
            holdStopRequested = false
        }

        val safeChunkMs = chunkDurationMs.coerceIn(250L, 1_500L)
        val holdPath = Path().apply { moveTo(x, y) }

        val started = dispatchHoldChunk(
            sessionId = sessionId,
            holdPath = holdPath,
            x = x,
            y = y,
            chunkMs = safeChunkMs,
            prevStroke = null,
            useWillContinue = true,
            callbackHandler = callbackHandler,
            shouldContinue = shouldContinue,
            onChunkHeartbeat = onChunkHeartbeat,
            onReleased = onReleased
        ) || dispatchHoldChunk(
            sessionId = sessionId,
            holdPath = holdPath,
            x = x,
            y = y,
            chunkMs = safeChunkMs,
            prevStroke = null,
            useWillContinue = false,
            callbackHandler = callbackHandler,
            shouldContinue = shouldContinue,
            onChunkHeartbeat = onChunkHeartbeat,
            onReleased = onReleased
        )

        if (!started) {
            synchronized(holdLock) {
                if (activeHoldSessionId == sessionId) {
                    holdRunning = false
                    holdStopRequested = false
                }
            }
        }
        return started
    }

    private fun finishHoldSession(
        sessionId: Int,
        completed: Boolean,
        onReleased: (completed: Boolean) -> Unit
    ) {
        val shouldNotify = synchronized(holdLock) {
            if (activeHoldSessionId == sessionId && holdRunning) {
                holdRunning = false
                holdStopRequested = false
                true
            } else {
                false
            }
        }
        if (shouldNotify) {
            onReleased(completed)
        }
    }

    private fun dispatchHoldReleaseTail(
        sessionId: Int,
        holdPath: Path,
        prevStroke: GestureDescription.StrokeDescription,
        callbackHandler: Handler?,
        onReleased: (completed: Boolean) -> Unit
    ) {
        try {
            val tailStroke = prevStroke.continueStroke(holdPath, 0L, 40L, false)
            val tailGesture = GestureDescription.Builder().addStroke(tailStroke).build()
            val accepted = dispatchGesture(
                tailGesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        finishHoldSession(sessionId, true, onReleased)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        finishHoldSession(sessionId, false, onReleased)
                    }
                },
                callbackHandler
            )
            if (!accepted) {
                finishHoldSession(sessionId, false, onReleased)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "[A11Y] Exceção ao finalizar cauda do hold; liberando sessão.", t)
            finishHoldSession(sessionId, false, onReleased)
        }
    }

    private fun dispatchHoldChunk(
        sessionId: Int,
        holdPath: Path,
        x: Float,
        y: Float,
        chunkMs: Long,
        prevStroke: GestureDescription.StrokeDescription?,
        useWillContinue: Boolean,
        callbackHandler: Handler?,
        shouldContinue: () -> Boolean,
        onChunkHeartbeat: () -> Unit,
        onReleased: (completed: Boolean) -> Unit
    ): Boolean {
        val aborted = synchronized(holdLock) {
            activeHoldSessionId != sessionId || !holdRunning || holdStopRequested
        }
        if (aborted) {
            return false
        }

        return try {
            val stroke = if (useWillContinue) {
                prevStroke?.continueStroke(holdPath, 0L, chunkMs, true)
                    ?: GestureDescription.StrokeDescription(holdPath, 0L, chunkMs, true)
            } else {
                GestureDescription.StrokeDescription(holdPath, 0L, chunkMs, false)
            }
            val gesture = GestureDescription.Builder().addStroke(stroke).build()

            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onChunkHeartbeat()
                        val stopNow = synchronized(holdLock) {
                            activeHoldSessionId != sessionId || !holdRunning || holdStopRequested
                        } || !shouldContinue()

                        if (stopNow) {
                            if (useWillContinue) {
                                dispatchHoldReleaseTail(
                                    sessionId = sessionId,
                                    holdPath = holdPath,
                                    prevStroke = stroke,
                                    callbackHandler = callbackHandler,
                                    onReleased = onReleased
                                )
                            } else {
                                finishHoldSession(sessionId, true, onReleased)
                            }
                            return
                        }

                        val renewed = dispatchHoldChunk(
                            sessionId = sessionId,
                            holdPath = holdPath,
                            x = x,
                            y = y,
                            chunkMs = chunkMs,
                            prevStroke = if (useWillContinue) stroke else null,
                            useWillContinue = useWillContinue,
                            callbackHandler = callbackHandler,
                            shouldContinue = shouldContinue,
                            onChunkHeartbeat = onChunkHeartbeat,
                            onReleased = onReleased
                        ) || (useWillContinue && dispatchHoldChunk(
                            sessionId = sessionId,
                            holdPath = holdPath,
                            x = x,
                            y = y,
                            chunkMs = chunkMs,
                            prevStroke = null,
                            useWillContinue = false,
                            callbackHandler = callbackHandler,
                            shouldContinue = shouldContinue,
                            onChunkHeartbeat = onChunkHeartbeat,
                            onReleased = onReleased
                        ))

                        if (!renewed) {
                            finishHoldSession(sessionId, false, onReleased)
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        finishHoldSession(sessionId, false, onReleased)
                    }
                },
                callbackHandler
            )
            if (!accepted) {
                Log.w(
                    TAG,
                    "[A11Y] dispatchHoldChunk retornou false em (${x.toInt()}, ${y.toInt()}) willContinue=$useWillContinue"
                )
            }
            accepted
        } catch (t: Throwable) {
            Log.w(
                TAG,
                "[A11Y] Exceção em dispatchHoldChunk (${x.toInt()}, ${y.toInt()}) willContinue=$useWillContinue",
                t
            )
            false
        }
    }

    fun dispatchTapGesture(
        x: Float,
        y: Float,
        durationMs: Long,
        callbackHandler: Handler?,
        onFinished: (completed: Boolean) -> Unit
    ): Boolean {
        val maxAllowed = GestureDescription.getMaxGestureDuration().coerceAtMost(10_000L)
        val safeDuration = durationMs.coerceIn(40L, maxAllowed)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return try {
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onFinished(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onFinished(false)
                    }
                },
                callbackHandler
            )
            if (!accepted) {
                Log.w(TAG, "[A11Y] dispatchGesture retornou false para (${x.toInt()}, ${y.toInt()})")
            }
            accepted
        } catch (t: Throwable) {
            Log.e(TAG, "[A11Y] Exceção ao disparar gesto em (${x.toInt()}, ${y.toInt()})", t)
            false
        }
    }

    fun dispatchSwipeGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 250L,
        callbackHandler: Handler?,
        onFinished: (completed: Boolean) -> Unit
    ): Boolean {
        val safeDuration = durationMs.coerceIn(80L, 1_000L)
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return try {
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onFinished(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onFinished(false)
                    }
                },
                callbackHandler
            )
            if (!accepted) {
                Log.w(
                    TAG,
                    "[A11Y] dispatchSwipeGesture retornou false para " +
                        "(${startX.toInt()}, ${startY.toInt()}) -> (${endX.toInt()}, ${endY.toInt()})"
                )
            }
            accepted
        } catch (t: Throwable) {
            Log.e(
                TAG,
                "[A11Y] Exceção ao disparar swipe " +
                    "(${startX.toInt()}, ${startY.toInt()}) -> (${endX.toInt()}, ${endY.toInt()})",
                t
            )
            false
        }
    }

    override fun onInterrupt() {
        requestStopContinuousHold("SERVICE_INTERRUPT")
        requestStopRoamStickGesture("SERVICE_INTERRUPT")
        Log.w(TAG, "[A11Y] PocAccessibilityService interrompido.")
    }

    override fun onDestroy() {
        requestStopContinuousHold("SERVICE_DESTROY")
        requestStopRoamStickGesture("SERVICE_DESTROY")
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "[A11Y] PocAccessibilityService finalizado.")
        super.onDestroy()
    }
}
