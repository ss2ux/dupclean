package com.ss2ux.dupclean

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** 스캔으로 찾은 파일 하나 */
data class ScannedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val pathHint: String,   // 표시용 상대 경로 (폴더/하위/파일)
    val lastModified: Long
)

/** 해시가 같은 파일들의 묶음 */
data class DupGroup(
    val hash: String,
    val size: Long,
    val files: List<ScannedFile>
) {
    val wasteBytes: Long get() = size * (files.size - 1).coerceAtLeast(0)
}

data class ScanProgress(
    val phase: String,
    val scanned: Int,
    val totalHint: Int,
    val currentName: String
)

data class ScanResult(
    val groups: List<DupGroup>,
    val totalFiles: Int,
    val uniqueFiles: Int,
    val wasteBytes: Long
)

/**
 * SAF DocumentFile 트리를 재귀로 돌며
 * 1) 크기별로 묶고
 * 2) 같은 크기만 부분 해시 → 전체 해시로 중복을 가린다.
 */
object Scanner {

    /** 앞부분 해시 길이 (1MB). 다르면 전체 해시 생략 */
    private const val PARTIAL = 1L * 1024 * 1024

    suspend fun scan(
        context: Context,
        rootUris: List<Uri>,
        onProgress: (ScanProgress) -> Unit
    ): ScanResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val all = ArrayList<ScannedFile>()

        // 1) 목록 수집 (하위 폴더 전부)
        for (root in rootUris) {
            val doc = DocumentFile.fromTreeUri(context, root) ?: continue
            walk(doc, doc.name ?: "폴더", all, onProgress)
        }
        onProgress(ScanProgress("크기 분류", all.size, all.size, ""))

        // 2) 크기별 그룹 (1개뿐인 크기는 중복 후보가 아님)
        val bySize = all.groupBy { it.size }.filter { it.value.size >= 2 && it.key > 0L }
        val candidates = bySize.values.flatten()
        onProgress(ScanProgress("부분 해시", 0, candidates.size, ""))

        // 3) 부분 해시
        val partialMap = HashMap<String, MutableList<ScannedFile>>() // size|partialHash → files
        var i = 0
        for (f in candidates) {
            coroutineContext.ensureActive()
            val ph = Hasher.sha256(resolver, f.uri, PARTIAL) ?: continue
            val key = "${f.size}|$ph"
            partialMap.getOrPut(key) { ArrayList() }.add(f)
            i++
            if (i % 8 == 0) onProgress(ScanProgress("부분 해시", i, candidates.size, f.name))
        }
        val partialCandidates = partialMap.values.filter { it.size >= 2 }.flatten()
        onProgress(ScanProgress("전체 해시", 0, partialCandidates.size, ""))

        // 4) 전체 해시
        val fullMap = HashMap<String, MutableList<ScannedFile>>()
        i = 0
        for (f in partialCandidates) {
            coroutineContext.ensureActive()
            val h = Hasher.sha256(resolver, f.uri) ?: continue
            fullMap.getOrPut(h) { ArrayList() }.add(f)
            i++
            if (i % 4 == 0) onProgress(ScanProgress("전체 해시", i, partialCandidates.size, f.name))
        }

        val groups = fullMap
            .filter { it.value.size >= 2 }
            .map { (h, files) ->
                DupGroup(h, files.first().size, files.sortedBy { it.pathHint })
            }
            .sortedByDescending { it.wasteBytes }

        val waste = groups.sumOf { it.wasteBytes }
        val dupCount = groups.sumOf { it.files.size }
        ScanResult(
            groups = groups,
            totalFiles = all.size,
            uniqueFiles = all.size - (dupCount - groups.size),
            wasteBytes = waste
        )
    }

    private suspend fun walk(
        dir: DocumentFile,
        pathPrefix: String,
        out: MutableList<ScannedFile>,
        onProgress: (ScanProgress) -> Unit
    ) {
        coroutineContext.ensureActive()
        val children = try {
            dir.listFiles()
        } catch (_: Exception) {
            return
        }
        for (child in children) {
            coroutineContext.ensureActive()
            val name = child.name ?: continue
            if (name.startsWith(".")) continue // 숨김 파일/폴더 건너뜀
            val path = if (pathPrefix.isEmpty()) name else "$pathPrefix/$name"
            if (child.isDirectory) {
                walk(child, path, out, onProgress)
            } else if (child.isFile) {
                val size = child.length()
                if (size <= 0L) continue
                out.add(
                    ScannedFile(
                        uri = child.uri,
                        name = name,
                        size = size,
                        pathHint = path,
                        lastModified = child.lastModified()
                    )
                )
                if (out.size % 20 == 0) {
                    onProgress(ScanProgress("목록 수집", out.size, out.size, name))
                }
            }
        }
    }
}
