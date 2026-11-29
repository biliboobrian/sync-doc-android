package app.syncdoc.android

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.concurrent.thread

class LoginActivity : Activity() {
    private lateinit var server: EditText
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var btn: Button
    private lateinit var progress: ProgressBar
    private lateinit var error: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)
        server = findViewById(R.id.server)
        user = findViewById(R.id.user)
        pass = findViewById(R.id.password)
        btn = findViewById(R.id.login)
        progress = findViewById(R.id.progress)
        error = findViewById(R.id.error)

        val p = Prefs(this)
        server.setText(p.server)
        user.setText(p.username)
        if (p.server.isNotEmpty()) pass.requestFocus()

        btn.setOnClickListener { login() }
        pass.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { login(); true } else false }
    }

    private fun normalize(s: String): String {
        var u = s.trim().trimEnd('/')
        if (u.isNotEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        return u
    }

    private fun login() {
        val srv = normalize(server.text.toString())
        val u = user.text.toString().trim()
        val pw = pass.text.toString()
        if (srv.isEmpty() || u.isEmpty() || pw.isEmpty()) {
            error.setText(R.string.login_missing)
            return
        }
        error.text = ""
        busy(true)
        thread {
            val result = runCatching { Api(srv, null).login(u, pw, "Android · " + (Build.MODEL ?: "")) }
            runOnUiThread {
                busy(false)
                result.onSuccess { tok ->
                    val p = Prefs(this)
                    p.server = srv
                    p.username = u
                    p.token = tok
                    SyncJob.schedule(this)
                    startActivity(Intent(this, MainActivity::class.java))
                    finish()
                }.onFailure { e ->
                    error.text = when (e) {
                        is ApiException -> e.message
                        is java.net.UnknownHostException, is java.net.ConnectException -> getString(R.string.login_unreachable)
                        is javax.net.ssl.SSLException -> getString(R.string.login_ssl)
                        else -> e.message ?: e.toString()
                    }
                }
            }
        }
    }

    private fun busy(b: Boolean) {
        btn.isEnabled = !b
        progress.visibility = if (b) View.VISIBLE else View.GONE
    }
}
