package app.syncdoc.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlin.concurrent.thread

/** "Share to SyncDoc" target: copies the shared files into the synced folder and syncs. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Prefs(this)
        if (!p.configured || !hasStorageAccess(this)) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        val uris = ArrayList<Uri>()
        @Suppress("DEPRECATION")
        when (intent.action) {
            Intent.ACTION_SEND -> (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM))?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.addAll(it) }
        }
        val app = applicationContext
        // the root is read-only for non-admins: shared files then go to the home folder
        val root = if (p.perms.canWrite("") || p.username.isEmpty()) p.root else java.io.File(p.root, p.username)
        thread {
            val n = uris.count { MainActivity.copyInto(app, it, root) != null }
            SyncJob.runNow(app)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, app.resources.getQuantityString(R.plurals.imported, n, n), Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }
}
