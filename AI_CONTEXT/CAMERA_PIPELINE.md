# Camera Pipeline — APIs, DCG e o que funciona

Conhecimento de domínio caro de obter. **Antes de tentar "destravar o DCG" por outro
caminho, leia isto** — as alternativas abaixo já foram testadas e fechadas.

## APIs Android usadas (e por quê)

| API | Onde | Por quê |
|-----|------|---------|
| `Camera2` (`CameraDevice`, `CameraCaptureSession`) | pipeline regular | controle manual, RAW/DNG, único caminho com `RAW_SENSOR` |
| `CameraExtensionSession` (API 31+) | pipeline DCG | **única** forma 3rd-party de acessar o pipeline DCG/DOL privilegiado da Oppo |
| `CameraExtensionCharacteristics` | probes | descobrir extensões suportadas, tamanhos, e `getAvailableCaptureRequestKeys` (zoom/AF) |
| `CONTROL_ZOOM_RATIO` | NIGHT | troca de lente óptica dentro da extensão (a HAL escolhe a física pelo zoom) |
| `SCALER_CROP_REGION` | regular (ISZ) | crop in-sensor no modo Pro |
| `DngCreator` | DngSaver | escreve DNG a partir do `RAW_SENSOR` + `TotalCaptureResult` |
| `YuvImage` / NV21 | YuvProcessor | encodar o YUV_420_888 da extensão em JPEG (controlamos qualidade + pós) |
| `MediaStore` | DngSaver | salvar em `DCIM/OpticamX9Pro/` (Scoped Storage, Android 10+) |
| `HiddenApiBypass` | OpticamApp | liberar reflection no campo `CameraMetadataNative` (overlay de debug lê vendor tags) |

## O DCG e o gate do HAL (resumo do que foi provado)

**DCG/DOL** = leitura multi-frame staggered do sensor (Dual Conversion Gain / Digital
OverLap HDR). Sinal de prova nos logs do HAL: `setInitSensorDolState() InitSensorDolState:4`.

O HAL da Oppo (`CustomMetadata.cpp`, tag `KEYFILE`) classifica o chamador:
`m_is3rdCam`, `m_isSystemCam`, `m_bIsSdkCam`, `m_isExtensionCam`, `mIsOplusCamera`, …
O DCG completo só engata pra chamadores privilegiados. A classificação é por
**assinatura/UID**, não por nome de pacote.

### Caminhos que NÃO funcionam (já testados e fechados — não repetir)
- **Spoof de `applicationId`** pra `com.oplus.camera` etc. → HAL gate é por assinatura, não pacote.
- **Vendor-tag injection** (`com.oplus.*`, `com.mediatek.hdrfeature.hdrMode`, sensorScenario)
  via `CameraMetadataNative.writeValues` ou Key-API → HAL recebe e ignora; `hdrDetectionResult`
  sempre 0; `mIsOplusCamera:0`. (Código removido 2026-05-23; era ~350 linhas.)
- **`OplusCameraManager`** (`setIsCameraUnitSession`, `preOpenCamera`, `parseSessionParameters`)
  via reflection → métodos são process-local, não cruzam o binder pro cameraserver.
- **`am instrument` / Instrumentation context** → não muda o UID.
- **`availableStaggerHdrModes`** → retorna `[]` pra 3rd-party (capability filtrada).
- Conclusão: **só root** flipraria o gate por UID. Detalhes nas memórias
  `dcg-ceiling-and-hdr-burst` e `investigation-probes-removed`.

### Caminho que FUNCIONA
**`CameraExtensionSession` com `EXTENSION_NIGHT`** (ou `EXTENSION_BOKEH`). É a API oficial
AOSP pela qual a Oppo expõe o pipeline noturno/retrato — que internamente roda DCG/DOL.
Provado: `m_isExtensionCam:1`, `m_bIsSdkCam:1`, `m_cameraModeName:night_mode`,
`InitSensorDolState:4`.

## NIGHT vs BOKEH (medido no PLG110)

| | NIGHT | BOKEH |
|--|-------|-------|
| DCG/DOL | ✅ `DolState:4` | ✅ `DolState:2-4` |
| Saída YUV_420_888 full-res (4096×3072) | ✅ | ✅ |
| `CONTROL_ZOOM_RATIO` (troca de lente) | ✅ | ❌ (wide-only) |
| AF (`afTrigger/afRegions/afMode`) | ✅ exposto | ❌ |
| Latência (sessão quente, toque→save) | **0.9–1.1s** | 2.4–3.1s |
| Confiabilidade | 0 falhas observadas | ~2/7 `still FALHOU` |

**Recomendação:** NIGHT é o caminho DCG geral (rápido, 3 lentes, ISZ, AF). BOKEH fica
como retrato (wide-only, mais lento). O retrato do app **nativo** troca de lente porque
usa o pipeline privado system-signed — inacessível por API pública.

## JPEG vs YUV (saída da extensão) — confirmação

Os dois saem da **mesma** captura DCG da extensão. A diferença é só o formato de saída:
- **JPEG**: a Oppo processa o multi-frame DCG **e encoda o JPEG** ela mesma. Recebemos
  pronto.
- **YUV_420_888**: a Oppo processa o multi-frame DCG e entrega os **pixels** (não
  encodados). **Nós** convertemos NV21→JPEG (`YuvProcessor`).

⚠️ **YUV NÃO é "RAW/Bayer cru".** É o resultado **já processado** pelo pipeline da Oppo
(fusão multi-frame + DCG/DOL + demosaic + tone-map + NR + cor), só que **antes da
compressão JPEG**. RAW de verdade (`RAW_SENSOR`) só existe no pipeline regular — e lá
**não** tem DCG (gate). Então o YUV é o mais perto que chegamos do "resultado DCG na
nossa mão": totalmente processado pela Oppo, sem perda de JPEG, e **nosso pra
pós-processar** (é o input do Motor 2). O NIGHT ainda expõe `tonemap.curve` no
request-side como segundo ponto de controle.

## Mapeamento de zoom → lente (calculado das focais)

`equiv ∝ focal / largura_do_sensor`. `zoom_lente = equiv_lente / equiv_wide`:
- Wide (`"2"`, 6.75mm / 9.994mm) = **1.00×** (referência)
- Ultrawide (`"3"`, 2.31mm / 5.243mm) = **0.65×**
- Tele (`"4"`, 16.53mm / 8.192mm) = **2.99×**

Validado: ao setar zoom 2.99× no NIGHT, o log do HAL muda de `sensorId:2` (wide) pra
`sensorId:4` (tele) com DOL ativo → o zoom **liga o sensor óptico real**, não é crop.
