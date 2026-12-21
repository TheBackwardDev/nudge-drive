package com.nudge.drive.data

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.nudge.drive.NudgeApp
import com.nudge.drive.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** One phone photo/video waiting for, or done with, its trip to Google Photos. */
@Serializable
data class PhotoQueueItem(
    val key: String,
    val uri: String,
    val name: String,
    val size: Long,
    val mime: String,
    val takenMs: Long = 0,
    /** pending → done (Google Photos has it) → deleted (removed from the phone); or failed. */
    val state: String = PENDING,
    val error: String? = null,
    /** Google's resumable upload session, so a dropped upload continues where it stopped. */
    val uploadUrl: String? = null,
) {
    companion object { const val PENDING = "pending"; const val DONE = "done"; const val FAILED = "failed"; const val DELETED = "deleted" }
}

/** The phone's side of one "Send to Google Photos" album. */
@Serializable
data class PhotoQueueAlbum(
    val albumId: String,
    val name: String,
    val email: String,
    val productUrl: String? = null,
    val wifiOnly: Boolean = false,
    val paused: Boolean = false,
    /** Why uploading stopped by itself (permission taken away, account disconnected…). */
    val stoppedReason: String? = null,
    val items: List<PhotoQueueItem> = emptyList(),
    val createdMs: Long = System.currentTimeMillis(),
) {
    val pending get() = items.count { it.state == PhotoQueueItem.PENDING }
    val done get() = items.count { it.state == PhotoQueueItem.DONE || it.state == PhotoQueueItem.DELETED }
    val failed get() = items.count { it.state == PhotoQueueItem.FAILED }
    /** Safely in Google Photos and still on the phone. */
    val onPhone get() = items.filter { it.state == PhotoQueueItem.DONE }
    val totalBytes get() = items.sumOf { it.size }
    val doneBytes get() = items.filter { it.state == PhotoQueueItem.DONE || it.state == PhotoQueueItem.DELETED }.sumOf { it.size }
}

data class PhotoUploadProgress(val albumId: String, val fileName: String, val fileBytesDone: Long, val fileBytes: Long)

/**
 * Uploads phone photos/videos straight to Google Photos (not through the Nudge server), in the
 * background, one file at a time, with resumable uploads. A file only counts as done once the server
 * has put it into the album in Google Photos, and only done files are ever offered for deletion.
 */
class PhotoUploads(private val context: Context, private val repo: Repository, private val notices: NotificationCenter) {
    private val file = File(context.filesDir, "photo-uploads.json")
    private val writeLock = Any()
    private val runLock = Mutex()
    private val serializer = ListSerializer(PhotoQueueAlbum.serializer())

    private val _albums = MutableStateFlow(load())
    val albums: StateFlow<List<PhotoQueueAlbum>> = _albums.asStateFlow()
    private val _progress = MutableStateFlow<PhotoUploadProgress?>(null)
    val progress: StateFlow<PhotoUploadProgress?> = _progress.asStateFlow()

    private val http = OkHttpClient.Builder().dns(SecureDns)
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(2, TimeUnit.MINUTES).writeTimeout(2, TimeUnit.MINUTES)
        .build()

    private fun load(): List<PhotoQueueAlbum> =
        runCatching { AppJson.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList())
            // An upload cut off by the app closing is simply pending again.
            .map { a -> a.copy(items = a.items.map { if (it.state == "uploading") it.copy(state = PhotoQueueItem.PENDING) else it }) }

