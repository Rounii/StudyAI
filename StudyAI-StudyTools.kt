package ru.studyai

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small deterministic study tools. These helpers work offline and do not call an AI service. */
object StudyTools {
    data class MindNode(val title: String, val details: List<String>)
    data class Slide(val title: String, val bullets: List<String>)
    data class PairCard(val term: String, val definition: String)

    private val stopWords = setOf(
        "который", "которая", "которые", "которое", "также", "может", "могут", "этого", "этот", "эта", "эти", "быть", "были", "было", "будет", "при", "для", "или", "что", "как", "это", "его", "ее", "они", "она", "него", "него", "него", "над", "под", "после", "перед", "через", "между", "если", "чтобы", "такой", "такая", "такие", "данный", "данная", "данные", "один", "одна", "одно", "двух", "трех", "при этом", "the", "and", "with", "from", "that", "this", "have", "are", "for"
    )

    fun sentences(source: String): List<String> = source
        .replace('\u00a0', ' ')
        .split(Regex("(?<=[.!?])\\s+|\\n+"))
        .map { it.trim().replace(Regex("\\s+"), " ") }
        .filter { it.length >= 35 }
        .distinct()

    private fun words(text: String): List<String> = Regex("[А-Яа-яЁёA-Za-z0-9]{4,}")
        .findAll(text.lowercase(Locale.ROOT))
        .map { it.value }
        .filterNot { it in stopWords }
        .toList()

    fun relevantContext(question: String, source: String, limit: Int = 5, maxChars: Int = 4200): String {
        val q = words(question).toSet()
        val parts = sentences(source)
        if (parts.isEmpty()) return source.take(maxChars)
        val ranked = parts.mapIndexed { i, sentence ->
            val sw = words(sentence)
            val overlap = sw.count { it in q }
            val density = if (sw.isEmpty()) 0.0 else overlap.toDouble() / sw.size
            Triple(sentence, overlap * 2.0 + density, i)
        }.sortedWith(compareByDescending<Triple<String, Double, Int>> { it.second }.thenBy { it.third })
        val picked = ranked.take(limit).sortedBy { it.third }.map { it.first }
        return picked.joinToString("\n\n").take(maxChars).ifBlank { source.take(maxChars) }
    }

    fun makeMindMap(source: String, title: String): List<MindNode> {
        val lines = source.lines().map { it.trim() }.filter { it.length >= 12 }
        val headings = lines.filter { line ->
            line.length <= 90 && (line.matches(Regex("^\\d+(\\.\\d+)*[.)]?\\s+.+")) ||
                line.endsWith(":") || line == line.uppercase(Locale.ROOT) && line.any { it.isLetter() })
        }.distinct().take(7)
        val chunks = sentences(source)
        val roots = if (headings.isNotEmpty()) headings else {
            val freq = words(source).groupingBy { it }.eachCount().entries
                .sortedByDescending { it.value }.take(6).map { it.key.replaceFirstChar { c -> c.uppercase() } }
            freq.ifEmpty { listOf(title.ifBlank { "Основные понятия" }) }
        }
        return roots.mapIndexed { index, root ->
            val key = words(root).firstOrNull() ?: root.lowercase()
            val related = chunks.filter { sentence ->
                val sw = words(sentence).toSet()
                key in sw || words(root).any { it in sw }
            }.take(4)
            MindNode(root.removeSuffix(":"), related.ifEmpty { chunks.drop(index * 2).take(3) })
        }
    }

