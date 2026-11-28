package com.dawoyan.eatme

import android.app.DownloadManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Food recognition on the phone, set up the way mariam-land sets up its AI:
 * Gemini Nano when Android has it; else a vision model file (Gemma .litertlm) that is either downloaded once by the
 * phone's download manager (background, notification, Wi-Fi or mobile) or imported by the user from any file — it is
 * test-loaded instead of checksum-matched; else ML Kit's built-in image labels as a last resort, so a photo always
 * gives something to start from. Every failure is kept in [lastError] so it can be shown.
 */
class Vision(private val context: Context) {
    private val prompt by lazy { context.assets.open("food_prompt_v1.txt").bufferedReader().use { it.readText() } }
    private val nano by lazy { Generation.getClient() }
    val catalog: JSONObject by lazy {
        JSONObject(context.assets.open("model_catalog.json").bufferedReader().use { it.readText() }).getJSONObject("gemma")
    }
    private val prefs get() = context.getSharedPreferences("vision", Context.MODE_PRIVATE)
    private fun dir() = File(context.getExternalFilesDir(null) ?: context.filesDir, "llm").apply { mkdirs() }
    private val downloaded get() = File(dir(), "gemma-4-e2b.litertlm")
    private val legacy get() = File(context.noBackupFilesDir, "gemma-e2b.litertlm")

    /** A model file the user brought in themselves. */
    val imported: File? get() = prefs.getString("imported", null)?.let(::File)?.takeIf { it.length() > 0 }

    /** The vision model used for photos: an imported one first, else the downloaded Gemma. */
    val active: File? get() = imported
        ?: downloaded.takeIf { it.length() == catalog.getLong("bytes") }
        ?: legacy.takeIf { it.length() == catalog.getLong("bytes") }
    val installed get() = active != null
    val modelName: String get() = imported?.name?.removePrefix("imported_")?.substringBeforeLast('.') ?: "Gemma 4 E2B"
    val supported get() = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    /** Why the last attempt did not give a result, for "Analysis details". */
    @Volatile var lastError: String = ""; private set

    suspend fun nanoStatus(): Int = withTimeout(8_000) { nano.checkStatus() }

    suspend fun prepareNano(update: (String) -> Unit) {
        withTimeout(45 * 60_000L) { nano.download().collect { state ->
            update(when (state) {
                is DownloadStatus.DownloadProgress -> "Gemini Nano · ${state.totalBytesDownloaded / 1_000_000} MB downloaded"
                is DownloadStatus.DownloadFailed -> "Gemini Nano setup failed. Try again in Settings."
                DownloadStatus.DownloadCompleted -> "Gemini Nano is ready"
                else -> "Starting Gemini Nano setup"
            })
        } }
    }

    // ---- download with the phone's download manager (goes on after the app is closed) ----

