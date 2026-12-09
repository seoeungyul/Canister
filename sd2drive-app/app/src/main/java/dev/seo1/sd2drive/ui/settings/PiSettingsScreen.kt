package dev.seo1.sd2drive.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.seo1.sd2drive.R
import dev.seo1.sd2drive.container
import dev.seo1.sd2drive.data.api.ApiException
import dev.seo1.sd2drive.data.api.SchemaItem
import dev.seo1.sd2drive.data.api.Settings
import dev.seo1.sd2drive.ui.components.CenterLoading
import dev.seo1.sd2drive.ui.components.ConnectedChoice
import dev.seo1.sd2drive.ui.components.ErrorBox
import dev.seo1.sd2drive.ui.components.SectionCard
import dev.seo1.sd2drive.ui.components.errorMessage
import dev.seo1.sd2drive.ui.components.errorText
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** 스키마 타입 → 편집기. 모르는 타입은 읽기 전용 텍스트. */
object SchemaKinds {
    val KNOWN = setOf("bool", "int", "string", "enum", "list")
    fun isKnown(item: SchemaItem) = item.type in KNOWN

    fun primitiveText(e: JsonElement?): String = when (e) {
        null, JsonNull -> ""
        is JsonPrimitive -> e.contentOrNull ?: ""
        else -> e.toString()
    }

    fun listOf(e: JsonElement?): List<String> = (e as? JsonArray)?.map { primitiveText(it) } ?: emptyList()

    /** 문자열 입력 → 서버 값. 잘못되면 null 과 함께 오류 키. */
    fun parseInput(item: SchemaItem, text: String): Pair<JsonElement?, Int?> {
        return when (item.type) {
            "int" -> {
                val v = text.trim().toLongOrNull() ?: return null to R.string.set_err_number
                if ((item.min != null && v < item.min) || (item.max != null && v > item.max)) return null to R.string.set_err_range
                JsonPrimitive(v) to null
            }
            "string" -> {
                val t = text.trim()
                if (t.isEmpty() && item.nullable) return JsonNull to null
                val pat = item.pattern
                if (pat != null && runCatching { !Regex(pat).matches(t) }.getOrDefault(false)) return null to R.string.set_err_pattern
                JsonPrimitive(t) to null
            }
            else -> null to null
        }
    }
}

