package dev.seo1.canister.ui.pairing

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Router
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.seo1.canister.BuildConfig
import dev.seo1.canister.R
import dev.seo1.canister.container
import dev.seo1.canister.data.discovery.FoundPi
import dev.seo1.canister.ui.components.SectionCard
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import android.util.Log
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.common.MlKitException
import kotlinx.coroutines.tasks.await

sealed interface ScanResult {
    data class Ok(val raw: String) : ScanResult
    data object Cancelled : ScanResult
    data class Failed(val reason: String) : ScanResult
}

/**
 * 구글 코드 스캐너 (카메라 권한 불필요). 스캐너 화면은 Play 서비스가 따로 내려받는 모듈이라,
 * 없으면 먼저 설치를 요청하고 기다린다. 실패 이유는 삼키지 않고 돌려준다.
 */
suspend fun scanQr(context: Context, onInstalling: () -> Unit = {}): ScanResult {
    val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    return try {
        val scanner = GmsBarcodeScanning.getClient(context, opts)
        val installer = ModuleInstall.getClient(context)
        if (!installer.areModulesAvailable(scanner).await().areModulesAvailable()) {
            onInstalling()
            installer.installModules(ModuleInstallRequest.newBuilder().addApi(scanner).build()).await()
            // 요청이 받아들여져도 다운로드는 뒤에서 계속된다. 끝날 때까지(최대 2분) 기다린다.
            val ready = withTimeoutOrNull(120_000) {
                while (!installer.areModulesAvailable(scanner).await().areModulesAvailable()) delay(1_000)
                true
            }
            if (ready == null) return ScanResult.Failed("스캐너 다운로드가 끝나지 않았어요. 와이파이를 확인하고 다시 눌러 주세요")
        }
        val raw = scanner.startScan().await().rawValue
        if (raw == null) ScanResult.Failed("QR 내용을 읽지 못했어요") else ScanResult.Ok(raw)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w("canister", "QR 스캔 실패", e)
        val code = (e as? MlKitException)?.errorCode
        if (code == MlKitException.CANCELLED) ScanResult.Cancelled
        else ScanResult.Failed(e.message ?: e.javaClass.simpleName)
    }
}

@Composable
fun PairingScreen(
    authFailed: Boolean,
    pendingUri: String?,
    onPendingConsumed: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalContext.current.container
    val vm: PairingViewModel = viewModel { PairingViewModel(c.store, c.repo, c.discovery) }
    val ui by vm.ui.collectAsState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val target by c.repo.target.collectAsState()

    var host by rememberSaveable { mutableStateOf(target?.host ?: "") }
    var port by rememberSaveable { mutableStateOf((target?.port ?: 8765).toString()) }
    var token by rememberSaveable { mutableStateOf("") }
    var tokenFor by remember { mutableStateOf<FoundPi?>(null) }

    DisposableEffect(Unit) {
        vm.startSearch()
        onDispose { vm.stopSearch() }
    }
    LaunchedEffect(pendingUri) {
        if (pendingUri != null) {
            vm.fromQr(pendingUri)
            onPendingConsumed()
        }
    }
    LaunchedEffect(ui.done) {
        if (ui.done) {
            vm.consumeDone()
            onDone()
        }
    }

    var scanNote by remember { mutableStateOf<String?>(null) }
    fun scan() = scope.launch {
        scanNote = null
        when (val r = scanQr(ctx) { scanNote = ctx.getString(R.string.pair_scan_installing) }) {
            is ScanResult.Ok -> { scanNote = null; vm.fromQr(r.raw) }
            ScanResult.Cancelled -> scanNote = null
            is ScanResult.Failed -> scanNote = ctx.getString(R.string.pair_scan_failed, r.reason)
        }
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.pair_title), style = MaterialTheme.typography.displaySmall)
        Text(stringResource(R.string.pair_subtitle), style = MaterialTheme.typography.bodyLarge)

        if (authFailed) {
            SectionCard(container = MaterialTheme.colorScheme.errorContainer) {
                Text(stringResource(R.string.pair_auth_failed), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }

        ExtendedFloatingActionButton(
            onClick = { scan() },
            icon = { Icon(Icons.Filled.QrCodeScanner, null) },
            text = { Text(stringResource(R.string.pair_scan)) },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(stringResource(R.string.pair_scan_hint), style = MaterialTheme.typography.bodySmall)
        scanNote?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }

        if (ui.connecting) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LoadingIndicator(Modifier.size(40.dp))
                Text(stringResource(R.string.pair_connecting))
            }
        }
        ui.error?.let { e ->
            SectionCard(container = MaterialTheme.colorScheme.errorContainer) {
                Text(
                    when (e) {
                        PairError.BAD_QR -> stringResource(R.string.pair_err_qr)
                        PairError.NOT_PRIVATE -> stringResource(R.string.pair_err_private)
                        PairError.CONNECTION -> stringResource(R.string.pair_err_connection)
                        PairError.TOKEN -> stringResource(R.string.pair_err_token)
                        PairError.OTHER -> ui.errorDetail ?: stringResource(R.string.err_unknown)
                    },
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }

        SectionCard(stringResource(R.string.pair_found)) {
            if (ui.found.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (ui.searching) LoadingIndicator(Modifier.size(32.dp))
                    Text(stringResource(if (ui.searching) R.string.pair_searching else R.string.pair_none_found))
                }
            }
            ui.found.forEach { f ->
                ListItem(
                    supportingContent = { Text("${f.host}:${f.port}" + (f.version?.let { " · v$it" } ?: "")) },
                    leadingContent = { Icon(Icons.Filled.Router, null) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    modifier = Modifier.fillMaxWidth(),
                    trailingContent = {
                        TextButton(onClick = { tokenFor = f }) { Text(stringResource(R.string.pair_select)) }
                    },
                ) { Text(f.name) }
            }
        }

        SectionCard(stringResource(R.string.pair_manual)) {
            OutlinedTextField(host, { host = it }, label = { Text(stringResource(R.string.pair_host)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text(stringResource(R.string.pair_port)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(token, { token = it }, label = { Text(stringResource(R.string.pair_token)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation())
            Button(
                onClick = { vm.connect(null, host, port.toIntOrNull() ?: 8765, token) },
                enabled = !ui.connecting && host.isNotBlank() && token.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.pair_connect)) }
        }

        if (BuildConfig.DEBUG) {
            val demoName = stringResource(R.string.demo_pi_name)
            OutlinedButton(onClick = { vm.demo(demoName) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pair_demo))
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    tokenFor?.let { f ->
        var t by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { tokenFor = null },
            title = { Text(f.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.pair_token_for, "${f.host}:${f.port}"))
                    OutlinedTextField(t, { t = it }, label = { Text(stringResource(R.string.pair_token)) },
                        singleLine = true, visualTransformation = PasswordVisualTransformation())
                    TextButton(onClick = { tokenFor = null; scan() }) { Text(stringResource(R.string.pair_scan)) }
                }
            },
            confirmButton = {
                Button(enabled = t.isNotBlank(), onClick = {
                    tokenFor = null
                    vm.connect(f.name, f.host, f.port, t)
                }) { Text(stringResource(R.string.pair_connect)) }
            },
            dismissButton = { TextButton(onClick = { tokenFor = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
