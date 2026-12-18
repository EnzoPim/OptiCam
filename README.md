# OpticamX9Pro

App de câmera manual para o **Oppo Find X9 Pro** com suporte a ISZ, DCG e UHDR via Camera2 API + vendor tags Oplus/MTK.

## Requisitos
- Android Studio Hedgehog (2023.1) ou mais recente
- JDK 17
- Dispositivo: Oppo Find X9 Pro (OP5E8EL1)
- Android 14+ (API 34)

## Como compilar e instalar
```bash
# Com o dispositivo conectado via USB (depuração USB ativa):
cd OpticamX9Pro
./gradlew installDebug
```
Ou abra no Android Studio → Run.

## Arquitetura

```
MainActivity.kt       — UI, permissões, lifecycle
CameraController.kt   — Sessão Camera2, capture requests
VendorTagHelper.kt    — Injeção de vendor tags via reflection
MetadataOverlay.kt    — Leitura de CaptureResult para debug
DngSaver.kt           — Salva RAW/DNG e JPEG via MediaStore
```

## Câmeras mapeadas (device_info + Camera2Probe)
| Camera ID | Sensor    | Focal  | Abertura | Array         |
|-----------|-----------|--------|----------|---------------|
| 0         | Lógica    | 6.75mm | f/1.58   | 4096×3072     |
| 2         | LYT-828   | 6.75mm | f/1.5    | 4096×3072 bin |
| 3         | S5KJN5 UW | 2.31mm | f/2.0    | 4096×3072 bin |
| 4         | HP5 tele  | 16.53mm| f/2.1    | 4096×3072 bin |

## Vendor tags implementadas (descobertas via logcat + dumpsys)

| Tag                                          | ID         | Uso                        |
|----------------------------------------------|------------|----------------------------|
| com.mediatek.seamlessfeature.sensorScenario  | 0x801e0002 | Ativa full-res por câmera  |
| com.oplus.camera.mode                        | 0x9004014f | Define pipeline do HAL     |
| com.oplus.sensor.mode.list                   | 0x90040116 | Modo do sensor por câmera  |
| com.oplus.full.bining.qbc.session.enable     | -1878785596| Habilita pipeline QBC      |

### sensorScenario values (modo mestre/professional_mode):
- Camera 2 (LYT-828): **22** → full-res DOL-HDR (DCG)
- Camera 3 (S5KJN5):  **1**  → modo normal
- Camera 4 (HP5):     **12** → full-res DOL

## Confirmação de ISZ ativo
Ative o overlay de debug (botão ⊞). Quando ISZ está ativo:
- `ISZ ✓` aparece no header
- `sensorMode: 3 (full-res/DCG)` no overlay
- Zoom efetivo > 1.0x com crop < 4096 pixels

## Confirmação de DCG ativo
- `sensorMode: 3` no overlay (sensorMode 1 = sem DCG)
- ISO entre 50–400 com professional_mode ativo
- DolState: 3 (visível via `adb logcat | grep DolState`)

## Notas importantes

### Vendor tags via reflection
O HAL Oplus/MTK não expõe `professional_mode` via session parameters padrão
(parseSessionParameters retorna null). A injeção é feita diretamente no
`CameraMetadataNative` interno via reflection. Se o Android atualizar e
bloquear esse acesso, as vendor tags deixarão de funcionar — os controles
padrão (ISO, shutter, crop) continuarão funcionando normalmente.

### ID_ULTRA_HIGH_RES
O ID numérico de `com.oplus.ultra.high.resolution.enable` não foi confirmado
via dumpsys. O `VendorTagHelper.applyUltraHighRes()` usa `high_pixel_mode`
como substituto confirmado. Para o ID exato:
```bash
adb shell dumpsys media.camera | grep -A2 "ultra.high.resolution"
```

### ISZ e sensorMode 3
O SCALER_CROP_REGION é aplicado sobre a base binada (4096×3072).
O sensorMode 3 (full-res) é decidido internamente pelo HAL com base
nas vendor tags de professional_mode. O ISZ opera em full-res quando
professional_mode está ativo simultaneamente.

## Próximos passos sugeridos
1. Confirmar ID de `ultra.high.resolution.enable` via dumpsys com sessão ativa
2. Implementar histograma ao vivo usando os dados do CaptureResult
3. Adicionar suporte a AF manual (LENS_FOCUS_DISTANCE)
4. Testar sensorScenario com Camera ID 0 (lógica) para zoom > 2x
5. Implementar salvar apenas DNG (sem JPEG simultâneo) para menor overhead

## Contribuidores
- [@NLx64](https://github.com/NLx64)
- [@EnzoPim](https://github.com/EnzoPim)
