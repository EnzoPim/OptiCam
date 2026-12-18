package com.opticam.x9pro

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraExtensionCharacteristics
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.opticam.x9pro.databinding.ActivityMainBinding

/**
 * MainActivity (sincronizada com APK app-debug)
 *
 * Mudancas vs versao anterior:
 *  - Layout usa [AutoFitTextureView] (nao TextureView), recebendo aspect ratio
 *    do tamanho de preview decidido pelo CameraController.
 *  - `applySettings(isStructuralChange)` recria sessao quando toggle DCG/ISZ/UHDR muda
 *    (template do request muda nesses casos).
 *  - Strings vao via R.string para localizacao consistente.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var cameraController: CameraController? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Botão "EXT" (era DCG) — cicla OFF → NIGHT → BOKEH. Ambos usam o
    // CameraExtensionSession (pipeline PRIVILEGIADO da Oppo com DOL/DCG, via API
    // oficial AOSP) na câmera lógica "0". NIGHT é multi-frame (mais lento, mais luz);
    // BOKEH é single-frame de retrato (shutter rápido, pouco lag) — candidato a default.
    private enum class ExtMode { OFF, NIGHT, BOKEH }
    private var extMode = ExtMode.OFF
    // Long-press no botão alterna saída: false = JPEG (HAL Oplus encoda),
    // true = YUV_420_888 (pixels DCG crus → nós encodamos via YuvProcessor → Motor 2).
    private var extYuvMode = false
    // Tamanho de preview que a extensão exige (ex.: NIGHT 1920x1080, BOKEH 1280x960).
    // Re-aplicado em onSurfaceTextureSizeChanged porque o TextureView base reseta o
    // buffer pro tamanho (retrato) da view a cada relayout, e a extensão exige um
    // tamanho EXATO da lista suportada (senão "Repeating request surface ... not supported").
    private var pendingExtPreviewSize: Size? = null
    private var probesLogged = false   // diagnósticos de extensão rodam só uma vez
    private var iszActive     = false
    // Botão "HDR" (era UHDR) — agora liga o HDR burst manual (3 shots com EV ±2).
    private var hdrBurstActive = false
    private var overlayActive = false
    private var currentCam    = CameraController.CAM_WIDE

    private val shutterOptions = listOf(
        500_000L,        // 1/2000
        1_000_000L,      // 1/1000
        2_000_000L,      // 1/500
        4_000_000L,      // 1/250
        8_000_000L,      // 1/125
        16_666_666L,     // 1/60
        33_333_333L,     // 1/30
        66_666_666L,     // 1/15
        125_000_000L,    // 1/8
        250_000_000L     // 1/4
    )
    private val shutterLabels = listOf(
        "1/2000", "1/1000", "1/500", "1/250", "1/125",
        "1/60", "1/30", "1/15", "1/8", "1/4"
    )
    private var shutterIndex = 5  // default 1/60

    companion object {
        private const val PERMISSION_REQUEST = 100
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupUI()
        checkPermissions()
    }

    private fun checkPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            needed += Manifest.permission.CAMERA
        if (needed.isEmpty()) setupCamera()
        else ActivityCompat.requestPermissions(this, needed.toTypedArray(), PERMISSION_REQUEST)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            setupCamera()
        } else {
            Toast.makeText(this, getString(R.string.permission_denied), Toast.LENGTH_LONG).show()
        }
    }

    private fun setupCamera() {
        val tv = binding.textureView
        // Listener sempre setado: onSurfaceTextureSizeChanged re-aplica o tamanho da
        // extensão (o TextureView base teimosamente reseta o buffer pro tamanho da view).
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                openCamera(Surface(st))
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                pendingExtPreviewSize?.let { st.setDefaultBufferSize(it.width, it.height) }
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (tv.isAvailable) openCamera(Surface(tv.surfaceTexture))
    }

    private fun openCamera(surface: Surface) {
        // release() (não closeCamera) — encerra a thread/executor do controller antigo.
        // Sem isso, cada recriação (troca de lente/onResume) vazaria threads.
        cameraController?.release()
        cameraController = CameraController(this, surface) { result ->
            // Parse acontece sempre — os chips top-right (statusISZ/statusSensorMode) são
            // sempre visíveis. Só a janela grande de debug (overlayText) depende do toggle.
            val data = MetadataReader.parse(result)
            mainHandler.post {
                binding.statusISZ.text = getString(
                    if (data.isISZActive) R.string.isz_active else R.string.isz_inactive
                )
                binding.statusSensorMode.text =
                    if (data.sensorModeFromList < 0) getString(R.string.sensor_mode_unavailable)
                    else getString(R.string.sensor_mode_format, data.sensorModeFromList)
                if (overlayActive) {
                    binding.overlayText.text = MetadataReader.format(data)
                }
            }
        }.also { ctrl ->
            ctrl.iso          = getSelectedISO()
            ctrl.shutterNs    = shutterOptions[shutterIndex]
            ctrl.zslEnabled   = hdrBurstActive   // ZSL liga junto com o HDR (sessão precisa do stream)
            ctrl.iszEnabled   = iszActive
            ctrl.hdrBurstEnabled = hdrBurstActive
            ctrl.iszZoom      = getISZZoom()
            ctrl.onCaptureSaved = { path ->
                mainHandler.post {
                    setCaptureEnabled(true)   // reabilita após fusão/captura concluir
                    Toast.makeText(this, getString(R.string.capture_saved, path), Toast.LENGTH_SHORT).show()
                }
            }
            ctrl.onPreviewSizeDetermined = { size ->
                mainHandler.post {
                    binding.textureView.setAspectRatio(size.height, size.width)
                    binding.textureView.surfaceTexture?.setDefaultBufferSize(size.width, size.height)
                }
            }
            ctrl.onPreviewReady = {
                // 1º frame do feed novo chegou → some o quadro congelado suavemente.
                mainHandler.post { fadeOutTransition() }
            }
            if (!probesLogged) {  // diagnóstico uma única vez (não a cada recriação)
                ctrl.probeAllCamerasExtensions()
                ctrl.probeExtensionZoomCapabilities()
                probesLogged = true
            }
            // Em modo extensão, NÃO abrimos o regular (evita corrida com applyExtMode,
            // que abriria a extensão por cima). Quem chamou cuida do preview de extensão.
            if (extMode == ExtMode.OFF) ctrl.openCamera(currentCam)
        }
    }

    private fun setupUI() {
        binding.btnCamWide.setOnClickListener      { switchCamera(CameraController.CAM_WIDE) }
        binding.btnCamUltrawide.setOnClickListener { switchCamera(CameraController.CAM_ULTRAWIDE) }
        binding.btnCamTele.setOnClickListener      { switchCamera(CameraController.CAM_TELE) }
        updateCamButtons()

        // NIGHT e BOKEH: botões dedicados e EXCLUSIVOS (só uma extensão ao vivo por vez).
        // Tocar no ativo desliga (volta ao preview regular). Ambos rodam o DCG; NIGHT é
        // o recomendado p/ testar DCG (mais rápido, sem blur). BOKEH adiciona retrato.
        binding.btnNight.setOnClickListener {
            extMode = if (extMode == ExtMode.NIGHT) ExtMode.OFF else ExtMode.NIGHT
            updateToggleButtons()
            Toast.makeText(this,
                if (extMode == ExtMode.NIGHT) "NIGHT ao vivo (DCG, saída ${outLabel()})"
                else "Preview regular (manual/RAW/HDR)",
                Toast.LENGTH_SHORT).show()
            applyExtMode()
        }
        binding.btnBokeh.setOnClickListener {
            extMode = if (extMode == ExtMode.BOKEH) ExtMode.OFF else ExtMode.BOKEH
            updateToggleButtons()
            Toast.makeText(this,
                if (extMode == ExtMode.BOKEH) "BOKEH ao vivo (DCG retrato, saída ${outLabel()})"
                else "Preview regular (manual/RAW/HDR)",
                Toast.LENGTH_SHORT).show()
            applyExtMode()
        }
        // JPEG/YUV: formato de saída independente. YUV = pixels DCG crus (nós encodamos).
        // Se uma extensão estiver ao vivo, recria a sessão com o novo reader.
        binding.btnOutput.setOnClickListener {
            extYuvMode = !extYuvMode
            updateToggleButtons()
            Toast.makeText(this,
                if (extYuvMode) "Ultra HDR (nosso pipeline sobre o DCG)" else "JPEG (encode da Oplus)",
                Toast.LENGTH_SHORT).show()
            if (extMode != ExtMode.OFF) applyExtMode()
        }
        binding.btnISZ.setOnClickListener {
            iszActive = !iszActive
            binding.layoutISZZoom.visibility = if (iszActive) View.VISIBLE else View.GONE
            updateToggleButtons()
            if (extMode != ExtMode.OFF) onIszChanged() else applySettings(true)
        }
        binding.btnUHDR.setOnClickListener {
            // HDR = fusão multi-exposição própria (Motor 2): 3 EV → fundidos → Ultra HDR.
            // Só no modo regular (OFF); a extensão NIGHT/BOKEH não permite bracketing.
            hdrBurstActive = !hdrBurstActive
            updateToggleButtons()
            Toast.makeText(this,
                if (hdrBurstActive) "HDR ZSL ON (instantâneo, do buffer; melhor apoiado)"
                else "HDR OFF",
                Toast.LENGTH_SHORT).show()
            // structural=true: recria a sessão pra adicionar/remover o stream ZSL.
            applySettings(true)
        }

        val isoValues = listOf(50, 100, 200, 400, 800, 1600)
        binding.seekISO.max = isoValues.size - 1
        binding.seekISO.progress = 1
        binding.labelISO.text = getString(R.string.iso_label, isoValues[1])
        binding.seekISO.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                val iso = isoValues[p]
                binding.labelISO.text = getString(R.string.iso_label, iso)
                applySettings()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        binding.labelShutter.text = shutterLabels[shutterIndex]
        binding.btnShutterDown.setOnClickListener {
            if (shutterIndex < shutterOptions.size - 1) {
                shutterIndex++
                binding.labelShutter.text = shutterLabels[shutterIndex]
                applySettings()
            }
        }
        binding.btnShutterUp.setOnClickListener {
            if (shutterIndex > 0) {
                shutterIndex--
                binding.labelShutter.text = shutterLabels[shutterIndex]
                applySettings()
            }
        }

        binding.seekISZZoom.max = 30
        binding.seekISZZoom.progress = 0
        binding.labelISZZoom.text = getString(R.string.isz_zoom_label, 1.0f)
        binding.seekISZZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                val zoom = 1.0f + p * 0.1f
                binding.labelISZZoom.text = getString(R.string.isz_zoom_label, zoom)
                if (extMode != ExtMode.OFF) onIszChanged() else applySettings()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        binding.layoutISZZoom.visibility = View.GONE

        binding.btnCapture.setOnClickListener {
            if (extMode != ExtMode.OFF) {
                // Sessão quente: captura direto, sem abrir/fechar. Preview continua vivo.
                cameraController?.captureExtensionStill { path ->
                    mainHandler.post {
                        val msg = if (path != null) "$extMode salvo: $path" else "$extMode falhou (ver logcat)"
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                if (hdrBurstActive) {
                    // Fusão demora alguns segundos; desabilita o botão e reabilita no
                    // onCaptureSaved (ou no fallback) pra evitar disparos sobrepostos.
                    setCaptureEnabled(false)
                    mainHandler.postDelayed({ setCaptureEnabled(true) }, 8000)
                }
                cameraController?.capture()
            }
        }
        // Long-press em NIGHT+HDR = Opção B (HDR de 2 renderizações via tonemap.curve).
        binding.btnCapture.setOnLongClickListener {
            if (extMode == ExtMode.NIGHT && extYuvMode) {
                Toast.makeText(this, "HDR 2-shot (tonemap.curve) — processando...", Toast.LENGTH_SHORT).show()
                setCaptureEnabled(false)
                mainHandler.postDelayed({ setCaptureEnabled(true) }, 10000)
                cameraController?.captureExtensionPairHdr { path ->
                    mainHandler.post {
                        setCaptureEnabled(true)
                        Toast.makeText(this,
                            if (path != null) "HDR2 salvo: $path" else "HDR2 falhou (ver logcat)",
                            Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                Toast.makeText(this, "HDR 2-shot: ative NIGHT + HDR primeiro", Toast.LENGTH_SHORT).show()
            }
            true
        }
        binding.btnOverlay.setOnClickListener {
            overlayActive = !overlayActive
            binding.overlayContainer.visibility = if (overlayActive) View.VISIBLE else View.GONE
            binding.btnOverlay.alpha = if (overlayActive) 1f else 0.5f
        }
        updateToggleButtons()
    }

    private fun switchCamera(camId: String) {
        // Em modo extensão (DCG ao vivo) a troca de lente é via ZOOM-RATIO na cam
        // lógica "0" — sem sair do DCG. Se a extensão não expõe zoom, avisa.
        if (extMode != ExtMode.OFF) {
            val ctrl = cameraController
            if (ctrl != null && ctrl.setExtensionZoom(ctrl.lensZoomRatio(camId))) {
                currentCam = camId
                updateCamButtons()
                Toast.makeText(this,
                    "Lente ${camLabel(camId)} @ ${"%.1f".format(ctrl.lensZoomRatio(camId))}x (DCG ativo)",
                    Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this,
                    "$extMode não permite trocar de lente (extensão sem zoom-ratio)",
                    Toast.LENGTH_SHORT).show()
            }
            return
        }
        currentCam = camId
        updateCamButtons()
        val tv = binding.textureView
        if (tv.isAvailable) openCamera(Surface(tv.surfaceTexture))
    }

    private fun setCaptureEnabled(enabled: Boolean) {
        binding.btnCapture.isEnabled = enabled
        binding.btnCapture.alpha = if (enabled) 1f else 0.4f
    }

    private fun camLabel(camId: String): String = when (camId) {
        CameraController.CAM_ULTRAWIDE -> "UW"
        CameraController.CAM_TELE      -> "Tele"
        else                           -> "Wide"
    }

    private fun extensionForMode(): Int = if (extMode == ExtMode.BOKEH)
        CameraExtensionCharacteristics.EXTENSION_BOKEH
    else
        CameraExtensionCharacteristics.EXTENSION_NIGHT

    private fun currentOutput(): CameraController.NightOutput =
        if (extYuvMode) CameraController.NightOutput.YUV else CameraController.NightOutput.JPEG

    /**
     * Aplica o modo de extensão atual no preview: NIGHT/BOKEH abrem a sessão quente
     * AO VIVO (dimensionando o TextureView pro tamanho da extensão antes); OFF volta
     * ao preview regular. Reentrante — chamar de novo só recria a sessão.
     */
    /** Congela o último quadro do preview num overlay, pra mascarar a troca de sessão. */
    private fun freezePreview() {
        val tv = binding.textureView
        if (!tv.isAvailable) return
        val bmp = try { tv.bitmap } catch (e: Exception) { null } ?: return
        binding.transitionOverlay.setImageBitmap(bmp)
        binding.transitionOverlay.alpha = 1f
        binding.transitionOverlay.visibility = View.VISIBLE
        // Fallback: se o "preview pronto" não vier (erro/sessão), some depois de 1.5s.
        mainHandler.removeCallbacks(transitionFallback)
        mainHandler.postDelayed(transitionFallback, 1500)
    }

    private val transitionFallback = Runnable { fadeOutTransition() }

    /** Some o overlay de transição suavemente quando o feed novo está pronto. */
    private fun fadeOutTransition() {
        mainHandler.removeCallbacks(transitionFallback)
        val ov = binding.transitionOverlay
        if (ov.visibility != View.VISIBLE) return
        ov.animate().alpha(0f).setDuration(220)
            .withEndAction { ov.visibility = View.GONE; ov.setImageDrawable(null) }
            .start()
    }

    private fun applyExtMode() {
        val ctrl = cameraController ?: return
        val tv = binding.textureView
        freezePreview()   // mascara a transição (congela o quadro atual)
        if (extMode == ExtMode.OFF) {
            pendingExtPreviewSize = null
            ctrl.closeExtensionPreview()
            ctrl.openCamera(currentCam)   // volta ao regular no MESMO controller
            return
        }
        val ext = extensionForMode()
        val size = ctrl.extensionPreviewSize(ext)
        if (size == null) {
            Toast.makeText(this, "Extensão não suportada nesta câmera", Toast.LENGTH_SHORT).show()
            extMode = ExtMode.OFF
            updateToggleButtons()
            return
        }
        pendingExtPreviewSize = size
        tv.setAspectRatio(size.height, size.width)
        // Espera o layout do setAspectRatio ASSENTAR antes de fixar o buffer e abrir.
        // Se fizermos imediatamente, o relayout do TextureView reseta o buffer pro
        // tamanho retrato da view e a extensão rejeita o surface.
        // Passa o zoom da lente ATUAL p/ a extensão abrir já na lente certa (não sair da tele).
        tv.post {
            tv.surfaceTexture?.setDefaultBufferSize(size.width, size.height)
            ctrl.openExtensionPreview(ext, currentOutput(), ctrl.lensZoomRatio(currentCam))
            // Extensão sem zoom (BOKEH) é sempre wide → reflete isso nos botões de lente.
            if (!ctrl.extensionZoomSupported) {
                currentCam = CameraController.CAM_WIDE
                updateCamButtons()
            }
        }
    }

    private fun applySettings(isStructuralChange: Boolean = false) {
        cameraController?.apply {
            iso         = getSelectedISO()
            shutterNs   = shutterOptions[shutterIndex]
            iszEnabled  = iszActive
            hdrBurstEnabled = hdrBurstActive
            zslEnabled  = hdrBurstActive   // ZSL acompanha o HDR
            iszZoom     = getISZZoom()
            refreshPreview(isStructuralChange)
        }
    }

    /**
     * ISZ no modo extensão: vira zoom contínuo via CONTROL_ZOOM_RATIO (a extensão não
     * aceita SCALER_CROP_REGION). ISZ ligado → usa o slider; desligado → volta ao zoom
     * da lente atual. Em extensão sem zoom (BOKEH) avisa que só rola no NIGHT.
     */
    private fun onIszChanged() {
        val ctrl = cameraController ?: return
        val z = if (iszActive) getISZZoom() else ctrl.lensZoomRatio(currentCam)
        if (!ctrl.setExtensionZoom(z) && iszActive) {
            Toast.makeText(this, "$extMode não tem zoom — ISZ só funciona no NIGHT", Toast.LENGTH_SHORT).show()
        }
    }

    private fun getSelectedISO(): Int {
        val isoValues = listOf(50, 100, 200, 400, 800, 1600)
        return isoValues[binding.seekISO.progress.coerceIn(0, isoValues.size - 1)]
    }

    private fun getISZZoom(): Float = 1.0f + binding.seekISZZoom.progress * 0.1f

    // extYuvMode = caminho próprio (YUV DCG → Motor 2 → Ultra HDR). Rótulo "HDR" pro
    // usuário; "JPEG" = encode da Oplus.
    private fun outLabel(): String = if (extYuvMode) "HDR" else "JPEG"

    private fun updateToggleButtons() {
        binding.btnNight.alpha  = if (extMode == ExtMode.NIGHT) 1.0f else 0.4f
        binding.btnBokeh.alpha  = if (extMode == ExtMode.BOKEH) 1.0f else 0.4f
        binding.btnOutput.text  = outLabel()
        binding.btnOutput.alpha = if (extYuvMode) 1.0f else 0.4f
        binding.btnISZ.alpha  = if (iszActive)  1.0f else 0.4f
        binding.btnUHDR.alpha = if (hdrBurstActive) 1.0f else 0.4f
    }

    private fun updateCamButtons() {
        binding.btnCamWide.alpha      = if (currentCam == CameraController.CAM_WIDE)      1.0f else 0.4f
        binding.btnCamUltrawide.alpha = if (currentCam == CameraController.CAM_ULTRAWIDE) 1.0f else 0.4f
        binding.btnCamTele.alpha      = if (currentCam == CameraController.CAM_TELE)      1.0f else 0.4f
    }

    override fun onPause() {
        super.onPause()
        cameraController?.closeExtensionPreview()
        cameraController?.closeCamera()
    }

    override fun onResume() {
        super.onResume()
        if (binding.textureView.isAvailable &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera(Surface(binding.textureView.surfaceTexture))
            // Restaura o preview de extensão se estava ativo (openCamera abriu o regular).
            if (extMode != ExtMode.OFF) applyExtMode()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraController?.release()
        cameraController = null
    }
}
