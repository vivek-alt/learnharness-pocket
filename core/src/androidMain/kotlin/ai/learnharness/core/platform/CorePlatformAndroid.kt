package ai.learnharness.core.platform

import ai.learnharness.core.agent.prompts.PromptAssets
import ai.learnharness.core.agent.prompts.PromptSegment
import ai.learnharness.core.agent.tools.FileSystem
import ai.learnharness.core.agent.tools.Files
import ai.learnharness.core.agent.tools.FsEntry
import ai.learnharness.core.agent.tools.FsStat
import ai.learnharness.core.net.HttpGet
import ai.learnharness.core.net.HttpJsonGet
import ai.learnharness.core.net.HttpSseResult
import ai.learnharness.core.net.HttpJsonResponse
import ai.learnharness.core.net.Net
import ai.learnharness.core.net.StreamingHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.Files as NioFiles

/**
 * Android platform wiring: the bundled prompt assets, a java.nio
 * `FileSystem`, and an `HttpURLConnection` SSE client. Call [CorePlatform.install]
 * once at app startup. (minSdk 26 → java.nio.file is available.)
 */
object CorePlatformAndroid {
    fun install() {
        PromptAssets.segments = PromptLoaderAndroid.load()
        Files.install(JavaFileSystemAndroid())
        Net.install(UrlConnectionStreamingHttpAndroid())
        HttpGet.install(UrlConnectionHttpJsonAndroid())
    }
}

object PromptLoaderAndroid {
    private val SEGMENT_PATHS = listOf(
        "system-prompt.md",
        "prober/10-probe-doctrine.md",
        "teacher/05-method.md",
        "teacher/10-planning.md",
        "teacher/20-teaching.md",
        "teacher/28-predictions.md",
        "teacher/30-question-principles.md",
        "teacher/40-jobs.md",
        "teacher/50-demos.md",
        "teacher/55-images.md",
        "practice/00-base.md",
        "practice/10-doctrine.md",
        "shared/10-voice.md",
        "shared/15-accuracy.md",
        "shared/16-mental-model.md",
        "shared/20-question-tools.md",
        "shared/25-confidence.md",
        "shared/30-learner-files.md",
        "shared/35-side-conversations.md",
        "shared/40-formatting.md",
        "side-chat/00-base.md",
        "side-chat/90-style.md",
    )

    fun load(): List<PromptSegment> = SEGMENT_PATHS.mapNotNull { path ->
        val text = read("prompts/$path") ?: return@mapNotNull null
        val shared = path == "system-prompt.md" || path.startsWith("shared/")
        PromptSegment(path = path, text = text, shared = shared)
    }

    private fun read(resource: String): String? =
        PromptLoaderAndroid::class.java.classLoader
            ?.getResourceAsStream(resource)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
}

class JavaFileSystemAndroid : FileSystem {
    override suspend fun readText(path: String): String =
        withContext(Dispatchers.IO) { NioFiles.readAllBytes(Paths.get(path)).toString(Charsets.UTF_8) }

    override suspend fun readBytes(path: String): ByteArray =
        withContext(Dispatchers.IO) { NioFiles.readAllBytes(Paths.get(path)) }

    override suspend fun exists(path: String): Boolean =
        withContext(Dispatchers.IO) { NioFiles.exists(Paths.get(path)) }

    override suspend fun isDirectory(path: String): Boolean =
        withContext(Dispatchers.IO) { NioFiles.isDirectory(Paths.get(path)) }

    override suspend fun list(path: String): List<FsEntry> = withContext(Dispatchers.IO) {
        NioFiles.list(Paths.get(path)).use { stream ->
            stream.map { child: Path ->
                FsEntry(
                    name = child.fileName.toString(),
                    path = child.toString(),
                    isDirectory = NioFiles.isDirectory(child),
                )
            }.toList()
        }
    }

    override suspend fun stat(path: String): FsStat? = withContext(Dispatchers.IO) {
        val p = Paths.get(path)
        if (!NioFiles.exists(p)) null else FsStat(size = NioFiles.size(p), isDirectory = NioFiles.isDirectory(p))
    }

    override suspend fun realPath(path: String): String =
        withContext(Dispatchers.IO) { Paths.get(path).toRealPath().toString() }
}

/**
 * The catalog GET: one bounded request, gzip negotiated, body read whole. Kept
 * separate from the SSE client because a catalog fetch is not a stream and the
 * two have opposite timeout shapes.
 */
class UrlConnectionHttpJsonAndroid : HttpJsonGet {
    override suspend fun get(url: String, headers: Map<String, String>): HttpJsonResponse =
        withContext(Dispatchers.IO) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
                connectTimeout = 20_000
                readTimeout = 90_000
            }
            try {
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                HttpJsonResponse(status, body)
            } finally {
                connection.disconnect()
            }
        }
}

class UrlConnectionStreamingHttpAndroid : StreamingHttpClient {
    /**
     * The refusal path: a non-2xx answer is read WHOLE and handed back, because
     * providers put the actionable sentence there ("model not found", "invalid
     * api key") and it never arrives as an SSE `data:` line.
     */
    override suspend fun postSseResult(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        onData: suspend (data: String) -> Unit,
    ): HttpSseResult = withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
            connectTimeout = 60_000
            readTimeout = 600_000
        }
        try {
            connection.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status in 200..299) {
                connection.inputStream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith("data:")) onData(line.removePrefix("data:").trimStart())
                    }
                }
                HttpSseResult(status)
            } else {
                val body = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                HttpSseResult(status, body.take(2_000))
            }
        } finally {
            connection.disconnect()
        }
    }

    override suspend fun postSse(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        onData: suspend (data: String) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
            connectTimeout = 60_000
            readTimeout = 600_000
        }
        try {
            connection.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data:")) {
                        onData(line.removePrefix("data:").trimStart())
                    }
                }
            }
            status
        } finally {
            connection.disconnect()
        }
    }
}
