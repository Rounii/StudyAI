package ru.studyai

import android.Manifest
import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.*
import android.speech.tts.*
import android.util.Base64
import android.net.Uri
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.SamplerConfig
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.json.*
import java.io.File
import java.net.*
import java.util.Locale

const val MODEL = "gemini-2.5-flash"
private const val LOCAL_CONTEXT_CHARS = 4200
fun JSONArray.objs() = (0 until length()).map { getJSONObject(it) }
fun obj(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { put(it.first, it.second) } }
fun arr(vararg v: Any) = JSONArray().apply { v.forEach { put(it) } }

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("db", MODE_PRIVATE) }
    private lateinit var db: JSONArray
    private var ver by mutableStateOf(0)
    private var sel by mutableStateOf(0)
    private var busy by mutableStateOf(false)
    private var note by mutableStateOf("")
    private var liveAnswer by mutableStateOf("")
    private var voice by mutableStateOf(false)
    private val chat = mutableStateListOf<Pair<Boolean, String>>()
    private val scope = MainScope()
    private var tts: TextToSpeech? = null
    private var ear: SpeechRecognizer? = null
    @Volatile private var localEngine: Engine? = null
    private var localModelPath: String? = null
    private var modelReady by mutableStateOf(false)

    private fun aiModeLabel(): String = when {
        modelReady && localEngine != null -> "Автовыбор: локальная Gemma 3 1B (без интернета)"
        prefs.getString("key", "").orEmpty().isNotBlank() -> "Автовыбор: облачный Gemini (нужен интернет)"
        else -> "Автовыбор: офлайн-помощник (без API-ключа)"
    }

    private fun lec() = db.optJSONObject(sel)
    private fun save() { prefs.edit().putString("lectures", db.toString()).apply(); ver++ }

    private fun chatKey(l: JSONObject?): String = "chat_${l?.optString("file", "none") ?: "none"}"
    private fun saveChat() {
        val data = JSONArray()
        chat.forEach { message -> data.put(obj("user" to message.first, "text" to message.second)) }
        prefs.edit().putString(chatKey(lec()), data.toString()).apply()
    }
    private fun loadChat(l: JSONObject?) {
        chat.clear()
        val data = runCatching { JSONArray(prefs.getString(chatKey(l), "[]")) }.getOrElse { JSONArray() }
        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            chat.add(m.optBoolean("user") to m.optString("text"))
        }
    }


    private fun add(uri: android.net.Uri) {
        try {
            var name = "Лекция"
            contentResolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            }
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            val ext = name.substringAfterLast('.', "").lowercase()
            require(ext != "doc" && ext != "ppt") { "Пересохраните файл как DOCX или PPTX" }
            val office = ext == "docx" || ext == "pptx"
            require(bytes.size < if (office) 50_000_000 else 14_000_000) { "Файл слишком большой" }
            val file = "l${System.currentTimeMillis()}"
            File(filesDir, file).writeBytes(bytes)
            val mime = if (office) "office" else if (ext == "pdf") "application/pdf" else "text/plain"
            db.put(obj("name" to name, "file" to file, "mime" to mime)); sel = db.length() - 1; loadChat(lec()); save()
        } catch (e: Exception) { note = "Не удалось добавить: ${e.message}" }
    }

    private suspend fun lectureText(l: JSONObject): String = withContext(Dispatchers.IO) {
        val f = File(filesDir, l.getString("file"))
        require(f.exists()) { "Файл лекции не найден. Добавьте материал повторно." }
        val cache = File(cacheDir, "lecture-${f.name}-${f.length()}.txt")
        if (cache.exists()) return@withContext cache.readText()
        val extracted = when (l.getString("mime")) {
            "office" -> officeParts(f).mapNotNull { it.optString("text").takeIf(String::isNotBlank) }.joinToString("\n")
            "text/plain" -> f.readText()
            "application/pdf" -> {
                PDFBoxResourceLoader.init(applicationContext)
                PDDocument.load(f).use { PDFTextStripper().getText(it) }
            }
            else -> ""
        }.take(120_000)
        cache.writeText(extracted)
        extracted
    }

    private fun offlineAnswer(question: String, text: String): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank()) return "В этой лекции не удалось найти текст. Если PDF состоит из сканов, сначала распознайте его (OCR) или добавьте текстовую версию."
        val terms = Regex("[А-Яа-яЁёA-Za-z0-9]{4,}").findAll(question.lowercase()).map { it.value }.toSet()
        val sentences = clean.split(Regex("(?<=[.!?])\\s+|\\n+"))
            .map { it.trim() }.filter { it.length in 35..900 }
        val ranked = sentences.map { sentence ->
            val words = Regex("[А-Яа-яЁёA-Za-z0-9]{4,}").findAll(sentence.lowercase()).map { it.value }.toSet()
            sentence to terms.count { it in words }
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(5).map { it.first }
        return if (ranked.isEmpty()) "Не нашёл в лекции фрагмент, который напрямую отвечает на вопрос. Попробуйте переформулировать вопрос терминами из материала.\n\nКлючевые разделы лекции:\n" +
            sentences.take(6).joinToString("\n• ", prefix = "• ") { it.take(220) }
        else "Нашёл в лекции наиболее подходящие фрагменты:\n\n" + ranked.joinToString("\n\n") { "• $it" } +
            "\n\nЭто поиск по тексту лекции, а не сгенерированное объяснение. Для полноценного диалога импортируйте локальную модель или добавьте необязательный Gemini API-ключ."
    }

    private suspend fun localGenerate(prompt: String, onPartial: ((String) -> Unit)? = null): String = withContext(Dispatchers.IO) {
        val engine = localEngine ?: error("Локальная модель не установлена. Импортируйте совместимый файл .litertlm в разделе «Лекции».")
        val config = ConversationConfig(
            systemInstruction = Contents.of("Ты — StudyAI, русскоязычный учебный помощник. Отвечай ясно, структурированно и по существу. Не выдумывай факты; если данных недостаточно, скажи об этом."),
            samplerConfig = SamplerConfig(topK = 40, topP = 0.9, temperature = 0.4),
            maxOutputToken = 512
        )
        val output = StringBuilder()
        engine.createConversation(config).use { conversation ->
            conversation.sendMessageStream(prompt).collect { message ->
                // The terminal message carries finishReason; only append generated content chunks.
                if (message.finishReason == null) {
                    output.append(message.toString())
                    val snapshot = output.toString()
                    if (onPartial != null) withContext(Dispatchers.Main) { onPartial(snapshot) }
                }
            }
        }
        output.toString().trim().also { require(it.isNotBlank()) { "Локальная модель вернула пустой ответ." } }
    }

    private suspend fun cloudGenerate(prompt: String): String = withContext(Dispatchers.IO) {
        val key = prefs.getString("key", "")!!.trim()
        require(key.isNotBlank()) { "Облачный ИИ не настроен" }
        val body = obj("contents" to arr(obj("role" to "user", "parts" to arr(obj("text" to prompt)))),
            "systemInstruction" to obj("parts" to arr(obj("text" to "Ты терпеливый русскоязычный репетитор. Опирайся на предоставленную лекцию. Если ответа в лекции нет, прямо скажи об этом."))))
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 20000; c.readTimeout = 120000
        c.setRequestProperty("x-goog-api-key", key); c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val raw = stream.bufferedReader().use { it.readText() }
        if (code !in 200..299) error("Gemini HTTP $code: ${raw.take(500)}")
        JSONObject(raw).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").objs()
            .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }
    }

    /** Hybrid routing: local model first; optional Gemini cloud fallback; deterministic lecture search as last resort. */
    private suspend fun generate(prompt: String, text: String, onPartial: ((String) -> Unit)? = null): String = withContext(Dispatchers.IO) {
        val engine = localEngine
        val context = StudyTools.relevantContext(prompt, text, limit = 5, maxChars = LOCAL_CONTEXT_CHARS)
        if (engine != null) {
            try {
                val localPrompt = "Фрагменты учебного материала:\n$context\n\nЗадание:\n$prompt"
                return@withContext localGenerate(localPrompt, onPartial)
            } catch (_: Exception) { /* fall through to optional cloud provider */ }
        }
        if (prefs.getString("key", "").orEmpty().isNotBlank()) {
            try { return@withContext cloudGenerate("Релевантные фрагменты лекции:\n${StudyTools.relevantContext(prompt, text, limit = 10, maxChars = 12_000)}\n\nЗадание:\n$prompt") }
            catch (_: Exception) { /* offline retrieval remains available */ }
        }
        if (prompt.startsWith("ВОПРОС:")) offlineAnswer(prompt.removePrefix("ВОПРОС:").substringBefore("\n"), text)
        else offlineStudyContent(prompt, text)
    }

    private fun offlineStudyContent(task: String, source: String): String {
        val lines = source.lines().map { it.trim() }.filter { it.length > 35 }
        val chunks = source.replace(Regex("\\s+"), " ").split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }.filter { it.length in 45..700 }.distinct().take(80)
        if (chunks.isEmpty()) error("В лекции недостаточно текстовой информации для создания материала.")
        return when {
            task.contains("конспект", true) -> "КОНСПЕКТ\n\n" + chunks.take(18).mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n\n")
            task.contains("карточ", true) -> JSONArray().apply {
                StudyTools.makePairs(source, 12).forEach { pair ->
                    put(obj("q" to pair.term, "a" to pair.definition, "box" to 0, "seen" to 0))
                }
            }.toString()
            else -> StudyTools.makeQuiz(source, 10).toString()
        }
    }

    private fun importLocalModel(uri: Uri) {
        job {
            withContext(Dispatchers.IO) {
                var displayName = "model.litertlm"
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && column >= 0) displayName = cursor.getString(column)
                }
                require(displayName.endsWith(".litertlm", ignoreCase = true)) {
                    "Выберите именно файл модели с расширением .litertlm"
                }
                val candidate = File(filesDir, "studyai-model-${System.currentTimeMillis()}.litertlm")
                try {
                    contentResolver.openInputStream(uri)?.buffered()?.use { input ->
                        candidate.outputStream().buffered().use { output -> input.copyTo(output, 1024 * 1024) }
                    } ?: error("Не удалось прочитать файл модели")
                    require(candidate.length() in 100_000_000L..3_000_000_000L) {
                        "Размер файла не похож на модель Gemma 3 1B LiteRT-LM. Проверьте, что выбран .litertlm, а не .task или архив."
                    }
                    val loaded = Engine(EngineConfig(modelPath = candidate.absolutePath, cacheDir = cacheDir.absolutePath))
                    try {
                        loaded.initialize()
                    } catch (e: Exception) {
                        loaded.close()
                        throw IllegalArgumentException("LiteRT-LM не смог открыть модель: ${e.message}")
                    }
                    val previous = localEngine
                    localEngine = loaded
                    localModelPath = candidate.absolutePath
                    prefs.edit().putString("local_model_path", candidate.absolutePath).putBoolean("local_model_installed", true).apply()
                    modelReady = true
                    previous?.close()
                    // Remove stale model files only after the new model initialized successfully.
                    filesDir.listFiles()?.filter { it.name.startsWith("studyai-model-") && it != candidate }?.forEach { it.delete() }
                } catch (e: Exception) {
                    candidate.delete()
                    throw e
                }
            }
            note = "Gemma загружена и проверена. Автоматический режим будет использовать локальную модель первой."
        }
    }

    private fun job(block: suspend () -> Unit) {
        if (busy) return
        busy = true; note = ""; liveAnswer = ""
        scope.launch {
            try { block() } catch (e: Exception) { note = e.message ?: "Ошибка"; voice = false; liveAnswer = "" }
            busy = false
        }
    }

    private fun make(kind: String) = job {
        val l = lec() ?: error("Сначала добавьте лекцию")
        val text = lectureText(l)
        val task = when (kind) {
            "summary" -> "Сделай структурированный учебный конспект: определения, классификации, функции и важные факты. Не добавляй сведения, которых нет в лекции."
            "cards" -> "Создай 12 карточек для запоминания. Верни только JSON-массив объектов {\"q\":\"вопрос\",\"a\":\"краткий точный ответ\",\"box\":0,\"seen\":0}."
            else -> "Создай 10 тестовых вопросов по лекции. Верни только JSON-массив объектов {\"q\":\"вопрос\",\"o\":[\"вариант 1\",\"вариант 2\",\"вариант 3\",\"вариант 4\"],\"c\":0}, где c — индекс правильного ответа."
        }
        val raw = generate(task, text)
        if (kind == "summary") {
            l.put(kind, raw)
        } else {
            val first = raw.indexOf('[')
            val last = raw.lastIndexOf(']')
            require(first >= 0 && last > first) { "ИИ вернул некорректный формат. Попробуйте создать материал ещё раз." }
            l.put(kind, JSONArray(raw.substring(first, last + 1)))
        }
        save()
    }

    private fun ask(q: String) = job {
        val question = q.trim()
        if (question.isBlank()) error("Введите вопрос")
        val l = lec() ?: error("Сначала добавьте лекцию")
        val text = lectureText(l)
        chat.add(true to question)
        liveAnswer = ""
        val prompt = "ВОПРОС: $question\nОтветь по-русски понятно и подробно. Отделяй факты из лекции от пояснений."
        val answer = generate(prompt, text) { partial -> liveAnswer = partial }
        liveAnswer = ""
        chat.add(false to answer)
        saveChat()
        if (voice) tts?.speak(answer.take(3900), TextToSpeech.QUEUE_FLUSH, null, "a")
    }

    private fun listen() {
        if (!voice) return
        ear?.destroy()
        ear = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(r: Bundle) {
                    r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { ask(it) }
                }
                override fun onError(e: Int) { voice = false; note = "Не расслышал. Нажмите «Начать разговор»" }
                override fun onReadyForSpeech(p: Bundle?) { note = "Слушаю…" }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() { note = "" }
                override fun onPartialResults(b: Bundle?) {}
                override fun onEvent(t: Int, b: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU"))
        }
    }
    private fun stopVoice() { voice = false; note = ""; ear?.cancel(); tts?.stop() }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        db = JSONArray(prefs.getString("lectures", "[]"))
        loadChat(lec())
        val savedPath = prefs.getString("local_model_path", null)
        val savedModel = savedPath?.let(::File)
        if (savedModel != null && savedModel.isFile && savedModel.length() > 100_000_000L) {
            scope.launch(Dispatchers.IO) {
                try {
                    val engine = Engine(EngineConfig(modelPath = savedModel.absolutePath, cacheDir = cacheDir.absolutePath))
                    engine.initialize()
                    localEngine = engine
                    localModelPath = savedModel.absolutePath
                    withContext(Dispatchers.Main) { modelReady = true; note = "Локальная Gemma готова." }
                } catch (e: Exception) {
                    prefs.edit().remove("local_model_path").putBoolean("local_model_installed", false).apply()
                    withContext(Dispatchers.Main) { modelReady = false; note = "Модель не загрузилась; будет выбран офлайн-режим. ${e.message}" }
                }
            }
        }
        tts = TextToSpeech(this) { tts?.language = Locale("ru", "RU") }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { runOnUiThread { listen() } }
            @Deprecated("") override fun onError(id: String?) {}
        })
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFF8B5CF6), onPrimary = Color.White, background = Color.Black, surface = Color.Black,
                surfaceVariant = Color(0xFF1C1330), secondaryContainer = Color(0xFF3B1F6E), onBackground = Color.White, onSurface = Color.White
            )) { App() }
        }
    }
    override fun onStop() { stopVoice(); super.onStop() }
    override fun onDestroy() { scope.cancel(); ear?.destroy(); tts?.shutdown(); localEngine?.close(); localEngine = null; super.onDestroy() }

    @Composable fun App() {
        var tab by remember { mutableStateOf(0) }
        val tabs = listOf("Лекции" to Icons.Default.List, "ИИ" to Icons.Default.Face, "Учёба" to Icons.Default.Star, "Инструменты" to Icons.Default.Build, "Прогресс" to Icons.Default.CheckCircle)
        Scaffold(bottomBar = { NavigationBar { tabs.forEachIndexed { i, t ->
            NavigationBarItem(tab == i, { if (tab != i) stopVoice(); tab = i }, { Icon(t.second, null) }, label = { Text(t.first) })
        } } }) { pad ->
            Column(Modifier.padding(pad).padding(16.dp).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ver.let { _ ->
                    Text(tabs[tab].first, style = MaterialTheme.typography.headlineMedium)
                    lec()?.let { if (tab == 1 || tab == 2) Text(it.getString("name"), color = MaterialTheme.colorScheme.primary) }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (note.isNotEmpty()) Text(note)
                    when (tab) { 0 -> Lectures(); 1 -> Chat(); 2 -> Study(); 3 -> Tools(); else -> Progress() }
                }
            }
        }
    }

    @Composable fun Lectures() {
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> u?.let { add(it) } }
        var key by remember { mutableStateOf(prefs.getString("key", "")!!) }
        val modelPick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> u?.let { importLocalModel(it) } }
        Text(aiModeLabel(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        Text("Автоматический выбор: Gemma 3 1B на устройстве → Gemini, только если вручную добавлен API-ключ → встроенный офлайн-поиск. API-ключ не обязателен.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(key, { key = it; prefs.edit().putString("key", it.trim()).apply() }, Modifier.fillMaxWidth(),
            label = { Text("Необязательный Gemini API-ключ (облако)") }, singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        OutlinedButton({ modelPick.launch(arrayOf("application/octet-stream", "*/*")) }, Modifier.fillMaxWidth(), enabled = !busy) {
            Text(if (modelReady || prefs.getBoolean("local_model_installed", false)) "Заменить Gemma 3 1B (.litertlm)" else "Импортировать Gemma 3 1B (.litertlm)")
        }
        Text("Для Redmi 13C выберите Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm (около 584 МБ). Нужен запас свободного места для модели и кэша. Первый запуск может занять время; используется CPU. Файл .task не подходит.", style = MaterialTheme.typography.bodySmall)
        var pageUrl by remember { mutableStateOf("") }
        OutlinedTextField(pageUrl, { pageUrl = it }, Modifier.fillMaxWidth(), label = { Text("Ссылка на учебный материал (HTTPS)") }, singleLine = true)
        OutlinedButton({ importWebPage(pageUrl); pageUrl = "" }, enabled = !busy && pageUrl.startsWith("https://"), modifier = Modifier.fillMaxWidth()) { Text("Импортировать текст со страницы") }
        Button({ pick.launch(arrayOf("application/pdf", "text/*",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation")) }, Modifier.fillMaxWidth()) { Text("Добавить лекцию (PDF, Word, PPT, TXT)") }
        val dictationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed -> if (allowed) startLectureDictation() else note = "Для диктовки нужен доступ к микрофону" }
        OutlinedButton({ dictationPermission.launch(Manifest.permission.RECORD_AUDIO) }, modifier = Modifier.fillMaxWidth(), enabled = !busy) { Text("Надиктовать текст лекции") }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(db.length()) { i ->
                val l = db.getJSONObject(i)
                Card(Modifier.fillMaxWidth().clickable { if (!busy) { sel = i; loadChat(l) } },
                    colors = CardDefaults.cardColors(if (sel == i) Color(0xFF3B1F6E) else Color(0xFF1C1330))) {
                    Column(Modifier.padding(16.dp)) {
                        Text(l.getString("name"))
                        if (sel == i) {
                            TextButton({ make("summary") }, enabled = !busy) { Text("Сделать конспект", color = Color.White) }
                            Text(l.optString("summary"))
                            TextButton({ File(filesDir, l.getString("file")).delete(); cacheDir.listFiles()?.filter { it.name.startsWith("lecture-${l.getString("file")}-") }?.forEach { it.delete() }; db.remove(i); sel = 0; loadChat(lec()); save() }, enabled = !busy) { Text("Удалить лекцию") }
                        }
                    }
                }
            }
        }
    }

    @Composable fun ColumnScope.Chat() {
        var q by remember { mutableStateOf("") }
        val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok && SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) { voice = true; listen() }
            else note = "Нужны микрофон и служба распознавания речи"
        }
        Button({ if (voice) stopVoice() else mic.launch(Manifest.permission.RECORD_AUDIO) }, Modifier.fillMaxWidth()) {
            Text(if (voice) "Закончить разговор" else "Начать разговор")
        }
        LazyColumn(Modifier.weight(1f), reverseLayout = true, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (liveAnswer.isNotBlank()) item {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(Color(0xFF1C1330))) {
                    Text(liveAnswer, Modifier.padding(12.dp))
                }
            }
            items(chat.reversed()) { m ->
                Card(Modifier.fillMaxWidth().padding(start = if (m.first) 48.dp else 0.dp),
                    colors = CardDefaults.cardColors(if (m.first) Color(0xFF3B1F6E) else Color(0xFF1C1330))) { Text(m.second, Modifier.padding(12.dp)) }
            }
        }
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), label = { Text("Вопрос по теме") })
        Button({ ask(q); q = "" }, enabled = !busy && q.isNotBlank()) { Text("Спросить") }
    }

    @Composable fun Study() {
        val l = lec() ?: return Text("Добавьте лекцию на вкладке «Лекции»")
        var test by remember { mutableStateOf(false) }
        var open by remember { mutableStateOf(false) }
        var n by remember(sel) { mutableStateOf(0) }
        var score by remember(sel) { mutableStateOf(0) }
        var feedback by remember(sel) { mutableStateOf("") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!test, { test = false }, { Text("Карточки") })
            FilterChip(test, { test = true }, { Text("Тест") })
        }
        OutlinedButton({ n = 0; score = 0; make(if (test) "test" else "cards") }, enabled = !busy) { Text("Создать заново") }
        val list = l.optJSONArray(if (test) "test" else "cards")?.objs().orEmpty()
        if (list.isEmpty()) return Text("Пока пусто. Нажмите «Создать заново»")
        if (!test) {
            val c = list.minBy { it.optInt("box") * 100 + it.optInt("seen") }
            Card(Modifier.fillMaxWidth().height(240.dp).clickable { open = !open }) {
                Text(if (open) c.getString("a") else c.getString("q"), Modifier.padding(24.dp), style = MaterialTheme.typography.titleLarge)
            }
            fun mark(ok: Boolean) { c.put("box", if (ok) minOf(c.optInt("box") + 1, 3) else 0); c.put("seen", c.optInt("seen") + 1); open = false; save() }
            if (open) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ mark(true) }) { Text("Помню") }
                OutlinedButton({ mark(false) }) { Text("Повторить") }
            } else Text("Нажмите на карточку, чтобы увидеть ответ")
        } else if (n < list.size) {
            val t = list[n]
            Text("${n + 1} из ${list.size}. ${t.getString("q")}")
            val o = t.getJSONArray("o")
            for (i in 0 until o.length()) OutlinedButton({
                val correct = i == t.getInt("c")
                if (correct) score++
                feedback = (if (correct) "Верно. " else "Не совсем. Правильный ответ: ${o.getString(t.getInt("c"))}. ") + t.optString("explanation", "")
                n++
                if (n == list.size) { l.put("score", score * 100 / list.size); save() }
            }, Modifier.fillMaxWidth()) { Text(o.getString(i)) }
            if (feedback.isNotBlank()) Text(feedback, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
        } else {
            Text("Верно $score из ${list.size}", style = MaterialTheme.typography.headlineSmall)
            Button({ n = 0; score = 0; feedback = "" }) { Text("Пройти ещё раз") }
        }
    }

    @Composable fun Tools() {
        val lecture = lec() ?: return Text("Сначала добавьте лекцию на вкладке «Лекции»")
        var result by remember(lecture.optString("file")) { mutableStateOf("") }
        var toolName by remember(lecture.optString("file")) { mutableStateOf("Выберите инструмент") }
        var slides by remember(lecture.optString("file")) { mutableStateOf(emptyList<StudyTools.Slide>()) }
        var plan by remember(lecture.optString("file")) { mutableStateOf(JSONArray(prefs.getString("plan_${lecture.optString("file")}", "[]"))) }
        var planTitle by remember { mutableStateOf("") }
        val exportPdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
            if (uri != null && slides.isNotEmpty()) job {
                withContext(Dispatchers.IO) { writeSlidesPdf(uri, lecture.optString("name"), slides) }
                note = "Презентация сохранена в PDF."
            }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Учебные инструменты", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Инструменты работают с выбранной лекцией. Генеративные задачи используют автоматический выбор ИИ, схемы и планировщик могут работать полностью офлайн.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = {
                toolName = "Интеллект-карта"
                job { val text = lectureText(lecture); val nodes = StudyTools.makeMindMap(text, lecture.optString("name")); result = nodes.joinToString("\n\n") { node -> "• ${node.title}\n" + node.details.joinToString("\n") { "   — $it" }; }
                    lecture.put("mindmap", result); save() }
            }, modifier = Modifier.fillMaxWidth(), enabled = !busy) { Text("Построить интеллект-карту") }
            Button(onClick = {
                toolName = "Учебный подкаст"
                job { val text = lectureText(lecture); result = StudyTools.makePodcastScript(text, lecture.optString("name")); lecture.put("podcast", result); save() }
            }, modifier = Modifier.fillMaxWidth(), enabled = !busy) { Text("Создать учебный подкаст") }
            if (result.isNotBlank() && toolName == "Учебный подкаст") {
                OutlinedButton(onClick = { tts?.speak(result.take(3900), TextToSpeech.QUEUE_FLUSH, null, "podcast") }, enabled = !busy) { Text("Озвучить подкаст") }
                OutlinedButton(onClick = { tts?.stop() }) { Text("Остановить озвучивание") }
            }
            Button(onClick = {
                toolName = "Презентация"
                job { val text = lectureText(lecture); slides = StudyTools.makeSlides(text, lecture.optString("name")); result = slides.mapIndexed { i, slide -> "Слайд ${i + 1}: ${slide.title}\n" + slide.bullets.joinToString("\n") { "• $it" } }.joinToString("\n\n") }
            }, modifier = Modifier.fillMaxWidth(), enabled = !busy) { Text("Создать презентацию") }
            if (slides.isNotEmpty() && toolName == "Презентация") Button(onClick = { exportPdf.launch("StudyAI-presentation.pdf") }) { Text("Экспортировать презентацию в PDF") }
            Button(onClick = {
                toolName = "Экзамен"
                nudgeToTest()
            }, modifier = Modifier.fillMaxWidth(), enabled = !busy) { Text("Подготовить экзаменационный тест") }
            Text("План подготовки", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            OutlinedTextField(planTitle, { planTitle = it }, Modifier.fillMaxWidth(), label = { Text("Новое учебное задание") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (planTitle.isNotBlank()) {
                        plan = JSONArray(plan.toString()).put(obj("title" to planTitle.trim(), "date" to java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(java.util.Date()), "minutes" to 20, "done" to false))
                        prefs.edit().putString("plan_${lecture.optString("file")}", plan.toString()).apply(); planTitle = ""
                    }
                }) { Text("Добавить") }
                OutlinedButton(onClick = {
                    plan = StudyTools.defaultPlan(lecture.optString("name")); prefs.edit().putString("plan_${lecture.optString("file")}", plan.toString()).apply()
                }) { Text("Создать план из 3 шагов") }
            }
            Text("Выполнено: ${StudyTools.planProgress(plan)}%", color = MaterialTheme.colorScheme.primary)
            for (i in 0 until plan.length()) {
                val item = plan.optJSONObject(i) ?: continue
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = item.optBoolean("done"), onCheckedChange = { checked ->
                        item.put("done", checked); plan = JSONArray(plan.toString()); prefs.edit().putString("plan_${lecture.optString("file")}", plan.toString()).apply(); ver++
                    })
                    Column(Modifier.weight(1f)) {
                        Text(item.optString("title"))
                        Text("${item.optString("date")} · ${item.optInt("minutes")} мин.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                }
            }
            if (result.isNotBlank()) {
                Divider()
                Text(toolName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(result)
            }
        }
    }

    private fun nudgeToTest() {
        make("test")
        note = "Создаём тест по выбранной лекции. Откройте вкладку «Учёба», чтобы пройти его."
    }

    private suspend fun writeSlidesPdf(uri: Uri, title: String, slides: List<StudyTools.Slide>) = withContext(Dispatchers.IO) {
        val document = PdfDocument()
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 25f; typeface = Typeface.create("sans-serif", Typeface.BOLD); color = android.graphics.Color.rgb(49, 34, 86) }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 17f; typeface = Typeface.create("sans-serif", Typeface.NORMAL); color = android.graphics.Color.DKGRAY }
        try {
            slides.forEachIndexed { index, slide ->
                val info = PdfDocument.PageInfo.Builder(595, 842, index + 1).create()
                val page = document.startPage(info)
                val canvas = page.canvas
                canvas.drawColor(android.graphics.Color.WHITE)
                canvas.drawText(title.take(60), 42f, 60f, bodyPaint)
                canvas.drawText(slide.title.take(48), 42f, 125f, titlePaint)
                var y = 185f
                slide.bullets.forEach { bullet ->
                    val words = bullet.split(Regex("\\s+")); var line = "• "
                    words.forEach { word ->
                        if (bodyPaint.measureText(line + word) > 500f) { canvas.drawText(line, 54f, y, bodyPaint); y += 28f; line = "   " }
                        line += "$word "
                    }
                    if (line.isNotBlank()) { canvas.drawText(line, 54f, y, bodyPaint); y += 36f }
                }
                canvas.drawText("${index + 1} / ${slides.size}", 500f, 810f, bodyPaint)
                document.finishPage(page)
            }
            contentResolver.openOutputStream(uri)?.use { document.writeTo(it) } ?: error("Не удалось открыть файл для записи")
        } finally { document.close() }
    }

    private fun importWebPage(rawUrl: String) = job {
        val urlText = rawUrl.trim()
        require(urlText.startsWith("https://", true)) { "Разрешены только HTTPS-ссылки." }
        val content = withContext(Dispatchers.IO) {
            val connection = URL(urlText).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 12_000; connection.readTimeout = 20_000
            connection.setRequestProperty("User-Agent", "StudyAI/1.0 (Android)")
            try {
                require(connection.url.protocol.equals("https", true)) { "Переход на незащищённую HTTP-страницу запрещён." }
                require(connection.responseCode in 200..299) { "Страница вернула HTTP ${connection.responseCode}" }
                val html = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(2_000_000) }
                html.replace(Regex("(?is)<script.*?</script>|<style.*?</style>|<noscript.*?</noscript>"), " ")
                    .replace(Regex("(?i)<br\\s*/?>|</p>|</h[1-6]>|</li>"), "\n")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">")
                    .replace(Regex("[ \t]+"), " ").replace(Regex("\n{3,}"), "\n\n").trim()
            } finally { connection.disconnect() }
        }
        require(content.length > 100) { "Не удалось извлечь достаточно текста со страницы." }
        val file = "web${System.currentTimeMillis()}"
        File(filesDir, file).writeText(content)
        db.put(obj("name" to urlText, "file" to file, "mime" to "text/plain", "sourceUrl" to urlText))
        sel = db.length() - 1; chat.clear(); save(); note = "Текст страницы добавлен как учебный материал."
    }

    private fun startLectureDictation() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { note = "На устройстве нет службы распознавания речи."; return }
        voice = true
        ear?.destroy()
        ear = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(r: Bundle) {
                    val transcript = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    voice = false
                    if (transcript.isBlank()) { note = "Речь не распознана."; return }
                    val name = "Диктовка ${java.text.SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(java.util.Date())}"
                    val file = "dict${System.currentTimeMillis()}"
                    File(filesDir, file).writeText(transcript)
                    db.put(obj("name" to name, "file" to file, "mime" to "text/plain", "transcribed" to true))
                    sel = db.length() - 1; chat.clear(); save(); note = "Текст диктовки сохранён как новая лекция."
                }
                override fun onError(e: Int) { voice = false; note = "Не удалось распознать речь. Попробуйте ещё раз." }
                override fun onReadyForSpeech(p: Bundle?) { note = "Диктовка включена. Говорите…" }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() { note = "Обрабатываю речь…" }
                override fun onPartialResults(b: Bundle?) {}
                override fun onEvent(t: Int, b: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
        }
    }

    @Composable fun Progress() {
        if (db.length() == 0) Text("Прогресс появится после добавления лекции")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(db.objs()) { l ->
                val c = l.optJSONArray("cards")?.objs().orEmpty()
                val p = if (c.isEmpty()) 0f else c.sumOf { it.optInt("box") } / (3f * c.size)
                Column {
                    Text(l.getString("name"))
                    LinearProgressIndicator(progress = p, modifier = Modifier.fillMaxWidth().height(10.dp))
                    Text("Запомнено ${(p * 100).toInt()}%" + if (l.has("score")) ", последний тест ${l.getInt("score")}%" else "")
                    val plan = JSONArray(prefs.getString("plan_${l.optString("file")}", "[]"))
                    Text("План подготовки: ${StudyTools.planProgress(plan)}% выполнено")
                }
            }
        }
    }
}