@Composable
fun PiSettingsScreen(showMessage: (String) -> Unit) {
    val repo = LocalContext.current.container.repo
    val ctx = LocalContext.current
    val live by repo.live.collectAsState()
    var settings by remember { mutableStateOf<Settings?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var confirmReset by remember { mutableStateOf(false) }
    var fieldErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(reload, live.settingsVersion) {
        repo.call { settings() }.onSuccess { settings = it; error = null }.onFailure { error = it }
    }

    fun patch(key: String, value: JsonElement) {
        val before = settings ?: return
        // 낙관적으로 바꾸고, 실패하면 되돌린다
        settings = before.copy(values = JsonObject(before.values + (key to value)))
        scope.launch {
            repo.call { patchSettings(JsonObject(mapOf(key to value))) }
                .onSuccess { settings = it; fieldErrors = fieldErrors - key }
                .onFailure { e ->
                    settings = before
                    val msg = (e as? ApiException)?.body?.fields?.get(key) ?: errorMessage(ctx, e)
                    fieldErrors = fieldErrors + (key to msg)
                    showMessage(msg)
                }
        }
    }

    val s = settings
    when {
        s == null && error != null -> Column(Modifier.padding(16.dp)) { ErrorBox(errorText(error), { reload++ }) }
        s == null -> CenterLoading()
        else -> LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val groups = s.groups.map { it.id to it.label } +
                s.schema.map { it.group }.distinct().filter { g -> s.groups.none { it.id == g } }.map { it to it }
            items(groups, key = { it.first }) { (gid, glabel) ->
                val itemsInGroup = s.schema.filter { it.group == gid }
                if (itemsInGroup.isNotEmpty()) {
                    SectionCard(glabel) {
                        itemsInGroup.forEach { item ->
                            SettingEditor(item, s.values[item.key], fieldErrors[item.key]) { patch(item.key, it) }
                        }
                    }
                }
            }
            item {
                OutlinedButton(onClick = { confirmReset = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_reset))
                }
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.settings_reset)) },
            text = { Text(stringResource(R.string.settings_reset_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    scope.launch {
                        repo.call { resetSettings() }.onSuccess { settings = it; showMessage(ctx.getString(R.string.settings_reset_done)) }
                            .onFailure { showMessage(errorMessage(ctx, it)) }
                    }
                }) { Text(stringResource(R.string.reset)) }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
fun SettingEditor(item: SchemaItem, value: JsonElement?, serverError: String?, onChange: (JsonElement) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (item.type) {
            "bool" -> Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Title(item) }
                Switch(checked = (value as? JsonPrimitive)?.booleanOrNull ?: false, onCheckedChange = { onChange(JsonPrimitive(it)) })
            }

            "enum" -> {
                Title(item)
                val cur = SchemaKinds.primitiveText(value)
                if (item.options.size in 2..3) {
                    ConnectedChoice(item.options.map { SchemaKinds.primitiveText(it.value) to it.label }, cur, { onChange(JsonPrimitive(it)) })
                } else {
                    EnumDropdown(item, cur, onChange)
                }
            }

            "int", "string" -> {
                Title(item)
                TextSetting(item, SchemaKinds.primitiveText(value), serverError, onChange)
            }

            "list" -> {
                Title(item)
                ListSetting(item, SchemaKinds.listOf(value), onChange)
            }

            else -> {
                Title(item)
                Text(value?.toString() ?: "-", style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.set_readonly), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (serverError != null && item.type !in setOf("int", "string")) {
            Text(serverError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Title(item: SchemaItem) {
    Text(item.label.ifBlank { item.key }, style = MaterialTheme.typography.bodyLarge)
    if (item.description.isNotBlank()) {
        Text(item.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EnumDropdown(item: SchemaItem, cur: String, onChange: (JsonElement) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
        OutlinedTextField(
            value = item.options.firstOrNull { SchemaKinds.primitiveText(it.value) == cur }?.label ?: cur,
            onValueChange = {}, readOnly = true, singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.exposedDropdownSize()) {
            item.options.forEach { o ->
                DropdownMenuItem(text = { Text(o.label) }, onClick = {
                    open = false
                    onChange(o.value ?: JsonNull)
                })
            }
        }
    }
}

@Composable
private fun TextSetting(item: SchemaItem, current: String, serverError: String?, onChange: (JsonElement) -> Unit) {
    var text by remember(current) { mutableStateOf(current) }
    var localErr by remember { mutableStateOf<Int?>(null) }
    fun commit() {
        if (text == current) return
        val (v, err) = SchemaKinds.parseInput(item, text)
        localErr = err
        if (v != null) onChange(v)
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; localErr = null },
        singleLine = true,
        isError = localErr != null || serverError != null,
        supportingText = {
            val msg = localErr?.let { stringResource(it) } ?: serverError
            if (msg != null) Text(msg)
            else if (item.type == "int" && (item.min != null || item.max != null)) Text(stringResource(R.string.set_range, item.min ?: 0, item.max ?: 0))
            else if (item.nullable) Text(stringResource(R.string.set_nullable))
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = if (item.type == "int") KeyboardType.Number else KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { commit() }),
        modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) commit() },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListSetting(item: SchemaItem, current: List<String>, onChange: (JsonElement) -> Unit) {
    val minItems = item.min_items ?: 0
    if (item.item_options.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item.item_options.forEach { o ->
                val v = SchemaKinds.primitiveText(o.value)
                val on = v in current
                FilterChip(
                    selected = on,
                    onClick = {
                        val next = if (on) current - v else current + v
                        if (next.size >= minItems) onChange(JsonArray(next.map { JsonPrimitive(it) }))
                    },
                    label = { Text(o.label) },
                )
            }
        }
        if (minItems > 0) Text(stringResource(R.string.set_min_items, minItems), style = MaterialTheme.typography.labelSmall)
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            current.forEach { v ->
                InputChip(
                    selected = false,
                    onClick = {
                        val next = current - v
                        if (next.size >= minItems) onChange(JsonArray(next.map { JsonPrimitive(it) }))
                    },
                    label = { Text(v) },
                    trailingIcon = { Icon(Icons.Filled.Close, stringResource(R.string.remove)) },
                )
            }
        }
        var add by remember { mutableStateOf("") }
        var bad by remember { mutableStateOf(false) }
        OutlinedTextField(
            add, { add = it; bad = false }, singleLine = true, isError = bad,
            label = { Text(stringResource(R.string.set_add_item)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                val t = add.trim()
                val pat = item.item_pattern
                if (t.isEmpty()) return@KeyboardActions
                if (pat != null && runCatching { !Regex(pat).matches(t) }.getOrDefault(false)) {
                    bad = true
                    return@KeyboardActions
                }
                onChange(JsonArray((current + t).map { JsonPrimitive(it) }))
                add = ""
            }),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
