package com.qwzx6.nitid

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Guarda el JPEG en la galería pública del teléfono (Pictures/Nitid).
 * - Android 10 o superior: MediaStore con RELATIVE_PATH e IS_PENDING (sin permisos de almacenamiento).
 * - Android 8 y 9: archivo directo en Pictures/Nitid + escaneo para la galería
 *   (requiere WRITE_EXTERNAL_STORAGE, concedido junto al de cámara).
 *
 * Si la escritura falla, no deja archivos a medias en la galería.
 */
object GallerySaver {

    private const val ALBUM = "Nitid"
    private const val RELATIVE_PATH = "Pictures/$ALBUM"

    data class SavedPhoto(val uri: Uri, val displayPath: String, val fileName: String)

    fun saveJpeg(context: Context, source: File, takenAtMillis: Long, fileName: String): SavedPhoto {
        val resolver = context.contentResolver
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Images.Media.DATE_TAKEN, takenAtMillis)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw IOException("No se pudo crear la entrada en MediaStore")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IOException("No se pudo abrir el destino en MediaStore")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
            SavedPhoto(uri, "$RELATIVE_PATH/$fileName", fileName)
        } else {
            @Suppress("DEPRECATION")
            val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val dir = File(pictures, ALBUM)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("No se pudo crear la carpeta de fotos")
            val destination = File(dir, fileName)
            try {
                source.inputStream().use { input ->
                    destination.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (t: Throwable) {
                // Si la copia falla a medias, se borra para no dejar un archivo roto en la galería.
                runCatching { if (destination.exists()) destination.delete() }
                throw t
            }
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(destination.absolutePath),
                arrayOf("image/jpeg"),
                null
            )
            SavedPhoto(Uri.fromFile(destination), "$RELATIVE_PATH/$fileName", fileName)
        }
    }
}
