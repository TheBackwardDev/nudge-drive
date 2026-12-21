package com.nudge.drive.desktop.data

import com.nudge.drive.data.ApiException
import com.nudge.drive.data.AppJson
import com.nudge.drive.data.PhotoAlbum
import com.nudge.drive.data.Repository
import com.nudge.drive.data.SecureDns
import com.nudge.drive.data.jsonOf
import com.nudge.drive.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.awt.Desktop
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.util.concurrent.TimeUnit

/** One photo/video on this computer waiting for, or done with, its trip to Google Photos. */
@Serializable
data class PcPhotoItem(
    /** Absolute path: also the item's key within its album. */
    val path: String,
    val name: String,
    val size: Long,
    /** File's modified time when queued: a changed file is never moved to the Recycle Bin. */
    val modifiedMs: Long,
    val mime: String,
    val takenMs: Long = 0,
    /** pending → done (Google Photos has it) → deleted (moved to the Recycle Bin / Trash); or failed. */
    val state: String = PENDING,
    val error: String? = null,
    /** Google's resumable upload session, so a dropped upload continues where it stopped. */
    val uploadUrl: String? = null,
) {
    companion object { const val PENDING = "pending"; const val DONE = "done"; const val FAILED = "failed"; const val DELETED = "deleted" }
}

/** This computer's side of one "Send to Google Photos" album. */
@Serializable
data class PcPhotoAlbum(
    val albumId: String,
    val name: String,
    val email: String,
    val productUrl: String? = null,
    val paused: Boolean = false,
    /** Why uploading stopped by itself (permission taken away, account disconnected…). */
    val stoppedReason: String? = null,
    val items: List<PcPhotoItem> = emptyList(),
    val createdMs: Long = System.currentTimeMillis(),
) {
    val pending get() = items.count { it.state == PcPhotoItem.PENDING }
    val done get() = items.count { it.state == PcPhotoItem.DONE || it.state == PcPhotoItem.DELETED }
    val failed get() = items.count { it.state == PcPhotoItem.FAILED }
    /** Safely in Google Photos and still on this computer. */
    val onComputer get() = items.filter { it.state == PcPhotoItem.DONE }
    val totalBytes get() = items.sumOf { it.size }
    val doneBytes get() = items.filter { it.state == PcPhotoItem.DONE || it.state == PcPhotoItem.DELETED }.sumOf { it.size }
}

data class PcPhotoProgress(val albumId: String, val fileName: String, val fileBytesDone: Long, val fileBytes: Long)

/**
 * Uploads photos/videos from this computer straight to Google Photos (not through the Nudge server),
 * one file at a time, with Google's resumable uploads. A file only counts as done once the server has
 * put it into the album, and only done, unchanged files are ever offered for the Recycle Bin.
 * Each signed-in user has their own queue file, so a shared PC never uploads into the wrong account.
 */
class DesktopPhotoUploads(private val repo: Repository, private val inbox: Inbox, private val scope: CoroutineScope) {
    private val writeLock = Any()
    private val serializer = ListSerializer(PcPhotoAlbum.serializer())
    private var file: File? = null
    private var job: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val _albums = MutableStateFlow<List<PcPhotoAlbum>>(emptyList())
    val albums: StateFlow<List<PcPhotoAlbum>> = _albums.asStateFlow()
    private val _progress = MutableStateFlow<PcPhotoProgress?>(null)
    val progress: StateFlow<PcPhotoProgress?> = _progress.asStateFlow()

    private val http = OkHttpClient.Builder().dns(SecureDns)
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(2, TimeUnit.MINUTES).writeTimeout(2, TimeUnit.MINUTES)
        .build()

    /** Loads [userId]'s queue and carries on uploading it; null (signed out) stops everything. */
    @Synchronized
    fun switchUser(userId: String?) {
        job?.cancel(); job = null
        _progress.value = null
        passes.clear()
        synchronized(writeLock) {
            val f = userId?.let { File(Platform.dataDir, "photo-uploads-${it.filter { c -> c.isLetterOrDigit() || c == '-' }}.json") }
            file = f
            _albums.value = f?.let { load(it) } ?: emptyList()
        }
        if (userId != null) start()
    }

