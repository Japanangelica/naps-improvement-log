package app.screentranslator

import android.graphics.Bitmap
import android.graphics.Rect
import android.icu.text.Transliterator
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizerOptionsInterface
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlinx.coroutines.tasks.await

class Block(val text: String, val bounds: Rect, val lineHeight: Int)

class Translated(val text: String, val bounds: Rect, val lineHeight: Int)

/** On-device OCR and translation. */
class Engine {
    private val translators = HashMap<Pair<String, String>, Translator>()
    private val identifier = LanguageIdentification.getClient()

    // ML Kit outputs Simplified Chinese only.
    private val toTraditional: Transliterator? = traditionalConverter()

    suspend fun detect(text: String, pageIsJapanese: Boolean = false): String {
        TextRules.languageByScript(text, pageIsJapanese)?.let { return it }
        val tag = identifier.identifyLanguage(text).await()
        // Short text is often undetermined; Latin script is most likely English.
        // Language ID reports Filipino as "fil"; the translator calls it Tagalog, "tl".
        return if (tag == "fil") "tl" else TranslateLanguage.fromLanguageTag(tag) ?: "en"
    }

    suspend fun translate(text: String, from: String, to: String): String {
        if (from == to) return text
        val translator = translators.getOrPut(from to to) {
            Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build()
            )
        }
        translator.downloadModelIfNeeded().await()
        // Line by line, so that paragraphs typed by the user survive.
        return text.split("\n").map { line ->
            if (line.isBlank()) return@map line
            val raw = translator.translate(line).await()
            val local = if (to == "zh") toTraditional?.transliterate(raw) ?: raw else raw
            TextRules.polish(line, local, to)
        }.joinToString("\n")
    }

    suspend fun translateScreen(image: Bitmap, source: String, target: String): List<Translated> {
        val blocks = read(image, source).filter { TextRules.isTranslatable(it.text) }
        val japanesePage = blocks.any { TextRules.hasKana(it.text) }
        return blocks.mapNotNull { b ->
            val from = if (source == "auto" || source == "en") detect(b.text, japanesePage) else source
            if (from == target) return@mapNotNull null
            Translated(translate(b.text, from, target), b.bounds, b.lineHeight)
        }
    }

    private suspend fun read(image: Bitmap, source: String): List<Block> = when (source) {
        "ja" -> recognize(image, JapaneseTextRecognizerOptions.Builder().build())
        "ko" -> recognize(image, KoreanTextRecognizerOptions.Builder().build())
        "auto" -> {
            val japanese = recognize(image, JapaneseTextRecognizerOptions.Builder().build())
            if (japanese.any { TextRules.hasKana(it.text) }) japanese
            else recognize(image, ChineseTextRecognizerOptions.Builder().build())
        }
        else -> recognize(image, ChineseTextRecognizerOptions.Builder().build()) // also reads Latin
    }

    private suspend fun recognize(image: Bitmap, options: TextRecognizerOptionsInterface): List<Block> {
        val client = TextRecognition.getClient(options)
        val result: Text = try {
            client.process(InputImage.fromBitmap(image, 0)).await()
        } finally {
            client.close()
        }
        return result.textBlocks.mapNotNull { b ->
            val box = b.boundingBox ?: return@mapNotNull null
            val height = b.lines.mapNotNull { it.boundingBox?.height() }.maxOrNull() ?: box.height()
            Block(TextRules.joinLines(b.lines.map { it.text }), box, height)
        }
    }

    fun close() {
        translators.values.forEach { it.close() }
        identifier.close()
    }

    companion object {
        /** The rule set's name differs between Android versions. */
        fun traditionalConverter(): Transliterator? = listOf("Hans-Hant", "Simplified-Traditional")
            .firstNotNullOfOrNull { runCatching { Transliterator.getInstance(it) }.getOrNull() }

        suspend fun downloadModel(language: String) {
            RemoteModelManager.getInstance().download(
                TranslateRemoteModel.Builder(language).build(),
                com.google.mlkit.common.model.DownloadConditions.Builder().build(),
            ).await()
        }

        suspend fun downloadedModels(): Set<String> =
            RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java)
                .await().map { it.language }.toSet()
    }
}
