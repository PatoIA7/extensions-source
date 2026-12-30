package eu.kanade.tachiyomi.extension.all.teledrive

import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException
import java.math.BigInteger

const val TD_CAPTION_PREFIX = "td1:"
private const val TD_ENCRYPTED_PREFIX = "tde1:"
private const val TD_KEY_PREFIX = "tdk1:"
const val FOLDERS_FILE_NAME = "teledrive.folders.json"
const val FOLDERS_CAPTION_TAG = "#teledrive-folders"
const val ROOT_CHAPTER_KEY = "__root__"
const val SINGLE_CHAPTER_NAME = "Capítulo único"

class IndexedFile(
    val telegramFileId: String,
    val name: String,
    val pathSegments: List<String>,
    val updatedAtMillis: Long,
    val fileUniqueId: String? = null,
)

class IndexedChapter(
    val key: String,
    val name: String,
    val updatedAtMillis: Long,
    val pages: List<IndexedFile>,
    val archiveFile: IndexedFile? = null,
)

class IndexedManga(
    val key: String,
    val title: String,
    val coverFileId: String?,
    val updatedAtMillis: Long,
    val chapters: List<IndexedChapter>,
) {
    val thumbnailFileId: String?
        get() = coverFileId ?: chapters.firstOrNull()?.pages?.firstOrNull()?.telegramFileId
}

class CatalogStore(private val file: File) {

    @Synchronized
    fun load(): CatalogState {
        if (!file.isFile) return CatalogState()
        return try {
            file.readText().parseAs<CatalogState>()
        } catch (_: SerializationException) {
            CatalogState()
        }
    }

    @Synchronized
    fun save(state: CatalogState) {
        val parent = file.parentFile ?: throw IOException("Missing catalog directory")
        parent.mkdirs()
        val tmp = File(parent, "${file.name}.tmp")
        tmp.writeText(state.toJsonString())
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                throw IOException("Failed to persist TeleDrive catalog")
            }
        }
    }

    @Synchronized
    fun exportJson(): String = if (file.isFile) {
        file.readText()
    } else {
        CatalogState().toJsonString()
    }

    @Synchronized
    fun importJson(rawJson: String): CatalogState {
        val state = rawJson.parseAs<CatalogState>()
        save(state)
        return state
    }

    @Synchronized
    fun removeFileId(fileId: String): Boolean {
        val state = load()
        val removedIds = state.entries.entries
            .filter { it.value.telegramFileId == fileId }
            .map { it.key }
        if (removedIds.isEmpty()) return false
        for (messageId in removedIds) {
            state.entries.remove(messageId)
            state.overrides.remove(messageId)
        }
        save(state)
        return true
    }

    @Synchronized
    fun removeManga(mangaKey: String, rootFolder: String): Boolean {
        val rootSegments = normalizePathSegments(rootFolder)
        if (rootSegments.isEmpty()) return false

        val state = load()
        val removedIds = state.entries.entries.mapNotNull { (messageId, entry) ->
            val override = state.overrides[messageId]
            val effectiveCaption = if (override != null && toEpochMillis(override.timestamp) >= toEpochMillis(entry.messageTimestamp)) {
                override.caption
            } else {
                entry.caption
            }
            val parsed = parseTdCaption(effectiveCaption) ?: return@mapNotNull null
            val segments = normalizePathSegments(parsed.p)
            if (segments.size <= rootSegments.size) return@mapNotNull null
            val matchesRoot = segments.take(rootSegments.size)
                .zip(rootSegments)
                .all { (actual, expected) -> actual.equals(expected, ignoreCase = true) }
            if (!matchesRoot) return@mapNotNull null

            val relative = segments.drop(rootSegments.size)
            if (normalizeKey(relative[0]) == mangaKey) messageId else null
        }

        if (removedIds.isEmpty()) return false
        for (messageId in removedIds) {
            state.entries.remove(messageId)
            state.overrides.remove(messageId)
        }
        save(state)
        return true
    }

    @Synchronized
    fun clear() {
        file.delete()
        File(file.parentFile, "${file.name}.tmp").delete()
    }
}

