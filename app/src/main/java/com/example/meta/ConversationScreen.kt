package com.example.meta

import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.meta.wearable.dat.core.types.Permission
import java.io.File
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConversationScreen(
    status: GlassesState,
    entries: List<ConversationEntry>,
    connect: () -> Unit,
    updateGlasses: () -> Unit,
    requestPermission: (Permission) -> Unit,
    listen: () -> Unit,
    command: (VoiceCommand) -> Unit,
    dismissError: () -> Unit,
) {
    val list = rememberLazyListState()
    var media by remember { mutableStateOf<ConversationEntry?>(null) }
    val commandInProgress = status.busy || status.weatherPermissionPending
    val activity = when {
        status.weatherPermissionPending -> "Waiting for location permission"
        status.recording && status.listening -> "Recording · Listening"
        status.recording -> "Recording"
        status.listening -> "Listening"
        status.busy -> "Working…"
        status.registering -> "Connecting to Meta AI…"
        status.registered && status.firmwareUpdateRequired -> "Glasses update required"
        status.connected -> "Glasses connected"
        status.registered -> "Linked to Meta AI"
        else -> "Glasses disconnected"
    }

    val showPartial = status.partial.isNotEmpty()
    val newestFirst = remember(entries) { entries.asReversed() }
    LaunchedEffect(entries.lastOrNull()?.id, showPartial) {
        val count = entries.size + if (showPartial) 1 else 0
        if (count > 0 && list.firstVisibleItemIndex < 3 && !list.isScrollInProgress) {
            snapshotFlow { list.layoutInfo.totalItemsCount }.first { it == count }
            list.scrollToItem(0)
        }
    }

    Scaffold { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("Glasses conversation", style = MaterialTheme.typography.headlineSmall)
                Text(
                    activity,
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (status.listening || status.recording) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            HorizontalDivider()
            status.error?.let { message ->
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            message,
                            Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = dismissError) { Text("Dismiss") }
                    }
                }
            }

            if (entries.isEmpty() && !showPartial) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp), contentAlignment = Alignment.CenterStart) {
                    Column(Modifier.widthIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("No conversation yet", style = MaterialTheme.typography.titleLarge)
                        Text(
                            if (status.registered) "Transcripts, commands, photos, and videos appear here."
                            else "Pair your glasses in Meta AI, then connect this app.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    state = list,
                    reverseLayout = true,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
                ) {
                    if (showPartial) {
                        item(key = "partial") {
                            Text(
                                status.partial,
                                Modifier.padding(12.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(newestFirst, key = { it.id }) { entry ->
                        ConversationItem(entry = entry, open = { media = entry })
                    }
                }
            }

            HorizontalDivider()
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!status.registered) {
                    Button(onClick = connect, enabled = !status.registering) { Text("Connect glasses") }
                } else if (status.firmwareUpdateRequired) {
                    Button(onClick = updateGlasses) { Text("Update glasses") }
                } else {
                    if (status.microphone) {
                        Button(onClick = listen, enabled = !commandInProgress) {
                            Text(if (status.handsFree) "Stop listening" else "Start listening")
                        }
                    } else {
                        Button(onClick = { requestPermission(Permission.MICROPHONE) }) { Text("Allow microphone") }
                    }
                    if (status.camera) {
                        OutlinedButton(
                            onClick = { command(VoiceCommand.PHOTO) }, enabled = !commandInProgress,
                        ) { Text("Photo") }
                        OutlinedButton(
                            onClick = { command(if (status.recording) VoiceCommand.STOP_VIDEO else VoiceCommand.START_VIDEO) },
                            enabled = !commandInProgress,
                        ) { Text(if (status.recording) "Stop video" else "Record video") }
                    } else {
                        OutlinedButton(onClick = { requestPermission(Permission.CAMERA) }) { Text("Allow camera") }
                    }
                }
            }
        }
    }

    media?.let { MediaDialog(it) { media = null } }
}

@Composable
private fun ConversationItem(entry: ConversationEntry, open: () -> Unit) {
    val context = LocalContext.current
    val timestamp = remember(entry.time, context) {
        val date = Date(entry.time)
        val day = android.text.format.DateUtils.getRelativeTimeSpanString(
            entry.time, System.currentTimeMillis(), android.text.format.DateUtils.DAY_IN_MILLIS,
        ).toString()
        "$day · ${android.text.format.DateFormat.getTimeFormat(context).format(date)}"
    }
    val outgoing = entry.direction == Direction.APP_TO_GLASSES
    val color = if (outgoing) MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.surfaceVariant
    val foreground = if (outgoing) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onSurfaceVariant

    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
        Surface(
            modifier = Modifier.widthIn(max = 420.dp),
            color = color,
            contentColor = foreground,
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "${entry.direction.label} · ${entry.type.label}",
                    style = MaterialTheme.typography.labelMedium,
                )
                if (entry.media != null) {
                    val video = entry.type == EntryType.VIDEO
                    val thumbnail by rememberThumbnail(entry.media, video)
                    Box(
                        Modifier.widthIn(max = 260.dp).fillMaxWidth().aspectRatio(4f / 3f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .clickable(onClickLabel = if (video) "Play video" else "Open photo", onClick = open),
                        contentAlignment = Alignment.Center,
                    ) {
                        thumbnail?.let {
                            Image(it, entry.text, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        }
                        if (thumbnail == null || video) {
                            Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(20.dp)) {
                                Text(
                                    if (video) "Play video" else "Open photo",
                                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }
                Text(entry.text, style = MaterialTheme.typography.bodyLarge)
                if (entry.type == EntryType.WEATHER) {
                    Text(
                        buildAnnotatedString {
                            val linkStyle = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline))
                            append("Summary from ")
                            withLink(LinkAnnotation.Url("https://open-meteo.com/", linkStyle)) { append("Open-Meteo") }
                            append(" · ")
                            withLink(LinkAnnotation.Url("https://creativecommons.org/licenses/by/4.0/", linkStyle)) {
                                append("CC BY 4.0")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Text(timestamp, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun MediaDialog(entry: ConversationEntry, close: () -> Unit) {
    val file = entry.media ?: return
    val video = entry.type == EntryType.VIDEO
    var failure by remember(file) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(entry.type.label) },
        text = {
            if (failure) {
                Text("This file couldn’t be opened.")
            } else if (video) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f).heightIn(max = 420.dp),
                    factory = { context ->
                        VideoView(context).apply {
                            setMediaController(MediaController(context))
                            setOnErrorListener { _, _, _ -> failure = true; true }
                            setVideoPath(file.path)
                            start()
                        }
                    },
                    onRelease = { it.stopPlayback() },
                )
            } else {
                val image by rememberThumbnail(file, false, maxSide = 1400)
                val bitmap = image
                if (bitmap != null) {
                    Image(bitmap, "Captured photo", Modifier.fillMaxWidth().heightIn(max = 440.dp),
                        contentScale = ContentScale.Fit)
                } else {
                    Text("Preview unavailable")
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close") } },
    )
}

@Composable
private fun rememberThumbnail(file: File, video: Boolean, maxSide: Int = 520) =
    produceState<ImageBitmap?>(null, file, video, maxSide) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (video) {
                    MediaMetadataRetriever().use { retriever ->
                        retriever.setDataSource(file.path)
                        retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxSide, maxSide)
                    }
                } else {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                        val sampleSize = (maxOf(info.size.width, info.size.height) / maxSide).coerceAtLeast(1)
                        decoder.setTargetSampleSize(sampleSize)
                    }
                }?.asImageBitmap()
            }.getOrNull()
        }
    }
