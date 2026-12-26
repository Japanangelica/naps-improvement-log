package app.screentranslator

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.resume

/** Tencent HY-MT1.5-1.8B, run on the phone with llama.cpp. */
class LocalModel(private val libDir: String) {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val thread = Dispatchers.Default.limitedParallelism(1)
    private var loaded: String? = null
    private var lastUse = 0L

    suspend fun translate(file: File, text: String, from: String, to: String, glossary: Map<String, String>): String? =
        withContext(thread) {
            if (loaded != file.path) {
                loaded = null
                if (!library || !nativeLoad(file.path, libDir, 4)) return@withContext null
                loaded = file.path
            }
            lastUse = System.currentTimeMillis()
            val maxTokens = (text.length * 2 + 48).coerceAtMost(400)
            nativeStop(false)
            val answer = suspendCancellableCoroutine { c ->
                c.invokeOnCancellation { nativeStop(true) } // the user closed the result: stop using the battery
                c.resume(nativeComplete(prompt(text, from, to, glossary).toByteArray(), maxTokens))
            }
            answer?.toString(Charsets.UTF_8)?.trim()
        }

    /** Gives the memory back when translation has been idle. */
    suspend fun unloadIfIdle(idleMs: Long) = withContext(thread) {
        if (loaded != null && System.currentTimeMillis() - lastUse >= idleMs) {
            nativeUnload()
            loaded = null
        }
    }

    private external fun nativeLoad(path: String, libDir: String, threads: Int): Boolean
    private external fun nativeComplete(prompt: ByteArray, maxTokens: Int): ByteArray?
    private external fun nativeStop(stop: Boolean)
    private external fun nativeUnload()

    companion object {
        private val library = runCatching { System.loadLibrary("offline") }.isSuccess
        private val names = mapOf(
            "zh" to ("繁體中文" to "Traditional Chinese"), "ja" to ("日语" to "Japanese"),
            "en" to ("英语" to "English"), "tl" to ("菲律宾语" to "Filipino"),
        )

        fun supports(from: String, to: String) = from in names && to in names

        /** Prompt wording is the one published on the model card. */
        fun prompt(text: String, from: String, to: String, glossary: Map<String, String>): String {
            // The text must not be able to fake the model's control tokens.
            val clean = text.replace("<｜", "< |").replace("｜>", "| >")
            val terms = glossary.entries.joinToString("\n") { "${it.key} 翻译成 ${it.value}" }
            val body = when {
                terms.isNotEmpty() -> "参考下面的翻译：\n$terms\n\n将以下文本翻译为${names.getValue(to).first}，注意只需要输出翻译后的结果，不要额外解释：\n$clean"
                from == "zh" || to == "zh" -> "将以下文本翻译为${names.getValue(to).first}，注意只需要输出翻译后的结果，不要额外解释：\n\n$clean"
                else -> "Translate the following segment into ${names.getValue(to).second}, without additional explanation.\n\n$clean"
            }
            return "<｜hy_begin▁of▁sentence｜><｜hy_User｜>$body<｜hy_Assistant｜>"
        }
    }
}

/** Downloads the model from Tencent's own page and refuses any file whose checksum differs. */
class ModelPack(private val context: Context) {
    sealed interface State
    data object Missing : State
    data class Downloading(val percent: Int, val waiting: Boolean) : State
    data class Failed(val reason: String) : State
    data object Unverified : State
    data object Ready : State

    private val store = context.getSharedPreferences("model", Context.MODE_PRIVATE)
    private val downloads = context.getSystemService(DownloadManager::class.java)
    private val incoming get() = File(context.getExternalFilesDir(null), "$NAME.download")
    private val file get() = File(context.filesDir, NAME)

    fun readyFile(): File? = file.takeIf { it.length() == SIZE }

    fun state(): State {
        if (readyFile() != null) return Ready
        val id = store.getLong("id", -1)
        if (id < 0) return Missing
        downloads.query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (!c.moveToFirst()) return Missing
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            return when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                DownloadManager.STATUS_SUCCESSFUL -> Unverified
                DownloadManager.STATUS_FAILED -> Failed(
                    when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))) {
                        DownloadManager.ERROR_INSUFFICIENT_SPACE -> NO_SPACE
                        else -> "連線中斷，請確認 Wi-Fi 後重試"
                    }
                )
                else -> Downloading((done * 100 / SIZE).toInt(), c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_PAUSED)
            }
        }
        return Missing
    }

    /** Returns why the download cannot start, or null when it has. */
    fun start(): String? {
        delete()
        if (context.filesDir.usableSpace < SIZE * 2 + 100_000_000) return NO_SPACE
        val request = DownloadManager.Request(Uri.parse(URL))
            .setTitle("離線翻譯模型")
            .setAllowedOverMetered(false)
            .setDestinationUri(Uri.fromFile(incoming))
        store.edit().putLong("id", downloads.enqueue(request)).apply()
        return null
    }

    /** Copies while hashing, so the file that is used is exactly the one that was checked. */
    suspend fun verify(): Boolean = withContext(Dispatchers.IO) {
        val source = incoming
        val temp = File(context.filesDir, "$NAME.tmp")
        val ok = runCatching { source.length() == SIZE && copyHashing(source, temp) == SHA256 && temp.renameTo(file) }
            .getOrDefault(false)
        temp.delete()
        downloads.remove(store.getLong("id", -1))
        source.delete()
        store.edit().remove("id").apply()
        ok
    }

    fun delete() {
        store.getLong("id", -1).takeIf { it >= 0 }?.let { downloads.remove(it) }
        store.edit().remove("id").apply()
        incoming.delete()
        file.delete()
    }

    companion object {
        private const val NAME = "hy-mt1.5-1.8b-q4_k_m.gguf"
        private const val REVISION = "265b2e615a7dc9b06c435dc878829ad99a512ba2"
        const val URL = "https://huggingface.co/tencent/HY-MT1.5-1.8B-GGUF/resolve/$REVISION/HY-MT1.5-1.8B-Q4_K_M.gguf"
        private const val NO_SPACE = "手機空間不足，下載及核對時需要約 2.4 GB"
        const val SIZE = 1133080512L
        const val SHA256 = "4383ac0c3c8e476de98ff979c2a3f069f8c4fb385e7860cf2d28da896cc477c7"

        fun copyHashing(from: File, to: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            from.inputStream().use { input ->
                to.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
