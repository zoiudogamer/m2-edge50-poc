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
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
        private const val INV_255 = 1.0f / 255.0f
    }

    private enum class InputLayout { NCHW, NHWC }
    private enum class OutputLayout { CHANNELS_FIRST, ANCHORS_FIRST, POST_NMS, UNSUPPORTED }

    private var interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null
    val backendName: String
    val inShapeSummary: String
    val outShapeSummary: String

    private val inputC: Int
    private val inputH: Int
    private val inputW: Int
    private val inputLayout: InputLayout
    private val inputDataType: DataType
    private val inQuantScale: Float
    private val inQuantZeroPoint: Int

    private val outShape: IntArray
    private val outputLayout: OutputLayout
    private val outputDataType: DataType
    private val outQuantScale: Float
    private val outQuantZeroPoint: Int
    private val outTotalElements: Int

    private val letterboxBmp: Bitmap
    private val canvas: Canvas
    private val bgPaint = Paint().apply { color = Color.rgb(114, 114, 114) }
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val pixels: IntArray
    private val inputBuffer: ByteBuffer
    private val inputFloatBuffer: FloatBuffer?
    private val outputBuffer: ByteBuffer
    private val outputFloatBuffer: FloatBuffer?
    private val dequantizedOutArray: FloatArray?

    init {
        val modelBuffer = loadModelBuffer(context, modelAsset)

        // 1) Inicializa CPU XNNPACK (4 threads — ideal para LiteRT w8a16 INT8/INT16) e testa GPU Adreno 720
        modelBuffer.rewind()
        val cpuOpts = Interpreter.Options().apply {
            setNumThreads(4)
            setUseXNNPACK(true)
        }
        val cpuCandidate = Interpreter(modelBuffer, cpuOpts)
        val inBytes = cpuCandidate.getInputTensor(0).numBytes()
        val outBytes = cpuCandidate.getOutputTensor(0).numBytes()
        val dummyIn = ByteBuffer.allocateDirect(inBytes).order(ByteOrder.nativeOrder())
        val dummyOut = ByteBuffer.allocateDirect(outBytes).order(ByteOrder.nativeOrder())

        // Warmup + medição rápida na CPU XNNPACK
        cpuCandidate.run(dummyIn, dummyOut)
        dummyIn.rewind(); dummyOut.rewind()
        val tCpu0 = SystemClock.elapsedRealtime()
        cpuCandidate.run(dummyIn, dummyOut)
        val cpuWarmMs = SystemClock.elapsedRealtime() - tCpu0

        var selectedInterpreter: Interpreter = cpuCandidate
        var rawBackend = "CPU-XNNPACK-4T"

        try {
            val compat = CompatibilityList()
            if (compat.isDelegateSupportedOnThisDevice) {
                modelBuffer.rewind()
                val delegate = GpuDelegate(compat.bestOptionsForThisDevice)
                val gpuOpts = Interpreter.Options().apply {
                    setNumThreads(4)
                    addDelegate(delegate)
                }
                val gpuCandidate = Interpreter(modelBuffer, gpuOpts)
                dummyIn.rewind(); dummyOut.rewind()
                gpuCandidate.run(dummyIn, dummyOut) // Warmup compila shaders
                dummyIn.rewind(); dummyOut.rewind()
                val tGpu0 = SystemClock.elapsedRealtime()
                gpuCandidate.run(dummyIn, dummyOut)
                val gpuWarmMs = SystemClock.elapsedRealtime() - tGpu0

                if (gpuWarmMs < cpuWarmMs) {
                    runCatching { cpuCandidate.close() }
                    gpuDelegate = delegate
                    selectedInterpreter = gpuCandidate
                    rawBackend = "Adreno720-GPU"
                    Log.i(TAG, "GpuDelegate selecionado (${gpuWarmMs}ms vs CPU ${cpuWarmMs}ms).")
                } else {
                    // Em modelos LiteRT w8a16 (INT8/INT16), o particionamento parcial na GPU é mais lento que XNNPACK
                    Log.i(TAG, "CPU XNNPACK selecionado (${cpuWarmMs}ms vs GPU ${gpuWarmMs}ms).")
                    runCatching { gpuCandidate.close() }
                    runCatching { delegate.close() }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GpuDelegate indisponível para este modelo; mantendo CPU XNNPACK 4T.", t)
            runCatching { gpuDelegate?.close() }
            gpuDelegate = null
        }

        interpreter = selectedInterpreter

        // 2) Inspeciona e valida inputTensor e outputTensor reais do modelo
        val inTensor = interpreter.getInputTensor(0)
        val outTensor = interpreter.getOutputTensor(0)
        val inShape = inTensor.shape()     // LiteRT ai-edge-torch: [1, 3, 640, 640] | onnx2tf: [1, 640, 640, 3]
        outShape = outTensor.shape()       // Esperado: [1, 6, 8400] ou [1, 8400, 6]
        inShapeSummary = inShape.contentToString()
        outShapeSummary = outShape.contentToString()
        inputDataType = inTensor.dataType()
        outputDataType = outTensor.dataType()

        val inQuant = inTensor.quantizationParams()
        inQuantScale = inQuant.scale
        inQuantZeroPoint = inQuant.zeroPoint

        val outQuant = outTensor.quantizationParams()
        outQuantScale = outQuant.scale
        outQuantZeroPoint = outQuant.zeroPoint

        require(inShape.size == 4 && inShape[0] == 1) {
            "Input TFLite rank/batch inesperado: shape=$inShapeSummary type=$inputDataType"
        }

        when {
            // Layout PyTorch / LiteRT MLIR (NCHW): [1, 3, 640, 640]
            inShape[1] == 3 && inShape[2] > 3 && inShape[3] > 3 -> {
                inputLayout = InputLayout.NCHW
                inputC = inShape[1]
                inputH = inShape[2]
                inputW = inShape[3]
            }
            // Layout TensorFlow clássico (NHWC): [1, 640, 640, 3]
            inShape[3] == 3 && inShape[1] > 3 && inShape[2] > 3 -> {
                inputLayout = InputLayout.NHWC
                inputH = inShape[1]
                inputW = inShape[2]
                inputC = inShape[3]
            }
            else -> throw IllegalArgumentException(
                "Layout de canais não suportado no inputTensor: shape=$inShapeSummary type=$inputDataType"
            )
        }

        val inElemBytes = when (inputDataType) {
            DataType.FLOAT32 -> 4
            DataType.UINT8, DataType.INT8 -> 1
            else -> throw IllegalArgumentException(
                "DataType do inputTensor não suportado: $inputDataType (shape=$inShapeSummary)"
            )
        }
        val expectedInBytes = 1 * inputC * inputH * inputW * inElemBytes
        require(inTensor.numBytes() == expectedInBytes) {
            "Bytes do inputTensor (${inTensor.numBytes()}) != esperado ($expectedInBytes) p/ shape=$inShapeSummary ($inputDataType)"
        }

        val outElemBytes = when (outputDataType) {
            DataType.FLOAT32 -> 4
            DataType.UINT8, DataType.INT8 -> 1
            else -> throw IllegalArgumentException(
                "DataType do outputTensor não suportado: $outputDataType (shape=$outShapeSummary)"
            )
        }
        outTotalElements = outShape.fold(1) { acc, dim -> acc * dim }
        val expectedOutBytes = outTotalElements * outElemBytes
        require(outTensor.numBytes() == expectedOutBytes) {
            "Bytes do outputTensor (${outTensor.numBytes()}) != esperado ($expectedOutBytes) p/ shape=$outShapeSummary ($outputDataType)"
        }

        backendName = "$rawBackend/${inputLayout.name}"
        outputLayout = classifyLayout(outShape)

        Log.i(
            TAG,
            "Modelo carregado [$backendName] | Input=$inShapeSummary ($inputDataType, ${inTensor.numBytes()}B) " +
                "| Output=$outShapeSummary ($outputDataType, ${outTensor.numBytes()}B)"
        )

        letterboxBmp = Bitmap.createBitmap(inputW, inputH, Bitmap.Config.ARGB_8888)
        canvas = Canvas(letterboxBmp)
        pixels = IntArray(inputW * inputH)

        inputBuffer = ByteBuffer.allocateDirect(inTensor.numBytes()).order(ByteOrder.nativeOrder())
        inputFloatBuffer = if (inputDataType == DataType.FLOAT32) inputBuffer.asFloatBuffer() else null

        outputBuffer = ByteBuffer.allocateDirect(outTensor.numBytes()).order(ByteOrder.nativeOrder())
        outputFloatBuffer = if (outputDataType == DataType.FLOAT32) outputBuffer.asFloatBuffer() else null
        dequantizedOutArray = if (outputDataType != DataType.FLOAT32) FloatArray(outTotalElements) else null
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
        val nonBlackPair = fillInputBuffer(padX, padY, newW, newH)
        val usefulPixels = nonBlackPair.first
        val nonBlack = nonBlackPair.second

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
        inputBuffer.rewind()
        outputBuffer.rewind()
        interpreter.run(inputBuffer, outputBuffer)
        val floats = readOutputFloats()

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

    /**
     * Preenche inputBuffer respeitando exatamente:
     *  - shape & layout: NCHW ([1, 3, H, W] planar RGB) ou NHWC ([1, H, W, 3] intercalado RGB)
     *  - dataType: FLOAT32 (0.0..1.0) ou UINT8/INT8 quantizado
     */
    private fun fillInputBuffer(padX: Int, padY: Int, newW: Int, newH: Int): Pair<Int, Int> {
        val planeSize = inputW * inputH
        val padXEnd = padX + newW
        val padYEnd = padY + newH
        var usefulPixels = 0
        var nonBlack = 0

        if (inputDataType == DataType.FLOAT32) {
            val fb = inputFloatBuffer!!
            if (inputLayout == InputLayout.NCHW) {
                // Planar RGB: [R0..Rn, G0..Gn, B0..Bn] -> shape [1, 3, 640, 640]
                val planeG = planeSize
                val planeB = planeSize * 2
                for (i in 0 until planeSize) {
                    val px = pixels[i]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    val y = i / inputW
                    val x = i - y * inputW
                    if (x in padX until padXEnd && y in padY until padYEnd) {
                        usefulPixels++
                        if ((r or g or b) > 10) nonBlack++
                    }
                    fb.put(i, r * INV_255)
                    fb.put(planeG + i, g * INV_255)
                    fb.put(planeB + i, b * INV_255)
                }
            } else {
                // Intercalado RGB: [R0, G0, B0, R1, G1, B1, ...] -> shape [1, 640, 640, 3]
                for (i in 0 until planeSize) {
                    val px = pixels[i]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    val y = i / inputW
                    val x = i - y * inputW
                    if (x in padX until padXEnd && y in padY until padYEnd) {
                        usefulPixels++
                        if ((r or g or b) > 10) nonBlack++
                    }
                    val base = i * 3
                    fb.put(base, r * INV_255)
                    fb.put(base + 1, g * INV_255)
                    fb.put(base + 2, b * INV_255)
                }
            }
        } else {
            val isSigned = (inputDataType == DataType.INT8)
            val minQ = if (isSigned) -128 else 0
            val maxQ = if (isSigned) 127 else 255
            val scale = if (inQuantScale > 0f) inQuantScale else INV_255
            val zp = inQuantZeroPoint
            val planeG = planeSize
            val planeB = planeSize * 2

            for (i in 0 until planeSize) {
                val px = pixels[i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val y = i / inputW
                val x = i - y * inputW
                if (x in padX until padXEnd && y in padY until padYEnd) {
                    usefulPixels++
                    if ((r or g or b) > 10) nonBlack++
                }
                val qr = (((r * INV_255) / scale).roundToInt() + zp).coerceIn(minQ, maxQ).toByte()
                val qg = (((g * INV_255) / scale).roundToInt() + zp).coerceIn(minQ, maxQ).toByte()
                val qb = (((b * INV_255) / scale).roundToInt() + zp).coerceIn(minQ, maxQ).toByte()

                if (inputLayout == InputLayout.NCHW) {
                    inputBuffer.put(i, qr)
                    inputBuffer.put(planeG + i, qg)
                    inputBuffer.put(planeB + i, qb)
                } else {
                    val base = i * 3
                    inputBuffer.put(base, qr)
                    inputBuffer.put(base + 1, qg)
                    inputBuffer.put(base + 2, qb)
                }
            }
        }

        return usefulPixels to nonBlack
    }

    private fun readOutputFloats(): FloatBuffer {
        outputBuffer.rewind()
        if (outputDataType == DataType.FLOAT32) {
            return outputFloatBuffer!!.apply { rewind() }
        }
        val dst = dequantizedOutArray!!
        val scale = if (outQuantScale > 0f) outQuantScale else 1.0f
        val zp = outQuantZeroPoint
        val signed = (outputDataType == DataType.INT8)
        for (i in 0 until outTotalElements) {
            val raw = outputBuffer.get(i).toInt()
            val q = if (signed) raw else (raw and 0xFF)
            dst[i] = (q - zp) * scale
        }
        return FloatBuffer.wrap(dst)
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
