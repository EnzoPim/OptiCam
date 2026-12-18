# Code Reference

Guia por arquivo e função. Foco no **porquê** e no contrato; o *como* está no código.
Pacote: `com.opticam.x9pro` · fonte em `app/src/main/java/com/opticam/x9pro/`.

---

## OpticamApp.kt — `Application`
`onCreate()` registra `HiddenApiBypass.addHiddenApiExemptions("L")` **antes** de qualquer
Activity. Sem isso, o Android 11+ filtra `declaredFields` e a reflection do
`VendorTagHelper.readResultTag` (overlay de debug) retorna null. É o único uso de
reflection que sobrou.

---

## MainActivity.kt — UI, ciclo de vida, orquestração de modo
Não toca na câmera direto; só comanda o `CameraController`. Estado de UI:
`extMode (OFF/NIGHT/BOKEH)`, `extYuvMode`, `iszActive`, `hdrBurstActive`, `currentCam`,
`pendingExtPreviewSize`, `probesLogged`.

- **`setupCamera()`** — seta o `SurfaceTextureListener` (sempre, p/ re-aplicar o tamanho
  da extensão em `onSurfaceTextureSizeChanged`) e abre a câmera quando o surface existe.
- **`openCamera(surface)`** — `release()` no controller antigo (evita vazar threads) +
  cria um novo, fia os callbacks e, se `extMode == OFF`, abre o preview regular. Roda os
  probes de diagnóstico **uma vez** (`probesLogged`).
- **`applyExtMode()`** — coração da troca de modo. `freezePreview()` (overlay) → OFF volta
  ao regular; NIGHT/BOKEH dimensionam o TextureView e abrem o preview de extensão dentro
  de `tv.post{}` (ver ARCHITECTURE → dimensionamento). Reflete Wide nos botões se a
  extensão não tem zoom (BOKEH).
- **`switchCamera(camId)`** — OFF: reabre a física. Extensão: `setExtensionZoom(lensZoomRatio)`
  (troca de lente via zoom; avisa se a extensão não suporta).
- **`onIszChanged()`** — ISZ no modo extensão = zoom contínuo via `setExtensionZoom`
  (a extensão não aceita `SCALER_CROP_REGION`). No OFF, `applySettings()` (crop normal).
- **`freezePreview()` / `fadeOutTransition()`** — overlay de transição suave.
- Botões: `btnNight`/`btnBokeh` (exclusivos), `btnOutput` (JPEG↔YUV), `btnISZ`, `btnUHDR`
  (HDR burst), `btnCapture` (roteia extensão vs regular), lentes `btnCam*`.
- Lifecycle: `onPause` fecha; `onResume` reabre (+ restaura extensão); `onDestroy`
  `release()`.

---

## CameraController.kt — ÚNICO dono da câmera
Construtor: `(context, previewSurface, onMetadata)`. O `previewSurface` é o do
`TextureView` on-screen, usado pelos DOIS pipelines como alvo de preview.

### Estado público (a UI seta antes de capturar)
`iso`, `shutterNs`, `iszEnabled`, `iszZoom`, `hdrBurstEnabled`, `currentCameraId`.
Callbacks: `onCaptureSaved`, `onPreviewSizeDetermined`, `onPreviewReady`.
Queries: `isExtensionPreviewActive`, `extensionZoomSupported`.

### Pipeline regular
- **`openCamera(camId)`** — fecha o que estiver aberto, abre a física, cria `RAW` + `JPEG`
  `ImageReader`s, emite `onPreviewSizeDetermined`, e em `onOpened` chama `createSession()`.
- **`createSession()`** — `CameraCaptureSession` com preview+RAW+JPEG; `onConfigured` →
  `startPreview()`.
- **`startPreview()`** — `setRepeatingRequest` (TEMPLATE_PREVIEW, AE auto). try/catch
  defensivo (o device pode ter fechado entre config e callback). Dispara `onPreviewReady`
  no 1º frame.
- **`buildPreviewRequest()`** — AE auto + AF contínuo; aplica ISZ (`SCALER_CROP_REGION`)
  se ligado. **Exposição manual NÃO vai no preview** — só na captura.
- **`capture()`** — `captureHdrBurst()` se HDR ligado, senão `captureSingleShot()`.
- **`captureSingleShot(exposureNs, suffix, onComplete)`** — still manual (AE_OFF + ISO +
  shutter) com RAW+JPEG; pareia imagem+result (lock) e salva via `DngSaver.save` (DNG) e
  `DngSaver.saveJpeg`.
