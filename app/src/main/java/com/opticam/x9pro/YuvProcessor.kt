package com.opticam.x9pro

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Gainmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream

/**
 * YuvProcessor — Motores 1 e 2.
 *
 * A CameraExtensionSession (NIGHT) emite YUV_420_888: os PIXELS JÁ PROCESSADOS pelo
 * pipeline DCG/DOL privilegiado da Oppo, ANTES da compressão JPEG. É o resultado DCG
 * "na nossa mão" — não é RAW/Bayer, é a imagem processada uncompressed.
 *
 * **Motor 1:** YUV_420_888 → NV21 → JPEG (controlamos o encode).
 * **Motor 2 (Ultra HDR):** sobre essa base, derivamos um `Gainmap` (headroom de brilho
 * nas altas luzes) e gravamos um JPEG **Ultra HDR** (ISO 21496-1). Em telas HDR — como
 * o OLED do Find X9 Pro — a foto "estoura" com brilho extra; em telas SDR / outros
 * aparelhos, cai graciosamente pra base SDR. Feito com a API nativa de `Gainmap`
 * (Android 14+), sem NDK/libultrahdr — mais simples e confiável.
 *
 * NOTA: o gainmap é DERIVADO de uma única imagem SDR (realça highlights), não é HDR
 * multi-exposição capturado. É um realce de exibição, não recuperação de detalhe
 * estourado. Fusão multi-frame verdadeira fica como passo futuro (ver AI_CONTEXT/ROADMAP).
 */
object YuvProcessor {

    private const val TAG = "YuvProcessor"
    private const val JPEG_QUALITY = 97
    // Headroom HDR: 3.0× ≈ 1.6 stops de brilho extra nas altas luzes (pop natural).
    private const val HDR_MAX_BOOST = 3.0f
    // Gainmap em 1/2 da resolução (padrão Ultra HDR; economiza espaço, imperceptível).
    private const val GAINMAP_DOWNSCALE = 2
    // Joelho da curva de ganho: abaixo disso (sombras/mids) ~sem boost; acima, rampa.
    private const val GAIN_KNEE = 0.5f

