package com.dawoyan.eatme

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.security.MessageDigest

class Vision(private val context: Context) {
    private val prompt by lazy { context.assets.open("food_prompt_v1.txt").bufferedReader().use { it.readText() } }
    private val nano by lazy { Generation.getClient() }
    val catalog by lazy {
        JSONObject(context.assets.open("model_catalog.json").bufferedReader().use { it.readText() }).getJSONObject("gemma")
    }
    private val file get() = File(context.noBackupFilesDir, "gemma-e2b.litertlm")
    val installed get() = file.length() == catalog.getLong("bytes")
    val supported get() = Build.SUPPORTED_ABIS.contains("arm64-v8a")
    private val manager get() = context.getSystemService(ActivityManager::class.java)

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

    suspend fun install(uri: Uri, progress: (Int) -> Unit) = provision(progress) { store ->
        val stream = context.contentResolver.openInputStream(uri) ?: error("Unable to open selected file.")
        stream.use(store)
    }

    suspend fun download(progress: (Int) -> Unit) = provision(progress) { store ->
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: error("Connect to an unmetered network first.")
        val capabilities = manager.getNetworkCapabilities(network)
        require(capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true) {
            "Connect to an unmetered network before downloading Gemma."
        }
        val connection = network.openConnection(URL(catalog.getString("url"))) as HttpsURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            require(connection.responseCode == 200) { "Download server returned HTTP ${connection.responseCode}." }
            connection.inputStream.use(store)
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun provision(
        progress: (Int) -> Unit,
        source: ((InputStream) -> Unit) -> Unit
    ) = provisionLock.withLock {
        withContext(Dispatchers.IO) {
            if (installed) return@withContext
            val size = catalog.getLong("bytes")
            require(supported) { "Gemma requires a 64-bit ARM device." }
            require(context.noBackupFilesDir.usableSpace > size + 536_870_912) { "Free at least 3.2 GB to install Gemma." }
            val partial = File(context.noBackupFilesDir, "gemma-e2b.partial")
            val sha = MessageDigest.getInstance("SHA-256")
            var length = 0L
            var last = -1
            try {
                source { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            length += read
                            require(length <= size) { "The file is larger than the expected model." }
                            sha.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            val percent = (length * 100 / size).toInt()
                            if (percent != last) { progress(percent); last = percent }
                        }
                        output.fd.sync()
                    }
                }
                val digest = sha.digest().joinToString("") { "%02x".format(it) }
                require(length == size && digest == catalog.getString("sha256")) { "Model size or checksum did not match." }
                ensureActive()
                check(partial.renameTo(file)) { "Could not install the verified model." }
            } finally { partial.delete() }
        }
    }

    suspend fun deleteGemma() = modelLock.withLock { withContext(Dispatchers.IO) { file.delete() } }

    suspend fun analyze(photo: Bitmap, mode: String): Pair<Observation, String>? = modelLock.withLock {
        if (mode == "Manual") return@withLock null
        if (mode != "Gemma") {
            val result = attempt {
                withTimeout(35_000) {
                    check(nanoStatus() == FeatureStatus.AVAILABLE)
                    val request = generateContentRequest(ImagePart(photo), TextPart(prompt)) {
                        temperature = 0.1f
                        maxOutputTokens = 900
                    }
                    val response = nano.generateContent(request)
                    parseObservation(response.candidates.first().text.orEmpty()) to "Gemini Nano"
                }
            }
            if (result != null) return@withLock result
        }
        if (mode == "Gemini Nano" || !installed || !supported) return@withLock null
        val memory = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        val power = context.getSystemService(PowerManager::class.java)
        if (memory.lowMemory || memory.availMem < 2_700_000_000L ||
            (Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE)) {
            return@withLock null
        }
        withContext(Dispatchers.IO) {
            val bytes = ByteArrayOutputStream().also { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
            for ((backend, label) in listOf(Backend.GPU() to "GPU", Backend.CPU() to "CPU")) {
                ensureActive()
                val result = attempt {
                    Engine(EngineConfig(modelPath = file.path, backend = backend, visionBackend = backend,
                        maxNumTokens = 2048, cacheDir = context.cacheDir.path)).use { engine ->
                        engine.initialize()
                        ensureActive()
                        engine.createConversation().use { conversation ->
                            val output = StringBuilder()
                            withTimeout(90_000) {
                                conversation.sendMessageAsync(Contents.of(Content.ImageBytes(bytes), Content.Text(prompt)))
                                    .collect { message ->
                                        message.contents.contents.filterIsInstance<Content.Text>().forEach { output.append(it.text) }
                                        require(output.length <= 12_000)
                                    }
                            }
                            parseObservation(output.toString()) to "Gemma 4 E2B · $label"
                        }
                    }
                }
                if (result != null) return@withContext result
            }
            null
        }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
        null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

    companion object {
        private val modelLock = Mutex()
        private val provisionLock = Mutex()
    }
}