    fun makePodcastScript(source: String, title: String): String {
        val content = sentences(source).take(10)
        if (content.isEmpty()) return "В материале пока недостаточно текста для подкаста."
        val out = StringBuilder("Учебный подкаст: $title\n\n")
        out.append("Ведущий: Сегодня разбираем тему «$title». Выделим основные понятия и проверим, как они связаны.\n\n")
        content.forEachIndexed { index, sentence ->
            if (index % 2 == 0) {
                out.append("Ведущий: ${sentence.trim()}\n\n")
            } else {
                out.append("Студент: Правильно ли я понимаю, что это один из ключевых моментов темы?\n")
                out.append("Ведущий: Да. Запомните этот фрагмент: ${sentence.trim()}\n\n")
            }
        }
        out.append("Ведущий: Повторите определения и попробуйте объяснить тему своими словами. На этом выпуск окончен.")
        return out.toString()
    }

    fun makeSlides(source: String, title: String): List<Slide> {
        val parts = sentences(source)
        if (parts.isEmpty()) return listOf(Slide(title, listOf("Добавьте материал с текстом, чтобы создать презентацию.")))
        val headingLines = source.lines().map { it.trim() }.filter { it.length in 5..80 && (it.endsWith(":") || it.matches(Regex("^\\d+(\\.\\d+)*[.)]?\\s+.+"))) }
        val chunks = parts.chunked(3)
        return buildList {
            add(Slide(title.ifBlank { "Учебная презентация" }, listOf("Ключевые положения", "Материал подготовлен по загруженной лекции")))
            chunks.take(8).forEachIndexed { index, group ->
                val header = headingLines.getOrNull(index)?.removeSuffix(":") ?: "Раздел ${index + 1}"
                add(Slide(header, group.map { it.take(230) }))
            }
            add(Slide("Повторение", listOf("Назовите основные определения", "Объясните связи между понятиями", "Проверьте себя с помощью теста и карточек")))
        }
    }

    fun makePairs(source: String, limit: Int = 8): List<PairCard> {
        val candidates = sentences(source).mapNotNull { sentence ->
            val match = Regex("^(.{3,70}?)\\s+(?:—|–|это|является|называется)\\s+(.{12,220})$", RegexOption.IGNORE_CASE).find(sentence)
            if (match != null) PairCard(match.groupValues[1].trim().trimEnd('.', ':'), match.groupValues[2].trim()) else null
        }.distinctBy { it.term.lowercase() }
        if (candidates.isNotEmpty()) return candidates.take(limit)
        return sentences(source).take(limit).mapIndexed { index, sentence ->
            PairCard("Фрагмент ${index + 1}", sentence.take(220))
        }
    }

    fun makeQuiz(source: String, limit: Int = 10): JSONArray {
        val pairs = makePairs(source, limit)
        return JSONArray().apply {
            pairs.forEachIndexed { index, pair ->
                val distractors = (pairs.filterIndexed { i, _ -> i != index }.map { it.definition.take(160) } +
                    sentences(source).filterNot { it == pair.definition }.map { it.take(160) })
                    .filter { it.isNotBlank() && it != pair.definition.take(160) }.distinct().shuffled().take(3)
                val options = (distractors + pair.definition.take(160)).shuffled()
                put(JSONObject().apply {
                    put("q", "Что в лекции говорится о понятии «${pair.term}»?")
                    put("o", JSONArray(options))
                    put("c", options.indexOf(pair.definition.take(160)))
                    put("explanation", pair.definition)
                })
            }
        }
    }

    fun defaultPlan(title: String): JSONArray {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        return JSONArray().apply {
            put(JSONObject().apply { put("title", "Прочитать конспект: $title"); put("date", date); put("minutes", 20); put("done", false) })
            put(JSONObject().apply { put("title", "Повторить карточки: $title"); put("date", date); put("minutes", 15); put("done", false) })
            put(JSONObject().apply { put("title", "Пройти тест по теме: $title"); put("date", date); put("minutes", 10); put("done", false) })
        }
    }

    fun planProgress(tasks: JSONArray): Int {
        if (tasks.length() == 0) return 0
        val done = (0 until tasks.length()).count { tasks.optJSONObject(it)?.optBoolean("done") == true }
        return (done * 100) / tasks.length()
    }
}
