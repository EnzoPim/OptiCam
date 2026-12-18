package com.opticam.x9pro

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * DngSaver
 *
 * Salva capturas RAW como DNG e JPEG na galeria (Pictures/OpticamX9Pro).
 * Usa MediaStore para compatibilidade com Android 10+.
 *
 * O TotalCaptureResult vem direto do onCaptureCompleted; o caller pareia
 * imagem+result antes de chamar save() — não há estado compartilhado.
 */
object DngSaver {

    private const val TAG = "DngSaver"
    private val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    // ExifInterface.ORIENTATION_NORMAL (evita depender de android.media.ExifInterface deprecado)
    private const val ORIENTATION_NORMAL = 1

    /**
     * Salva uma imagem RAW_SENSOR como DNG usando o TotalCaptureResult
     * fornecido para metadados de exposição corretos.
     */
    fun save(
        context: Context,
        image: Image,
        result: TotalCaptureResult,
        characteristics: CameraCharacteristics,
        fileSuffix: String = "",
        onSaved: (String) -> Unit
    ) {
        val timestamp = dateFormat.format(Date())
        val suffixPart = if (fileSuffix.isNotEmpty()) "_$fileSuffix" else ""
        val filename = "OPTICAM_${timestamp}${suffixPart}.dng"

        try {
            val dngCreator = DngCreator(characteristics, result)
            dngCreator.setOrientation(ORIENTATION_NORMAL)

            val contentValues = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/OpticamX9Pro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                ?: throw IOException("MediaStore insert falhou")

            resolver.openOutputStream(uri)?.use { output ->
                dngCreator.writeImage(output, image)
            }

            contentValues.clear()
            contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, contentValues, null, null)

            dngCreator.close()
            image.close()

            Log.i(TAG, "DNG salvo: $filename")
            onSaved(filename)

        } catch (e: Exception) {
            Log.e(TAG, "Erro ao salvar DNG: ${e.message}")
            image.close()
        }
    }

    /**
     * Salva JPEG na galeria.
     */
    fun saveJpeg(
        context: Context,
        image: Image,
        fileSuffix: String = "",
        onSaved: (String) -> Unit
    ) {
        val timestamp = dateFormat.format(Date())
        val suffixPart = if (fileSuffix.isNotEmpty()) "_$fileSuffix" else ""
        val filename = "OPTICAM_${timestamp}${suffixPart}.jpg"

        try {
            val contentValues = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/OpticamX9Pro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                ?: throw IOException("MediaStore insert falhou")

            resolver.openOutputStream(uri)?.use { output ->
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                output.write(bytes)
            }

            contentValues.clear()
            contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, contentValues, null, null)

            image.close()
            Log.i(TAG, "JPEG salvo: $filename")
            onSaved(filename)

        } catch (e: Exception) {
            Log.e(TAG, "Erro ao salvar JPEG: ${e.message}")
            image.close()
        }
    }

    /**
     * Salva bytes JPEG já encodados (ex.: vindos do YuvProcessor) na galeria.
     * Não há Image pra fechar — o caller cuida disso.
     */
    fun saveJpegBytes(
        context: Context,
        bytes: ByteArray,
        fileSuffix: String = "",
        onSaved: (String) -> Unit
    ) {
        val timestamp = dateFormat.format(Date())
        val suffixPart = if (fileSuffix.isNotEmpty()) "_$fileSuffix" else ""
        val filename = "OPTICAM_${timestamp}${suffixPart}.jpg"

        try {
            val contentValues = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/OpticamX9Pro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                ?: throw IOException("MediaStore insert falhou")

            resolver.openOutputStream(uri)?.use { output -> output.write(bytes) }

            contentValues.clear()
            contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, contentValues, null, null)

            Log.i(TAG, "JPEG (bytes) salvo: $filename")
            onSaved(filename)

        } catch (e: Exception) {
            Log.e(TAG, "Erro ao salvar JPEG bytes: ${e.message}")
        }
    }
}
