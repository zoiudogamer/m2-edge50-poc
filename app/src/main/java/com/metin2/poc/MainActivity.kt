package com.metin2.poc

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusLabel: TextView

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        proceedWithOverlayAndProjection()
    }

    private val overlaySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            requestMediaProjection()
        } else {
            statusLabel.setTextColor(Color.RED)
            statusLabel.text = "Permissão 'Sobrepor a outros apps' negada. Ative para exibir o HUD de FPS."
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, VisionPocService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("RESULT_DATA", result.data)
            }
            ContextCompat.startForegroundService(this, svcIntent)
            finish() // Fecha a Activity; apenas a pílula flutuante permanece ativa sobre o jogo
        } else {
            statusLabel.setTextColor(Color.RED)
            statusLabel.text = "Captura de tela cancelada."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val title = TextView(this).apply {
            text = "Metin2 Vision POC — Fase 1 (Visão + Automação de Teste)"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val instructions = TextView(this).apply {
            text = "IMPORTANTE (Compatível com Pocophone F1 Android 9/10 e Android 11+):\n" +
                "1. Autorize a captura de tela no popup do sistema (em Android 14+, escolha 'TELA INTEIRA').\n" +
                "2. A automação inicia sempre em AUTO:OFF. Use os botões do overlay p/ alternar OFF -> DRY -> LIVE.\n" +
                "3. Para usar LIVE, ative 'Autofarm AutoTap' em Acessibilidade (na MIUI/Poco F1, também autorize 'Exibir janelas pop-up' se solicitado).\n" +
                "4. Pausa rápida: botão físico VOLUME - volta imediatamente para AUTO:OFF."
            textSize = 12.5f
            setTextColor(Color.LTGRAY)
            setPadding(0, 14, 0, 16)
        }

        statusLabel = TextView(this).apply {
            text = buildA11yStatusText()
            textSize = 13f
            setTextColor(Color.CYAN)
            setPadding(0, 0, 0, 16)
        }

        val a11yBtn = Button(this).apply {
            text = "ABRIR CONFIGURAÇÕES DE ACESSIBILIDADE (OPCIONAL P/ MODO LIVE)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val startBtn = Button(this).apply {
            text = "INICIAR CAPTURA + OVERLAY (AUTO INICIA OFF)"
            setOnClickListener { onStartClicked() }
        }

        val stopBtn = Button(this).apply {
            text = "PARAR SERVIÇO (SE ATIVO)"
            setOnClickListener {
                stopService(Intent(this@MainActivity, VisionPocService::class.java))
                statusLabel.setTextColor(Color.YELLOW)
                statusLabel.text = "Serviço encerrado."
            }
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 28, 64, 28)
            addView(title)
            addView(instructions)
            addView(statusLabel)
            addView(startBtn)
            addView(a11yBtn)
            addView(stopBtn)
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(18, 22, 28))
            addView(content)
        }
        setContentView(scroll)
    }

    private fun onStartClicked() {
        val modelExists = try {
            assets.open("best_640_fp16.tflite").close()
            true
        } catch (_: Exception) {
            false
        }
        if (!modelExists) {
            statusLabel.setTextColor(Color.RED)
            statusLabel.text = "ERRO: 'best_640_fp16.tflite' não encontrado em app/src/main/assets/!"
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            proceedWithOverlayAndProjection()
        }
    }

    private fun proceedWithOverlayAndProjection() {
        if (!Settings.canDrawOverlays(this)) {
            val pkgIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            try {
                overlaySettingsLauncher.launch(pkgIntent)
            } catch (_: Exception) {
                overlaySettingsLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            }
            return
        }
        requestMediaProjection()
    }

    override fun onResume() {
        super.onResume()
        if (::statusLabel.isInitialized) {
            statusLabel.setTextColor(if (PocAccessibilityService.isActive()) Color.GREEN else Color.CYAN)
            statusLabel.text = buildA11yStatusText()
        }
    }

    private fun buildA11yStatusText(): String {
        return if (PocAccessibilityService.isActive()) {
            "Pronto. Acessibilidade ATIVA (modos OFF / DRY / LIVE disponíveis)."
        } else {
            "Pronto. Acessibilidade INATIVA (OFF e DRY_RUN funcionam; ative p/ usar LIVE_SINGLE_TAP)."
        }
    }

    private fun requestMediaProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