    /**
     * Pipeline completo: Image(YUV_420_888) → [postProcess] → JPEG.
     * Em Android 14+, devolve **Ultra HDR**; senão, JPEG SDR comum.
     * Não fecha a Image; o caller controla o ciclo de vida.
     */
    fun toJpeg(image: Image): ByteArray? {
        val sdrJpeg = imageToSdrJpeg(image) ?: return null
        // Motor 2: embrulha em Ultra HDR (gainmap). Se falhar, cai pro SDR.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val base = BitmapFactory.decodeByteArray(sdrJpeg, 0, sdrJpeg.size, opts)
            if (base != null) {
                val hdr = encodeUltraHdrFromBitmap(base)
                base.recycle()
                if (hdr != null) return hdr
            }
        }
        return sdrJpeg
    }

    /** Image(YUV_420_888) → JPEG SDR (sem gainmap). Usado pela fusão de renderizações. */
    fun imageToSdrJpeg(image: Image): ByteArray? {
        if (image.format != ImageFormat.YUV_420_888) {
            Log.e(TAG, "formato inesperado: ${image.format} (esperava YUV_420_888)")
            return null
        }
        val nv21 = toNv21(image)
        postProcess(nv21, image.width, image.height)   // hook de pós em domínio de pixel
        return nv21ToJpeg(nv21, image.width, image.height)
    }

    /**
     * Opção B (Motor 2): Ultra HDR a partir de DUAS renderizações reais do mesmo frame
     * (ex.: NIGHT normal + NIGHT com tonemap.curve que comprime highlights). O gainmap
     * por-canal = log-razão(hdr/base) — MEDIDO dos dados, não sintetizado. `base` é a
     * renderização SDR (highlights comprimidos); `hdr` é a intenção brilhante.
     * Retorna null se as duas renderizações forem ~idênticas (a extensão IGNOROU o
     * tonemap.curve) → caller cai pro gainmap de 1 frame (Opção A).
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun encodeUltraHdrFromPair(base: Bitmap, hdr: Bitmap): ByteArray? {
        if (base.width != hdr.width || base.height != hdr.height) return null
        val gw = (base.width / GAINMAP_DOWNSCALE).coerceAtLeast(1)
        val gh = (base.height / GAINMAP_DOWNSCALE).coerceAtLeast(1)
        val sB = Bitmap.createScaledBitmap(base, gw, gh, true)
        val sH = Bitmap.createScaledBitmap(hdr, gw, gh, true)
        val pB = IntArray(gw * gh); sB.getPixels(pB, 0, gw, 0, 0, gw, gh)
        val pH = IntArray(gw * gh); sH.getPixels(pH, 0, gw, 0, 0, gw, gh)
        if (sB !== base) sB.recycle()
        if (sH !== hdr) sH.recycle()

        val logMax = kotlin.math.ln(HDR_MAX_BOOST.toDouble()) / kotlin.math.ln(2.0)
        var diffAcc = 0.0
        for (i in pB.indices) {
            val cb = pB[i]; val ch = pH[i]
            val rb = (cb ushr 16) and 0xFF; val gb = (cb ushr 8) and 0xFF; val bb = cb and 0xFF
            val rh = (ch ushr 16) and 0xFF; val gh2 = (ch ushr 8) and 0xFF; val bh = ch and 0xFF
            diffAcc += kotlin.math.abs(rh - rb) + kotlin.math.abs(gh2 - gb) + kotlin.math.abs(bh - bb)
            pB[i] = (0xFF shl 24) or
                    (channelGain(rh, rb, logMax) shl 16) or
                    (channelGain(gh2, gb, logMax) shl 8) or
                    channelGain(bh, bb, logMax)
        }
        val meanDiff = diffAcc / (pB.size * 3.0)
        val honored = meanDiff >= 2.0   // diferença média por canal (0..255)
        Log.i(TAG, "pair HDR: meanDiff=${"%.2f".format(meanDiff)} → tonemap.curve ${if (honored) "RESPEITADO" else "IGNORADO"}")
        if (!honored) return null

        val gainBmp = Bitmap.createBitmap(pB, gw, gh, Bitmap.Config.ARGB_8888)
        base.gainmap = makeGainmap(gainBmp)
        val out = ByteArrayOutputStream(base.width * base.height / 2)
        if (!base.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return null
        Log.i(TAG, "Ultra HDR (par tonemap) encodado (${out.size()} bytes)")
        return out.toByteArray()
    }

    /** Ganho por canal = log2(hdr/base) normalizado por log2(maxBoost), 0..255. */
    private fun channelGain(h: Int, b: Int, logMax: Double): Int {
        val ratio = (h + 1f) / (b + 1f)
        if (ratio <= 1f) return 0
        val g = (kotlin.math.ln(ratio.toDouble()) / kotlin.math.ln(2.0)) / logMax
        return (g.coerceIn(0.0, 1.0) * 255.0).toInt()
    }

    /**
     * Encoda um Bitmap SDR como JPEG **Ultra HDR**: deriva o gainmap das altas luzes e
     * grava ISO 21496-1 (Gainmap nativo, Android 14+). Reusado pelo caminho YUV (NIGHT)
     * e pela fusão HDR ([HdrFusion]). Retorna null se < API 34 ou em falha → caller usa SDR.
     * NÃO recicla o bitmap recebido.
     */
    fun encodeUltraHdrFromBitmap(base: Bitmap): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return bitmapToJpeg(base)
        }
        return try {
            base.gainmap = deriveGainmap(base)
            val out = ByteArrayOutputStream(base.width * base.height / 2)
            val ok = base.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (!ok) return null
            Log.i(TAG, "Ultra HDR encodado (${out.size()} bytes, maxBoost=${HDR_MAX_BOOST}x)")
            out.toByteArray()
        } catch (e: Throwable) {
            Log.w(TAG, "Ultra HDR falhou, usando SDR: ${e.message}")
            bitmapToJpeg(base)
        }
    }

    private fun bitmapToJpeg(b: Bitmap): ByteArray? {
        val out = ByteArrayOutputStream(b.width * b.height / 2)
        return if (b.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) out.toByteArray() else null
    }

    /** NV21 → JPEG SDR via YuvImage (encode nativo). */
    private fun nv21ToJpeg(nv21: ByteArray, width: Int, height: Int): ByteArray? {
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream(width * height)
        if (!yuvImage.compressToJpeg(Rect(0, 0, width, height), JPEG_QUALITY, out)) {
            Log.e(TAG, "compressToJpeg falhou")
            return null
        }
        Log.i(TAG, "YUV ${width}x${height} → JPEG SDR (${out.size()} bytes, q=$JPEG_QUALITY)")
        return out.toByteArray()
    }

    /**
     * Deriva um gainmap de 3 CANAIS (ganho por R/G/B) das altas luzes do próprio frame.
     * Curva = smoothstep com joelho em [GAIN_KNEE]: sombras/meios-tons ganham ~0 boost,
     * as altas luzes rampam suave até o máximo. 3 canais (vs monocromático) dão highlights
     * coloridos mais ricos sem desviar branco neutro (canais iguais → ganho igual).
     * Quarter/half-res (padrão de gainmap).
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun deriveGainmap(base: Bitmap): Gainmap {
        val gw = (base.width / GAINMAP_DOWNSCALE).coerceAtLeast(1)
        val gh = (base.height / GAINMAP_DOWNSCALE).coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(base, gw, gh, true)
        val px = IntArray(gw * gh)
        scaled.getPixels(px, 0, gw, 0, 0, gw, gh)
        if (scaled !== base) scaled.recycle()

        for (i in px.indices) {
            val c = px[i]
            val r = gainCurve((c ushr 16) and 0xFF)
            val g = gainCurve((c ushr 8) and 0xFF)
            val b = gainCurve(c and 0xFF)
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val gainBmp = Bitmap.createBitmap(px, gw, gh, Bitmap.Config.ARGB_8888)
        return makeGainmap(gainBmp)
    }

    /** smoothstep(GAIN_KNEE, 1.0) de um canal 0..255 → valor de ganho 0..255. */
    private fun gainCurve(v: Int): Int {
        val n = v / 255f
        val t = ((n - GAIN_KNEE) / (1f - GAIN_KNEE)).coerceIn(0f, 1f)
        val s = t * t * (3f - 2f * t)              // smoothstep
        return (s * 255f).toInt().coerceIn(0, 255)
    }

    private fun makeGainmap(gainBmp: Bitmap): Gainmap = Gainmap(gainBmp).apply {
        setRatioMin(1f, 1f, 1f)
        setRatioMax(HDR_MAX_BOOST, HDR_MAX_BOOST, HDR_MAX_BOOST)
        setGamma(1f, 1f, 1f)
        setEpsilonSdr(0f, 0f, 0f)
        setEpsilonHdr(0f, 0f, 0f)
        setMinDisplayRatioForHdrTransition(1f)
        setDisplayRatioForFullHdr(HDR_MAX_BOOST)
    }

    /** Reservado pro pós em domínio de pixel (tone-map/fusão). No-op por ora. */
    @Suppress("UNUSED_PARAMETER")
    private fun postProcess(nv21: ByteArray, width: Int, height: Int) {
        // intencionalmente vazio
    }

    /**
     * YUV_420_888 → NV21 (Y plano + V,U intercalados), respeitando rowStride e
     * pixelStride reais de cada plano (no MediaTek o chroma costuma vir
     * semi-planar com pixelStride=2, mas não assumimos nada).
     */
    private fun toNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        // Plano Y
        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        if (yRowStride == width) {
            yBuffer.get(nv21, 0, ySize)
        } else {
            var pos = 0
            for (row in 0 until height) {
                yBuffer.position(row * yRowStride)
                yBuffer.get(nv21, pos, width)
                pos += width
            }
        }

        // Croma: NV21 quer V,U intercalados após o Y
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        var outPos = ySize
        val uRow = ByteArray(uRowStride)
        val vRow = ByteArray(vRowStride)
        for (row in 0 until chromaHeight) {
            vBuffer.position(row * vRowStride)
            vBuffer.get(vRow, 0, minOf(vRowStride, vBuffer.remaining()))
            uBuffer.position(row * uRowStride)
            uBuffer.get(uRow, 0, minOf(uRowStride, uBuffer.remaining()))
            for (col in 0 until chromaWidth) {
                nv21[outPos++] = vRow[col * vPixelStride]
                nv21[outPos++] = uRow[col * uPixelStride]
            }
        }
        return nv21
    }
}
