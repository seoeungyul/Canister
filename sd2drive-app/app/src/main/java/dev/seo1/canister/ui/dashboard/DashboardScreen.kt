package dev.seo1.canister.ui.dashboard

import dev.seo1.canister.ui.components.excludedMissing
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.seo1.canister.R
import dev.seo1.canister.container
import dev.seo1.canister.data.api.Device
import dev.seo1.canister.data.api.PiState
import dev.seo1.canister.data.api.Progress
import dev.seo1.canister.data.api.SystemInfo
import dev.seo1.canister.data.repo.Conn
import dev.seo1.canister.data.repo.Live
import dev.seo1.canister.ui.components.Answer
import dev.seo1.canister.ui.components.SafeAccentDark
import dev.seo1.canister.ui.components.AnswerStep
import dev.seo1.canister.ui.components.StepState
import dev.seo1.canister.ui.components.WarnAccentDark
import dev.seo1.canister.ui.components.answerFor
import dev.seo1.canister.ui.components.toneColors
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.seo1.canister.ui.components.formatBytes
import dev.seo1.canister.ui.components.formatDuration
import dev.seo1.canister.ui.components.formatSpeed
import dev.seo1.canister.ui.components.stateLabel
import dev.seo1.canister.ui.theme.Sd2DriveTheme
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * 대시보드 모드: 책상 위에 세워 둔 화면에서 "지금 무슨 일이고, 카드를 빼도 되나"에 한 번 보고 답한다.
 *
 * 화면 전체가 하나의 답 칸이다. 칸의 바탕이 아래에서부터 차오르는 것이 진행률이고(유일한 움직임),
 * 맨 위 큰 한 줄이 답("8분 남음" → "카드 빼도 돼요"), 가운데 세 단계(원본 → 확인용 JPG → 백업 확인)가
 * 진행과 "빼도 되나"를 한 흐름으로 잇는다. Pi 건강 상태는 아래 한 줄, 문제가 있을 때만 색이 든다.
 *
 * 전체 화면 + 화면 켜짐 유지 + 검은 바탕. 읽기 전용이라 조작 버튼은 없다.
 * 화면을 누르면 닫기 버튼이 잠깐 나오고, 뒤로 가기로도 나간다. 잔상을 줄이려고 1분마다 몇 dp씩 옮긴다.
 */
@Composable
fun DashboardScreen(onExit: () -> Unit) {
    val c = LocalContext.current.container
    val live by c.repo.live.collectAsState()
    val target by c.repo.target.collectAsState()

    ImmersiveKeepOn()
    BackHandler(onBack = onExit)

    // 시스템 정보는 SSE에 없으니 30초마다 가져온다 (실패해도 조용히 이전 값 유지)
    var sys by remember { mutableStateOf<SystemInfo?>(null) }
    LaunchedEffect(live.conn) {
        while (true) {
            if (live.conn == Conn.LIVE || live.conn == Conn.POLLING) {
                c.repo.call { system() }.onSuccess { sys = it }
            }
            delay(30_000)
        }
    }

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000 - now % 1_000)
        }
    }

    var shiftX by remember { mutableStateOf(0) }
    var shiftY by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            shiftX = Random.nextInt(-5, 6)
            shiftY = Random.nextInt(-5, 6)
        }
    }
    val dx by animateDpAsState(shiftX.dp, tween(2_000), label = "dx")
    val dy by animateDpAsState(shiftY.dp, tween(2_000), label = "dy")

    var showControls by remember { mutableStateOf(false) }
    LaunchedEffect(showControls) {
        if (showControls) {
            delay(4_000)
            showControls = false
        }
    }

    Sd2DriveTheme(dark = true) {
        Surface(color = Color.Black, contentColor = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                        onClickLabel = stringResource(R.string.dash_show_exit),
                    ) {
                        showControls = !showControls
                    },
            ) {
                BoxWithConstraints(Modifier.fillMaxSize().offset(dx, dy).padding(horizontal = 20.dp, vertical = 16.dp)) {
                    val wide = maxWidth > maxHeight && maxWidth >= 600.dp
                    val roomy = maxHeight >= 560.dp
                    val ans = answerFor(live)
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        TopLine(target?.name ?: "", live.conn, now)
                        if (wide) {
                            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                AnswerField(live, ans, Modifier.weight(1.3f).fillMaxHeight(), answerStyle = MaterialTheme.typography.displayLarge)
                                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    OtherCards(live, ans.device, Modifier.weight(1f))
                                }
                            }
                        } else {
                            AnswerField(
                                live, ans, Modifier.weight(1f).fillMaxWidth(),
                                answerStyle = if (roomy) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displaySmall,
                            )
                        }
                        HealthLine(live, sys)
                    }
                }
                AnimatedVisibility(
                    showControls, enter = fadeIn(), exit = fadeOut(),
                    modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
                ) {
                    FilledTonalIconButton(onClick = onExit, modifier = Modifier.size(56.dp)) {
                        Icon(Icons.Filled.Close, stringResource(R.string.dash_exit))
                    }
                }
            }
        }
    }
}

