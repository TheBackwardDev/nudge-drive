package com.nudge.drive.ui.screens.photos

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Circle
import com.composables.icons.lucide.CircleDot
import com.composables.icons.lucide.EllipsisVertical
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.ImagePlus
import com.composables.icons.lucide.Images
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.PencilLine
import com.composables.icons.lucide.Pause
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.RotateCcw
import com.composables.icons.lucide.Smartphone
import com.composables.icons.lucide.Trash2
import com.nudge.drive.AppContainer
import com.nudge.drive.data.ApiException
import com.nudge.drive.data.DeviceFolder
import com.nudge.drive.data.DeviceMedia
import com.nudge.drive.data.DeviceMediaItem
import com.nudge.drive.data.MediaAccess
import com.nudge.drive.data.PhotoAccount
import com.nudge.drive.data.PhotoAlbum
import com.nudge.drive.data.PhotoAlbumsResponse
import com.nudge.drive.data.PhotoQueueAlbum
import com.nudge.drive.data.PhotoUploadProgress
import com.nudge.drive.data.googlePhotosUploadAccess
import com.nudge.drive.ui.components.ConfirmDialog
import com.nudge.drive.ui.components.TextInputDialog
import com.nudge.drive.ui.components.GlassIconButton
import com.nudge.drive.ui.components.NudgeSheet
import com.nudge.drive.ui.components.PillField
import com.nudge.drive.ui.components.PrimaryButton
import com.nudge.drive.ui.components.ScreenBackground
import com.nudge.drive.ui.components.SheetAction
import com.nudge.drive.ui.components.bounceClick
import com.nudge.drive.ui.screens.auth.openCustomTab
import com.nudge.drive.ui.screens.backup.NdSwitch
import com.nudge.drive.ui.theme.Nd
import com.nudge.drive.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private sealed interface PickFor {
    data object NewAlbum : PickFor
    data class Existing(val album: PhotoAlbum) : PickFor
}

private fun Throwable.msg() = (this as? ApiException)?.friendly ?: message ?: "Something went wrong"

/**
 * Send to Google Photos: albums made in one Google account's Google Photos, filled with photos and
 * videos from this phone, which can then be deleted from the phone to free it up.
 */
