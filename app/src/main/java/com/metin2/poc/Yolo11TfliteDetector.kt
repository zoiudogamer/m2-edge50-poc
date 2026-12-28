package com.metin2.poc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

data class StoneBox(
    val screenCenterX: Float,
    val screenCenterY: Float,
    val conf: Float,
    val classId: Int
)

data class PocResult(
    val inferenceMs: Long,
    val backend: String,
    val outShapeStr: String,
    val stones: List<StoneBox>,
    val maxRawConf: Float,
    val isBlackFrame: Boolean,
    val errorMsg: String? = null
)

class Yolo11TfliteDetector(context: Context, modelAsset: String = "best_640_fp16.tflite") {

    companion object {
        private const val TAG = "M2POC"
    }

    private enum class OutputLayout { CHANNELS_FIRST, ANCHORS_FIRST, POST_NMS, UNSUPPORTED }

    private var interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null
    val backendName: String
    val outShapeSummary: String

    private val inputW: Int
    private val inputH: Int
    private val outShape: IntArray
    private val outputLayout: OutputLayout

    private val letterboxBmp: Bitmap
    private val canvas: Canvas
    private val bgPaint = Paint().apply { color = Color.rgb(114, 114, 114) }
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val pixels: IntArray
    private val inputBuffer: ByteBuffer
    private val outputBuffer: ByteBuffer

