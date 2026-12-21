package com.ss2ux.dupclean

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** 휴지통에 들어 있는 항목 */
data class TrashItem(
    val id: String,
    val originalName: String,
    val originalPathHint: String,
    val size: Long,
    val hash: String,
    val deletedAt: Long,
    val localFileName: String,   // filesDir/trash 안 파일명
    val originalUri: String      // 복원 시도용 (실패할 수 있음)
)

/**
 * 앱 내부 저장소에 복사해 두고 원본을 지운다.
 * 복원: 가능하면 원본 부모 폴더에 다시 쓰지만, 권한이 없으면 실패할 수 있다.
 */
class TrashStore(private val context: Context) {
    private val dir: File = File(context.filesDir, "trash").also { it.mkdirs() }
    private val indexFile = File(dir, "index.json")

    @Synchronized
    fun list(): List<TrashItem> {
        if (!indexFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                TrashItem(
                    id = o.getString("id"),
                    originalName = o.getString("originalName"),
                    originalPathHint = o.optString("originalPathHint", ""),
                    size = o.optLong("size", 0L),
                    hash = o.optString("hash", ""),
                    deletedAt = o.optLong("deletedAt", 0L),
                    localFileName = o.getString("localFileName"),
                    originalUri = o.optString("originalUri", "")
                )
            }.sortedByDescending { it.deletedAt }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun save(items: List<TrashItem>) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("originalName", it.originalName)
                    .put("originalPathHint", it.originalPathHint)
                    .put("size", it.size)
                    .put("hash", it.hash)
                    .put("deletedAt", it.deletedAt)
                    .put("localFileName", it.localFileName)
                    .put("originalUri", it.originalUri)
            )
        }
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    /**
     * 원본을 읽어 휴지통에 복사한 뒤 원본 DocumentFile 을 삭제한다.
     * @return 성공한 TrashItem, 실패 시 null
     */
    fun moveToTrash(file: ScannedFile, hash: String): TrashItem? {
        val resolver = context.contentResolver
        val id = UUID.randomUUID().toString()
        val localName = id // 확장자 유지
        val ext = file.name.substringAfterLast('.', "")
        val stored = if (ext.isNotEmpty() && ext.length <= 8) "$id.$ext" else id
        val dest = File(dir, stored)
        try {
            resolver.openInputStream(file.uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            if (dest.length() != file.size && file.size > 0) {
                // 복사 불완전 — 그래도 원본 삭제는 하지 않음
                if (dest.length() == 0L) {
                    dest.delete()
                    return null
                }
            }
            val doc = DocumentFile.fromSingleUri(context, file.uri)
            val deleted = doc?.delete() == true
            if (!deleted) {
                // 삭제 실패 시 휴지통 복사본도 버림 (원본 보존)
                dest.delete()
                return null
            }
            val item = TrashItem(
                id = id,
                originalName = file.name,
                originalPathHint = file.pathHint,
                size = dest.length(),
                hash = hash,
                deletedAt = System.currentTimeMillis(),
                localFileName = stored,
                originalUri = file.uri.toString()
            )
            val items = list().toMutableList()
            items.add(0, item)
            save(items)
            return item
        } catch (_: Exception) {
            dest.delete()
            return null
        }
    }

    /** 휴지통에서 영구 삭제 */
    @Synchronized
    fun purge(id: String): Boolean {
        val items = list().toMutableList()
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val item = items.removeAt(idx)
        File(dir, item.localFileName).delete()
        save(items)
        return true
    }

    @Synchronized
    fun purgeAll(): Int {
        val items = list()
        for (it in items) File(dir, it.localFileName).delete()
        save(emptyList())
        return items.size
    }

    /**
     * 복원: 원본 URI의 부모 트리에 같은 이름으로 다시 쓴다.
     * 부모를 못 찾거나 권한이 없으면 false.
     */
    fun restore(item: TrashItem): Boolean {
        val local = File(dir, item.localFileName)
        if (!local.exists()) return false
        val original = try {
            Uri.parse(item.originalUri)
        } catch (_: Exception) {
            return false
        }
        // 부모 document id 추정
        val docId = try {
            DocumentsContract.getDocumentId(original)
        } catch (_: Exception) {
            null
        }
        val tree = findTreeFor(original)
        if (tree != null && docId != null) {
            val parentId = docId.substringBeforeLast(':', docId).let {
                // document id 형태: "primary:Download/a/b.jpg" → parent "primary:Download/a"
                if (docId.contains('/')) docId.substringBeforeLast('/')
                else docId.substringBeforeLast(':', missingDelimiterValue = docId)
            }
            try {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
                val parent = DocumentFile.fromSingleUri(context, parentUri)
                    ?: DocumentFile.fromTreeUri(context, tree)
                if (parent != null && parent.canWrite()) {
                    // 이름 충돌 시 접미사
                    var name = item.originalName
                    var n = 1
                    while (parent.findFile(name) != null) {
                        val base = item.originalName.substringBeforeLast('.', item.originalName)
                        val e = item.originalName.substringAfterLast('.', "")
                        name = if (e.isNotEmpty() && e != item.originalName) "$base (복원$n).$e" else "$base (복원$n)"
                        n++
                    }
                    val created = parent.createFile(guessMime(name), name) ?: return false
                    context.contentResolver.openOutputStream(created.uri)?.use { out ->
                        local.inputStream().use { it.copyTo(out) }
                    } ?: return false
                    local.delete()
                    val items = list().toMutableList()
                    items.removeAll { it.id == item.id }
                    save(items)
                    return true
                }
            } catch (_: Exception) {
                // fall through
            }
        }
        return false
    }

    private fun findTreeFor(docUri: Uri): Uri? {
        // 유지 중인 tree URI 중 이 문서를 포함하는 것
        val trees = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .map { it.uri }
        val docStr = docUri.toString()
        for (t in trees) {
            if (docStr.contains(t.lastPathSegment ?: continue) ||
                docStr.startsWith(t.toString())
            ) return t
            // tree uri 와 document uri 비교
            try {
                val treeDocId = DocumentsContract.getTreeDocumentId(t)
                val docId = DocumentsContract.getDocumentId(docUri)
                if (docId.startsWith(treeDocId)) return t
            } catch (_: Exception) {
            }
        }
        return trees.firstOrNull()
    }

    private fun guessMime(name: String): String {
        val e = name.substringAfterLast('.', "").lowercase()
        return when (e) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    fun totalBytes(): Long = list().sumOf { it.size }
}
