package com.bandmr.app.ui.library

import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bandmr.app.Locator
import com.bandmr.app.R
import com.bandmr.app.data.AppDesign
import com.bandmr.app.data.LibrarySort
import com.bandmr.app.data.LocalImportState
import com.bandmr.app.data.Song
import com.bandmr.app.data.deleteSong
import com.bandmr.app.data.importLocalSong
import com.bandmr.app.data.renameSong
import com.bandmr.app.data.songTitleOrNull
import com.bandmr.app.separation.Tier
import com.bandmr.app.transfer.BackgroundTransfers
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.TrackArtwork
import com.bandmr.app.ui.components.formatTime
import com.bandmr.app.ui.theme.LocalAppDesign
import com.bandmr.app.youtube.ImportState
import com.bandmr.app.youtube.YouTubeImport
import com.bandmr.app.youtube.YouTubeUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator

@Composable
fun LibraryScreen(
    sharedText: String?,
    onSharedTextConsumed: () -> Unit,
    onOpenSong: (Long) -> Unit,
) {
    val songs by Locator.librarySongState.collectAsState()
    val sort by Locator.librarySortState.collectAsState()
    val design = LocalAppDesign.current
    val scope = rememberCoroutineScope()
    var pendingDelete by remember { mutableStateOf<Song?>(null) }
    var pendingRename by remember { mutableStateOf<Song?>(null) }
    val importState by YouTubeImport.state.collectAsState()
    val localImportState by Locator.localImports.state.collectAsState()
    val addingFile = localImportState == LocalImportState.Running
    var showLinkDialog by remember { mutableStateOf(false) }
    var linkUrl by remember { mutableStateOf("") }
    val snackbar = remember { SnackbarHostState() }
    var query by rememberSaveable { mutableStateOf("") }
    var separatedOnly by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    // 칩 숫자와 목록은 같은 검색 결과에서 센다. 전체 곡 수를 두면 한 곡만 보여도 "전체 5"가 남는다.
    val matchedSongs = remember(songs, query) { songsMatchingQuery(songs, query) }
    val visibleSongs = remember(matchedSongs, separatedOnly, sort) {
        sortedSongs(if (separatedOnly) matchedSongs.filter { it.isSeparated } else matchedSongs, sort)
    }
    var reveal by remember { mutableStateOf<Reveal?>(null) }

    fun revealAddedSong() {
        query = ""
        separatedOnly = false
        focusManager.clearFocus()
        scope.launch { reveal = Locator.songDao.newestId()?.let { Reveal(it) } }
    }

    // 최신순이 아니면 새 곡이 목록 중간에 들어가고, 이름순에서 이름을 바꾼 곡은 다른 자리로 간다.
    // 목록에 반영된 뒤 그 자리로 옮긴다.
    LaunchedEffect(reveal, songs, visibleSongs) {
        val index = reveal?.let { revealIndex(it, songs, visibleSongs) } ?: return@LaunchedEffect
        if (index >= 0) listState.scrollToItem(if (index == 0) 0 else index + LIST_HEADER_ITEMS)
        reveal = null
    }

    // 다른 앱에서 공유한 링크는 창을 열고 바로 추가를 시작한다.
    LaunchedEffect(sharedText) {
        val text = sharedText ?: return@LaunchedEffect
        onSharedTextConsumed()
        val link = YouTubeUrl.linkInSharedText(text)
        when {
            link == null -> scope.launch { snackbar.showSnackbar("공유한 내용에서 유튜브 링크를 찾지 못했어요.") }
            YouTubeImport.start(link) -> {
                linkUrl = link
                showLinkDialog = true
            }
            else -> scope.launch { snackbar.showSnackbar("다른 곡을 추가하고 있어요. 끝난 뒤 다시 공유해 주세요.") }
        }
    }

    // 다이얼로그를 닫아도 새 곡이 검색·분리 필터에 가려지지 않게 한다.
    LaunchedEffect(importState) {
        if (importState is ImportState.Done) {
            revealAddedSong()
            showLinkDialog = false
            YouTubeImport.dismiss()
        }
    }

    // 디코딩 중 화면을 벗어났다가 돌아와도 완료·실패 결과를 이어서 반영한다.
    LaunchedEffect(localImportState) {
        when (localImportState) {
            LocalImportState.Done -> {
                Locator.localImports.consume(LocalImportState.Done)
                revealAddedSong()
            }
            LocalImportState.Failed -> {
                Locator.localImports.consume(LocalImportState.Failed)
                scope.launch {
                    snackbar.showSnackbar("곡을 추가하지 못했습니다. 재생 가능한 오디오 파일인지 확인해 주세요.")
                }
            }
            else -> Unit
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            Locator.localImports.start {
                BackgroundTransfers.keepAlive {
                    Locator.startupCleanup.await()
                    val (title, durationMs) = readMetadata(uri)
                    importLocalSong(Locator.context, Locator.database, uri, title, durationMs)
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        DesignBackdrop()
        Scaffold(
        modifier = Modifier.imePadding(),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.background) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            linkUrl = ""
                            YouTubeImport.dismiss()
                            showLinkDialog = true
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 54.dp),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(painterResource(R.drawable.ic_link), contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("링크로 추가", Modifier.padding(start = 8.dp))
                    }
                    Button(
                        onClick = { picker.launch(arrayOf("audio/*")) },
                        enabled = !addingFile,
                        modifier = Modifier.weight(1f).heightIn(min = 54.dp),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text(if (addingFile) "곡 준비 중…" else "곡 추가", Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            state = listState,
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (songs.isEmpty()) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 44.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            TrackArtwork(seed = 0, size = 112.dp)
                            Spacer(Modifier.height(4.dp))
                            Text("첫 곡으로 시작해 볼까요", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                            Text(
                                "음악 파일이나 유튜브 링크를 추가하고\n연습할 악기의 소리를 조절해 보세요.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                            StatusBadge("보컬부터 드럼, 기타까지", active = true)
                        }
                    }
                }
                item {
                    Text(
                        "곡을 추가한 뒤 바로 연습하거나, AI 분리로 악기별 볼륨을 더 세밀하게 조절할 수 있어요.",
                        Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("연습할 곡 찾기") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "검색어 지우기")
                            }
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                        shape = MaterialTheme.shapes.medium,
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                            focusedContainerColor = MaterialTheme.colorScheme.surface,
                        ),
                    )
                }
                item {
                    val chipColors = if (
                        design == AppDesign.SNOW || design == AppDesign.INK || design == AppDesign.MOSS
                    ) {
                        FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        FilterChipDefaults.filterChipColors()
                    }
                    // 곡 수가 늘거나 글자가 커져 칩이 화면을 넘으면 옆으로 민다.
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(selected = !separatedOnly, onClick = { separatedOnly = false }, label = { Text("전체 ${matchedSongs.size}") }, colors = chipColors)
                        FilterChip(selected = separatedOnly, onClick = { separatedOnly = true }, label = { Text("AI 분리 완료 ${matchedSongs.count { it.isSeparated }}") }, colors = chipColors)
                        SortChip(sort) { selected ->
                            Locator.appScope.launch { Locator.settings.setLibrarySort(selected) }
                            // 순서가 바뀌면 보던 곡이 다른 자리로 가므로 처음부터 보여 준다.
                            scope.launch { listState.scrollToItem(0) }
                        }
                    }
                }
                if (visibleSongs.isEmpty()) {
                    item {
                        Text(
                            if (query.isNotBlank()) "검색 결과가 없어요. 다른 곡 이름을 입력해 주세요."
                            else "아직 분리한 곡이 없어요. 곡을 열어 AI 분리를 시작해 보세요.",
                            Modifier.fillMaxWidth().padding(vertical = 40.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                items(visibleSongs, key = { it.id }) { song ->
                    SongRow(
                        song = song,
                        onClick = { onOpenSong(song.id) },
                        onRename = { pendingRename = song },
                        onDelete = { pendingDelete = song },
                    )
                }
            }
        }
    }
    }

    if (showLinkDialog) {
        val busy = YouTubeImport.isRunning()
        var confirmStop by remember(busy) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = {
                // 진행 중이어도 다이얼로그만 닫으면 백그라운드(appScope)에서 계속 진행된다
                showLinkDialog = false
                YouTubeImport.dismiss()
            },
            title = { Text("유튜브 링크로 곡 추가") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = linkUrl,
                        onValueChange = { linkUrl = it },
                        singleLine = true,
                        enabled = !busy,
                        placeholder = { Text("https://youtu.be/… 또는 watch?v=…") },
                    )
                    when (val st = importState) {
                        is ImportState.Resolving ->
                            StatusRow(text = "영상 정보를 가져오는 중…")
                        is ImportState.Downloading -> {
                            val p = st.progress
                            if (p != null) {
                                LinearProgressIndicator(
                                    progress = { p },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            Text(
                                buildString {
                                    append(st.title)
                                    val mb = st.receivedBytes / (1024 * 1024)
                                    // 전체 크기를 모르면 progress가 null이다
                                    if (p != null) {
                                        append(" · ${(p * 100).toInt()}%")
                                    } else if (mb > 0) {
                                        append(" · $mb MB")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        is ImportState.PreparingCache ->
                            StatusRow(text = "'${st.title}' 재생 캐시 준비 중…")
                        is ImportState.Failed -> Text(
                            st.message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        ImportState.Idle -> Unit
                        is ImportState.Done -> Unit
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = linkUrl.isNotBlank() && !busy,
                    onClick = { YouTubeImport.start(linkUrl) },
                ) {
                    Text(if (busy) "진행 중…" else "추가")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (busy) {
                        TextButton(onClick = { confirmStop = true }) { Text("중단") }
                    }
                    TextButton(onClick = {
                        showLinkDialog = false
                        YouTubeImport.dismiss()
                    }) { Text("닫기") }
                }
            },
        )

        if (confirmStop && busy) {
            AlertDialog(
                onDismissRequest = { confirmStop = false },
                title = { Text("곡 추가를 중단할까요?") },
                text = { Text("유튜브에서 곡을 가져오는 작업을 중단합니다.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmStop = false
                        if (YouTubeImport.isRunning()) {
                            YouTubeImport.cancel()
                            showLinkDialog = false
                        }
                    }) { Text("중단하기") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmStop = false }) { Text("계속하기") }
                },
            )
        }
    }

    pendingRename?.let { song ->
        RenameSongDialog(
            song = song,
            onDismiss = { pendingRename = null },
            onRename = { title ->
                Locator.appScope.launch { renameSong(song.id, title) }
                reveal = Reveal(song.id, title, visibleSongs.indexOfFirst { it.id == song.id })
                pendingRename = null
            },
        )
    }

    pendingDelete?.let { song ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("곡 삭제") },
            text = { Text("'${song.title}'을(를) 목록에서 삭제할까요?\n\n앱에 저장된 캐시와 AI 분리 결과도 함께 삭제됩니다.") },
            confirmButton = {
                TextButton(onClick = {
                    Locator.appScope.launch {
                        deleteSong(song)
                    }
                    pendingDelete = null
                }) { Text("삭제") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("취소") } },
        )
    }
}

@Composable
private fun StatusRow(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CircularProgressIndicator(Modifier.size(16.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SortChip(sort: LibrarySort, onSelect: (LibrarySort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(sort.label) },
            trailingIcon = { Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) },
            modifier = Modifier.semantics { contentDescription = "정렬: ${sort.label}" },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            LibrarySort.entries.forEach { option ->
                val selected = option == sort
                DropdownMenuItem(
                    text = { Text(option.label) },
                    trailingIcon = { if (selected) Icon(Icons.Default.Check, contentDescription = "선택됨") },
                    onClick = {
                        open = false
                        if (!selected) onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun RenameSongDialog(song: Song, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var entry by remember { mutableStateOf(TextFieldValue(song.title, TextRange(0, song.title.length))) }
    val title = songTitleOrNull(entry.text)
    val focus = remember { FocusRequester() }

    fun submit() {
        when (title) {
            null -> Unit
            song.title -> onDismiss()
            else -> onRename(title)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("이름 변경") },
        text = {
            // 다이얼로그 내용은 따로 구성된다. 입력란이 붙은 뒤에 요청하도록 같은 자리에 둔다.
            LaunchedEffect(Unit) { focus.requestFocus() }
            OutlinedTextField(
                value = entry,
                onValueChange = { entry = it },
                modifier = Modifier.focusRequester(focus),
                label = { Text("곡 이름") },
                isError = title == null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        },
        confirmButton = {
            TextButton(onClick = ::submit, enabled = title != null && title != song.title) { Text("저장") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}

@Composable
private fun SongRow(song: Song, onClick: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    val design = LocalAppDesign.current
    val openRow = design == AppDesign.MONO || design == AppDesign.BLUE || design == AppDesign.SNOW || design == AppDesign.MOSS || design == AppDesign.ALBUM
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = when (design) {
            AppDesign.SNOW -> 2.dp
            AppDesign.ALBUM -> 3.dp
            else -> 0.dp
        },
        border = if (openRow) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            Row(
                Modifier.padding(
                    start = if (design == AppDesign.MONO) 0.dp else 14.dp,
                    end = 4.dp,
                    top = if (design == AppDesign.BLUE) 18.dp else 14.dp,
                    bottom = if (design == AppDesign.BLUE) 18.dp else 14.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackArtwork(
                    seed = song.id,
                    size = when (design) {
                        AppDesign.MONO, AppDesign.SNOW, AppDesign.INK -> 48.dp
                        AppDesign.BLUE -> 72.dp
                        else -> 56.dp
                    },
                    label = if (
                        design == AppDesign.SNOW || design == AppDesign.INK || design == AppDesign.MOSS
                    ) song.title else null,
                )
                Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(song.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        formatTime(song.durationMs) + if (song.isSeparated) " · AI ${Tier.findById(song.separatedTier)?.chipLabel ?: Tier.LEGACY_LABEL}" else " · 원본 오디오",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (song.isSeparated) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "${song.title} 더보기", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("이름 변경") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = { menuOpen = false; onRename() },
                        )
                        DropdownMenuItem(
                            text = { Text("곡 삭제", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                            onClick = { menuOpen = false; onDelete() },
                        )
                    }
                }
            }
            if (design == AppDesign.MONO) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/** 검색어에 걸리는 곡. 비어 있으면 전체. 칩 개수와 목록이 이 결과를 함께 쓴다. */
internal fun songsMatchingQuery(songs: List<Song>, query: String): List<Song> {
    val needle = query.trim()
    if (needle.isEmpty()) return songs
    return songs.filter { it.title.contains(needle, ignoreCase = true) }
}

/** [songs]는 최근 추가순으로 들어온다. 이름이 같은 곡은 그 순서를 유지한다. */
internal fun sortedSongs(
    songs: List<Song>,
    sort: LibrarySort,
    collator: Comparator<in String> = Collator.getInstance(),
): List<Song> = when (sort) {
    LibrarySort.RECENT -> songs
    LibrarySort.OLDEST -> songs.asReversed()
    LibrarySort.TITLE -> songs.sortedWith(compareBy(collator) { it.title })
}

/**
 * 목록에 반영되면 그 자리로 옮길 곡. 이름을 바꾼 곡은 [title]로 반영될 때까지 기다리고,
 * 바꾸기 전 자리([fromIndex])에 그대로 있으면 옮기지 않는다.
 */
internal data class Reveal(val songId: Long, val title: String? = null, val fromIndex: Int = -1) {
    fun matches(song: Song) = song.id == songId && (title == null || song.title == title)
}

/** 옮길 곳의 [visibleSongs] 위치. 아직 [songs]에 반영되지 않았으면 null, 검색·필터에 가려졌거나 자리가 그대로면 -1. */
internal fun revealIndex(reveal: Reveal, songs: List<Song>, visibleSongs: List<Song>): Int? {
    if (songs.none(reveal::matches)) return null
    return visibleSongs.indexOfFirst(reveal::matches).takeIf { it != reveal.fromIndex } ?: -1
}

/** 곡 목록 앞에 놓인 검색창과 칩 줄. 곡의 목록 위치를 스크롤 위치로 바꿀 때 더한다. */
private const val LIST_HEADER_ITEMS = 2

private suspend fun readMetadata(uri: Uri): Pair<String, Long> =
    withContext(Dispatchers.IO) {
        var title: String? = null
        var duration = 0L
        runCatching {
            MediaMetadataRetriever().use { r ->
                r.setDataSource(Locator.context, uri)
                title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            }
        }
        val fallbackName = queryDisplayName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "제목 없음"
        (title?.takeIf { it.isNotBlank() } ?: fallbackName) to duration
    }

/** 제목 태그가 없는 파일(예: yt-dlp 변환본)을 위해 표시용 파일명을 조회한다 */
private fun queryDisplayName(uri: Uri): String? =
    runCatching {
        Locator.context.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.substringBeforeLast('.') else null
        }
    }.getOrNull()
