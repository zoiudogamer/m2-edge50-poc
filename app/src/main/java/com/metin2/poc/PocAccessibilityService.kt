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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "[A11Y] PocAccessibilityService conectado e pronto para gestos.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Não inspeciona árvore de views (privacidade e zero custo de CPU)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        // Kill-switch físico: Volume Down desliga imediatamente a automação caso esteja ativa
        if (event?.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            emergencyStopListener?.invoke()
        }
        return false // Não consome o botão de volume do sistema
    }

    fun dispatchTapGesture(
        x: Float,
        y: Float,
        durationMs: Long,
        callbackHandler: Handler?,
        onFinished: (completed: Boolean) -> Unit
    ): Boolean {
        val safeDuration = durationMs.coerceIn(40L, 10_000L)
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
        Log.w(TAG, "[A11Y] PocAccessibilityService interrompido.")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "[A11Y] PocAccessibilityService finalizado.")
        super.onDestroy()
    }
}