fun parseTdCaption(rawCaption: String?): TdCaption? {
    val caption = rawCaption?.trim() ?: return null
    if (caption.startsWith(TD_ENCRYPTED_PREFIX) || caption.startsWith(TD_KEY_PREFIX)) return null
    if (!caption.startsWith(TD_CAPTION_PREFIX)) return null
    val jsonPayload = caption.removePrefix(TD_CAPTION_PREFIX).trim()
    if (jsonPayload.isEmpty()) return null
    return try {
        jsonPayload.parseAs<TdCaption>()
    } catch (_: SerializationException) {
        // Ignore non-manifest messages that happen to start with td1:
        null
    }
}

fun isFoldersManifest(fileName: String?, caption: String?): Boolean = fileName.equals(FOLDERS_FILE_NAME, ignoreCase = true) ||
    caption?.contains(FOLDERS_CAPTION_TAG, ignoreCase = true) == true

fun applyFoldersManifest(state: CatalogState, manifest: FoldersManifest) {
    for (override in manifest.co) {
        if (parseTdCaption(override.c) == null) continue
        val overrideMillis = toEpochMillis(override.t)

        val existingOverride = state.overrides[override.m]
        if (existingOverride == null || overrideMillis >= toEpochMillis(existingOverride.timestamp)) {
            state.overrides[override.m] = StoredOverride(override.c, override.t)
        }

        val existingEntry = state.entries[override.m]
        if (existingEntry != null && overrideMillis >= toEpochMillis(existingEntry.messageTimestamp)) {
            state.entries[override.m] = StoredEntry(
                messageId = existingEntry.messageId,
                chatId = existingEntry.chatId,
                telegramFileId = existingEntry.telegramFileId,
                messageTimestamp = maxOf(existingEntry.messageTimestamp, override.t),
                caption = override.c,
            )
        }
    }
}

fun normalizePathSegments(path: String): List<String> = path.split('/')
    .map { it.trim() }
    .filter { it.isNotEmpty() }

fun normalizeKey(value: String): String = value.trim()
    .replace(WHITESPACE_REGEX, " ")
    .lowercase()

fun toEpochMillis(timestamp: Long): Long = when {
    timestamp <= 0L -> 0L
    timestamp < SECONDS_CUTOFF -> timestamp * 1000L
    else -> timestamp
}

