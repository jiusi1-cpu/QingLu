package com.literec

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The destination stays pending until the muxer has finalized it. */
class Output(
    private val pfd: ParcelFileDescriptor?,
    private val stage: File?,
    name: String,
    val video: Boolean,
    val pathLabel: String,
    fellBack: Boolean,
    private val writeSidecar: ((String, String) -> Unit)?,
    private val keepDescriptorThroughPublish: Boolean = false,
    private val done: (Boolean) -> Published?
) {
    data class Published(val name: String, val uri: Uri?, val fellBack: Boolean = false)
    internal class PublicationFailure(val recoveryLocation: String, cause: Exception) :
        IOException("Could not publish recording. Recovery location: $recoveryLocation", cause)

    private var completed = false
    var uri: Uri? = null
        private set
    var name = name
        private set
    var fellBack = fellBack
        private set

    fun newMuxer(): MediaMuxer {
        val format = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        return if (pfd != null && Build.VERSION.SDK_INT >= 26) MediaMuxer(pfd.fileDescriptor, format)
        else MediaMuxer(checkNotNull(stage).absolutePath, format)
    }

    fun sizeBytes(): Long = stage?.length() ?: pfd?.statSize ?: -1L

    fun stagingFreeBytes(): Long? = stage?.parentFile?.let { StatFs(it.absolutePath).availableBytes }

    fun isPlayable(): Boolean = inspect(video) { extractor ->
        if (stage != null) extractor.setDataSource(stage.absolutePath)
        else extractor.setDataSource(checkNotNull(pfd).fileDescriptor)
    }

    private fun copyFrom(file: File) {
        val target = stage
        val bytes = if (target != null) {
            target.outputStream().use { RecordingCopy.toFile(file, it) }
        } else {
            val duplicate = ParcelFileDescriptor.dup(checkNotNull(pfd).fileDescriptor)
            ParcelFileDescriptor.AutoCloseOutputStream(duplicate).use { sink ->
                RecordingCopy.toFile(file, sink)
            }
        }
        if (bytes != file.length()) throw IOException("Staged copy is incomplete")
    }

    @Synchronized fun finish(ok: Boolean) {
        if (completed) return
        completed = true
        // A verified MediaStore recording can still be read through this FD if publication fails.
        val closeAfterPublish = ok && keepDescriptorThroughPublish
        if (!closeAfterPublish) runCatching { pfd?.close() }
        try {
            done(ok)?.let {
                name = it.name
                uri = it.uri
                fellBack = fellBack || it.fellBack
            }
        } finally {
            if (closeAfterPublish) runCatching { pfd?.close() }
        }
    }

    fun writeHighlights(text: String) {
        writeSidecar?.invoke(name, text)
    }

    companion object {
        fun isPlayable(ctx: Context, uri: Uri, video: Boolean): Boolean =
            inspect(video) { it.setDataSource(ctx, uri, null) }

        private inline fun inspect(video: Boolean, source: (MediaExtractor) -> Unit): Boolean {
            val extractor = MediaExtractor()
            return try {
                source(extractor)
                var primary = false
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    val isVideo = mime.startsWith("video/")
                    if (!isVideo && !mime.startsWith("audio/")) continue
                    extractor.selectTrack(i)
                    try {
                        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        if (extractor.sampleTrackIndex != i || extractor.sampleTime < 0L) return false
                        if (isVideo && (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) == 0) return false
                        if (isVideo == video) primary = true
                    } finally { extractor.unselectTrack(i) }
                }
                primary
            } catch (_: Exception) {
                false
            } finally { runCatching { extractor.release() } }
        }

        internal fun commitCopy(target: Output, stage: File, perf: RecordingPerf?) {
            try {
                perf.measureSave(RecordingPerf.SaveStep.COPY) { target.copyFrom(stage) }
                perf.measureSave(RecordingPerf.SaveStep.VERIFY) {
                    check(target.isPlayable()) { "Staged copy could not be read" }
                }
                target.finish(true)
            } catch (e: Exception) {
                runCatching { target.finish(false) }
                throw e
            }
        }
    }
}

object Outputs {

    fun fileName(p: Prefs, video: Boolean): String {
        val d = Date()
        val date = SimpleDateFormat("yyyyMMdd", Locale.US).format(d)
        val time = SimpleDateFormat("HHmmss", Locale.US).format(d)
        val template = if (p.pattern == "Rec_{date}_{time}") "REC_{date}_{time}" else p.pattern
        var s = template.replace("{date}", date).replace("{time}", time)
            .replace("{type}", if (video) "screen" else "audio")
        s = s.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").trim()
        return if (s.isEmpty()) "REC_${date}_$time" else s
    }

