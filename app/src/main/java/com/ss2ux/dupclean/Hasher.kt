package com.ss2ux.dupclean

import android.content.ContentResolver
import android.net.Uri
import java.io.InputStream
import java.security.MessageDigest

/**
 * SHA-256 해시.
 * - 전체 파일 해시가 기본
 * - 크기가 큰 파일을 위해 앞부분만 먼저 보는 partial 도 제공 (후보 축소용)
 */
object Hasher {
    private const val BUF = 64 * 1024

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
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(resolver: ContentResolver, uri: Uri, limitBytes: Long = -1L): String? {
        return try {
            resolver.openInputStream(uri)?.use { sha256(it, limitBytes) }
        } catch (_: Exception) {
            null
        }
    }

    /** 사람이 읽기 쉬운 용량 표기 */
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
