package com.playerbrowser.app.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.playerbrowser.app.BuildConfig
import com.playerbrowser.app.data.UsageEntry
import com.playerbrowser.app.data.UsageSnapshot
import com.playerbrowser.app.data.UsageStats
import com.playerbrowser.app.network.NetworkSettings
import com.playerbrowser.app.network.NetworkSettingsRepository
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

private const val UNCOUNTED_NOTE =
    "세지 않는 것: 광고 차단, 쿠키 배너 자동 거부, SNI 우회·프라이빗 DNS·프록시, " +
        "페이지 안 제스처(더블탭 ±10초 등), 멈춤 감시. 페이지 안이나 네트워크에서 조용히 " +
        "도는 기능이라 횟수가 없습니다 — 아래 설정 상태를 함께 보세요."

/**
 * 설정 → "기능 사용 기록" (v1.3.111). Lists every counted feature — the ones
 * never used first, since those are what the record exists to find — and
 * copies the whole thing as text, which is how it leaves the phone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsageStatsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // Read once on entry: nothing on this screen is itself counted, so the
    // numbers cannot move while it is open (reset refreshes it by hand).
    var snapshot by remember { mutableStateOf(UsageStats.snapshot()) }
    var confirmReset by remember { mutableStateOf(false) }
    val settings by remember { NetworkSettingsRepository.get(context).settings }
        .collectAsState(initial = null)

    val unused = remember(snapshot) { snapshot.entries.filter { it.count == 0 } }
    val used = remember(snapshot) {
        snapshot.entries.filter { it.count > 0 }.sortedBy { it.count }
    }
    val toggles = remember(settings) { settings?.let(::toggleStates).orEmpty() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("기능 사용 기록") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "back")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(periodLine(snapshot), style = MaterialTheme.typography.bodyMedium)
                Text(
                    "이 기기 안에만 저장됩니다. 기능 이름과 횟수만 기록하고 주소·제목은 남기지 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(reportText(snapshot, toggles)))
                    Toast.makeText(context, "사용 기록을 복사했어요", Toast.LENGTH_SHORT).show()
                }) { Text("전체 복사") }
                TextButton(onClick = { confirmReset = true }) { Text("기록 초기화") }
            }
            HorizontalDivider()
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            ) {
                item { SectionHeader("한 번도 안 쓴 기능 (${unused.size})") }
                items(unused, key = { it.feature.name }) { UsageRow(it) }
                item { SectionHeader("쓴 기능 (${used.size}) — 적게 쓴 순") }
                items(used, key = { it.feature.name }) { UsageRow(it) }
                item { SectionHeader("설정 상태") }
                items(toggles, key = { "toggle-${it.first}" }) { (name, on) ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(name, modifier = Modifier.weight(1f))
                        Text(
                            if (on) "켜짐" else "꺼짐",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                item {
                    Text(
                        UNCOUNTED_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 16.dp, bottom = 24.dp)
                    )
                }
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("기록 초기화") },
            text = { Text("지금까지 쌓인 사용 횟수를 모두 지우고 오늘부터 다시 셉니다.") },
            confirmButton = {
                TextButton(onClick = {
                    UsageStats.reset()
                    snapshot = UsageStats.snapshot()
                    confirmReset = false
                }) { Text("초기화") }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("취소") }
            }
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp)
    )
}

@Composable
private fun UsageRow(entry: UsageEntry) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(entry.feature.label, style = MaterialTheme.typography.bodyMedium)
            Text(
                entry.feature.group.label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (entry.count > 0) {
            Column(horizontalAlignment = Alignment.End) {
                Text("${entry.count}회", fontWeight = FontWeight.SemiBold)
                Text(
                    "마지막 ${dayOf(entry.lastUsedAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Text("안 씀", color = MaterialTheme.colorScheme.error)
        }
    }
}

private fun dayOf(epochMs: Long): LocalDate =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate()

private fun periodLine(snapshot: UsageSnapshot): String {
    val start = dayOf(snapshot.since)
    val nth = ChronoUnit.DAYS.between(start, LocalDate.now()) + 1
    return "기록 시작 $start · ${nth}일째 · 앱을 쓴 날 ${snapshot.activeDays}일"
}

private fun toggleStates(s: NetworkSettings): List<Pair<String, Boolean>> = listOf(
    "프록시" to s.proxyEnabled,
    "SNI 우회" to s.sniBypassEnabled,
    "프라이빗 DNS" to s.privateDnsEnabled,
    "광고 차단" to s.adBlockEnabled,
    "쿠키 배너 자동 거부" to s.cookieBannerEnabled,
    "브라우저 위장" to s.jsEnvSpoofEnabled,
    "이어보기" to s.resumePlaybackEnabled,
    "우리 플레이어 자동 교체" to s.inlinePlayerAuto,
    "스트림 내용 감지" to s.bodySniffEnabled,
    "링크 항상 새 탭에서 열기" to s.openLinksInNewTab,
    "방문한 링크 표시" to s.visitedLinkMarkEnabled
)

/** The record as plain text — same order as the screen, ready to paste. */
private fun reportText(snapshot: UsageSnapshot, toggles: List<Pair<String, Boolean>>): String {
    val unused = snapshot.entries.filter { it.count == 0 }
    val used = snapshot.entries.filter { it.count > 0 }.sortedBy { it.count }
    val lines = listOf(
        "Player Browser 기능 사용 기록 (v${BuildConfig.VERSION_NAME})",
        periodLine(snapshot),
        "",
        "[한 번도 안 쓴 기능 ${unused.size}개]"
    ) + unused.map { "- ${it.feature.group.label} / ${it.feature.label}" } + listOf(
        "",
        "[쓴 기능 ${used.size}개 — 적게 쓴 순]"
    ) + used.map {
        "- ${it.count}회 · ${it.feature.group.label} / ${it.feature.label} · 마지막 ${dayOf(it.lastUsedAt)}"
    } + listOf(
        "",
        "[설정 상태]"
    ) + toggles.map { (name, on) -> "- $name: ${if (on) "켜짐" else "꺼짐"}" } + listOf(
        "",
        UNCOUNTED_NOTE
    )
    return lines.joinToString("\n")
}
