package com.opticam.x9pro

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * HdrFusion — Motor 2 (fusão multi-exposição própria, estilo exposure fusion / Mertens).
 *
 * Funde N JPEGs do mesmo enquadramento (EV −2/0/+2) num resultado bem-exposto,
 * recuperando sombras e altas luzes. Resultado → Ultra HDR ([YuvProcessor]).
 *
 * **POR QUE GPU:** o GCam é rápido porque NÃO funde na CPU — usa GPU/DSP/Halide + ZSL
 * (frames pré-bufferizados). Um loop pixel-a-pixel em Kotlin sobre 12 MP × 3 frames levava
 * 13-15 s. Aqui a fusão roda num **shader AGSL na GPU** (`RuntimeShader`, API 33+): os
 * milhões de pixels em paralelo → ~dezenas de ms. Há **fallback CPU** (em faixas, LUT) se
 * a GPU falhar/indisponível.
 *
 * Peso por-pixel = bem-exposição (gaussiana da luma) × saturação. v1 single-scale (sem
 * pirâmides) e SEM alinhamento (handheld → ghosting; melhor apoiado/estático).
 */
object HdrFusion {

    private const val TAG = "HdrFusion"
    private const val WE_SIGMA = 0.2f       // bem-exposição: gaussiana centrada em 0.5
    private const val STRIPE_ROWS = 256     // fallback CPU: altura de cada faixa

    // Shader de fusão (GPU). 3 entradas; peso = bem-exposição(luma) × (saturação + 0.1).
    private val AGSL_FUSE = """
        uniform shader f0; uniform shader f1; uniform shader f2;
        half wexp(half4 c) {
            half l = dot(c.rgb, half3(0.2126, 0.7152, 0.0722));
            half d = l - 0.5;
            half we = exp(-(d * d) / ${2f * WE_SIGMA * WE_SIGMA});
            half mx = max(c.r, max(c.g, c.b));
            half mn = min(c.r, min(c.g, c.b));
            return we * ((mx - mn) + 0.1);
        }
        half4 main(float2 p) {
            half4 c0 = f0.eval(p); half4 c1 = f1.eval(p); half4 c2 = f2.eval(p);
            half w0 = wexp(c0); half w1 = wexp(c1); half w2 = wexp(c2);
            half s = w0 + w1 + w2 + 0.0001;
            half3 rgb = (c0.rgb * w0 + c1.rgb * w1 + c2.rgb * w2) / s;
            return half4(rgb, 1.0);
        }
    """.trimIndent()

