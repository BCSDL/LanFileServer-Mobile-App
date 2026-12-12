package com.jetbrains.kmpapp.downloads

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.jetbrains.kmpapp.data.FileItem
import java.util.UUID

/** 只遍历用户授予的文档树。先完成枚举与名称校验，再一次性持久化队列。 */
internal object FolderUploads {
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)

    fun scan(resolver: ContentResolver, tree: Uri, server: String, root: String, destination: String): List<Transfer> {
        val result = mutableListOf<Transfer>()
        val visited = hashSetOf<String>()
        fun document(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        fun segment(name: String?): String = requireNotNull(name).also {
            require(it.isNotBlank() && it == it.trim() && it !in listOf(".", "..") && it.length <= 255 &&
                it.none { c -> c in "/\\:*?\"<>|" || c.isISOControl() } && !it.endsWith('.')) { "目录含不支持的文件名" }
        }
        val top = DocumentsContract.getTreeDocumentId(tree)
        val topName = resolver.query(document(top), columns, null, null, null)?.use {
            check(it.moveToFirst() && it.getString(2) == Document.MIME_TYPE_DIR) { "无法读取源文件夹" }
            segment(it.getString(1))
        } ?: error("无法读取源文件夹")
        var entries = 0
        fun walk(id: String, relative: String, depth: Int) {
            require(depth <= 64 && relative.length <= 4096 && visited.add(id)) { "目录过深或包含循环引用" }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val subdirs = mutableListOf<Pair<String, String>>()
            val names = hashSetOf<String>()
            resolver.query(children, columns, null, null, null)?.use { cursor ->
                require(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "源目录正在加载，请稍后再试" }
                if (cursor.count == 0) {
                    result += Transfer(UUID.randomUUID().toString(), server,
                        listOf(FileItem(root, relative.substringAfterLast('/'), destination)), total = 0,
                        upload = true, sourceTree = tree.toString(), folder = relative, directoryOnly = true)
                }
                while (cursor.moveToNext()) {
                    require(++entries <= 2000) { "每批最多 2000 个项目，请分别选择子目录" }
                    val child = cursor.getString(0)
                    val name = segment(cursor.getString(1))
                    require(names.add(name.lowercase())) { "同一目录存在重名项目" }
                    if (cursor.getString(2) == Document.MIME_TYPE_DIR) subdirs += child to name
                    else {
                        val size = if (cursor.isNull(3)) -1 else cursor.getLong(3)
                        result += Transfer(UUID.randomUUID().toString(), server,
                            listOf(FileItem(root, name, destination, size = size)), total = size, upload = true,
                            sourceTree = tree.toString(), sourceUri = document(child).toString(), folder = relative)
                    }
                }
            } ?: error("无法列出源目录")
            subdirs.forEach { (child, name) -> walk(child, "$relative/$name", depth + 1) }
        }
        walk(top, topName, 1)
        return result
    }
}
