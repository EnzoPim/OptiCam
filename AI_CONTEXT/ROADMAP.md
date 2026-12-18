# Roadmap & Estado

## Entregue

### Base (modo Pro / OFF)
Preview Camera2 regular, 3 lentes (W/UW/Tele), exposição manual (ISO/shutter) na captura,
RAW+DNG, HDR-burst (3 EV), ISZ (crop in-sensor via `SCALER_CROP_REGION`), overlay de debug.

### Motor 1 — DCG via CameraExtensionSession ✅
- Acesso ao pipeline **DCG/DOL privilegiado** da Oppo de um app 3rd-party, via
  `EXTENSION_NIGHT` (e `EXTENSION_BOKEH`). Provado: `InitSensorDolState:4`.
- **Sessão quente** (preview de extensão ao vivo) → shutter ~40ms, latência ~0.9–1.1s.
- Saída **JPEG** (HAL encoda) ou **YUV_420_888** (pixels DCG crus, encodados por nós).
- **Troca de lente dentro do DCG** via `CONTROL_ZOOM_RATIO` (NIGHT) — liga o sensor
  óptico real (validado: `sensorId:2`→`sensorId:4`).
- **ISZ no DCG** = zoom contínuo via zoom-ratio.
- Transição suave entre modos (overlay congela-quadro + fade).

## Motor 2 — pipeline próprio sobre o YUV DCG

**Objetivo:** processar nós mesmos os pixels DCG (YUV do NIGHT) pra um resultado melhor
que o JPEG da Oppo — o diferencial vs. um app de fotos genérico.

### v1 — Ultra HDR ✅ (implementado 2026-05-23, pendente confirmação visual no device)
No caminho YUV (botão **HDR**), `YuvProcessor.toJpeg` agora:
1. YUV_420_888 → NV21 → JPEG SDR (base).
2. `encodeUltraHdr`: decodifica a base, deriva um `Gainmap` (gain ∝ luminância² → realça
   altas luzes), e re-encoda como **JPEG Ultra HDR** (ISO 21496-1) via API nativa de
   `Gainmap` do Android 14+ — **sem NDK/libultrahdr** (Bell Labs: usar a plataforma).
3. `maxBoost = 3.0×` (~1.6 stops), gainmap em 1/2 res. Fallback gracioso pra SDR se < API 34.
Em telas HDR (OLED do X9 Pro) a foto estoura; em SDR cai pra base. Arquivo: sufixo `_HDR`.

**Honestidade:** é gainmap DERIVADO de uma única imagem SDR (realce de exibição), não HDR
multi-exposição capturado. Não recupera detalhe de highlight estourado.

### Achado decisivo (2026-05-23): NIGHT/BOKEH são 8-bit
Probe de formatos: as extensões só expõem `JPEG` e `YUV_420_888` (8-bit) — **sem P010
(10-bit), sem RAW**. Logo **não há "HDR de verdade + DCG"** neste device: o gainmap no
caminho NIGHT é sempre derivado de 1 frame SDR. E como o Ultra HDR nativo do Android já é
a libultrahdr por baixo (mesmo ISO 21496-1), **trocar o encoder não muda a qualidade** —
o ganho real está na FUSÃO (dados de dinâmica). A libultrahdr também NÃO faz fusão (só
encoda gainmap); fica como refinamento futuro do encode, não bottleneck.

### v2 — Fusão HDR multi-exposição ✅ (implementado 2026-05-23, pendente teste)
Caminho **regular (OFF) + botão HDR**. `CameraController.captureHdrFusion`: captura 3
JPEGs (EV −2/0/+2 via shutter) na memória → `HdrFusion.fuse` (exposure fusion estilo
Mertens, peso = bem-exposição × saturação) → `YuvProcessor.encodeUltraHdrFromBitmap` →
salva `_FUSION`. HDR DE VERDADE (recupera sombras+altas luzes). `largeHeap` ligado (3×12MP).

**Limitações v1 (próximos passos, por ordem de impacto):**
- **Alinhamento** — v1 não alinha → ghosting handheld. Próximo: registração global por
  translação (phase-correlation, Kotlin puro). Depois, denso se preciso.
- **Pirâmides Laplacianas** (Mertens completo) — tira flatness/halo do single-scale.
- **libultrahdr** como encoder final (gainmap melhor tunado a partir do par SDR+HDR).
- **`tonemap.curve`** / `postProcess(nv21)` como levers adicionais.

## Princípios ao avançar (Bell Labs)
- Cada novo recurso entra no pipeline existente sem inflar a superfície da API.
- `postProcess` deve permanecer testável isoladamente (entra NV21, sai NV21/bitmap).
- Medir antes de otimizar; não adicionar threads/buffers sem evidência de gargalo.
- Remover, não comentar, código que deixou de ser usado — registrar o achado em
  `AI_CONTEXT/` e/ou nas memórias.

## Débitos técnicos conhecidos
- **Java target 1.8** travado por bug do jlink (`ModuleTarget … android`) com AGP 8.2.
  Subir quando migrar p/ AGP 8.7+/compileSdk 35+ (memory `gradle-ide-build-setup`).
- **BOKEH**: ~2/7 capturas falham (`still FALHOU`) e não troca de lente — limitações da
  extensão pública. Investigar só se BOKEH virar prioridade.
- **Probes de diagnóstico** (`probeAllCamerasExtensions`, `probeExtensionZoomCapabilities`)
  ainda rodam em build de debug; gatear atrás de `BuildConfig.DEBUG` se for pra release.
