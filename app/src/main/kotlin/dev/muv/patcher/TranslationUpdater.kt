package dev.muv.patcher

import android.os.ParcelFileDescriptor
import dev.muv.patcher.core.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class TranslationSource(val id: String, val label: String) {
    YAKU("yaku", "Yaku 翻译站"),
    GITHUB("github", "GitHub 上游（含镜像）");

    companion object {
        fun fromId(id: String?): TranslationSource = values().firstOrNull { it.id == id } ?: YAKU
    }
}

/** 远端清单（归一化后的结构）。 */
data class RemoteManifest(
    val contentHash: String,
    val names: String,
    val static: String,
    val scenes: Map<String, String>,
)

/** 本地清单（MuvluvMod 的 manifest/zh_Hans.json 结构）。 */
data class LocalManifest(
    val contentHash: String?,
    val names: String?,
    val static: String?,
    val scenes: Map<String, String>,
)

/** 从所选翻译源增量拉取，并通过 Shizuku UserService 写入游戏私有目录。 */
object TranslationUpdater {
    const val TARGET =
        "/storage/emulated/0/Android/data/jp.co.fanzagames.muvluv_ggx_app/files/MelonLoader/" +
            "UserData/MuvluvMod/local-translation"

    private const val YAKU_API = "https://yaku.ntr.best/api/projects/muvluvgg"

    /** GitHub 源的多个镜像，依次尝试，命中后本次会话优先复用。 */
    private val GITHUB_BASES = listOf(
        "https://fastly.jsdelivr.net/gh/Chaojie114/mlgg-translation@main/translation/",
        "https://raw.githubusercontent.com/Chaojie114/mlgg-translation/main/translation/",
        "https://gh-proxy.com/https://raw.githubusercontent.com/Chaojie114/mlgg-translation/main/translation/",
    )

    @Volatile
    private var activeBase: String? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private const val PARALLELISM = 6

    val activeSourceName: String
        get() = activeBase?.substringAfter("//")?.substringBefore("/") ?: "未连接"

    data class Entry(val key: String, val localPath: String, val label: String)

    data class Plan(
        val source: TranslationSource,
        val entries: List<Entry>,
        val manifestJson: String,
        val remoteHash: String,
        val localHash: String?,
        val remoteScenes: Int,
        val warnings: List<String> = emptyList(),
    ) {
        val isEmpty: Boolean get() = entries.isEmpty()
    }

    fun readLocalManifest(fs: IRemoteFs): LocalManifest? {
        val text = runCatching { fs.readText("$TARGET/manifest/zh_Hans.json") }.getOrNull()
        if (text.isNullOrBlank()) return null
        val obj = runCatching {
            @Suppress("UNCHECKED_CAST")
            Json.parse(text) as? Map<String, Any?>
        }.getOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        val scenes = (obj["scenes"] as? Map<String, Any?>)
            ?.mapNotNull { (id, hash) -> if (hash is String) id to hash else null }
            ?.toMap() ?: emptyMap()
        return LocalManifest(
            contentHash = obj["hash"] as? String,
            names = obj["names"] as? String,
            static = obj["static"] as? String,
            scenes = scenes,
        )
    }

    fun buildPlan(
        fs: IRemoteFs,
        source: TranslationSource,
        onStage: (String) -> Unit = {},
    ): Plan {
        onStage("读取本地清单")
        val local = readLocalManifest(fs)
        onStage("下载远端清单")
        val remote = fetchRemoteManifest(source)

        val entries = ArrayList<Entry>()
        val warnings = ArrayList<String>()

        if (local == null || local.names != remote.names) {
            val valid = runCatching { isNamesPayload(fetchFile(source, "names")) }.getOrDefault(false)
            if (valid) {
                entries += Entry("names", "names/zh_Hans.json", "人名")
            } else {
                warnings += "上游 names 文件格式异常，已跳过人名更新"
            }
        }
        if (local == null || local.static != remote.static) {
            entries += Entry("static", "static/zh_Hans.json", "数据表")
        }
        for ((id, hash) in remote.scenes) {
            if (local?.scenes?.get(id) != hash) {
                entries += Entry("scenes/$id", "scenes/$id/zh_Hans.json", "剧情 $id")
            }
        }

        return Plan(
            source = source,
            entries = entries,
            manifestJson = buildManifestJson(remote),
            remoteHash = remote.contentHash,
            localHash = local?.contentHash,
            remoteScenes = remote.scenes.size,
            warnings = warnings,
        )
    }