    private fun load(f: File): List<PcPhotoAlbum> =
        runCatching { AppJson.decodeFromString(serializer, f.readText()) }.getOrDefault(emptyList())

    private fun update(f: (List<PcPhotoAlbum>) -> List<PcPhotoAlbum>) {
        synchronized(writeLock) {
            val next = f(_albums.value)
            _albums.value = next
            val target = file ?: return
            runCatching {
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(AppJson.encodeToString(serializer, next))
                Platform.ownerOnly(tmp)
                tmp.renameTo(target) || run { target.delete(); tmp.renameTo(target) }
            }
        }
    }

    private fun updateAlbum(id: String, f: (PcPhotoAlbum) -> PcPhotoAlbum) = update { l -> l.map { if (it.albumId == id) f(it) else it } }
    private fun updateItem(albumId: String, path: String, f: (PcPhotoItem) -> PcPhotoItem) =
        updateAlbum(albumId) { a -> a.copy(items = a.items.map { if (it.path == path) f(it) else it }) }

    /** Queue [files] for [album] (new or existing) and start uploading. Files already queued are skipped. */
    suspend fun add(album: PhotoAlbum, files: List<File>) {
        val fresh = withContext(Dispatchers.IO) {
            files.filter { it.isFile && it.length() > 0 }.distinctBy { it.absolutePath }.map { f ->
                val mime = mimeOf(f) ?: "application/octet-stream"
                PcPhotoItem(
                    path = f.absolutePath, name = f.name, size = f.length(), modifiedMs = f.lastModified(), mime = mime,
                    takenMs = runCatching { DesktopTransfers.takenAt(f, mime)?.toEpochMilli() }.getOrNull() ?: 0L,
                )
            }.sortedBy { it.takenMs }
        }
        update { list ->
            val existing = list.firstOrNull { it.albumId == album.id }
            if (existing == null) listOf(PcPhotoAlbum(album.id, album.name, album.email, album.productUrl, items = fresh)) + list
            else list.map { a ->
                if (a.albumId != album.id) a
                else a.copy(paused = false, stoppedReason = null, items = a.items + fresh.filter { n -> a.items.none { it.path == n.path } })
            }
        }
        start()
    }

    fun setPaused(albumId: String, paused: Boolean) {
        updateAlbum(albumId) { it.copy(paused = paused, stoppedReason = null) }
        if (!paused) start()
    }

    fun retryFailed(albumId: String) {
        updateAlbum(albumId) { a -> a.copy(paused = false, stoppedReason = null, items = a.items.map { if (it.state == PcPhotoItem.FAILED) it.copy(state = PcPhotoItem.PENDING, error = null) else it }) }
        start()
    }

    /** Forget this computer's list for the album (the album stays in Google Photos). */
    fun rename(albumId: String, name: String) = updateAlbum(albumId) { it.copy(name = name) }

    fun forget(albumId: String) { update { l -> l.filterNot { it.albumId == albumId } } }

    /** Starts the upload loop if it isn't running; wakes it if it's waiting to retry. */
    @Synchronized
    fun start() {
        if (file == null) return
        if (job?.isActive == true) { wake.trySend(Unit); return }
        job = scope.launch(Dispatchers.IO) { loop() }
    }

    private class Pass(val token: String, val expiresMs: Long)
    private val passes = java.util.concurrent.ConcurrentHashMap<String, Pass>()

    private suspend fun passFor(albumId: String, renew: Boolean = false): String {
        val cached = passes[albumId]
        if (!renew && cached != null && cached.expiresMs - System.currentTimeMillis() > 5 * 60_000) return cached.token
        val p = repo.photoUploadPass(albumId)
        val exp = runCatching { Instant.parse(p.expiresAt).toEpochMilli() }.getOrDefault(System.currentTimeMillis() + 30 * 60_000)
        passes[albumId] = Pass(p.accessToken, exp)
        return p.accessToken
    }