    internal fun create(ctx: Context, p: Prefs, video: Boolean, perf: RecordingPerf?): Output =
        createForBase(ctx, p, video, fileName(p, video), perf)

    internal fun createForBase(ctx: Context, p: Prefs, video: Boolean, base: String, perf: RecordingPerf?): Output =
        createNamed(ctx, p, video, base, p.tree.isNotEmpty(), keepOriginal = true, perf = perf)

    /** [useTree] = put the file in the custom folder (if one is set), otherwise in the default folders. */
    fun createNamed(ctx: Context, p: Prefs, video: Boolean, base: String, useTree: Boolean): Output =
        createNamed(ctx, p, video, base, useTree, keepOriginal = false, perf = null)

    private fun createNamed(ctx: Context, p: Prefs, video: Boolean, base: String, useTree: Boolean,
                            keepOriginal: Boolean, perf: RecordingPerf?): Output {
        val safeBase = base.map { ch ->
            if (ch < ' ' || ch in "\\/:*?\"<>|") '_' else ch
        }.joinToString("").trim().trim('.').take(80).ifBlank { "REC_" + System.currentTimeMillis() }
        var fell = false
        if (useTree && p.tree.isNotEmpty()) {
            try {
                return inTree(ctx, Uri.parse(p.tree), safeBase, video, keepOriginal, perf)
            } catch (e: Exception) {
                fell = true
            }
        }
        return if (Build.VERSION.SDK_INT >= 29) inStore(ctx, safeBase, video, fell, keepOriginal, perf)
        else inPublicFolder(ctx, safeBase, video, fell, keepOriginal, perf)
    }

