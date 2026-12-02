package app.syncdoc.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/** Photo and video helpers: type detection, thumbnails (cached), full-size decoding. */
object Media {
    private val IMAGES = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "avif")
    private val VIDEOS = setOf("mp4", "m4v", "mov", "3gp", "mkv", "webm")

    fun isImage(f: File) = f.isFile && f.extension.lowercase(Locale.ROOT) in IMAGES
    fun isVideo(f: File) = f.isFile && f.extension.lowercase(Locale.ROOT) in VIDEOS
    fun isMedia(f: File) = isImage(f) || isVideo(f)

    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt() // KiB: an eighth of the heap
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount / 1024
    }
    private val failed = HashSet<String>()
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    /** Shows a thumbnail of [f] in [view]; calls [onMissing] (UI thread) if there is none. */
    fun loadThumb(f: File, px: Int, view: ImageView, onMissing: () -> Unit) {
        val key = "${f.absolutePath}|${f.lastModified()}|$px"
        view.tag = key
        cache.get(key)?.let { view.setImageBitmap(it); return }
        view.setImageDrawable(null)
        if (synchronized(failed) { key in failed }) { onMissing(); return }
        pool.execute {
            val bmp = runCatching { thumbnail(f, px) }.getOrNull()
            if (bmp != null) cache.put(key, bmp) else synchronized(failed) { failed.add(key) }
            main.post {
                if (view.tag != key) return@post // the row was recycled meanwhile
                if (bmp != null) view.setImageBitmap(bmp) else onMissing()
            }
        }
    }

    private fun thumbnail(f: File, px: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) {
            return if (isVideo(f)) ThumbnailUtils.createVideoThumbnail(f, Size(px, px), null)
            else ThumbnailUtils.createImageThumbnail(f, Size(px, px), null)
        }
        if (isVideo(f)) {
            @Suppress("DEPRECATION")
            return ThumbnailUtils.createVideoThumbnail(f.path, MediaStore.Images.Thumbnails.MINI_KIND)
        }
        return decodeSampled(f, px, px)
    }

    /** Decodes an image no bigger than about [maxW]×[maxH], upright (EXIF orientation applied). */
    fun decodeSampled(f: File, maxW: Int, maxH: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= maxW && o.outHeight / (sample * 2) >= maxH) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val deg = runCatching {
            when (ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (deg == 0f) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
    }

    /**
     * Decodes an image for full-screen display, at most [maxPx] on its longest
     * side. Animated GIF/WebP stay animated on Android 9+ (start() them).
     */
    fun decodeFull(f: File, maxPx: Int): Drawable? {
        if (Build.VERSION.SDK_INT >= 28) {
            return runCatching {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(f)) { d, info, _ ->
                    val longest = maxOf(info.size.width, info.size.height)
                    var sample = 1
                    while (longest / (sample * 2) >= maxPx) sample *= 2
                    d.setTargetSampleSize(sample)
                }
            }.getOrNull()
        }
        return decodeSampled(f, maxPx, maxPx)?.let { BitmapDrawable(null, it) }
    }
}
