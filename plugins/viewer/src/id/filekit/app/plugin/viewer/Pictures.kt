package id.filekit.app.plugin.viewer

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Reads pictures with Android's own decoders, made smaller when they are larger than needed. */
object Pictures {

    /** The longest side that is kept: enough to zoom in, without filling the memory of a small phone. */
    private fun limit(context: Context): Int {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return if (manager.isLowRamDevice || manager.memoryClass <= 128) 2048 else 4096
    }

    /** Throws if the file is not a picture that this phone can read. */
    fun load(context: Context, uri: Uri): Drawable {
        val limit = limit(context)
        return if (Build.VERSION.SDK_INT >= 28) modern(context, uri, limit) else old(context, uri, limit)
    }

    @Suppress("NewApi")
    private fun modern(context: Context, uri: Uri, limit: Int): Drawable =
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > limit) {
                decoder.setTargetSize(
                    maxOf(1, (info.size.width.toLong() * limit / longest).toInt()),
                    maxOf(1, (info.size.height.toLong() * limit / longest).toInt()),
                )
            }
        }

    /** Before Android 9: no ImageDecoder, so size, turning and moving GIFs are done here. */
    private fun old(context: Context, uri: Uri, limit: Int): Drawable {
        fun open() = context.contentResolver.openInputStream(uri) ?: throw IOException("no stream")
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, size) }
        if (size.outWidth <= 0) throw IOException("not a picture")
        if (size.outMimeType == "image/gif") {
            // Movie wants to go back in the stream, so it gets the bytes.
            val bytes = open().use { it.readBytes() }
            @Suppress("DEPRECATION")
            val movie = android.graphics.Movie.decodeByteArray(bytes, 0, bytes.size)
            @Suppress("DEPRECATION")
            if (movie != null && movie.duration() > 0) return MovingPicture(movie)
        }
        var sample = 1
        while (maxOf(size.outWidth, size.outHeight) / sample > limit) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = open().use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("unreadable")
        val orientation = runCatching {
            exif(context, ::open).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        return BitmapDrawable(context.resources, upright(bitmap, orientation))
    }

    /** Before Android 7 only a file with a name can be asked, so it gets a copy. */
    private fun exif(context: Context, open: () -> InputStream): ExifInterface {
        if (Build.VERSION.SDK_INT >= 24) return open().use { ExifInterface(it) }
        val copy = File.createTempFile("exif", null, context.cacheDir)
        try {
            open().use { from -> copy.outputStream().use { from.copyTo(it) } }
            return ExifInterface(copy.path)
        } finally {
            copy.delete()
        }
    }

    private fun upright(bitmap: Bitmap, orientation: Int): Bitmap {
        val turn = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> turn.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { turn.setRotate(90f); turn.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> turn.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { turn.setRotate(-90f); turn.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> turn.setRotate(-90f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, turn, true)
    }
}

/** A moving GIF before Android 9. It can only be drawn without the graphics chip. */
@Suppress("DEPRECATION")
class MovingPicture(private val movie: android.graphics.Movie) : Drawable() {
    private val start = SystemClock.uptimeMillis()

    override fun getIntrinsicWidth() = movie.width()
    override fun getIntrinsicHeight() = movie.height()

    override fun draw(canvas: Canvas) {
        movie.setTime(((SystemClock.uptimeMillis() - start) % movie.duration()).toInt())
        movie.draw(canvas, bounds.left.toFloat(), bounds.top.toFloat())
        invalidateSelf()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
