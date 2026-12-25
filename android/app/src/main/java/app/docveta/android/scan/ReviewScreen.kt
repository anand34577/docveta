package app.docveta.android.scan

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AddAPhoto
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import app.docveta.android.ui.LocalMe
import app.docveta.android.ui.SpaceDot

/** The pages of a scan together: reorder, re-crop, choose a look, name it, pick the space, and send it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewScreen(session: ScanSession, onAddMore: () -> Unit, onEdit: (String) -> Unit, onUploaded: () -> Unit, onBack: () -> Unit) {
    val me = LocalMe.current
    val writable = me.spaces.filter { it.canWrite }
    LaunchedEffect(Unit) {
        // None chosen yet, or one from before this account was connected.
        if (writable.none { it.id == session.spaceId }) session.spaceId = (writable.firstOrNull { it.isPersonal } ?: writable.firstOrNull())?.id
    }
    var spaceMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().imePadding()) {
        TopAppBar(
            title = {
                val n = session.docs.size
                Text((if (n > 1) "$n documents · " else "") + "${session.pages.size} page${if (session.pages.size == 1) "" else "s"}")
            },
            navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to the camera") } },
            actions = { IconButton(onAddMore) { Icon(Icons.Outlined.AddAPhoto, "Add another page") } },
        )
        LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.weight(1f), contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val docs = session.docs
            docs.forEachIndexed { d, docPages ->
            if (docs.size > 1) item(key = "doc-${docPages.first().doc}", span = { GridItemSpan(maxLineSpan) }) {
                Text("Document ${d + 1} · ${docPages.size} page${if (docPages.size == 1) "" else "s"}", Modifier.padding(top = if (d > 0) 8.dp else 0.dp), style = MaterialTheme.typography.titleSmall)
            }
            items(docPages, key = { it.id }) { p ->
                val idx = docPages.indexOf(p)
                Column(Modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(8.dp)) {
                    val bmp by produceState<Bitmap?>(null, p.id, p.quad, p.filter, p.turns) { value = runCatching { session.preview(p, 720) }.getOrNull() }
                    Box(Modifier.fillMaxWidth().aspectRatio(0.75f).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant).clickable { onEdit(p.id) }, contentAlignment = Alignment.Center) {
                        bmp?.let { Image(it.asImageBitmap(), "Page ${idx + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.Fit) } ?: CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Text("${idx + 1}", Modifier.align(Alignment.TopStart).padding(6.dp).background(Color0, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp), color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelSmall)
                        if (!p.detected) Text("Check edges", Modifier.align(Alignment.BottomCenter).padding(6.dp).background(androidx.compose.ui.graphics.Color(0xCCB77900), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp), color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelSmall)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ session.move(p.id, -1) }, enabled = idx > 0, modifier = Modifier.size(36.dp)) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Move earlier", Modifier.size(18.dp)) }
                        IconButton({ onEdit(p.id) }, Modifier.size(36.dp)) { Icon(Icons.Outlined.Crop, "Crop and filter", Modifier.size(18.dp)) }
                        IconButton({ session.remove(p.id); if (session.pages.isEmpty()) onBack() }, Modifier.size(36.dp)) { Icon(Icons.Outlined.Delete, "Delete page", Modifier.size(18.dp)) }
                        IconButton({ session.move(p.id, 1) }, enabled = idx < docPages.lastIndex, modifier = Modifier.size(36.dp)) { Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Move later", Modifier.size(18.dp)) }
                    }
                }
            }
            }
        }
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Look of all pages", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowItems(FilterLabels) { (k, label) ->
                    FilterChip(session.pages.isNotEmpty() && session.pages.all { it.filter == k }, {
                        session.pages.forEach { p -> session.update(p.id) { it.copy(filter = k) } }
                        session.chooseFilterForNew(k)
                    }, label = { Text(label) })
                }
            }
            OutlinedTextField(session.title, { session.title = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Title") })
            if (writable.size > 1) {
                Box {
                    val current = writable.firstOrNull { it.id == session.spaceId }
                    OutlinedButton({ spaceMenu = true }, Modifier.fillMaxWidth()) {
                        SpaceDot(current)
                        Spacer(Modifier.width(8.dp))
                        Text("Save in ${current?.label ?: "…"}")
                    }
                    DropdownMenu(spaceMenu, { spaceMenu = false }) {
                        writable.forEach { s -> DropdownMenuItem(text = { Text(s.label) }, leadingIcon = { SpaceDot(s) }, onClick = { session.spaceId = s.id; spaceMenu = false }) }
                    }
                }
            }
            if (session.docs.any { it.size > 1 }) SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(session.asPdf, { session.asPdf = true }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("One PDF") }
                SegmentedButton(!session.asPdf, { session.asPdf = false }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Separate pages") }
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(!session.lossless, { session.chooseLossless(false) }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Smaller file") }
                SegmentedButton(session.lossless, { session.chooseLossless(true) }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Lossless") }
            }
            if (session.lossless) Text(
                "Every pixel is kept. Black & white pages get smaller and sharper; colour pages can be several times larger.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button({ session.submit(onUploaded) }, Modifier.fillMaxWidth().height(52.dp), enabled = !session.working && session.pages.isNotEmpty(), shape = RoundedCornerShape(14.dp)) {
                if (session.working) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(10.dp))
                    Text("Preparing…")
                } else {
                    // What is sent: a document of one page is always a PDF (see [ScanSession.render]).
                    val docs = session.docs
                    val pictures = if (session.asPdf) 0 else docs.filter { it.size > 1 }.sumOf { it.size }
                    val pdfs = docs.count { session.asPdf || it.size == 1 }
                    val verb = if (writable.any { it.id == app.docveta.android.data.PHONE_SPACE }) "Save" else "Upload"
                    Text(when {
                        pictures > 0 && pdfs == 0 -> "$verb $pictures pictures"
                        pictures > 0 -> "$verb ${pictures + pdfs} files"
                        pdfs > 1 -> "$verb $pdfs PDFs"
                        else -> "$verb as PDF"
                    })
                }
            }
            session.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private val Color0 = androidx.compose.ui.graphics.Color(0x99000000)
