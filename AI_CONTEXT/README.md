# OpticamX9Pro — AI Context Bundle

Documentação de arquitetura, APIs e código pra esta aplicação. Pensada como
**contexto de onboarding** (humano ou IA): ler estes 4 arquivos deve dar entendimento
completo do *o quê*, *como* e *porquê* sem precisar engenharia-reversa do código.

## O que é o app

Câmera Android (Camera2) para o **Oppo Find X9 Pro** (modelo PLG110, Android 16,
MediaTek Dimensity 9500). Objetivo central: dar a um app de **3rd-party** acesso ao
pipeline **DCG / DOL** (Dual Conversion Gain / multi-frame HDR) privilegiado da Oppo —
que normalmente só o app de câmera nativo (system-signed) usa.

**Resultado:** o DCG é alcançável via `CameraExtensionSession` (API oficial AOSP),
modo **NIGHT**. O app oferece dois mundos:

| Modo | Pipeline | O que dá | O que não dá |
|------|----------|----------|--------------|
| **OFF (Pro)** | `CameraCaptureSession` regular | Manual ISO/shutter, RAW/DNG, HDR-burst, ISZ (crop) | DCG |
| **NIGHT / BOKEH** | `CameraExtensionSession` | DCG/DOL, JPEG ou YUV cru, zoom→troca-de-lente | manual/RAW |

## Índice

1. **[ARCHITECTURE.md](ARCHITECTURE.md)** — desenho do sistema: os dois pipelines,
   modelo de threads, ciclo de vida, fluxo de dados, transição suave.
2. **[CAMERA_PIPELINE.md](CAMERA_PIPELINE.md)** — as APIs Camera2 usadas e **por quê**;
   o achado do DCG/gate do HAL; o que funciona e o que não funciona (conhecimento de
   domínio caro de obter — não repetir as investigações já fechadas).
3. **[CODE_REFERENCE.md](CODE_REFERENCE.md)** — guia arquivo-a-arquivo, função-a-função,
   com o porquê de cada uma.
4. **[ROADMAP.md](ROADMAP.md)** — estado atual, "motores" (engines) entregues e o
   próximo (Motor 2: fusão computacional própria sobre o YUV DCG).

## Filosofia de código (Bell Labs)

> Se é simples e funciona muito bem, está ótimo. Não aumente a complexidade a menos que
> seja necessário. Eficiência não precisa estar atrelada a complexidade.

Princípios adotados nesta codebase:

- **Simplicidade primeiro.** Código morto é removido, não comentado "por referência"
  (o conhecimento vai pras memórias/docs). Ex.: ~350 linhas de injeção de vendor-tags
  que provaram não funcionar foram removidas — o achado está em CAMERA_PIPELINE.md.
- **Um caminho claro por responsabilidade.** `CameraController` é o único dono da
  câmera; a UI (`MainActivity`) só orquestra. `DngSaver` só salva. `YuvProcessor` só
  converte/processa pixels.
- **Recursos sempre liberados.** Toda sessão/reader/thread tem um `close`/`release`
  pareado e um dono claro de ciclo de vida (ver ARCHITECTURE.md → Ciclo de vida).
- **Falhar suave, nunca crashar.** Callbacks de câmera têm try/catch defensivo;
  estados inválidos (device fechado, sessão não pronta) retornam cedo com log, não
  exceção.
- **Documentar o porquê, não o quê.** Comentários no código explicam decisões não-óbvias
  (ex.: por que `tv.post{}` antes de abrir a extensão), não reafirmam o código.

## Fatos rápidos do device (PLG110)

- Físicas: `"2"` wide (LYT-828), `"3"` ultrawide (S5KJN5), `"4"` tele (HP5 200MP).
  Lógica `"0"` agrupa 2/3/4.
- Zoom-ratios calculados: **UW 0.65× · W 1.00× · Tele 2.99×**; range `[0.6, 20.0]`.
- Extensões: cam `"0"` → `[BOKEH, NIGHT]`; cam `"1"` (front) → `[NIGHT]`. Sem HDR/AUTO.
- Build: Gradle 8.7 · AGP 8.2 · JBR 21 · Java target 1.8 (travado por bug do jlink,
  ver memory `gradle-ide-build-setup`).
