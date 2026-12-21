package com.ss2ux.dupclean

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)
    private val trashStore = TrashStore(app)

    var folderUris by mutableStateOf(prefs.folderUris.mapNotNull {
        try { Uri.parse(it) } catch (_: Exception) { null }
    })
        private set

    var scanning by mutableStateOf(false)
        private set
    var progress by mutableStateOf<ScanProgress?>(null)
        private set
    var result by mutableStateOf<ScanResult?>(null)
        private set

    /** 그룹 해시 → 휴지통으로 보낼 파일 URI 집합 */
    var selected by mutableStateOf<Map<String, Set<String>>>(emptyMap())
        private set

    var trash by mutableStateOf(trashStore.list())
        private set
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set

    private var scanJob: Job? = null

    fun takePersistable(uri: Uri, write: Boolean = true) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // 일부 제공자는 persist 불가 — 이번 세션만 사용
        }
        prefs.addFolder(uri)
        folderUris = prefs.folderUris.mapNotNull {
            try { Uri.parse(it) } catch (_: Exception) { null }
        }
    }

    fun removeFolder(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        prefs.removeFolder(uri.toString())
        folderUris = prefs.folderUris.mapNotNull {
            try { Uri.parse(it) } catch (_: Exception) { null }
        }
    }

    fun startScan() {
        if (folderUris.isEmpty()) {
            message = "폴더를 먼저 추가해 주세요"
            return
        }
        scanJob?.cancel()
        scanning = true
        result = null
        selected = emptyMap()
        progress = ScanProgress("시작", 0, 0, "")
        scanJob = viewModelScope.launch {
            try {
                val r = Scanner.scan(getApplication(), folderUris) { p ->
                    progress = p
                }
                result = r
                // 기본 선택: 각 그룹에서 첫 파일(경로순)만 남기고 나머지 선택
                selected = r.groups.associate { g ->
                    val keep = g.files.first().uri.toString()
                    g.hash to g.files.map { it.uri.toString() }.filter { it != keep }.toSet()
                }
                message = if (r.groups.isEmpty()) {
                    "중복 파일이 없어요 (검사 ${r.totalFiles}개)"
                } else {
                    "중복 그룹 ${r.groups.size}개 · 낭비 ${Hasher.formatSize(r.wasteBytes)}"
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                message = "검사를 멈췄어요"
            } catch (e: Exception) {
                message = "검사 실패: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                scanning = false
                progress = null
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
        scanning = false
        progress = null
    }

    fun toggleSelect(groupHash: String, fileUri: String, keepAtLeastOne: List<ScannedFile>) {
        val cur = selected[groupHash].orEmpty().toMutableSet()
        if (fileUri in cur) cur.remove(fileUri) else cur.add(fileUri)
        // 전부 선택되면 안 됨 — 최소 1개는 남겨야 함
        if (cur.size >= keepAtLeastOne.size) {
            message = "그룹마다 최소 1개 파일은 남겨야 해요"
            return
        }
        selected = selected + (groupHash to cur)
    }

    fun selectAllDuplicates() {
        val r = result ?: return
        selected = r.groups.associate { g ->
            val keep = g.files.first().uri.toString()
            g.hash to g.files.map { it.uri.toString() }.filter { it != keep }.toSet()
        }
    }

    fun clearSelection() {
        selected = emptyMap()
    }

    fun selectedCount(): Int = selected.values.sumOf { it.size }

    fun selectedBytes(): Long {
        val r = result ?: return 0L
        var sum = 0L
        for (g in r.groups) {
            val set = selected[g.hash] ?: continue
            sum += g.size * set.size
        }
        return sum
    }

    fun moveSelectedToTrash() {
        val r = result ?: return
        val picks = selected
        if (picks.values.all { it.isEmpty() }) {
            message = "휴지통으로 보낼 파일을 골라 주세요"
            return
        }
        busy = true
        viewModelScope.launch {
            var ok = 0
            var fail = 0
            withContext(Dispatchers.IO) {
                for (g in r.groups) {
                    val set = picks[g.hash] ?: continue
                    for (f in g.files) {
                        if (f.uri.toString() !in set) continue
                        val item = trashStore.moveToTrash(f, g.hash)
                        if (item != null) ok++ else fail++
                    }
                }
            }
            trash = trashStore.list()
            // 결과에서 삭제된 항목 제거 후 그룹 재구성
            refreshResultAfterDelete()
            busy = false
            message = when {
                fail == 0 -> "휴지통으로 ${ok}개 옮겼어요"
                ok == 0 -> "옮기지 못했어요 (쓰기 권한·파일 잠금 등을 확인해 주세요)"
                else -> "휴지통 ${ok}개 · 실패 ${fail}개"
            }
        }
    }

    private fun refreshResultAfterDelete() {
        val r = result ?: return
        val remaining = r.groups.mapNotNull { g ->
            val set = selected[g.hash].orEmpty()
            val left = g.files.filter { it.uri.toString() !in set }
            if (left.size >= 2) g.copy(files = left)
            else null
        }
        result = r.copy(
            groups = remaining,
            wasteBytes = remaining.sumOf { it.wasteBytes }
        )
        selected = emptyMap()
    }

    fun refreshTrash() {
        trash = trashStore.list()
    }

    fun purgeTrashItem(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            trashStore.purge(id)
            trash = trashStore.list()
            message = "영구 삭제했어요"
        }
    }

    fun purgeAllTrash() {
        viewModelScope.launch(Dispatchers.IO) {
            val n = trashStore.purgeAll()
            trash = trashStore.list()
            message = "휴지통 ${n}개를 비웠어요"
        }
    }

    fun restoreTrashItem(item: TrashItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = trashStore.restore(item)
            trash = trashStore.list()
            message = if (ok) "복원했어요: ${item.originalName}"
            else "복원 실패 (원래 폴더 권한이 없거나 경로를 찾을 수 없어요)"
        }
    }
}
