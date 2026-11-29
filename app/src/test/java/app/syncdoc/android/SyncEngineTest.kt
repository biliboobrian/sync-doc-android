package app.syncdoc.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Two clients against a real server (same scenario as the Windows client):
 *   SYNCDOC_TEST_URL=http://host:8080 SYNCDOC_TEST_USER=... SYNCDOC_TEST_PASSWORD=... ./gradlew test
 * The user's space must be empty.
 */
class SyncEngineTest {
    private val url = System.getenv("SYNCDOC_TEST_URL")
    private var tick = System.currentTimeMillis() - 3_600_000

    private class Client(val api: Api, val root: File, val stateFile: File, val device: String) {
        fun sync() {
            val st = SyncState.load(stateFile, api.base, root.absolutePath)
            SyncEngine(api, root, st, device).run()
        }
    }

    private fun client(device: String): Client {
        val tok = Api(url, null).login(System.getenv("SYNCDOC_TEST_USER"), System.getenv("SYNCDOC_TEST_PASSWORD"), device)
        val dir = Files.createTempDirectory("sd-$device").toFile()
        return Client(Api(url, tok), File(dir, "root").apply { mkdirs() }, File(dir, "state.json"), device)
    }

    private fun write(root: File, rel: String, content: String) {
        val f = File(root, rel)
        f.parentFile!!.mkdirs()
        f.writeText(content)
        tick += 1000
        f.setLastModified(tick)
    }

    private fun read(root: File, rel: String) = File(root, rel).takeIf { it.isFile }?.readText() ?: "<missing>"

    private fun tree(root: File) = root.walkTopDown().filter { it != root && !it.path.contains(SyncEngine.TMP_DIR) }
        .map { it.relativeTo(root).invariantSeparatorsPath }.sorted().toList()

    @Test
    fun twoClients() {
        assumeTrue("SYNCDOC_TEST_URL not set", url != null)
        val a = client("A")
        val b = client("B")

        // creation, including an empty folder
        write(a.root, "Docs/note.txt", "v1")
        write(a.root, "photo.jpg", "x".repeat(100 * 1024))
        File(a.root, "Vide").mkdirs()
        a.sync(); b.sync()
        assertEquals("v1", read(b.root, "Docs/note.txt"))
        assertTrue(File(b.root, "Vide").isDirectory)

        // edit on B comes back to A
        write(b.root, "Docs/note.txt", "v2 from B")
        b.sync(); a.sync()
        assertEquals("v2 from B", read(a.root, "Docs/note.txt"))

        // concurrent edits: conflict copy, nothing lost
        write(a.root, "Docs/note.txt", "A edit")
        write(b.root, "Docs/note.txt", "B edit")
        a.sync(); b.sync(); b.sync(); a.sync()
        for (r in listOf(a.root, b.root)) {
            assertEquals("A edit", read(r, "Docs/note.txt"))
            val c = tree(r).firstOrNull { it.contains("(conflit B") }
            assertTrue("conflict copy missing in ${tree(r)}", c != null && read(r, c) == "B edit")
        }

        // move
        File(a.root, "Archive").mkdirs()
        assertTrue(File(a.root, "photo.jpg").renameTo(File(a.root, "Archive/photo.jpg")))
        a.sync(); b.sync()
        assertFalse(File(b.root, "photo.jpg").exists())
        assertEquals(100 * 1024L, File(b.root, "Archive/photo.jpg").length())

        // folder deletion
        assertTrue(File(b.root, "Docs").deleteRecursively())
        b.sync(); a.sync()
        assertFalse("Docs still on A: ${tree(a.root)}", File(a.root, "Docs").exists())

        // emptied folder never wipes the server
        a.root.listFiles()!!.filter { it.name != SyncEngine.TMP_DIR }.forEach { it.deleteRecursively() }
        val err = runCatching { a.sync() }.exceptionOrNull()
        assertTrue("expected the safety guard, got $err", err is IOException && err.message!!.contains("sécurité"))
    }
}
