package com.metin2.poc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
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
import java.util.Arrays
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
    val prepMs: Long,
    val runMs: Long,
    val postMs: Long,
    val backend: String,
    val gpuStatus: String,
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
        private const val GRAY_114_NORM = 114.0f / 255.0f

        // Tabela LUT 0..255 -> 0.0f..1.0f para eliminar conversões/divisões float por pixel
        private val FLOAT_LUT = FloatArray(256) { it / 255.0f }
    }

    private enum class InputLayout { NCHW, NHWC }
    private enum class OutputLayout { CHANNELS_FIRST, ANCHORS_FIRST, POST_NMS, UNSUPPORTED }

    private data class Candidate(val rect: RectF, val box: StoneBox)

    private var interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null
    val backendName: String
    val gpuDiagnosticSummary: String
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

    // Buffers pré-alocados (zero alocação por frame)
    private val letterboxBmp: Bitmap
    private val canvas: Canvas
    private val resizePaint = Paint() // Sem filtro caro quando já vem escalado pelo VirtualDisplay
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val pixels: IntArray

    private val inputBuffer: ByteBuffer
    private val inputFloatBuffer: FloatBuffer?
    private val stagingInFloats: FloatArray?
    private val stagingInBytes: ByteArray?

    private val outputBuffer: ByteBuffer
    private val outputFloatBuffer: FloatBuffer?
    private val stagingOutFloats: FloatArray

    private val candidatesBuffer = ArrayList<Candidate>(64)

    // Cache da geometria do letterbox p/ não repintar as barras cinzas a cada frame
    private var cachedPadX = -1
    private var cachedPadY = -1
    private var cachedNewW = -1
    private var cachedNewH = -1

    init {
        val modelBuffer = loadModelBuffer(context, modelAsset)

        // 1) Inicializa e mede CPU XNNPACK (4 threads)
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

        cpuCandidate.run(dummyIn, dummyOut) // Warmup inicial XNNPACK
        dummyIn.rewind(); dummyOut.rewind()
        val tCpu0 = SystemClock.elapsedRealtime()
        cpuCandidate.run(dummyIn, dummyOut)
        val cpuWarmMs = SystemClock.elapsedRealtime() - tCpu0
        Log.i(TAG, "[INIT] Benchmark CPU-XNNPACK-4T warmup=${cpuWarmMs}ms")

        var selectedInterpreter: Interpreter = cpuCandidate
        var rawBackend = "CPU-XNNPACK-4T"
        var gpuReason: String

        // 2) Testa explicitamente o GpuDelegate (mesmo se CompatibilityList não listar a Adreno 720 nova)
        var gpuStage = "CompatibilityList"
        var tempGpuCandidate: Interpreter? = null
        var tempDelegate: GpuDelegate? = null
        try {
            val compat = CompatibilityList()
            val isListed = compat.isDelegateSupportedOnThisDevice
            Log.i(TAG, "[INIT] CompatibilityList.isDelegateSupportedOnThisDevice = $isListed")

            gpuStage = "new GpuDelegate"
            tempDelegate = if (isListed) {
                GpuDelegate(compat.bestOptionsForThisDevice)
            } else {
                Log.i(TAG, "[INIT] GPU não consta na tabela estática do TFLite; testando GpuDelegate() padrão mesmo assim.")
                GpuDelegate()
            }

            gpuStage = "Interpreter(gpuOpts)"
            modelBuffer.rewind()
            val gpuOpts = Interpreter.Options().apply {
                setNumThreads(4)
                addDelegate(tempDelegate)
            }
            tempGpuCandidate = Interpreter(modelBuffer, gpuOpts)

            gpuStage = "gpuCandidate.run(warmup)"
            dummyIn.rewind(); dummyOut.rewind()
            tempGpuCandidate.run(dummyIn, dummyOut)

            gpuStage = "gpuCandidate.run(timed)"
            dummyIn.rewind(); dummyOut.rewind()
            val tGpu0 = SystemClock.elapsedRealtime()
            tempGpuCandidate.run(dummyIn, dummyOut)
            val gpuWarmMs = SystemClock.elapsedRealtime() - tGpu0

            if (gpuWarmMs < cpuWarmMs) {
                Log.i(
                    TAG,
                    "[INIT] GPU SELECIONADA: Adreno720-GPU (${gpuWarmMs}ms < CPU ${cpuWarmMs}ms | compatListed=$isListed)"
                )
                runCatching { cpuCandidate.close() }
                gpuDelegate = tempDelegate
                selectedInterpreter = tempGpuCandidate
                rawBackend = "Adreno720-GPU"
                gpuReason = "GPU-ativa(${gpuWarmMs}ms<CPU:${cpuWarmMs}ms)"
            } else {
                Log.w(
                    TAG,
                    "[INIT] GPU DESCARTADA POR LATENCIA: gpuWarmMs=${gpuWarmMs}ms >= cpuWarmMs=${cpuWarmMs}ms " +
                        "(compatListed=$isListed). Provável fallback/particionamento parcial de tensores INT16 (LiteRT w8a16). " +
                        "Mantendo CPU-XNNPACK-4T."
                )
                gpuReason = "GPU-lenta(${gpuWarmMs}ms>=CPU:${cpuWarmMs}ms)"
                runCatching { tempGpuCandidate.close() }
                runCatching { tempDelegate.close() }
            }
        } catch (t: Throwable) {
            Log.w(
                TAG,
                "[INIT] GPU DESCARTADA POR EXCECAO na etapa '$gpuStage' (cpuWarmMs=${cpuWarmMs}ms): " +
                    "${t.javaClass.name}: ${t.message}",
                t
            )
            gpuReason = "GPU-erro@$gpuStage:${t.javaClass.simpleName}"
            runCatching { tempGpuCandidate?.close() }
            runCatching { tempDelegate?.close() }
            gpuDelegate = null
        }

        interpreter = selectedInterpreter
        gpuDiagnosticSummary = gpuReason

        // 3) Inspeciona e valida inputTensor e outputTensor reais do modelo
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
        val inTotalElements = 1 * inputC * inputH * inputW
        val expectedInBytes = inTotalElements * inElemBytes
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
            "[INIT] Modelo pronto [$backendName] ($gpuDiagnosticSummary) | " +
                "Input=$inShapeSummary ($inputDataType, ${inTensor.numBytes()}B) | " +
                "Output=$outShapeSummary ($outputDataType, ${outTensor.numBytes()}B)"
        )

        letterboxBmp = Bitmap.createBitmap(inputW, inputH, Bitmap.Config.ARGB_8888)
        canvas = Canvas(letterboxBmp)
        pixels = IntArray(inputW * inputH)

        inputBuffer = ByteBuffer.allocateDirect(inTensor.numBytes()).order(ByteOrder.nativeOrder())
        if (inputDataType == DataType.FLOAT32) {
            inputFloatBuffer = inputBuffer.asFloatBuffer()
            stagingInFloats = FloatArray(inTotalElements)
            stagingInBytes = null
        } else {
            inputFloatBuffer = null
            stagingInFloats = null
            stagingInBytes = ByteArray(inTotalElements)
        }

        outputBuffer = ByteBuffer.allocateDirect(outTensor.numBytes()).order(ByteOrder.nativeOrder())
        outputFloatBuffer = if (outputDataType == DataType.FLOAT32) outputBuffer.asFloatBuffer() else null
        stagingOutFloats = FloatArray(outTotalElements)
    }

    private fun loadModelBuffer(context: Context, assetName: String): ByteBuffer {
        return try {
            context.assets.openFd(assetName).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                }
            }
        } catch (_: Exception) {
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
                prepMs = 0L,
                runMs = 0L,
                postMs = 0L,
                backend = backendName,
                gpuStatus = gpuDiagnosticSummary,
                outShapeStr = outShapeSummary,
                stones = emptyList(),
                maxRawConf = 0f,
                isBlackFrame = false,
                errorMsg = "Shape nao suportado: $outShapeSummary"
            )
        }

        // ==================== ETAPA 1: PREP ====================
        val scale = min(inputW.toFloat() / validSrcW, inputH.toFloat() / validSrcH)
        val newW = max(1, (validSrcW * scale).toInt())
        val newH = max(1, (validSrcH * scale).toInt())
        val padX = (inputW - newW) / 2
        val padY = (inputH - newH) / 2

        // Se o VirtualDisplay já entregou na escala exata (ex.: 640x288), lê direto sem passar por Canvas!
        if (newW == validSrcW && newH == validSrcH) {
            rawBufferBitmap.getPixels(pixels, 0, newW, 0, 0, newW, newH)
        } else {
            srcRect.set(0, 0, validSrcW, validSrcH)
            dstRect.set(0, 0, newW, newH)
            canvas.drawBitmap(rawBufferBitmap, srcRect, dstRect, resizePaint)
            letterboxBmp.getPixels(pixels, 0, newW, 0, 0, newW, newH)
        }

        val (usefulPixels, nonBlack) = fillInputBufferFast(padX, padY, newW, newH)
        val tAfterPrep = SystemClock.elapsedRealtime()
        val prepMs = tAfterPrep - t0

        if (usefulPixels > 0 && nonBlack < usefulPixels / 200) {
            Log.w(TAG, "[FRAME] Tela preta detectada (prep=${prepMs}ms)")
            return PocResult(
                inferenceMs = prepMs,
                prepMs = prepMs,
                runMs = 0L,
                postMs = 0L,
                backend = backendName,
                gpuStatus = gpuDiagnosticSummary,
                outShapeStr = outShapeSummary,
                stones = emptyList(),
                maxRawConf = 0f,
                isBlackFrame = true
            )
        }

        // ==================== ETAPA 2: RUN ====================
        inputBuffer.rewind()
        outputBuffer.rewind()
        interpreter.run(inputBuffer, outputBuffer)
        val tAfterRun = SystemClock.elapsedRealtime()
        val runMs = tAfterRun - tAfterPrep

        // ==================== ETAPA 3: POST ====================
        val floats = readOutputFloatsArray()

        // Escalas exatas p/ reversão para a resolução física da tela (ex.: 2712x1220)
        val actualScaleX = newW.toFloat() / validSrcW
        val actualScaleY = newH.toFloat() / validSrcH
        val screenScaleX = realScreenW.toFloat() / validSrcW
        val screenScaleY = realScreenH.toFloat() / validSrcH

        candidatesBuffer.clear()
        var maxRawConf = 0f

        when (outputLayout) {
            OutputLayout.CHANNELS_FIRST -> {
                val channels = outShape[1]
                val anchors = outShape[2]
                for (a in 0 until anchors) {
                    var bestCls = 0
                    var bestScore = 0f
                    for (c in 4 until channels) {
                        val s = floats[c * anchors + a]
                        if (s > bestScore) {
                            bestScore = s
                            bestCls = c - 4
                        }
                    }
                    if (bestScore > maxRawConf) maxRawConf = bestScore
                    if (bestScore < confThreshold) continue

                    val cx = floats[a]
                    val cy = floats[anchors + a]
                    val bw = floats[2 * anchors + a]
                    val bh = floats[3 * anchors + a]
                    addCandidate(
                        cx, cy, bw, bh, bestScore, bestCls,
                        padX, padY, actualScaleX, actualScaleY,
                        validSrcW, validSrcH, screenScaleX, screenScaleY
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
                        val s = floats[base + c]
                        if (s > bestScore) {
                            bestScore = s
                            bestCls = c - 4
                        }
                    }
                    if (bestScore > maxRawConf) maxRawConf = bestScore
                    if (bestScore < confThreshold) continue

                    val cx = floats[base]
                    val cy = floats[base + 1]
                    val bw = floats[base + 2]
                    val bh = floats[base + 3]
                    addCandidate(
                        cx, cy, bw, bh, bestScore, bestCls,
                        padX, padY, actualScaleX, actualScaleY,
                        validSrcW, validSrcH, screenScaleX, screenScaleY
                    )
                }
            }

            OutputLayout.POST_NMS -> {
                val maxDet = outShape[1]
                for (i in 0 until maxDet) {
                    val base = i * 6
                    val score = floats[base + 4]
                    if (score > maxRawConf) maxRawConf = score
                    if (score < confThreshold) continue
                    var x1 = floats[base]
                    var y1 = floats[base + 1]
                    var x2 = floats[base + 2]
                    var y2 = floats[base + 3]
                    val cls = floats[base + 5].toInt()
                    if (x2 <= 1.5f && y2 <= 1.5f) {
                        x1 *= inputW; x2 *= inputW
                        y1 *= inputH; y2 *= inputH
                    }
                    val cx = (x1 + x2) * 0.5f
                    val cy = (y1 + y2) * 0.5f
                    val unpadCx = ((cx - padX) / actualScaleX).coerceIn(0f, validSrcW.toFloat())
                    val unpadCy = ((cy - padY) / actualScaleY).coerceIn(0f, validSrcH.toFloat())
                    candidatesBuffer.add(
                        Candidate(
                            RectF(x1, y1, x2, y2),
                            StoneBox(unpadCx * screenScaleX, unpadCy * screenScaleY, score, cls)
                        )
                    )
                }
            }

            OutputLayout.UNSUPPORTED -> Unit
        }

        val finalStones = if (outputLayout == OutputLayout.POST_NMS) {
            candidatesBuffer.map { it.box }
        } else {
            nms(candidatesBuffer, iouThreshold = 0.45f)
        }

        val centerX = realScreenW * 0.5f
        val centerY = realScreenH * 0.5f
        val sortedByCenter = if (finalStones.size <= 1) {
            finalStones
        } else {
            finalStones.sortedBy {
                val dx = it.screenCenterX - centerX
                val dy = it.screenCenterY - centerY
                dx * dx + dy * dy
            }
        }

        val tEnd = SystemClock.elapsedRealtime()
        val postMs = tEnd - tAfterRun
        val totalMs = tEnd - t0

        Log.i(
            TAG,
            "[TIMING] backend=$backendName total=${totalMs}ms (prep=${prepMs}ms | run=${runMs}ms | post=${postMs}ms) " +
                "| src=${validSrcW}x${validSrcH}->${newW}x${newH} screen=${realScreenW}x${realScreenH} " +
                "| stones=${sortedByCenter.size} maxRaw=${"%.3f".format(maxRawConf)}"
        )

        return PocResult(
            inferenceMs = totalMs,
            prepMs = prepMs,
            runMs = runMs,
            postMs = postMs,
            backend = backendName,
            gpuStatus = gpuDiagnosticSummary,
            outShapeStr = outShapeSummary,
            stones = sortedByCenter,
            maxRawConf = maxRawConf,
            isBlackFrame = false
        )
    }

    /**
     * Pré-processamento otimizado:
     *  - Inicializa as barras cinzas (114/255) apenas quando a geometria muda (1x por rotação).
     *  - Percorre somente a janela ativa (newW x newH, ex.: 640x288 = 184k px em vez de 409k px), sem divisão inteira.
     *  - Transfere para o DirectByteBuffer em 1 único bloco nativo (memcpy).
     */
    private fun fillInputBufferFast(padX: Int, padY: Int, newW: Int, newH: Int): Pair<Int, Int> {
        val planeSize = inputW * inputH
        val activePixels = newW * newH
        var nonBlack = 0

        val geomChanged = (padX != cachedPadX || padY != cachedPadY || newW != cachedNewW || newH != cachedNewH)
        if (geomChanged) {
            cachedPadX = padX
            cachedPadY = padY
            cachedNewW = newW
            cachedNewH = newH
        }

        if (inputDataType == DataType.FLOAT32) {
            val staging = stagingInFloats!!
            if (geomChanged) {
                Arrays.fill(staging, GRAY_114_NORM)
            }
            val lut = FLOAT_LUT

            if (inputLayout == InputLayout.NCHW) {
                // Planar RGB: [1, 3, inputH, inputW]
                val planeG = planeSize
                val planeB = planeSize * 2
                var srcIdx = 0
                for (row in 0 until newH) {
                    var dstIdx = (padY + row) * inputW + padX
                    for (col in 0 until newW) {
                        val px = pixels[srcIdx++]
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        if ((r or g or b) > 10) nonBlack++
                        staging[dstIdx] = lut[r]
                        staging[planeG + dstIdx] = lut[g]
                        staging[planeB + dstIdx] = lut[b]
                        dstIdx++
                    }
                }
            } else {
                // Intercalado RGB: [1, inputH, inputW, 3]
                var srcIdx = 0
                for (row in 0 until newH) {
                    var dstBase = ((padY + row) * inputW + padX) * 3
                    for (col in 0 until newW) {
                        val px = pixels[srcIdx++]
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        if ((r or g or b) > 10) nonBlack++
                        staging[dstBase] = lut[r]
                        staging[dstBase + 1] = lut[g]
                        staging[dstBase + 2] = lut[b]
                        dstBase += 3
                    }
                }
            }

            // Cópia única em bloco para a memória nativa do DirectByteBuffer
            val fb = inputFloatBuffer!!
            fb.clear()
            fb.put(staging, 0, staging.size)
        } else {
            val staging = stagingInBytes!!
            val isSigned = (inputDataType == DataType.INT8)
            val minQ = if (isSigned) -128 else 0
            val maxQ = if (isSigned) 127 else 255
            val scale = if (inQuantScale > 0f) inQuantScale else INV_255
            val zp = inQuantZeroPoint

            if (geomChanged) {
                val grayQ = ((GRAY_114_NORM / scale).roundToInt() + zp).coerceIn(minQ, maxQ).toByte()
                Arrays.fill(staging, grayQ)
            }

            val qLut = ByteArray(256) { v ->
                (((v * INV_255) / scale).roundToInt() + zp).coerceIn(minQ, maxQ).toByte()
            }

            if (inputLayout == InputLayout.NCHW) {
                val planeG = planeSize
                val planeB = planeSize * 2
                var srcIdx = 0
                for (row in 0 until newH) {
                    var dstIdx = (padY + row) * inputW + padX
                    for (col in 0 until newW) {
                        val px = pixels[srcIdx++]
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        if ((r or g or b) > 10) nonBlack++
                        staging[dstIdx] = qLut[r]
                        staging[planeG + dstIdx] = qLut[g]
                        staging[planeB + dstIdx] = qLut[b]
                        dstIdx++
                    }
                }
            } else {
                var srcIdx = 0
                for (row in 0 until newH) {
                    var dstBase = ((padY + row) * inputW + padX) * 3
                    for (col in 0 until newW) {
                        val px = pixels[srcIdx++]
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        if ((r or g or b) > 10) nonBlack++
                        staging[dstBase] = qLut[r]
                        staging[dstBase + 1] = qLut[g]
                        staging[dstBase + 2] = qLut[b]
                        dstBase += 3
                    }
                }
            }

            inputBuffer.clear()
            inputBuffer.put(staging, 0, staging.size)
        }

        return activePixels to nonBlack
    }

    private fun readOutputFloatsArray(): FloatArray {
        val dst = stagingOutFloats
        if (outputDataType == DataType.FLOAT32) {
            val fb = outputFloatBuffer!!
            fb.clear()
            fb.get(dst, 0, outTotalElements)
            return dst
        }
        outputBuffer.rewind()
        val scale = if (outQuantScale > 0f) outQuantScale else 1.0f
        val zp = outQuantZeroPoint
        val signed = (outputDataType == DataType.INT8)
        for (i in 0 until outTotalElements) {
            val raw = outputBuffer.get(i).toInt()
            val q = if (signed) raw else (raw and 0xFF)
            dst[i] = (q - zp) * scale
        }
        return dst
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
        screenScaleY: Float
    ) {
        var cx = rawCx
        var cy = rawCy
        var bw = rawW
        var bh = rawH
        if (cx <= 1.5f && cy <= 1.5f && bw <= 1.5f && bh <= 1.5f) {
            cx *= inputW
            cy *= inputH
            bw *= inputW
            bh *= inputH
        }
        if (bw < 4f || bh < 4f) return
        if (cx < padX || cx > (inputW - padX) || cy < padY || cy > (inputH - padY)) return

        val unpadCx = ((cx - padX) / actualScaleX).coerceIn(0f, validSrcW.toFloat())
        val unpadCy = ((cy - padY) / actualScaleY).coerceIn(0f, validSrcH.toFloat())
        val realX = unpadCx * screenScaleX
        val realY = unpadCy * screenScaleY

        val rect = RectF(cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f)
        candidatesBuffer.add(Candidate(rect, StoneBox(realX, realY, score, clsId)))
    }

    private fun nms(items: List<Candidate>, iouThreshold: Float): List<StoneBox> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedByDescending { it.box.conf }
        val selected = ArrayList<Candidate>(sorted.size)
        for (cand in sorted) {
            var overlaps = false
            for (kept in selected) {
                if (iou(cand.rect, kept.rect) > iouThreshold) {
                    overlaps = true
                    break
                }
            }
            if (!overlaps) selected.add(cand)
        }
        return selected.map { it.box }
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
