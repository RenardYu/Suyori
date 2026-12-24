package dev.mobileagent

import android.content.Context
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class UndoRecordItem(
    val id: Long,
    val scope: String,
    val op: String,
    val path: String,
    val targetPath: String?,
    val backupKey: String?,
    val status: String
)

// 本地软撤销快照仓库：在文件写入/移动/删除前留存恢复清单，支持一键回滚单步或整批变更。
internal object UndoManager {
    private fun baseDir(context: Context): File = File(context.noBackupFilesDir, "suyori_undo").apply { mkdirs() }

    private fun prune(context: Context) {
        val dirs = baseDir(context).listFiles()?.sortedByDescending { it.lastModified() } ?: return
        dirs.drop(40).forEach { it.deleteRecursively() }
    }

    fun newSessionDir(context: Context): Pair<String, File> {
        prune(context)
        val key = UUID.randomUUID().toString().replace("-", "").take(16)
        val dir = File(baseDir(context), key).apply { mkdirs() }
        return key to dir
    }

    fun saveManifest(dir: File, scope: String, entries: JSONArray) {
        val manifest = JSONObject().put("scope", scope).put("entries", entries)
        File(dir, "manifest.json").writeText(manifest.toString())
    }

    fun saveFileBackup(dir: File, index: Int, source: File): String? {
        if (!source.isFile || source.length() > 8L * 1024L * 1024L) return null
        val name = "bak_$index"
        source.copyTo(File(dir, name), overwrite = true)
        return name
    }

    fun saveTextBackup(dir: File, index: Int, text: String): String {
        val name = "bak_$index"
        File(dir, name).writeText(text)
        return name
    }

    // 逆序恢复清单中的全部变更。仅限默认工作区或共享存储上的普通文件。
    fun restore(context: Context, backupKey: String, workspaceFolder: LocalFolder): Pair<Boolean, String> {
        val dir = File(baseDir(context), backupKey)
        val manifestFile = File(dir, "manifest.json")
        if (!manifestFile.isFile) return false to "撤销快照已过期或不存在。"
        val manifest = runCatching { JSONObject(manifestFile.readText()) }.getOrNull()
            ?: return false to "撤销清单损坏。"
        val scope = manifest.optString("scope")
        val rootDir = when (scope) {
            "device" -> if (StorageAccess.allFiles(context)) StorageAccess.root() else return false to "缺少所有文件访问权限，无法撤销手机存储改动。"
            "workspace" -> if (workspaceFolder.isDefault) File(checkNotNull(workspaceFolder.uri.path))
                else return false to "外部授权目录暂不支持自动回滚，请手动核对。"
            else -> return false to "未知范围。"
        }.canonicalFile

        val entries = manifest.optJSONArray("entries") ?: return false to "撤销条目为空。"
        var restored = 0
        var failed = 0
        for (i in entries.length() - 1 downTo 0) {
            val item = entries.getJSONObject(i)
            val op = item.optString("op")
            val path = item.optString("path")
            val to = item.optString("to")
            val bak = item.optString("backup")
            if (!validPath(path, false)) { failed++; continue }
            val target = File(rootDir, path)
            val ok = runCatching {
                when (op) {
                    "create_text_file" -> target.exists() && target.isFile && target.delete()
                    "make_folder" -> target.exists() && target.isDirectory && (target.list()?.isEmpty() == true) && target.delete()
                    "move_file" -> {
                        if (!validPath(to, false)) false
                        else {
                            val moved = File(rootDir, to)
                            moved.exists() && !target.exists() && moved.renameTo(target)
                        }
                    }
                    "edit_text_file", "overwrite_text_file", "delete_file" -> {
                        if (bak.isEmpty()) false
                        else {
                            val backupFile = File(dir, bak)
                            if (!backupFile.isFile) false
                            else {
                                target.parentFile?.mkdirs()
                                backupFile.copyTo(target, overwrite = true)
                                true
                            }
                        }
                    }
                    else -> false
                }
            }.getOrDefault(false)
            if (ok) restored++ else failed++
        }
        return (failed == 0 && restored > 0) to if (failed == 0) "已撤销 $restored 项文件变更。" else "已撤销 $restored 项，$failed 项未能自动还原。"
    }
}
