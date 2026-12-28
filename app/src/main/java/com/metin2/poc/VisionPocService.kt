package com.metin2.poc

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
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

class VisionPocService : Service() {

    companion object {
        private const val TAG = "M2POC"
        private const val LOOP_INTERVAL_MS = 330L // ~3.0 FPS (idêntico ao LOOP_DELAY=0.35s do PC)
        private const val TARGET_CAPTURE_MAX_DIM = 640 // Escala direto no VirtualDisplay p/ evitar downscale em CPU
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var detector: Yolo11TfliteDetector? = null

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var hudView: TextView? = null
    private var frameBitmap: Bitmap? = null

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

        setupOverlayHud()
        startCapturePipeline(resultCode, resultData)
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Se o celular rotacionar (Retrato <-> Paisagem), realinha VirtualDisplay e ImageReader
        workerHandler?.post { syncDisplayGeometryIfNeeded() }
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
            .setContentText("Capturando a ~3 FPS (toque em PARAR para sair)")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .addAction(stopAction)
            .build()

        startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun setupOverlayHud() {
        if (hudView != null) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        hudView = TextView(this).apply {
            text = "M2 POC: inicializando modelo YOLO11n..."
            textSize = 11f
            setTextColor(Color.GREEN)
            setBackgroundColor(0xD9000000.toInt())
            setPadding(20, 10, 20, 10)
            setOnClickListener { stopSelf() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 32
            y = 24
        }
        windowManager?.addView(hudView, params)
    }

    private fun readPhysicalScreenSize(): Pair<Int, Int> {
        val bounds = windowManager!!.maximumWindowMetrics.bounds
        return bounds.width() to bounds.height()
    }

    private fun computeCaptureSize(realW: Int, realH: Int): Pair<Int, Int> {
        val maxSide = maxOf(realW, realH).coerceAtLeast(1)
        val scale = (TARGET_CAPTURE_MAX_DIM.toFloat() / maxSide).coerceAtMost(1.0f)
        // Dimensões pares p/ alinhamento ideal do SurfaceFlinger/Adreno (ex.: 2712x1220 -> 640x288)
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
        workerHandler?.post {
            try {
                detector = Yolo11TfliteDetector(applicationContext)
                loopTick()
            } catch (t: Throwable) {
                Log.e(TAG, "Falha fatal ao carregar modelo TFLite", t)
                mainHandler.post {
                    hudView?.setTextColor(Color.RED)
                    hudView?.text = "ERRO TFLite: ${t.javaClass.simpleName}: ${t.message}"
                }
            }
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

        // Android 14+: redimensiona o mesmo VirtualDisplay sem recriar a sessão MediaProjection
        virtualDisplay?.resize(newCapW, newCapH, newDpi)
        virtualDisplay?.surface = newReader.surface
        oldReader?.close()

        imageReader = newReader
        curRealW = newRealW
        curRealH = newRealH
        curCapW = newCapW
        curCapH = newCapH
    }

    private fun loopTick() {
        if (!running) return
        syncDisplayGeometryIfNeeded()

        val image = imageReader?.acquireLatestImage()
        if (image != null) {
            try {
                val imgW = image.width
                val imgH = image.height
                val plane = image.planes[0]
                val rowPadding = plane.rowStride - plane.pixelStride * imgW
                val strideWidth = imgW + rowPadding / plane.pixelStride

                if (frameBitmap == null || frameBitmap?.width != strideWidth || frameBitmap?.height != imgH) {
                    frameBitmap?.recycle()
                    frameBitmap = Bitmap.createBitmap(strideWidth, imgH, Bitmap.Config.ARGB_8888)
                }
                plane.buffer.rewind()
                frameBitmap!!.copyPixelsFromBuffer(plane.buffer)

                val res = detector!!.detect(
                    rawBufferBitmap = frameBitmap!!,
                    validSrcW = imgW,
                    validSrcH = imgH,
                    realScreenW = curRealW,
                    realScreenH = curRealH
                )

                val (color, msg) = when {
                    res.errorMsg != null -> Color.YELLOW to "AVISO: ${res.errorMsg}"
                    res.isBlackFrame -> Color.RED to "TELA PRETA (selecione 'Tela inteira' no popup) | ${res.backend}"
                    else -> {
                        val nearest = res.stones.firstOrNull()
                        val targetTxt = if (nearest != null) {
                            " | Alvo1:(${nearest.screenCenterX.toInt()},${nearest.screenCenterY.toInt()}) c=${"%.2f".format(nearest.conf)}"
                        } else ""
                        val txt = "[${res.backend} | ${res.gpuStatus}] " +
                            "prep/run/post:${res.prepMs}/${res.runMs}/${res.postMs}ms (tot:${res.inferenceMs}ms) | " +
                            "Pedras:${res.stones.size}$targetTxt | maxRaw:${"%.2f".format(res.maxRawConf)}"
                        Color.GREEN to txt
                    }
                }

                mainHandler.post {
                    hudView?.setTextColor(color)
                    hudView?.text = msg
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Erro no loopTick", t)
            } finally {
                image.close()
            }
        }
        workerHandler?.postDelayed({ loopTick() }, LOOP_INTERVAL_MS)
    }

    override fun onDestroy() {
        running = false
        workerHandler?.removeCallbacksAndMessages(null)
        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        workerThread?.quitSafely()
        detector?.close()
        frameBitmap?.recycle()
        frameBitmap = null
        hudView?.let { runCatching { windowManager?.removeView(it) } }
        hudView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
