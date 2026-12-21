package com.ss2ux.dupclean

import android.content.Context
import android.net.Uri

class Prefs(context: Context) {
    private val p = context.getSharedPreferences("dupclean_prefs", Context.MODE_PRIVATE)

    /** 저장된 폴더 tree URI 목록 (문자열) */
    var folderUris: List<String>
        get() = p.getString(KEY_FOLDERS, "")!!.split('\n').filter { it.isNotBlank() }
        set(v) = p.edit().putString(KEY_FOLDERS, v.joinToString("\n")).apply()

    fun addFolder(uri: Uri) {
        val s = uri.toString()
        val cur = folderUris.toMutableList()
        if (s !in cur) {
            cur.add(s)
            folderUris = cur
        }
    }

    fun removeFolder(uriStr: String) {
        folderUris = folderUris.filter { it != uriStr }
    }

    companion object {
        private const val KEY_FOLDERS = "folder_uris"
    }
}
