package com.ss2ux.dupclean

import android.content.ContentResolver
import android.net.Uri
import java.io.InputStream
import java.security.MessageDigest

/**
 * SHA-256 해시.
 * - 버퍼를 크게 잡아 I/O 횟수를 줄인다
 * - 16진 변환은 룩업 테이블로 빠르게
 */
object Hasher {
    /** 스토리지 읽기 단위. 64KB 보다 큰 편이 대용량에서 유리한 경우가 많음 */
    private const val BUF = 256 * 1024

    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256(input: InputStream, limitBytes: Long = -1L): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUF)
        var remaining = if (limitBytes < 0) Long.MAX_VALUE else limitBytes
        while (remaining > 0) {
            val toRead = minOf(BUF.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            md.update(buf, 0, n)
            remaining -= n
        }
        return toHex(md.digest())
    }

    fun sha256(resolver: ContentResolver, uri: Uri, limitBytes: Long = -1L): String? {
        return try {
            resolver.openInputStream(uri)?.use { sha256(it, limitBytes) }
        } catch (_: Exception) {
            null
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        var i = 0
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out[i++] = HEX[v ushr 4]
            out[i++] = HEX[v and 0x0f]
        }
        return String(out)
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "${bytes}B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1fKB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1fMB".format(mb)
        val gb = mb / 1024.0
        return "%.2fGB".format(gb)
    }
}
