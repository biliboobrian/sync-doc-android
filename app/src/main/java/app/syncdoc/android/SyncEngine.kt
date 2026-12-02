package app.syncdoc.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What we knew about a path the last time it was in sync (size/mtime are local values). */
class FileState(val dir: Boolean, val hash: String = "", val size: Long = 0, val mtime: Long = 0)

/** Persistent sync state, stored as compact JSON in the app's private storage. */
class SyncState private constructor(private val file: File) {
    var server = ""
    var root = ""
    var cursor = 0L
    val files = HashMap<String, FileState>()
    val retry = HashMap<String, Entry>()
    /** The user's rights as last sent by the server (null: no restriction). */
    var perms: Perms? = null

    fun save() {
        val f = JSONObject()
        for ((p, s) in files) f.put(p, JSONArray().put(if (s.dir) 1 else 0).put(s.hash).put(s.size).put(s.mtime))
        val r = JSONObject()
        for ((p, e) in retry) r.put(p, JSONObject().put("path", e.path).put("dir", e.dir).put("size", e.size)
            .put("mtime", e.mtime).put("hash", e.hash).put("deleted", e.deleted).put("seq", e.seq))
        val j = JSONObject().put("server", server).put("root", root).put("cursor", cursor).put("files", f).put("retry", r)
        perms?.let { j.put("perms", it.toJson()) }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(j.toString())
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    fun forgetTree(p: String) {
        files.remove(p)
        val prefix = "$p/"
        files.keys.removeAll { it.startsWith(prefix) }
    }

    companion object {
        fun load(file: File, server: String, root: String): SyncState {
            val s = SyncState(file)
            runCatching {
                val j = JSONObject(file.readText())
                if (j.optString("server") == server && j.optString("root") == root) {
                    s.cursor = j.optLong("cursor")
                    val f = j.optJSONObject("files") ?: JSONObject()
                    for (k in f.keys()) {
                        val a = f.getJSONArray(k)
                        s.files[k] = FileState(a.getInt(0) == 1, a.getString(1), a.getLong(2), a.getLong(3))
                    }
                    val r = j.optJSONObject("retry") ?: JSONObject()
                    for (k in r.keys()) s.retry[k] = Entry.from(r.getJSONObject(k))
                    s.perms = Perms.from(j.optJSONObject("perms"))
                }
            }
            s.server = server
            s.root = root
            return s
        }

        fun clear(file: File) { file.delete() }
    }
}

/**
 * Two-way synchronisation between [root] and the server. Same algorithm as the
 * Windows client: pull remote changes (with conflict copies), then push local ones.
 */
class SyncEngine(
    private val api: Api,
    private val root: File,
    private val st: SyncState,
    private val device: String,
    private val progress: (String) -> Unit = {},
    private val shouldStop: () -> Boolean = { false },
) {
    val conflicts = ArrayList<String>()
    val changedLocal = ArrayList<String>() // downloaded files, for the media scanner
    var failures = 0
        private set
    /** Local changes left aside because they are in read-only folders. */
    var readOnly = 0
        private set
    val perms: Perms get() = st.perms ?: Perms.UNRESTRICTED
    private var opsSinceSave = 0

    class StoppedException : IOException("interrompu")

    private val tmpDir get() = File(root, TMP_DIR)

    fun run() {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Dossier inaccessible : $root")
        tmpDir.mkdirs()
        File(tmpDir, ".nomedia").createNewFile()
        try {
            pull()
            push()
        } finally {
            st.save()
            tmpDir.listFiles()?.forEach { if (it.name.startsWith("dl-")) it.delete() }
        }
    }

    private fun local(p: String) = File(root, p)
    private fun rel(f: File) = f.absolutePath.removePrefix(root.absolutePath).trimStart('/')

    private fun tick() {
        if (shouldStop()) throw StoppedException()
        if (++opsSinceSave >= 50) {
            opsSinceSave = 0
            st.save()
        }
    }

    private fun fail(p: String, e: Exception) {
        if (isFatal(e)) throw e
        android.util.Log.w(TAG, "$p: ${e.message}")
        failures++
    }

    private fun localHash(f: File, s: FileState?): String =
        if (s != null && !s.dir && s.size == f.length() && s.mtime == f.lastModified()) s.hash else Api.hashFile(f)

    private fun record(p: String, f: File, hash: String) {
        st.files[p] = FileState(false, hash, f.length(), f.lastModified())
    }

    private fun conflictRename(f: File): File {
        val name = f.name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stamp = SimpleDateFormat("yyyy-MM-dd HH'h'mm", Locale.FRANCE).format(Date())
        var i = 1
        var dst: File
        do {
            val n = if (i > 1) " $i" else ""
            dst = File(f.parentFile, "${name.substring(0, dot)} (conflit $device $stamp$n)${name.substring(dot)}")
            i++
        } while (dst.exists())
        Files.move(f.toPath(), dst.toPath())
        conflicts.add(dst.name)
        return dst
    }

    // ---------- pull ----------

    private fun pull() {
        for (k in st.retry.keys.sorted()) {
            val ch = st.retry[k] ?: continue
            try {
                applyRemote(ch); st.retry.remove(k)
            } catch (e: Exception) {
                fail(k, e)
            }
        }
        while (true) {
            val r = api.changes(st.cursor)
            r.perms?.let { st.perms = it }
            for (ch in r.changes) {
                tick()
                try {
                    applyRemote(ch); st.retry.remove(ch.path)
                } catch (e: Exception) {
                    fail(ch.path, e); st.retry[ch.path] = ch
                }
            }
            if (r.reset) reconcile(r.changes.mapTo(HashSet()) { it.path }, r.restore)
            st.cursor = r.cursor
            if (!r.more) return
            st.save()
        }
    }

    /**
     * Handles what a full snapshot no longer mentions. After a change of rights
     * it is gone for us: removed locally unless edited here. After a server
     * restore it was lost by the server: forgotten, so the push uploads it again.
     */
    private fun reconcile(present: Set<String>, restore: Boolean) {
        for (p in st.files.keys.filter { it !in present }.sortedDescending()) {
            tick()
            if (restore) { st.files.remove(p); continue }
            val ch = Entry(p, false, 0, 0, "", true, 0)
            try {
                applyRemoteDelete(ch, local(p), st.files[p])
            } catch (e: Exception) {
                fail(p, e); st.retry[p] = ch
            }
        }
    }

    private fun applyRemote(ch: Entry) {
        if (!validLocalPath(ch.path) || ignored(ch.path.substringAfterLast('/'))) return
        val f = local(ch.path)
        val s = st.files[ch.path]
        if (ch.deleted) return applyRemoteDelete(ch, f, s)
        val exists = f.exists()

        if (ch.dir) {
            if (exists && !f.isDirectory) conflictRename(f)
            if (!f.isDirectory && !f.mkdirs()) throw IOException("impossible de créer ${ch.path}")
            st.files[ch.path] = FileState(true)
            return
        }
        if (exists) {
            if (f.isDirectory) {
                conflictRename(f)
            } else {
                val h = localHash(f, s)
                if (h == ch.hash) { record(ch.path, f, h); return }
                if (s == null || s.dir || h != s.hash) conflictRename(f) // edited on both sides
            }
        }
        download(ch, f)
    }

    private fun applyRemoteDelete(ch: Entry, f: File, s: FileState?) {
        if (s == null) return // unknown here: a local file with that name is new and will be uploaded
        if (!f.exists()) { st.files.remove(ch.path); return }
        if (s.dir) {
            if (f.isDirectory) {
                f.listFiles()?.forEach { if (it.isFile && ignored(it.name)) it.delete() }
                f.delete() // fails if new local content remains: it is kept and re-uploaded
            }
        } else if (f.isFile && localHash(f, s) == s.hash) {
            if (!f.delete()) throw IOException("suppression impossible")
        }
        st.files.remove(ch.path)
    }

    private fun findLocalCopy(hash: String, except: String): File? {
        for ((p, s) in st.files) {
            if (s.dir || s.hash != hash || p == except) continue
            val f = local(p)
            if (f.isFile && f.length() == s.size && f.lastModified() == s.mtime) return f
        }
        return null
    }

    private fun download(ch: Entry, f: File) {
        progress("↓ " + f.name)
        val tmp = File.createTempFile("dl-", null, tmpDir)
        try {
            var hash: String? = null
            if (ch.size > 32 * 1024) {
                findLocalCopy(ch.hash, ch.path)?.let { src ->
                    src.inputStream().use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o, 64 * 1024) } }
                    hash = Api.hashFile(tmp).takeIf { it == ch.hash }
                }
            }
            if (hash == null) {
                try {
                    hash = FileOutputStream(tmp).use { api.download(ch.path, it) }
                } catch (e: ApiException) {
                    if (e.code == 404) return // deleted meanwhile
                    throw e
                }
            }
            tmp.setLastModified(ch.mtime)
            f.parentFile?.mkdirs()
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            record(ch.path, f, hash!!)
            changedLocal.add(f.absolutePath)
        } finally {
            tmp.delete()
        }
    }

    // ---------- push ----------

    private fun push() {
        val seen = HashSet<String>()
        walk(root, seen)

        val gone = st.files.keys.filter { it !in seen }
        if (gone.isEmpty()) return
        if (seen.isEmpty()) {
            throw IOException("Le dossier local est vide : suppression de tous les fichiers du serveur bloquée par sécurité")
        }
        val kept = HashSet<String>()
        for (p in gone.filter { st.files[it]?.dir == false }) {
            tick()
            val s = st.files[p] ?: continue
            if (!perms.canRemove(p)) { restore(p, s); kept.add(p); continue }
            progress("✕ " + p.substringAfterLast('/'))
            try {
                api.delete(p, s.hash)
                st.files.remove(p)
            } catch (e: ApiException) {
                when {
                    e.code == 403 -> { restore(p, s); kept.add(p) }
                    e.code == 404 -> st.files.remove(p)
                    e.code == 409 && e.current != null && !e.current.dir -> {
                        // changed on the server meanwhile: restore it instead of deleting
                        st.files.remove(p)
                        kept.add(p)
                        try { download(e.current, local(p)) } catch (x: Exception) { fail(p, x) }
                    }
                    else -> fail(p, e)
                }
            } catch (e: Exception) {
                fail(p, e)
            }
        }
        for (p in gone.filter { st.files[it]?.dir == true }.sortedDescending()) {
            if (st.files[p] == null || kept.any { it.startsWith("$p/") }) continue
            tick()
            if (!perms.canRemove(p)) { readOnly++; local(p).mkdirs(); continue } // read-only: put it back
            try {
                api.delete(p, null); st.forgetTree(p)
            } catch (e: ApiException) {
                when (e.code) {
                    404 -> st.forgetTree(p)
                    403 -> { readOnly++; local(p).mkdirs() }
                    else -> fail(p, e)
                }
            } catch (e: Exception) {
                fail(p, e)
            }
        }
    }

    /** Brings back the server version of a file deleted or edited in a read-only folder. */
    private fun restore(p: String, s: FileState) {
        readOnly++
        android.util.Log.i(TAG, "$p: read-only, server version restored")
        st.files.remove(p) // recorded again by the download
        try {
            download(Entry(p, false, s.size, s.mtime, s.hash, false, 0), local(p))
        } catch (e: Exception) {
            fail(p, e)
        }
    }

    private fun markSeenTree(p: String, seen: HashSet<String>) {
        seen.add(p)
        val prefix = "$p/"
        st.files.keys.forEach { if (it.startsWith(prefix)) seen.add(it) }
    }

    private fun walk(dir: File, seen: HashSet<String>) {
        val children = dir.listFiles()
        if (children == null) {
            if (dir != root) { markSeenTree(rel(dir), seen); failures++ }
            return
        }
        children.sortBy { it.name }
        for (f in children) {
            if (ignored(f.name) || Files.isSymbolicLink(f.toPath())) continue
            val p = rel(f)
            seen.add(p)
            tick()
            if (f.isDirectory) {
                val s = st.files[p]
                if (s == null || !s.dir) {
                    if (!perms.canWrite(p)) { readOnly++; markSeenTree(p, seen); continue } // stays local
                    try {
                        api.mkdir(p); st.files[p] = FileState(true)
                    } catch (e: Exception) {
                        if (e is ApiException && e.code == 403) readOnly++ else fail(p, e)
                        markSeenTree(p, seen); continue
                    }
                }
                walk(f, seen)
            } else if (f.isFile) {
                try { pushFile(p, f) } catch (e: Exception) { fail(p, e) }
            }
        }
    }

    private fun pushFile(p: String, f: File) {
        val s = st.files[p]
        val mtime = f.lastModified()
        if (s != null && !s.dir && s.size == f.length() && s.mtime == mtime) return
        if (System.currentTimeMillis() - mtime < 2000) return // probably still being written
        val writable = perms.canWrite(p)
        if (!writable && (s == null || s.dir)) { readOnly++; return } // new file in a read-only folder
        val hash = Api.hashFile(f)
        if (s != null && !s.dir && s.hash == hash) { record(p, f, hash); return }
        if (!writable && s != null) {
            // edited in a read-only folder: keep the edit as a copy, put the server version back
            conflictRename(f)
            restore(p, s)
            return
        }
        val base = if (s != null && !s.dir) s.hash else ""
        progress("↑ " + f.name)
        try {
            api.upload(p, f, mtime, hash, base)
            record(p, f, hash)
        } catch (e: ApiException) {
            if (e.code == 403) { readOnly++; return } // rights changed since the pull
            val cur = e.current
            if (e.code != 409 || cur == null || cur.dir || cur.deleted) throw e
            if (cur.hash == hash) { record(p, f, hash); return }
            conflictRename(f) // keep ours, fetch theirs; the copy is uploaded next run
            st.files.remove(p)
            download(cur, f)
        }
    }

    companion object {
        const val TAG = "SyncDoc"
        const val TMP_DIR = ".syncdoc-tmp"

        fun isFatal(e: Exception) = e is UnauthorizedException || e is StoppedException ||
            e is UnknownHostException || e is SocketTimeoutException || e is SocketException ||
            e is java.net.ConnectException || e is javax.net.ssl.SSLException

        fun ignored(name: String): Boolean {
            val l = name.lowercase(Locale.ROOT)
            return l.startsWith(".syncdoc") || l.startsWith("~$") || l.startsWith(".~lock.") ||
                l.endsWith(".tmp") || l.endsWith(".crdownload") || l.endsWith(".part") || l.endsWith(".partial") ||
                l.startsWith(".pending-") || l.startsWith(".trashed-") || // Android MediaStore temp files
                l == "thumbs.db" || l == "desktop.ini" || l == ".ds_store" || l == ".thumbnails"
        }

        /** Characters refused by Android's shared storage (FAT rules). */
        fun validLocalPath(p: String) = p.split('/').all { seg ->
            seg.isNotEmpty() && seg.none { it < ' ' || it in "\"*:<>?\\|" }
        }
    }
}