@Composable
fun PhotosScreen(c: AppContainer, nav: NavController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val queue by c.photoUploads.albums.collectAsState()
    val progress by c.photoUploads.progress.collectAsState()
    var data by remember { mutableStateOf<PhotoAlbumsResponse?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<PickFor?>(null) }
    var selection by remember { mutableStateOf<List<DeviceMediaItem>>(emptyList()) }
    var setupOpen by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf<PhotoAlbum?>(null) }
    var confirmForget by remember { mutableStateOf<PhotoAlbum?>(null) }
    var renaming by remember { mutableStateOf<PhotoAlbum?>(null) }
    var confirmOldDelete by remember { mutableStateOf<Pair<PhotoAlbum, List<com.nudge.drive.data.PhotoQueueItem>>?>(null) }
    var pendingDelete by remember { mutableStateOf<Pair<String, List<com.nudge.drive.data.PhotoQueueItem>>?>(null) }

    suspend fun load(fresh: Boolean) {
        refreshing = true
        runCatching { c.repo.photoAlbums(fresh) }.onSuccess { data = it }.onFailure { if (it !is CancellationException) c.toast(it.msg()) }
        refreshing = false
    }
    LaunchedEffect(Unit) { load(fresh = true) }
    // Back from Google's consent page in the browser, or uploads finished meanwhile.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { scope.launch { load(fresh = false) } }

    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        pendingDelete?.let { (albumId, items) ->
            if (r.resultCode == Activity.RESULT_OK) {
                c.photoUploads.markDeleted(albumId, items.map { it.key })
                c.toast("Freed up ${formatBytes(items.sumOf { it.size })} on this phone")
            }
        }
        pendingDelete = null
    }

    fun freeUp(album: PhotoAlbum) = scope.launch {
        val items = c.photoUploads.deletable(album.id)
        if (items.isEmpty()) { c.toast("Nothing from this album is left on the phone."); return@launch }
        val request = c.photoUploads.deleteRequest(items)
        if (request != null) {
            pendingDelete = album.id to items
            runCatching { deleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build()) }
                .onFailure { pendingDelete = null; c.toast(it.msg()) }
        } else confirmOldDelete = album to items
    }

    /** Makes sure the account lets Nudge add to its Google Photos. false = stop here (cancelled / continue in browser). */
    suspend fun ensureAccess(account: PhotoAccount, force: Boolean = false): Boolean {
        if (account.uploadAccess && !force) return true
        return when (c.googlePhotosUploadAccess(account.id, account.email)) {
            true -> true
            false -> false
            null -> {
                openCustomTab(ctx, c.repo.photoUploadConnectUrl(account.email))
                c.toast("Allow Google Photos for ${account.email}, then come back and tap Upload again.")
                false
            }
        }
    }

    /** Renames it in Google Photos too. Older permissions can't rename, so Google is asked once more. */
    fun rename(album: PhotoAlbum, name: String) = scope.launch {
        if (name.isBlank() || name == album.name) return@launch
        try {
            try {
                c.repo.renamePhotoAlbum(album.id, name)
            } catch (e: ApiException) {
                val account = data?.accounts?.firstOrNull { it.id == album.accountId }
                if (e.code != "PHOTOS_UPLOAD_ACCESS_NEEDED" || account == null || !ensureAccess(account, force = true)) throw e
                c.repo.renamePhotoAlbum(album.id, name)
            }
            c.photoUploads.rename(album.id, name)
            c.toast("Renamed to “$name”")
            load(fresh = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            c.toast(e.msg())
        }
    }

    fun startUpload(account: PhotoAccount, name: String, wifiOnly: Boolean) {
        if (starting) return
        starting = true
        scope.launch {
            try {
                if (!ensureAccess(account)) return@launch
                val album = try {
                    c.repo.createPhotoAlbum(account.id, name)
                } catch (e: ApiException) {
                    // Google forgot the permission (or it was removed): ask once more.
                    if (e.code != "PHOTOS_UPLOAD_ACCESS_NEEDED" || !ensureAccess(account, force = true)) throw e
                    c.repo.createPhotoAlbum(account.id, name)
                }
                c.photoUploads.add(album, selection, wifiOnly)
                c.toast("Uploading ${selection.size} files to ${account.email}")
                selection = emptyList(); setupOpen = false
                load(fresh = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                c.toast(e.msg())
            } finally {
                starting = false
            }
        }
    }

    BackHandler(picker != null) { picker = null }

    ScreenBackground {
        val albums = data?.albums.orEmpty()
        val accounts = data?.accounts.orEmpty()
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    GlassIconButton(Lucide.ArrowLeft, "Back") { nav.popBackStack() }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Google Photos", style = MaterialTheme.typography.headlineSmall, color = Nd.Ink)
                        Text("Send phone photos & videos into albums", style = MaterialTheme.typography.bodySmall, color = Nd.Muted)
                    }
                    if (refreshing) CircularProgressIndicator(Modifier.size(22.dp), color = Nd.Iris, strokeWidth = 2.dp)
                    else GlassIconButton(Lucide.RefreshCw, "Refresh") { scope.launch { load(fresh = true) } }
                }
            }
            item { AccountsCard(accounts, loading = data == null) }
            if (data != null && albums.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(vertical = 30.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Lucide.Images, null, tint = Nd.Iris, modifier = Modifier.size(44.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("No albums yet", style = MaterialTheme.typography.titleMedium, color = Nd.Ink)
                    Text(
                        "Make an album, pick photos and videos, choose which Google account gets them. When they're in Google Photos you can delete them from this phone.",
                        style = MaterialTheme.typography.bodySmall, color = Nd.Muted, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp, start = 12.dp, end = 12.dp),
                    )
                }
            }
            items(albums, key = { it.id }) { a ->
                AlbumCard(
                    a, queue.firstOrNull { it.albumId == a.id }, progress?.takeIf { it.albumId == a.id },
                    onPause = { c.photoUploads.setPaused(a.id, it) },
                    onRetry = { c.photoUploads.retryFailed(a.id) },
                    onFreeUp = { freeUp(a) },
                    onOptions = { options = a },
                )
            }
        }

        PrimaryButton(
            "New album", Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(20.dp).fillMaxWidth(),
            enabled = accounts.isNotEmpty(), icon = Lucide.Plus,
        ) { picker = PickFor.NewAlbum }

        AnimatedVisibility(picker != null, enter = slideInVertically { it / 3 } + fadeIn(), exit = slideOutVertically { it / 3 } + fadeOut()) {
            MediaPicker(onCancel = { picker = null }) { picked ->
                when (val p = picker) {
                    is PickFor.Existing -> {
                        val wifi = queue.firstOrNull { it.albumId == p.album.id }?.wifiOnly ?: false
                        c.photoUploads.add(p.album, picked, wifi)
                        c.toast("Adding ${picked.size} files to “${p.album.name}”")
                    }
                    else -> { selection = picked; setupOpen = true }
                }
                picker = null
            }
        }
    }

    if (setupOpen) AlbumSetupSheet(
        accounts = data?.accounts.orEmpty(), count = selection.size, bytes = selection.sumOf { it.size }, starting = starting,
        onDismiss = { if (!starting) setupOpen = false },
        onStart = ::startUpload,
    )

    options?.let { a ->
        NudgeSheet(onDismiss = { options = null }) {
            Text(a.name, style = MaterialTheme.typography.titleLarge, color = Nd.Ink)
            Text(a.email, style = MaterialTheme.typography.bodySmall, color = Nd.Muted, modifier = Modifier.padding(bottom = 12.dp))
            SheetAction(Lucide.ImagePlus, "Add more photos & videos") { options = null; picker = PickFor.Existing(a) }
            SheetAction(Lucide.PencilLine, "Rename", sub = "Also renames it in Google Photos") { options = null; renaming = a }
            if (a.productUrl != null) SheetAction(Lucide.ExternalLink, "Open in Google Photos") {
                options = null
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.productUrl))) }.onFailure { c.toast("Couldn't open Google Photos.") }
            }
            SheetAction(Lucide.Smartphone, "Free up space on this phone", sub = "Delete the uploaded files from this phone") { options = null; freeUp(a) }
            SheetAction(Lucide.Trash2, "Remove from Nudge", tint = Nd.Danger, sub = "The album and photos stay in Google Photos") { options = null; confirmForget = a }
        }
    }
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
            c.photoUploads.forget(a.id)
            scope.launch { runCatching { c.repo.forgetPhotoAlbum(a.id) }.onFailure { c.toast(it.msg()) }; load(fresh = false) }
        }
    }
    confirmOldDelete?.let { (a, items) ->
        ConfirmDialog(
            "Delete ${items.size} files from this phone?",
            "They are safely in Google Photos (${a.email}). This frees up ${formatBytes(items.sumOf { it.size })} on the phone.",
            "Delete", onDismiss = { confirmOldDelete = null },
        ) {
            confirmOldDelete = null
            scope.launch {
                val n = c.photoUploads.deleteDirectly(a.id, items)
                c.toast(if (n == items.size) "Deleted $n files from this phone" else "Deleted $n of ${items.size}. Delete the rest in your Gallery app.")
            }
        }
    }
}

