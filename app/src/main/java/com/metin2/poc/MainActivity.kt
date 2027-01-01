package com.metin2.poc

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 16, 24, 24)
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28, 24, 28, 24)
            setBackgroundColor(Color.rgb(18, 22, 28))
            addView(TextView(this@MainActivity).apply {
                text = "XY Touch Probe"
                textSize = 26f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })
            addView(status)
            addButton("Permitir overlay flutuante") { requestOverlayPermission() }
            addButton("Habilitar inspeção de toque") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            addButton("Iniciar / atualizar bolha") { startProbe() }
            addButton("Ocultar bolha") { ProbeAccessibilityService.instance?.hideOverlay() }
        })
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        if (Settings.canDrawOverlays(this)) {
            ProbeAccessibilityService.instance?.showOverlay()
        }
    }

    private fun LinearLayout.addButton(label: String, onClick: () -> Unit) {
        addView(Button(this@MainActivity).apply {
            text = label
            setOnClickListener { onClick() }
        })
    }

    private fun requestOverlayPermission() {
        if (Settings.canDrawOverlays(this)) {
            refreshStatus()
            return
        }
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun startProbe() {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        val service = ProbeAccessibilityService.instance
        if (service == null) {
            status.text = "Ative XY Touch Probe nas Configuracoes de Acessibilidade e volte para iniciar a bolha."
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        service.showOverlay()
        refreshStatus()
    }

    private fun refreshStatus() {
        val overlayAllowed = Settings.canDrawOverlays(this)
        val inspectorEnabled = ProbeAccessibilityService.isEnabled(this)
        val apiMessage = if (android.os.Build.VERSION.SDK_INT >= 34) {
            "Captura de toque pronta para Android 14+."
        } else {
            "Captura sobre outros apps requer Android 14 (API 34) ou superior."
        }
        status.text = "Overlay: ${if (overlayAllowed) "permitido" else "nao permitido"}\n" +
            "Inspecao de toque: ${if (inspectorEnabled) "ativada" else "desativada"}\n" +
            "$apiMessage\n\n" +
            "A bolha fica no canto superior esquerdo por padrao. Toques fora dela continuam indo para o jogo. Use CONGELAR para ler com calma e COPIAR para copiar xFrac, yFrac."
    }
}
