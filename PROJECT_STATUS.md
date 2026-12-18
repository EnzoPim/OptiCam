# OpticamX9Pro — Estado atual + roadmap (21/05/2026)

## Estrutura encontrada no disco

```
<workspace>\Opx9p\
├── app-debug.apk                     14.5 MB — APK ativo (instalado no telefone)
├── OpticamX9Pro\                     ← MEU SKELETON (Kotlin DSL, sem .kt)  — IGNORAR
│   ├── build.gradle.kts                Pode deletar
│   ├── settings.gradle.kts
│   └── app\src\main\AndroidManifest.xml
│
└── OpticamX9Pro\OpticamX9Pro\        ← PROJETO REAL (Groovy build.gradle)  ★★ IMPORTAR ESTA ★★
    ├── build.gradle                    AGP 8.2.0 + Kotlin 1.9.22
    ├── settings.gradle
    ├── README.md
    └── app\
        ├── build.gradle                compileSdk 34, minSdk 31, targetSdk 34
        └── src\main\
            ├── AndroidManifest.xml     theme AppCompat.NoActionBar, portrait
            ├── java\com\opticam\x9pro\
            │   ├── MainActivity.kt           308 linhas — UI, permissoes, lifecycle
            │   ├── CameraController.kt       339 linhas — Camera2 + sessao + capture
            │   ├── VendorTagHelper.kt        229 linhas — reflection Oplus/MTK
            │   ├── MetadataOverlay.kt         94 linhas — leitor CaptureResult
            │   └── DngSaver.kt               135 linhas — DNG + JPEG via MediaStore
            └── res\
                ├── drawable\               4 drawables (btn_cam_bg, btn_capture_*, btn_toggle_bg)
                ├── layout\activity_main.xml  314 linhas — UI completa
                └── values\{colors,strings}.xml
```

