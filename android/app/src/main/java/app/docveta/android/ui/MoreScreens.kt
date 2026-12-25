package app.docveta.android.ui

import app.docveta.android.data.Change
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.FilledTonalButton
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.CollectionsBookmark
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.docveta.android.BuildConfig
import app.docveta.android.data.Notification
import kotlinx.coroutines.launch

@Composable
fun MoreScreen(onNavigate: (String) -> Unit, uploadsActive: Int) {
    val me = LocalMe.current
    val stats = LocalStats.current
    val pickFiles = LocalPickFiles.current
    val c = LocalContainer.current
    val local = c.session.localOnly
    val rev by c.library.changes.collectAsStateWithLifecycle()
    val onlyHere = remember(rev) { c.library.all().count { !c.phone.waits(it) } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().clickable { onNavigate("settings/profile") }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Initials(me.displayName, 48.dp)
            Spacer(Modifier.width(14.dp))
            Column {
                Text(me.displayName, style = MaterialTheme.typography.titleMedium)
                Text(if (local) "On this phone only, no server" else me.email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider()
        Item(Icons.Outlined.UploadFile, if (local) "Add files" else "Upload files", "PDFs, photos and Office files from this phone") { pickFiles() }
        if (local) {
            Item(Icons.Outlined.DeleteOutline, "Trash", stats?.trash?.takeIf { it > 0 }?.let { plural(it, "document") }) { onNavigate("trash") }
            Item(Icons.Outlined.Settings, "Settings", "Connect a server, save a copy, scanner, app lock") { onNavigate("settings") }
            Spacer(Modifier.height(24.dp))
            return@Column
        }
        Item(Icons.Outlined.CloudUpload, "Uploads", when {
            uploadsActive > 0 -> "$uploadsActive in progress"
            onlyHere > 0 -> "${plural(onlyHere, "document")} only on this phone"
            else -> "Waiting and finished uploads"
        }) { onNavigate("uploads") }
        Item(Icons.Outlined.Notifications, "Notifications", null) { onNavigate("notifications") }
        Item(Icons.Outlined.CollectionsBookmark, "Collections", "Related documents kept together: the car, the house, a trip") { onNavigate("collections") }
        Item(Icons.Outlined.Bookmark, "Saved views", "Your saved searches and filters") { onNavigate("settings/views") }
        Item(Icons.Outlined.DeleteOutline, "Trash", stats?.trash?.takeIf { it > 0 }?.let { "$it document${if (it == 1) "" else "s"}" }) { onNavigate("trash") }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Spaces", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            TextButton({ onNavigate("spaces") }) { Text("Manage") }
        }
        me.spaces.forEach { s ->
            Row(Modifier.fillMaxWidth().clickable { onNavigate("space/${s.id}") }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                SpaceDot(s, size = 10.dp)
                Spacer(Modifier.width(12.dp))
                Text(s.label, Modifier.weight(1f))
                Text("%,d".format(s.documentCount), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Item(Icons.Outlined.Settings, "Settings", "Profile, security, notifications, tokens") { onNavigate("settings") }
        if (me.isAdmin) Item(Icons.Outlined.AdminPanelSettings, "Administration", "Users, workers, AI, sign-in, email, system") { onNavigate("admin") }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Item(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, subtitle: String?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
    }
}

/** What a change made offline was about: "Title, tags". */
private fun what(c: Change): String = when (c.kind) {
    "trash" -> "Move to Trash"
    "restore" -> "Restore from Trash"
    "note" -> "Note: ${c.note}"
    else -> c.update.keys.map(::detailName).distinct().joinToString(", ").replaceFirstChar { it.uppercase() }
}

private fun detailName(k: String) = when (k) {
    "document_date" -> "date"
    "correspondent_name" -> "sender"
    "document_type_name" -> "type"
    "add_tag_names", "remove_tag_names" -> "tags"
    "physical_location" -> "place of the paper original"
    "custom_fields" -> "fields"
    "inbox" -> "reviewed"
    else -> k
}

private fun shown(v: JsonElement?): String = (v as? JsonPrimitive)?.contentOrNull?.ifBlank { null } ?: if (v is kotlinx.serialization.json.JsonObject) v.values.joinToString(", ") { shown(it) } else "nothing"

/** A change made offline: waiting to be sent, or refused and waiting for a decision. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChangeRow(ch: Change, onOpen: () -> Unit, onMine: () -> Unit, onDrop: () -> Unit) {
    val error = ch.error
    Column(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (error != null) Icon(Icons.Outlined.ErrorOutline, null, tint = MaterialTheme.colorScheme.error) else Icon(Icons.Outlined.Edit, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(ch.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                Text(what(ch) + if (error == null) " · waiting to be sent" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                ch.theirs?.forEach { (k, v) ->
                    Text("${detailName(k).replaceFirstChar { it.uppercase() }}: yours is “${shown(ch.update[k])}”, on the server it's “${shown(v)}”", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (error != null) FlowRow(Modifier.padding(top = 6.dp, start = 36.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onMine) { Text(if (ch.theirs != null) "Use mine" else "Try again") }
            TextButton(onDrop) { Text(if (ch.theirs != null) "Keep the server's" else "Give up") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun UploadsScreen(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val c = LocalContainer.current
    val items by c.uploads.items.collectAsStateWithLifecycle()
    val changes by (c.phone.mirror?.changes ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsStateWithLifecycle()
    val rev by c.library.changes.collectAsStateWithLifecycle()
    val onlyHere = remember(rev) { c.library.all().filterNot(c.phone::waits).map { it.doc.id } }
    var sending by remember { mutableStateOf<List<String>?>(null) }
    val confirm = rememberConfirmation()
    sending?.let { SendToServerDialog(it, onDismiss = { sending = null }) }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(title = { Text("Uploads") }, navigationIcon = { BackButton(onBack) }, actions = {
            if (items.any { it.status == "done" }) TextButton({ c.uploads.clearFinished() }) { Text("Clear finished") }
        })
        if (items.isEmpty() && changes.isEmpty() && onlyHere.isEmpty()) EmptyState(Icons.Outlined.CloudUpload, "Nothing uploading", "Scans and shared files are sent from here. They keep going if the connection drops.")
        else LazyColumn(Modifier.fillMaxSize()) {
            if (onlyHere.isNotEmpty()) item(key = "only-here") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.PhoneAndroid, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(12.dp))
                    Text("${plural(onlyHere.size, "document")} only on this phone", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextButton({ sending = onlyHere }) { Text("Upload") }
                }
            }
            items(changes, key = { "change-${it.id}" }) { ch ->
                ChangeRow(ch, onOpen = { onOpen(ch.docId) }, onMine = { c.phone.keepMine(ch.id); c.uploads.schedule(now = true) }, onDrop = {
                    confirm.ask("Give up this change?", "“${ch.title}” stays as it is on the server.", "Give up the change", true) { c.phone.dropChange(ch.id); c.uploads.schedule(now = true) }
                })
                HorizontalDivider()
            }
            items(items.reversed(), key = { it.id }) { u ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val (icon, tint) = when (u.status) {
                            "done" -> Icons.Outlined.CheckCircle to MaterialTheme.colorScheme.primary
                            "error" -> Icons.Outlined.ErrorOutline to MaterialTheme.colorScheme.error
                            "duplicate" -> Icons.Outlined.ContentCopy to androidx.compose.ui.graphics.Color(0xFFB77900)
                            else -> Icons.Outlined.CloudUpload to MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Icon(icon, null, tint = tint)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(u.title ?: u.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                when (u.status) {
                                    "done" -> if (c.session.serverReadsText) "Uploaded · reading the text…" else "Uploaded"
                                    "queued" -> if (c.library.get(u.localId)?.ocr == "pending") "Reading the text on this phone…" else u.error ?: "Waiting · ${formatBytes(u.size)}"
                                    "uploading" -> "${(u.progress * 100).toInt()}% of ${formatBytes(u.size)}"
                                    "duplicate" -> "Already ${if (u.duplicateInTrash) "in the server's Trash" else "on the server"}: ${u.duplicateTitle ?: "a copy"}"
                                    else -> u.error ?: "Failed"
                                },
                                style = MaterialTheme.typography.bodySmall, color = if (u.status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
                            )
                        }
                        when (u.status) {
                            "error" -> IconButton({ c.uploads.retry(u.id) }) { Icon(Icons.Outlined.Refresh, "Try again") }
                            "done" -> TextButton({ u.docId?.let(onOpen) }) { Text("Open") }
                        }
                        // Stopping an upload never deletes the only copy.
                        if (u.status != "done") IconButton({
                            confirm.ask("Don't upload “${u.title ?: u.name}”?", "It stays on this phone, in Documents. You can upload it later.", "Keep on this phone") { c.uploads.keepHere(u.id) }
                        }) { Icon(Icons.Outlined.Close, "Don't upload") }
                    }
                    if (u.status == "uploading") LinearProgressIndicator(progress = { u.progress }, Modifier.fillMaxWidth().padding(top = 8.dp))
                    if (u.status == "duplicate") FlowRow(Modifier.padding(top = 6.dp, start = 36.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (u.duplicateOfId != null && !u.duplicateInTrash) FilledTonalButton({
                            confirm.ask("Use the document on the server?", "It gets this one's tags and notes, and any details it doesn't have yet. This copy is then removed from the phone.", "Use it") { c.uploads.useExisting(u.id) }
                        }) { Text("Use that one") }
                        u.duplicateOfId?.let { id -> TextButton({ onOpen(id) }) { Text("Open it") } }
                        TextButton({ c.uploads.retry(u.id, allowDuplicate = true) }) { Text("Upload anyway") }
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationsScreen(onBack: () -> Unit, onOpenDoc: (String) -> Unit) {
    val c = LocalContainer.current
    var list by remember { mutableStateOf<List<Notification>?>(null) }
    var unread by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun load() {
        try {
            val r = c.repo.notifications()
            list = r.items
            unread = r.unread
        } catch (e: Exception) {
            error = e.friendly()
        }
    }
    LaunchedEffect(Unit) { load() }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(title = { Text("Notifications") }, navigationIcon = { BackButton(onBack) }, actions = {
            if (unread > 0) TextButton({ scope.launch { runCatching { c.repo.markNotificationsRead() }; load() } }) { Text("Mark all read") }
        })
        val l = list
        when {
            l == null && error != null -> ErrorState(error!!) { error = null; scope.launch { load() } }
            l == null -> LoadingBox()
            l.isEmpty() -> EmptyState(Icons.Outlined.Notifications, "You're all caught up")
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(l, key = { it.id }) { n ->
                    Row(Modifier.fillMaxWidth().clickable {
                        scope.launch {
                            if (n.readAt == null) runCatching { c.repo.markNotificationsRead(listOf(n.id)) }
                            Regex("/documents/([0-9a-fA-F-]{36})").find(n.link)?.let { onOpenDoc(it.groupValues[1]) }
                            load()
                        }
                    }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
                        Box(Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape).let { if (n.readAt == null) it.background(MaterialTheme.colorScheme.primary) else it })
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(n.title, style = MaterialTheme.typography.titleSmall)
                            if (n.body.isNotBlank()) Text(n.body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
                            Text(timeAgo(n.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
