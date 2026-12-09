package com.partypark.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import android.view.View
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

object ProfilePhoto {
    private val circles = LinkedHashMap<String, Bitmap>()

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
            Profile.pushToJoinedRooms(context)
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

    fun tinyBase64(context: Context): String? {
        if (!has(context)) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file(context).absolutePath, bounds)
        val sampled = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, 128)
        }
        val bitmap = BitmapFactory.decodeFile(file(context).absolutePath, sampled) ?: return null
        return try {
            var quality = 70
            var bytes = ByteArray(0)
            while (quality >= 40) {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                bytes = out.toByteArray()
                if (bytes.size <= 12_000) break
                quality -= 15
            }
            if (bytes.isEmpty() || bytes.size > 20_000) null
            else Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    fun circle(base64: String?, name: String, sizePx: Int): Bitmap {
        val key = "${sizePx}:${name}:${base64?.length ?: 0}:${base64?.hashCode() ?: 0}"
        circles[key]?.let { return it }
        val made = decodeCircle(base64, sizePx) ?: letterCircle(name, sizePx)
        circles[key] = made
        while (circles.size > 40) {
            val eldest = circles.entries.first()
            circles.remove(eldest.key)
        }
        return made
    }

    private fun decodeCircle(base64: String?, sizePx: Int): Bitmap? {
        if (base64.isNullOrBlank()) return null
        val bytes = try {
            Base64.decode(base64, Base64.DEFAULT)
        } catch (_: Exception) {
            return null
        }
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val size = sizePx.coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, size, size, true)
        if (scaled != src) src.recycle()
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val path = Path()
        path.addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)
        canvas.drawBitmap(scaled, 0f, 0f, null)
        canvas.restore()
        scaled.recycle()
        return out
    }

    private fun letterCircle(name: String, sizePx: Int): Bitmap {
        val size = sizePx.coerceAtLeast(1)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xFF6D28D9.toInt()
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = size * 0.46f
        val letter = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val y = size / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(letter, size / 2f, y, paint)
        return out
    }
}
