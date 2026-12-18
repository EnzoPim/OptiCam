# Arquitetura

## Visão geral

```
┌─────────────────────────────────────────────────────────────┐
│ MainActivity (UI + ciclo de vida + orquestração de modo)     │
│  - botões: lentes (W/UW/T), NIGHT, BOKEH, JPEG/YUV, ISZ, HDR │
│  - decide OFF (regular) vs NIGHT/BOKEH (extensão)            │
│  - overlay de transição (congela-quadro)                     │
└───────────────┬─────────────────────────────────────────────┘
                │ cria/configura/comanda
                ▼
┌─────────────────────────────────────────────────────────────┐
│ CameraController (ÚNICO dono da câmera)                       │
│                                                               │
│  PIPELINE REGULAR              PIPELINE EXTENSÃO (DCG)         │
│  CameraCaptureSession          CameraExtensionSession         │
│  ├ openCamera(cam 2/3/4)       ├ openExtensionPreview(cam 0)  │
│  ├ preview (AE auto)           ├ preview AO VIVO (sessão quente)│
│  ├ capture()/captureHdrBurst() ├ captureExtensionStill()      │
│  │   → RAW+JPEG (manual)       │   → JPEG ou YUV (DCG)         │
│  └ ISZ via SCALER_CROP_REGION  └ ISZ/lente via CONTROL_ZOOM_RATIO│
└───────┬───────────────────────────────┬─────────────────────┘
        │                               │
        ▼                               ▼
   DngSaver (MediaStore)          YuvProcessor (YUV→NV21→JPEG)
   DNG / JPEG / JPEG-bytes        + hook postProcess() [Motor 2]
                                       │
                                       ▼
                                  DngSaver.saveJpegBytes()
```

## Os dois pipelines (decisão central)

São **mutuamente exclusivos** — só um abre a câmera por vez. Por quê: ambos disputam
os mesmos sensores físicos; `CameraExtensionSession` e `CameraCaptureSession` não
coexistem no mesmo device.

### Regular (`CameraCaptureSession`) — modo OFF / "Pro"
- Roda numa câmera **física** (`"2"`/`"3"`/`"4"`) — troca de lente = reabrir a câmera.
- Preview com **AE automático**; a exposição **manual** (ISO/shutter dos sliders) é
  aplicada só na **captura still** (`captureSingleShot`), com `RAW_SENSOR + JPEG`.
- Recursos exclusivos deste modo: **RAW/DNG**, **HDR-burst** (3 EV), **ISZ** via
  `SCALER_CROP_REGION` (crop in-sensor).
- **Não tem DCG** (gate do HAL — ver CAMERA_PIPELINE.md).

### Extensão (`CameraExtensionSession`) — modo NIGHT / BOKEH
- Roda na câmera **lógica `"0"`** (agrupa 2/3/4); a HAL escolhe a física pelo zoom.
- **Sessão quente**: o preview fica vivo e a captura é só `session.capture()` — sem
  setup por foto (shutter ~40ms vs ~900ms do modelo antigo abre/captura/fecha).
- Passa pelo pipeline **privilegiado DCG/DOL** da Oppo (`InitSensorDolState:4`).
- Saída **JPEG** (HAL encoda) ou **YUV_420_888** (pixels DCG crus → `YuvProcessor`).
- Troca de lente = `CONTROL_ZOOM_RATIO` (só NIGHT expõe; BOKEH é wide-only).
- **Não tem** manual/RAW/HDR-burst (extensões não expõem essas chaves).

## Modelo de threads

| Thread | Quem | Pra quê |
|--------|------|---------|
| **Main** | Android UI | UI, toggles, `setDefaultBufferSize`, animações do overlay |
| **CameraThread** (`HandlerThread` → `cameraHandler`) | CameraController | callbacks de `ImageReader` e da `CameraCaptureSession` regular |
| **cameraExecutor** (`newSingleThreadExecutor`) | CameraController | callbacks da `CameraExtensionSession` e config de sessão |

Regras:
- Salvar imagem (MediaStore I/O) acontece no `cameraHandler` (background) — nunca na main.
- Callbacks que precisam tocar a UI fazem `mainHandler.post { … }` (ex.: `onPreviewReady`,
  `onCaptureSaved`).
- Flags compartilhadas entre main e os callbacks são `@Volatile`
  (`extCaptureInFlight`, `pendingStillCallback`, `previewReadyPending`).

## Ciclo de vida (quem libera o quê)

`CameraController` é recriado a cada `MainActivity.openCamera()` (setup inicial, troca de
lente em OFF, `onResume`). **Cada instância cria sua própria `HandlerThread` + `Executor`**,
então a instância antiga PRECISA ser liberada — senão vazam threads.

- `MainActivity.openCamera()` chama `cameraController?.release()` **antes** de criar a nova.
- `onPause` → `closeExtensionPreview()` + `closeCamera()` (solta a câmera, mantém threads).
- `onResume` → `openCamera()` (libera a antiga, cria nova) e, se em modo extensão,
  `applyExtMode()` restaura o preview de extensão.
- `onDestroy` → `release()` + `cameraController = null`.

`release()` = `closeExtensionPreview()` + `closeCamera()` + `cameraThread.quitSafely()` +
`cameraExecutor.shutdown()`. **A instância não é reutilizável após release().**

## Troca de modo e transição suave

Trocar de modo destrói a sessão e reconstrói (cam física ↔ cam lógica + extensão), o que
causaria um "pulo" visual feio (preview congela, muda de aspect, salta). Solução:

1. `freezePreview()` — tira um `Bitmap` do `TextureView` e mostra num `ImageView`
   (`transitionOverlay`) por cima, mascarando a troca.
2. A troca acontece por baixo do overlay.
3. `onPreviewReady` (disparado no **1º frame** do feed novo — regular ou extensão) →
   `fadeOutTransition()` faz fade de 220ms e esconde o overlay. Fallback de 1.5s caso
   o "ready" nunca venha.

## Dimensionamento do preview (gotcha importante)

A extensão exige que o surface de preview tenha um tamanho **exato** da lista suportada
(ex.: NIGHT 1920×1080). Mas o `TextureView` base **reseta** o buffer pro tamanho
(retrato) da view a cada relayout. Por isso:
- `applyExtMode()` faz `setAspectRatio` e então abre a extensão dentro de `tv.post{}`
  (espera o layout assentar) fixando `setDefaultBufferSize` logo antes.
- `onSurfaceTextureSizeChanged` re-aplica `pendingExtPreviewSize` (defesa contra
  relayouts posteriores).
Sem isso: `createExtensionSession falhou: Repeating request surface size … not supported`.
