package dev.seo1.canister.ui.gallery

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.seo1.canister.R
import dev.seo1.canister.container
import dev.seo1.canister.data.api.ApiException
import dev.seo1.canister.data.api.ExifInfo
import dev.seo1.canister.data.api.MediaItem
import dev.seo1.canister.data.repo.PiEvent
import dev.seo1.canister.data.repo.PiRepository
import dev.seo1.canister.ui.components.CenterLoading
import dev.seo1.canister.ui.components.ErrorBox
import dev.seo1.canister.ui.components.LabelValue
import dev.seo1.canister.ui.components.SectionCard
import dev.seo1.canister.ui.components.SwitchRow
import dev.seo1.canister.ui.components.errorMessage
import dev.seo1.canister.ui.components.errorText
import dev.seo1.canister.ui.components.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.EditCalendar
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import dev.seo1.canister.data.api.CardAction
import dev.seo1.canister.ui.components.ConfirmActionDialog
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

// ---------------------------------------------------------------- 썸네일

/** 내려받은 썸네일 (약 24 MB). 키: 기기/경로/크기 */
private object ThumbCache : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

/** 없는 썸네일(영상 등)을 매번 다시 묻지 않도록 */
private val noThumb = java.util.Collections.synchronizedSet(HashSet<String>())

