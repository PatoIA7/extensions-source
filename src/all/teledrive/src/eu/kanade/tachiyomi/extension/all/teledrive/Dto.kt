package eu.kanade.tachiyomi.extension.all.teledrive

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class TelegramResponse<T>(
    val ok: Boolean,
    val result: T?,
    @SerialName("error_code") val errorCode: Int?,
    val description: String?,
)

@Serializable
class TelegramUpdate(
    @SerialName("update_id") val updateId: Long,
    @SerialName("channel_post") private val channelPost: TelegramMessage?,
    @SerialName("edited_channel_post") private val editedChannelPost: TelegramMessage?,
) {
    val post: TelegramMessage? get() = channelPost ?: editedChannelPost
}

@Serializable
class TelegramMessage(
    @SerialName("message_id") val messageId: Long,
    val chat: TelegramChat,
    val date: Long = 0L,
    @SerialName("edit_date") private val editDate: Long?,
    val document: TelegramDocument? = null,
    val photo: List<TelegramPhotoSize>? = null,
    val caption: String?,
) {
    val effectiveTimestamp: Long get() = editDate ?: date
}

@Serializable
class TelegramChat(
    val id: Long,
)

@Serializable
class TelegramDocument(
    @SerialName("file_id") val fileId: String,
    @SerialName("file_unique_id") val fileUniqueId: String? = null,
    @SerialName("file_name") val fileName: String?,
    @SerialName("file_size") val fileSize: Long? = null,
)

@Serializable
class TelegramPhotoSize(
    @SerialName("file_id") val fileId: String,
    @SerialName("file_unique_id") val fileUniqueId: String? = null,
    @SerialName("file_size") val fileSize: Long? = null,
)

@Serializable
class TelegramFile(
    @SerialName("file_path") val filePath: String?,
)

@Serializable
class TdCaption(
    val id: String,
    val n: String,
    val p: String,
    val m: String = "",
    val tr: Long?,
    val hd: Boolean = false,
    val ar: Boolean = false,
    val e: Boolean = false,
    val ct: Long = 0L,
    val mt: Long = 0L,
    val pc: Int = 0,
    val pi: Int = 0,
) {
    private val extension: String
        get() = n.substringAfterLast('.', "").lowercase()

    val isDisplayableImage: Boolean
        get() = tr == null &&
            !hd &&
            !ar &&
            !e &&
            pc <= 1 &&
            extension in IMAGE_EXTENSIONS

    val isArchive: Boolean
        get() = tr == null &&
            !hd &&
            !ar &&
            !e &&
            pc <= 1 &&
            extension in ARCHIVE_EXTENSIONS
}

@Serializable
class FoldersManifest(
    val co: List<CaptionOverride> = emptyList(),
)

@Serializable
class CaptionOverride(
    val m: Long,
    val c: String,
    val t: Long = 0L,
)

@Serializable
class CatalogState(
    var lastUpdateId: Long?,
    var detectedChannelId: Long?,
    var pendingFoldersFileId: String?,
    val entries: MutableMap<Long, StoredEntry> = mutableMapOf(),
    val overrides: MutableMap<Long, StoredOverride> = mutableMapOf(),
) {
    constructor() : this(
        lastUpdateId = null,
        detectedChannelId = null,
        pendingFoldersFileId = null,
    )
}

@Serializable
class StoredEntry(
    val messageId: Long,
    val chatId: Long,
    val telegramFileId: String,
    val messageTimestamp: Long,
    val caption: String,
    val fileUniqueId: String? = null,
    val fileSize: Long? = null,
)

@Serializable
class StoredOverride(
    val caption: String,
    val timestamp: Long,
)

val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "avif", "gif")
val ARCHIVE_EXTENSIONS = setOf("cbz", "zip")
const val MAX_ARCHIVE_FILE_SIZE = 20L * 1024L * 1024L