    fun download(): String? {
        if (!supported) return "Gemma requires a 64-bit ARM device."
        val size = catalog.getLong("bytes")
        if (dir().usableSpace < size + 300_000_000L) return "Free at least ${(size + 300_000_000L) / 1_000_000} MB first."
        downloaded.delete()
        val dm = context.getSystemService(DownloadManager::class.java)
        val id = dm.enqueue(DownloadManager.Request(Uri.parse(catalog.getString("url")))
            .setTitle("Eat-me · food AI").setDescription(catalog.getString("name"))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(downloaded))
            .setAllowedOverMetered(true).setAllowedOverRoaming(false))
        prefs.edit().putLong("download", id).apply()
        DebugLog.d("download enqueued id=$id url=${catalog.getString("url")}")
        return null
    }

    /** 0..100 while the download runs, null when none is running. A failed one is reported in [lastError]. */
    fun downloadProgress(): Int? {
        val id = prefs.getLong("download", -1L).takeIf { it >= 0 } ?: return null
        val dm = context.getSystemService(DownloadManager::class.java)
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) { prefs.edit().remove("download").apply(); return null }
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) {
                prefs.edit().remove("download").apply()
                DebugLog.d("download finished status=$status reason=${c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))} size=${downloaded.length()}")
                if (status == DownloadManager.STATUS_FAILED) lastError =
                    "Download failed (reason ${c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))})."
                return null
            }
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            return (done * 100 / catalog.getLong("bytes")).toInt().coerceIn(0, 100)
        }
    }

    fun cancelDownload() {
        val id = prefs.getLong("download", -1L).takeIf { it >= 0 } ?: return
        context.getSystemService(DownloadManager::class.java).remove(id)
        prefs.edit().remove("download").apply()
        downloaded.delete()
    }

    // ---- import any model file (copied in the background, then test-loaded) ----

    suspend fun import(uri: Uri, progress: (Int) -> Unit): String? = withContext(Dispatchers.IO) {
        val cr = context.contentResolver
        var name = "model.litertlm"; var total = -1L
        cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { total = c.getLong(it) }
            }
        }
        DebugLog.d("import $name size=$total")
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("litertlm", "task", "bin")) return@withContext "This is not a model file ($name). Pick a .litertlm file."
        if (total > 0 && total + 200_000_000L > dir().usableSpace) return@withContext "Not enough free space: need ${total / 1_000_000} MB."
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(dir(), "imported_$safe")
        val part = File(dir(), "imported_$safe.part")
        try {
            (cr.openInputStream(uri) ?: error("cannot open")).use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(8 shl 20); var done = 0L; var last = -1
                    while (true) {
                        ensureActive()
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) { val p = (done * 100 / total).toInt(); if (p != last) { last = p; progress(p) } }
                    }
                }
            }
            target.delete(); check(part.renameTo(target))
        } catch (e: CancellationException) { part.delete(); throw e }
        catch (e: Exception) { part.delete(); DebugLog.e("import copy failed", e); return@withContext "Could not copy the file (${e.message?.take(100)})." }
        val error = modelLock.withLock {
            closeEngine()
            runCatching { open(target, Backend.CPU()) }.exceptionOrNull()
        }
        if (error != null) {
            DebugLog.e("import load failed $name", error)
            target.delete()
            return@withContext "The file was copied but did not load as a model (${error.message?.take(120)}). Use a LiteRT-LM .litertlm vision model such as Gemma."
        }
        imported?.takeIf { it != target }?.delete()
        prefs.edit().putString("imported", target.absolutePath).apply()
        null
    }

    /** Runs [import] in the background: it goes on when the user leaves Settings. */
    fun startImport(uri: Uri, progress: (Int) -> Unit, done: (String?) -> Unit) {
        background.launch {
            val err = try { import(uri, progress) } catch (e: Exception) { e.message ?: "Import failed." }
            done(err)
        }
    }

    suspend fun deleteModels() = modelLock.withLock {
        withContext(Dispatchers.IO) {
            closeEngine()
            imported?.delete(); prefs.edit().remove("imported").apply()
            downloaded.delete(); legacy.delete()
        }
    }

    // ---- recognition ----

    suspend fun analyze(photo: Bitmap, mode: String): Pair<Observation, String>? = modelLock.withLock {
        lastError = ""
        val why = mutableListOf<String>()
        DebugLog.d("analyze mode=$mode photo=${photo.width}x${photo.height} model=${active?.name} (${active?.length()} B) supported=$supported")
        if (mode == "Manual") return@withLock null
        if (mode == "Auto" || mode == "Gemini Nano") {
            val status = attempt(why, "Gemini Nano") { nanoStatus() }
            if (status == FeatureStatus.AVAILABLE) {
                attempt(why, "Gemini Nano") {
                    withTimeout(45_000) {
                        val request = generateContentRequest(ImagePart(photo), TextPart(prompt)) {
                            temperature = 0.1f
                            maxOutputTokens = 900
                        }
                        val text = nano.generateContent(request).candidates.first().text.orEmpty()
                        DebugLog.d("nano answer: ${text.take(1500)}")
                        parseObservation(text) to "Gemini Nano"
                    }
                }?.let { return@withLock it }
            } else if (status != null) { why += "Gemini Nano: not available on this phone"; DebugLog.d("nano status=$status") }
        }
        if (mode == "Auto" || mode == "Gemma") {
            val f = active
            when {
                !supported -> why += "Model: needs a 64-bit ARM phone"
                f == null -> why += "Model: none installed (Settings → download or import)"
                Build.VERSION.SDK_INT >= 29 && context.getSystemService(PowerManager::class.java)
                    .currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> why += "Model: phone too hot, try later"
                else -> withContext(Dispatchers.IO) { runModel(f, photo, why) }?.let { return@withLock it }
            }
        }
        if (mode == "Auto") {
            attempt(why, "Image labels") { labels(photo) }?.let { lastError = why.joinToString("\n"); return@withLock it }
        }
        lastError = why.joinToString("\n")
        DebugLog.d("analyze gave nothing: ${why.joinToString(" | ")}")
        null
    }

    private suspend fun runModel(f: File, photo: Bitmap, why: MutableList<String>): Pair<Observation, String>? {
        val bytes = ByteArrayOutputStream().also { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val all = listOf("GPU", "CPU")
        val backends = prefs.getString("backend", null)?.takeIf { it in all }?.let { b -> listOf(b) + (all - b) } ?: all
        for (label in backends) {
            val result = attempt(why, "$modelName · $label") {
                val engine = engine?.takeIf { enginePath == f.path && engineBackend == label }
                    ?: run { closeEngine(); open(f, if (label == "GPU") Backend.GPU() else Backend.CPU()) }
                engine.createConversation().use { conversation ->
                    val output = StringBuilder()
                    withTimeout(120_000) {
                        conversation.sendMessageAsync(Contents.of(Content.ImageBytes(bytes), Content.Text(prompt)))
                            .collect { message ->
                                message.contents.contents.filterIsInstance<Content.Text>().forEach { output.append(it.text) }
                                require(output.length <= 12_000) { "answer too long" }
                            }
                    }
                    DebugLog.d("model $label answer (${output.length} chars): ${output.take(1500)}")
                    parseObservation(output.toString()) to "$modelName · $label"
                }
            }
            if (result != null) { prefs.edit().putString("backend", label).apply(); return result }
            closeEngine()
        }
        return null
    }

    private fun open(f: File, backend: Backend): Engine {
        val t0 = System.currentTimeMillis()
        DebugLog.d("engine open ${f.name} backend=${backend.javaClass.simpleName}")
        val e = Engine(EngineConfig(modelPath = f.path, backend = backend, visionBackend = backend,
            maxNumTokens = 2048, cacheDir = context.cacheDir.path))
        try { e.initialize() } catch (t: Throwable) { runCatching { e.close() }; throw t }
        DebugLog.d("engine ready in ${System.currentTimeMillis() - t0} ms")
        engine = e; enginePath = f.path; engineBackend = if (backend is Backend.GPU) "GPU" else "CPU"
        return e
    }

    /** Last resort: ML Kit's built-in labels (no download), food ones only, with a default portion to correct. */
    private suspend fun labels(photo: Bitmap): Pair<Observation, String> {
        val labeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.55f).build())
        try {
            val found = suspendCancellableCoroutine { cont ->
                labeler.process(InputImage.fromBitmap(photo, 0))
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
            }
            val foodish = found.filter { it.text.lowercase() in foodLabels && it.text.lowercase() !in generic }
            val top = foodish.maxOfOrNull { it.confidence } ?: 0f
            val specific = foodish.filter { it.confidence >= top - 0.1f }.map { it.text }
            val foods = specific.ifEmpty { found.map { it.text }.filter { it.lowercase() == "food" } }.take(5)
            DebugLog.d("labels: ${found.joinToString { "${it.text} %.2f".format(it.confidence) }}")
            require(foods.isNotEmpty()) { "no food seen (${found.take(4).joinToString { it.text }})" }
            val portions = foods.map { Portion(Food(it.lowercase(), "unmatched", List(nutrients.size) { null }), 150.0, 50.0, 300.0) }
            return Observation("adequate", portions, "Recognized by image labels only; portion is a default 150 g, adjust it") to "ML Kit image labels"
        } finally { labeler.close() }
    }

    private suspend fun <T> attempt(why: MutableList<String>, who: String, block: suspend () -> T): T? = try {
        block()
    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
        why += "$who: timed out"; DebugLog.e("$who timed out"); null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
        why += "$who: ${e.javaClass.simpleName} ${e.message?.take(140).orEmpty()}"; DebugLog.e("$who failed", e); null
    }

    companion object {
        private val modelLock = Mutex()
        private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var engine: Engine? = null
        private var enginePath: String? = null
        private var engineBackend: String? = null
        private fun closeEngine() { runCatching { engine?.close() }; engine = null; enginePath = null; engineBackend = null }

        private val generic = setOf("food", "lunch", "breakfast", "dinner", "drink", "fast food", "dessert")
        private val foodLabels = generic + setOf("bread", "cake", "cookie", "pizza", "sushi", "hot dog",
            "pasta", "noodle", "soup", "salad", "vegetable", "fruit", "cheese", "egg", "meat", "fish",
            "rice", "sandwich", "hamburger", "burger", "french fries", "chicken", "pancake", "apple", "banana",
            "orange", "grape", "berry", "strawberry", "tomato", "potato", "corn",
            "pie", "chocolate", "ice cream", "candy", "juice", "coffee", "tea", "milk", "wine", "beer",
            "cucumber", "carrot", "lemon", "watermelon", "melon", "nut", "seafood", "shrimp", "steak", "sausage",
            "dumpling", "taco", "burrito", "muffin", "donut", "doughnut", "croissant", "bagel", "yogurt", "porridge")
    }
}