    suspend fun apply(plan: Plan, fs: IRemoteFs, onProgress: (Int, Int, String) -> Unit) {
        val total = plan.entries.size + 1
        val counter = AtomicInteger(0)
        // Yaku 对高并发会返回 503，降到 2 路；GitHub 镜像可以跑到 6 路
        val parallelism = if (plan.source == TranslationSource.YAKU) 2 else PARALLELISM
        val semaphore = Semaphore(parallelism)

        coroutineScope {
            plan.entries.map { entry ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val data = fetchFile(plan.source, entry.key)
                        validate(entry.key, data)
                        writeFile(fs, entry.localPath, data)
                        onProgress(counter.incrementAndGet(), total, entry.label)
                    }
                }
            }.awaitAll()
        }

        // 清单最后写入：中途失败时下次仍会重新补齐缺失文件
        writeFile(fs, "manifest/zh_Hans.json", plan.manifestJson.toByteArray(Charsets.UTF_8))
        onProgress(counter.incrementAndGet(), total, "清单")
    }

    private fun fetchRemoteManifest(source: TranslationSource): RemoteManifest {
        val text = String(fetchUrl(source, "manifest"), Charsets.UTF_8)
        val obj = runCatching {
            @Suppress("UNCHECKED_CAST")
            Json.parse(text) as? Map<String, Any?>
        }.getOrNull() ?: throw IOException("远端清单格式无效")

        return when (source) {
            TranslationSource.GITHUB -> {
                @Suppress("UNCHECKED_CAST")
                val scenes = (obj["scenes"] as? Map<String, Any?>)
                    ?.mapNotNull { (id, hash) -> if (hash is String) id to hash else null }
                    ?.toMap() ?: emptyMap()
                val names = obj["names"] as? String ?: throw IOException("远端清单缺少 names")
                val static = obj["static"] as? String ?: throw IOException("远端清单缺少 static")
                RemoteManifest(
                    contentHash = obj["hash"] as? String ?: computeContentHash(names, static, scenes),
                    names = names,
                    static = static,
                    scenes = scenes,
                )
            }
            TranslationSource.YAKU -> {
                val scenes = LinkedHashMap<String, String>()
                var names: String? = null
                var static: String? = null
                for ((key, value) in obj) {
                    if (value !is String) continue
                    when {
                        key == "names" -> names = value
                        key == "static" -> static = value
                        key.startsWith("scenes/") -> scenes[key.removePrefix("scenes/")] = value
                    }
                }
                if (names == null || static == null) throw IOException("Yaku 清单缺少 names/static")
                RemoteManifest(
                    contentHash = computeContentHash(names, static, scenes),
                    names = names,
                    static = static,
                    scenes = scenes,
                )
            }
        }
    }

    private fun fetchFile(source: TranslationSource, key: String): ByteArray = fetchUrl(source, key)

    private fun fetchUrl(source: TranslationSource, key: String): ByteArray {
        val candidates = when (source) {
            TranslationSource.YAKU -> listOf(yakuUrl(key))
            TranslationSource.GITHUB -> {
                val relative = githubPath(key)
                val order = activeBase?.let { hit -> listOf(hit) + GITHUB_BASES.filter { it != hit } }
                    ?: GITHUB_BASES
                order.map { it + relative }
            }
        }
        var lastError: Exception? = null
        for (url in candidates) {
            try {
                val data = request(url)
                if (source == TranslationSource.GITHUB) {
                    activeBase = url.removeSuffix(githubPath(key))
                }
                return data
            } catch (e: Exception) {
                lastError = e
            }
        }
        val detail = lastError?.message ?: "未知错误"
        throw IOException("无法连接翻译源（$detail，已尝试 ${candidates.size} 个地址）", lastError)
    }

    private fun yakuUrl(key: String): String = when {
        key == "manifest" -> "$YAKU_API/manifest/zh-Hans"
        key == "names" -> "$YAKU_API/files/zh-Hans/names.json"
        key == "static" -> "$YAKU_API/files/zh-Hans/static.json"
        key.startsWith("scenes/") -> "$YAKU_API/files/zh-Hans/scenes/${key.removePrefix("scenes/")}.json"
        else -> throw IllegalArgumentException("未知资源：$key")
    }

    private fun githubPath(key: String): String = when {
        key == "manifest" -> "manifest/zh_Hans.json"
        key == "names" -> "names/zh_Hans.json"
        key == "static" -> "static/zh_Hans.json"
        key.startsWith("scenes/") -> "scenes/${key.removePrefix("scenes/")}/zh_Hans.json"
        else -> throw IllegalArgumentException("未知资源：$key")
    }

    private fun request(url: String): ByteArray {
        val attempts = 5
        var lastError: IOException? = null
        for (attempt in 0 until attempts) {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "MuvPatcher")
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        return response.body?.bytes() ?: throw IOException("空响应：$url")
                    }
                    val error = IOException("HTTP ${response.code}：$url")
                    if (response.code != 429 && response.code < 500) throw error
                    lastError = error
                }
            } catch (e: IOException) {
                lastError = e
                if (e.message?.startsWith("HTTP ") == true &&
                    e.message?.startsWith("HTTP 5") != true &&
                    e.message?.startsWith("HTTP 429") != true
                ) {
                    throw e
                }
            }
            if (attempt < attempts - 1) Thread.sleep(400L * (attempt + 1))
        }
        throw lastError ?: IOException("请求失败：$url")
    }

    private fun writeFile(fs: IRemoteFs, localPath: String, data: ByteArray) {
        ParcelFileDescriptor.AutoCloseOutputStream(fs.openWrite("$TARGET/$localPath")).use {
            it.write(data)
        }
    }

    private fun isNamesPayload(data: ByteArray): Boolean {
        @Suppress("UNCHECKED_CAST")
        val obj = runCatching { Json.parse(String(data, Charsets.UTF_8)) as? Map<String, Any?> }
            .getOrNull() ?: return false
        return obj.containsKey("speakerNames") && obj.containsKey("teamNames")
    }

    /** 写盘前校验文件结构，避免把上游的错误文件覆盖到本地。 */
    private fun validate(key: String, data: ByteArray) {
        @Suppress("UNCHECKED_CAST")
        val obj = runCatching { Json.parse(String(data, Charsets.UTF_8)) as? Map<String, Any?> }
            .getOrNull() ?: throw IOException("上游文件不是合法 JSON：$key")
        when {
            key == "names" && !isNamesPayload(data) ->
                throw IOException("上游 names 文件格式异常（缺少 speakerNames/teamNames）")
            key == "static" && obj.containsKey("speakerNames") ->
                throw IOException("上游 static 文件格式异常（内容疑似 names）")
        }
    }

    private fun buildManifestJson(remote: RemoteManifest): String {
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"hash\": \"").append(remote.contentHash).append("\",\n")
        builder.append("  \"names\": \"").append(remote.names).append("\",\n")
        builder.append("  \"static\": \"").append(remote.static).append("\",\n")
        builder.append("  \"scenes\": {\n")
        val scenes = remote.scenes.entries.sortedBy { it.key }
        scenes.forEachIndexed { index, (id, hash) ->
            builder.append("    \"").append(id).append("\": \"").append(hash).append("\"")
            builder.append(if (index == scenes.lastIndex) "\n" else ",\n")
        }
        builder.append("  }\n")
        builder.append("}\n")
        return builder.toString()
    }

    private fun computeContentHash(names: String, static: String, scenes: Map<String, String>): String {
        val items = ArrayList<String>()
        items += "names=$names"
        items += "static=$static"
        scenes.forEach { (id, hash) -> items += "scenes/$id=$hash" }
        items.sort()
        val digest = MessageDigest.getInstance("MD5")
        items.forEach {
            digest.update(it.toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
