package app.syncdoc.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Full-screen photo and video viewer for the synced files (they are local:
 * nothing is downloaded). Swipe left/right to go through the folder's photos
 * and videos, pinch or double-tap to zoom, tap to show/hide the controls.
 */
class MediaViewerActivity : Activity() {
    private lateinit var files: List<File>
    private var index = 0
    private lateinit var stage: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var title: TextView
    private lateinit var counter: TextView
    private var image: ZoomImageView? = null
    private var video: VideoView? = null
    private var chrome = true
    private var multiTouch = false
    private var generation = 0 // ignores late image decodes after a swipe

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        files = intent.getStringArrayExtra(EXTRA_FILES).orEmpty().map { File(it) }.filter { it.isFile }
        if (files.isEmpty()) { finish(); return }
        index = (savedInstanceState?.getInt("index") ?: intent.getIntExtra(EXTRA_INDEX, 0)).coerceIn(0, files.size - 1)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        stage = FrameLayout(this)
        root.addView(stage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(28), dp(8), dp(12))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0))
        }
        bar.addView(button("✕", getString(R.string.viewer_close)) { finish() })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
        title = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        counter = TextView(this).apply { setTextColor(0xFFBBBBBB.toInt()); textSize = 12f }
        titles.addView(title)
        titles.addView(counter)
        bar.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(button("⤴", getString(R.string.act_share)) { share() })
        bar.addView(button("⋮", getString(R.string.viewer_open_with)) { openWith() })
        root.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        setContentView(root)
        show()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("index", index)
    }

    override fun onPause() {
        super.onPause()
        video?.pause()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(text: String, desc: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        contentDescription = desc
        setTextColor(Color.WHITE)
        textSize = 22f
        gravity = Gravity.CENTER
        minWidth = dp(48)
        minHeight = dp(48)
        setOnClickListener { onClick() }
    }

    // ---------- showing one item ----------

    private fun show() {
        val f = files[index]
        generation++
        stage.removeAllViews()
        video?.stopPlayback()
        image = null
        video = null
        title.text = f.name
        counter.text = if (files.size > 1) "${index + 1} / ${files.size}" else ""
        if (Media.isVideo(f)) showVideo(f) else showImage(f)
    }

    private fun showImage(f: File) {
        val v = ZoomImageView(this).apply { onTap = { toggleChrome() } }
        image = v
        stage.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val gen = generation
        val max = (maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 2).coerceAtMost(4096)
        thread(name = "viewer-decode") {
            val d = runCatching { Media.decodeFull(f, max) }.getOrNull()
            runOnUiThread {
                if (gen != generation || isFinishing) return@runOnUiThread
                if (d == null) { message(getString(R.string.viewer_cannot_show)); return@runOnUiThread }
                v.setImageDrawable(d)
                (d as? Animatable)?.start() // animated GIF / WebP
            }
        }
    }

    private fun showVideo(f: File) {
        val box = FrameLayout(this)
        val v = VideoView(this)
        video = v
        box.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        stage.addView(box, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val mc = MediaController(this)
        mc.setAnchorView(box)
        v.setMediaController(mc)
        v.setOnPreparedListener { it.isLooping = false; v.start() }
        v.setOnErrorListener { _, _, _ -> message(getString(R.string.viewer_cannot_play)); true }
        v.setVideoPath(f.path)
        chrome = true
        bar.visibility = View.VISIBLE
    }

    private fun message(text: String) {
        stage.removeAllViews()
        stage.addView(TextView(this).apply {
            this.text = text
            setTextColor(0xFFBBBBBB.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), 0)
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun step(d: Int) {
        val n = index + d
        if (n < 0 || n >= files.size) return
        index = n
        show()
    }

    private fun toggleChrome() {
        chrome = !chrome
        bar.animate().alpha(if (chrome) 1f else 0f).withEndAction { bar.visibility = if (chrome) View.VISIBLE else View.GONE }
            .withStartAction { bar.visibility = View.VISIBLE }.setDuration(150).start()
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (chrome) it.show(WindowInsets.Type.systemBars()) else it.hide(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (chrome) 0 else
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    // ---------- swipe between items ----------

    private val swipes = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (e1 == null || multiTouch || image?.isZoomed == true) return false
            val dx = e2.x - e1.x
            val dy = e2.y - e1.y
            if (abs(dx) > dp(60) && abs(dx) > abs(dy) * 1.5f) {
                step(if (dx < 0) 1 else -1)
                return true
            }
            if (dy > dp(140) && abs(dy) > abs(dx) * 1.5f) { // swipe down closes
                finish()
                return true
            }
            return false
        }
    })

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) multiTouch = false
        if (e.pointerCount > 1) multiTouch = true
        if (swipes.onTouchEvent(e)) {
            e.action = MotionEvent.ACTION_CANCEL // the views must not also handle it
            super.dispatchTouchEvent(e)
            return true
        }
        return super.dispatchTouchEvent(e)
    }

    // ---------- actions ----------

    private fun uriOf(f: File) = FileProvider.getUriForFile(this, "$packageName.files", f)

    private fun mimeOf(f: File) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase(Locale.ROOT))
            ?: if (Media.isVideo(f)) "video/*" else "image/*"

    private fun share() {
        val f = files[index]
        val i = Intent(Intent.ACTION_SEND).setType(mimeOf(f)).putExtra(Intent.EXTRA_STREAM, uriOf(f))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, f.name))
    }

    private fun openWith() {
        val f = files[index]
        video?.pause()
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uriOf(f), mimeOf(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(i, getString(R.string.viewer_open_with))) }
    }

    companion object {
        const val EXTRA_FILES = "files"
        const val EXTRA_INDEX = "index"

        fun open(ctx: Context, items: List<File>, current: File) {
            val media = items.filter { Media.isMedia(it) }
            ctx.startActivity(
                Intent(ctx, MediaViewerActivity::class.java)
                    .putExtra(EXTRA_FILES, media.map { it.absolutePath }.toTypedArray())
                    .putExtra(EXTRA_INDEX, media.indexOf(current).coerceAtLeast(0))
            )
        }
    }
}
