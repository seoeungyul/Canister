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
    val mtime get() = shown.mtime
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
    }
}

private enum class Filter { ALL, PHOTO, VIDEO }

private val dayFmt = SimpleDateFormat("M월 d일 (E)", Locale.KOREAN)
private fun dayOf(t: Double) = dayFmt.format(Date((t * 1000).toLong()))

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
                            val d = dayOf(t.mtime)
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
                                    repo, id, t, isSel, selecting,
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
                        Text(stringResource(R.string.gallery_selected_n, selected.values.sumOf { it.members.size }),
                            Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { tiles.forEach { selected[it.key] = it } }) { Text(stringResource(R.string.gallery_select_all)) }
                        Button(onClick = { sending = true }, enabled = live.select == null) {
                            Icon(Icons.Filled.Send, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.gallery_send), Modifier.padding(start = 6.dp))
                        }
                    }
                }
            }
        }
    }

    detail?.let { t ->
        DetailDialog(repo, id, t, isSelected = t.key in selected,
            onToggle = { if (t.key in selected) selected.remove(t.key) else selected[t.key] = t },
            onClose = { detail = null })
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
private fun TileView(repo: PiRepository, deviceId: String, t: Tile, selected: Boolean, selecting: Boolean,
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
private fun DetailDialog(repo: PiRepository, deviceId: String, t: Tile, isSelected: Boolean, onToggle: () -> Unit, onClose: () -> Unit) {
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
                    if (shown.kind == "photo") {
                        item {
                            OutlinedButton(onClick = { fullOpen = true }, Modifier.padding(start = 16.dp, top = 8.dp)) {
                                Icon(Icons.Filled.ZoomIn, null, Modifier.size(18.dp))
                                Text(stringResource(if (shown.raw) R.string.gallery_full_raw else R.string.gallery_full),
                                    Modifier.padding(start = 8.dp))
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
    val img by produceState<Result<ImageBitmap?>?>(null, item.path) {
        value = if (item.raw) {
            repo.call { thumb(deviceId, item.path, 2560) }
        } else {
            repo.call { original(deviceId, item.path) }
        }.map { bytes -> bytes?.let { withContext(Dispatchers.Default) { decodeLarge(it) } } }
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
