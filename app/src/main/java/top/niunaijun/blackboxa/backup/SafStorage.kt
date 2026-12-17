package top.niunaijun.blackboxa.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.core.ErrorCode
import com.maxcloner.backup.io.AbortableOutput
import com.maxcloner.backup.io.BackupStorage
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * A backup folder chosen by the user with the system folder picker (Storage Access Framework), so
 * MaxCloner needs no storage permission and the folder can be on internal storage, an SD card or
 * any app that offers a folder (a cloud drive app's offline folder, a USB drive...).
 *
 * Every call is blocking: use it from a worker thread. SAF providers differ; this class has not been
 * exercised against any real provider yet (see docs/design/M2_TEST_REPORT_TH.md).
 */
class SafStorage(private val context: Context, private val treeUri: Uri) : BackupStorage {
    private val resolver: ContentResolver = context.contentResolver
    private val treeDocId: String = DocumentsContract.getTreeDocumentId(treeUri)
    private val cache = HashMap<String, String>() // relative path -> document id ("" = the root)

    init {
        cache[""] = treeDocId
    }

    private fun docUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

    private class Child(val id: String, val name: String, val mime: String, val size: Long)

    private fun children(parentId: String): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val out = ArrayList<Child>()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        resolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                out.add(Child(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", if (c.isNull(3)) -1 else c.getLong(3)))
            }
        }
        return out
    }

    private fun isDir(c: Child) = c.mime == DocumentsContract.Document.MIME_TYPE_DIR

    private fun split(path: String): List<String> {
        val parts = path.split('/').filter { it.isNotEmpty() }
        for (p in parts) if (p == ".." || p == "." || p.contains('\u0000')) throw BackupException(ErrorCode.UNSAFE_PATH, path)
        return parts
    }

    /** Document id for [path], or null when it does not exist. */
    private fun lookup(path: String): String? {
        val parts = split(path)
        var cur = ""
        var id = treeDocId
        for (p in parts) {
            val next = if (cur.isEmpty()) p else "$cur/$p"
            val cached = cache[next]
            if (cached != null) {
                id = cached
                cur = next
                continue
            }
            val child = children(id).firstOrNull { it.name == p } ?: return null
            cache[next] = child.id
            id = child.id
            cur = next
        }
        return id
    }

    private fun invalidate(path: String) {
        val prefix = path.trim('/')
        cache.keys.filter { it == prefix || it.startsWith("$prefix/") }.forEach { cache.remove(it) }
    }

    private fun ensureDir(path: String): String {
        val parts = split(path)
        var cur = ""
        var id = treeDocId
        for (p in parts) {
            val next = if (cur.isEmpty()) p else "$cur/$p"
            val cached = cache[next]
            if (cached != null) {
                id = cached
            } else {
                val existing = children(id).firstOrNull { it.name == p }
                id = if (existing != null) {
                    if (!isDir(existing)) throw IOException("$next exists and is not a folder")
                    existing.id
                } else {
                    val u = DocumentsContract.createDocument(resolver, docUri(id), DocumentsContract.Document.MIME_TYPE_DIR, p)
                        ?: throw IOException("cannot create folder $next")
                    DocumentsContract.getDocumentId(u)
                }
                cache[next] = id
            }
            cur = next
        }
        return id
    }

    override fun exists(path: String): Boolean = lookup(path) != null

    override fun size(path: String): Long {
        val parts = split(path)
        if (parts.isEmpty()) return -1
        val parentId = lookup(parts.dropLast(1).joinToString("/")) ?: return -1
        val c = children(parentId).firstOrNull { it.name == parts.last() } ?: return -1
        return if (isDir(c)) -1 else c.size
    }

    override fun list(dir: String): List<String> {
        val id = lookup(dir) ?: return emptyList()
        return children(id).map { it.name }.sorted()
    }

    override fun openRead(path: String, offset: Long): InputStream {
        val id = lookup(path) ?: throw BackupException(ErrorCode.SEGMENT_MISSING, path)
        val pfd = resolver.openFileDescriptor(docUri(id), "r") ?: throw BackupException(ErrorCode.SEGMENT_MISSING, path)
        val input = FileInputStream(pfd.fileDescriptor)
        if (offset > 0) input.channel.position(offset)
        return object : InputStream() {
            override fun read(): Int = input.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len)
            override fun available(): Int = input.available()
            override fun close() {
                try {
                    input.close()
                } finally {
                    pfd.close()
                }
            }
        }
    }

    override fun openWrite(path: String): AbortableOutput {
        val parts = split(path)
        if (parts.isEmpty()) throw BackupException(ErrorCode.INVALID_ARGUMENT, "empty path")
        val parentPath = parts.dropLast(1).joinToString("/")
        val name = parts.last()
        val parentId = ensureDir(parentPath)
        // Replace an existing file of the same name rather than letting the provider invent "name (1)".
        children(parentId).filter { it.name == name }.forEach { DocumentsContract.deleteDocument(resolver, docUri(it.id)) }
        invalidate(path)
        val created = DocumentsContract.createDocument(resolver, docUri(parentId), "application/octet-stream", name)
            ?: throw IOException("cannot create $path")
        val createdId = DocumentsContract.getDocumentId(created)
        // Some providers rename on creation; a wrong name would make the file invisible to the reader.
        val actual = children(parentId).firstOrNull { it.id == createdId }?.name
        if (actual != name) {
            val renamed = actual?.let { DocumentsContract.renameDocument(resolver, created, name) }
            if (renamed == null) {
                DocumentsContract.deleteDocument(resolver, created)
                throw IOException("the storage provider changed the file name to '$actual' (wanted '$name')")
            }
        }
        val pfd = resolver.openFileDescriptor(docUri(createdId), "w") ?: throw IOException("cannot open $path for writing")
        val out = FileOutputStream(pfd.fileDescriptor)
        cache[path.trim('/')] = createdId
        return object : AbortableOutput() {
            private var closed = false
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun close() {
                if (closed) return
                closed = true
                try {
                    out.flush()
                    try {
                        out.fd.sync()
                    } catch (_: IOException) {
                        // some providers hand out descriptors that cannot be synced
                    }
                } finally {
                    try {
                        out.close()
                    } finally {
                        pfd.close()
                    }
                }
            }

            override fun abort() {
                if (closed) return
                closed = true
                try {
                    out.close()
                    pfd.close()
                } catch (_: IOException) {
                }
                try {
                    DocumentsContract.deleteDocument(resolver, docUri(createdId))
                } catch (_: Exception) {
                }
                invalidate(path)
            }
        }
    }

    override fun delete(path: String): Boolean {
        val id = lookup(path) ?: return true
        val ok = try {
            DocumentsContract.deleteDocument(resolver, docUri(id))
        } catch (e: Exception) {
            false
        }
        invalidate(path)
        return ok
    }

    override fun deleteTree(dir: String): Boolean {
        if (split(dir).isEmpty()) throw BackupException(ErrorCode.INVALID_ARGUMENT, "refusing to delete the backup folder itself")
        val id = lookup(dir) ?: return true
        val ok = try {
            DocumentsContract.deleteDocument(resolver, docUri(id)) // providers delete folders recursively
        } catch (e: Exception) {
            false
        }
        invalidate(dir)
        return ok
    }

    /** Free bytes on the volume of the chosen folder, or -1 when the provider does not say. */
    override fun freeBytes(): Long {
        try {
            if (treeDocId.startsWith("primary:") || treeDocId == "primary") {
                @Suppress("DEPRECATION")
                val s = StatFs(Environment.getExternalStorageDirectory().path)
                return s.availableBytes
            }
            val authority = treeUri.authority ?: return -1
            val rootId = treeDocId.substringBefore(':')
            val roots = Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(authority).appendPath("root").build()
            resolver.query(
                roots,
                arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID, DocumentsContract.Root.COLUMN_AVAILABLE_BYTES),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.getString(0) == rootId || c.getString(1) == rootId || treeDocId.startsWith(c.getString(1) ?: "\u0000")) {
                        if (!c.isNull(2)) return c.getLong(2)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return -1
    }
}
