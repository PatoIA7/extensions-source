package eu.kanade.tachiyomi.extension.all.teledrive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.widget.Toast
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.call
import keiyoushi.network.fetch
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import okhttp3.CacheControl
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ForwardingSource
import okio.buffer
import java.io.File
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.zip.ZipFile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Source
abstract class TeleDrive :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    private val catalogStore by lazy {
        CatalogStore(applicationContext.filesDir.resolve("teledrive_index_$id.json"))
    }

    private val archiveCacheDir by lazy {
        applicationContext.cacheDir.resolve(ARCHIVE_CACHE_DIR).apply { mkdirs() }
    }

    private val syncMutex = Mutex()
    private val indexGeneration = AtomicLong(0L)
    private var lastSyncAt: Instant? = null
    private val telegramSemaphore = Semaphore(MAX_CONCURRENT_TELEGRAM_REQUESTS, true)
    private val filePathCache = object : LinkedHashMap<String, CachedFilePath>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedFilePath>?): Boolean = size > MAX_CACHED_FILE_PATHS
    }

    override val imageFetch: Fetch get() = Fetch.NONE

    private val apiHost: String
        get() = baseUrl.toHttpUrl().host

    private val botToken: String
        get() = preferences.getString(PREF_BOT_TOKEN, "")?.trim().orEmpty()

    private val rootFolder: String
        get() = preferences.getString(PREF_ROOT_FOLDER, DEFAULT_ROOT_FOLDER)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_ROOT_FOLDER

    private val configuredChannelId: Long?
        get() = preferences.getString(PREF_CHANNEL_ID, "")?.trim()?.toLongOrNull()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = dispatcher(
        Dispatcher().apply {
            maxRequests = MAX_CONCURRENT_TELEGRAM_REQUESTS * 2
            maxRequestsPerHost = MAX_CONCURRENT_TELEGRAM_REQUESTS
        },
    )
        .addInterceptor(::teledriveInterceptor)
        .addNetworkInterceptor(::telegramConcurrencyInterceptor)

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val state = syncCatalog()
        val mangas = buildLibrary(state, rootFolder)
            .sortedWith { a, b -> NATURAL_COMPARATOR.compare(a.title, b.title) }
        return paginate(mangas, page)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val state = syncCatalog()
        val mangas = buildLibrary(state, rootFolder)
            .sortedWith(
                compareByDescending<IndexedManga> { it.updatedAtMillis }
                    .thenComparator { a, b -> NATURAL_COMPARATOR.compare(a.title, b.title) },
            )
        return paginate(mangas, page)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val state = syncCatalog()
        val needle = query.trim().lowercase()
        val mangas = buildLibrary(state, rootFolder)
            .filter { needle.isEmpty() || it.title.lowercase().contains(needle) }
            .sortedWith { a, b -> NATURAL_COMPARATOR.compare(a.title, b.title) }
        return paginate(mangas, page)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != LOCAL_HOST) return null
        val key = url.pathSegments.firstOrNull()?.let(::normalizeKey) ?: return null
        val state = syncCatalog()
        val entry = buildLibrary(state, rootFolder).firstOrNull { it.key == key } ?: return null
        return entry.toSManga(includeDetails = true)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val state = syncCatalog()
        val entry = buildLibrary(state, rootFolder).firstOrNull { it.key == manga.url }
            ?: return SMangaUpdate(manga, if (fetchChapters) emptyList() else chapters)

        val updatedManga = if (fetchDetails) entry.toSManga(includeDetails = true) else manga
        val updatedChapters = if (fetchChapters) {
            entry.chapters
                .asReversed()
                .map { chapter ->
                    SChapter(
                        url = chapter.key,
                        name = chapter.name,
                        dateUpload = chapter.updatedAtMillis,
                    )
                }
        } else {
            chapters
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val state = catalogStore.load()
        val mangaKey = chapter.url.substringBefore('/')
        val indexedManga = buildLibrary(state, rootFolder).firstOrNull { it.key == mangaKey } ?: return emptyList()
        val indexedChapter = indexedManga.chapters.firstOrNull { it.key == chapter.url } ?: return emptyList()

        val archiveFile = indexedChapter.archiveFile
        if (archiveFile != null) {
            val fileUniqueId = archiveFile.fileUniqueId ?: archiveFile.telegramFileId
            val cachedZip = downloadArchiveIfNeeded(archiveFile.telegramFileId, fileUniqueId)
            val entries = ZipFile(cachedZip).use { zip ->
                zip.entries().asSequence()
                    .filter { entry ->
                        if (entry.isDirectory) return@filter false
                        val name = entry.name
                        val segments = name.split('/')
                        if (segments.any { it == "__MACOSX" || it.startsWith('.') }) return@filter false
                        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
                    }
                    .map { it.name }
                    .sortedWith(NATURAL_COMPARATOR)
                    .toList()
            }
            return entries.mapIndexed { index, entryName ->
                Page(index, imageUrl = archivePageUrl(fileUniqueId, entryName))
            }
        }

        return indexedChapter.pages.mapIndexed { index, file ->
            Page(index, imageUrl = fileUrl(file.telegramFileId))
        }
    }

    override fun getImageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .build()

    override fun getMangaUrl(manga: SManga): String = HttpUrl.Builder()
        .scheme("https")
        .host(LOCAL_HOST)
        .addPathSegment(manga.url)
        .build()
        .toString()

    override fun getChapterUrl(chapter: SChapter): String = HttpUrl.Builder()
        .scheme("https")
        .host(LOCAL_HOST)
        .addPathSegments(chapter.url)
        .build()
        .toString()

    private suspend fun syncCatalog(): CatalogState = syncMutex.withLock {
        val generation = indexGeneration.load()
        val token = botToken
        if (token.isEmpty()) {
            throw IOException("Set your Telegram Bot Token in TeleDrive extension settings")
        }

        val state = catalogStore.load()
        val now = Clock.System.now()
        val previousSync = lastSyncAt
        if (previousSync != null && now - previousSync < SYNC_COOLDOWN && state.pendingFoldersFileId == null) {
            return@withLock state
        }

        val channelFilter = configuredChannelId
        var pendingFoldersUpdateId = -1L
        var changed = false

        while (true) {
            val url = botApiUrl(token, "getUpdates").newBuilder()
                .apply {
                    state.lastUpdateId?.let { addQueryParameter("offset", (it + 1L).toString()) }
                }
                .addQueryParameter("limit", GET_UPDATES_LIMIT.toString())
                .addQueryParameter("timeout", "0")
                .addQueryParameter("allowed_updates", ALLOWED_UPDATES_JSON)
                .build()

            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .fetch(Fetch.NONE)
                .build()

            val response = try {
                client.call(request, ensureSuccess = false)
            } catch (e: IOException) {
                if (changed && generation == indexGeneration.load()) {
                    catalogStore.save(state)
                }
                if (state.entries.isEmpty()) throw e
                return@withLock state
            }

            val payload = response.parseAs<TelegramResponse<List<TelegramUpdate>>>()
            if (!payload.ok) {
                if (changed && generation == indexGeneration.load()) {
                    catalogStore.save(state)
                }
                throw IOException(formatTelegramError(payload.errorCode, payload.description))
            }

            val updates = payload.result.orEmpty()
            if (updates.isEmpty()) break

            var batchMaxUpdateId = state.lastUpdateId
            for (update in updates) {
                if (batchMaxUpdateId == null || update.updateId > batchMaxUpdateId) {
                    batchMaxUpdateId = update.updateId
                }

                val post = update.post ?: continue
                if (channelFilter != null && post.chat.id != channelFilter) continue
                if (channelFilter == null && state.detectedChannelId == null) {
                    state.detectedChannelId = post.chat.id
                    changed = true
                }

                val document = post.document
                if (document != null && isFoldersManifest(document.fileName, post.caption)) {
                    if (update.updateId >= pendingFoldersUpdateId) {
                        pendingFoldersUpdateId = update.updateId
                        val manifest = try {
                            fetchFoldersManifest(token, document.fileId)
                        } catch (e: IOException) {
                            state.pendingFoldersFileId = document.fileId
                            changed = true
                            if (generation == indexGeneration.load()) {
                                catalogStore.save(state)
                            }
                            if (state.entries.isEmpty() || e.message?.startsWith(TELEGRAM_API_ERROR_PREFIX) == true) throw e
                            return@withLock state
                        }
                        applyFoldersManifest(state, manifest)
                        state.pendingFoldersFileId = null
                        changed = true
                    }
                    continue
                }

                val photo = post.photo?.lastOrNull()
                val attachmentFileId = document?.fileId ?: photo?.fileId ?: continue
                val attachmentFileUniqueId = document?.fileUniqueId ?: photo?.fileUniqueId
                val attachmentFileSize = document?.fileSize ?: photo?.fileSize

                val rawCaption = post.caption
                if (parseTdCaption(rawCaption) != null) {
                    val existing = state.entries[post.messageId]
                    if (existing == null || post.effectiveTimestamp >= existing.messageTimestamp) {
                        state.entries[post.messageId] = StoredEntry(
                            messageId = post.messageId,
                            chatId = post.chat.id,
                            telegramFileId = attachmentFileId,
                            messageTimestamp = post.effectiveTimestamp,
                            caption = rawCaption!!,
                            fileUniqueId = attachmentFileUniqueId,
                            fileSize = attachmentFileSize,
                        )
                        changed = true
                    }
                } else if (state.entries.containsKey(post.messageId)) {
                    val existing = state.entries[post.messageId]!!
                    if (post.effectiveTimestamp >= existing.messageTimestamp) {
                        state.entries.remove(post.messageId)
                        changed = true
                    }
                }
            }

            if (batchMaxUpdateId != state.lastUpdateId) {
                state.lastUpdateId = batchMaxUpdateId
                changed = true
            }

            if (updates.size < GET_UPDATES_LIMIT) break
        }

        val foldersFileId = state.pendingFoldersFileId
        if (foldersFileId != null) {
            val manifest = try {
                fetchFoldersManifest(token, foldersFileId)
            } catch (e: IOException) {
                if (changed && generation == indexGeneration.load()) {
                    catalogStore.save(state)
                }
                if (state.entries.isEmpty() || e.message?.startsWith(TELEGRAM_API_ERROR_PREFIX) == true) throw e
                return@withLock state
            }
            applyFoldersManifest(state, manifest)
            state.pendingFoldersFileId = null
            changed = true
        }

        if (changed && generation == indexGeneration.load()) {
            catalogStore.save(state)
        }

        if (generation == indexGeneration.load()) {
            lastSyncAt = Clock.System.now()
        }

        state
    }

    private suspend fun fetchFoldersManifest(token: String, fileId: String): FoldersManifest {
        val getFileRequest = Request.Builder()
            .url(botApiUrl(token, "getFile").newBuilder().addQueryParameter("file_id", fileId).build())
            .cacheControl(CacheControl.FORCE_NETWORK)
            .fetch(Fetch.NONE)
            .build()

        val fileResponse = client.call(getFileRequest, ensureSuccess = false)
            .parseAs<TelegramResponse<TelegramFile>>()
        if (!fileResponse.ok) {
            throw IOException(formatTelegramError(fileResponse.errorCode, fileResponse.description))
        }
        val filePath = fileResponse.result?.filePath
            ?: throw IOException("Telegram getFile returned no file_path for $FOLDERS_FILE_NAME")

        val downloadRequest = Request.Builder()
            .url(telegramFileUrl(token, filePath))
            .cacheControl(CacheControl.FORCE_NETWORK)
            .fetch(Fetch.NONE)
            .build()

        return client.call(downloadRequest, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to download $FOLDERS_FILE_NAME (HTTP ${response.code})")
            }
            response.parseAs<FoldersManifest>()
        }
    }

    private suspend fun downloadArchiveIfNeeded(fileId: String, fileUniqueId: String): File {
        val target = File(archiveCacheDir, "$fileUniqueId.zip")
        if (target.isFile && target.length() > 0L) return target

        val token = botToken
        if (token.isEmpty()) {
            throw IOException("Set your Telegram Bot Token in TeleDrive extension settings")
        }

        val getFileRequest = Request.Builder()
            .url(botApiUrl(token, "getFile").newBuilder().addQueryParameter("file_id", fileId).build())
            .cacheControl(CacheControl.FORCE_NETWORK)
            .fetch(Fetch.NONE)
            .build()

        val fileResponse = client.call(getFileRequest, ensureSuccess = false)
            .parseAs<TelegramResponse<TelegramFile>>()
        if (!fileResponse.ok) {
            throw IOException(formatTelegramError(fileResponse.errorCode, fileResponse.description))
        }
        val filePath = fileResponse.result?.filePath
            ?: throw IOException("Telegram getFile returned no file_path for archive")

        val downloadRequest = Request.Builder()
            .url(telegramFileUrl(token, filePath))
            .cacheControl(CacheControl.FORCE_NETWORK)
            .fetch(Fetch.NONE)
            .build()

        val tmp = File(archiveCacheDir, "$fileUniqueId.zip.tmp")
        client.call(downloadRequest, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to download archive (HTTP ${response.code})")
            }
            response.body.byteStream().use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("Failed to cache TeleDrive archive")
            }
        }
        return target
    }

    private fun teledriveInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url

        if (url.host == ARCHIVE_HOST && url.pathSegments.size == 2) {
            return serveArchiveEntry(request, url.pathSegments[0], url.pathSegments[1])
        }

        if (url.host != LOCAL_HOST || url.pathSegments.size != 2 || url.pathSegments[0] != "file") {
            return chain.proceed(request)
        }

        val token = botToken
        if (token.isEmpty()) {
            throw IOException("Set your Telegram Bot Token in TeleDrive extension settings")
        }

        val fileId = url.pathSegments[1]
        val cached = getCachedFilePath(fileId)
        val filePath = cached ?: fetchFilePath(chain, token, fileId)

        val response = chain.proceed(
            request.newBuilder()
                .url(telegramFileUrl(token, filePath))
                .build(),
        )

        if (cached != null && response.code in STALE_FILE_CODES) {
            response.close()
            evictCachedFilePath(fileId)
            val refreshedPath = fetchFilePath(chain, token, fileId)
            return chain.proceed(
                request.newBuilder()
                    .url(telegramFileUrl(token, refreshedPath))
                    .build(),
            )
        }

        return response
    }

    private fun serveArchiveEntry(request: Request, fileUniqueId: String, entryName: String): Response {
        val archiveFile = File(archiveCacheDir, "$fileUniqueId.zip")
        if (!archiveFile.isFile) {
            throw IOException("Cached archive not found for $fileUniqueId")
        }
        val bytes = ZipFile(archiveFile).use { zip ->
            val entry = zip.getEntry(entryName)
                ?: throw IOException("Entry not found in archive: $entryName")
            zip.getInputStream(entry).use { it.readBytes() }
        }
        val contentType = imageContentType(entryName)
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", contentType)
            .body(bytes.toResponseBody(contentType.toMediaType()))
            .build()
    }

    private fun imageContentType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "avif" -> "image/avif"
        "gif" -> "image/gif"
        else -> "application/octet-stream"
    }

    private fun fetchFilePath(chain: Interceptor.Chain, token: String, fileId: String): String {
        val request = Request.Builder()
            .url(botApiUrl(token, "getFile").newBuilder().addQueryParameter("file_id", fileId).build())
            .cacheControl(CacheControl.FORCE_NETWORK)
            .fetch(Fetch.NONE)
            .build()

        val response = chain.proceed(request)
        val httpCode = response.code
        val payload = response.parseAs<TelegramResponse<TelegramFile>>()
        if (!payload.ok) {
            if (httpCode == HTTP_BAD_REQUEST || payload.errorCode == HTTP_BAD_REQUEST) {
                evictCachedFilePath(fileId)
                catalogStore.removeFileId(fileId)
            }
            throw IOException(formatTelegramError(payload.errorCode, payload.description))
        }
        val path = payload.result?.filePath
            ?: throw IOException("Telegram getFile returned no file_path")

        putCachedFilePath(fileId, path)
        return path
    }

    private fun telegramConcurrencyInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != apiHost) {
            return chain.proceed(request)
        }

        try {
            telegramSemaphore.acquire()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted waiting for Telegram request slot")
        }

        val released = AtomicBoolean(false)
        val releaseOnce = {
            if (released.compareAndSet(false, true)) {
                telegramSemaphore.release()
            }
        }

        return try {
            val response = chain.proceed(request)
            val body = response.body
            val wrappedSource = object : ForwardingSource(body.source()) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        releaseOnce()
                    }
                }
            }.buffer()
            response.newBuilder()
                .body(wrappedSource.asResponseBody(body.contentType(), body.contentLength()))
                .build()
        } catch (e: Throwable) {
            releaseOnce()
            throw e
        }
    }

    private fun getCachedFilePath(fileId: String): String? = synchronized(filePathCache) {
        val entry = filePathCache[fileId] ?: return null
        if (Clock.System.now() - entry.resolvedAt > FILE_PATH_CACHE_TTL) {
            filePathCache.remove(fileId)
            return null
        }
        entry.filePath
    }

    private fun putCachedFilePath(fileId: String, filePath: String) = synchronized(filePathCache) {
        filePathCache[fileId] = CachedFilePath(filePath, Clock.System.now())
    }

    private fun evictCachedFilePath(fileId: String) = synchronized(filePathCache) {
        filePathCache.remove(fileId)
    }

    private fun clearFilePathCache() = synchronized(filePathCache) {
        filePathCache.clear()
    }

    private fun paginate(items: List<IndexedManga>, page: Int): MangasPage {
        val fromIndex = (page - 1).coerceAtLeast(0) * PAGE_SIZE
        if (fromIndex >= items.size) return MangasPage(emptyList(), false)
        val toIndex = minOf(fromIndex + PAGE_SIZE, items.size)
        return MangasPage(
            items.subList(fromIndex, toIndex).map { it.toSManga(includeDetails = false) },
            hasNextPage = toIndex < items.size,
        )
    }

    private fun IndexedManga.toSManga(includeDetails: Boolean) = SManga(
        url = key,
        title = title,
        thumbnailUrl = thumbnailFileId?.let(::fileUrl),
        description = if (includeDetails) {
            val chapterLabel = if (chapters.size == 1) "1 chapter" else "${chapters.size} chapters"
            "TeleDrive • $rootFolder/$title ($chapterLabel)"
        } else {
            null
        },
        status = SManga.Status.UNKNOWN,
    )

    private fun fileUrl(fileId: String): String = HttpUrl.Builder()
        .scheme("https")
        .host(LOCAL_HOST)
        .addPathSegment("file")
        .addPathSegment(fileId)
        .build()
        .toString()

    private fun archivePageUrl(fileUniqueId: String, entryName: String): String = HttpUrl.Builder()
        .scheme("https")
        .host(ARCHIVE_HOST)
        .addPathSegment(fileUniqueId)
        .addPathSegment(entryName)
        .build()
        .toString()

    private fun botApiUrl(token: String, method: String): HttpUrl = "$baseUrl/bot$token/$method".toHttpUrl()

    private fun telegramFileUrl(token: String, filePath: String): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment("file")
        .addPathSegment("bot$token")
        .apply {
            filePath.split('/').filter { it.isNotEmpty() }.forEach(::addPathSegment)
        }
        .build()

    private fun formatTelegramError(code: Int?, description: String?): String = buildString {
        append(TELEGRAM_API_ERROR_PREFIX)
        if (code != null) append(" $code")
        if (!description.isNullOrBlank()) append(": $description")
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_BOT_TOKEN
            title = "Bot Token"
            summary = if (botToken.isNotEmpty()) "Configured" else "Token from @BotFather"
            dialogMessage = "Enter the Telegram Bot API token obtained from @BotFather."
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setOnPreferenceChangeListener { _, newValue ->
                val value = (newValue as String).trim()
                summary = if (value.isNotEmpty()) "Configured" else "Token from @BotFather"
                clearFilePathCache()
                lastSyncAt = null
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_ROOT_FOLDER
            title = "Root Folder Name"
            setDefaultValue(DEFAULT_ROOT_FOLDER)
            summary = rootFolder
            dialogMessage = "Only index TeleDrive files whose path starts with this folder (case-insensitive)."
            setOnPreferenceChangeListener { _, newValue ->
                val value = (newValue as String).trim().ifEmpty { DEFAULT_ROOT_FOLDER }
                summary = value
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_CHANNEL_ID
            title = "Channel ID"
            val detected = catalogStore.load().detectedChannelId
            summary = channelSummary(configuredChannelId, detected)
            dialogMessage = "Optional numeric channel ID (e.g. -1001234567890). Leave blank to auto-detect."
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            }
            setOnPreferenceChangeListener { _, newValue ->
                val raw = (newValue as String).trim()
                val valid = raw.isEmpty() || raw.toLongOrNull() != null
                if (valid) {
                    summary = channelSummary(raw.toLongOrNull(), catalogStore.load().detectedChannelId)
                } else {
                    Toast.makeText(screen.context, "Enter a numeric channel ID or leave blank", Toast.LENGTH_SHORT).show()
                }
                valid
            }
        }.also(screen::addPreference)

        val deleteMangaPreference = ListPreference(screen.context).apply {
            key = PREF_DELETE_MANGA
            title = "Delete Specific Manga"
            summary = "Remove a single manga from the local index without resetting everything"
            setDefaultValue("")
        }

        fun refreshDeleteMangaEntries() {
            val mangas = buildLibrary(catalogStore.load(), rootFolder)
                .sortedWith { a, b -> NATURAL_COMPARATOR.compare(a.title, b.title) }
            deleteMangaPreference.entries = mangas.map { it.title }.toTypedArray()
            deleteMangaPreference.entryValues = mangas.map { it.key }.toTypedArray()
            deleteMangaPreference.value = ""
            deleteMangaPreference.setEnabled(mangas.isNotEmpty())
        }

        refreshDeleteMangaEntries()
        deleteMangaPreference.setOnPreferenceChangeListener { _, newValue ->
            val selectedKey = (newValue as? String).orEmpty()
            if (selectedKey.isNotEmpty()) {
                val selectedTitle = deleteMangaPreference.entries.indices
                    .firstOrNull { deleteMangaPreference.entryValues[it].toString() == selectedKey }
                    ?.let { deleteMangaPreference.entries[it].toString() }
                    ?: selectedKey
                indexGeneration.incrementAndFetch()
                if (catalogStore.removeManga(selectedKey, rootFolder)) {
                    clearFilePathCache()
                    Toast.makeText(screen.context, "Removed '$selectedTitle' from local index", Toast.LENGTH_SHORT).show()
                }
                refreshDeleteMangaEntries()
            }
            deleteMangaPreference.value = ""
            // Always return false so the preference resets to empty after acting
            false
        }
        screen.addPreference(deleteMangaPreference)

        Preference(screen.context).apply {
            key = PREF_EXPORT_INDEX
            title = "Export Local Index (Copy JSON)"
            summary = "Copy the current local index JSON to clipboard"
            setOnPreferenceClickListener {
                val json = catalogStore.exportJson()
                val clipboard = screen.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("TeleDrive Local Index", json))
                Toast.makeText(screen.context, "Local index copied to clipboard", Toast.LENGTH_SHORT).show()
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_IMPORT_INDEX
            title = "Import Local Index (Paste JSON)"
            summary = "Restore the local index from pasted JSON"
            dialogMessage = "Paste a previously exported TeleDrive local index JSON."
            setOnPreferenceChangeListener { preference, newValue ->
                val raw = (newValue as String).trim()
                val editTextPref = preference as EditTextPreference
                if (raw.isEmpty()) {
                    editTextPref.text = ""
                    Toast.makeText(screen.context, "Paste local index JSON first", Toast.LENGTH_SHORT).show()
                    return@setOnPreferenceChangeListener false
                }
                try {
                    catalogStore.importJson(raw)
                    indexGeneration.incrementAndFetch()
                    clearFilePathCache()
                    lastSyncAt = null
                    refreshDeleteMangaEntries()
                    Toast.makeText(screen.context, "Local index imported", Toast.LENGTH_SHORT).show()
                } catch (_: SerializationException) {
                    Toast.makeText(screen.context, "Invalid local index JSON", Toast.LENGTH_SHORT).show()
                } catch (_: IllegalArgumentException) {
                    Toast.makeText(screen.context, "Invalid local index JSON", Toast.LENGTH_SHORT).show()
                }
                editTextPref.text = ""
                // Always return false so raw JSON is not stored in SharedPreferences
                false
            }
        }.also(screen::addPreference)

        CheckBoxPreference(screen.context).apply {
            key = PREF_RESET_INDEX
            title = "Reset Local Index"
            summary = "Clears cached update offset and indexed catalog so new updates can be rebuilt"
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue == true) {
                    indexGeneration.incrementAndFetch()
                    catalogStore.clear()
                    clearFilePathCache()
                    lastSyncAt = null
                    refreshDeleteMangaEntries()
                    Toast.makeText(screen.context, "Local TeleDrive index cleared", Toast.LENGTH_SHORT).show()
                }
                // Always keep unchecked so it works as a repeatable action toggle
                false
            }
        }.also(screen::addPreference)
    }

    private fun channelSummary(configured: Long?, detected: Long?): String = when {
        configured != null -> configured.toString()
        detected != null -> "Auto-detect (last: $detected)"
        else -> "Auto-detect from channel posts"
    }

    private class CachedFilePath(
        val filePath: String,
        val resolvedAt: Instant,
    )

    companion object {
        private const val PREF_BOT_TOKEN = "bot_token"
        private const val PREF_ROOT_FOLDER = "root_folder"
        private const val PREF_CHANNEL_ID = "channel_id"
        private const val PREF_DELETE_MANGA = "delete_manga"
        private const val PREF_EXPORT_INDEX = "export_index"
        private const val PREF_IMPORT_INDEX = "import_index"
        private const val PREF_RESET_INDEX = "reset_index"

        private const val DEFAULT_ROOT_FOLDER = "Mangas"
        private const val LOCAL_HOST = "teledrive.local"
        private const val ARCHIVE_HOST = "teledrive.archive"
        private const val ARCHIVE_CACHE_DIR = "teledrive_archives"
        private const val ALLOWED_UPDATES_JSON = """["channel_post","edited_channel_post"]"""
        private const val TELEGRAM_API_ERROR_PREFIX = "Telegram API error"

        private const val GET_UPDATES_LIMIT = 100
        private const val PAGE_SIZE = 30
        private const val MAX_CONCURRENT_TELEGRAM_REQUESTS = 3
        private const val MAX_CACHED_FILE_PATHS = 256
        private val FILE_PATH_CACHE_TTL = 45.minutes
        private val SYNC_COOLDOWN = 10.seconds

        private const val HTTP_BAD_REQUEST = 400
        private val STALE_FILE_CODES = setOf(400, 403, 404)
    }
}
