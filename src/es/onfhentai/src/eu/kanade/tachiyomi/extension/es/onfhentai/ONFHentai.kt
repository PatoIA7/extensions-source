package eu.kanade.tachiyomi.extension.es.onfhentai

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.comicTypeLanguage
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDateTime
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class ONFHentai : KeiSource() {

    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchCatalog(page = page, query = "", type = "", sort = "popular")

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchCatalog(page = page, query = "", type = "", sort = "recent")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val type = filters.firstInstanceOrNull<TypeFilter>()?.selected.orEmpty()
        val sort = filters.firstInstanceOrNull<SortFilter>()?.selected ?: "recent"
        return fetchCatalog(page = page, query = query, type = type, sort = sort)
    }

    private suspend fun fetchCatalog(page: Int, query: String, type: String, sort: String): MangasPage {
        val url = "$baseUrl/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("view", "catalog")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per", PAGE_SIZE.toString())
            .addQueryParameter("q", query)
            .addQueryParameter("type", type)
            .addQueryParameter("sort", sort)
            .build()

        val response = client.get(url, Fetch.XHR.from("$baseUrl/catalogo")).parseAs<CatalogResponse>()
        return MangasPage(
            mangas = response.items.map(CatalogItemDto::toSManga),
            hasNextPage = response.page < response.totalPages,
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host.removePrefix("www.") != baseUrl.toHttpUrl().host || url.pathSegments.getOrNull(1).isNullOrEmpty()) return null

        val document = when (url.pathSegments[0]) {
            "manga" -> client.get(url, Fetch.DOCUMENT).asJsoup()
            "capitulo" -> {
                val chapterPage = client.get(url, Fetch.DOCUMENT).asJsoup()
                client.get(chapterPage.selectFirst("a[href^=/manga/]")!!.absUrl("href"), Fetch.DOCUMENT).asJsoup()
            }
            else -> return null
        }
        val mangaUrl = document.selectFirst("link[rel=canonical]")!!.absUrl("href").toHttpUrl().encodedPath
        return parseMangaDetails(document, mangaUrl).apply { initialized = true }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(parseMangaDetails(document, manga.url), parseChapterList(document))
    }

    private fun parseMangaDetails(document: Document, url: String): SManga {
        val typeText = document.selectFirst(".detail-copy .section-kicker")?.text()?.substringAfter("·")?.trim()
        return SManga(
            url = url,
            title = document.selectFirst(".detail-copy h1")!!.text(),
            thumbnailUrl = document.selectFirst("meta[property=og:image]")?.absUrl("content")
                ?: document.selectFirst("img.detail-cover")?.absUrl("src"),
            originalLanguage = comicTypeLanguage(typeText),
            description = MarkdownDescription.Builder()
                .description(document.selectFirst(".detail-copy > p"))
                .build(),
            genres = document.select(".detail-tags span").eachText(),
        )
    }

    private fun parseChapterList(document: Document): List<SChapter> = document.select(".chapter-list .chapter-row").mapNotNull { row ->
        val link = row.selectFirst("a.chapter-row-link") ?: return@mapNotNull null
        val chapterUrl = link.absUrl("href").toHttpUrl().encodedPath
        val name = link.selectFirst("strong")?.text()?.trim().orEmpty()
        val number = row.attr("data-episode-number").toDoubleOrNull()
        val dateText = link.selectFirst("small")?.text()?.substringAfter("·")?.trim()

        SChapter(
            url = chapterUrl,
            name = name,
            number = number,
            dateUpload = dateFormat.tryParseDateTime(dateText, ZoneOffset.UTC),
        )
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return document.select(".reader-pages img").mapIndexed { index, img ->
            Page(index = index, imageUrl = img.absUrl("src"))
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        TypeFilter(),
        SortFilter(),
    )

    companion object {
        private const val PAGE_SIZE = 30
    }
}
