package com.literec

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class Rec(
    val uri: Uri, val name: String, val video: Boolean, val size: Long,
    @Volatile var dur: Long, val date: Long, val path: String, val folder: Uri, val abs: String?
)

object Library {
    fun load(ctx: Context, p: Prefs): List<Rec> {
        val all = ArrayList<Rec>()
        all += store(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, Folders.VIDEO_REL)
        val downloads = if (Build.VERSION.SDK_INT >= 29) MediaStore.Downloads.EXTERNAL_CONTENT_URI
            else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        all += store(ctx, downloads, true, Folders.DOWNLOAD_REL)
        all += store(ctx, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, false, Folders.AUDIO_REL)
        if (p.tree.isNotEmpty()) all += tree(ctx, Uri.parse(p.tree))
        return all.distinctBy { it.name + "|" + it.size }
    }

    @Suppress("DEPRECATION")
    private fun store(ctx: Context, base: Uri, video: Boolean, rel: String): List<Rec> {
        val out = ArrayList<Rec>()
        val cols = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            MediaStore.Video.VideoColumns.DURATION, MediaStore.MediaColumns.DATE_MODIFIED
        )
        try {
            val abs = Environment.getExternalStorageDirectory().path + "/" + rel
            val legacy = Build.VERSION.SDK_INT < 29
            val pathCol = if (legacy) MediaStore.MediaColumns.DATA else MediaStore.MediaColumns.RELATIVE_PATH
            val filter = "$pathCol LIKE ? AND ${MediaStore.MediaColumns.MIME_TYPE} LIKE ?"
            val args = arrayOf(if (legacy) "$abs/%" else "$rel/%", if (video) "video/%" else "audio/%")
            ctx.contentResolver.query(base, cols, filter, args, null)?.use { c ->
                val folder = Folders.defaultFolderUri(rel)
                while (!Thread.currentThread().isInterrupted && c.moveToNext()) {
                    out.add(Rec(ContentUris.withAppendedId(base, c.getLong(0)), c.getString(1) ?: ctx.getString(R.string.library_untitled), video,
                        c.getLong(2), c.getLong(3), c.getLong(4) * 1000, rel, folder, abs))
                }
            }
        } catch (_: Exception) { }
        return out
    }

    private fun tree(ctx: Context, tree: Uri): List<Rec> {
        val out = ArrayList<Rec>()
        try {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val label = Folders.pretty(ctx, tree)
            val folder = Folders.treeFolderUri(tree)
            ctx.contentResolver.query(kids, cols, null, null, null)?.use { c ->
                while (!Thread.currentThread().isInterrupted && c.moveToNext()) {
                    val mime = c.getString(2) ?: continue
                    val video = mime.startsWith("video/")
                    if (!video && !mime.startsWith("audio/")) continue
                    out.add(Rec(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), c.getString(1) ?: ctx.getString(R.string.library_untitled),
                        video, c.getLong(3), -1L, c.getLong(4), label, folder, Folders.absPath(tree)))
                }
            }
        } catch (_: Exception) { }
        return out
    }

    /** Called by the library's cancellable worker for providers that omit duration. */
    fun readDuration(ctx: Context, uri: Uri): Long = try {
        val m = MediaMetadataRetriever()
        try {
            m.setDataSource(ctx, uri)
            if (Thread.currentThread().isInterrupted) 0L
            else m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } finally { runCatching { m.release() } }
    } catch (_: Exception) { 0L }

    fun delete(ctx: Context, uri: Uri): Boolean = try {
        if (uri.authority == MediaStore.AUTHORITY) ctx.contentResolver.delete(uri, null, null) > 0
        else DocumentsContract.deleteDocument(ctx.contentResolver, uri)
    } catch (e: Exception) { false }

    fun share(ctx: Context, items: List<Pair<Uri, Boolean>>) {
        if (items.isEmpty()) return
        val i = if (items.size == 1) {
            Intent(Intent.ACTION_SEND)
                .setType(if (items[0].second) "video/mp4" else "audio/mp4")
                .putExtra(Intent.EXTRA_STREAM, items[0].first)
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(items.map { it.first }))
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(i, ctx.getText(R.string.action_share)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal class Thumbs {
    private companion object {
        const val EDGE = 192
        const val CACHE_BYTES = 768 * 1024
        const val LEGACY_FRAME_PIXELS = 1_100_000L
    }

    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(
        1, 1, 10L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(24),
        ThreadPoolExecutor.DiscardOldestPolicy()
    ).apply { allowCoreThreadTimeOut(true) }
    private var visible = false
    @Volatile private var generation = 0
    @Volatile private var activeSignal: CancellationSignal? = null

    fun resume() {
        visible = true
    }

    fun pause() {
        visible = false
        trim()
    }

    fun trim() {
        generation++
        worker.queue.clear()
        activeSignal?.cancel()
        cache.evictAll()
    }

    fun close() {
        pause()
        worker.shutdownNow()
    }

    fun load(ctx: Context, uri: Uri, iv: ImageView) {
        if (!visible) {
            iv.tag = null
            iv.setImageDrawable(null)
            return
        }
        val key = uri.toString()
        iv.tag = key
        val hit = cache.get(key)
        if (hit != null) { iv.setImageBitmap(hit); return }
        iv.setImageDrawable(null)
        val image = WeakReference(iv)
        val app = ctx.applicationContext
        val request = generation
        worker.execute {
            if (generation != request || image.get() == null) return@execute
            val signal = CancellationSignal()
            activeSignal = signal
            val bmp = try {
                if (generation != request) return@execute
                decode(app, uri, signal) ?: return@execute
            } finally { activeSignal = null }
            if (generation != request || image.get() == null) {
                bmp.recycle()
                return@execute
            }
            main.post {
                val target = image.get()
                if (!visible || request != generation || target?.tag != key) {
                    bmp.recycle()
                    return@post
                }
                cache.put(key, bmp)
                target.setImageBitmap(bmp)
            }
        }
    }

    private fun decode(ctx: Context, uri: Uri, signal: CancellationSignal): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return fit(ctx.contentResolver.loadThumbnail(uri, Size(EDGE, EDGE), signal))
            } catch (_: Exception) { }
        }
        if (signal.isCanceled) return null
        if (Build.VERSION.SDK_INT < 27) mediaStorePreview(ctx, uri)?.let { return fit(it) }
        val m = MediaMetadataRetriever()
        return try {
            m.setDataSource(ctx, uri)
            if (signal.isCanceled) return null
            if (Build.VERSION.SDK_INT >= 30) {
                val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.RGB_565 }
                m.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, EDGE, EDGE, params)?.let(::fit)
            } else if (Build.VERSION.SDK_INT >= 27) {
                m.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, EDGE, EDGE)?.let(::fit)
            } else {
                val w = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
                val h = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
                if (w <= 0 || h <= 0 || w.toLong() * h > LEGACY_FRAME_PIXELS) return null
                m.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let(::fit)
            }
        } catch (_: Exception) { null }
        finally { runCatching { m.release() } }
    }

    @Suppress("DEPRECATION")
    private fun mediaStorePreview(ctx: Context, uri: Uri): Bitmap? {
        if (uri.authority != MediaStore.AUTHORITY || "video" !in uri.pathSegments) return null
        return try {
            val thumbnails = MediaStore.Video.Thumbnails.EXTERNAL_CONTENT_URI
            val resolver = ctx.contentResolver
            val id = resolver.query(
                thumbnails, arrayOf("_id"), "video_id=? AND kind=?",
                arrayOf(ContentUris.parseId(uri).toString(), MediaStore.Video.Thumbnails.MINI_KIND.toString()), null
            )?.use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = 2
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            resolver.openInputStream(ContentUris.withAppendedId(thumbnails, id))
                ?.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (_: Exception) { null }
    }

    private fun fit(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest <= EDGE) bitmap else {
            val scale = EDGE.toFloat() / longest
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        }
        if (scaled !== bitmap) bitmap.recycle()
        if (scaled.config == Bitmap.Config.RGB_565) return scaled
        val compact = scaled.copy(Bitmap.Config.RGB_565, false) ?: return scaled
        if (compact !== scaled) scaled.recycle()
        return compact
    }
}