→ **A pasta a importar no Android Studio é: `<workspace>\Opx9p\OpticamX9Pro\OpticamX9Pro\`**

A pasta-pai `OpticamX9Pro\` (com `build.gradle.kts`) e meu skeleton inicial — pode deletar pra evitar confusao.

## Funcionalidades implementadas (codigo fonte atual)

| Funcao | Implementacao | Status |
|---|---|---|
| Selecao de camera fisica | IDs 2 (W), 3 (UW), 4 (T) via UI | ✅ ok |
| ISO manual | SeekBar 50/100/200/400/800/1600 + `SENSOR_SENSITIVITY` | ✅ ok |
| Shutter manual | 10 steps 1/2000–1/4 + `SENSOR_EXPOSURE_TIME` | ✅ ok |
| `AE_MODE_OFF` quando DCG ligado | `CONTROL_MODE_OFF` + `SENSOR_*` direto | ✅ ok |
| Toggle DCG | `applyProfessionalMode` (sensorScenario=[2,22,3,1,4,12]) | ⚠ depende de reflection |
| Toggle ISZ | `SCALER_CROP_REGION` calculado | ✅ ok (mas zoom limitado a 4× via UI) |
| Toggle UHDR | `applyUltraHighRes` (high_pixel_mode) | ⚠ TAG_ULTRA_HIGH_RES (`0x90040200`) NAO confirmado |
| ISZ zoom slider | 1.0× a 4.0× steps de 0.1× | ✅ ok |
| Captura DNG + JPEG | DngCreator + MediaStore → `Pictures/OpticamX9Pro/` | ⚠ tem bug (ver abaixo) |
| Overlay de debug | Le `SENSOR_SENSITIVITY`, `SCALER_CROP_REGION`, vendor tag `0x9004011b` (sensorMode), `0x9004014f` (camera.mode) | ✅ ok |
| Vendor tag reflection | `CameraMetadataNative` field hunt + `set()` method | ⚠ silently falha se nome mudou no Android 16 |

## Bugs / gaps identificados no codigo

1. **Race condition no `DngSaver.lastCaptureResult`** (causa do `[W] DngSaver TotalCaptureResult não disponível, abortando DNG` na 1a captura do log)
   - `lastCaptureResult` setado em `onCaptureCompleted` *depois* do `onImageAvailable` no rawReader ser chamado
   - Solucao: passar `result` pelo handler junto com a Image, ou bloquear ate `onCaptureCompleted` chegar
2. **`compileSdk 34` no source vs `compileSdk 37` no APK** — APK foi compilado com SDK mais novo do que o build.gradle atual. Quando reabrir no AS pode pedir downgrade.
3. **APK contem `AutoFitTextureView`** (uma classe extra para autoaspect) que **NAO existe nos .kt atuais** — provavelmente foi removida do source depois do build
4. **Permissao `READ_MEDIA_IMAGES` no source vs `READ_MEDIA_VISUAL_USER_SELECTED` no APK** — Android 14+ recomenda VISUAL_USER_SELECTED
5. **`SENSOR_FRAME_DURATION` fixado em max(shutterNs, 33ms)** — limita preview a 30fps, ok
6. **`Environment.DIRECTORY_PICTURES/OpticamX9Pro`** salva em `Pictures/`, nao em `DCIM/Camera/` (galeria pode nao mostrar imediato)
7. **`ID_ULTRA_HIGH_RES = 0x90040200` marcado como TODO** — nao confirmado via dumpsys; pode estar errado
8. **HAL Oplus marca `mIsOplusCamera:0`** — pipeline DCG-MF do HAL nao roda para apps fora do whitelist `ro.camera.privileged.3rdpartyApp`; vendor tags injetadas por reflection podem ser ignoradas pelo HAL
9. **Permission `READ_MEDIA_VISUAL_USER_SELECTED`** acidentalmente declarada em vez de `READ_MEDIA_IMAGES` (visto no APK mas nao no manifest atual)
10. **Sem `READ_MEDIA_IMAGES` no APK** — pode quebrar leitura da galeria em Android 13+

## Validacao APK vs source

Strings encontradas no APK (via `strings classes2-4.dex`):
- ✅ Todas as classes presentes: `MainActivity, CameraController, VendorTagHelper, MetadataReader, OverlayData, DngSaver`
- ✅ Metodos VendorTagHelper: `applyPhotoMode, applyProfessionalMode, applyUltraHighRes, getNativeMetadata, setNative, readResultTag`
- ✅ Strings de log esperadas: `"photo_mode vendor tags aplicados"`, `"professional_mode vendor tags aplicados"`, `"high_pixel_mode vendor tags aplicados (UHDR="`, `"getNativeMetadata falhou: "`, `"setNative(tagId=0x"`
- ⚠ APK tem `Lcom/opticam/x9pro/AutoFitTextureView;` mas **nao existe no source atual** — provavelmente removida apos build

## Direcao recomendada (prioridade)

### Curto prazo (essencial)

1. **Importar a pasta certa no Android Studio**:
   - File → Open → `<workspace>\Opx9p\OpticamX9Pro\OpticamX9Pro\`
   - AS vai gerar `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar`
   - Sync Gradle (pode demorar 5–10 min na primeira vez baixando AGP 8.2.0)
   - Se AS sugerir bump de SDK/Kotlin, aceitar (de preferencia compileSdk 35+)

2. **Corrigir o bug do DngSaver race condition** — mais simples: usar `CompletableDeferred<TotalCaptureResult>` ou passar `result` direto pelo `setOnImageAvailableListener` callback ao acquirir.

3. **Adicionar log "VENDOR_TAGS injected" / "VENDOR_TAGS failed: <erro>"** no caminho feliz/triste do `getNativeMetadata` — sem isso nao da pra saber se reflection funcionou.

4. **Trocar `READ_MEDIA_IMAGES` por `READ_MEDIA_VISUAL_USER_SELECTED` no Manifest** (Android 14+ correto).

### Medio prazo (validacao)

5. **Confirmar `ID_ULTRA_HIGH_RES`** via novo `dumpsys media.camera` com sessao high_pixel ativa.

6. **Investigar `mIsOplusCamera:0` bloqueio** — testar:
   - Setar `Build.MODEL` reflectivo para `PEUM00` (modelo Oppo conhecido)
   - Whitelist do package via xposed/lspatch
   - Ou aceitar e focar no que funciona (DCG eletrico do sensor + ISZ via SCALER_CROP_REGION)

### Longo prazo (capacidade)

7. **Salvar em `DCIM/Camera/`** ou `DCIM/OpticamX9Pro/` em vez de `Pictures/` — galeria reconhece automaticamente
8. **Adicionar AutoFitTextureView de volta** — sem ela, preview pode esticar incorretamente em alguns aspect ratios
9. **Logs estruturados com tag fixa** (ex.: `DCG_APP`) para fácil filter no `adb logcat`
10. **Suporte a sensorMode 3 (full-res)** via injection direta de `forceSensorMode` (vendor tag `com.mediatek.seamlessfeature.forceSensorMode`)
11. **Histograma ao vivo** (do preview) — visto que a UI ja tem overlay de debug
12. **AF manual via `LENS_FOCUS_DISTANCE`** — UI ainda nao expoe
