package app.screentranslator

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class Outcome(val text: String, val note: String, val engine: String)

/** Encrypted translations, forgotten after 24 hours. Originals are stored only as hashes. */
class Cache(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private class Entry(val outcome: Outcome, val time: Long)

    private val file = File(context.filesDir, "cache.bin")
    private val entries = LinkedHashMap<String, Entry>()

    init {
        runCatching {
            val all = JSONObject(Vault.open(file.readBytes()).toString(Charsets.UTF_8))
            for (key in all.keys()) {
                val e = all.getJSONObject(key)
                entries[key] = Entry(Outcome(e.getString("t"), e.getString("n"), e.getString("e")), e.getLong("at"))
            }
        }
        expire()
    }

    @Synchronized fun get(key: String): Outcome? { expire(); return entries[key]?.outcome }

    @Synchronized fun put(items: Map<String, Outcome>) {
        items.forEach { (k, v) -> entries.remove(k); entries[k] = Entry(v, now()) }
        expire()
        while (entries.size > 500) entries.remove(entries.keys.first())
        val all = JSONObject()
        for ((k, e) in entries) {
            all.put(k, JSONObject().put("t", e.outcome.text).put("n", e.outcome.note).put("e", e.outcome.engine).put("at", e.time))
        }
        runCatching { file.writeBytes(Vault.seal(all.toString().toByteArray())) }
    }

    @Synchronized fun clear() { entries.clear(); file.delete() }

    private fun expire() { entries.values.removeAll { now() - it.time > 24 * 3600_000L } }

    companion object {
        fun key(vararg parts: Any): String = MessageDigest.getInstance("SHA-256")
            .digest(parts.joinToString("\u0000") { it.toString() }.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
