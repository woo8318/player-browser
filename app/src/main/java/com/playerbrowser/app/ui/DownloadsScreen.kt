package com.playerbrowser.app.ui

import android.content.Context
import android.webkit.CookieManager
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import com.playerbrowser.app.cast.CastResult
import com.playerbrowser.app.cast.CastSessionBridge
import com.playerbrowser.app.cast.CastSource
import com.playerbrowser.app.cast.castOutcomeMessage
import com.playerbrowser.app.cast.relay.CastRelay
import com.playerbrowser.app.data.UsageFeature
import com.playerbrowser.app.data.UsageStats
import com.playerbrowser.app.player.DownloadCenter
import com.playerbrowser.app.player.DownloadEntry
import com.playerbrowser.app.player.DownloadStatus
import com.playerbrowser.app.player.VideoPlayerActivity
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Downloaded / downloading videos. Media3's download index is a database, not an
 * observable, so progress is polled on a 1s tick while this screen is on top —
 * the same cadence the foreground notification updates at.
 */
@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf(emptyList<DownloadEntry>()) }
    var usedBytes by remember { mutableStateOf(0L) }

    var castConnected by remember { mutableStateOf(false) }
    // The row being renamed. A snapshot on purpose: the list is re-read every
    // second and the dialog must not jump to whatever replaced the entry.
    var renaming by remember { mutableStateOf<DownloadEntry?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            entries = DownloadCenter.downloads(context)
            usedBytes = DownloadCenter.usedBytes(context)
            castConnected = CastSessionBridge.isConnected(context)
            delay(1000)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("다운로드")
                        if (usedBytes > 0) {
                            Text(
                                "저장 공간 ${formatBytes(usedBytes)} 사용 중",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "back")
                    }
                },
                actions = { CastButton() }
            )
        }
    ) { padding ->
        if (entries.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "다운로드한 영상이 없습니다.\n영상을 길게 눌러 \"다운로드\"를 고르세요.\n받는 중에도 바로 볼 수 있어요.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return@Scaffold
        }

        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Long-press is invisible until someone says so. A line in the list
            // rather than in the top bar: there it would be cut off at large fonts.
            item(key = RENAME_HINT_KEY) {
                Text(
                    "항목을 길게 누르면 이름을 바꿀 수 있어요",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp)
                )
            }
            items(entries, key = { it.id }) { entry ->
                DownloadRow(
                    entry = entry,
                    castConnected = castConnected,
                    onPlay = {
                        // Asked again at tap time: the polled flag can be a second old.
                        if (CastSessionBridge.isConnected(context)) {
                            castDownload(context, entry)
                        } else {
                            UsageStats.hit(UsageFeature.MEDIA_DOWNLOAD_WATCHED)
                            // Whatever isn't on disk yet still streams, and these CDNs
                            // check Referer / UA - so replay the headers this download
                            // was queued with rather than firing a bare request.
                            val cookie = runCatching {
                                CookieManager.getInstance().getCookie(entry.url)
                            }.getOrNull()
                            val headers = DownloadCenter.rememberedHeaders(context, entry.url)
                            VideoPlayerActivity.start(
                                context,
                                entry.url,
                                entry.pageUrl.ifBlank { headers["Referer"] },
                                cookie,
                                headers["User-Agent"],
                                DownloadCenter.mimeTypeFor(null, entry.url),
                                entry.title
                            )
                        }
                    },
                    onTogglePause = {
                        DownloadCenter.setPaused(context, entry.id, entry.status != DownloadStatus.PAUSED)
                    },
                    onRetry = { DownloadCenter.retry(context, entry.id) },
                    onRename = { renaming = entry },
                    onDelete = {
                        DownloadCenter.remove(context, entry.id)
                        Toast.makeText(context, "삭제했어요", Toast.LENGTH_SHORT).show()
                    }
                )
                HorizontalDivider()
            }
        }
    }

    renaming?.let { target ->
        RenameDialog(
            entry = target,
            onDismiss = { renaming = null },
            onSave = { typed ->
                renaming = null
                val wanted = DownloadCenter.sanitizeTitle(typed)
                // Unchanged, or emptied while it already carries its original name.
                // Both sides sanitized: a page title can be long or oddly spaced,
                // and saving it untouched must not count as a rename.
                val unchanged = wanted == DownloadCenter.sanitizeTitle(target.title) ||
                    (wanted.isEmpty() && target.title == target.originalTitle)
                if (!unchanged) {
                    val applied = DownloadCenter.rename(context, target.id, wanted)
                    // Show it now rather than at the next one-second tick.
                    entries = DownloadCenter.downloads(context)
                    // A null answer to a non-empty name means the download was
                    // removed while the dialog was open; for an emptied name null
                    // is also the success answer, so ask the fresh list.
                    val gone = applied == null && (wanted.isNotEmpty() ||
                        entries.none { it.id == target.id && it.status != DownloadStatus.REMOVING })
                    if (!gone) UsageStats.hit(UsageFeature.MEDIA_DOWNLOAD_RENAME)
                    val message = when {
                        gone -> "이름을 바꾸지 못했어요 — 목록에서 사라진 항목이에요 [rename:gone]"
                        applied != null -> "이름을 바꿨어요"
                        else -> "원래 이름으로 되돌렸어요"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }
}

// Download ids are URLs, so this cannot collide with one.
private const val RENAME_HINT_KEY = "hint:rename"

/**
 * Name a download. The name is only a label - it is what the list, the player
 * title and the TV show - so an empty field simply restores the page title the
 * video was queued with.
 */
@Composable
private fun RenameDialog(
    entry: DownloadEntry,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    // Pre-selected, so typing replaces the old name and a tap edits it instead.
    var field by remember(entry.id) {
        mutableStateOf(TextFieldValue(entry.title, TextRange(0, entry.title.length)))
    }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("이름 변경") },
        text = {
            // Must live in here: the dialog is its own window and composes later
            // than its caller, where the field does not exist yet and the request
            // throws. Waiting for window focus is what lets the keyboard open.
            val windowFocused = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(windowFocused) {
                if (windowFocused) runCatching { focus.requestFocus() }
            }
            OutlinedTextField(
                value = field,
                onValueChange = { field = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                maxLines = 3,
                supportingText = {
                    Text(
                        if (entry.title != entry.originalTitle) {
                            "비워 두면 원래 이름으로 돌아갑니다: ${entry.originalTitle}"
                        } else {
                            "비워 두면 원래 이름으로 돌아갑니다"
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            )
        },
        confirmButton = { TextButton(onClick = { onSave(field.text) }) { Text("저장") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } }
    )
}

/** Play a downloaded (or downloading) video on the connected TV, via the phone relay. */
@UnstableApi
private fun castDownload(context: Context, entry: DownloadEntry) {
    UsageStats.hit(UsageFeature.MEDIA_DOWNLOAD_CAST)
    requestNotificationPermission(context)
    val headers = DownloadCenter.rememberedHeaders(context, entry.url)
    val referer = entry.pageUrl.ifBlank { headers["Referer"] }
    val ua = headers["User-Agent"]
    val sets = listOf(
        CastRelay.HeaderSet(referer, null, ua),
        CastRelay.HeaderSet(null, null, ua)
    ).distinct()
    val mime = entry.mime ?: DownloadCenter.mimeTypeFor(null, entry.url) ?: "video/mp4"
    val app = context.applicationContext
    // Same key the phone player gets for this download (its Referer), so the TV
    // and the phone continue from each other's position.
    val source = CastSource(entry.url, mime, entry.title, sets, resumeKey = referer)
    CastSessionBridge.castNow(context, source) { outcome ->
        if (outcome.result == CastResult.LOADED) {
            UsageStats.hit(UsageFeature.MEDIA_CAST_SENT)
            if (outcome.viaRelay) UsageStats.hit(UsageFeature.MEDIA_CAST_RELAYED)
            if (outcome.resumeSec > 0) UsageStats.hit(UsageFeature.AUTO_RESUME_CAST)
        }
        Toast.makeText(app, castOutcomeMessage(outcome, entry.url), Toast.LENGTH_LONG).show()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadRow(
    entry: DownloadEntry,
    castConnected: Boolean,
    onPlay: () -> Unit,
    onTogglePause: () -> Unit,
    onRetry: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Tap plays, long-press renames. A failed entry cannot be played but
            // can still be named, so the row stays enabled and the tap is guarded.
            .combinedClickable(
                enabled = entry.status != DownloadStatus.REMOVING,
                onClick = { if (entry.playable) onPlay() },
                onLongClickLabel = "이름 변경",
                onLongClick = onRename
            )
            .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                entry.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                statusLine(entry),
                style = MaterialTheme.typography.labelSmall,
                color = if (entry.status == DownloadStatus.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                // A failure carries its code on one line and what to do on the next.
                maxLines = if (entry.status == DownloadStatus.FAILED) 4 else 2,
                overflow = TextOverflow.Ellipsis
            )
            if (entry.status == DownloadStatus.DOWNLOADING || entry.status == DownloadStatus.PAUSED) {
                LinearProgressIndicator(
                    progress = { (entry.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp, end = 8.dp)
                )
            }
        }
        Row(horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            // Two independent things: whether you are watching it, and whether it
            // is still downloading. So they get their own buttons - a filled play
            // circle always means "watch now", the other button drives the download.
            when (entry.status) {
                DownloadStatus.COMPLETED -> IconButton(onClick = onPlay) {
                    PlayIcon(castConnected, Icons.Filled.PlayArrow, "재생")
                }
                DownloadStatus.FAILED -> IconButton(onClick = onRetry) {
                    Icon(Icons.Filled.Refresh, contentDescription = "다시 시도")
                }
                DownloadStatus.PAUSED -> {
                    IconButton(onClick = onPlay) {
                        PlayIcon(castConnected, Icons.Filled.PlayCircle, "지금 보기")
                    }
                    IconButton(onClick = onTogglePause) {
                        Icon(Icons.Filled.Download, contentDescription = "이어받기")
                    }
                }
                DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                    IconButton(onClick = onPlay) {
                        PlayIcon(castConnected, Icons.Filled.PlayCircle, "지금 보기")
                    }
                    IconButton(onClick = onTogglePause) {
                        Icon(Icons.Filled.Pause, contentDescription = "일시정지")
                    }
                }
                DownloadStatus.REMOVING -> Unit
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "삭제")
            }
        }
    }
}

/** The play button's icon; a Cast icon while a TV is connected, so the target shows. */
@Composable
private fun PlayIcon(castConnected: Boolean, phoneIcon: ImageVector, phoneLabel: String) {
    Icon(
        if (castConnected) Icons.Filled.Cast else phoneIcon,
        contentDescription = if (castConnected) "TV로 보기" else phoneLabel
    )
}

/** Anything with bytes on disk - or bytes coming - can be played right now. */
private val DownloadEntry.playable: Boolean
    get() = status != DownloadStatus.REMOVING && status != DownloadStatus.FAILED

private fun statusLine(entry: DownloadEntry): String = when (entry.status) {
    DownloadStatus.COMPLETED -> "완료 · ${formatBytes(entry.bytesDownloaded)} · 오프라인 재생"
    DownloadStatus.DOWNLOADING -> {
        val pct = entry.percent.toInt()
        val size = if (entry.contentLength > 0) {
            "$pct% · ${formatBytes(entry.bytesDownloaded)} / ${formatBytes(entry.contentLength)}"
        } else {
            // HLS reports no total until every segment length is known.
            "받는 중 · ${formatBytes(entry.bytesDownloaded)}"
        }
        "$size · 받으면서 볼 수 있어요"
    }
    DownloadStatus.PAUSED ->
        "일시정지 · ${formatBytes(entry.bytesDownloaded)} · 바로 볼 수 있어요"
    DownloadStatus.QUEUED -> "대기 중 · 지금도 볼 수 있어요"
    // The bracketed code is the bug report: it is what the user reads back to us.
    // A failure from before the reason was recorded has none.
    DownloadStatus.FAILED -> entry.failure?.let { failure ->
        val where = failure.host?.let { " · $it" }.orEmpty()
        "실패 ${failure.tag}$where\n${failure.hint}"
    } ?: "실패 · 다시 시도할 수 있어요"
    DownloadStatus.REMOVING -> "삭제 중"
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824 -> String.format(Locale.US, "%.1fGB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576 -> String.format(Locale.US, "%.0fMB", bytes / 1_048_576.0)
    bytes >= 1024 -> String.format(Locale.US, "%.0fKB", bytes / 1024.0)
    else -> "${bytes}B"
}
