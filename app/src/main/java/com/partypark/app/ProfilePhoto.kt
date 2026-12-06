package com.partypark.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.view.View
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream

object ProfilePhoto {
    private fun file(context: Context): File = File(context.filesDir, "profile_photo.jpg")

    fun has(context: Context): Boolean = file(context).let { it.exists() && it.length() > 0L }

    fun show(context: Context, photo: ImageView, cameraIcon: View) {
        if (!has(context)) {
            photo.setImageDrawable(null)
            cameraIcon.visibility = View.VISIBLE
            return
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file(context).absolutePath, bounds)
        val sampled = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, 512)
        }
        photo.setImageBitmap(BitmapFactory.decodeFile(file(context).absolutePath, sampled))
        cameraIcon.visibility = View.GONE
    }

    fun bytes(context: Context): ByteArray? {
        val photo = file(context)
        if (!photo.exists() || photo.length() == 0L) return null
        return try {
            photo.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    fun saveFromBytes(context: Context, bytes: ByteArray): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val sampled = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, 1080)
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sampled) ?: return false
        return write(context, bitmap)
    }

    fun saveFromFile(context: Context, source: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        val sampled = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, 1080)
        }
        val bitmap = BitmapFactory.decodeFile(source.absolutePath, sampled) ?: return false
        val orientation = try {
            ExifInterface(source.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        return write(context, rotate(bitmap, orientation))
    }

    fun saveFromUri(context: Context, uri: Uri): Boolean {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val sampled = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, 1080)
        }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, sampled) } ?: return false
        val orientation = try {
            resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        return write(context, rotate(bitmap, orientation))
    }

    private fun write(context: Context, bitmap: Bitmap): Boolean {
        return try {
            val wrote = FileOutputStream(file(context)).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (!wrote) return false
            context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
                .edit()
                .putString("avatar", "")
                .apply()
            true
        } catch (_: Exception) {
            false
        } finally {
            bitmap.recycle()
        }
    }

    private fun rotate(bitmap: Bitmap, orientation: Int): Bitmap {
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated != bitmap) bitmap.recycle()
        return rotated
    }

    private fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var size = 1
        var w = width.coerceAtLeast(1)
        var h = height.coerceAtLeast(1)
        while (w / 2 >= maxEdge || h / 2 >= maxEdge) {
            w /= 2
            h /= 2
            size *= 2
        }
        return size
    }
}