    /** Uploads every pending file; when the network drops, waits (1 → 10 min, or until woken) and carries on. */
    private suspend fun loop() {
        var backoffMs = 60_000L
        val finished = mutableSetOf<String>()
        val me = currentCoroutineContext()[Job]
        while (true) {
            // Stopped (signed out / another user) while a request was still finishing.
            if (me?.isActive == false) return
            // Nothing left: let start() launch a fresh loop for files added from now on.
            val album = synchronized(this) {
                _albums.value.firstOrNull { !it.paused && it.pending > 0 } ?: run { if (job === me) job = null; null }
            } ?: break
            val item = album.items.first { it.state == PcPhotoItem.PENDING }
            try {
                uploadOne(album, item)
                backoffMs = 60_000L
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                _progress.value = null
                withTimeoutOrNull(backoffMs) { wake.receive() }
                backoffMs = (backoffMs * 2).coerceAtMost(10 * 60_000L)
                continue
            } finally {
                _progress.value = null
            }
            _albums.value.firstOrNull { it.albumId == album.albumId }?.takeIf { it.pending == 0 }?.let { finished += it.albumId }
        }
        for (id in finished) {
            val a = _albums.value.firstOrNull { it.albumId == id } ?: continue
            val freeable = a.onComputer.sumOf { it.size }
            inbox.post(
                "“${a.name}” is in Google Photos",
                "${a.done} files uploaded to ${a.email}" + (if (a.failed > 0) ", ${a.failed} failed" else "") +
                    (if (freeable > 0) ". Open it to free up ${formatBytes(freeable)} on this computer." else "."),
                NoticeRoute.GooglePhotos, type = NoticeType.Upload,
            )
        }
    }

    private suspend fun uploadOne(album: PcPhotoAlbum, item: PcPhotoItem) {
        try {
            val uploadToken = try {
                sendBytes(album.albumId, item, passFor(album.albumId))
            } catch (e: GoogleAuthExpired) {
                sendBytes(album.albumId, item.copy(uploadUrl = null), passFor(album.albumId, renew = true))
            }
            val takenAt = if (item.takenMs > 0) Instant.ofEpochMilli(item.takenMs).toString() else null
            val result = repo.addPhotoItems(album.albumId, listOf(jsonOf(
                "uploadToken" to uploadToken, "fileName" to item.name, "sizeBytes" to item.size.toString(),
                "mimeType" to item.mime, "takenAt" to takenAt, "deviceKey" to item.path,
            ))).firstOrNull()
            if (result?.ok == true) updateItem(album.albumId, item.path) { it.copy(state = PcPhotoItem.DONE, error = null, uploadUrl = null) }
            else updateItem(album.albumId, item.path) { it.copy(state = PcPhotoItem.FAILED, error = result?.error ?: "Google Photos did not accept this file.", uploadUrl = null) }
        } catch (e: ApiException) {
            when {
                e.code == "PHOTOS_UPLOAD_ACCESS_NEEDED" || e.code == "ACCOUNT_DISCONNECTED" || e.code == "NOT_FOUND" ->
                    // Every other file would fail the same way: stop this album and say why.
                    updateAlbum(album.albumId) { it.copy(paused = true, stoppedReason = e.friendly) }
                e.status == 0 || e.status >= 500 || e.status == 429 || e.status == 401 -> throw IOException(e.friendly, e)
                else -> updateItem(album.albumId, item.path) { it.copy(state = PcPhotoItem.FAILED, error = e.friendly, uploadUrl = null) }
            }
        } catch (e: FileNotFoundException) {
            updateItem(album.albumId, item.path) { it.copy(state = PcPhotoItem.FAILED, error = "This file is no longer on this computer.", uploadUrl = null) }
        } catch (e: SecurityException) {
            updateItem(album.albumId, item.path) { it.copy(state = PcPhotoItem.FAILED, error = "Nudge can't read this file.", uploadUrl = null) }
        } catch (e: FileChanged) {
            updateItem(album.albumId, item.path) { it.copy(state = PcPhotoItem.FAILED, error = e.message, uploadUrl = null) }
        } catch (e: GoogleRejected) {
            updateItem(album.albumId, item.path) { it.copy(state = PcPhotoItem.FAILED, error = e.message, uploadUrl = null) }
        }
    }

