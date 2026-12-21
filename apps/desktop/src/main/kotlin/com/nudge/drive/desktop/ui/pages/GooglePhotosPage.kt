package com.nudge.drive.desktop.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Circle
import com.composables.icons.lucide.CircleDot
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.FilePlus
import com.composables.icons.lucide.FolderPlus
import com.composables.icons.lucide.Images
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.PencilLine
import com.composables.icons.lucide.Monitor
import com.composables.icons.lucide.Pause
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.RotateCcw
import com.composables.icons.lucide.Trash2
import com.composables.icons.lucide.X
import com.nudge.drive.data.ApiException
import com.nudge.drive.data.PhotoAccount
import com.nudge.drive.data.PhotoAlbum
import com.nudge.drive.data.PhotoAlbumsResponse
import com.nudge.drive.desktop.AppState
import com.nudge.drive.desktop.data.DesktopPhotoUploads
import com.nudge.drive.desktop.data.PcPhotoAlbum
import com.nudge.drive.desktop.data.PcPhotoItem
import com.nudge.drive.desktop.data.PcPhotoProgress
import com.nudge.drive.desktop.data.Platform
import com.nudge.drive.desktop.ui.ContextMenuBox
import com.nudge.drive.desktop.ui.MenuEntry
import com.nudge.drive.desktop.ui.MoreButton
import com.nudge.drive.desktop.ui.NudgeDialog
import com.nudge.drive.desktop.ui.PageHeader
import com.nudge.drive.desktop.ui.ToolButton
import com.nudge.drive.desktop.ui.pickFiles
import com.nudge.drive.desktop.ui.pickFolder
import com.nudge.drive.desktop.ui.rememberContextMenu
import com.nudge.drive.ui.components.ConfirmDialog
import com.nudge.drive.ui.components.TextInputDialog
import com.nudge.drive.ui.components.EmptyState
import com.nudge.drive.ui.components.GlassCard
import com.nudge.drive.ui.components.PillField
import com.nudge.drive.ui.components.PrimaryButton
import com.nudge.drive.ui.components.SecondaryButton
import com.nudge.drive.ui.components.Shimmer
import com.nudge.drive.ui.components.bounceClick
import com.nudge.drive.ui.theme.Nd
import com.nudge.drive.ui.theme.Sora
import com.nudge.drive.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private fun Throwable.msg() = (this as? ApiException)?.friendly ?: message ?: "Something went wrong"

/** runCatching for suspend calls: a cancelled coroutine stays cancelled instead of turning into an error. */
private inline fun <T> attempt(block: () -> T): Result<T> =
    try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }

private val binName get() = if (Platform.isWindows) "Recycle Bin" else "Trash"

/** Google asks for "add to Google Photos" in the browser; [then] carries on once it's allowed. */
/** [rename] = also wait for the "rename albums Nudge made" permission. */
private data class AwaitingGrant(val accountId: String, val email: String, val then: (() -> Unit)?, val rename: Boolean = false)

/** Photos & videos picked on this computer: only those Google Photos takes. */
private fun mediaOnly(files: List<File>): Pair<List<File>, Int> {
    val media = files.filter { DesktopPhotoUploads.isMedia(it) }
    return media to (files.size - media.size)
}

/**
 * Send to Google Photos: albums made in one Google account's Google Photos, filled with photos and
 * videos from this computer, which can then go to the Recycle Bin / Trash to free up the disk.
 */
