package app.syncdoc.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * The user's rights, as sent by the server with each change list: a level
 * (0 none, 1 read, 2 write) at some paths, inherited by everything below down
 * to a deeper rule. Admins may write everywhere. [UNRESTRICTED] is used with
 * servers older than 0.2, which have no rights.
 */
class Perms(val admin: Boolean, private val at: Map<String, Int>) {

    fun level(path: String): Int {
        if (admin) return WRITE
        var q = path
        while (true) {
            at[q]?.let { return it }
            if (q.isEmpty()) return NONE
            q = parent(q)
        }
    }

    fun canRead(path: String) = level(path) >= READ
    fun canWrite(path: String) = level(path) >= WRITE

    /** Deleting, renaming or moving an item also changes its parent folder. */
    fun canRemove(path: String) = canWrite(path) && canWrite(parent(path))

    fun toJson(): JSONObject {
        val a = JSONArray()
        for ((p, l) in at) a.put(JSONObject().put("path", p).put("level", NAMES[l]))
        return JSONObject().put("admin", admin).put("perms", a)
    }

    companion object {
        const val NONE = 0
        const val READ = 1
        const val WRITE = 2
        private val NAMES = arrayOf("none", "read", "write")

        val UNRESTRICTED = Perms(true, emptyMap())

        fun parent(p: String) = p.substringBeforeLast('/', "")

        /** Reads {"admin": bool, "perms": [{"path", "level"}]}; null if the server sent no rights. */
        fun from(j: JSONObject?): Perms? {
            if (j == null || !j.has("perms")) return null
            val arr = j.optJSONArray("perms") ?: JSONArray()
            val m = HashMap<String, Int>()
            for (i in 0 until arr.length()) {
                val r = arr.getJSONObject(i)
                m[r.optString("path")] = NAMES.indexOf(r.optString("level")).coerceAtLeast(NONE)
            }
            return Perms(j.optBoolean("admin"), m)
        }
    }
}