    private fun update(f: (List<PhotoQueueAlbum>) -> List<PhotoQueueAlbum>) = synchronized(writeLock) {
        val next = f(_albums.value)
        _albums.value = next
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(AppJson.encodeToString(serializer, next))
            tmp.renameTo(file) || run { file.delete(); tmp.renameTo(file) }
        }
    }

    private fun updateAlbum(id: String, f: (PhotoQueueAlbum) -> PhotoQueueAlbum) = update { l -> l.map { if (it.albumId == id) f(it) else it } }
    private fun updateItem(albumId: String, key: String, f: (PhotoQueueItem) -> PhotoQueueItem) =
        updateAlbum(albumId) { a -> a.copy(items = a.items.map { if (it.key == key) f(it) else it }) }

    /** Queue [items] for [album] (new or existing) and start uploading. Files already queued are skipped. */
    fun add(album: PhotoAlbum, items: List<DeviceMediaItem>, wifiOnly: Boolean) {
        val fresh = items.filter { it.size > 0 }.map { PhotoQueueItem(it.key, it.uri.toString(), it.name, it.size, it.mime, it.takenMs) }
        update { list ->
            val existing = list.firstOrNull { it.albumId == album.id }
            if (existing == null) listOf(PhotoQueueAlbum(album.id, album.name, album.email, album.productUrl, wifiOnly, items = fresh)) + list
            else list.map { a ->
                if (a.albumId != album.id) a
                else a.copy(wifiOnly = wifiOnly, paused = false, stoppedReason = null, items = a.items + fresh.filter { n -> a.items.none { it.key == n.key } })
            }
        }
        start()
    }

    fun setPaused(albumId: String, paused: Boolean) {
        updateAlbum(albumId) { it.copy(paused = paused, stoppedReason = null) }
        if (!paused) start()
    }

    fun retryFailed(albumId: String) {
        updateAlbum(albumId) { a -> a.copy(paused = false, stoppedReason = null, items = a.items.map { if (it.state == PhotoQueueItem.FAILED) it.copy(state = PhotoQueueItem.PENDING, error = null) else it }) }
        start()
    }

    fun rename(albumId: String, name: String) = updateAlbum(albumId) { it.copy(name = name) }

    /** Forget the phone-side list of this album (the album stays in Google Photos). */
    fun forget(albumId: String) = update { l -> l.filterNot { it.albumId == albumId } }

    fun reset() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        WorkManager.getInstance(context).cancelUniqueWork(WORK_WIFI)
        update { emptyList() }
    }

    /** Starts the background uploads: one worker for "any network", one that waits for Wi-Fi. */
    fun start() {
        val active = _albums.value.filter { !it.paused && it.pending > 0 }
        val wm = WorkManager.getInstance(context)
        fun enqueue(name: String, network: NetworkType) {
            val req = OneTimeWorkRequestBuilder<PhotoUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, req)
        }
        if (active.any { !it.wifiOnly }) enqueue(WORK, NetworkType.CONNECTED)
        if (active.any { it.wifiOnly }) enqueue(WORK_WIFI, NetworkType.UNMETERED)
    }

    private fun metered(): Boolean =
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered

    private class Pass(val token: String, val expiresMs: Long)
    private val passes = HashMap<String, Pass>()

    private suspend fun passFor(albumId: String, renew: Boolean = false): String {
        val cached = passes[albumId]
        if (!renew && cached != null && cached.expiresMs - System.currentTimeMillis() > 5 * 60_000) return cached.token
        val p = repo.photoUploadPass(albumId)
        val exp = runCatching { Instant.parse(p.expiresAt).toEpochMilli() }.getOrDefault(System.currentTimeMillis() + 30 * 60_000)
        passes[albumId] = Pass(p.accessToken, exp)
        return p.accessToken
    }

    /**
     * Uploads every pending file. Returns normally when nothing is left (or only Wi-Fi-only albums on
     * mobile data); throws IOException when the network dropped, so the worker tries again later.
     */
    suspend fun run(onStep: suspend (done: Int, total: Int, name: String) -> Unit) = runLock.withLock {
        var uploadedNow = 0
        val finishedAlbums = mutableSetOf<String>()
        while (true) {
            val isMetered = metered()
            val album = _albums.value.firstOrNull { !it.paused && it.pending > 0 && (!it.wifiOnly || !isMetered) } ?: break
            val item = album.items.first { it.state == PhotoQueueItem.PENDING }
            val all = _albums.value.filter { !it.paused }
            onStep(all.sumOf { it.done }, all.sumOf { it.items.size - it.failed }, item.name)
            try {
                uploadOne(album, item)
                uploadedNow++
            } finally {
                _progress.value = null
            }
            _albums.value.firstOrNull { it.albumId == album.albumId }?.takeIf { it.pending == 0 }?.let { finishedAlbums += it.albumId }
        }
        for (id in finishedAlbums) {
            val a = _albums.value.firstOrNull { it.albumId == id } ?: continue
            val freeable = a.onPhone.sumOf { it.size }
            notices.post(
                NoticeType.Upload, "“${a.name}” is in Google Photos",
                "${a.done} files uploaded to ${a.email}" + (if (a.failed > 0) ", ${a.failed} failed" else "") +
                    (if (freeable > 0) ". Open it to free up ${com.nudge.drive.util.formatBytes(freeable)} on this phone." else "."),
                route = com.nudge.drive.ui.nav.Routes.Photos,
            )
        }
        uploadedNow
    }

    private suspend fun uploadOne(album: PhotoQueueAlbum, item: PhotoQueueItem) {
        try {
            val uploadToken = try {
                sendBytes(album.albumId, item, passFor(album.albumId))
            } catch (e: GoogleAuthExpired) {
                sendBytes(album.albumId, item.copy(uploadUrl = null), passFor(album.albumId, renew = true))
            }
            val takenAt = if (item.takenMs > 0) Instant.ofEpochMilli(item.takenMs).toString() else null
            val result = repo.addPhotoItems(album.albumId, listOf(jsonOf(
                "uploadToken" to uploadToken, "fileName" to item.name, "sizeBytes" to item.size.toString(),
                "mimeType" to item.mime, "takenAt" to takenAt, "deviceKey" to item.key,
            ))).firstOrNull()
            if (result?.ok == true) updateItem(album.albumId, item.key) { it.copy(state = PhotoQueueItem.DONE, error = null, uploadUrl = null) }
            else updateItem(album.albumId, item.key) { it.copy(state = PhotoQueueItem.FAILED, error = result?.error ?: "Google Photos did not accept this file.", uploadUrl = null) }
        } catch (e: ApiException) {
            when (e.code) {
                "PHOTOS_UPLOAD_ACCESS_NEEDED", "ACCOUNT_DISCONNECTED", "NOT_FOUND" ->
                    // Every other file would fail the same way: stop this album and say why.
                    updateAlbum(album.albumId) { it.copy(paused = true, stoppedReason = e.friendly) }
                else -> if (e.status >= 500 || e.status == 429) throw IOException(e.friendly, e)
                else updateItem(album.albumId, item.key) { it.copy(state = PhotoQueueItem.FAILED, error = e.friendly, uploadUrl = null) }
            }
        } catch (e: FileNotFoundException) {
            updateItem(album.albumId, item.key) { it.copy(state = PhotoQueueItem.FAILED, error = "This file is no longer on the phone.", uploadUrl = null) }
        } catch (e: SecurityException) {
            updateItem(album.albumId, item.key) { it.copy(state = PhotoQueueItem.FAILED, error = "Nudge can't read this file any more.", uploadUrl = null) }
        } catch (e: GoogleRejected) {
            updateItem(album.albumId, item.key) { it.copy(state = PhotoQueueItem.FAILED, error = e.message, uploadUrl = null) }
        }
    }

    private class GoogleAuthExpired : IOException("Google upload pass expired")
    private class GoogleRejected(message: String) : Exception(message)

    /** Google's resumable upload: start a session, send 8 MB pieces, the last one returns the upload token. */
    private suspend fun sendBytes(albumId: String, item: PhotoQueueItem, token: String): String = withContext(Dispatchers.IO) {
        val uri = Uri.parse(item.uri)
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
                if (!r.isSuccessful) throw IOException("Google Photos upload didn't start (${r.code})")
                url = r.header("X-Goog-Upload-URL") ?: throw IOException("Google Photos gave no upload address")
                r.header("X-Goog-Upload-Chunk-Granularity")?.toLongOrNull()?.takeIf { it > 0 }?.let { granularity = it }
            }
            offset = 0
            updateItem(albumId, item.key) { it.copy(uploadUrl = url) }
        }

        val chunk = ((8L * 1024 * 1024) / granularity).coerceAtLeast(1) * granularity
        val buffer = ByteArray(chunk.toInt())
        val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException(item.uri)
        input.use { stream ->
            var skipped = 0L
            while (skipped < offset) {
                val s = stream.skip(offset - skipped)
                if (s <= 0) { if (stream.read() == -1) break else skipped += 1 } else skipped += s
            }
            while (true) {
                var n = 0
                while (n < buffer.size) { val r = stream.read(buffer, n, buffer.size - n); if (r < 0) break; n += r }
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
                            updateItem(albumId, item.key) { it.copy(uploadUrl = null) }
                            throw GoogleRejected("Google Photos refused this file (${r.code}).")
                        }
                        !r.isSuccessful -> throw IOException("Upload interrupted (${r.code})")
                        last -> r.body?.string()?.trim().orEmpty()
                        else -> null
                    }
                }
                offset += n
                _progress.value = PhotoUploadProgress(albumId, item.name, offset.coerceAtMost(item.size), item.size)
                if (last) {
                    if (result.isNullOrBlank()) throw IOException("Google Photos sent no upload token")
                    return@withContext result
                }
            }
            throw IOException("unreachable")
        }
    }

    // ---- Free up the phone ----

    /** Done files of [albumId] that are still on the phone, unchanged since they were uploaded. */
    suspend fun deletable(albumId: String): List<PhotoQueueItem> = withContext(Dispatchers.IO) {
        val a = _albums.value.firstOrNull { it.albumId == albumId } ?: return@withContext emptyList()
        a.onPhone.filter { item ->
            runCatching {
                context.contentResolver.query(Uri.parse(item.uri), arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                    c.moveToFirst() && c.getLong(0) == item.size
                } ?: false
            }.getOrDefault(false).also { exists ->
                // Already gone from the phone (deleted elsewhere): show it as freed.
                if (!exists) updateItem(albumId, item.key) { it.copy(state = PhotoQueueItem.DELETED) }
            }
        }
    }

    /** Android 11+: the system's own "Allow Nudge to delete N items?" sheet. Null on older phones. */
    fun deleteRequest(items: List<PhotoQueueItem>): PendingIntent? =
        if (Build.VERSION.SDK_INT >= 30 && items.isNotEmpty()) MediaStore.createDeleteRequest(context.contentResolver, items.map { Uri.parse(it.uri) }) else null

    /** Older phones: delete directly. Returns how many were deleted. */
    suspend fun deleteDirectly(albumId: String, items: List<PhotoQueueItem>): Int = withContext(Dispatchers.IO) {
        val resolver: ContentResolver = context.contentResolver
        val gone = items.filter { runCatching { resolver.delete(Uri.parse(it.uri), null, null) > 0 }.getOrDefault(false) }
        markDeleted(albumId, gone.map { it.key })
        gone.size
    }

    fun markDeleted(albumId: String, keys: Collection<String>) {
        val set = keys.toSet()
        updateAlbum(albumId) { a -> a.copy(items = a.items.map { if (it.key in set && it.state == PhotoQueueItem.DONE) it.copy(state = PhotoQueueItem.DELETED) else it }) }
    }

    companion object {
        const val WORK = "photo-uploads"
        const val WORK_WIFI = "photo-uploads-wifi"
    }
}

class PhotoUploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private fun info(text: String, done: Int, total: Int): ForegroundInfo {
        val n = NotificationCompat.Builder(applicationContext, NotificationCenter.CH_TRANSFERS)
            .setSmallIcon(R.drawable.ic_stat_nudge).setColor(0xFF8B72F5.toInt())
            .setContentTitle("Sending to Google Photos").setContentText(text)
            .setProgress(total.coerceAtLeast(1), done, total == 0)
            .setOngoing(true).setSilent(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(5252, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(5252, n)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = info("Getting ready…", 0, 0)

    override suspend fun doWork(): Result {
        val c = (applicationContext as NudgeApp).container
        c.session.load()
        if (c.session.refreshToken == null) return Result.success()
        runCatching { setForeground(info("Getting ready…", 0, 0)) }
        return try {
            c.photoUploads.run { done, total, name -> runCatching { setForeground(info("${done + 1} of $total · $name", done, total)) } }
            // Albums waiting for Wi-Fi get their own worker that starts once Wi-Fi is there.
            c.photoUploads.start()
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.retry()
        }
    }
}
