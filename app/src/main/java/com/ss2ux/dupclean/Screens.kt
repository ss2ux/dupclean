package com.ss2ux.dupclean

import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RestoreFromTrash
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(vm: AppViewModel) {
    var tab by remember { mutableIntStateOf(0) }
    var confirmTrash by remember { mutableStateOf(false) }
    var confirmPurgeAll by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (tab) {
                            0 -> "중복 정리"
                            else -> "휴지통"
                        }
                    )
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Outlined.Folder, contentDescription = null) },
                    label = { Text("검사") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = {
                        tab = 1
                        vm.refreshTrash()
                    },
                    icon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                    label = { Text("휴지통 ${vm.trash.size}") }
                )
            }
        }
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
        ) {
            when (tab) {
                0 -> ScanTab(
                    vm = vm,
                    onRequestTrash = { confirmTrash = true }
                )
                else -> TrashTab(
                    vm = vm,
                    onPurgeAll = { confirmPurgeAll = true }
                )
            }
        }
    }

    vm.message?.let { msg ->
        LaunchedEffect(msg) {
            // 스낵바 대신 짧은 다이얼로그로 표시 후 지움
        }
    }
    // 메시지 배너
    vm.message?.let { msg ->
        AlertDialog(
            onDismissRequest = { vm.message = null },
            title = { Text("알림") },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = { vm.message = null }) { Text("확인") }
            }
        )
    }

    if (confirmTrash) {
        val n = vm.selectedCount()
        val bytes = Hasher.formatSize(vm.selectedBytes())
        AlertDialog(
            onDismissRequest = { confirmTrash = false },
            title = { Text("휴지통으로 이동") },
            text = {
                Text(
                    "선택한 ${n}개 파일($bytes)을 휴지통으로 옮길까요?\n" +
                        "원본은 삭제되고, 휴지통에서 복원하거나 영구 삭제할 수 있어요."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmTrash = false
                    vm.moveSelectedToTrash()
                }) { Text("옮기기") }
            },
            dismissButton = {
                TextButton(onClick = { confirmTrash = false }) { Text("취소") }
            }
        )
    }

    if (confirmPurgeAll) {
        AlertDialog(
            onDismissRequest = { confirmPurgeAll = false },
            title = { Text("휴지통 비우기") },
            text = { Text("휴지통의 모든 파일을 영구 삭제할까요? 되돌릴 수 없어요.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPurgeAll = false
                    vm.purgeAllTrash()
                }) { Text("비우기") }
            },
            dismissButton = {
                TextButton(onClick = { confirmPurgeAll = false }) { Text("취소") }
            }
        )
    }
}