- **`captureHdrBurst()`** — 3 shots sequenciais EV −2/0/+2 (shutter ×0.25/×1/×4).
- **`calculateISZCrop(zoom)`** — `Rect` de crop centrado pro ISZ.
- **`refreshPreview(recreate)`** — recria sessão (mudança estrutural) ou só re-aplica o
  preview repeating.

### Pipeline extensão (DCG) — "sessão quente"
- **`extensionPreviewSize(extension)`** — tamanho de preview suportado (a UI dimensiona o
  TextureView com isto ANTES de abrir). Null se a extensão não existe.
- **`openExtensionPreview(extension, output, zoomRatio)`** — fecha tudo, detecta suporte a
  zoom (`getAvailableCaptureRequestKeys` contém `CONTROL_ZOOM_RATIO`), cria o reader still
  **persistente** (JPEG ou YUV), abre a `CameraExtensionSession` na cam `"0"` com o
  preview on-screen + still, e inicia o `setRepeatingRequest` (preview AO VIVO).
- **`captureExtensionStill(onResult)`** — captura na sessão JÁ aberta (rápido). Single-flight
  (`extCaptureInFlight`); o path do arquivo volta via `pendingStillCallback` (disparado no
  callback do reader persistente).
- **`setExtensionZoom(ratio)`** — re-emite o preview repeating com `CONTROL_ZOOM_RATIO`
  (troca de lente/zoom sem sair do DCG). `false` se a extensão não expõe zoom.
- **`lensZoomRatio(camId)`** — zoom-ratio preset da lente (UW 0.65/W 1.0/Tele 2.99),
  calculado por `computeLensZooms()` das focais.
- **`closeExtensionPreview()`** — fecha sessão/device/readers da extensão.
- Saída YUV chama `YuvProcessor.toJpeg` → `DngSaver.saveJpegBytes` (sufixo `_YUV`).

### Diagnóstico (rodam 1× via `probesLogged`)
- **`probeAllCamerasExtensions()`** — lista extensões de todas as câmeras.
- **`probeExtensionZoomCapabilities()`** — range de zoom, `CONTROL_ZOOM_RATIO` por
  extensão, focais das físicas. (Foi como descobrimos NIGHT-tem-zoom / BOKEH-não.)

### Ciclo de vida
- **`closeCamera()`** — fecha sessão/device/readers regulares.
- **`release()`** — `closeExtensionPreview` + `closeCamera` + `cameraThread.quitSafely()`
  + `cameraExecutor.shutdown()`. **OBRIGATÓRIO** ao descartar; instância não reusável.

---

## YuvProcessor.kt — YUV → JPEG (+ hook do Motor 2)
- **`toJpeg(image)`** — `YUV_420_888` → NV21 → (hook `postProcess`) → `YuvImage` JPEG q97.
  Não fecha a `Image` (o caller fecha).
- **`toNv21(image)`** — conversão respeitando `rowStride`/`pixelStride` reais de cada plano
  (no MTK o chroma vem semi-planar). Ordem NV21 = Y depois V,U intercalados.
- **`postProcess(nv21, w, h)`** — **vazio (no-op) em v1**. É o ponto de entrada do **Motor 2**
  (tone-map/fusão/denoise próprios sobre os pixels DCG). Ver ROADMAP.md.

---

## DngSaver.kt — persistência (MediaStore, `DCIM/OpticamX9Pro/`)
- **`save(...)`** — `RAW_SENSOR` → DNG via `DngCreator` + `TotalCaptureResult`. Fecha a Image.
- **`saveJpeg(image, suffix)`** — escreve o buffer JPEG da Image. Fecha a Image.
- **`saveJpegBytes(bytes, suffix)`** — salva bytes JPEG já encodados (vindos do YuvProcessor).
  Não há Image. Nome: `OPTICAM_<timestamp>[_suffix].jpg|dng`.

---

## MetadataOverlay.kt — overlay de debug (`MetadataReader`)
`parse(result)` → `OverlayData` (ISO, shutter, crop, ISZ, sensorMode, hdrDetection via
`VendorTagHelper.readResultTag`). `format(data)` → texto do overlay. Ligado ao `btnOverlay`.

## VendorTagHelper.kt — leitura de vendor tags (só overlay)
`readResultTag(result, tagId)` lê tags por ID via reflection no `CameraMetadataNative`.
A parte de ESCRITA foi removida (ver CAMERA_PIPELINE → caminhos que não funcionam).

## AutoFitTextureView.kt — preview com aspect-fit
`setAspectRatio(w, h)` + `onMeasure` mantêm a proporção do sensor sem esticar. **Não**
mexe em `setDefaultBufferSize` (isso é da MainActivity/CameraController).
