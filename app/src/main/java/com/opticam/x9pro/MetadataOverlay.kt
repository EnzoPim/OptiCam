package com.opticam.x9pro

import android.hardware.camera2.CaptureResult
import android.hardware.camera2.CaptureResult.*

/**
 * MetadataOverlay
 *
 * Lê o CaptureResult de cada frame e extrai os valores relevantes
 * para o overlay de debug.
 *
 * Inclui valores padrão Camera2 e vendor tags Oplus/MTK via reflection.
 */
data class OverlayData(
    val iso: Int,
    val shutterMs: Float,
    val cropWidth: Int,
    val cropHeight: Int,
    val sensorModeFromList: Int,   // vendor: com.oplus.sensor.mode.list.result[3]
    val zoomEffective: Float,      // calculado: sensorW / cropWidth
    val isISZActive: Boolean,      // true se crop < sensor inteiro
    val cameraModeStr: String,     // vendor: com.oplus.camera.mode decodificado
    val hdrDetectionResult: Int    // vendor: com.mediatek.hdrfeature.hdrDetectionResult
)

object MetadataReader {

    // IDs confirmados nos logs e dumpsys
    // com.oplus.sensor.mode.list.result (9004011b) — int32[8], índice 3 = sensorMode
    private const val ID_SENSOR_MODE_LIST_RESULT = 0x9004011b.toInt()
    // com.oplus.camera.mode (9004014f) — byte[] ASCII
    private const val ID_CAMERA_MODE             = 0x9004014f.toInt()
    // com.mediatek.hdrfeature.hdrDetectionResult (80030002) — int32 — modo HDR aplicado
    private const val ID_MTK_HDR_DETECTION       = 0x80030002.toInt()

    // Sensor width de referência (binned) para cálculo de ISZ
    private const val SENSOR_W_BINNED = 4096

    fun parse(result: CaptureResult): OverlayData {
        val iso = result.get(SENSOR_SENSITIVITY) ?: 0
        val shutterNs = result.get(SENSOR_EXPOSURE_TIME) ?: 0L
        val shutterMs = shutterNs / 1_000_000f

        val cropRegion = result.get(SCALER_CROP_REGION)
        val cropW = cropRegion?.width() ?: SENSOR_W_BINNED
        val cropH = cropRegion?.height() ?: 3072

        val zoomEff = if (cropW > 0) SENSOR_W_BINNED.toFloat() / cropW else 1f
        val isISZ = cropW < SENSOR_W_BINNED

        // Vendor tags via reflection
        val sensorModeListResult = VendorTagHelper.readResultTag(
            result, ID_SENSOR_MODE_LIST_RESULT
        )
        val sensorModeVal = when (sensorModeListResult) {
            is IntArray -> if (sensorModeListResult.size > 3) sensorModeListResult[3] else -1
            else        -> -1
        }

        val cameraModeBytes = VendorTagHelper.readResultTag(result, ID_CAMERA_MODE)
        val cameraModeStr = when (cameraModeBytes) {
            is ByteArray -> cameraModeBytes.toString(Charsets.US_ASCII)
                .trimEnd('\u0000').ifEmpty { "?" }
            else         -> "?"
        }

        val hdrResult = VendorTagHelper.readResultTag(result, ID_MTK_HDR_DETECTION)
        val hdrResultVal = when (hdrResult) {
            is Int      -> hdrResult
            is IntArray -> if (hdrResult.isNotEmpty()) hdrResult[0] else -1
            else        -> -1
        }

        return OverlayData(
            iso           = iso,
            shutterMs     = shutterMs,
            cropWidth     = cropW,
            cropHeight    = cropH,
            sensorModeFromList = sensorModeVal,
            zoomEffective = zoomEff,
            isISZActive   = isISZ,
            cameraModeStr = cameraModeStr,
            hdrDetectionResult = hdrResultVal
        )
    }

    /**
     * Formata OverlayData para exibição no TextView de debug.
     */
    fun format(data: OverlayData): String {
        val iszStr = if (data.isISZActive) "✓ ISZ" else "– no ISZ"
        val smStr  = when (data.sensorModeFromList) {
            1    -> "1 (binning)"
            3    -> "3 (full-res/DCG)"
            -1   -> "n/a (tag não exposta — HAL não whitelist)"
            else -> "${data.sensorModeFromList}"
        }
        val hdrStr = when (data.hdrDetectionResult) {
            -1   -> "n/a"
            0    -> "0 (off)"
            1    -> "1 (single-frame)"
            2    -> "2 (DOL2 / DCG)"
            3    -> "3 (DOL3 / 3HDR)"
            else -> "${data.hdrDetectionResult}"
        }
        return buildString {
            appendLine("ISO ${data.iso}  |  1/${(1000f / data.shutterMs).toInt()}s")
            appendLine("Crop ${data.cropWidth}×${data.cropHeight}  $iszStr")
            appendLine("Zoom efetivo: %.2fx".format(data.zoomEffective))
            appendLine("sensorMode: $smStr")
            appendLine("mode: ${data.cameraModeStr}")
            append("HDR: $hdrStr")
        }
    }
}