    init {
        val modelBuffer = loadModelBuffer(context, modelAsset)

        // 1) Tenta inicializar + rodar 1 warmup real na GPU Adreno 720; fallback limpo p/ CPU XNNPACK 4T
        var activeInterpreter: Interpreter? = null
        var activeBackend = "CPU-XNNPACK-4T"

        try {
            val compat = CompatibilityList()
            if (compat.isDelegateSupportedOnThisDevice) {
                val delegate = GpuDelegate(compat.bestOptionsForThisDevice)
                val gpuOpts = Interpreter.Options().addDelegate(delegate)
                val candidate = Interpreter(modelBuffer, gpuOpts)
                val inBytes = candidate.getInputTensor(0).numBytes()
                val outBytes = candidate.getOutputTensor(0).numBytes()
                val dummyIn = ByteBuffer.allocateDirect(inBytes).order(ByteOrder.nativeOrder())
                val dummyOut = ByteBuffer.allocateDirect(outBytes).order(ByteOrder.nativeOrder())
                candidate.run(dummyIn, dummyOut) // Warmup valida compilação de shaders na GPU
                gpuDelegate = delegate
                activeInterpreter = candidate
                activeBackend = "Adreno720-GPU"
                Log.i(TAG, "GpuDelegate inicializado e validado no warmup com sucesso.")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GpuDelegate indisponível no Android 14/15; ativando fallback CPU XNNPACK 4T.", t)
            runCatching { activeInterpreter?.close() }
            runCatching { gpuDelegate?.close() }
            activeInterpreter = null
            gpuDelegate = null
        }

        if (activeInterpreter == null) {
            modelBuffer.rewind()
            val cpuOpts = Interpreter.Options().apply {
                setNumThreads(4)
                setUseXNNPACK(true)
            }
            activeInterpreter = Interpreter(modelBuffer, cpuOpts)
            activeBackend = "CPU-XNNPACK-4T"
        }

        interpreter = activeInterpreter
        backendName = activeBackend

        // 2) Inspeciona e valida shapes/tipos dinamicamente
        val inTensor = interpreter.getInputTensor(0)
        val outTensor = interpreter.getOutputTensor(0)
        val inShape = inTensor.shape() // Esperado: [1, 640, 640, 3]
        outShape = outTensor.shape()   // Esperado: [1, 6, 8400] ou [1, 8400, 6]
        outShapeSummary = outShape.contentToString()

        Log.i(
            TAG,
            "Modelo carregado [$backendName] | Input=${inShape.contentToString()} (${inTensor.dataType()}) " +
                "| Output=$outShapeSummary (${outTensor.dataType()})"
        )

        require(inShape.size == 4 && inShape[3] == 3 && inTensor.dataType() == DataType.FLOAT32) {
            "Input TFLite inesperado: shape=${inShape.contentToString()} type=${inTensor.dataType()}"
        }
        require(outTensor.dataType() == DataType.FLOAT32) {
            "Output TFLite deve ser FLOAT32, recebido: ${outTensor.dataType()}"
        }

        inputH = inShape[1]
        inputW = inShape[2]
        outputLayout = classifyLayout(outShape)

        letterboxBmp = Bitmap.createBitmap(inputW, inputH, Bitmap.Config.ARGB_8888)
        canvas = Canvas(letterboxBmp)
        pixels = IntArray(inputW * inputH)
        inputBuffer = ByteBuffer.allocateDirect(inTensor.numBytes()).order(ByteOrder.nativeOrder())
        outputBuffer = ByteBuffer.allocateDirect(outTensor.numBytes()).order(ByteOrder.nativeOrder())
    }

    private fun loadModelBuffer(context: Context, assetName: String): ByteBuffer {
        return try {
            context.assets.openFd(assetName).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                }
            }
        } catch (_: Exception) {
            // Fallback seguro caso o asset tenha sido comprimido
            val bytes = context.assets.open(assetName).use { it.readBytes() }
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
                put(bytes)
                rewind()
            }
        }
    }

    private fun classifyLayout(shape: IntArray): OutputLayout {
        if (shape.size != 3 || shape[0] != 1) return OutputLayout.UNSUPPORTED
        val d1 = shape[1]
        val d2 = shape[2]
        return when {
            d1 in 5..128 && d2 > d1 -> OutputLayout.CHANNELS_FIRST // ex.: [1, 6, 8400]
            d1 <= 300 && d2 == 6 -> OutputLayout.POST_NMS          // ex.: [1, 300, 6] (nms=True)
            d2 in 5..128 && d1 > d2 -> OutputLayout.ANCHORS_FIRST  // ex.: [1, 8400, 6]
            else -> OutputLayout.UNSUPPORTED
        }
    }

    fun detect(
        rawBufferBitmap: Bitmap,
        validSrcW: Int,
        validSrcH: Int,
        realScreenW: Int,
        realScreenH: Int,
        confThreshold: Float = 0.50f
    ): PocResult {
        val t0 = SystemClock.elapsedRealtime()

        if (outputLayout == OutputLayout.UNSUPPORTED) {
            return PocResult(
                inferenceMs = 0L,
                backend = backendName,
                outShapeStr = outShapeSummary,
                stones = emptyList(),
                maxRawConf = 0f,
                isBlackFrame = false,
                errorMsg = "Shape nao suportado: $outShapeSummary"
            )
        }

        // 1) Recorta eventual rowStride da GPU (validSrcW x validSrcH) e aplica Letterbox em 1 único passo
        val scale = min(inputW.toFloat() / validSrcW, inputH.toFloat() / validSrcH)
        val newW = max(1, (validSrcW * scale).toInt())
        val newH = max(1, (validSrcH * scale).toInt())
        val padX = (inputW - newW) / 2
        val padY = (inputH - newH) / 2

        srcRect.set(0, 0, validSrcW, validSrcH)
        dstRect.set(padX, padY, padX + newW, padY + newH)

        canvas.drawRect(0f, 0f, inputW.toFloat(), inputH.toFloat(), bgPaint)
        canvas.drawBitmap(rawBufferBitmap, srcRect, dstRect, null)

        letterboxBmp.getPixels(pixels, 0, inputW, 0, 0, inputW, inputH)
        inputBuffer.rewind()

        var nonBlack = 0
        var usefulPixels = 0
        for (i in pixels.indices) {
            val y = i / inputW
            val x = i % inputW
            val px = pixels[i]
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            if (x in padX until (padX + newW) && y in padY until (padY + newH)) {
                usefulPixels++
                if ((r or g or b) > 10) nonBlack++
            }
            inputBuffer.putFloat(r / 255.0f)
            inputBuffer.putFloat(g / 255.0f)
            inputBuffer.putFloat(b / 255.0f)
        }

        if (usefulPixels > 0 && nonBlack < usefulPixels / 200) {
            return PocResult(
                inferenceMs = SystemClock.elapsedRealtime() - t0,
                backend = backendName,
                outShapeStr = outShapeSummary,
                stones = emptyList(),
                maxRawConf = 0f,
                isBlackFrame = true
            )
        }

        // 2) Inferência TFLite
        outputBuffer.rewind()
        interpreter.run(inputBuffer, outputBuffer)
        outputBuffer.rewind()
        val floats = outputBuffer.asFloatBuffer()

        // Escalas exatas p/ reversão sem erro de arredondamento inteiro
        val actualScaleX = newW.toFloat() / validSrcW
        val actualScaleY = newH.toFloat() / validSrcH
        val screenScaleX = realScreenW.toFloat() / validSrcW
        val screenScaleY = realScreenH.toFloat() / validSrcH

        val candidates = mutableListOf<Pair<RectF, StoneBox>>()
        var maxRawConf = 0f

        when (outputLayout) {
            OutputLayout.CHANNELS_FIRST -> {
                val channels = outShape[1]
                val anchors = outShape[2]
                for (a in 0 until anchors) {
                    var bestCls = 0
                    var bestScore = 0f
                    for (c in 4 until channels) {
                        val s = floats.get(c * anchors + a)
                        if (s > bestScore) {
                            bestScore = s
                            bestCls = c - 4
                        }
                    }
                    if (bestScore > maxRawConf) maxRawConf = bestScore
                    if (bestScore < confThreshold) continue

                    val cx = floats.get(0 * anchors + a)
                    val cy = floats.get(1 * anchors + a)
                    val bw = floats.get(2 * anchors + a)
                    val bh = floats.get(3 * anchors + a)
                    addCandidate(
                        cx, cy, bw, bh, bestScore, bestCls,
                        padX, padY, actualScaleX, actualScaleY,
                        validSrcW, validSrcH, screenScaleX, screenScaleY, candidates
                    )
                }
            }

            OutputLayout.ANCHORS_FIRST -> {
                val anchors = outShape[1]
                val channels = outShape[2]
                for (a in 0 until anchors) {
                    val base = a * channels
                    var bestCls = 0
                    var bestScore = 0f
                    for (c in 4 until channels) {
                        val s = floats.get(base + c)
                        if (s > bestScore) {
                            bestScore = s
                            bestCls = c - 4
                        }
                    }
                    if (bestScore > maxRawConf) maxRawConf = bestScore
                    if (bestScore < confThreshold) continue

                    val cx = floats.get(base + 0)
                    val cy = floats.get(base + 1)
                    val bw = floats.get(base + 2)
                    val bh = floats.get(base + 3)
                    addCandidate(
                        cx, cy, bw, bh, bestScore, bestCls,
                        padX, padY, actualScaleX, actualScaleY,
                        validSrcW, validSrcH, screenScaleX, screenScaleY, candidates
                    )
                }
            }

            OutputLayout.POST_NMS -> {
                val maxDet = outShape[1]
                for (i in 0 until maxDet) {
                    val base = i * 6
                    val score = floats.get(base + 4)
                    if (score > maxRawConf) maxRawConf = score
                    if (score < confThreshold) continue
                    var x1 = floats.get(base + 0)
                    var y1 = floats.get(base + 1)
                    var x2 = floats.get(base + 2)
                    var y2 = floats.get(base + 3)
                    val cls = floats.get(base + 5).toInt()
                    if (x2 <= 1.5f && y2 <= 1.5f) {
                        x1 *= inputW; x2 *= inputW
                        y1 *= inputH; y2 *= inputH
                    }
                    val cx = (x1 + x2) * 0.5f
                    val cy = (y1 + y2) * 0.5f
                    val unpadCx = ((cx - padX) / actualScaleX).coerceIn(0f, validSrcW.toFloat())
                    val unpadCy = ((cy - padY) / actualScaleY).coerceIn(0f, validSrcH.toFloat())
                    candidates.add(
                        RectF(x1, y1, x2, y2) to StoneBox(
                            unpadCx * screenScaleX,
                            unpadCy * screenScaleY,
                            score,
                            cls
                        )
                    )
                }
            }

            OutputLayout.UNSUPPORTED -> Unit
        }

        val finalStones = if (outputLayout == OutputLayout.POST_NMS) {
            candidates.map { it.second }
        } else {
            nms(candidates, iouThreshold = 0.45f)
        }

        // Ordena pela distância ao centro da tela (mesma regra do vision.py no PC)
        val centerX = realScreenW * 0.5f
        val centerY = realScreenH * 0.5f
        val sortedByCenter = finalStones.sortedBy {
            val dx = it.screenCenterX - centerX
            val dy = it.screenCenterY - centerY
            dx * dx + dy * dy
        }

        return PocResult(
            inferenceMs = SystemClock.elapsedRealtime() - t0,
            backend = backendName,
            outShapeStr = outShapeSummary,
            stones = sortedByCenter,
            maxRawConf = maxRawConf,
            isBlackFrame = false
        )
    }

    private fun addCandidate(
        rawCx: Float,
        rawCy: Float,
        rawW: Float,
        rawH: Float,
        score: Float,
        clsId: Int,
        padX: Int,
        padY: Int,
        actualScaleX: Float,
        actualScaleY: Float,
        validSrcW: Int,
        validSrcH: Int,
        screenScaleX: Float,
        screenScaleY: Float,
        outList: MutableList<Pair<RectF, StoneBox>>
    ) {
        var cx = rawCx
        var cy = rawCy
        var bw = rawW
        var bh = rawH
        // Se coordenadas vierem normalizadas (0..1), escala p/ pixels do tensor (640x640)
        if (cx <= 1.5f && cy <= 1.5f && bw <= 1.5f && bh <= 1.5f) {
            cx *= inputW
            cy *= inputH
            bw *= inputW
            bh *= inputH
        }
        // Ignora predições degeneradas ou cujo centro esteja nas barras cinzas do letterbox
        if (bw < 4f || bh < 4f) return
        if (cx < padX || cx > (inputW - padX) || cy < padY || cy > (inputH - padY)) return

        val unpadCx = ((cx - padX) / actualScaleX).coerceIn(0f, validSrcW.toFloat())
        val unpadCy = ((cy - padY) / actualScaleY).coerceIn(0f, validSrcH.toFloat())
        val realX = unpadCx * screenScaleX
        val realY = unpadCy * screenScaleY

        val rect = RectF(cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f)
        outList.add(rect to StoneBox(realX, realY, score, clsId))
    }

    private fun nms(items: List<Pair<RectF, StoneBox>>, iouThreshold: Float): List<StoneBox> {
        val sorted = items.sortedByDescending { it.second.conf }
        val selected = mutableListOf<Pair<RectF, StoneBox>>()
        for (cand in sorted) {
            var overlaps = false
            for (kept in selected) {
                if (iou(cand.first, kept.first) > iouThreshold) {
                    overlaps = true
                    break
                }
            }
            if (!overlaps) selected.add(cand)
        }
        return selected.map { it.second }
    }

    private fun iou(a: RectF, b: RectF): Float {
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = min(a.right, b.right)
        val iy2 = min(a.bottom, b.bottom)
        val iw = max(0f, ix2 - ix1)
        val ih = max(0f, iy2 - iy1)
        val inter = iw * ih
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun close() {
        runCatching { interpreter.close() }
        runCatching { gpuDelegate?.close() }
    }
}
