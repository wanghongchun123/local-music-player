package com.example.musicplayer

import android.content.Context
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File

/**
 * 把通过存储访问框架得到的 Uri 转成可直接播放的 Uri。
 *
 * 部分系统（尤其国产 ROM）对 document Uri 直接播放支持不好，
 * 这里尝试把 content Uri 转成 file:// 真实路径；转不了就保留原 Uri。
 */
object UriHelper {

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "aac", "ogg", "wav", "flac", "wma", "opus", "mid", "amr"
    )

    fun isAudioFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in AUDIO_EXTENSIONS
    }

    fun getDisplayName(context: Context, uri: Uri): String {
        var name = uri.lastPathSegment ?: ""
        try {
            val cursor: Cursor? = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = it.getString(idx)
                        if (!n.isNullOrBlank()) name = n
                    }
                }
            }
        } catch (_: Exception) {
            // 忽略，用 fallback 名称
        }
        if (name.isBlank()) name = "未知歌曲"
        return name
    }

    /**
     * 删除某个文件（彻底删除本地源文件）。
     * 优先用 DocumentsContract.deleteDocument（需要 SAF 写权限），
     * 失败则尝试 DocumentFile.delete()。
     * @return true 表示删除成功
     */
    fun deleteFile(context: Context, uri: Uri): Boolean {
        return try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } catch (_: Exception) {
            try {
                androidx.documentfile.provider.DocumentFile.fromSingleUri(context, uri)
                    ?.delete() == true
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * 彻底删除一首歌：物理文件 + 系统媒体库索引一起删。
     *
     * 有本地路径时按三条通道依次尝试，任一成功即返回 true：
     *  1) File.delete() —— 自己创建的文件最快；
     *  2) SAF ExternalStorageProvider —— 由系统以 media_rw 身份删，能删掉
     *     其他 App（如阿里云盘）持有、权限 660 的文件，这是国产 ROM 上的关键兜底；
     *  3) MediaStore 按 DATA 路径删 —— 文件若被媒体库收录也能触发物理删除。
     * 有 SAF content uri 时直接走 DocumentsContract。
     *
     * @return true 表示物理文件确实已不存在
     */
    fun deleteAudioFile(context: Context, song: Song): Boolean {
        val path = song.path
        var physicalOk = false

        if (!path.isNullOrBlank()) {
            // 通道 1：直接删
            physicalOk = try {
                File(path).delete()
            } catch (_: Exception) {
                false
            }
            // 通道 2：SAF 系统提供者删除（关键兜底）
            if (!physicalOk) {
                physicalOk = deleteViaSaf(context, path)
            }
            // 通道 3：媒体库按路径删除
            if (!physicalOk) {
                physicalOk = deleteViaMediaStore(context, path)
            }
            // 以"文件是否真的没了"为最终判据，避免假成功
            physicalOk = physicalOk || !File(path).exists()
            // 同步清理 MediaStore 索引，避免文件管理器显示幽灵文件
            if (physicalOk) {
                removeFromMediaStore(context, path)
            }
        } else {
            // 只有 SAF content uri：走系统删除，会自动同步媒体库
            physicalOk = deleteFile(context, song.uri)
        }

        return physicalOk
    }

    /**
     * 通过系统的 ExternalStorageProvider 删除公共存储上的文件。
     * provider 以 media_rw 身份执行，能绕过 App uid 对其他 App 文件的权限限制。
     */
    private fun deleteViaSaf(context: Context, path: String): Boolean {
        return try {
            val relative = when {
                path.startsWith("/storage/emulated/0/") ->
                    path.removePrefix("/storage/emulated/0/")
                path.startsWith("/sdcard/") ->
                    path.removePrefix("/sdcard/")
                else -> return false // 非内部公共存储，交给其他通道
            }
            if (relative.isBlank()) return false
            val docId = "primary:$relative"
            val uri = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", docId
            )
            DocumentsContract.deleteDocument(context.contentResolver, uri)
            !File(path).exists()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 通过媒体库删除文件（能删掉其他 App 持有的文件）。
     *
     * 关键：必须用 Files 表（content://media/external/file），不能用 Audio 表——
     * 阿里云盘等 App 下载的 m4a 只登记在 Files 表，Audio 表里查不到。
     * 系统 media provider 以 media_rw 身份删除记录时会连带删掉物理文件，
     * 绕开本 App uid 没有 media_rw 组的限制。
     * 步骤：先按 DATA 路径查 _id，再按 _id 删除。
     */
    private fun deleteViaMediaStore(context: Context, path: String): Boolean {
        return try {
            val filesUri = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val cursor = context.contentResolver.query(
                filesUri,
                projection,
                "${MediaStore.MediaColumns.DATA}=?",
                arrayOf(path),
                null
            )
            var deleted = false
            cursor?.use {
                while (it.moveToNext()) {
                    val id = it.getLong(it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                    val itemUri = android.content.ContentUris.withAppendedId(filesUri, id)
                    try {
                        context.contentResolver.delete(itemUri, null, null)
                    } catch (_: Exception) {
                    }
                    if (!File(path).exists()) {
                        deleted = true
                        break
                    }
                }
            }
            deleted
        } catch (_: Exception) {
            false
        }
    }

    /** 按文件路径删除 MediaStore 中残留的记录（Files 表 + Audio 表都清），并触发媒体扫描刷新 */
    private fun removeFromMediaStore(context: Context, path: String) {
        for (uri in listOf(
            MediaStore.Files.getContentUri("external"),
            MediaStore.Audio.Media.getContentUriForPath(path)
                ?: MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        )) {
            try {
                context.contentResolver.delete(
                    uri,
                    "${MediaStore.MediaColumns.DATA}=?",
                    arrayOf(path)
                )
            } catch (_: Exception) {
                // 单个表删除失败不影响整体
            }
        }
        try {
            MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
        } catch (_: Exception) {
        }
    }
}
