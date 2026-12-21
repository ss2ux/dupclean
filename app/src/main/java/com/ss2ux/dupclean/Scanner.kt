package com.ss2ux.dupclean

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** 스캔으로 찾은 파일 하나 */
data class ScannedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val pathHint: String,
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

private data class Hashed(val file: ScannedFile, val hash: String)

/**
 * 빠른 중복 검사:
 *  1) 목록 수집 (하위 폴더 전부)
 *  2) 크기 필터
 *  3) 4KB 헤드 해시 (병렬) — 대부분 여기서 탈락
 *  4) 256KB 중간 해시 (병렬) — 대용량 후보 추가 축약
 *  5) 전체 SHA-256 (병렬) — 남은 것만
 *
 * 파일 크기가 limit 이하면 그 단계 해시 = 전체 해시 → 다음 단계 생략·재해시 없음.
 */
object Scanner {

    private const val HEAD = 4L * 1024
    private const val MID = 256L * 1024
    private const val PARALLEL = 6

    suspend fun scan(
        context: Context,
        rootUris: List<Uri>,
        onProgress: (ScanProgress) -> Unit
    ): ScanResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val all = ArrayList<ScannedFile>(512)

        for (root in rootUris) {
            val doc = DocumentFile.fromTreeUri(context, root) ?: continue
            walk(doc, doc.name ?: "폴더", all, onProgress)
        }
        onProgress(ScanProgress("크기 분류", all.size, all.size, ""))

        val bySize = all.groupBy { it.size }.filter { it.key > 0L && it.value.size >= 2 }
        val sizeCandidates = bySize.values.flatten()
        if (sizeCandidates.isEmpty()) {
            return@withContext ScanResult(emptyList(), all.size, all.size, 0L)
        }

        // --- 3) 4KB ---
        val headHashed = parallelHash(resolver, sizeCandidates, HEAD, "빠른 해시", onProgress)
        val headGroups = groupByKey(headHashed) { h -> "${h.file.size}|${h.hash}" }
            .filter { it.size >= 2 }

        // 크기가 HEAD 이하면 head 해시 = 전체 해시
        val finalized = HashMap<String, MutableList<ScannedFile>>()
        val needMid = ArrayList<ScannedFile>()

        for (g in headGroups) {
            val sample = g.first()
            if (sample.file.size <= HEAD) {
                // hash 자체가 최종
                val list = finalized.getOrPut(sample.hash) { ArrayList() }
                for (h in g) list.add(h.file)
            } else {
                for (h in g) needMid.add(h.file)
            }
        }

        // --- 4) 256KB ---
        if (needMid.isNotEmpty()) {
            val midHashed = parallelHash(resolver, needMid, MID, "중간 해시", onProgress)
            val midGroups = groupByKey(midHashed) { h -> "${h.file.size}|${h.hash}" }
                .filter { it.size >= 2 }

            val needFull = ArrayList<ScannedFile>()
            for (g in midGroups) {
                val sample = g.first()
                if (sample.file.size <= MID) {
                    val list = finalized.getOrPut(sample.hash) { ArrayList() }
                    for (h in g) list.add(h.file)
                } else {
                    for (h in g) needFull.add(h.file)
                }
            }

            // --- 5) 전체 ---
            if (needFull.isNotEmpty()) {
                val fullHashed = parallelHash(resolver, needFull, -1L, "전체 해시", onProgress)
                for (h in fullHashed) {
                    finalized.getOrPut(h.hash) { ArrayList() }.add(h.file)
                }
            }
        }

        val groups = finalized
            .filter { it.value.size >= 2 }
            .map { (hash, files) ->
                // 같은 해시인데 크기가 섞이면 안 되지만, 방어적으로 크기별 재분리
                files.groupBy { it.size }
                    .filter { it.value.size >= 2 }
                    .map { (sz, fs) -> DupGroup(hash, sz, fs.sortedBy { it.pathHint }) }
            }
            .flatten()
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

    private fun <T> groupByKey(items: List<T>, key: (T) -> String): Collection<List<T>> {
        val map = LinkedHashMap<String, MutableList<T>>()
        for (it in items) {
            map.getOrPut(key(it)) { ArrayList() }.add(it)
        }
        return map.values
    }

    private suspend fun parallelHash(
        resolver: ContentResolver,
        files: List<ScannedFile>,
        limitBytes: Long,
        phase: String,
        onProgress: (ScanProgress) -> Unit
    ): List<Hashed> = coroutineScope {
        if (files.isEmpty()) return@coroutineScope emptyList()
        val sem = Semaphore(PARALLEL)
        val out = ArrayList<Hashed>(files.size)
        val mutex = Mutex()
        var done = 0
        val total = files.size
        val progressMutex = Mutex()

        files.map { f ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    coroutineContext.ensureActive()
                    val h = Hasher.sha256(resolver, f.uri, limitBytes) ?: return@withPermit
                    mutex.withLock { out.add(Hashed(f, h)) }
                    val n = progressMutex.withLock { ++done }
                    if (n == total || n % 4 == 0) {
                        onProgress(ScanProgress(phase, n, total, f.name))
                    }
                }
            }
        }.awaitAll()
        out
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
            if (name.startsWith(".")) continue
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
                if (out.size % 32 == 0) {
                    onProgress(ScanProgress("목록 수집", out.size, out.size, name))
                }
            }
        }
    }
}