@Composable
private fun AccountsCard(accounts: List<PhotoAccount>, loading: Boolean) {
    val shape = RoundedCornerShape(24.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Nd.Glass).border(1.dp, Nd.GlassBorder, shape).padding(16.dp)) {
        Text("Your Google accounts", style = MaterialTheme.typography.titleMedium, color = Nd.Ink)
        Spacer(Modifier.height(6.dp))
        when {
            loading -> Text("Loading…", style = MaterialTheme.typography.bodySmall, color = Nd.Muted)
            accounts.isEmpty() -> Text("Connect a Google account on the Drives tab first.", style = MaterialTheme.typography.bodySmall, color = Nd.Muted)
            else -> accounts.forEach { a ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(a.email, style = MaterialTheme.typography.bodyMedium, color = Nd.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            (a.free?.let { "${formatBytes(it)} free" } ?: "Free space unknown") + (a.total?.let { " of ${formatBytes(it)}" } ?: ""),
                            style = MaterialTheme.typography.bodySmall, color = Nd.Muted,
                        )
                    }
                    if (!a.uploadAccess) Icon(Lucide.Lock, "Asks for permission on first upload", tint = Nd.Subtle, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun AlbumCard(
    a: PhotoAlbum, q: PhotoQueueAlbum?, progress: PhotoUploadProgress?,
    onPause: (Boolean) -> Unit, onRetry: () -> Unit, onFreeUp: () -> Unit, onOptions: () -> Unit,
) {
    val shape = RoundedCornerShape(24.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Nd.Surface).border(1.dp, Nd.Line, shape).bounceClick(onClick = onOptions).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(Nd.Mist), contentAlignment = Alignment.Center) {
                Icon(Lucide.Images, null, tint = Nd.Iris, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(a.name, style = MaterialTheme.typography.titleMedium, color = Nd.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(a.email, style = MaterialTheme.typography.bodySmall, color = Nd.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Lucide.EllipsisVertical, "Options", tint = Nd.Muted)
        }
        Spacer(Modifier.height(10.dp))

        if (q == null || q.items.isEmpty()) {
            Text("${a.itemCount} files · ${formatBytes(a.bytes)} in Google Photos", style = MaterialTheme.typography.bodySmall, color = Nd.Muted)
            return@Column
        }

        val uploading = q.pending > 0
        val doneBytes = q.doneBytes + (progress?.fileBytesDone ?: 0L)
        val status = when {
            uploading && q.paused -> "Paused · ${q.done} of ${q.items.size} uploaded"
            uploading && progress != null -> "Uploading ${q.done + 1} of ${q.items.size} · ${progress.fileName}"
            uploading && q.wifiOnly -> "Waiting for Wi-Fi · ${q.done} of ${q.items.size} uploaded"
            uploading -> "Waiting to upload · ${q.done} of ${q.items.size} uploaded"
            else -> "All ${q.done} files are in Google Photos"
        } + if (q.failed > 0) " · ${q.failed} failed" else ""
        Text(status, style = MaterialTheme.typography.bodySmall, color = if (q.failed > 0 && !uploading) Nd.Danger else Nd.Muted, maxLines = 2)
        Text("${formatBytes(doneBytes.coerceAtMost(q.totalBytes))} of ${formatBytes(q.totalBytes)}", style = MaterialTheme.typography.labelSmall, color = Nd.Subtle)
        q.stoppedReason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Nd.Danger, modifier = Modifier.padding(top = 2.dp)) }
        if (uploading) {
            Spacer(Modifier.height(8.dp))
            val frac = if (q.totalBytes > 0) (doneBytes.toFloat() / q.totalBytes).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator({ frac }, Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = Nd.Iris, trackColor = Nd.Mist, strokeCap = StrokeCap.Round)
        }

        val onPhone = q.onPhone
        if (uploading || q.failed > 0 || onPhone.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (uploading) Chip(if (q.paused) "Resume" else "Pause", if (q.paused) Lucide.Play else Lucide.Pause) { onPause(!q.paused) }
                if (q.failed > 0) Chip("Retry ${q.failed}", Lucide.RotateCcw) { onRetry() }
                if (onPhone.isNotEmpty()) Chip("Free up ${formatBytes(onPhone.sumOf { it.size })}", Lucide.Smartphone, strong = true) { onFreeUp() }
            }
        }
    }
}