    private class GoogleAuthExpired : IOException("Google upload pass expired")
    private class GoogleRejected(message: String) : Exception(message)
    private class FileChanged : Exception("This file changed after it was added. Add it again.")

    /** Google's resumable upload: start a session, send 8 MB pieces, the last one returns the upload token. */
    private suspend fun sendBytes(albumId: String, item: PcPhotoItem, token: String): String = withContext(Dispatchers.IO) {
        val source = File(item.path)
        if (!source.isFile) throw FileNotFoundException(item.path)
        if (source.length() != item.size) throw FileChanged()
        var url = item.uploadUrl
        var offset = 0L
        var granularity = 256L * 1024

        if (url != null) {
            // Continue an earlier session: ask Google how much it already has.
            val q = Request.Builder().url(url).header("Authorization", "Bearer $token")
                .header("X-Goog-Upload-Command", "query").post(ByteArray(0).toRequestBody()).build()
            http.newCall(q).execute().use { r ->
                if (r.isSuccessful && r.header("X-Goog-Upload-Status") == "active") offset = r.header("X-Goog-Upload-Size-Received")?.toLongOrNull() ?: 0L
                else url = null
            }
        }
        if (url == null) {
            val start = Request.Builder().url("https://photoslibrary.googleapis.com/v1/uploads")
                .header("Authorization", "Bearer $token")
                .header("X-Goog-Upload-Command", "start")
                .header("X-Goog-Upload-Content-Type", item.mime)
                .header("X-Goog-Upload-Protocol", "resumable")
                .header("X-Goog-Upload-Raw-Size", item.size.toString())
                .post(ByteArray(0).toRequestBody()).build()
            http.newCall(start).execute().use { r ->
                if (r.code == 401) throw GoogleAuthExpired()
                if (r.code == 403) throw ApiException(403, "PHOTOS_UPLOAD_ACCESS_NEEDED", "Nudge no longer has permission to add photos to this Google account. Allow it again.")
                if (r.code in 400..499 && r.code != 408 && r.code != 429) throw GoogleRejected("Google Photos refused this file (${r.code}).")
                if (!r.isSuccessful) throw IOException("Google Photos upload didn't start (${r.code})")
                url = r.header("X-Goog-Upload-URL") ?: throw IOException("Google Photos gave no upload address")
                r.header("X-Goog-Upload-Chunk-Granularity")?.toLongOrNull()?.takeIf { it > 0 }?.let { granularity = it }
            }
            offset = 0
            updateItem(albumId, item.path) { it.copy(uploadUrl = url) }
        }

        val chunk = ((8L * 1024 * 1024) / granularity).coerceAtLeast(1) * granularity
        val buffer = ByteArray(chunk.toInt())
        RandomAccessFile(source, "r").use { raf ->
            raf.seek(offset.coerceIn(0L, item.size))
            while (true) {
                var n = 0
                while (n < buffer.size) { val r = raf.read(buffer, n, buffer.size - n); if (r < 0) break; n += r }
                val last = n < buffer.size || offset + n >= item.size
                val body = buffer.copyOf(n).toRequestBody(item.mime.toMediaTypeOrNull())
                val req = Request.Builder().url(url!!).header("Authorization", "Bearer $token")
                    .header("X-Goog-Upload-Command", if (last) "upload, finalize" else "upload")
                    .header("X-Goog-Upload-Offset", offset.toString())
                    .post(body).build()
                val result = http.newCall(req).execute().use { r ->
                    when {
                        r.code == 401 -> throw GoogleAuthExpired()
                        r.code in 400..499 && r.code != 408 && r.code != 429 -> {
                            updateItem(albumId, item.path) { it.copy(uploadUrl = null) }
                            throw GoogleRejected("Google Photos refused this file (${r.code}).")
                        }
                        !r.isSuccessful -> throw IOException("Upload interrupted (${r.code})")
                        last -> r.body?.string()?.trim().orEmpty()
                        else -> null
                    }
                }
                offset += n
                _progress.value = PcPhotoProgress(albumId, item.name, offset.coerceAtMost(item.size), item.size)
                if (last) {
                    if (result.isNullOrBlank()) throw IOException("Google Photos sent no upload token")
                    return@withContext result
                }
            }
            throw IOException("unreachable")
        }
    }