@Composable
fun GooglePhotosPage(app: AppState) {
    val scope = rememberCoroutineScope()
    val queue by app.photoUploads.albums.collectAsState()
    val progress by app.photoUploads.progress.collectAsState()
    var data by remember { mutableStateOf<PhotoAlbumsResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var setupOpen by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var awaiting by remember { mutableStateOf<AwaitingGrant?>(null) }
    var confirmForget by remember { mutableStateOf<PhotoAlbum?>(null) }
    var renaming by remember { mutableStateOf<PhotoAlbum?>(null) }
    var confirmTrash by remember { mutableStateOf<Pair<PhotoAlbum, List<PcPhotoItem>>?>(null) }

    suspend fun load(fresh: Boolean) {
        refreshing = true
        attempt { app.repo.photoAlbums(fresh) }
            .onSuccess { data = it; error = null }
            .onFailure { e -> if (data == null) { error = e.msg() } else { app.fail(e, "Couldn't refresh") } }
        refreshing = false
    }
    LaunchedEffect(Unit) { load(fresh = true) }
    // An album finished uploading: the server's counts changed.
    val allDone = queue.sumOf { it.done }
    LaunchedEffect(allDone) { if (allDone > 0) { delay(1500); load(fresh = false) } }

    /** Opens Google's "allow adding to Google Photos" page in the browser and waits for it. */
    fun askAccess(account: PhotoAccount, rename: Boolean = false, then: (() -> Unit)?) = scope.launch {
        attempt { app.repo.photoUploadConnectUrl(account.email) }
            .onSuccess { Platform.openInBrowser(it); awaiting = AwaitingGrant(account.id, account.email, then, rename) }
            .onFailure { app.fail(it, "Couldn't open Google") }
    }

    // Waiting for the browser: poll until the account allows uploads, then carry on by itself.
    LaunchedEffect(awaiting) {
        val w = awaiting ?: return@LaunchedEffect
        repeat(100) {
            delay(3000)
            val now = attempt { app.repo.photoAlbums(false) }.getOrNull() ?: return@repeat
            if (now.accounts.any { it.id == w.accountId && it.uploadAccess && (!w.rename || it.editAccess) }) {
                data = now
                awaiting = null
                app.bringToFront()
                app.toast("Google Photos allowed for ${w.email}")
                w.then?.invoke()
                return@LaunchedEffect
            }
        }
        awaiting = null
    }
    // Back in the window early: check straight away instead of waiting for the next poll.
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused) { if (focused && awaiting != null) load(fresh = false) }

    /** Renames it in Google Photos too. Older permissions can't rename, so Google is asked once more. */
    fun rename(album: PhotoAlbum, name: String, afterGrant: Boolean = false) {
        if (name.isBlank() || name == album.name) return
        scope.launch {
            try {
                app.repo.renamePhotoAlbum(album.id, name)
                app.photoUploads.rename(album.id, name)
                app.toast("Renamed to “$name”")
                load(fresh = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                val account = data?.accounts?.firstOrNull { it.id == album.accountId }
                if (e.code == "PHOTOS_UPLOAD_ACCESS_NEEDED" && !afterGrant && account != null) {
                    app.toast("Allow Google Photos again in your browser so Nudge can rename the album")
                    askAccess(account, rename = true) { rename(album, name, afterGrant = true) }
                } else app.toast(e.msg())
            } catch (e: Exception) {
                app.toast(e.msg())
            }
        }
    }

    fun startUpload(account: PhotoAccount, name: String, files: List<File>, afterGrant: Boolean = false) {
        if (starting) return
        if (!account.uploadAccess && !afterGrant) {
            setupOpen = false
            askAccess(account) { startUpload(account.copy(uploadAccess = true), name, files, afterGrant = true) }
            return
        }
        starting = true
        scope.launch {
            try {
                val album = app.repo.createPhotoAlbum(account.id, name)
                app.photoUploads.add(album, files)
                app.toast("Uploading ${files.size} files to ${account.email}")
                setupOpen = false
                load(fresh = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // Google forgot the permission (or it was removed): ask once more.
                if (e.code == "PHOTOS_UPLOAD_ACCESS_NEEDED" && !afterGrant) {
                    setupOpen = false
                    askAccess(account) { startUpload(account.copy(uploadAccess = true), name, files, afterGrant = true) }
                } else app.toast(e.msg())
            } catch (e: Exception) {
                app.toast(e.msg())
            } finally {
                starting = false
            }
        }
    }

    fun addMore(album: PhotoAlbum, folder: Boolean) {
        val picked: List<File> =
            if (folder) listOfNotNull(pickFolder(app.awtWindow, "Add a folder to “${album.name}”"))
            else pickFiles(app.awtWindow, "Add photos & videos to “${album.name}”")
        if (picked.isEmpty()) return
        scope.launch {
            val files = withContext(Dispatchers.IO) { if (folder) DesktopPhotoUploads.mediaIn(picked.first()) else mediaOnly(picked).first }
            if (files.isEmpty()) { app.toast("No photos or videos there."); return@launch }
            app.photoUploads.add(album, files)
            app.toast("Adding ${files.size} files to “${album.name}”")
        }
    }

    fun freeUp(album: PhotoAlbum) = scope.launch {
        if (!app.photoUploads.canTrash) {
            app.toast("This computer can't move files to the $binName from Nudge. Delete them in ${if (Platform.isMac) "Finder" else "File Explorer"} instead.")
            return@launch
        }
        val items = app.photoUploads.deletable(album.id)
        if (items.isEmpty()) app.toast("Nothing from this album is left on this computer.")
        else confirmTrash = album to items
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageHeader("Send to Google Photos", "Upload photos & videos from this computer into Google Photos albums") {
            if (app.canGoBack) ToolButton(Lucide.ArrowLeft, null) { app.back() }
            if (refreshing) CircularProgressIndicator(Modifier.size(22.dp), color = Nd.Iris, strokeWidth = 2.dp)
            else ToolButton(Lucide.RefreshCw, null) { scope.launch { load(fresh = true) } }
            ToolButton(Lucide.Plus, "New album", primary = true, enabled = data?.accounts?.isNotEmpty() == true && !starting) { setupOpen = true }
        }
        awaiting?.let { w ->
            Row(
                Modifier.padding(horizontal = 32.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Nd.soft(Nd.Iris)).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Nd.Iris, strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(
                    "Allow Nudge to add to Google Photos for ${w.email} in your browser." + if (w.then != null) " The upload starts by itself." else "",
                    style = MaterialTheme.typography.bodyMedium, color = Nd.Ink, modifier = Modifier.weight(1f),
                )
                Text("Cancel", style = MaterialTheme.typography.labelLarge, color = Nd.Muted,
                    modifier = Modifier.padding(start = 12.dp).clip(RoundedCornerShape(10.dp)).bounceClick { awaiting = null }.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
        val d = data
        when {
            d == null && error != null -> EmptyState(Lucide.RefreshCw, "Couldn't load", error ?: "", Modifier.fillMaxWidth().padding(60.dp)) {
                SecondaryButton("Try again") { scope.launch { load(fresh = true) } }
            }
            d == null -> Column(Modifier.padding(horizontal = 28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Shimmer(Modifier.fillMaxWidth().height(140.dp), corner = 26.dp)
                Shimmer(Modifier.fillMaxWidth().height(160.dp), corner = 26.dp)
            }
            else -> Column(Modifier.padding(horizontal = 28.dp).padding(bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                AccountsCard(d.accounts, awaitingId = awaiting?.accountId) { askAccess(it, null) }
                if (d.albums.isEmpty()) EmptyState(
                    Lucide.Images, "No albums yet",
                    "Make an album, choose photos and videos (or a whole folder), and pick which Google account gets them. Once they're in Google Photos you can move them to the $binName to free up this computer.",
                    Modifier.fillMaxWidth().padding(30.dp),
                )
                d.albums.forEach { a ->
                    AlbumCard(
                        a, queue.firstOrNull { it.albumId == a.id }, progress?.takeIf { it.albumId == a.id },
                        onPause = { app.photoUploads.setPaused(a.id, it) },
                        onRetry = { app.photoUploads.retryFailed(a.id) },
                        onFreeUp = { freeUp(a) },
                        menu = {
                            buildList {
                                add(MenuEntry("Rename…", Lucide.PencilLine) { renaming = a })
                                add(MenuEntry("Add photos & videos…", Lucide.FilePlus) { addMore(a, folder = false) })
                                add(MenuEntry("Add a folder…", Lucide.FolderPlus) { addMore(a, folder = true) })
                                if (a.productUrl != null) add(MenuEntry("Open in Google Photos", Lucide.ExternalLink) { Platform.openInBrowser(a.productUrl!!) })
                                add(MenuEntry("Free up space on this computer", Lucide.Monitor) { freeUp(a) })
                                add(MenuEntry("Remove from Nudge", Lucide.Trash2, danger = true, divider = true) { confirmForget = a })
                            }
                        },
                    )
                }
            }
        }
    }

    if (setupOpen) NewAlbumDialog(
        app, accounts = data?.accounts.orEmpty(), starting = starting,
        onDismiss = { if (!starting) setupOpen = false },
        onStart = { account, name, files -> startUpload(account, name, files) },
    )
    renaming?.let { a ->
        TextInputDialog("Rename album", initial = a.name, onDismiss = { renaming = null }) { renaming = null; rename(a, it.trim().take(200)) }
    }
    confirmForget?.let { a ->
        ConfirmDialog(
            "Remove “${a.name}” from Nudge?",
            "Nudge stops showing it and cancels any uploads still waiting. Everything already uploaded stays in Google Photos.",
            "Remove", onDismiss = { confirmForget = null },
        ) {
            confirmForget = null
            app.photoUploads.forget(a.id)
            scope.launch { attempt { app.repo.forgetPhotoAlbum(a.id) }.onFailure { app.fail(it, "Couldn't remove it") }; load(fresh = false) }
        }
    }
    confirmTrash?.let { (a, items) ->
        ConfirmDialog(
            "Move ${items.size} files to the $binName?",
            "They're safely in Google Photos (${a.email}). This frees up ${formatBytes(items.sumOf { it.size })} on this computer, and you can still restore them from the $binName.",
            "Move to $binName", onDismiss = { confirmTrash = null },
        ) {
            confirmTrash = null
            scope.launch {
                val n = app.photoUploads.moveToTrash(a.id, items)
                app.toast(if (n == items.size) "Moved $n files to the $binName" else "Moved $n of ${items.size} files. The rest are open in another app or couldn't be moved.")
            }
        }
    }
}

@Composable
private fun AccountsCard(accounts: List<PhotoAccount>, awaitingId: String?, onAllow: (PhotoAccount) -> Unit) {
    GlassCard(Modifier.fillMaxWidth(), strong = true) {
        Text("Your Google accounts", style = MaterialTheme.typography.titleMedium, color = Nd.Ink)
        Spacer(Modifier.height(6.dp))
        if (accounts.isEmpty()) Text("Connect a Google account on the Drives page first.", style = MaterialTheme.typography.bodySmall, color = Nd.Muted)
        accounts.forEach { a ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(a.email, style = MaterialTheme.typography.bodyMedium, color = Nd.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        (a.free?.let { "${formatBytes(it)} free" } ?: "Free space unknown") + (a.total?.let { " of ${formatBytes(it)}" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = Nd.Muted,
                    )
                }
                if (!a.uploadAccess) {
                    if (a.id == awaitingId) Text("Waiting for your browser…", style = MaterialTheme.typography.labelMedium, color = Nd.Muted)
                    else ToolButton(Lucide.Lock, "Allow Google Photos") { onAllow(a) }
                }
            }
        }
    }
}

@Composable
private fun AlbumCard(
    a: PhotoAlbum, q: PcPhotoAlbum?, progress: PcPhotoProgress?,
    onPause: (Boolean) -> Unit, onRetry: () -> Unit, onFreeUp: () -> Unit, menu: () -> List<MenuEntry>,
) {
    val menuState = rememberContextMenu()
    ContextMenuBox(menu, Modifier.fillMaxWidth(), menuState) {
        GlassCard(Modifier.fillMaxWidth(), strong = true) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(14.dp)).background(Nd.Mist), contentAlignment = Alignment.Center) {
                    Icon(Lucide.Images, null, tint = Nd.Iris, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(a.name, style = MaterialTheme.typography.titleMedium, color = Nd.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(a.email, style = MaterialTheme.typography.bodySmall, color = Nd.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                MoreButton(menuState)
            }
            Spacer(Modifier.height(10.dp))

            if (q == null || q.items.isEmpty()) {
                Text("${a.itemCount} files · ${formatBytes(a.bytes)} in Google Photos", style = MaterialTheme.typography.bodySmall, color = Nd.Muted)
                return@GlassCard
            }

            val uploading = q.pending > 0
            val doneBytes = q.doneBytes + (progress?.fileBytesDone ?: 0L)
            val status = when {
                uploading && q.paused -> "Paused · ${q.done} of ${q.items.size} uploaded"
                uploading && progress != null -> "Uploading ${q.done + 1} of ${q.items.size} · ${progress.fileName}"
                uploading -> "Waiting to upload · ${q.done} of ${q.items.size} uploaded"
                else -> "All ${q.done} files are in Google Photos"
            } + if (q.failed > 0) " · ${q.failed} failed" else ""
            Text(status, style = MaterialTheme.typography.bodySmall, color = if (q.failed > 0 && !uploading) Nd.Danger else Nd.Muted, maxLines = 2)
            Text("${formatBytes(doneBytes.coerceAtMost(q.totalBytes))} of ${formatBytes(q.totalBytes)}", style = MaterialTheme.typography.labelSmall, color = Nd.Subtle)
            q.stoppedReason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Nd.Danger, modifier = Modifier.padding(top = 2.dp)) }
            if (uploading) {
                Spacer(Modifier.height(8.dp))
                val frac = if (q.totalBytes > 0) (doneBytes.toFloat() / q.totalBytes).coerceIn(0f, 1f) else 0f
                LinearProgressIndicator({ frac }, Modifier.fillMaxWidth().height(8.dp).clip(CircleShape), color = Nd.Primary, trackColor = Nd.Mist)
            }
            q.items.filter { it.state == PcPhotoItem.FAILED }.take(3).forEach { f ->
                Text("${f.name}: ${f.error ?: "failed"}", style = MaterialTheme.typography.labelSmall, color = Nd.Danger, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp))
            }

            val onComputer = q.onComputer
            if (uploading || q.failed > 0 || onComputer.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (uploading) ToolButton(if (q.paused) Lucide.Play else Lucide.Pause, if (q.paused) "Resume" else "Pause") { onPause(!q.paused) }
                    if (q.failed > 0) ToolButton(Lucide.RotateCcw, "Retry ${q.failed}") { onRetry() }
                    if (onComputer.isNotEmpty() && !uploading) ToolButton(Lucide.Monitor, "Free up ${formatBytes(onComputer.sumOf { it.size })} on this PC", primary = true) { onFreeUp() }
                }
            }
        }
    }
}

/** Pick photos/videos (files and/or whole folders), name the album and choose the Google account. */
@Composable
private fun NewAlbumDialog(
    app: AppState, accounts: List<PhotoAccount>, starting: Boolean,
    onDismiss: () -> Unit, onStart: (PhotoAccount, String, List<File>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    var scanning by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("Album " + LocalDate.now().format(DateTimeFormatter.ofPattern("d MMM yyyy"))) }
    var chosen by remember { mutableStateOf<String?>(null) }
    val bytes = remember(files) { files.sumOf { it.length() } }
    // Pre-pick the account with the most free space that fits (until the user picks one).
    val pick = chosen ?: accounts.filter { (it.free ?: Long.MAX_VALUE) >= bytes }.maxByOrNull { it.free ?: 0L }?.id ?: accounts.firstOrNull()?.id
    val account = accounts.firstOrNull { it.id == pick }
    val fits = account != null && (account.free == null || account.free!! >= bytes)

    fun addFiles(more: List<File>, skipped: Int) {
        val known = files.map { it.absolutePath }.toHashSet()
        files = files + more.filter { known.add(it.absolutePath) }
        if (skipped > 0) app.toast("Skipped $skipped file${if (skipped == 1) "" else "s"} that aren't photos or videos")
    }

    NudgeDialog(onDismiss, width = 560) {
        Text("New Google Photos album", fontFamily = Sora, fontWeight = FontWeight.Bold, fontSize = 20.sp, color = Nd.Ink)
        Text(
            if (files.isEmpty()) "Choose photos and videos from this computer" else "${files.size} files · ${formatBytes(bytes)}",
            style = MaterialTheme.typography.bodyMedium, color = Nd.Muted,
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolButton(Lucide.FilePlus, "Add photos & videos", enabled = !scanning) {
                val picked = pickFiles(app.awtWindow, "Choose photos & videos")
                if (picked.isNotEmpty()) { val (m, skipped) = mediaOnly(picked); addFiles(m, skipped) }
            }
            ToolButton(Lucide.FolderPlus, "Add a folder", enabled = !scanning) {
                val dir = pickFolder(app.awtWindow, "Choose a folder of photos & videos") ?: return@ToolButton
                scanning = true
                scope.launch {
                    val found = withContext(Dispatchers.IO) { DesktopPhotoUploads.mediaIn(dir) }
                    if (found.isEmpty()) app.toast("No photos or videos in ${dir.name}") else addFiles(found, 0)
                    scanning = false
                }
            }
            if (scanning) CircularProgressIndicator(Modifier.size(18.dp), color = Nd.Iris, strokeWidth = 2.dp)
            if (files.isNotEmpty() && !scanning) Text("Clear", style = MaterialTheme.typography.labelLarge, color = Nd.Muted,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).bounceClick { files = emptyList() }.padding(horizontal = 8.dp, vertical = 6.dp))
        }
        if (files.isNotEmpty()) Column(Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(max = 96.dp).verticalScroll(rememberScrollState())) {
            files.take(200).forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(f.name, style = MaterialTheme.typography.labelSmall, color = Nd.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Icon(Lucide.X, "Remove", tint = Nd.Subtle, modifier = Modifier.size(18.dp).clip(CircleShape).bounceClick { files = files - f }.padding(3.dp))
                }
            }
            if (files.size > 200) Text("and ${files.size - 200} more", style = MaterialTheme.typography.labelSmall, color = Nd.Subtle)
        }
        Spacer(Modifier.height(14.dp))
        PillField(name, { name = it.take(200) }, "Album name")
        Text("Upload to", style = MaterialTheme.typography.labelLarge, color = Nd.Muted, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            accounts.forEach { a ->
                val on = a.id == pick
                val enough = a.free == null || a.free!! >= bytes
                val shape = RoundedCornerShape(16.dp)
                Row(
                    Modifier.fillMaxWidth().clip(shape).background(if (on) Nd.soft(Nd.Iris) else Nd.FieldSolid)
                        .border(1.5.dp, if (on) Nd.Primary else Color.Transparent, shape).bounceClick { chosen = a.id }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (on) Lucide.CircleDot else Lucide.Circle, null, tint = if (on) Nd.Iris else Nd.Subtle, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(a.email, style = MaterialTheme.typography.titleSmall, color = Nd.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            when {
                                !enough -> "Not enough space: ${formatBytes(a.free)} free, needs ${formatBytes(bytes)}"
                                !a.uploadAccess -> (a.free?.let { "${formatBytes(it)} free" } ?: "Free space unknown") + " · asks for Google Photos permission first"
                                else -> a.free?.let { "${formatBytes(it)} free" } ?: "Free space unknown"
                            },
                            style = MaterialTheme.typography.bodySmall, color = if (enough) Nd.Muted else Nd.Danger,
                        )
                    }
                }
            }
        }
        Text(
            "Google stores these in original quality, so they use the account's storage. When they're uploaded you can move them to the $binName to free up this computer.",
            style = MaterialTheme.typography.bodySmall, color = Nd.Muted, modifier = Modifier.padding(top = 12.dp),
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SecondaryButton("Cancel", Modifier.weight(1f), enabled = !starting) { onDismiss() }
            PrimaryButton(
                when {
                    files.isEmpty() -> "Choose files first"
                    !fits -> "Not enough space"
                    else -> "Upload ${files.size} files"
                },
                Modifier.weight(1f), enabled = fits && name.isNotBlank() && files.isNotEmpty() && !scanning, loading = starting,
            ) { account?.let { onStart(it, name.trim(), files) } }
        }
    }
}

/** "Send to Google Photos" entry on the Drives page. */
@Composable
internal fun SendToGooglePhotosCard(app: AppState) {
    val queue by app.photoUploads.albums.collectAsState()
    val pending = queue.sumOf { if (it.paused) 0 else it.pending }
    GlassCard(Modifier.fillMaxWidth(), strong = true, onClick = { app.go(com.nudge.drive.desktop.Page.GooglePhotos) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(Nd.soft(Nd.Iris)), contentAlignment = Alignment.Center) {
                Icon(Lucide.Images, null, tint = Nd.Iris, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("Send to Google Photos", style = MaterialTheme.typography.titleMedium, color = Nd.Ink)
                Text(
                    if (pending > 0) "Uploading · $pending files left"
                    else "Put photos & videos from this computer into Google Photos albums, then free up the disk",
                    style = MaterialTheme.typography.bodySmall, color = Nd.Muted,
                )
            }
            ToolButton(Lucide.ExternalLink, "Open") { app.go(com.nudge.drive.desktop.Page.GooglePhotos) }
        }
    }
}