@Composable
private fun Chip(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, strong: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(16.dp)).background(if (strong) Nd.Primary else Nd.Mist).bounceClick(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (strong) Color.White else Nd.Ink, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = if (strong) Color.White else Nd.Ink)
    }
}

@Composable
private fun AlbumSetupSheet(
    accounts: List<PhotoAccount>, count: Int, bytes: Long, starting: Boolean,
    onDismiss: () -> Unit, onStart: (PhotoAccount, String, Boolean) -> Unit,
) {
    var name by remember { mutableStateOf("Album " + LocalDate.now().format(DateTimeFormatter.ofPattern("d MMM yyyy"))) }
    // Pre-pick the account with the most free space that fits.
    var chosen by remember { mutableStateOf(accounts.filter { (it.free ?: Long.MAX_VALUE) >= bytes }.maxByOrNull { it.free ?: 0L }?.id ?: accounts.firstOrNull()?.id) }
    var wifiOnly by remember { mutableStateOf(false) }
    val account = accounts.firstOrNull { it.id == chosen }
    val fits = account != null && (account.free == null || account.free!! >= bytes)

    NudgeSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("New Google Photos album", style = MaterialTheme.typography.titleLarge, color = Nd.Ink)
            Text("$count files · ${formatBytes(bytes)}", style = MaterialTheme.typography.bodyMedium, color = Nd.Muted)
            PillField(name, { name = it.take(200) }, "Album name")
            Text("Upload to", style = MaterialTheme.typography.labelLarge, color = Nd.Muted, modifier = Modifier.padding(top = 6.dp))
            accounts.forEach { a ->
                val on = a.id == chosen
                val enough = a.free == null || a.free!! >= bytes
                val shape = RoundedCornerShape(18.dp)
                Row(
                    Modifier.fillMaxWidth().clip(shape).background(if (on) Nd.Mist else Nd.Surface).border(1.dp, if (on) Nd.Lavender else Nd.Line, shape)
                        .bounceClick { chosen = a.id }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (on) Lucide.CircleDot else Lucide.Circle, null, tint = if (on) Nd.Iris else Nd.Subtle)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(a.email, style = MaterialTheme.typography.titleSmall, color = Nd.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (enough) (a.free?.let { "${formatBytes(it)} free" } ?: "Free space unknown")
                            else "Not enough space: ${formatBytes(a.free)} free, needs ${formatBytes(bytes)}",
                            style = MaterialTheme.typography.bodySmall, color = if (enough) Nd.Muted else Nd.Danger,
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Only on Wi-Fi", style = MaterialTheme.typography.titleSmall, color = Nd.Ink)
                    Text("Waits for Wi-Fi so it doesn't use mobile data", style = MaterialTheme.typography.bodySmall, color = Nd.Muted)
                }
                NdSwitch(wifiOnly) { wifiOnly = it }
            }
            Text(
                "Google stores these in original quality, so they use the account's storage. When they're uploaded you can delete them from this phone.",
                style = MaterialTheme.typography.bodySmall, color = Nd.Muted,
            )
            PrimaryButton(
                if (fits) "Upload $count files" else "Not enough space on this account",
                Modifier.fillMaxWidth().padding(top = 4.dp), enabled = fits && name.isNotBlank() && count > 0, loading = starting,
            ) { account?.let { onStart(it, name.trim(), wifiOnly) } }
        }
    }
}

