package eu.kanade.tachiyomi.extension.es.onfhentai

import eu.kanade.tachiyomi.source.model.Filter

class TypeFilter : Filter.Select<String>("Formato", types.map { it.first }.toTypedArray()) {
    val selected get() = types[state].second

    companion object {
        private val types = arrayOf(
            "Todos los formatos" to "",
            "Manga" to "manga",
            "Hentai Regular" to "hentai_regular",
            "Manhwa" to "manhwa",
            "Manhua" to "manhua",
        )
    }
}

class SortFilter : Filter.Select<String>("Ordenar", sorts.map { it.first }.toTypedArray()) {
    val selected get() = sorts[state].second

    companion object {
        private val sorts = arrayOf(
            "Más recientes" to "recent",
            "Más leídos" to "popular",
            "A–Z" to "title",
        )
    }
}