    @Suppress("DEPRECATION")
    private fun inPublicFolder(ctx: Context, base: String, video: Boolean, fell: Boolean,
                               keepOriginal: Boolean = false, perf: RecordingPerf?): Output {
        if (!Platform.granted(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            throw IOException(ctx.getString(R.string.compat_storage_required))
        }
        val primary = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
        val dir = File(Environment.getExternalStoragePublicDirectory(primary), Folders.APP)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create ${dir.absolutePath}")
        val stage = File.createTempFile(".literec-", ".part", dir)
        val ext = if (video) "mp4" else "m4a"
        val writeSidecar: ((String, String) -> Unit)? = if (video) { name, text ->
            val file = File(dir, siblingName(name))
            if (!file.createNewFile()) throw IOException("Highlight file name is already in use")
            try { file.writeText(text, Charsets.UTF_8) }
            catch (e: Exception) { file.delete(); throw e }
        } else null
        return Output(null, stage, "$base.$ext", video, dir.absolutePath, fell, writeSidecar) { ok ->
            completeStagedOutput(stage, ok, keepOriginal) {
                val file = perf.measureSave(RecordingPerf.SaveStep.PUBLISH) { publishLegacy(stage, dir, base, ext) }
                val mime = if (video) "video/mp4" else "audio/mp4"
                val indexed = perf.measureSave(RecordingPerf.SaveStep.SCAN) { scanLegacy(ctx, file, mime) }
                Output.Published(file.name, indexed)
            }
        }
    }

    internal inline fun completeStagedOutput(stage: File, ok: Boolean, keepOriginal: Boolean,
                                             publish: () -> Output.Published): Output.Published? {
        if (!ok) {
            stage.delete()
            return null
        }
        val result = try {
            publish()
        } catch (e: Exception) {
            if (keepOriginal) throw Output.PublicationFailure(stage.absolutePath, e)
            stage.delete()
            throw e
        }
        runCatching { stage.delete() }
        return result
    }

    private fun publishLegacy(stage: File, dir: File, base: String, ext: String): File {
        var file = File(dir, "$base.$ext")
        var n = 1
        while (!file.createNewFile()) {
            file = File(dir, "$base-${n++}.$ext")
        }
        try { Os.rename(stage.absolutePath, file.absolutePath) }
        catch (e: Exception) { file.delete(); throw e }
        return file
    }

    private fun scanLegacy(ctx: Context, file: File, mime: String): Uri? {
        val complete = CountDownLatch(1)
        var indexed: Uri? = null
        return try {
            MediaScannerConnection.scanFile(ctx.applicationContext, arrayOf(file.absolutePath), arrayOf(mime)) { _, uri ->
                indexed = uri
                complete.countDown()
            }
            if (complete.await(2, TimeUnit.SECONDS)) indexed else null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: RuntimeException) { null }
    }

    @android.annotation.TargetApi(29)
    private fun inStore(ctx: Context, base: String, video: Boolean, fell: Boolean,
                        keepOriginal: Boolean = false, perf: RecordingPerf?): Output {
        val res = ctx.contentResolver
        val rel = if (video) Folders.VIDEO_REL else Folders.AUDIO_REL
        val ext = if (video) "mp4" else "m4a"
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$base.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, if (video) "video/mp4" else "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$rel/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val coll = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = res.insert(coll, cv) ?: throw IOException("Could not create file")
        val pfd = try {
            res.openFileDescriptor(uri, "rw") ?: throw IOException("Could not open file")
        } catch (e: Exception) {
            runCatching { res.delete(uri, null, null) }
            throw e
        }
        val name = displayName(res, uri, "$base.$ext")
        val sidecar: ((String, String) -> Unit)? = if (video) { savedName, text ->
            writeStoreSidecar(res, siblingName(savedName), text)
        } else null
        return Output(pfd, null, name, video, rel, fell, sidecar, keepOriginal) { ok ->
            if (ok) {
                try {
                    perf.measureSave(RecordingPerf.SaveStep.PUBLISH) { publish(res, uri) }
                } catch (e: Exception) {
                    if (!isPublished(res, uri)) {
                        if (keepOriginal) {
                            throw perf.measureSave(RecordingPerf.SaveStep.RECOVERY) {
                                retainStoreSource(ctx, pfd, uri, ext, e)
                            }
                        }
                        runCatching { res.delete(uri, null, null) }
                        throw e
                    }
                }
                Output.Published(displayName(res, uri, name), uri)
            } else {
                res.delete(uri, null, null)
                null
            }
        }
    }

    @android.annotation.TargetApi(29)
    private fun isPublished(res: ContentResolver, uri: Uri): Boolean = runCatching {
        res.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use {
            it.moveToFirst() && !it.isNull(0) && it.getInt(0) == 0
        } == true
    }.getOrDefault(false)

    private fun retainStoreSource(ctx: Context, pfd: ParcelFileDescriptor, uri: Uri, ext: String,
                                  publishFailure: Exception): Output.PublicationFailure {
        val backup = runCatching {
            val file = File.createTempFile("recording-recovery-", ".$ext", ctx.noBackupFilesDir)
            try {
                val expected = pfd.statSize
                val duplicate = ParcelFileDescriptor.dup(pfd.fileDescriptor)
                val bytes = ParcelFileDescriptor.AutoCloseInputStream(duplicate).use { source ->
                    file.outputStream().use { sink -> RecordingCopy.betweenChannels(source.channel, sink.channel) }
                }
                if (bytes <= 0 || (expected >= 0L && bytes != expected) || file.length() != bytes) {
                    throw IOException("Recovery copy is incomplete")
                }
                file
            } catch (e: Exception) {
                runCatching { file.delete() }
                throw e
            }
        }.onFailure { if (it !== publishFailure) publishFailure.addSuppressed(it) }.getOrNull()
        return Output.PublicationFailure(backup?.absolutePath ?: uri.toString(), publishFailure)
    }

    private fun displayName(res: ContentResolver, uri: Uri, fallback: String): String = try {
        res.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: fallback
    } catch (_: Exception) { fallback }

    private fun siblingName(videoName: String): String = videoName.substringBeforeLast('.') + ".txt"

    private fun publish(res: ContentResolver, uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (res.update(uri, values, null, null) == 0) throw IOException("Could not publish $uri")
        runCatching { res.notifyChange(uri, null, 0) }
    }

    @android.annotation.TargetApi(29)
    private fun writeStoreSidecar(res: ContentResolver, name: String, text: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Folders.DOWNLOAD_REL}/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = res.insert(collection, values) ?: throw IOException("Could not create highlight file")
        try {
            writeText(res, uri, name, text)
            publish(res, uri)
        } catch (e: Exception) {
            runCatching { res.delete(uri, null, null) }
            throw e
        }
    }

