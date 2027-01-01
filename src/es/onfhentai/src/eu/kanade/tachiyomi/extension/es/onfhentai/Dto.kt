package eu.kanade.tachiyomi.extension.es.onfhentai

import keiyoushi.source.model.SManga
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class CatalogResponse(
    val page: Int,
    @SerialName("total_pages") val totalPages: Int,
    val items: List<CatalogItemDto> = emptyList(),
)

@Serializable
class CatalogItemDto(
    private val id: Int,
    private val titulo: String,
    private val portada: String?,
) {
    fun toSManga() = SManga(
        url = "/manga/$id",
        title = titulo,
        thumbnailUrl = portada,
    )
}
