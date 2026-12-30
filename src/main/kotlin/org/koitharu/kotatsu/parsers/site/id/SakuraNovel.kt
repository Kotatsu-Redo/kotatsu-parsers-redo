package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("SAKURANOVEL", "SakuraNovel", "id", ContentType.NOVEL)
internal class SakuraNovel(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.SAKURANOVEL, pageSize = 16) {

    override val configKeyDomain = ConfigKey.Domain("sakuranovel.id")
    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.POPULARITY,
        SortOrder.RATING, SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC,
    )
    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isMultipleTagsSupported = true,
        isAuthorSearchSupported = true,
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    private suspend fun loadDoc(url: String): Document {
        val doc = try {
            webClient.httpGet(url).parseHtml()
        } catch (e: HttpStatusException) {
            if (e.statusCode == 403 || e.statusCode == 503) {
                context.requestCloudflareVerification(this, url)
            }
            throw e
        }
        if (doc.title().contains("just a moment", ignoreCase = true) &&
            doc.selectFirst("script[src*=challenge-platform], iframe[src*=challenges.cloudflare.com]") != null
        ) {
            context.requestCloudflareVerification(this, url)
        }
        return doc
    }

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val doc = loadDoc("https://$domain/advanced-search/")
        val tags = doc.select("input[name='genre[]']").mapNotNullTo(LinkedHashSet()) { input ->
            val key = input.attr("value").trim().nullIfEmpty() ?: return@mapNotNullTo null
            val label = input.parent()?.selectFirst("label")?.text()?.trim()?.nullIfEmpty() ?: return@mapNotNullTo null
            MangaTag(title = label, key = key, source = source)
        }
        return MangaListFilterOptions(
            availableTags = tags,
            availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val sort = when (order) {
            SortOrder.NEWEST -> "latest"
            SortOrder.POPULARITY -> "popular"
            SortOrder.RATING -> "rating"
            SortOrder.ALPHABETICAL -> "title"
            SortOrder.ALPHABETICAL_DESC -> "titlereverse"
            else -> "update"
        }
        val path = if (page > 1) "/advanced-search/page/$page/" else "/advanced-search/"
        val url = "https://$domain$path".toHttpUrl().newBuilder()
            .addQueryParameter("title", filter.query?.trim().orEmpty())
            .addQueryParameter("author", filter.author?.trim().orEmpty())
            .addQueryParameter("yearx", "")
            .addQueryParameter("status", when (filter.states.firstOrNull()) {
                MangaState.ONGOING -> "ongoing"
                MangaState.FINISHED -> "completed"
                else -> ""
            })
            .addQueryParameter("type", "")
            .addQueryParameter("order", sort)
            // The form returns no results unless at least one country is selected.
            .apply {
                listOf("china", "jepang", "korea", "unknown").forEach { addQueryParameter("country[]", it) }
                filter.tags.forEach { addQueryParameter("genre[]", it.key) }
            }.build()
        return loadDoc(url.toString()).select(".flexbox2-content").mapNotNull { card -> card.toManga() }
    }

    private fun Element.toManga(): Manga? {
        val link = selectFirst("a[href*=/series/]") ?: return null
        val path = link.attrAsRelativeUrlOrNull("href") ?: return null
        val title = link.attr("title").trim().nullIfEmpty()
            ?: selectFirst(".flexbox2-title > span")?.text()?.trim()?.nullIfEmpty() ?: return null
        return Manga(
            id = generateUid(path), title = title, altTitles = emptySet(), url = path,
            publicUrl = path.toAbsoluteUrl(domain),
            coverUrl = selectFirst("img")?.attrAsAbsoluteUrlOrNull("src"),
            rating = selectFirst(".score")?.text()?.trim()?.toFloatOrNull()?.div(10f)
                ?.coerceIn(0f, 1f) ?: RATING_UNKNOWN,
            contentRating = if (selectFirst(".adult") != null) ContentRating.ADULT else null,
            tags = select(".genres a[href]").mapTo(LinkedHashSet()) { it.toTag() },
            state = null, authors = emptySet(),
            description = selectFirst(".synops")?.text()?.trim()?.nullIfEmpty(), source = source,
        )
    }

    private fun Element.toTag(): MangaTag = MangaTag(
        title = text().trim(), key = attr("href").trimEnd('/').substringAfterLast('/'), source = source,
    )

    override suspend fun getDetails(manga: Manga): Manga {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = loadDoc(url)
        val title = doc.selectFirst(".series-titlex h2")?.text()?.trim()?.nullIfEmpty() ?: manga.title
        val alt = doc.selectFirst(".series-titlex > span")?.text()?.trim()?.nullIfEmpty()
        val authors = doc.select(".series-infolist li").firstOrNull {
            it.selectFirst("b")?.text()?.trim()?.equals("Author", ignoreCase = true) == true
        }?.selectFirst("span")?.text()?.trim()?.takeIf { it.isNotEmpty() && it != "-" }
        val state = when (doc.selectFirst(".series-infoz .status")?.text()?.trim()?.lowercase(Locale.ROOT)) {
            "ongoing" -> MangaState.ONGOING
            "completed", "complete" -> MangaState.FINISHED
            "hiatus" -> MangaState.PAUSED
            else -> null
        }
        val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale.ROOT).apply { isLenient = false }
        val chapters = doc.select("ul.series-chapterlists li a[href]").mapChapters(reversed = true) { _, a ->
            val path = a.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
            val rawTitle = a.attr("title").trim().nullIfEmpty()
                ?: a.selectFirst("span:not(.date)")?.text()?.trim()?.nullIfEmpty()
            val number = rawTitle?.let { CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull() } ?: 0f
            val chapterTitle = rawTitle?.removePrefix(title)?.trim()
                ?.replace(Regex("\\s+Bahasa Indonesia$", RegexOption.IGNORE_CASE), "")
                ?.trim()?.nullIfEmpty()
            MangaChapter(
                id = generateUid(path), title = chapterTitle, number = number, volume = 0,
                url = path, scanlator = null,
                uploadDate = dateFormat.parseSafe(a.selectFirst(".date")?.text()?.trim()),
                branch = null, source = source,
            )
        }
        val tags = doc.select(".series-genres a[href]").mapTo(LinkedHashSet()) { it.toTag() }
        return manga.copy(
            title = title,
            altTitles = setOfNotNull(alt?.takeUnless { it.equals(title, ignoreCase = true) }),
            coverUrl = doc.selectFirst(".series-thumb img")?.attrAsAbsoluteUrlOrNull("src") ?: manga.coverUrl,
            authors = setOfNotNull(authors).ifEmpty { manga.authors },
            description = doc.select(".series-synops p").mapNotNull { it.text().trim().nullIfEmpty() }
                .joinToString("\n\n").nullIfEmpty() ?: manga.description,
            tags = tags.ifEmpty { manga.tags }, state = state ?: manga.state,
            rating = doc.selectFirst("[itemprop=ratingValue]")?.text()?.trim()?.toFloatOrNull()?.div(10f)
                ?.coerceIn(0f, 1f) ?: manga.rating,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

    override suspend fun getPageUrl(page: MangaPage): String {
        val url = page.url.toAbsoluteUrl(domain)
        val doc = loadDoc(url)
        val container = doc.selectFirst("#chapter-content")
            ?: throw ParseException("SakuraNovel: isi chapter tidak ditemukan", url)
        // The site's own reader decodes data-content with atob + UTF-8 on DOMContentLoaded.
        val encoded = container.attr("data-content").trim()
        val body = if (encoded.isNotEmpty()) {
            val html = try {
                context.decodeBase64(encoded).toString(Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                throw ParseException("SakuraNovel: data chapter tidak valid", url, e)
            }
            Jsoup.parseBodyFragment(html, url).body()
        } else {
            container.clone()
        }
        body.select(".ads, .advertisement, .adsbygoogle, [data-index]").remove()
        if (body.text().isBlank() && body.selectFirst("img") == null) {
            throw ParseException("SakuraNovel: chapter kosong", url)
        }
        return context.htmlPageUrl(body.toChapterHtml(url))
    }

    private companion object {
        val CHAPTER_NUMBER = Regex("(?i)\\b(?:chapter|chap|ch|episode)\\s*[-:#]?\\s*(\\d+(?:\\.\\d+)?)")
    }
}