/** Full-screen chooser: phone photo folders on top, tap photos/videos to select them. */
@Composable
private fun MediaPicker(onCancel: () -> Unit, onDone: (List<DeviceMediaItem>) -> Unit) {
    val ctx = LocalContext.current
    var access by remember { mutableStateOf(DeviceMedia.access(ctx)) }
    var reload by remember { mutableStateOf(0) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { access = DeviceMedia.access(ctx); reload++ }
    var folders by remember { mutableStateOf<List<DeviceFolder>?>(null) }
    var folderId by remember { mutableStateOf<Long?>(null) }
    var items by remember { mutableStateOf<List<DeviceMediaItem>?>(null) }
    val selected = remember { mutableStateMapOf<String, DeviceMediaItem>() }

    LaunchedEffect(Unit) { if (access == MediaAccess.None) perm.launch(DeviceMedia.permissions()) }
    LaunchedEffect(access, reload) {
        folders = if (access == MediaAccess.None) emptyList() else DeviceMedia.folders(ctx)
        if (folderId == null) folderId = folders?.firstOrNull()?.bucketId
    }
    LaunchedEffect(folderId, reload) { items = null; items = folderId?.let { DeviceMedia.items(ctx, it) } ?: emptyList() }

    val list = items.orEmpty()
    val allInFolder = list.isNotEmpty() && list.all { it.key in selected }
    val bytes = selected.values.sumOf { it.size }

    Box(Modifier.fillMaxSize().background(Nd.Background)) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassIconButton(Lucide.ArrowLeft, "Cancel", onClick = onCancel)
                Spacer(Modifier.width(12.dp))
                Text("Choose photos & videos", style = MaterialTheme.typography.titleLarge, color = Nd.Ink, modifier = Modifier.weight(1f))
                if (list.isNotEmpty()) Text(
                    if (allInFolder) "Clear" else "Select all", style = MaterialTheme.typography.labelLarge, color = Nd.Iris,
                    modifier = Modifier.clip(RoundedCornerShape(12.dp)).bounceClick {
                        if (allInFolder) list.forEach { selected.remove(it.key) } else list.forEach { selected[it.key] = it }
                    }.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
            if (access == MediaAccess.None) {
                Column(Modifier.fillMaxWidth().padding(30.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Nudge needs access to your photos and videos to send them to Google Photos.", style = MaterialTheme.typography.bodyMedium, color = Nd.Muted, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(14.dp))
                    PrimaryButton("Allow access") { perm.launch(DeviceMedia.permissions()) }
                }
                return@Column
            }
            LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(folders.orEmpty(), key = { it.bucketId }) { f ->
                    val on = f.bucketId == folderId
                    Text(
                        "${f.name} · ${f.count}", style = MaterialTheme.typography.labelLarge, color = if (on) Color.White else Nd.Ink,
                        modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) Nd.Primary else Nd.Mist).bounceClick { folderId = f.bucketId }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            if (items == null) Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Nd.Iris) }
            else LazyVerticalGrid(GridCells.Fixed(4), Modifier.weight(1f), contentPadding = PaddingValues(start = 6.dp, end = 6.dp, bottom = 110.dp)) {
                items(list, key = { it.key }) { m ->
                    val on = m.key in selected
                    Box(
                        Modifier.padding(2.dp).aspectRatio(1f).clip(RoundedCornerShape(6.dp)).background(Nd.Mist)
                            .bounceClick { if (on) selected.remove(m.key) else selected[m.key] = m },
                    ) {
                        AsyncImage(m.uri, m.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        if (on) Box(Modifier.fillMaxSize().background(Nd.Primary.copy(alpha = 0.28f)))
                        if (m.isVideo) Text(
                            "%d:%02d".format(m.durationMs / 60000, (m.durationMs / 1000) % 60), style = MaterialTheme.typography.labelSmall, color = Color.White,
                            modifier = Modifier.align(Alignment.BottomStart).padding(4.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                        Box(
                            Modifier.align(Alignment.TopEnd).padding(5.dp).size(22.dp).clip(CircleShape)
                                .background(if (on) Nd.Primary else Color.Black.copy(alpha = 0.25f)).border(1.5.dp, Color.White, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) { if (on) Icon(Lucide.Check, "Selected", tint = Color.White, modifier = Modifier.size(14.dp)) }
                    }
                }
            }
        }
        if (access != MediaAccess.None) PrimaryButton(
            if (selected.isEmpty()) "Select photos & videos" else "Next · ${selected.size} files · ${formatBytes(bytes)}",
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(20.dp).fillMaxWidth(),
            enabled = selected.isNotEmpty(),
        ) { onDone(selected.values.sortedBy { it.takenMs }) }
    }
}
