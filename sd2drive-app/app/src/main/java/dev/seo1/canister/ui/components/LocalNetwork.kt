package dev.seo1.canister.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.seo1.canister.R

/**
 * Android 17(API 37)부터 targetSdk 37 앱은 집 안 네트워크(Pi) 접속에 ACCESS_LOCAL_NETWORK 권한이 필요하다.
 * 없으면 연결이 권한 오류가 아니라 시간 초과로 실패한다. (NSD 로 찾은 주소만 예외라서, 페어링 화면에서
 * Pi 를 찾은 직후에는 잠깐 붙었다가 한 번 끊기면 다시 못 붙는 것처럼 보였다.)
 */
object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    val required get() = Build.VERSION.SDK_INT >= 37

    fun granted(ctx: Context) =
        !required || ContextCompat.checkSelfPermission(ctx, PERMISSION) == PackageManager.PERMISSION_GRANTED
}

private fun Context.activity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

private var askedThisProcess = false

/** 권한이 없으면 처음 한 번 묻고, 그래도 없으면 띠를 보여 준다. 허용되면 onGranted (연결 다시 시작). */
@Composable
fun LocalNetworkGate(active: Boolean, onGranted: () -> Unit) {
    if (!LocalNetwork.required) return
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(LocalNetwork.granted(ctx)) }
    var denied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        denied = !ok
        if (ok) onGranted()
    }
    // 설정에서 켜고 돌아온 경우
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val now = LocalNetwork.granted(ctx)
        if (now && !granted) onGranted()
        granted = now
    }
    LaunchedEffect(active, granted) {
        if (active && !granted && !askedThisProcess) {
            askedThisProcess = true
            launcher.launch(LocalNetwork.PERMISSION)
        }
    }
    if (!active || granted) return
    Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.Lan, null, Modifier.size(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.lan_title), fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.lan_text), style = MaterialTheme.typography.bodySmall)
                }
            }
            TextButton(
                onClick = {
                    val act = ctx.activity()
                    // 두 번 거절하면 시스템이 더 묻지 않는다 → 앱 설정 화면으로
                    if (denied && act != null && !ActivityCompat.shouldShowRequestPermissionRationale(act, LocalNetwork.PERMISSION)) {
                        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                    } else {
                        launcher.launch(LocalNetwork.PERMISSION)
                    }
                },
                modifier = Modifier.align(Alignment.End),
            ) { Text(stringResource(R.string.lan_allow)) }
        }
    }
}
