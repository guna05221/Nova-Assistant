package com.guna.nova

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloadable offline English voice pack. Model files remain in app-private
 * storage and are never bundled into Nova's APK.
 */
object KokoroVoicePackManager {
    const val MODEL_NAME = "Kokoro English v0.19"
    private const val MODEL_DIR = "kokoro-en-v0_19"
    private const val ARCHIVE = "kokoro-en-v0_19.tar.bz2"
    private const val URL_MODEL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-en-v0_19.tar.bz2"

    data class State(
        val status: String = "Kokoro voice pack not installed",
        val progress: Float = 0f,
        val downloading: Boolean = false,
        val ready: Boolean = false
    )

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    @Volatile private var tts: OfflineTts? = null
    @Volatile private var ttsDirectory: String? = null

    fun directory(context: Context) = File(File(context.filesDir, "models"), MODEL_DIR)

    fun isInstalled(context: Context): Boolean {
        val dir = directory(context)
        return File(dir, "model.onnx").isFile &&
            File(dir, "voices.bin").isFile && File(dir, "tokens.txt").isFile && File(dir, "espeak-ng-data").isDirectory
    }

    fun download(context: Context) {
        if (mutableState.value.downloading) return
        scope.launch {
            try {
                mutableState.value = State("Downloading $MODEL_NAME…", 0f, true, false)
                val dir = downloadAndExtract(context.applicationContext)
                mutableState.value = State("Loading offline voice engine…", 0.99f, true, false)
                load(context.applicationContext, dir)
                mutableState.value = State("$MODEL_NAME ready · offline speech", 1f, false, true)
            } catch (t: Throwable) {
                mutableState.value = State("Voice pack setup failed: ${t.message ?: t.javaClass.simpleName}", 0f, false, false)
            }
        }
    }

    suspend fun loadIfInstalled(context: Context): Boolean {
        if (!isInstalled(context)) return false
        return try {
            load(context.applicationContext, directory(context))
            mutableState.value = State("$MODEL_NAME loaded · offline", 1f, false, true)
            true
        } catch (t: Throwable) {
            mutableState.value = State("Voice model load failed: ${t.message ?: t.javaClass.simpleName}", 0f, false, false)
            false
        }
    }

    private suspend fun load(context: Context, dir: File) = mutex.withLock {
        if (tts != null && ttsDirectory == dir.absolutePath) return@withLock
        withContext(Dispatchers.Default) {
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = File(dir, "model.onnx").absolutePath,
                        voices = File(dir, "voices.bin").absolutePath,
                        tokens = File(dir, "tokens.txt").absolutePath,
                        dataDir = File(dir, "espeak-ng-data").absolutePath
                    ),
                    numThreads = 3,
                    provider = "cpu"
                )
            )
            val created = OfflineTts(config = config)
            tts?.release()
            tts = created
            ttsDirectory = dir.absolutePath
        }
    }

    suspend fun speak(text: String, speakerId: Int = 7, speed: Float = 1f): Boolean =
        withContext(Dispatchers.Default) {
            val engine = tts ?: return@withContext false
            val audio = engine.generate(text.take(1200), sid = speakerId, speed = speed)
            if (audio.samples.isEmpty() || audio.sampleRate <= 0) return@withContext false
            val minBuffer = AudioTrack.getMinBufferSize(
                audio.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT
            )
            if (minBuffer <= 0) return@withContext false
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(audio.sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer, audio.samples.size * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                track.setVolume(1.0f)
                track.play()
                var offset = 0
                while (offset < audio.samples.size) {
                    val written = track.write(
                        audio.samples, offset, audio.samples.size - offset,
                        AudioTrack.WRITE_BLOCKING
                    )
                    if (written <= 0) return@withContext false
                    offset += written
                }
                track.stop()
                true
            } finally {
                track.release()
            }
        }

    private suspend fun downloadAndExtract(context: Context): File = withContext(Dispatchers.IO) {
        val root = File(context.filesDir, "models")
        if (!root.exists() && !root.mkdirs()) error("Cannot create private model folder")
        val target = directory(context)
        if (isInstalled(context)) return@withContext target
        val archive = File(root, "$ARCHIVE.part")
        val connection = (URL(URL_MODEL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30000
            readTimeout = 120000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Nova-Android-TTS/1.0")
        }
        try {
            connection.connect()
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                error("Voice server returned HTTP ${connection.responseCode}")
            }
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                FileOutputStream(archive).use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    var count = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        count += n
                        if (total > 0) mutableState.value = mutableState.value.copy(
                            status = "Downloading Kokoro voice pack… ${(count * 100 / total).toInt()}%",
                            progress = (count.toDouble() / total).toFloat().coerceIn(0f, 1f)
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            archive.delete()
            throw t
        } finally {
            connection.disconnect()
        }
        if (!archive.isFile || archive.length() < 1_000_000L) error("Voice archive is incomplete")
        val staging = File(root, "$MODEL_DIR.extracting")
        staging.deleteRecursively()
        if (!staging.mkdirs()) error("Cannot create voice extraction folder")
        try {
            TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive)))).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val name = entry.name
                    if (name.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(name) ||
                        entry.isSymbolicLink || entry.isLink) error("Unsafe voice archive entry")
                    val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
                    if (parts.any { it == ".." }) error("Unsafe voice archive path")
                    if (parts.isEmpty()) continue
                    val rootPath = staging.canonicalFile.toPath()
                    val output = rootPath.resolve(parts.joinToString(File.separator)).normalize().toFile()
                    if (!output.canonicalFile.toPath().startsWith(rootPath)) error("Unsafe voice archive path")
                    if (entry.isDirectory) {
                        if (!output.exists() && !output.mkdirs()) error("Cannot create voice directory")
                    } else {
                        output.parentFile?.mkdirs()
                        FileOutputStream(output).use { tar.copyTo(it) }
                    }
                }
            }
            val modelRoot = if (File(staging, "model.onnx").isFile) staging
                else staging.walkTopDown().firstOrNull { it.isDirectory && File(it, "model.onnx").isFile }
                    ?: error("Kokoro model file missing")
            listOf("model.onnx", "voices.bin", "tokens.txt").forEach {
                if (!File(modelRoot, it).isFile) error("Missing voice file: $it")
            }
            val prepared = File(root, "$MODEL_DIR.ready")
            prepared.deleteRecursively()
            modelRoot.copyRecursively(prepared, overwrite = true)
            if (!File(prepared, "espeak-ng-data").isDirectory) error("Missing Kokoro phonemizer data")
            target.deleteRecursively()
            if (!prepared.renameTo(target)) error("Could not install Kokoro voice pack")
        } finally {
            staging.deleteRecursively()
            File(root, "$ARCHIVE.part").delete()
            File(root, "$MODEL_DIR.ready").deleteRecursively()
        }
        target
    }

    fun release() {
        tts?.release()
        tts = null
        ttsDirectory = null
    }
}