    private fun writeTreeSidecar(res: ContentResolver, parent: Uri, name: String, text: String) {
        val uri = DocumentsContract.createDocument(res, parent, "text/plain", name)
            ?: throw IOException("Could not create highlight file")
        try {
            writeText(res, uri, name, text)
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(res, uri) }
            throw e
        }
    }

    private fun writeText(res: ContentResolver, uri: Uri, name: String, text: String) {
        if (displayName(res, uri, name) != name) throw IOException("Highlight file name is already in use")
        val stream = res.openOutputStream(uri, "wt") ?: throw IOException("Could not open highlight file")
        stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
    }

    private fun inTree(ctx: Context, tree: Uri, base: String, video: Boolean, keepOriginal: Boolean,
                       perf: RecordingPerf?): Output {
        val res = ctx.contentResolver
        val ext = if (video) "mp4" else "m4a"
        val mime = if (video) "video/mp4" else "audio/mp4"
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val label = Folders.pretty(ctx, tree)
        val name = "$base.$ext"
        val stageDir = if (keepOriginal) ctx.noBackupFilesDir else ctx.cacheDir
        val stage = File.createTempFile("recording_", ".part", stageDir)
        var fallback: Output? = null
        val sidecar: ((String, String) -> Unit)? = if (video) { savedName, text ->
            val target = fallback
            if (target != null) target.writeHighlights(text)
            else writeTreeSidecar(res, parent, siblingName(savedName), text)
        } else null
        return Output(null, stage, name, video, label, false, sidecar) { ok ->
            completeStagedOutput(stage, ok, keepOriginal) {
                try {
                    val doc = publishTree(ctx, stage, parent, mime, name, ext, video, keepOriginal, perf)
                    Output.Published(displayName(res, doc, name), doc)
                } catch (e: TreePublicationUncertain) {
                    throw e
                } catch (e: Exception) {
                    try {
                        val target = if (Build.VERSION.SDK_INT >= 29) inStore(ctx, base, video, true, perf = perf)
                            else inPublicFolder(ctx, base, video, true, perf = perf)
                        Output.commitCopy(target, stage, perf)
                        fallback = target
                        Output.Published(target.name, target.uri, fellBack = true)
                    } catch (fallbackFailure: Exception) {
                        if (fallbackFailure !== e) fallbackFailure.addSuppressed(e)
                        throw fallbackFailure
                    }
                }
            }
        }
    }

    private class TreePublicationUncertain(cause: Exception) : IOException("Document rename result is unknown", cause)

    private fun publishTree(
        ctx: Context, stage: File, parent: Uri, mime: String, name: String, ext: String, video: Boolean,
        keepOriginal: Boolean, perf: RecordingPerf?
    ): Uri {
        val res = ctx.contentResolver
        val pendingName = ".literec-${UUID.randomUUID()}.$ext"
        val doc = DocumentsContract.createDocument(res, parent, mime, pendingName)
            ?: throw IOException("Could not create temporary document")
        var renameAttempted = false
        try {
            perf.measureSave(RecordingPerf.SaveStep.COPY) { copyToDocument(res, doc, stage) }
            perf.measureSave(RecordingPerf.SaveStep.VERIFY) {
                if (!Output.isPlayable(ctx, doc, video)) throw IOException("Temporary document could not be read")
            }
            renameAttempted = true
            return perf.measureSave(RecordingPerf.SaveStep.PUBLISH) {
                DocumentsContract.renameDocument(res, doc, name)
                    ?: throw IOException("Could not name the completed recording")
            }
        } catch (e: Exception) {
            if (keepOriginal && renameAttempted) {
                val current = displayName(res, doc, "")
                if (current == name) return doc
                if (current != pendingName) throw TreePublicationUncertain(e)
            }
            runCatching { DocumentsContract.deleteDocument(res, doc) }
            throw e
        }
    }

    private fun copyToDocument(res: ContentResolver, doc: Uri, source: File) {
        val descriptor = runCatching { res.openFileDescriptor(doc, "rw") }.getOrNull()
        val bytes = descriptor?.let {
            ParcelFileDescriptor.AutoCloseOutputStream(it).use { sink ->
                val seekable = runCatching {
                    sink.channel.position(0)
                    sink.channel.truncate(0)
                }.isSuccess
                if (seekable) RecordingCopy.toFile(source, sink) else null
            }
        } ?: run {
            val stream = res.openOutputStream(doc, "wt") ?: throw IOException("Could not open temporary document")
            stream.use { sink -> source.inputStream().use { it.copyTo(sink, RecordingCopy.BUFFER_SIZE) } }
        }
        if (bytes != source.length()) throw IOException("Temporary document is incomplete")
    }
}