    // ---- Free up this computer ----

    /** Whether this OS can move files to the Recycle Bin / Trash (never deleted outright). */
    val canTrash: Boolean by lazy {
        runCatching { Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH) }.getOrDefault(false) ||
            runCatching { com.sun.jna.platform.FileUtils.getInstance().hasTrash() }.getOrDefault(false)
    }

    /** Done files of [albumId] still on this computer and unchanged since they were uploaded. */
    suspend fun deletable(albumId: String): List<PcPhotoItem> = withContext(Dispatchers.IO) {
        val a = _albums.value.firstOrNull { it.albumId == albumId } ?: return@withContext emptyList()
        val gone = mutableListOf<String>()
        val ok = a.onComputer.filter { item ->
            val f = File(item.path)
            when {
                !f.exists() -> { gone += item.path; false }
                else -> f.isFile && f.length() == item.size && f.lastModified() == item.modifiedMs
            }
        }
        // Already gone (deleted or moved elsewhere): show it as freed.
        if (gone.isNotEmpty()) markDeleted(albumId, gone)
        ok
    }

    /** Moves [items] to the Recycle Bin / Trash. Returns how many were moved. */
    suspend fun moveToTrash(albumId: String, items: List<PcPhotoItem>): Int = withContext(Dispatchers.IO) {
        val moved = items.filter { item -> trash(File(item.path)) }
        markDeleted(albumId, moved.map { it.path })
        moved.size
    }

    private fun trash(f: File): Boolean {
        val awt = runCatching {
            Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH) && Desktop.getDesktop().moveToTrash(f)
        }.getOrDefault(false)
        if (awt) return true
        return runCatching {
            val fu = com.sun.jna.platform.FileUtils.getInstance()
            if (!fu.hasTrash()) return false
            fu.moveToTrash(f)
            !f.exists()
        }.getOrDefault(false)
    }

    private fun markDeleted(albumId: String, paths: Collection<String>) {
        val set = paths.toSet()
        updateAlbum(albumId) { a -> a.copy(items = a.items.map { if (it.path in set && it.state == PcPhotoItem.DONE) it.copy(state = PcPhotoItem.DELETED) else it }) }
    }

    companion object {
        private val mimes = mapOf(
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "jfif" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
            "webp" to "image/webp", "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif", "bmp" to "image/bmp",
            "tif" to "image/tiff", "tiff" to "image/tiff", "ico" to "image/x-icon",
            "dng" to "image/x-adobe-dng", "cr2" to "image/x-canon-cr2", "cr3" to "image/x-canon-cr3", "nef" to "image/x-nikon-nef",
            "arw" to "image/x-sony-arw", "orf" to "image/x-olympus-orf", "rw2" to "image/x-panasonic-rw2", "raf" to "image/x-fuji-raf",
            "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mov" to "video/quicktime", "avi" to "video/x-msvideo",
            "mkv" to "video/x-matroska", "webm" to "video/webm", "3gp" to "video/3gpp", "3g2" to "video/3gpp2",
            "wmv" to "video/x-ms-wmv", "asf" to "video/x-ms-asf", "mpg" to "video/mpeg", "mpeg" to "video/mpeg",
            "mts" to "video/mp2t", "m2ts" to "video/mp2t", "m2t" to "video/mp2t", "divx" to "video/divx", "mod" to "video/mpeg", "tod" to "video/mpeg",
        )

        /** Photo or video MIME type by extension; null when Google Photos wouldn't take the file. */
        fun mimeOf(f: File): String? = mimes[f.extension.lowercase()]

        fun isMedia(f: File): Boolean = f.isFile && !f.isHidden && !f.name.startsWith(".") && mimeOf(f) != null

        /** Every photo/video under [dir] (sub-folders too), skipping hidden folders. */
        fun mediaIn(dir: File, limit: Int = 50_000): List<File> =
            dir.walkTopDown().onEnter { it == dir || (!it.isHidden && !it.name.startsWith(".")) }
                .filter { isMedia(it) }.take(limit).toList()
    }
}
