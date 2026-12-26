package app.screentranslator

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.reflect.KProperty

class Prefs(context: Context) {
    private val store = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Language of the screen being read; "auto" detects it. */
    var screenSource by Entry("screenSource", "auto")
    var screenTarget by Entry("screenTarget", "zh")
    var inputTarget by Entry("inputTarget", "ja")
    var customTone by Entry("customTone", "")
    var glossaryText by Entry("glossary", "安全帽=ヘルメット\n手套=グローブ\n外套=ジャケット")
    private var modeName by Entry("mode", Mode.SMART.name)
    private var toneName by Entry("tone", Tone.POLITE.name)
    private var contextText by Entry("context", "5")
    private var dailyText by Entry("dailyCap", "0.10")
    private var monthlyText by Entry("monthlyCap", "2.00")
    private var autoText by Entry("autoApps", "")
    private var sealedKey by Entry("apiKey", "")

    var mode: Mode
        get() = Mode.entries.firstOrNull { it.name == modeName } ?: Mode.SMART
        set(v) { modeName = v.name }
    var tone: Tone
        get() = Tone.entries.firstOrNull { it.name == toneName } ?: Tone.POLITE
        set(v) { toneName = v.name }
    var contextSize: Int
        get() = contextText.toIntOrNull()?.coerceIn(0, 20) ?: 5
        set(v) { contextText = v.toString() }
    /** Packages the user turned automatic translation on for. Empty unless they did. */
    var autoApps: Set<String>
        get() = autoText.lines().filter { it.isNotEmpty() }.toSet()
        set(v) { autoText = v.sorted().joinToString("\n") }
    /** US dollars. */
    var dailyCap: Double
        get() = dailyText.toDoubleOrNull() ?: 0.0
        set(v) { dailyText = v.toString() }
    var monthlyCap: Double
        get() = monthlyText.toDoubleOrNull() ?: 0.0
        set(v) { monthlyText = v.toString() }
    var apiKey: String
        get() = sealedKey.takeIf { it.isNotEmpty() }
            ?.let { runCatching { Vault.open(Base64.decode(it, Base64.NO_WRAP)).toString(Charsets.UTF_8) }.getOrNull() }.orEmpty()
        set(v) { sealedKey = if (v.isBlank()) "" else Base64.encodeToString(Vault.seal(v.trim().toByteArray()), Base64.NO_WRAP) }

    val glossary get() = TextRules.parseGlossary(glossaryText)

    private inner class Entry(val key: String, val default: String) {
        operator fun getValue(owner: Prefs, p: KProperty<*>) = store.getString(key, default)!!
        operator fun setValue(owner: Prefs, p: KProperty<*>, v: String) = store.edit().putString(key, v).apply()
    }

    companion object {
        val languages = linkedMapOf(
            "zh" to "繁體中文", "ja" to "日文", "en" to "英文", "tl" to "菲律賓語", "ko" to "韓文",
            "vi" to "越南文", "th" to "泰文", "id" to "印尼文", "fr" to "法文", "de" to "德文", "es" to "西班牙文",
        )
        val screenSources = linkedMapOf("auto" to "自動偵測", "ja" to "日文", "en" to "英文／菲律賓語", "zh" to "中文", "ko" to "韓文")
    }
}

/** AES key that lives in the phone's secure hardware and cannot be exported. */
object Vault {
    private const val ALIAS = "screen-translator"
    private const val IV = 12

    /** Replaceable in tests, where there is no Android Keystore. */
    var keySource: () -> SecretKey = ::hardwareKey

    fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, keySource()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    fun open(sealed: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, keySource(), GCMParameterSpec(128, sealed, 0, IV))
        doFinal(sealed, IV, sealed.size - IV)
    }

    private fun hardwareKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
            )
            generateKey()
        }
    }
}
