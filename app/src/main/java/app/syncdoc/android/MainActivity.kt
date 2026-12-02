package app.syncdoc.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var statusText: TextView
    private lateinit var pathText: TextView
    private lateinit var banner: View
    private lateinit var list: ListView
    private val adapter = FilesAdapter()
    private var cwd: File? = null
    private var perms = Perms.UNRESTRICTED

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "status" || key == "syncing") showStatus()
        if (key == "lastSync" || key == "perms") reload()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (!prefs.configured) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        statusText = findViewById(R.id.status)
        pathText = findViewById(R.id.path)
        banner = findViewById(R.id.permission_banner)
        list = findViewById(R.id.list)
        list.emptyView = findViewById(R.id.empty)
        list.adapter = adapter

        findViewById<Button>(R.id.sync).setOnClickListener {
            SyncJob.runNow(this)
            prefs.setStatus(getString(R.string.status_queued), syncing = true)
        }
        findViewById<Button>(R.id.grant).setOnClickListener { requestStorage() }
        list.setOnItemClickListener { _, _, pos, _ -> open(adapter.getItem(pos)) }
        list.setOnItemLongClickListener { _, _, pos, _ -> actions(adapter.getItem(pos)); true }

        cwd = savedInstanceState?.getString("cwd")?.let { File(it) }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != 0) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        SyncJob.schedule(this)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        cwd?.let { out.putString("cwd", it.absolutePath) }
    }

    override fun onResume() {
        super.onResume()
        if (!prefs.configured) return
        prefs.sp.registerOnSharedPreferenceChangeListener(listener)
        val granted = hasStorageAccess(this)
        banner.visibility = if (granted) View.GONE else View.VISIBLE
        if (granted) {
            prefs.root.mkdirs()
            SyncJob.runNow(this)
        }
        showStatus()
        reload()
    }

    override fun onPause() {
        super.onPause()
        if (::prefs.isInitialized) prefs.sp.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun showStatus() {
        val last = prefs.lastSync
        var s = prefs.status.ifEmpty { getString(R.string.status_waiting) }
        if (!prefs.syncing && !prefs.statusError && last > 0) {
            s += " · " + DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        }
        statusText.text = (if (prefs.syncing) "⟳  " else if (prefs.statusError) "⚠  " else "✓  ") + s
        statusText.setTextColor(getColor(if (prefs.statusError) R.color.error else R.color.text_secondary))
    }

    // ---------- browsing ----------

    private fun dir(): File = cwd ?: prefs.root

    private fun relPath(f: File) = f.absolutePath.removePrefix(prefs.root.absolutePath).trimStart('/')

    private fun reload() {
        perms = prefs.perms
        val d = dir()
        val files = d.listFiles()?.filter { !SyncEngine.ignored(it.name) && !it.name.startsWith(".") }
            ?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) })).orEmpty()
        adapter.set(files)
        val rel = relPath(d)
        pathText.text = (if (rel.isEmpty()) getString(R.string.home) else "‹  " + rel.replace("/", "  ›  ")) +
            (if (perms.canWrite(rel)) "" else "   🔒 " + getString(R.string.read_only))
        pathText.setOnClickListener { if (cwd != null) goUp() }
        actionBar?.setDisplayHomeAsUpEnabled(cwd != null)
    }

    private fun goUp() {
        val parent = dir().parentFile
        cwd = if (parent == null || parent.absolutePath == prefs.root.absolutePath) null else parent
        reload()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (cwd != null) goUp() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun open(f: File) {
        if (f.isDirectory) { cwd = f; reload(); return }
        if (Media.isMedia(f)) { MediaViewerActivity.open(this, adapter.items, f); return }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (e: Exception) {
            toast(getString(R.string.no_app))
        }
    }

    private fun mimeOf(f: File) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"

    private fun actions(f: File) {
        val labels = mutableListOf<String>()
        val acts = mutableListOf<() -> Unit>()
        fun add(l: Int, a: () -> Unit) { labels.add(getString(l)); acts.add(a) }
        if (f.isFile) {
            add(R.string.act_share) { shareFile(f) }
            add(R.string.act_link) { publicLink(f) }
        }
        // the server refuses changes in read-only folders: do not offer them
        if (perms.canRemove(relPath(f))) {
            add(R.string.act_rename) { rename(f) }
            add(R.string.act_delete) { delete(f) }
        }
        if (labels.isEmpty()) { toast(getString(R.string.read_only_folder)); return }
        AlertDialog.Builder(this).setTitle(f.name).setItems(labels.toTypedArray()) { _, w -> acts[w]() }.show()
    }

    private fun shareFile(f: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val i = Intent(Intent.ACTION_SEND).setType(mimeOf(f)).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, f.name))
    }

    private fun publicLink(f: File) {
        val rel = relPath(f)
        thread {
            val r = runCatching { Api(prefs.server, prefs.token).share(rel) }
            runOnUiThread {
                r.onSuccess { url ->
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SyncDoc", url))
                    toast(getString(R.string.link_copied))
                }.onFailure { toast(getString(R.string.link_failed, it.message)) }
            }
        }
    }

    private fun rename(f: File) {
        val input = EditText(this).apply { setText(f.name); setSingleLine(); selectAll() }
        AlertDialog.Builder(this).setTitle(R.string.act_rename).setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty() && n != f.name && !n.contains('/')) {
                    if (f.renameTo(File(f.parentFile, n))) { reload(); SyncJob.runNow(this) } else toast(getString(R.string.failed))
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun delete(f: File) {
        AlertDialog.Builder(this).setTitle(R.string.act_delete).setMessage(getString(R.string.delete_confirm, f.name))
            .setPositiveButton(R.string.act_delete) { _, _ ->
                if (f.deleteRecursively()) { reload(); SyncJob.runNow(this) } else toast(getString(R.string.failed))
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    // ---------- menu ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, R.string.menu_import).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, 2, 1, R.string.menu_web)
        menu.add(0, 3, 2, R.string.menu_wifi).setCheckable(true).isChecked = prefs.wifiOnly
        menu.add(0, 4, 3, R.string.menu_logout)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> goUp()
            1 -> if (importTarget() == null) toast(getString(R.string.read_only_folder)) else startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1
            )
            2 -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(prefs.server)))
            3 -> {
                prefs.wifiOnly = !prefs.wifiOnly
                item.isChecked = prefs.wifiOnly
                SyncJob.schedule(this)
            }
            4 -> AlertDialog.Builder(this).setTitle(R.string.menu_logout).setMessage(R.string.logout_confirm)
                .setPositiveButton(R.string.menu_logout) { _, _ -> logout() }
                .setNegativeButton(android.R.string.cancel, null).show()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun logout() {
        val api = Api(prefs.server, prefs.token)
        thread { runCatching { api.logout() } }
        SyncJob.cancelAll(this)
        prefs.logout()
        SyncState.clear(File(filesDir, "state.json"))
        startActivity(Intent(this, LoginActivity::class.java))
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != 1 || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
        data.data?.let { if (uris.isEmpty()) uris.add(it) }
        val target = importTarget() ?: return
        thread {
            val n = uris.count { copyInto(applicationContext, it, target) != null }
            runOnUiThread { toast(resources.getQuantityString(R.plurals.imported, n, n)); reload(); SyncJob.runNow(this) }
        }
    }

    /** Where imported files go: the current folder, or the home folder if the root is read-only. */
    private fun importTarget(): File? {
        val d = dir()
        if (perms.canWrite(relPath(d))) return d
        if (cwd == null && prefs.username.isNotEmpty()) return File(prefs.root, prefs.username)
        return null
    }

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 1) onResume()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------- list ----------

    private val thumbPx by lazy { (44 * resources.displayMetrics.density).toInt() * 2 }

    inner class FilesAdapter : BaseAdapter() {
        var items: List<File> = emptyList()
            private set
        fun set(l: List<File>) { items = l; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false)
            val f = items[position]
            val icon = v.findViewById<TextView>(R.id.icon)
            val thumb = v.findViewById<ImageView>(R.id.thumb)
            icon.text = iconFor(f)
            icon.visibility = View.VISIBLE
            v.findViewById<View>(R.id.play).visibility = if (Media.isVideo(f)) View.VISIBLE else View.GONE
            if (Media.isMedia(f)) {
                thumb.visibility = View.VISIBLE
                Media.loadThumb(f, thumbPx, thumb) { thumb.visibility = View.GONE }
            } else {
                thumb.visibility = View.GONE
                thumb.tag = null
                thumb.setImageDrawable(null)
            }
            v.findViewById<TextView>(R.id.name).text = f.name
            val date = DateUtils.formatDateTime(parent.context, f.lastModified(),
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
            val lock = if (perms.canWrite(relPath(f))) "" else "🔒 "
            v.findViewById<TextView>(R.id.details).text = lock + if (f.isDirectory) date else humanSize(f.length()) + " · " + date
            return v
        }
    }

    companion object {
        fun iconFor(f: File): String {
            if (f.isDirectory) return "📁"
            return when (f.extension.lowercase(Locale.ROOT)) {
                "jpg", "jpeg", "png", "gif", "webp", "heic", "svg" -> "🖼"
                "mp4", "mov", "mkv", "avi", "webm", "3gp" -> "🎞"
                "mp3", "wav", "flac", "ogg", "m4a", "opus" -> "🎵"
                "pdf" -> "📕"
                "zip", "7z", "rar", "gz", "tar" -> "🗜"
                "doc", "docx", "odt", "txt", "md", "rtf" -> "📝"
                "xls", "xlsx", "ods", "csv" -> "📊"
                "ppt", "pptx", "odp" -> "📽"
                else -> "📄"
            }
        }

        /** Copies a content:// document into [dir], keeping its name (made unique). */
        fun copyInto(ctx: Context, uri: Uri, dir: File): File? = runCatching {
            var name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "fichier"
            name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            dir.mkdirs()
            var dst = File(dir, name)
            var i = 2
            while (dst.exists()) {
                val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                dst = File(dir, name.substring(0, dot) + " ($i)" + name.substring(dot))
                i++
            }
            ctx.contentResolver.openInputStream(uri)!!.use { input -> dst.outputStream().use { input.copyTo(it) } }
            dst
        }.getOrNull()
    }
}