private val NUM = TextStyle(fontFeatureSettings = "tnum")

// ───────────────────────── 화면 조각 ─────────────────────────

@Composable
private fun TopLine(name: String, conn: Conn, now: Long) {
    val dot = when (conn) {
        Conn.LIVE -> Color(0xFF7BD88F)
        Conn.POLLING, Conn.CONNECTING, Conn.NONE -> WarnAccentDark
        else -> MaterialTheme.colorScheme.error
    }
    val connText = connLabel(conn)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).background(dot, CircleShape).semantics { contentDescription = connText })
        Spacer(Modifier.width(10.dp))
        Text(
            name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        // 실시간으로 잘 붙어 있을 때는 조용히, 아니면 글자로 크게 알린다
        if (conn != Conn.LIVE) {
            Spacer(Modifier.width(10.dp))
            Text(connText, style = MaterialTheme.typography.titleMedium, color = dot, maxLines = 1)
        }
        Spacer(Modifier.weight(1f))
        Text(
            SimpleDateFormat("M월 d일 (E)", Locale.KOREAN).format(Date(now)),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(now)),
            style = MaterialTheme.typography.titleLarge.merge(NUM), fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun AnswerField(live: Live, ans: Answer, modifier: Modifier, answerStyle: TextStyle) {
    val tc = toneColors(ans.tone)
    val fill by animateFloatAsState(ans.fill.coerceIn(0f, 1f), tween(900), label = "fill")
    val fillColor by animateColorAsState(tc.fill, tween(600), label = "fillColor")
    val accent by animateColorAsState(tc.accent, tween(600), label = "accent")
    val cs = MaterialTheme.colorScheme

    Box(modifier.clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerLow)) {
        // 차오르는 바탕 = 진행률
        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().fillMaxHeight(fill).background(fillColor))

        Column(Modifier.fillMaxSize().padding(24.dp)) {
            // 지금 상태
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (ans.icon == null) LoadingIndicator(Modifier.size(28.dp), color = accent)
                else Icon(ans.icon, null, Modifier.size(24.dp), tint = accent)
                Text(ans.status, style = MaterialTheme.typography.titleMedium, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(10.dp))
            // 답
            // 숫자(남은 시간)가 바뀔 때는 그대로 바꾸고, 상태가 바뀔 때만 서서히 넘어간다
            AnimatedContent(ans.tone to ans.status, transitionSpec = { fadeIn(tween(400)) togetherWith fadeOut(tween(200)) }, label = "head") { _ ->
                Text(
                    ans.headline, style = answerStyle.merge(NUM), fontWeight = FontWeight.Bold, maxLines = 1,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    autoSize = TextAutoSize.StepBased(minFontSize = 24.sp, maxFontSize = answerStyle.fontSize),
                )
            }
            ans.detail?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.titleMedium.merge(NUM), color = cs.onSurface.copy(alpha = 0.82f), maxLines = 3)
            }
            ans.action?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, style = MaterialTheme.typography.titleLarge, color = accent, fontWeight = FontWeight.SemiBold, maxLines = 2)
            }

            Spacer(Modifier.weight(1f))

            // 진행 → 빼도 되나 를 잇는 단계
            if (ans.steps.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ans.steps.forEach { StepRow(it, accent) }
                }
                Spacer(Modifier.height(18.dp))
            }

            // 숫자 세부
            ans.progress?.let { p ->
                Text(
                    "${formatSpeed(p.speed_bps)} · ${formatBytes(p.bytes_done)} / ${formatBytes(p.bytes_total)}",
                    style = MaterialTheme.typography.titleSmall.merge(NUM), color = cs.onSurface.copy(alpha = 0.75f),
                )
                p.current_file?.let { f ->
                    Text(
                        f.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium, color = cs.onSurface.copy(alpha = 0.6f),
                        maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    )
                }
            }
            if (ans.progress == null) {
                ans.device?.let { d ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.SdCard, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
                        Text(
                            listOfNotNull(
                                d.displayName.takeIf { it != ans.status },
                                d.cameras.firstOrNull(),
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            val others = live.devices.size - (if (ans.device != null) 1 else 0)
            if (others > 0) {
                Text(
                    stringResource(R.string.dash_other_cards, others),
                    style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StepRow(step: AnswerStep, accent: Color) {
    val cs = MaterialTheme.colorScheme
    val (icon, tint) = when (step.state) {
        StepState.DONE -> Icons.Filled.CheckCircle to SafeAccentDark
        StepState.PROBLEM -> Icons.Filled.WarningAmber to WarnAccentDark
        StepState.ACTIVE -> null to accent
        StepState.TODO -> Icons.Outlined.Circle to cs.outline
    }
    val textColor = if (step.state == StepState.TODO) cs.onSurfaceVariant else cs.onSurface
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (icon == null) LoadingIndicator(Modifier.size(24.dp), color = tint)
            else Icon(icon, null, Modifier.size(22.dp), tint = tint)
        }
        Text(
            stringResource(step.label), style = MaterialTheme.typography.titleMedium, color = textColor,
            fontWeight = if (step.state == StepState.ACTIVE) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
        step.value?.let { Text(it, style = MaterialTheme.typography.titleMedium.merge(NUM), color = textColor) }
    }
}

/** 가로 화면 오른쪽: 답 칸에 안 나온 카드들 */
@Composable
private fun OtherCards(live: Live, shown: Device?, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerLow).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        val list = live.devices.filter { it.id != shown?.id }
        if (list.isEmpty()) {
            Text(stringResource(R.string.dash_no_other), style = MaterialTheme.typography.titleMedium, color = cs.onSurfaceVariant)
        }
        list.forEach { d ->
            val bs = d.backup_status
            Column {
                Text(d.displayName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    when {
                        bs == null || !bs.computed -> stringResource(R.string.dash_not_checked)
                        bs.stale -> stringResource(R.string.dash_stale)
                        bs.missing == 0 -> stringResource(R.string.dash_safe)
                        excludedMissing(bs) >= bs.missing -> stringResource(R.string.dash_done)
                        else -> stringResource(R.string.dash_unsafe_detail, bs.missing, formatBytes(bs.missing_bytes))
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = if (bs != null && bs.computed && bs.missing - excludedMissing(bs) > 0) WarnAccentDark else cs.onSurfaceVariant,
                )
            }
        }
    }
}

/** 아래 한 줄: Pi 건강. 평소엔 흐리게, 문제가 있으면 색이 든다. */
@Composable
private fun HealthLine(live: Live, sys: SystemInfo?) {
    val cs = MaterialTheme.colorScheme
    val warn = WarnAccentDark
    val uv = sys?.throttled?.under_voltage_now == true
    val temp = sys?.cpu_temp_c
    val hot = temp != null && temp >= 75
    val drive = live.driveIssue
    val problem = uv || hot || drive != null

    FlowRow(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (problem) Color(0xFF3A2A06) else Color.Transparent)
            .padding(horizontal = if (problem) 14.dp else 4.dp, vertical = 8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (temp != null) {
            Item(Icons.Filled.Thermostat, "%.0f°C".format(temp), if (hot) warn else cs.onSurfaceVariant, big = hot)
        }
        sys?.memory?.takeIf { it.total > 0 }?.let { m ->
            Text(
                stringResource(R.string.dash_mem, ((m.total - m.available) * 100 / m.total).toInt()),
                style = MaterialTheme.typography.labelLarge.merge(NUM), color = cs.onSurfaceVariant,
            )
        }
        if (drive != null) {
            Item(Icons.Filled.CloudOff, stringResource(R.string.dash_drive_issue), warn, big = true)
        } else {
            Item(Icons.Filled.CloudDone, stringResource(R.string.dash_drive_ok), cs.onSurfaceVariant)
        }
        if (uv) Item(Icons.Filled.WarningAmber, stringResource(R.string.dash_undervoltage_short), warn, big = true)
    }
}

@Composable
private fun Item(icon: ImageVector, text: String, color: Color, big: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(if (big) 28.dp else 18.dp), tint = color)
        Text(
            text, style = (if (big) MaterialTheme.typography.titleLarge else MaterialTheme.typography.labelLarge).merge(NUM),
            color = color, maxLines = 1, fontWeight = if (big) FontWeight.SemiBold else null,
        )
    }
}

// ───────────────────────── 창 제어 ─────────────────────────

@Composable
private fun ImmersiveKeepOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window
        val ctl = window?.let { WindowCompat.getInsetsController(it, view) }
        view.keepScreenOn = true
        ctl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            view.keepScreenOn = false
            ctl?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun connLabel(conn: Conn): String = stringResource(
    when (conn) {
        Conn.LIVE -> R.string.conn_live
        Conn.POLLING -> R.string.conn_polling
        Conn.NONE, Conn.CONNECTING -> R.string.conn_reconnecting
        Conn.OFFLINE -> R.string.conn_offline
        Conn.AUTH_FAILED -> R.string.conn_auth_failed
    },
)
