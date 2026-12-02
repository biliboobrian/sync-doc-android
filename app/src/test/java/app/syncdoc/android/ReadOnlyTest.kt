package app.syncdoc.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/**
 * Rights on folders, against a real server with an admin account
 * (SYNCDOC_TEST_USER): a folder shared read-only, then writable, then revoked.
 */
class ReadOnlyTest {
    private val url = System.getenv("SYNCDOC_TEST_URL")
    private var tick = System.currentTimeMillis() - 3_600_000

    /** Raw admin request (the app's Api has no admin calls). */
    private fun call(token: String, method: String, path: String, body: Any? = null): Int {
        val c = URL(url + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = c.responseCode
        c.disconnect()
        return code
    }

    private fun write(f: File, content: String) {
        f.parentFile!!.mkdirs()
        f.writeText(content)
        tick += 1000
        f.setLastModified(tick)
    }

    @Test
    fun readOnlyFolder() {
        assumeTrue("SYNCDOC_TEST_URL not set", url != null)
        val adminTok = Api(url, null).login(System.getenv("SYNCDOC_TEST_USER"), System.getenv("SYNCDOC_TEST_PASSWORD"), "admin-test")
        val admin = Api(url, adminTok)
        val id = (System.nanoTime() % 1_000_000).toString()
        val user = "rok$id"
        val share = "PartageK$id"
        assertEquals(201, call(adminTok, "POST", "/api/admin/users", JSONObject().put("name", user).put("password", "password-$id")))
        val doc = Files.createTempFile("doc", ".txt").toFile().apply { writeText("server") }
        admin.upload("$share/doc.txt", doc, tick, Api.hashFile(doc), null)
        fun setLevel(level: String?) {
            val rules = JSONArray()
            if (level != null) rules.put(JSONObject().put("subject", "u:$user").put("level", level))
            assertEquals(200, call(adminTok, "PUT", "/api/acl", JSONObject().put("path", share).put("rules", rules)))
        }
        setLevel("read")

        val tok = Api(url, null).login(user, "password-$id", "K")
        val dir = Files.createTempDirectory("sd-ro").toFile()
        val root = File(dir, "root").apply { mkdirs() }
        val stateFile = File(dir, "state.json")
        fun sync(): SyncEngine {
            val st = SyncState.load(stateFile, url, root.absolutePath)
            return SyncEngine(Api(url, tok), root, st, "K").also { it.run() }
        }
        val docLocal = File(root, "$share/doc.txt")

        sync()
        assertEquals("server", docLocal.readText())
        assertTrue("home folder missing", File(root, user).isDirectory)

        // an edit in the read-only folder is kept aside, the original comes back
        write(docLocal, "local edit")
        assertTrue(sync().readOnly > 0)
        assertEquals("server", docLocal.readText())
        assertTrue(File(root, share).listFiles()!!.any { it.name.contains("(conflit K") && it.readText() == "local edit" })

        // a deletion is undone
        assertTrue(docLocal.delete())
        sync()
        assertEquals("server", docLocal.readText())

        // a new file stays local; the home folder is writable
        write(File(root, "$share/new.txt"), "new")
        write(File(root, "$user/mine.txt"), "mine")
        sync()
        val sink = ByteArrayOutputStream()
        assertEquals(404, runCatching { admin.download("$share/new.txt", sink) }.exceptionOrNull().let { (it as? ApiException)?.code })
        admin.download("$user/mine.txt", sink)

        // write access granted: the pending file goes up
        setLevel("write")
        sync()
        sink.reset()
        admin.download("$share/new.txt", sink)
        assertEquals("new", sink.toString())

        // access revoked: synced files of the folder disappear locally
        setLevel(null)
        sync()
        assertFalse("doc.txt still here", docLocal.exists())
        assertEquals("mine", File(root, "$user/mine.txt").readText())

        call(adminTok, "DELETE", "/api/files/$share")
        call(adminTok, "DELETE", "/api/admin/users/$user")
    }
}
