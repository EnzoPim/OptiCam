package com.opticam.x9pro

import android.hardware.camera2.CaptureResult

/**
 * VendorTagHelper — leitura de vendor tags Oplus/MTK por ID numérico, via reflection
 * no campo `CameraMetadataNative` interno do CaptureResult.
 *
 * Usado só pelo overlay de debug ([MetadataReader]) pra exibir tags que o Camera2 AOSP
 * não expõe por Key tipada (com.oplus.sensor.mode.list.result, com.oplus.camera.mode,
 * com.mediatek.hdrfeature.hdrDetectionResult).
 *
 * HISTÓRICO: a injeção de vendor tags no lado de ESCRITA (apply*Mode + setNative via
 * `CameraMetadataNative.writeValues`, Key-API e a família `OplusCameraManager`) foi
 * REMOVIDA em 2026-05-23. Ficou provado que o HAL filtra apps 3rd-party por
 * assinatura/UID (`mIsOplusCamera:0`, 0/19 tags Oplus de DCG visíveis) — escrever esses
 * tags NÃO engata o pipeline. O caminho que FUNCIONA é o CameraExtensionSession
 * (ver `CameraController.openExtensionPreview`, modo NIGHT). Lógica completa nos
 * memories `investigation-probes-removed` e `dcg-ceiling-and-hdr-burst`.
 */
object VendorTagHelper {

    /** Lê um vendor tag (por ID numérico) do CaptureResult. Null se indisponível. */
    fun readResultTag(result: CaptureResult, tagId: Int): Any? = readTagInternal(result, tagId)

    private fun readTagInternal(source: Any, tagId: Int): Any? {
        return try {
            val nativeField = findNativeMetadataField(source.javaClass)
            nativeField?.isAccessible = true
            val native = nativeField?.get(source) ?: return null
            val getMethod = native.javaClass.declaredMethods.firstOrNull { m ->
                m.name == "get" && m.parameterCount == 1 && m.parameterTypes[0] == Int::class.java
            }
            getMethod?.isAccessible = true
            getMethod?.invoke(native, tagId)
        } catch (_: Exception) {
            null
        }
    }

    /** Acha o campo `CameraMetadataNative` subindo a hierarquia de classes. */
    private fun findNativeMetadataField(cls: Class<*>): java.lang.reflect.Field? {
        var c: Class<*>? = cls
        while (c != null) {
            for (field in c.declaredFields) {
                if (field.type.name.contains("CameraMetadataNative")) return field
            }
            c = c.superclass
        }
        return null
    }
}
