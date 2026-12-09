package dev.seo1.canister.ui.preview

import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.seo1.canister.R
import dev.seo1.canister.container
import dev.seo1.canister.data.api.Plan
import dev.seo1.canister.ui.components.CenterLoading
import dev.seo1.canister.ui.components.ConnectedChoice
import dev.seo1.canister.ui.components.ErrorBox
import dev.seo1.canister.ui.components.LabelValue
import dev.seo1.canister.ui.components.SectionCard
import dev.seo1.canister.ui.components.errorMessage
import dev.seo1.canister.ui.components.errorText
import dev.seo1.canister.ui.components.formatBytes
import dev.seo1.canister.ui.components.kindLabel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

enum class MediaChoice(val types: List<String>) {
    PHOTO(listOf("photo")), VIDEO(listOf("video")), BOTH(listOf("photo", "video"));

    fun overrides() = buildJsonObject { put("media_types", JsonArray(types.map { JsonPrimitive(it) })) }

    companion object {
        fun of(types: List<String>) = when {
            "photo" in types && "video" in types -> BOTH
            "video" in types -> VIDEO
            else -> PHOTO
        }
    }
}

@Composable
private fun excludedLabel(key: String): String = when (key) {
    "media_types" -> stringResource(R.string.excl_media_types)
    "other_files" -> stringResource(R.string.excl_other_files)
    "video_sidecar" -> stringResource(R.string.excl_video_sidecar)
    "exclude_globs" -> stringResource(R.string.excl_exclude_globs)
    "include_extensions" -> stringResource(R.string.excl_include_extensions)
    "orphan_sidecar" -> stringResource(R.string.excl_orphan_sidecar)
    else -> key
}

@Composable
fun mediaOptions() = listOf(
    MediaChoice.PHOTO to stringResource(R.string.kind_photo),
    MediaChoice.VIDEO to stringResource(R.string.kind_video),
    MediaChoice.BOTH to stringResource(R.string.both),
)

@Composable
fun PreviewScreen(deviceId: String, onStarted: () -> Unit, showMessage: (String) -> Unit) {
    val c = LocalContext.current.container
    val ctx = LocalContext.current
    val repo = c.repo
    val scope = rememberCoroutineScope()
    var choice by remember { mutableStateOf<MediaChoice?>(null) }
    var plan by remember { mutableStateOf<Plan?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var loading by remember { mutableStateOf(true) }
    var starting by remember { mutableStateOf(false) }
    var askNotif by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }

    // 기본값 = 설정의 media_types
    LaunchedEffect(Unit) {
        val types = repo.call { settings() }.getOrNull()
            ?.values?.get("media_types")?.let { el -> runCatching { el.jsonArray.map { it.jsonPrimitive.content } }.getOrNull() }
        choice = MediaChoice.of(types ?: listOf("photo", "video"))
    }
    LaunchedEffect(choice, reload) {
        val ch = choice ?: return@LaunchedEffect
        loading = true
        error = null
        repo.call { plan(deviceId, ch.overrides()) }
            .onSuccess { plan = it }
            .onFailure { error = it }
        loading = false
    }

    fun start() {
        val ch = choice ?: return
        starting = true
        scope.launch {
            repo.call { startJob(deviceId, ch.overrides()) }
                .onSuccess { onStarted() }
                .onFailure { showMessage(errorMessage(ctx, it)) }
            starting = false
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }

    fun onStartClick() {
        val needs = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        scope.launch {
            if (needs && !c.store.notificationAsked()) {
                askNotif = true
            } else {
                start()
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, 120.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Text(stringResource(R.string.preview_kind), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                choice?.let { ConnectedChoice(mediaOptions(), it, { v -> choice = v }, enabled = !loading) }
            }
            when {
                loading -> item { CenterLoading(Modifier.height(240.dp), stringResource(R.string.preview_planning)) }
                error != null -> item { ErrorBox(errorText(error), onRetry = { reload++ }) }
                plan != null -> {
                    val s = plan!!.summary
                    item {
                        SectionCard(stringResource(R.string.preview_summary)) {
                            Text(
                                stringResource(R.string.preview_upload_n, s.upload_files, formatBytes(s.upload_bytes)),
                                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                            )
                            s.by_type.forEach { (k, t) ->
                                LabelValue(kindLabel(k), stringResource(R.string.preview_type_line, t.upload_count, formatBytes(t.upload_bytes), t.exists))
                            }
                            LabelValue(stringResource(R.string.preview_exists), s.exists.toString())
                            if (s.renamed > 0) LabelValue(stringResource(R.string.preview_renamed), s.renamed.toString())
                            val excluded = s.excluded.filterValues { it > 0 }
                            excluded.forEach { (k, v) -> LabelValue(stringResource(R.string.preview_excluded, excludedLabel(k)), v.toString()) }
                            if (!s.drive_checked) {
                                Text(stringResource(R.string.preview_not_checked), color = MaterialTheme.colorScheme.tertiary)
                            }
                        }
                    }
                    if (s.folders.isNotEmpty()) {
                        item { Text(stringResource(R.string.preview_folders), style = MaterialTheme.typography.titleMedium) }
                        items(s.folders) { f ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(Icons.Filled.Folder, null, tint = MaterialTheme.colorScheme.primary)
                                androidx.compose.foundation.layout.Column {
                                    Text(f.path, style = MaterialTheme.typography.bodyMedium)
                                    val parts = f.counts.filterValues { it > 0 }.map { (k, v) -> kindLabel(k) + " " + v }
                                    Text(parts.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
        val canStart = !loading && plan != null && (plan?.summary?.upload_files ?: 0) > 0 && !starting
        ExtendedFloatingActionButton(
            onClick = { if (canStart) onStartClick() },
            icon = { Icon(Icons.Filled.CloudUpload, null) },
            text = {
                Text(
                    stringResource(
                        when {
                            loading || plan == null -> R.string.preview_wait
                            plan?.summary?.upload_files == 0 -> R.string.preview_nothing
                            else -> R.string.preview_start
                        },
                    ),
                )
            },
            expanded = true,
            containerColor = if (canStart) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = if (canStart) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            // 눌러도 반응이 없는 상태를 화면 낭독기에도 "사용할 수 없음"으로 알린다
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp).semantics { if (!canStart) disabled() },
        )
    }

    if (askNotif) {
        AlertDialog(
            onDismissRequest = { askNotif = false },
            title = { Text(stringResource(R.string.notif_rationale_title)) },
            text = { Text(stringResource(R.string.notif_rationale)) },
            confirmButton = {
                TextButton(onClick = {
                    askNotif = false
                    scope.launch { c.store.setNotificationAsked() }
                    permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    askNotif = false
                    scope.launch { c.store.setNotificationAsked() }
                    start()
                }) { Text(stringResource(R.string.notif_later)) }
            },
        )
    }
}
