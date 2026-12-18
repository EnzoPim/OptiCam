package com.opticam.x9pro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.*
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * CameraController
 *
 * Reconstruido do APK app-debug — base mais atualizada.
 *
 * Mudancas vs versao anterior do source:
 *  - template do request muda dinamicamente: TEMPLATE_MANUAL (6) quando DCG/UHDR ativo,
 *    TEMPLATE_PREVIEW (1) caso contrario. Reduz interferencia do pipeline auto.
 *  - `refreshPreview(recreateSession)` aceita parametro para recriar sessao quando
 *    o toggle de DCG/ISZ/UHDR muda (necessario porque o template novo so vale
 *    em sessao nova).
 *  - `onPreviewSizeDetermined` callback emite o tamanho ideal do preview para
 *    a UI configurar o AutoFitTextureView.
 *  - `NOISE_REDUCTION_MODE` no preview = HIGH_QUALITY (3) — melhor qualidade do
 *    feed enquanto mantemos NR=OFF na captura.
 *
 * Camera IDs fisicos (Find X9 Pro):
 *   "2" → LYT-828  (6.75mm, f/1.5)
 *   "3" → S5KJN5   (2.31mm, f/2.0)
 *   "4" → HP5      (16.53mm, f/2.1, 200MP)
 */
class CameraController(
    private val context: Context,
    private val previewSurface: Surface,
    private val onMetadata: (CaptureResult) -> Unit
) {
    companion object {
        private const val TAG = "CameraController"

        const val CAM_WIDE      = "2"
        const val CAM_ULTRAWIDE = "3"
        const val CAM_TELE      = "4"
        const val CAM_LOGICAL   = "0"

        private const val ZSL_RING_SIZE = 3   // frames mantidos no ring p/ fundir
    }

    var currentCameraId: String = CAM_WIDE
        private set

    var iso: Int = 100
    var shutterNs: Long = 16_666_666L          // 1/60s
    var iszEnabled: Boolean = false
    // Antigo "UHDR" repurposado em 2026-05-22: ativa o HDR burst manual (3 shots
    // com EV -2/0/+2 sequenciais). UHDR via vendor tag não funciona pra 3rd-party.
    var hdrBurstEnabled: Boolean = false
    var iszZoom: Float = 1.0f

    var onCaptureSaved: ((String) -> Unit)? = null
    var onPreviewSizeDetermined: ((Size) -> Unit)? = null
    // Disparado no PRIMEIRO frame de preview de uma sessão (regular ou extensão).
    // A UI usa pra trocar do quadro congelado pro feed ao vivo (transição suave).
    var onPreviewReady: (() -> Unit)? = null
    @Volatile private var previewReadyPending = false
    private fun firePreviewReadyOnce() {
        if (previewReadyPending) { previewReadyPending = false; onPreviewReady?.invoke() }
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawImageReader: ImageReader? = null
    private var jpegImageReader: ImageReader? = null
    private var characteristics: CameraCharacteristics? = null
    private var jpegSize = Size(4096, 3072)

    // ── ZSL (Zero Shutter Lag) — buffer contínuo de frames do preview ────────────
    // Quando ligado (= hdrBurstEnabled), o repeating request ALIMENTA um reader YUV; as
    // últimas frames ficam num ring. Na captura, pegamos as últimas (JÁ capturadas) e
    // fundimos → sem esperar captura nenhuma (sensação instantânea, estilo GCam HDR+).
    // Trade-off: frames são da MESMA exposição (AE do preview) → fusão = redução de ruído
    // + gainmap, não bracketing EV. Acesso ao ring só no cameraHandler (sem locks).
    var zslEnabled = false
    private var zslReader: ImageReader? = null
    private val zslRing = ArrayDeque<Image>()

    private val cameraThread = HandlerThread("CameraThread").also { it.start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraExecutor: Executor = Executors.newSingleThreadExecutor()

    @SuppressLint("MissingPermission")
    fun openCamera(cameraId: String = currentCameraId) {
        closeCamera()
        currentCameraId = cameraId
        characteristics = cameraManager.getCameraCharacteristics(cameraId)

        val map = characteristics!!.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val maxRaw = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            ?: Size(4096, 3072)
        val maxJpeg = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
            ?: Size(4096, 3072)

        jpegSize = maxJpeg
        rawImageReader  = ImageReader.newInstance(maxRaw.width,  maxRaw.height,  ImageFormat.RAW_SENSOR, 2)
        jpegImageReader = ImageReader.newInstance(maxJpeg.width, maxJpeg.height, ImageFormat.JPEG,       3)

        Log.i(TAG, "Abrindo Camera $cameraId | RAW: $maxRaw | JPEG: $maxJpeg | ZSL=$zslEnabled")
        onPreviewSizeDetermined?.invoke(maxJpeg)

        cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                createSession()
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                cameraDevice = null
            }
            override fun onError(camera: CameraDevice, error: Int) {
                Log.e(TAG, "Camera error: $error")
                camera.close()
                cameraDevice = null
            }
        }, cameraHandler)
    }

    private fun createSession() {
        val device     = cameraDevice ?: return
        val rawReader  = rawImageReader ?: return
        val jpegReader = jpegImageReader ?: return

        // ZSL: reader YUV que recebe TODO frame do preview; mantém as últimas no ring.
        zslReader?.close(); zslReader = null
        zslRing.forEach { it.close() }; zslRing.clear()
        if (zslEnabled) {
            zslReader = ImageReader.newInstance(
                jpegSize.width, jpegSize.height, ImageFormat.YUV_420_888, ZSL_RING_SIZE + 3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    zslRing.addLast(img)
                    while (zslRing.size > ZSL_RING_SIZE) zslRing.removeFirst().close()
                }, cameraHandler)
            }
        }

        val outputs = buildList {
            add(OutputConfiguration(previewSurface))
            add(OutputConfiguration(rawReader.surface))
            add(OutputConfiguration(jpegReader.surface))
            zslReader?.let { add(OutputConfiguration(it.surface)) }
        }

        // Preview regular usa AE automático (TEMPLATE_PREVIEW). A exposição manual
        // (ISO/shutter) é aplicada na CAPTURA (captureSingleShot), não no preview.
        val sessionParamsBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        buildPreviewRequest(sessionParamsBuilder)

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            cameraExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    startPreview()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "Session configure failed")
                }
            }
        ).apply {
            sessionParameters = sessionParamsBuilder.build()
        }

        device.createCaptureSession(sessionConfig)
    }

    private fun startPreview() {
        val session = captureSession ?: return
        val device  = cameraDevice ?: return

        // O device pode ter sido fechado entre o createCaptureSession e este callback
        // (ex.: reopen concorrente após captura NIGHT). cameraDevice != null não
        // garante que esteja aberto — o framework lança IllegalStateException.
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            buildPreviewRequest(builder)
            zslReader?.let { builder.addTarget(it.surface) }   // alimenta o ring ZSL
            previewReadyPending = true
            session.setRepeatingRequest(builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        firePreviewReadyOnce()
                        onMetadata(result)
                    }
                }, cameraHandler)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "startPreview: device/sessão já fechada — ignorando (${e.message})")
        } catch (e: android.hardware.camera2.CameraAccessException) {
            Log.w(TAG, "startPreview: CameraAccessException — ${e.message}")
        }
    }

    private fun buildPreviewRequest(builder: CaptureRequest.Builder) {
        builder.addTarget(previewSurface)
        // Preview com AE automático + AF contínuo (feed limpo e nítido). A exposição
        // manual fica só na captura still (captureSingleShot).
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)

        if (iszEnabled) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, calculateISZCrop(iszZoom))
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            builder.set(CaptureRequest.EDGE_MODE,            CaptureRequest.EDGE_MODE_OFF)
        }
    }

    /**
     * Captura única (botão padrão). Se `hdrBurstEnabled` estiver on, vira fusão HDR
     * (Motor 2): 3 exposições fundidas num Ultra HDR.
     */
    fun capture() {
        when {
            zslEnabled      -> captureZslFusion { path -> path?.let { onCaptureSaved?.invoke(it) } }
            hdrBurstEnabled -> captureHdrFusion { path -> path?.let { onCaptureSaved?.invoke(it) } }
            else            -> captureSingleShot(shutterNs, fileSuffix = "") {}
        }
    }

    @Volatile private var fusionInFlight = false

    /**
     * Motor 2 — HDR de verdade (caminho regular, sem DCG). Dispara as 3 exposições
     * (EV −2/0/+2 via shutter) em **burst** (não sequencial → ~3× mais rápido de capturar),
     * coleta os JPEGs e funde via [HdrFusion] (GPU, com fallback CPU) → Ultra HDR (`_FUSION`).
     *
     * Inspirado no HDR+ do Google: a velocidade vem de não fundir na CPU (aqui, GPU) e de
     * capturar tudo de uma vez. v1 SEM alinhamento — melhor apoiado/estático (handheld
     * gera ghosting; alinhamento é o próximo passo).
     */
    fun captureHdrFusion(onResult: (String?) -> Unit) {
        val session = captureSession
        val device = cameraDevice
        val jpegReader = jpegImageReader
        if (session == null || device == null || jpegReader == null) { onResult(null); return }
        if (fusionInFlight) { Log.w(TAG, "FUSION: já em andamento — ignorando"); return }
        fusionInFlight = true
        val tStart = android.os.SystemClock.elapsedRealtime()
        val evFactors = listOf(0.25, 1.0, 4.0)   // EV −2 / 0 / +2
        val frames = ArrayList<ByteArray>(evFactors.size)

        fun finish(path: String?) { fusionInFlight = false; onResult(path) }

        // Listener: coleta cada JPEG do burst; ao completar os 3, funde+encoda+salva (1×).
        var fuseStarted = false
        jpegReader.setOnImageAvailableListener({ reader ->
            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
            if (fuseStarted) { img.close(); return@setOnImageAvailableListener }
            try {
                val buf = img.planes[0].buffer
                val b = ByteArray(buf.remaining()); buf.get(b); frames.add(b)
            } finally { img.close() }
            if (frames.size < evFactors.size) return@setOnImageAvailableListener
            fuseStarted = true
            Log.i(TAG, "FUSION: ${frames.size} frames capturados (+${android.os.SystemClock.elapsedRealtime() - tStart}ms) — fundindo")
            val fused = HdrFusion.fuse(frames)
            if (fused == null) { finish(null); return@setOnImageAvailableListener }
            val bytes = YuvProcessor.encodeUltraHdrFromBitmap(fused)
            fused.recycle()
            if (bytes == null) { finish(null); return@setOnImageAvailableListener }
            DngSaver.saveJpegBytes(context, bytes, "FUSION") { path ->
                val ms = android.os.SystemClock.elapsedRealtime() - tStart
                Log.i(TAG, "FUSION: salvo $path | latência ${ms}ms")
                finish(path)
            }
        }, cameraHandler)

        // Dispara as 3 exposições de uma vez (burst).
        try {
            val requests = evFactors.map { ev ->
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jpegReader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, (shutterNs * ev).toLong().coerceAtLeast(1L))
                    if (iszEnabled) set(CaptureRequest.SCALER_CROP_REGION, calculateISZCrop(iszZoom))
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                }.build()
            }
            session.captureBurst(requests, null, cameraHandler)
        } catch (e: Exception) {
            Log.e(TAG, "FUSION: erro no burst: ${e.message}"); finish(null)
        }
    }

    /**
     * Motor 2 + ZSL — captura INSTANTÂNEA: pega as últimas frames JÁ bufferizadas do ring
     * (sem disparar captura nenhuma) e funde na GPU → Ultra HDR. Sensação "sem lag" estilo
     * GCam. Frames são da mesma exposição (AE do preview) → fusão = redução de ruído +
     * gainmap (não bracketing EV). Requer `zslEnabled` (sessão recriada com o stream ZSL).
     */
    fun captureZslFusion(onResult: (String?) -> Unit) {
        if (!zslEnabled) { Log.w(TAG, "ZSL: não está ativo"); onResult(null); return }
        if (fusionInFlight) { Log.w(TAG, "ZSL: fusão em andamento — ignorando"); return }
        cameraHandler.post {
            val grabbed = ArrayList(zslRing)   // snapshot das frames bufferizadas
            zslRing.clear()                    // assume posse; o ring se refaz com o preview
            if (grabbed.size < 2) {
                grabbed.forEach { it.close() }
                Log.w(TAG, "ZSL: buffer insuficiente (${grabbed.size}) — aguarde o preview")
                onResult(null); return@post
            }
            fusionInFlight = true
            val tStart = android.os.SystemClock.elapsedRealtime()
            val jpegs = ArrayList<ByteArray>(grabbed.size)
            for (img in grabbed) {
                try { YuvProcessor.imageToSdrJpeg(img)?.let { jpegs.add(it) } } finally { img.close() }
            }
            Log.i(TAG, "ZSL: ${jpegs.size} frames do ring (instantâneo) — fundindo")
            val fused = HdrFusion.fuse(jpegs)
            if (fused == null) { fusionInFlight = false; onResult(null); return@post }
            val bytes = YuvProcessor.encodeUltraHdrFromBitmap(fused)
            fused.recycle()
            if (bytes == null) { fusionInFlight = false; onResult(null); return@post }
            DngSaver.saveJpegBytes(context, bytes, "ZSL") { path ->
                Log.i(TAG, "ZSL: salvo $path | latência ${android.os.SystemClock.elapsedRealtime() - tStart}ms")
                fusionInFlight = false; onResult(path)
            }
        }
    }

    /**
     * Disparo único de captura RAW+JPEG com shutter customizável e sufixo no nome do arquivo.
     * Chama `onShotComplete()` após o DNG ser salvo (slowest path). Reutilizado tanto pela
     * captura única quanto por cada frame do burst HDR.
     */
    private fun captureSingleShot(
        exposureNs: Long,
        fileSuffix: String,
        onShotComplete: () -> Unit
    ) {
        val session    = captureSession ?: return run { onShotComplete() }
        val device     = cameraDevice ?: return run { onShotComplete() }
        val rawReader  = rawImageReader ?: return run { onShotComplete() }
        val jpegReader = jpegImageReader ?: return run { onShotComplete() }

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(rawReader.surface)
        builder.addTarget(jpegReader.surface)

        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposureNs, 33_333_333L))

        if (iszEnabled) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, calculateISZCrop(iszZoom))
        }
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        builder.set(CaptureRequest.EDGE_MODE,            CaptureRequest.EDGE_MODE_OFF)
        builder.set(CaptureRequest.SHADING_MODE,         CaptureRequest.SHADING_MODE_FAST)

        var pendingImage: Image? = null
        var pendingResult: TotalCaptureResult? = null
        val pendingLock = Any()

        fun trySave() {
            val image = pendingImage
            val result = pendingResult
            if (image != null && result != null) {
                pendingImage = null
                pendingResult = null
                DngSaver.save(context, image, result, characteristics!!, fileSuffix) { path ->
                    onCaptureSaved?.invoke(path)
                    onShotComplete()  // sinal pro encadeamento do burst
                }
            }
        }

        rawReader.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            synchronized(pendingLock) {
                pendingImage = image
                trySave()
            }
        }, cameraHandler)

        jpegReader.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            DngSaver.saveJpeg(context, image, fileSuffix) { path ->
                Log.i(TAG, "JPEG salvo: $path")
            }
        }, cameraHandler)

        val request = builder.build()
        session.capture(request,
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val actualIso     = result.get(CaptureResult.SENSOR_SENSITIVITY)
                    val actualShutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    Log.i(TAG, "Shot$fileSuffix completo | ISO=$actualIso | " +
                            "Shutter=${actualShutter}ns")
                    synchronized(pendingLock) {
                        pendingResult = result
                        trySave()
                    }
                }
            }, cameraHandler)
    }

    /**
     * Calcula o Rect de crop para ISZ dado um fator de zoom.
     * Base: SENSOR_INFO_ACTIVE_ARRAY_SIZE reportado pela Camera2 (binned: 4096x3072).
     */
    fun calculateISZCrop(zoom: Float): Rect {
        val chars = characteristics ?: return Rect(0, 0, 4096, 3072)
        val arr = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: Rect(0, 0, 4096, 3072)
        val sensorW = arr.width()
        val sensorH = arr.height()
        val cx = sensorW / 2
        val cy = sensorH / 2
        val halfW = (sensorW / (2f * zoom)).toInt()
        val halfH = (sensorH / (2f * zoom)).toInt()
        return Rect(
            (cx - halfW).coerceAtLeast(0),
            (cy - halfH).coerceAtLeast(0),
            (cx + halfW).coerceAtMost(sensorW),
            (cy + halfH).coerceAtMost(sensorH)
        )
    }

    /**
     * Atualiza o preview. Se `recreateSession=true`, refaz a sessao inteira
     * (necessario quando o template muda — toggle DCG/UHDR).
     */
    fun refreshPreview(recreateSession: Boolean = false) {
        if (recreateSession) createSession() else startPreview()
    }

    // dumpVendorKeysOnce() (enumerava chars.keys vendor por câmera) e
    // probeExtensionsOnce() (extensions por câmera física) foram REMOVIDOS em
    // 2026-05-23 — eram diagnóstico. Achados no memory [[investigation-probes-removed]].
    // probeAllCamerasExtensions() (abaixo) ficou: lista extensions de TODAS as
    // câmeras, é informativo e barato.

    private var extensionCameraDevice: CameraDevice? = null
    private var extensionSession: CameraExtensionSession? = null
    private var extensionJpegReader: ImageReader? = null
    private var extensionYuvReader: ImageReader? = null

    /**
     * Single-flight da captura por extensão. Duplo-toque disparava 2 sessões de
     * extensão concorrentes (uma fechava o device da outra → "Function not
     * implemented (-38)" → crash no reopen). Volátil: setado na main thread e lido
     * nos callbacks da extension/câmera (executor). Resetado em closeExtensionPreview().
     */
    @Volatile private var extCaptureInFlight = false

    /** Formato de saída da extensão. YUV expõe os pixels DCG p/ pós nosso. */
    enum class NightOutput { JPEG, YUV }

    private fun extLabel(extension: Int): String = when (extension) {
        CameraExtensionCharacteristics.EXTENSION_NIGHT -> "NIGHT"
        CameraExtensionCharacteristics.EXTENSION_BOKEH -> "BOKEH"
        else -> "EXT$extension"
    }

    // ── Preview de extensão PERSISTENTE (sessão "quente") ────────────────────────
    // Em vez de abrir→capturar→fechar por foto (pagava ~1s de setup toda vez), a
    // CameraExtensionSession fica VIVA alimentando o preview ON-SCREEN. Capturar vira
    // só session.capture() numa sessão já configurada → shutter DCG bem mais rápido.
    // Trade-off: extensões NÃO expõem manual/RAW/HDR-burst — esses ficam só no modo
    // regular. Por isso é um modo alternável, não substituto do pipeline regular.

    private var liveExtension: Int = -1
    private var liveOutput: NightOutput = NightOutput.JPEG
    private var liveStillSurface: Surface? = null
    @Volatile private var pendingStillCallback: ((String?) -> Unit)? = null
    @Volatile private var stillTStart: Long = 0L
    // Opção B: sink alternável do reader YUV. Quando setado, intercepta as Images da
    // extensão (ex.: coletar 2 renderizações p/ o gainmap de par) em vez do save normal.
    @Volatile private var yuvFrameSink: ((android.media.Image) -> Unit)? = null

    // Zoom/lente DENTRO da extensão. Se a extensão expõe CONTROL_ZOOM_RATIO, dá pra
    // trocar de lente óptica na cam lógica "0" SEM sair do DCG (a HAL escolhe a física
    // 2/3/4 pelo zoom pedido). Presets calculados das focais equivalentes das físicas.
    private var liveZoomSupported = false
    @Volatile private var liveZoomRatio = 1.0f
    private var zoomRange: android.util.Range<Float>? = null
    private var lensZoomsComputed = false
    private var ultrawideZoom = 0.6f
    private var teleZoom = 3.0f

    /** True se a extensão ativa permite trocar de lente via zoom-ratio. */
    val extensionZoomSupported: Boolean get() = liveZoomSupported

    /** True enquanto o preview de extensão (sessão quente) está configurado. */
    val isExtensionPreviewActive: Boolean get() = extensionSession != null

    /** Calcula os zoom-ratios das lentes (UW/W/T) das focais equivalentes das físicas. */
    private fun computeLensZooms() {
        if (lensZoomsComputed) return
        lensZoomsComputed = true
        try {
            fun equiv(id: String): Float? {
                val c = cameraManager.getCameraCharacteristics(id)
                val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
                val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
                return f / s.width   // ∝ FOV horizontal: focal maior / sensor menor = mais zoom
            }
            val wide = equiv(CAM_WIDE)
            val uw   = equiv(CAM_ULTRAWIDE)
            val tele = equiv(CAM_TELE)
            if (wide != null && wide > 0f) {
                if (uw != null)   ultrawideZoom = (uw / wide).coerceIn(0.1f, 1.0f)
                if (tele != null) teleZoom      = (tele / wide).coerceAtLeast(1.5f)
            }
            Log.i(TAG, "Lens zooms calc.: UW=${"%.2f".format(ultrawideZoom)}x W=1.00x T=${"%.2f".format(teleZoom)}x")
        } catch (e: Exception) {
            Log.w(TAG, "computeLensZooms falhou: ${e.message}")
        }
    }

    /** Zoom-ratio correspondente a cada lente física, p/ trocar de lente na extensão. */
    fun lensZoomRatio(camId: String): Float {
        computeLensZooms()
        return when (camId) {
            CAM_ULTRAWIDE -> ultrawideZoom
            CAM_TELE      -> teleZoom
            else          -> 1.0f
        }
    }

    /**
     * Troca de lente/zoom DENTRO da extensão (sem sair do DCG), reemitindo o preview
     * repeating com CONTROL_ZOOM_RATIO. Retorna false se a extensão não expõe zoom.
     */
    fun setExtensionZoom(ratio: Float): Boolean {
        val session = extensionSession ?: return false
        val camera = extensionCameraDevice ?: return false
        if (!liveZoomSupported) return false
        val clamped = zoomRange?.let { ratio.coerceIn(it.lower, it.upper) } ?: ratio
        liveZoomRatio = clamped
        return try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            req.addTarget(previewSurface)
            req.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
            session.setRepeatingRequest(req.build(), cameraExecutor,
                object : CameraExtensionSession.ExtensionCaptureCallback() {})
            Log.i(TAG, "${extLabel(liveExtension)}: zoom → ${"%.2f".format(clamped)}x")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setExtensionZoom falhou: ${e.message}"); false
        }
    }

    /**
     * Probe profundo (2026-05-23): o que NIGHT/BOKEH expõem p/ zoom/lente. Decide se dá
     * pra trocar de lente dentro do DCG. Loga: range de zoom da cam0, se cada extensão
     * tem CONTROL_ZOOM_RATIO nas available request keys, e as focais das físicas.
     */
    fun probeExtensionZoomCapabilities() {
        try {
            val logical = cameraManager.getCameraCharacteristics(CAM_LOGICAL)
            val zr = logical.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            Log.i(TAG, "══ Probe zoom/lente ══ cam0 ZOOM_RATIO_RANGE=$zr")
            val extChars = cameraManager.getCameraExtensionCharacteristics(CAM_LOGICAL)
            for (ext in extChars.supportedExtensions) {
                val keys = try { extChars.getAvailableCaptureRequestKeys(ext) }
                           catch (e: Exception) { emptySet<CaptureRequest.Key<*>>() }
                val hasZoom = keys.any { it == CaptureRequest.CONTROL_ZOOM_RATIO }
                Log.i(TAG, "  ext ${extLabel(ext)}: CONTROL_ZOOM_RATIO=$hasZoom | ${keys.size} req-keys: ${keys.map { it.name }}")
            }
            for (id in listOf(CAM_WIDE, CAM_ULTRAWIDE, CAM_TELE)) {
                val c = cameraManager.getCameraCharacteristics(id)
                val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()
                val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                Log.i(TAG, "  cam $id focal=$f sensor=$s")
            }
            // Formatos de still suportados por extensão — decide o caminho do Motor 2.
            // P010 (10-bit) = dados HDR REAIS com DCG → libultrahdr faz Ultra HDR genuíno.
            val fmts = listOf(
                "JPEG" to ImageFormat.JPEG,
                "YUV_420_888" to ImageFormat.YUV_420_888,
                "YCBCR_P010(10bit)" to ImageFormat.YCBCR_P010,
                "PRIVATE" to ImageFormat.PRIVATE,
                "RAW_SENSOR" to ImageFormat.RAW_SENSOR
            )
            for (ext in extChars.supportedExtensions) {
                val supported = fmts.mapNotNull { (name, fmt) ->
                    val sizes = try { extChars.getExtensionSupportedSizes(ext, fmt) } catch (e: Exception) { emptyList() }
                    if (sizes.isNotEmpty()) "$name(max ${sizes.maxByOrNull { it.width * it.height }})" else null
                }
                Log.i(TAG, "  ext ${extLabel(ext)} still-formats: $supported")
            }
            computeLensZooms()
            Log.i(TAG, "══ fim probe zoom ══")
        } catch (e: Exception) {
            Log.w(TAG, "probeExtensionZoomCapabilities falhou: ${e.message}")
        }
    }

    private fun pickExtPreviewSize(extChars: CameraExtensionCharacteristics, extension: Int): Size {
        val sizes = extChars.getExtensionSupportedSizes(
            extension, android.graphics.SurfaceTexture::class.java
        )
        return sizes.minByOrNull { kotlin.math.abs(it.width.toLong() * it.height - 1920L * 1080) }
            ?: sizes.firstOrNull() ?: Size(1920, 1080)
    }

    /**
     * Tamanho de preview que a extensão suporta — a UI dimensiona o TextureView com
     * isto ANTES de abrir a sessão (o surface on-screen precisa bater num tamanho
     * válido da extensão). Retorna null se a extensão não existe na cam "0".
     */
    fun extensionPreviewSize(extension: Int): Size? {
        return try {
            val extChars = cameraManager.getCameraExtensionCharacteristics(CAM_LOGICAL)
            if (!extChars.supportedExtensions.contains(extension)) null
            else pickExtPreviewSize(extChars, extension)
        } catch (e: Exception) {
            Log.e(TAG, "extensionPreviewSize falhou: ${e.message}"); null
        }
    }

    /**
     * Abre a CameraExtensionSession (NIGHT/BOKEH) na cam "0" como PREVIEW AO VIVO,
     * usando o previewSurface ON-SCREEN. A UI precisa ter dimensionado o buffer do
     * TextureView pra extensionPreviewSize(extension) ANTES de chamar isto.
     */
    @SuppressLint("MissingPermission")
    fun openExtensionPreview(extension: Int, output: NightOutput = NightOutput.JPEG, zoomRatio: Float = 1.0f) {
        val tag = extLabel(extension)
        val extChars = try {
            cameraManager.getCameraExtensionCharacteristics(CAM_LOGICAL)
        } catch (e: Exception) {
            Log.e(TAG, "$tag: getCameraExtensionCharacteristics falhou: ${e.message}"); return
        }
        if (!extChars.supportedExtensions.contains(extension)) {
            Log.w(TAG, "$tag: cam $CAM_LOGICAL não suporta essa extensão"); return
        }
        // Detecta suporte a zoom/troca-de-lente nesta extensão.
        val reqKeys = try { extChars.getAvailableCaptureRequestKeys(extension) }
                      catch (e: Exception) { emptySet<CaptureRequest.Key<*>>() }
        liveZoomSupported = reqKeys.any { it == CaptureRequest.CONTROL_ZOOM_RATIO }
        zoomRange = try {
            cameraManager.getCameraCharacteristics(CAM_LOGICAL)
                .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } catch (e: Exception) { null }
        liveZoomRatio = zoomRange?.let { zoomRatio.coerceIn(it.lower, it.upper) } ?: zoomRatio
        Log.i(TAG, "$tag: zoom suportado=$liveZoomSupported range=$zoomRange | zoom inicial=${"%.2f".format(liveZoomRatio)}x")

        val stillFormat = if (output == NightOutput.YUV) ImageFormat.YUV_420_888 else ImageFormat.JPEG
        val stillSizes = extChars.getExtensionSupportedSizes(extension, stillFormat)
        if (output == NightOutput.YUV && stillSizes.isEmpty()) {
            Log.w(TAG, "$tag: extensão não expõe YUV_420_888 — abortando preview"); return
        }
        val stillSize = stillSizes.maxByOrNull { it.width * it.height } ?: Size(4096, 3072)
        val previewSize = pickExtPreviewSize(extChars, extension)
        Log.i(TAG, "$tag: abrindo preview AO VIVO | still=$output ${stillSize.width}x${stillSize.height} | preview $previewSize")

        liveExtension = extension
        liveOutput = output

        // Solta a sessão regular (cam física) e qualquer extensão anterior.
        closeCamera()
        closeExtensionPreviewInternal()

        // Reader do still PERSISTENTE — criado uma vez, reusado a cada captura. O
        // callback de cada foto vem de pendingStillCallback (setado em captureExtensionStill).
        val stillSurface: Surface
        if (output == NightOutput.YUV) {
            extensionYuvReader = ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    // Opção B: se há sink ativo, ele consome a Image (e nós fechamos).
                    val sink = yuvFrameSink
                    if (sink != null) {
                        try { sink(image) } finally { image.close() }
                        return@setOnImageAvailableListener
                    }
                    val cb = pendingStillCallback; pendingStillCallback = null
                    try {
                        val jpegBytes = YuvProcessor.toJpeg(image)
                        if (jpegBytes != null) {
                            DngSaver.saveJpegBytes(context, jpegBytes, "${tag}_HDR") { path ->
                                val ms = android.os.SystemClock.elapsedRealtime() - stillTStart
                                Log.i(TAG, "$tag(HDR): salvo $path | latência ${ms}ms")
                                cb?.invoke(path)
                            }
                        } else cb?.invoke(null)
                    } finally { image.close() }
                }, cameraHandler)
            }
            stillSurface = extensionYuvReader!!.surface
        } else {
            extensionJpegReader = ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 1).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val cb = pendingStillCallback; pendingStillCallback = null
                    DngSaver.saveJpeg(context, image, tag) { path ->
                        val ms = android.os.SystemClock.elapsedRealtime() - stillTStart
                        Log.i(TAG, "$tag: JPEG salvo $path | latência ${ms}ms")
                        cb?.invoke(path)
                    }
                }, cameraHandler)
            }
            stillSurface = extensionJpegReader!!.surface
        }
        liveStillSurface = stillSurface

        cameraManager.openCamera(CAM_LOGICAL, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                extensionCameraDevice = camera
                // Preview ON-SCREEN (TextureView, já dimensionado pela UI) + still output.
                val outputs = listOf(
                    OutputConfiguration(previewSurface),
                    OutputConfiguration(stillSurface)
                )
                val extConfig = ExtensionSessionConfiguration(
                    extension, outputs, cameraExecutor,
                    object : CameraExtensionSession.StateCallback() {
                        override fun onConfigured(session: CameraExtensionSession) {
                            extensionSession = session
                            Log.i(TAG, "$tag: preview AO VIVO configurado — sessão quente pronta")
                            try {
                                val previewReq = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                previewReq.addTarget(previewSurface)
                                if (liveZoomSupported) previewReq.set(CaptureRequest.CONTROL_ZOOM_RATIO, liveZoomRatio)
                                previewReadyPending = true
                                session.setRepeatingRequest(previewReq.build(), cameraExecutor,
                                    object : CameraExtensionSession.ExtensionCaptureCallback() {
                                        override fun onCaptureStarted(s: CameraExtensionSession, r: CaptureRequest, ts: Long) {
                                            firePreviewReadyOnce()  // 1º frame ao vivo
                                        }
                                    })
                            } catch (e: Exception) {
                                Log.e(TAG, "$tag: erro iniciando preview ao vivo: ${e.message}")
                            }
                        }
                        override fun onConfigureFailed(session: CameraExtensionSession) {
                            Log.e(TAG, "$tag: preview ao vivo configure FAILED")
                        }
                    }
                )
                try {
                    camera.createExtensionSession(extConfig)
                } catch (e: Exception) {
                    Log.e(TAG, "$tag: createExtensionSession falhou: ${e.message}")
                }
            }
            override fun onDisconnected(camera: CameraDevice) { camera.close(); extensionCameraDevice = null }
            override fun onError(camera: CameraDevice, error: Int) {
                Log.e(TAG, "$tag: camera error $error"); camera.close(); extensionCameraDevice = null
            }
        }, cameraHandler)
    }

    /**
     * Captura um still na sessão de extensão JÁ ABERTA (quente). Rápido: sem setup
     * de sessão, só session.capture(). Salva via o reader persistente; o path volta
     * pelo onResult. Single-flight via extCaptureInFlight.
     */
    fun captureExtensionStill(onResult: (String?) -> Unit) {
        val session = extensionSession
        val camera = extensionCameraDevice
        val stillSurface = liveStillSurface
        if (session == null || camera == null || stillSurface == null) {
            Log.w(TAG, "captureExtensionStill: preview de extensão não está ativo")
            onResult(null); return
        }
        if (extCaptureInFlight) {
            Log.w(TAG, "${extLabel(liveExtension)}: captura já em andamento — ignorando toque")
            return
        }
        val tag = extLabel(liveExtension)
        extCaptureInFlight = true
        stillTStart = android.os.SystemClock.elapsedRealtime()
        pendingStillCallback = { path ->
            extCaptureInFlight = false
            onResult(path)
        }
        try {
            val stillReq = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            stillReq.addTarget(stillSurface)
            if (liveZoomSupported) stillReq.set(CaptureRequest.CONTROL_ZOOM_RATIO, liveZoomRatio)
            session.capture(stillReq.build(), cameraExecutor,
                object : CameraExtensionSession.ExtensionCaptureCallback() {
                    override fun onCaptureStarted(s: CameraExtensionSession, r: CaptureRequest, ts: Long) {
                        val ms = android.os.SystemClock.elapsedRealtime() - stillTStart
                        Log.i(TAG, "$tag: still iniciado (+${ms}ms)")
                    }
                    override fun onCaptureFailed(s: CameraExtensionSession, r: CaptureRequest) {
                        Log.e(TAG, "$tag: still FALHOU")
                        val cb = pendingStillCallback; pendingStillCallback = null
                        extCaptureInFlight = false
                        cb?.invoke(null)
                    }
                })
        } catch (e: Exception) {
            Log.e(TAG, "$tag: erro no still: ${e.message}")
            pendingStillCallback = null
            extCaptureInFlight = false
            onResult(null)
        }
    }

    /**
     * Opção B (Motor 2) — captura DUAS renderizações NIGHT na sessão quente: 1ª normal,
     * 2ª com `tonemap.curve` que comprime as altas luzes. Gera um Ultra HDR com gainmap
     * MEDIDO do par (via [YuvProcessor.encodeUltraHdrFromPair]); se a extensão IGNORAR a
     * curva (renderizações idênticas), cai pro gainmap de 1 frame (Opção A). Mantém DCG.
     * Salva sufixo `_HDR2`. Requer API 34.
     */
    fun captureExtensionPairHdr(onResult: (String?) -> Unit) {
        val session = extensionSession
        val camera = extensionCameraDevice
        val stillSurface = liveStillSurface
        if (session == null || camera == null || stillSurface == null) {
            Log.w(TAG, "pairHdr: preview de extensão não está ativo"); onResult(null); return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.w(TAG, "pairHdr: requer API 34 — usando captura simples"); captureExtensionStill(onResult); return
        }
        if (extCaptureInFlight) {
            Log.w(TAG, "${extLabel(liveExtension)}: captura já em andamento — ignorando"); return
        }
        val tag = extLabel(liveExtension)
        extCaptureInFlight = true
        val tStart = android.os.SystemClock.elapsedRealtime()
        val shots = ArrayList<Bitmap>(2)

        fun done(path: String?) { yuvFrameSink = null; extCaptureInFlight = false; onResult(path) }

        fun shoot(curved: Boolean) {
            try {
                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                req.addTarget(stillSurface)
                if (liveZoomSupported) req.set(CaptureRequest.CONTROL_ZOOM_RATIO, liveZoomRatio)
                if (curved) {
                    req.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                    req.set(CaptureRequest.TONEMAP_CURVE, highlightCompressCurve())
                }
                session.capture(req.build(), cameraExecutor,
                    object : CameraExtensionSession.ExtensionCaptureCallback() {
                        override fun onCaptureFailed(s: CameraExtensionSession, r: CaptureRequest) {
                            Log.e(TAG, "$tag pairHdr: shot FALHOU"); shots.forEach { it.recycle() }; done(null)
                        }
                    })
            } catch (e: Exception) { Log.e(TAG, "$tag pairHdr shoot: ${e.message}"); done(null) }
        }

        yuvFrameSink = sink@{ image ->
            val jpeg = YuvProcessor.imageToSdrJpeg(image) ?: return@sink
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return@sink
            shots.add(bmp)
            if (shots.size < 2) {
                Log.i(TAG, "$tag pairHdr: 1ª renderização ok — disparando 2ª (tonemap.curve)")
                shoot(curved = true)
            } else {
                yuvFrameSink = null
                // shots[0] = normal (intenção HDR/brilhante), shots[1] = curva (base SDR)
                val bytes = YuvProcessor.encodeUltraHdrFromPair(shots[1], shots[0])
                    ?: YuvProcessor.encodeUltraHdrFromBitmap(shots[0])   // fallback Opção A
                shots.forEach { it.recycle() }
                if (bytes == null) { done(null); return@sink }
                DngSaver.saveJpegBytes(context, bytes, "${tag}_HDR2") { path ->
                    val ms = android.os.SystemClock.elapsedRealtime() - tStart
                    Log.i(TAG, "$tag(HDR par): salvo $path | latência ${ms}ms")
                    done(path)
                }
            }
        }
        shoot(curved = false)
    }

    /** Curva de tonemap que comprime as altas luzes (rolloff p/ ~0.7 em 1.0). */
    private fun highlightCompressCurve(): android.hardware.camera2.params.TonemapCurve {
        val pts = floatArrayOf(0f, 0f, 0.25f, 0.25f, 0.5f, 0.5f, 0.75f, 0.62f, 1f, 0.7f)
        return android.hardware.camera2.params.TonemapCurve(pts, pts, pts)
    }

    /** Fecha o preview de extensão (sessão quente) e libera o device. */
    fun closeExtensionPreview() {
        closeExtensionPreviewInternal()
    }

    private fun closeExtensionPreviewInternal() {
        extCaptureInFlight = false
        pendingStillCallback = null
        yuvFrameSink = null
        liveStillSurface = null
        try { extensionSession?.close() } catch (_: Exception) {}
        extensionSession = null
        try { extensionCameraDevice?.close() } catch (_: Exception) {}
        extensionCameraDevice = null
        extensionJpegReader?.close()
        extensionJpegReader = null
        extensionYuvReader?.close()
        extensionYuvReader = null
    }

    /**
     * Probe de TODAS as câmeras do device (não só as físicas 2/3/4 que usamos).
     * Extensions OEM normalmente vivem na câmera LÓGICA "0", não nas físicas.
     * Chamado uma vez. Lista extensions + se a câmera é lógica (multi-physical).
     */
    fun probeAllCamerasExtensions() {
        try {
            val ids = cameraManager.cameraIdList
            Log.i(TAG, "══ Probe global de extensions — câmeras: ${ids.toList()} ══")
            for (id in ids) {
                try {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    val isLogical = caps?.contains(
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
                    ) ?: false
                    val physIds = if (isLogical) chars.physicalCameraIds else emptySet()
                    val extChars = cameraManager.getCameraExtensionCharacteristics(id)
                    val supported = extChars.supportedExtensions
                    val names = supported.joinToString(",") { ext ->
                        when (ext) {
                            0 -> "AUTO"; 1 -> "FACE_RETOUCH"; 2 -> "BOKEH"
                            3 -> "HDR"; 4 -> "NIGHT"; else -> "EXT$ext"
                        }
                    }
                    Log.i(TAG, "  cam \"$id\" logical=$isLogical phys=$physIds extensions=[$names]")
                } catch (e: Throwable) {
                    Log.w(TAG, "  cam \"$id\" probe falhou: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            Log.i(TAG, "══ fim do probe global ══")
        } catch (e: Throwable) {
            Log.w(TAG, "probeAllCamerasExtensions falhou: ${e.message}")
        }
    }

    fun closeCamera() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        rawImageReader?.close()
        rawImageReader = null
        jpegImageReader?.close()
        jpegImageReader = null
        zslRing.forEach { try { it.close() } catch (_: Exception) {} }
        zslRing.clear()
        zslReader?.close()
        zslReader = null
    }

    /**
     * Libera TODOS os recursos do controller: câmera, extensão, e a thread/executor
     * de background. OBRIGATÓRIO chamar ao descartar a instância — senão a HandlerThread
     * e o ExecutorService vazam (cada `new CameraController` cria os seus). A instância
     * não deve ser reutilizada após release().
     */
    fun release() {
        closeExtensionPreview()
        closeCamera()
        cameraThread.quitSafely()
        (cameraExecutor as? java.util.concurrent.ExecutorService)?.shutdown()
    }
}