    /** Funde os JPEGs num Bitmap ARGB_8888. Tenta GPU; cai pra CPU se falhar. */
    fun fuse(jpegs: List<ByteArray>): Bitmap? {
        if (jpegs.isEmpty()) return null
        if (jpegs.size == 1) return BitmapFactory.decodeByteArray(jpegs[0], 0, jpegs[0].size)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && jpegs.size == 3) {
            val g = try { fuseGpu(jpegs) } catch (e: Throwable) {
                Log.w(TAG, "fusão GPU falhou (${e.javaClass.simpleName}: ${e.message}) — fallback CPU"); null
            }
            if (g != null) return g
        }
        return fuseCpu(jpegs)
    }

    // ── GPU (AGSL RuntimeShader, render offscreen via HardwareRenderer) ──────────
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun fuseGpu(jpegs: List<ByteArray>): Bitmap? {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmps = ArrayList<Bitmap>(3)
        for (j in jpegs) {
            val b = BitmapFactory.decodeByteArray(j, 0, j.size, opts)
            if (b == null) { bmps.forEach { it.recycle() }; return null }
            bmps.add(b)
        }
        val w = bmps[0].width; val h = bmps[0].height
        if (bmps.any { it.width != w || it.height != h }) { bmps.forEach { it.recycle() }; return null }

        val shader = RuntimeShader(AGSL_FUSE)
        shader.setInputShader("f0", BitmapShader(bmps[0], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
        shader.setInputShader("f1", BitmapShader(bmps[1], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
        shader.setInputShader("f2", BitmapShader(bmps[2], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))

        val reader = ImageReader.newInstance(
            w, h, PixelFormat.RGBA_8888, 2,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
        )
        val node = RenderNode("hdrfuse").apply { setPosition(0, 0, w, h) }
        val canvas: Canvas = node.beginRecording()
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { this.shader = shader })
        node.endRecording()

        val renderer = HardwareRenderer().apply {
            setSurface(reader.surface)
            setContentRoot(node)
        }
        renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
        bmps.forEach { it.recycle() }

        var result: Bitmap? = null
        val image = reader.acquireNextImage()
        if (image != null) {
            val hb = image.hardwareBuffer
            if (hb != null) {
                val hw = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB))
                result = hw?.copy(Bitmap.Config.ARGB_8888, false)   // cópia software (pixels corretos, sem rowStride na mão)
                hw?.recycle()
                hb.close()
            }
            image.close()
        }
        renderer.destroy(); reader.close(); node.discardDisplayList()
        if (result != null) Log.i(TAG, "fusão GPU ${w}x${h} OK")
        return result
    }

    // ── CPU fallback (faixas via BitmapRegionDecoder + LUT) ──────────────────────
    private fun fuseCpu(jpegs: List<ByteArray>): Bitmap? {
        val n = jpegs.size
        val decoders = ArrayList<BitmapRegionDecoder>(n)
        try {
            for (j in jpegs) {
                @Suppress("DEPRECATION")
                decoders.add(BitmapRegionDecoder.newInstance(j, 0, j.size, false))
            }
            val w = decoders[0].width; val h = decoders[0].height
            if (decoders.any { it.width != w || it.height != h }) {
                Log.e(TAG, "JPEGs de tamanhos diferentes — abortando"); return null
            }
            val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val weLut = FloatArray(256) { l ->
                val d = l / 255f - 0.5f; kotlin.math.exp(-(d * d) / (2f * WE_SIGMA * WE_SIGMA))
            }
            var y = 0
            while (y < h) {
                val sh = minOf(STRIPE_ROWS, h - y)
                val strips = decoders.map { it.decodeRegion(Rect(0, y, w, y + sh), opts) }
                val count = w * sh
                val px = Array(n) { IntArray(count) }
                for (k in 0 until n) strips[k].getPixels(px[k], 0, w, 0, 0, w, sh)
                val out = IntArray(count)
                for (p in 0 until count) {
                    var rA = 0f; var gA = 0f; var bA = 0f; var wA = 0f
                    for (k in 0 until n) {
                        val c = px[k][p]
                        val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF; val b = c and 0xFF
                        val luma = (r * 77 + g * 150 + b * 29) ushr 8
                        val mx = if (r > g) (if (r > b) r else b) else (if (g > b) g else b)
                        val mn = if (r < g) (if (r < b) r else b) else (if (g < b) g else b)
                        val wt = weLut[luma] * ((mx - mn) * (1f / 255f) + 0.1f)
                        rA += r * wt; gA += g * wt; bA += b * wt; wA += wt
                    }
                    val inv = if (wA > 1e-6f) 1f / wA else 0f
                    out[p] = (0xFF shl 24) or
                            ((rA * inv).toInt().coerceIn(0, 255) shl 16) or
                            ((gA * inv).toInt().coerceIn(0, 255) shl 8) or
                            (bA * inv).toInt().coerceIn(0, 255)
                }
                output.setPixels(out, 0, w, 0, y, w, sh)
                strips.forEach { it.recycle() }
                y += sh
            }
            Log.i(TAG, "fusão CPU ${w}x${h} concluída")
            return output
        } catch (e: Throwable) {
            Log.e(TAG, "fusão CPU falhou: ${e.message}"); return null
        } finally {
            decoders.forEach { try { it.recycle() } catch (_: Exception) {} }
        }
    }
}