@Composable
private fun ScanTab(vm: AppViewModel, onRequestTrash: () -> Unit) {
    val context = LocalContext.current

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) vm.takePersistable(uri, write = true)
    }

    // Download 폴더: PRIMARY download tree URI 시도
    fun openDownloads() {
        val download = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        // SAF 초기 URI 힌트
        val hint = try {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Download"
            )
        } catch (_: Exception) {
            null
        }
        // OpenDocumentTree 는 initial URI 를 Intent extra 로
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
            if (hint != null) {
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, hint)
            }
        }
        // ActivityResultContracts.OpenDocumentTree 는 initial 을 직접 지원하지 않는 버전이 있어
        // 일반 picker 로 열고, 사용자가 Download 를 고르도록 안내. 힌트가 되는 기기에서는 열림.
        folderPicker.launch(hint)
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Text(
            "파일 이름이 달라도 내용(해시)이 같으면 중복으로 찾아요.\n선택한 폴더와 그 안의 모든 하위 폴더를 검사합니다.",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 12.dp)
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = { folderPicker.launch(null) }, modifier = Modifier.weight(1f)) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                Text(" 폴더 추가", maxLines = 1)
            }
            Button(onClick = { openDownloads() }, modifier = Modifier.weight(1f)) {
                Icon(Icons.Outlined.Folder, contentDescription = null)
                Text(" Download", maxLines = 1)
            }
        }

        Spacer(Modifier.height(8.dp))

        if (vm.folderUris.isEmpty()) {
            Text(
                "아직 검사할 폴더가 없어요. 「Download」 또는 「폴더 추가」로 권한을 주세요.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            Text("검사 대상", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            for (u in vm.folderUris) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        displayName(u),
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 13.sp
                    )
                    TextButton(onClick = { vm.removeFolder(u) }) { Text("제거") }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (vm.scanning) {
                Button(onClick = { vm.cancelScan() }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Outlined.Stop, contentDescription = null)
                    Text(" 중지")
                }
            } else {
                Button(
                    onClick = { vm.startScan() },
                    enabled = vm.folderUris.isNotEmpty() && !vm.busy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                    Text(" 중복 검사")
                }
            }
        }

        vm.progress?.let { p ->
            Spacer(Modifier.height(8.dp))
            Text("${p.phase} · ${p.scanned}${if (p.totalHint > 0) "/${p.totalHint}" else ""}", fontSize = 12.sp)
            if (p.currentName.isNotEmpty()) {
                Text(p.currentName, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
        }

        val r = vm.result
        if (r != null && !vm.scanning) {
            Spacer(Modifier.height(12.dp))
            Text(
                "파일 ${r.totalFiles}개 · 중복 그룹 ${r.groups.size}개 · 회수 가능 ${Hasher.formatSize(r.wasteBytes)}",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )

            if (r.groups.isNotEmpty()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { vm.selectAllDuplicates() }) { Text("기본 선택") }
                    TextButton(onClick = { vm.clearSelection() }) { Text("선택 해제") }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = onRequestTrash,
                        enabled = vm.selectedCount() > 0 && !vm.busy
                    ) {
                        Icon(Icons.Outlined.DeleteSweep, contentDescription = null)
                        Text(" 휴지통 ${vm.selectedCount()}")
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.fillMaxSize()) {
                items(r.groups, key = { it.hash }) { g ->
                    DupGroupCard(vm, g)
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun DupGroupCard(vm: AppViewModel, g: DupGroup) {
    val sel = vm.selected[g.hash].orEmpty()
    Card(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                "${g.files.size}개 동일 · ${Hasher.formatSize(g.size)} · 낭비 ${Hasher.formatSize(g.wasteBytes)}",
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp
            )
            Text(
                "SHA-256: ${g.hash.take(12)}…",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            for (f in g.files) {
                val uriStr = f.uri.toString()
                val checked = uriStr in sel
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { vm.toggleSelect(g.hash, uriStr, g.files) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { vm.toggleSelect(g.hash, uriStr, g.files) }
                    )
                    Column(Modifier.weight(1f)) {
                        Text(f.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            f.pathHint,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!checked) {
                        FilterChip(
                            selected = true,
                            onClick = {},
                            label = { Text("남김", fontSize = 11.sp) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrashTab(vm: AppViewModel, onPurgeAll: () -> Unit) {
    var pendingPurge by remember { mutableStateOf<TrashItem?>(null) }
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${vm.trash.size}개 · ${Hasher.formatSize(vm.trash.sumOf { it.size })}",
                modifier = Modifier.weight(1f),
                fontSize = 13.sp
            )
            if (vm.trash.isNotEmpty()) {
                OutlinedButton(onClick = onPurgeAll) {
                    Text("전체 비우기")
                }
            }
        }

        if (vm.trash.isEmpty()) {
            Text(
                "휴지통이 비어 있어요.\n중복 검사에서 파일을 고른 뒤 「휴지통」으로 옮기면 여기 쌓입니다.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 24.dp)
            )
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(vm.trash, key = { it.id }) { item ->
                    Card(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(item.originalName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                item.originalPathHint,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${Hasher.formatSize(item.size)} · ${fmt.format(Date(item.deletedAt))}",
                                fontSize = 12.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { vm.restoreTrashItem(item) }) {
                                    Icon(Icons.Outlined.RestoreFromTrash, contentDescription = null)
                                    Text(" 복원")
                                }
                                TextButton(onClick = { pendingPurge = item }) {
                                    Text("영구 삭제")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingPurge?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingPurge = null },
            title = { Text("영구 삭제") },
            text = { Text("${item.originalName} 을(를) 완전히 삭제할까요?") },
            confirmButton = {
                TextButton(onClick = {
                    vm.purgeTrashItem(item.id)
                    pendingPurge = null
                }) { Text("삭제") }
            },
            dismissButton = {
                TextButton(onClick = { pendingPurge = null }) { Text("취소") }
            }
        )
    }
}

private fun displayName(uri: Uri): String {
    val s = uri.toString()
    // content://.../tree/primary%3ADownload → Download
    val last = uri.lastPathSegment?.replace("%3A", ":")?.replace("%2F", "/") ?: s
    return last.substringAfterLast(':').ifBlank { last }
}
