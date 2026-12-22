package ru.studyai

import android.graphics.*
import android.util.Base64
import org.json.JSONObject
import java.io.*
import java.net.URI
import java.util.zip.ZipInputStream

private val token = Regex("<(?:w|a|m):t(?: [^>]*)?>([^<]*)</(?:w|a|m):t>|r:embed=\"([^\"]+)\"|</(?:w|a):(p|tc|tr)>|<(?:w|a):(?:tab|br)\\b[^>]*/>")

private fun unescape(s: String) = s.replace(Regex("&#(x?)([0-9a-fA-F]+);")) {
    String(Character.toChars(it.groupValues[2].toInt(if (it.groupValues[1] == "x") 16 else 10)))
}.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

private fun unzip(file: File): Map<String, ByteArray> {
    val wanted = Regex("(word|ppt)/.*\\.(xml|rels|png|jpe?g|gif|bmp|webp)", RegexOption.IGNORE_CASE)
    val out = HashMap<String, ByteArray>()
    var total = 0
    ZipInputStream(file.inputStream().buffered()).use { z ->
        while (true) {
            val e = z.nextEntry ?: break
            if (!wanted.matches(e.name)) continue
            val b = z.readBytes()
            total += b.size
            require(total < 80_000_000) { "Документ слишком большой" }
            out[e.name] = b
        }
    }
    return out
}

private fun rels(files: Map<String, ByteArray>, part: String): Map<String, String> {
    val path = part.substringBeforeLast('/') + "/_rels/" + part.substringAfterLast('/') + ".rels"
    val xml = files[path]?.decodeToString() ?: return emptyMap()
    return Regex("<Relationship [^>]*>").findAll(xml).mapNotNull { m ->
        fun attr(n: String) = Regex("$n=\"([^\"]*)\"").find(m.value)?.groupValues?.get(1)
        val id = attr("Id"); val target = attr("Target")
        if (id == null || target == null || attr("TargetMode") == "External") null
        else id to URI("/$part").resolve(target.replace(" ", "%20")).path.removePrefix("/")
    }.toMap()
}

private fun jpeg(bytes: ByteArray): ByteArray? {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    if (o.outWidth < 32 || o.outHeight < 32) return null
    o.inSampleSize = 1
    while (maxOf(o.outWidth, o.outHeight) / o.inSampleSize > 1600) o.inSampleSize *= 2
    o.inJustDecodeBounds = false
    val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return null
    val flat = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
    Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(src, 0f, 0f, null) }
    return ByteArrayOutputStream().also { flat.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
}

/** Части запроса для Gemini: текст и картинки в порядке их появления в документе. */
fun officeParts(file: File): List<JSONObject> {
    val files = unzip(file)
    val parts = mutableListOf<JSONObject>()
    val text = StringBuilder("Лекция:\n")
    var imageBytes = 0
    var skipped = 0

    fun flush() {
        if (text.isNotBlank()) parts.add(obj("text" to text.toString()))
        text.clear()
    }

    fun read(part: String) {
        val xml = files[part]?.decodeToString() ?: return
        val links = rels(files, part)
        for (m in token.findAll(xml)) {
            val (value, image, end) = m.destructured
            when {
                image.isNotEmpty() -> {
                    val data = links[image]?.let { files[it] }?.let { jpeg(it) }
                    if (data == null || imageBytes + data.size > 10_000_000) skipped++
                    else {
                        imageBytes += data.size
                        flush()
                        parts.add(obj("inline_data" to obj("mime_type" to "image/jpeg", "data" to Base64.encodeToString(data, Base64.NO_WRAP))))
                    }
                }
                end == "p" -> text.append('\n')
                end == "tc" -> { while (text.endsWith("\n")) text.setLength(text.length - 1); text.append(" | ") }
                end == "tr" -> text.append('\n')
                m.value.endsWith("/>") -> text.append(' ')
                else -> text.append(unescape(value))
            }
        }
    }

    if ("word/document.xml" in files) {
        read("word/document.xml")
        read("word/footnotes.xml")
    } else {
        val slide = Regex("ppt/slides/slide(\\d+)\\.xml")
        files.keys.mapNotNull { slide.matchEntire(it) }.sortedBy { it.groupValues[1].toInt() }.forEach { s ->
            text.append("\n--- Слайд ${s.groupValues[1]} ---\n")
            read(s.value)
            rels(files, s.value).values.firstOrNull { "notesSlide" in it }?.let { text.append("Заметки: "); read(it) }
        }
    }
    if (skipped > 0) text.append("\n(Не удалось передать картинок: $skipped)")
    flush()
    require(parts.isNotEmpty()) { "В документе не найден текст или картинки" }
    return parts
}