fun buildLibrary(state: CatalogState, rootFolder: String): List<IndexedManga> {
    val rootSegments = normalizePathSegments(rootFolder)
    if (rootSegments.isEmpty()) return emptyList()

    val grouped = linkedMapOf<String, MangaAccumulator>()

    for (entry in state.entries.values) {
        val override = state.overrides[entry.messageId]
        val effectiveCaption = if (override != null && toEpochMillis(override.timestamp) >= toEpochMillis(entry.messageTimestamp)) {
            override.caption
        } else {
            entry.caption
        }

        val parsed = parseTdCaption(effectiveCaption) ?: continue
        if (!parsed.isDisplayableImage && !parsed.isArchive) continue
        if (parsed.isArchive && entry.fileSize != null && entry.fileSize > MAX_ARCHIVE_FILE_SIZE) continue

        val segments = normalizePathSegments(parsed.p)
        if (segments.size <= rootSegments.size) continue
        val matchesRoot = segments.take(rootSegments.size)
            .zip(rootSegments)
            .all { (actual, expected) -> actual.equals(expected, ignoreCase = true) }
        if (!matchesRoot) continue

        val relative = segments.drop(rootSegments.size)
        val mangaTitle = relative[0]
        val mangaKey = normalizeKey(mangaTitle)
        val updatedAt = maxOf(
            toEpochMillis(parsed.mt),
            toEpochMillis(parsed.ct),
            toEpochMillis(entry.messageTimestamp),
        )

        val acc = grouped.getOrPut(mangaKey) { MangaAccumulator(mangaKey, mangaTitle) }
        acc.updatedAtMillis = maxOf(acc.updatedAtMillis, updatedAt)

        val file = IndexedFile(
            telegramFileId = entry.telegramFileId,
            name = parsed.n.trim(),
            pathSegments = relative,
            updatedAtMillis = updatedAt,
            fileUniqueId = entry.fileUniqueId?.takeIf { it.isNotBlank() } ?: parsed.id,
        )

        if (parsed.isArchive) {
            val chapterBaseName = file.name.substringBeforeLast('.', file.name).trim().ifEmpty { file.name }
            val chapterName = if (relative.size == 1) {
                chapterBaseName
            } else {
                "${relative.drop(1).joinToString("/")}/$chapterBaseName"
            }
            val chapterKey = "$mangaKey/${normalizeKey(chapterName)}"
            val existing = acc.archiveChapters[chapterKey]
            if (existing == null || updatedAt >= existing.updatedAtMillis) {
                acc.archiveChapters[chapterKey] = IndexedChapter(
                    key = chapterKey,
                    name = chapterName,
                    updatedAtMillis = updatedAt,
                    pages = emptyList(),
                    archiveFile = file,
                )
            }
        } else if (relative.size == 1) {
            val baseName = file.name.substringBeforeLast('.', "")
            if (baseName.equals("cover", ignoreCase = true)) {
                acc.covers += file
            } else {
                acc.rootPages += file
            }
        } else {
            val chapterFolder = relative.drop(1).joinToString("/")
            val chapterKey = "$mangaKey/${normalizeKey(chapterFolder)}"
            val chapterAcc = acc.chapters.getOrPut(chapterKey) { ChapterAccumulator(chapterKey, chapterFolder) }
            chapterAcc.updatedAtMillis = maxOf(chapterAcc.updatedAtMillis, updatedAt)
            chapterAcc.pages += file
        }
    }

    return grouped.values.mapNotNull { acc ->
        val chapters = mutableListOf<IndexedChapter>()

        acc.chapters.values.forEach { chapterAcc ->
            val pages = chapterAcc.pages.sortedWith { a, b -> NATURAL_COMPARATOR.compare(a.name, b.name) }
            if (pages.isNotEmpty()) {
                chapters += IndexedChapter(
                    key = chapterAcc.key,
                    name = chapterAcc.name,
                    updatedAtMillis = chapterAcc.updatedAtMillis,
                    pages = pages,
                )
            }
        }

        chapters += acc.archiveChapters.values
        chapters.sortWith { a, b -> NATURAL_COMPARATOR.compare(a.name, b.name) }

        if (acc.rootPages.isNotEmpty()) {
            val sortedRootPages = acc.rootPages.sortedWith { a, b -> NATURAL_COMPARATOR.compare(a.name, b.name) }
            chapters += IndexedChapter(
                key = "${acc.key}/$ROOT_CHAPTER_KEY",
                name = SINGLE_CHAPTER_NAME,
                updatedAtMillis = sortedRootPages.maxOf { it.updatedAtMillis },
                pages = sortedRootPages,
            )
        }

        if (chapters.isEmpty() && acc.covers.isEmpty()) return@mapNotNull null

        val coverFileId = acc.covers
            .maxByOrNull { it.updatedAtMillis }
            ?.telegramFileId

        IndexedManga(
            key = acc.key,
            title = acc.title,
            coverFileId = coverFileId,
            updatedAtMillis = acc.updatedAtMillis,
            chapters = chapters,
        )
    }
}

private class MangaAccumulator(
    val key: String,
    val title: String,
) {
    var updatedAtMillis: Long = 0L
    val covers = mutableListOf<IndexedFile>()
    val rootPages = mutableListOf<IndexedFile>()
    val chapters = linkedMapOf<String, ChapterAccumulator>()
    val archiveChapters = linkedMapOf<String, IndexedChapter>()
}

private class ChapterAccumulator(
    val key: String,
    val name: String,
) {
    var updatedAtMillis: Long = 0L
    val pages = mutableListOf<IndexedFile>()
}

val NATURAL_COMPARATOR: Comparator<String> = Comparator { a, b ->
    val chunksA = NATURAL_CHUNK_REGEX.findAll(a).map { it.value }.toList()
    val chunksB = NATURAL_CHUNK_REGEX.findAll(b).map { it.value }.toList()
    val minSize = minOf(chunksA.size, chunksB.size)

    for (i in 0 until minSize) {
        val partA = chunksA[i]
        val partB = chunksB[i]
        val isNumA = partA[0].isDigit()
        val isNumB = partB[0].isDigit()

        val result = if (isNumA && isNumB) {
            val numCmp = BigInteger(partA).compareTo(BigInteger(partB))
            if (numCmp != 0) numCmp else partA.length.compareTo(partB.length)
        } else {
            partA.compareTo(partB, ignoreCase = true)
        }

        if (result != 0) return@Comparator result
    }

    chunksA.size.compareTo(chunksB.size)
}

private val NATURAL_CHUNK_REGEX = Regex("""\d+|\D+""")
private val WHITESPACE_REGEX = Regex("""\s+""")
private const val SECONDS_CUTOFF = 1_000_000_000_000L