@Composable
private fun Thumb(repo: PiRepository, deviceId: String, item: MediaItem, size: Int, modifier: Modifier, contentScale: ContentScale) {
    val key = "$deviceId/${item.path}/$size"
    val bmp by produceState(ThumbCache.get(key), key) {
        if (value != null || key in noThumb) return@produceState
        repo.call { thumb(deviceId, item.path, size) }.onSuccess { bytes ->
            if (bytes == null) {
                noThumb += key
            } else {
                val img = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }
                if (img != null) {
                    ThumbCache.put(key, img)
                    value = img
                }
            }
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) {
            Image(b, null, Modifier.fillMaxSize(), contentScale = contentScale)
        } else if (item.kind == "video") {
            Icon(Icons.Filled.Movie, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---------------------------------------------------------------- 묶기

/** 화면의 한 칸. RAW+JPG 로 같이 찍은 건 한 칸으로 묶고, 고르면 둘 다 간다. */
private data class Tile(val key: String, val shown: MediaItem, val members: List<MediaItem>) {
    val pair get() = members.size > 1
    /** 촬영 시각 (EXIF, 보정 반영). 모르면 파일 시각 */
    val time: java.time.LocalDateTime = members.firstNotNullOfOrNull { m ->
        m.taken?.let { runCatching { java.time.LocalDateTime.parse(it) }.getOrNull() }
    } ?: java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli((shown.mtime * 1000).toLong()), java.time.ZoneId.systemDefault())
}

private fun tilesOf(items: List<MediaItem>): List<Tile> {
    val groups = LinkedHashMap<String, MutableList<MediaItem>>()
    for (it in items) {
        val dir = it.path.substringBeforeLast('/', "")
        val stem = it.name.substringBeforeLast('.').uppercase()
        val k = if (it.kind == "photo") "$dir/$stem" else it.path
        groups.getOrPut(k) { mutableListOf() } += it
    }
    return groups.map { (k, m) ->
        val shown = m.firstOrNull { !it.raw } ?: m.first()
        Tile(k, shown, m)
    }.sortedWith(compareByDescending<Tile> { it.time }.thenBy { it.key })
}

private enum class Filter { ALL, PHOTO, VIDEO }

private val dayFmt = java.time.format.DateTimeFormatter.ofPattern("M월 d일 (E)", Locale.KOREAN)
private fun dayOf(t: java.time.LocalDateTime): String = t.format(dayFmt)

// ---------------------------------------------------------------- 화면

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(initialDeviceId: String?, showMessage: (String) -> Unit) {
    val ctx = LocalContext.current
    val repo = ctx.container.repo
    val live by repo.live.collectAsState()
    val scope = rememberCoroutineScope()
    val device = live.device(initialDeviceId) ?: live.devices.firstOrNull()
    val id = device?.id

    var items by remember(id) { mutableStateOf<List<MediaItem>?>(null) }
    var error by remember(id) { mutableStateOf<Throwable?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var filter by rememberSaveable { mutableStateOf(Filter.ALL) }
    val selected = remember(id) { mutableStateMapOf<String, Tile>() }
    var detail by remember { mutableStateOf<Tile?>(null) }
    var sending by remember { mutableStateOf(false) }
    // 업로드 때 적용할 EXIF 보정 (경로 → 보정)
    var edits by remember(id) { mutableStateOf<Map<String, JsonObject>>(emptyMap()) }
    var editsReload by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<List<MediaItem>?>(null) }
    var deleting by remember { mutableStateOf<List<MediaItem>?>(null) }
    LaunchedEffect(id, editsReload) {
        if (id == null) return@LaunchedEffect
        repo.call { exifEdits(id) }.onSuccess { r -> edits = r.items.associate { it.path to it.edit } }
    }

    LaunchedEffect(id, reload) {
        if (id == null) return@LaunchedEffect
        error = null
        repo.call { media(id) }.onSuccess { items = it.items }.onFailure { error = it }
    }
    // 다른 작업 때문에 못 읽었으면, 그 작업이 끝날 때 다시
    val busy = (error as? ApiException)?.code == "device_busy"
    LaunchedEffect(busy, live.state) {
        if (busy && live.state !in dev.seo1.canister.data.api.PiState.BUSY_CARD && live.state !in dev.seo1.canister.data.api.PiState.UPLOADING) reload++
    }
    val currentId by rememberUpdatedState(id)
    LaunchedEffect(Unit) {
        repo.events.collect { ev ->
            if (ev is PiEvent.SelectDone && ev.ev.device_id == currentId) {
                val f = ev.ev
                val sent = f.copied + f.uploaded + f.exists
                showMessage(
                    (if (f.failed > 0) ctx.getString(R.string.gallery_sent_failed, sent, f.failed) else ctx.getString(R.string.gallery_sent, sent)) +
                        " · " + ctx.getString(R.string.gallery_sent_detail, f.copied, f.uploaded, f.exists),
                )
                if (f.failed == 0) selected.clear()
            }
        }
    }

    if (id == null) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.PhotoLibrary, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.tools_no_card), style = MaterialTheme.typography.titleLarge)
        }
        return
    }

    val all = items
    val tiles = remember(all, filter) {
        tilesOf(all.orEmpty().filter {
            when (filter) {
                Filter.ALL -> true
                Filter.PHOTO -> it.kind == "photo"
                Filter.VIDEO -> it.kind == "video"
            }
        })
    }

    Column(Modifier.fillMaxSize()) {
        // 보내는 중
        live.select?.takeIf { it.device_id == id }?.let { p ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.gallery_sending, p.done, p.total) + (p.current?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LinearProgressIndicator(progress = { if (p.total > 0) p.done / p.total.toFloat() else 0f }, Modifier.fillMaxWidth())
            }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(Filter.ALL to R.string.gallery_all, Filter.PHOTO to R.string.gallery_photos, Filter.VIDEO to R.string.gallery_videos)
                .forEach { (f, label) -> FilterChip(filter == f, { filter = f }, label = { Text(stringResource(label)) }) }
        }

        Box(Modifier.weight(1f)) {
            when {
                all == null && error != null -> Column(Modifier.padding(16.dp)) {
                    ErrorBox(if (busy) stringResource(R.string.gallery_busy) else errorText(error), { reload++ })
                }
                all == null -> CenterLoading()
                tiles.isEmpty() -> Text(stringResource(R.string.gallery_empty), Modifier.padding(24.dp))
                else -> {
                    val selecting = selected.isNotEmpty()
                    LazyVerticalGrid(
                        GridCells.Adaptive(104.dp),
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 96.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        var lastDay: String? = null
                        val rows = mutableListOf<Any>()
                        for (t in tiles) {
                            val d = dayOf(t.time)
                            if (d != lastDay) { rows += d; lastDay = d }
                            rows += t
                        }
                        items(rows, key = { if (it is Tile) it.key else "day:$it" },
                            span = { if (it is String) GridItemSpan(maxLineSpan) else GridItemSpan(1) }) { row ->
                            if (row is String) {
                                Text(row, Modifier.padding(start = 4.dp, top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall)
                            } else {
                                val t = row as Tile
                                val isSel = t.key in selected
                                TileView(
                                    repo, id, t, isSel, selecting, edited = t.members.any { it.path in edits },
                                    onClick = {
                                        if (selecting) { if (isSel) selected.remove(t.key) else selected[t.key] = t } else detail = t
                                    },
                                    onLongClick = { if (isSel) selected.remove(t.key) else selected[t.key] = t },
                                )
                            }
                        }
                    }
                }
            }

            // 선택 막대
            if (selected.isNotEmpty()) {
                Surface(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp),
                    shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.secondaryContainer, tonalElevation = 3.dp,
                ) {
                    Row(Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { selected.clear() }) { Icon(Icons.Filled.Close, stringResource(R.string.gallery_clear)) }
                        Text(stringResource(R.string.gallery_selected_short, selected.values.sumOf { it.members.size }),
                            Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false,
                            overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { tiles.forEach { selected[it.key] = it } }) {
                            Icon(Icons.Filled.SelectAll, stringResource(R.string.gallery_select_all))
                        }
                        val chosen = selected.values.flatMap { it.members }
                        IconButton(onClick = { editing = chosen }, enabled = chosen.any { it.kind == "photo" }) {
                            Icon(Icons.Filled.EditCalendar, stringResource(R.string.gallery_edit_dates))
                        }
                        IconButton(onClick = { deleting = chosen }, enabled = live.select == null) {
                            Icon(Icons.Filled.Delete, stringResource(R.string.gallery_delete))
                        }
                        Button(onClick = { sending = true }, enabled = live.select == null) {
                            Icon(Icons.Filled.Send, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.gallery_send_short), Modifier.padding(start = 6.dp), maxLines = 1)
                        }
                    }
                }
            }
        }
    }

    detail?.let { t ->
        DetailDialog(repo, id, t, isSelected = t.key in selected, edit = t.members.firstNotNullOfOrNull { edits[it.path] },
            onToggle = { if (t.key in selected) selected.remove(t.key) else selected[t.key] = t },
            onEdit = { editing = t.members },
            onDelete = { deleting = t.members },
            onClose = { detail = null })
    }

    editing?.let { files ->
        val photos = files.filter { it.kind == "photo" }
        EditSheet(
            repo, id, photos, skippedVideos = files.size - photos.size, edits = edits,
            onDismiss = { editing = null },
            onSave = { exif ->
                val shots = photos.map { it.path.substringBeforeLast('.') }.distinct().size
                scope.launch {
                    repo.call {
                        setExifEdits(id, buildJsonObject {
                            put("files", JsonArray(photos.map { JsonPrimitive(it.path) }))
                            put("exif", exif)
                        })
                    }.onSuccess {
                        editing = null
                        editsReload++
                        showMessage(ctx.getString(if (exif.isEmpty()) R.string.edit_cleared else R.string.edit_saved, shots))
                    }.onFailure { showMessage(errorMessage(ctx, it)) }
                }
            },
        )
    }

    deleting?.let { files ->
        ConfirmActionDialog(
            action = CardAction.DELETE_MEDIA, deviceId = id,
            body = buildJsonObject { put("files", JsonArray(files.map { JsonPrimitive(it.path) })) },
            title = stringResource(R.string.delete_media_title, files.size),
            confirmLabel = stringResource(R.string.delete_media_confirm),
            onDismiss = { deleting = null },
            onFinished = { ev ->
                deleting = null
                if (ev.ok) {
                    showMessage(ctx.getString(R.string.delete_media_done, ev.result?.get("deleted")?.jsonPrimitive?.intOrNull ?: 0))
                    selected.clear()
                    detail = null
                } else {
                    showMessage(ev.error?.message ?: ctx.getString(R.string.tool_failed, ctx.getString(R.string.action_delete_media)))
                }
                reload++
                editsReload++
            },
        ) { prep ->
            Text(stringResource(R.string.delete_media_count, prep.delete_count ?: 0, formatBytes(prep.delete_bytes ?: 0)),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.delete_media_note), style = MaterialTheme.typography.bodySmall)
        }
    }

    if (sending) {
        SendSheet(
            repo, files = selected.values.flatMap { it.members.map { m -> m.path } },
            onDismiss = { sending = false },
            onSend = { body ->
                sending = false
                scope.launch {
                    repo.call { selectExport(id, body) }.onFailure { showMessage(errorMessage(ctx, it)) }
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TileView(repo: PiRepository, deviceId: String, t: Tile, selected: Boolean, selecting: Boolean, edited: Boolean,
                     onClick: () -> Unit, onLongClick: () -> Unit) {
    val desc = t.members.joinToString(", ") { it.name }
    Box(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(if (selected) 16.dp else 4.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .semantics { contentDescription = desc; this.selected = selected },
    ) {
        Thumb(repo, deviceId, t.shown, 240, Modifier.fillMaxSize().padding(if (selected) 8.dp else 0.dp)
            .clip(RoundedCornerShape(if (selected) 12.dp else 0.dp)), ContentScale.Crop)
        if (t.pair || t.shown.kind == "video") {
            Text(
                if (t.pair) stringResource(R.string.gallery_raw_jpg) else stringResource(R.string.kind_video),
                Modifier.align(Alignment.BottomStart).padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
                color = Color.White, style = MaterialTheme.typography.labelSmall,
            )
        }
        if (edited) {
            Icon(
                Icons.Filled.EditCalendar, stringResource(R.string.edit_badge),
                Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp)
                    .background(MaterialTheme.colorScheme.tertiaryContainer, CircleShape).padding(3.dp),
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
        if (selecting) {
            Icon(
                if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
                Modifier.align(Alignment.TopStart).padding(6.dp).size(24.dp)
                    .background(if (selected) Color.White else Color.Black.copy(alpha = 0.25f), CircleShape),
                tint = if (selected) MaterialTheme.colorScheme.primary else Color.White,
            )
        }
    }
}

// ---------------------------------------------------------------- 크게 보기 + EXIF

@Composable
private fun DetailDialog(repo: PiRepository, deviceId: String, t: Tile, isSelected: Boolean, edit: JsonObject?,
                         onToggle: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit, onClose: () -> Unit) {
    var shown by remember(t.key) { mutableStateOf(t.shown) }
    val exif by produceState<Result<ExifInfo>?>(null, shown.path) {
        value = repo.call { exif(deviceId, shown.path) }
    }
    var allOpen by remember { mutableStateOf(false) }
    var playing by remember(shown.path) { mutableStateOf(false) }
    var fullOpen by remember(shown.path) { mutableStateOf(false) }
    if (fullOpen) FullImage(repo, deviceId, shown, onClose = { fullOpen = false })
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.close)) }
                    Text(shown.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    FilterChip(isSelected, onToggle, label = { Text(stringResource(if (isSelected) R.string.gallery_selected else R.string.gallery_select)) },
                        leadingIcon = { if (isSelected) Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp)) })
                }
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
                    item {
                        if (playing && shown.kind == "video") {
                            VideoPlayer(repo, deviceId, shown, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                        } else {
                            Box(contentAlignment = Alignment.Center) {
                                Thumb(repo, deviceId, shown, 1280, Modifier.fillMaxWidth().aspectRatio(1.5f), ContentScale.Fit)
                                if (shown.kind == "video") {
                                    FilledIconButton(onClick = { playing = true }, Modifier.size(72.dp)) {
                                        Icon(Icons.Filled.PlayArrow, stringResource(R.string.gallery_play), Modifier.size(40.dp))
                                    }
                                }
                            }
                        }
                    }
                    item {
                        FlowRow(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (shown.kind == "photo") {
                                OutlinedButton(onClick = { fullOpen = true }) {
                                    Icon(Icons.Filled.ZoomIn, null, Modifier.size(18.dp))
                                    Text(stringResource(if (shown.raw) R.string.gallery_full_raw else R.string.gallery_full),
                                        Modifier.padding(start = 8.dp))
                                }
                                OutlinedButton(onClick = onEdit) {
                                    Icon(Icons.Filled.EditCalendar, null, Modifier.size(18.dp))
                                    Text(stringResource(R.string.gallery_edit), Modifier.padding(start = 8.dp))
                                }
                            }
                            OutlinedButton(onClick = onDelete,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                Icon(Icons.Filled.Delete, null, Modifier.size(18.dp))
                                Text(stringResource(R.string.gallery_delete), Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    if (edit != null) {
                        item {
                            Surface(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                                shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
                                Text(stringResource(R.string.edit_pending, describeEdit(edit)), Modifier.padding(12.dp),
                                    color = MaterialTheme.colorScheme.onTertiaryContainer, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    if (t.pair) {
                        item {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                t.members.forEach { m ->
                                    FilterChip(m.path == shown.path, { shown = m }, label = { Text(m.name.substringAfterLast('.')) })
                                }
                            }
                        }
                    }
                    item {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            LabelValue(stringResource(R.string.stat_bytes), formatBytes(shown.size))
                            when (val r = exif) {
                                null -> Text(stringResource(R.string.gallery_exif_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                else -> r.onSuccess { info ->
                                    info.summary.forEach { LabelValue(it.label, it.value) }
                                }.onFailure { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                    exif?.getOrNull()?.let { info ->
                        item {
                            TextButton(onClick = { allOpen = !allOpen }, Modifier.padding(horizontal = 8.dp)) {
                                Text(stringResource(R.string.gallery_exif_all))
                            }
                        }
                        if (allOpen) {
                            info.groups.forEach { g ->
                                item(key = "g:${g.group}") {
                                    Text(g.group, Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall)
                                }
                                items(g.tags, key = { "t:${g.group}:${it.name}" }) { tag ->
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
                                        Text(tag.name, Modifier.weight(0.45f), style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(tag.value, Modifier.weight(0.55f), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 보내기

private val EDIT_ORDER = listOf("Artist", "Copyright", "ImageDescription", "UserComment", "Rating", "DateTimeOriginal")
private val EDIT_LABELS = mapOf("Artist" to "작가", "Copyright" to "저작권", "ImageDescription" to "설명",
    "UserComment" to "메모", "Rating" to "별점 (0~5)", "DateTimeOriginal" to "촬영 시각 (YYYY:MM:DD HH:MM:SS)")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SendSheet(repo: PiRepository, files: List<String>, onDismiss: () -> Unit, onSend: (kotlinx.serialization.json.JsonObject) -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var dest by remember { mutableStateOf<String?>(null) }
    var askFolder by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        repo.call { settings() }.onSuccess { s ->
            val v = s.values
            val root = v["drive_root"]?.jsonPrimitive?.contentOrNull ?: "RPi-Uploads"
            dest = v["select_drive_dir"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "$root/Select"
            askFolder = v["select_ask_folder"]?.jsonPrimitive?.contentOrNull == "true"
        }
    }
    var folder by rememberSaveable { mutableStateOf("") }
    var shiftOn by rememberSaveable { mutableStateOf(false) }
    var plus by rememberSaveable { mutableStateOf(true) }
    var hours by rememberSaveable { mutableStateOf("") }
    var minutes by rememberSaveable { mutableStateOf("") }
    var stripGps by rememberSaveable { mutableStateOf(false) }
    var fieldsOpen by rememberSaveable { mutableStateOf(false) }
    val fields = remember { mutableStateMapOf<String, String>() }

    val h = hours.toIntOrNull() ?: if (hours.isBlank()) 0 else null
    val m = minutes.toIntOrNull() ?: if (minutes.isBlank()) 0 else null
    val shiftSec = if (shiftOn && h != null && m != null) (h * 3600 + m * 60) * (if (plus) 1 else -1) else 0
    val edits = shiftSec != 0 || stripGps || fields.values.any { it.isNotBlank() }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.send_title), style = MaterialTheme.typography.headlineSmall)
            LabelValue(stringResource(R.string.send_dest), (dest ?: "…") + if (askFolder && folder.isNotBlank()) "/${folder.trim()}" else "")
            if (askFolder) {
                OutlinedTextField(folder, { folder = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.send_folder)) }, placeholder = { Text(stringResource(R.string.send_folder_hint)) })
            }
            HorizontalDivider()
            Text(stringResource(R.string.send_exif), style = MaterialTheme.typography.titleSmall)
            SwitchRow(shiftOn, { shiftOn = it }) { Text(stringResource(R.string.send_shift), Modifier.weight(1f)) }
            if (shiftOn) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(plus, { plus = true }, label = { Text("+") })
                    FilterChip(!plus, { plus = false }, label = { Text("−") })
                    OutlinedTextField(hours, { hours = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), singleLine = true,
                        label = { Text(stringResource(R.string.send_shift_hours)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = h == null)
                    OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(4) }, Modifier.weight(1f), singleLine = true,
                        label = { Text(stringResource(R.string.send_shift_minutes)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = m == null)
                }
                Text(stringResource(R.string.send_shift_example), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SwitchRow(stripGps, { stripGps = it }) { Text(stringResource(R.string.send_strip_gps), Modifier.weight(1f)) }
            SwitchRow(fieldsOpen, { fieldsOpen = it }) { Text(stringResource(R.string.send_fields), Modifier.weight(1f)) }
            if (fieldsOpen) {
                EDIT_ORDER.forEach { k ->
                    OutlinedTextField(fields[k] ?: "", { fields[k] = it.replace("\n", " ").take(300) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(EDIT_LABELS[k] ?: k) }, placeholder = { Text(stringResource(R.string.send_field_keep)) },
                        keyboardOptions = if (k == "Rating") KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default)
                }
            }
            if (edits) {
                Text(stringResource(R.string.send_edit_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Button(
                onClick = {
                    onSend(buildJsonObject {
                        put("files", JsonArray(files.map { JsonPrimitive(it) }))
                        if (askFolder && folder.isNotBlank()) put("folder", folder.trim())
                        if (edits) put("exif", buildJsonObject {
                            if (shiftSec != 0) put("shift_sec", shiftSec)
                            if (stripGps) put("strip_gps", true)
                            val set = fields.filterValues { it.isNotBlank() }
                            if (set.isNotEmpty()) put("set", buildJsonObject { set.forEach { (k, v) -> put(k, v.trim()) } })
                        })
                    })
                },
                enabled = h != null && m != null && dest != null,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(stringResource(R.string.send_go, files.size)) }
            Spacer(Modifier.height(16.dp))
        }
    }
}

// ---------------------------------------------------------------- EXIF 보정 (업로드 때 적용)

private val DT_FMT = java.time.format.DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
private fun parseDt(s: String?): java.time.LocalDateTime? =
    s?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { java.time.LocalDateTime.parse(it, DT_FMT) }.getOrNull() }

private fun formatShift(sec: Long): String {
    var r = kotlin.math.abs(sec)
    val d = r / 86400; r %= 86400
    val h = r / 3600; r %= 3600
    val m = r / 60; val s = r % 60
    val parts = listOfNotNull(d.takeIf { it > 0 }?.let { "${it}일" }, h.takeIf { it > 0 }?.let { "${it}시간" },
        m.takeIf { it > 0 }?.let { "${it}분" }, s.takeIf { it > 0 }?.let { "${it}초" })
    return (if (sec < 0) "−" else "+") + parts.ifEmpty { listOf("0분") }.joinToString(" ")
}

@Composable
private fun describeEdit(e: JsonObject): String {
    val parts = mutableListOf<String>()
    e["shift_sec"]?.jsonPrimitive?.longOrNull?.takeIf { it != 0L }?.let { parts += stringResource(R.string.edit_desc_shift, formatShift(it)) }
    val set = e["set"] as? JsonObject
    set?.get("DateTimeOriginal")?.jsonPrimitive?.contentOrNull?.let { parts += stringResource(R.string.edit_desc_set, it) }
    if (e["strip_gps"]?.jsonPrimitive?.booleanOrNull == true) parts += stringResource(R.string.edit_desc_gps)
    val others = set?.keys?.filter { it != "DateTimeOriginal" }?.map { EDIT_LABELS[it]?.substringBefore(" (") ?: it }.orEmpty()
    if (others.isNotEmpty()) parts += stringResource(R.string.edit_desc_fields, others.joinToString(", "))
    return parts.joinToString(" · ")
}

private enum class DateMode { KEEP, SHIFT, SET }

/** 고른 사진(들)의 보정. 한 장이면 촬영 시각을 그대로 지정, 여러 장이면 기준 사진을 맞춘 만큼 모두 옮긴다. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun EditSheet(repo: PiRepository, deviceId: String, photos: List<MediaItem>, skippedVideos: Int,
                      edits: Map<String, JsonObject>, onDismiss: () -> Unit, onSave: (JsonObject) -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val shots = remember(photos) { photos.map { it.path.substringBeforeLast('.') }.distinct().size }
    val single = shots == 1
    val ref = remember(photos) { photos.minByOrNull { it.mtime } }
    // 기준 사진의 지금 촬영 시각: null = 읽는 중, "" = 없음
    val refDt by produceState<String?>(null, ref?.path) {
        value = ref?.let { r -> repo.call { exif(deviceId, r.path) }.getOrNull()?.summary?.firstOrNull { it.key == "DateTimeOriginal" }?.value } ?: ""
    }
    val existing = photos.filter { it.path in edits }
    val existingShots = existing.map { it.path.substringBeforeLast('.') }.distinct().size
    // 고른 사진의 보정이 모두 같으면 그것으로 채워 둔다
    val cur = remember(photos) { photos.map { edits[it.path] }.distinct().singleOrNull() }
    val curSet = cur?.get("set") as? JsonObject
    val curDto = curSet?.get("DateTimeOriginal")?.jsonPrimitive?.contentOrNull
    val curShift = cur?.get("shift_sec")?.jsonPrimitive?.longOrNull ?: 0L

    var mode by remember { mutableStateOf(when { curDto != null -> DateMode.SET; curShift != 0L -> DateMode.SHIFT; single -> DateMode.KEEP; else -> DateMode.SHIFT }) }
    var plus by remember { mutableStateOf(curShift >= 0) }
    val a = kotlin.math.abs(curShift)
    var days by remember { mutableStateOf(if (a >= 86400) (a / 86400).toString() else "") }
    var hours by remember { mutableStateOf(if (a % 86400 >= 3600) (a % 86400 / 3600).toString() else "") }
    var minutes by remember { mutableStateOf(if (a % 3600 >= 60) (a % 3600 / 60).toString() else "") }
    var setText by remember { mutableStateOf(curDto ?: "") }
    LaunchedEffect(refDt) { if (setText.isBlank() && !refDt.isNullOrBlank()) setText = refDt!! }
    var stripGps by remember { mutableStateOf(cur?.get("strip_gps")?.jsonPrimitive?.booleanOrNull == true) }
    val fields = remember {
        mutableStateMapOf<String, String>().apply {
            curSet?.forEach { (k, v) -> if (k != "DateTimeOriginal") put(k, v.jsonPrimitive.content) }
        }
    }
    var fieldsOpen by remember { mutableStateOf(fields.isNotEmpty()) }

    fun num(s: String): Long? = if (s.isBlank()) 0L else s.toLongOrNull()
    val target = parseDt(setText)
    val shiftSec: Long? = when (mode) {
        DateMode.KEEP -> 0L
        DateMode.SHIFT -> {
            val d = num(days); val h = num(hours); val m = num(minutes)
            if (d != null && h != null && m != null) (d * 86400 + h * 3600 + m * 60) * (if (plus) 1 else -1) else null
        }
        DateMode.SET -> if (single) 0L else parseDt(refDt)?.let { r -> target?.let { java.time.Duration.between(r, it).seconds } }
    }
    val setOne = mode == DateMode.SET && single && target != null && target != parseDt(refDt)
    val anyField = fields.values.any { it.isNotBlank() }
    val canSave = shiftSec != null && (mode != DateMode.SET || target != null) && refDt != null &&
        (setOne || shiftSec != 0L || stripGps || anyField)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (single) stringResource(R.string.edit_title_one) else stringResource(R.string.edit_title_many, shots),
                style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.edit_how), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (skippedVideos > 0) Text(stringResource(R.string.edit_skipped_videos, skippedVideos), style = MaterialTheme.typography.bodySmall)
            if (existingShots > 0 && cur == null) Text(stringResource(R.string.edit_existing, existingShots), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Text(stringResource(R.string.edit_date), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(mode == DateMode.KEEP, { mode = DateMode.KEEP }, label = { Text(stringResource(R.string.edit_date_keep)) })
                FilterChip(mode == DateMode.SHIFT, { mode = DateMode.SHIFT }, label = { Text(stringResource(R.string.edit_date_shift)) })
                FilterChip(mode == DateMode.SET, { mode = DateMode.SET }, label = { Text(stringResource(R.string.edit_date_set)) })
            }
            when (mode) {
                DateMode.KEEP -> {}
                DateMode.SHIFT -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(plus, { plus = true }, label = { Text("+") })
                        FilterChip(!plus, { plus = false }, label = { Text("−") })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(days, { days = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), singleLine = true,
                            label = { Text(stringResource(R.string.edit_days)) }, isError = num(days) == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedTextField(hours, { hours = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), singleLine = true,
                            label = { Text(stringResource(R.string.send_shift_hours)) }, isError = num(hours) == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), singleLine = true,
                            label = { Text(stringResource(R.string.send_shift_minutes)) }, isError = num(minutes) == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    }
                    if (shiftSec != null && shiftSec != 0L && !refDt.isNullOrBlank()) {
                        parseDt(refDt)?.let { r ->
                            Text("${ref?.name}: $refDt → ${r.plusSeconds(shiftSec).format(DT_FMT)}",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                DateMode.SET -> {
                    if (!single && refDt == "") {
                        Text(stringResource(R.string.edit_set_ref_none, ref?.name ?: ""), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    } else {
                        OutlinedTextField(setText, { setText = it.take(19) }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(stringResource(R.string.edit_set_label)) }, isError = target == null,
                            supportingText = { if (target == null) Text(stringResource(R.string.edit_set_bad)) })
                        if (!refDt.isNullOrBlank()) {
                            Text(stringResource(R.string.edit_set_ref, ref?.name ?: "", refDt!!), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (!single && shiftSec != null) {
                            Text(stringResource(R.string.edit_set_many, formatShift(shiftSec)), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            HorizontalDivider()
            SwitchRow(stripGps, { stripGps = it }) { Text(stringResource(R.string.send_strip_gps), Modifier.weight(1f)) }
            SwitchRow(fieldsOpen, { fieldsOpen = it }) { Text(stringResource(R.string.send_fields), Modifier.weight(1f)) }
            if (fieldsOpen) {
                EDIT_ORDER.filter { it != "DateTimeOriginal" }.forEach { k ->
                    OutlinedTextField(fields[k] ?: "", { fields[k] = it.replace("\n", " ").take(300) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(EDIT_LABELS[k] ?: k) }, placeholder = { Text(stringResource(R.string.send_field_keep)) },
                        keyboardOptions = if (k == "Rating") KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default)
                }
            }
            Button(
                onClick = {
                    onSave(buildJsonObject {
                        if (!setOne && shiftSec != null && shiftSec != 0L) put("shift_sec", shiftSec)
                        if (stripGps) put("strip_gps", true)
                        val set = fields.filterValues { it.isNotBlank() }.mapValues { it.value.trim() }.toMutableMap()
                        if (setOne) set["DateTimeOriginal"] = setText.trim()
                        if (set.isNotEmpty()) put("set", buildJsonObject { set.forEach { (k, v) -> put(k, v) } })
                    })
                },
                enabled = canSave,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(stringResource(R.string.edit_save)) }
            if (existing.isNotEmpty()) {
                OutlinedButton(onClick = { onSave(JsonObject(emptyMap())) }, Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.edit_clear))
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

// ---------------------------------------------------------------- 영상 재생 / 원본 보기

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun VideoPlayer(repo: PiRepository, deviceId: String, item: MediaItem, modifier: Modifier) {
    val ctx = LocalContext.current
    val src = remember(item.path) { repo.backend?.mediaSource(deviceId, item.path) }
    if (src == null) {
        Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.gallery_play_unavailable), color = Color.White)
        }
        return
    }
    val player = remember(src.url) {
        androidx.media3.exoplayer.ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                    androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(src.client),
                ),
            )
            .build().apply {
                setMediaItem(androidx.media3.common.MediaItem.fromUri(src.url))
                prepare()
                playWhenReady = true
            }
    }
    androidx.compose.runtime.DisposableEffect(player) { onDispose { player.release() } }
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { c -> androidx.media3.ui.PlayerView(c).apply { this.player = player; setShowBuffering(androidx.media3.ui.PlayerView.SHOW_BUFFERING_ALWAYS) } },
        modifier = modifier.background(Color.Black),
    )
}

/** JPG 는 원본 파일, RAW 는 카메라가 넣어 둔 큰 미리보기. 두 손가락으로 확대, 두 번 눌러 원래대로. */
@Composable
private fun FullImage(repo: PiRepository, deviceId: String, item: MediaItem, onClose: () -> Unit) {
    var sharp by remember(item.path) { mutableStateOf(false) }
    val img by produceState<Result<ImageBitmap?>?>(null, item.path) {
        // 먼저 Pi 가 바로 주는 중간 크기(카메라가 넣어 둔 사본)를 띄우고, 원본이 오면 바꾼다
        ThumbCache.get("$deviceId/${item.path}/1280")?.let { value = Result.success(it) }
            ?: repo.call { thumb(deviceId, item.path, 1280) }.getOrNull()?.let { b ->
                withContext(Dispatchers.Default) { decodeLarge(b) }?.let { value = Result.success(it) }
            }
        val full = if (item.raw) {
            repo.call { thumb(deviceId, item.path, 2560) }
        } else {
            repo.call { original(deviceId, item.path) }
        }.map { bytes -> bytes?.let { withContext(Dispatchers.Default) { decodeLarge(it) } } }
        if (full.getOrNull() != null || value == null) value = full
        sharp = true
    }
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            when (val r = img) {
                null -> CenterLoading(text = stringResource(R.string.gallery_full_loading, formatBytes(item.size)))
                else -> r.onSuccess { b ->
                    if (b == null) {
                        Text(stringResource(R.string.gallery_play_unavailable), Modifier.align(Alignment.Center), color = Color.White)
                    } else {
                        Image(
                            b, item.name,
                            Modifier.fillMaxSize()
                                .pointerInput(Unit) {
                                    detectTapGestures(onDoubleTap = { scale = 1f; offset = androidx.compose.ui.geometry.Offset.Zero })
                                }
                                .pointerInput(Unit) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        scale = (scale * zoom).coerceIn(1f, 8f)
                                        offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
                                    }
                                }
                                .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
                            contentScale = ContentScale.Fit,
                        )
                    }
                }.onFailure { Text(errorText(it), Modifier.align(Alignment.Center).padding(24.dp), color = Color.White) }
            }
            IconButton(onClick = onClose, Modifier.align(Alignment.TopStart).padding(8.dp)) {
                Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White)
            }
            if (img != null && !sharp) {
                Row(Modifier.align(Alignment.BottomCenter).padding(24.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(14.dp), color = Color.White, strokeWidth = 2.dp)
                    Text(stringResource(R.string.gallery_full_loading, formatBytes(item.size)), Modifier.padding(start = 8.dp),
                        color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

/** 긴 변 4096 이하로 줄여 디코딩하고 EXIF 방향대로 돌린다. */
private fun decodeLarge(bytes: ByteArray): ImageBitmap? {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    var sample = 1
    while (maxOf(o.outWidth, o.outHeight) / sample > 4096) sample *= 2
    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val orientation = runCatching {
        android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
            .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
    val deg = when (orientation) {
        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }
    if (deg == 0) return bmp.asImageBitmap()
    val m = android.graphics.Matrix().apply { postRotate(deg.toFloat()) }
    return android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).asImageBitmap()
}
