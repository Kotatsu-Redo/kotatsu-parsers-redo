package org.koitharu.kotatsu.parsers.site.en

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.attrAsRelativeUrl
import org.koitharu.kotatsu.parsers.util.attrOrNull
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.mapNotNullToSet
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import java.net.URLDecoder
import java.util.EnumSet

/**
 * The site puts its Cloudflare challenge in front of every request, so the browser interceptor has to be on.
 *
 * A title lives at `/<slug>`, its chapters at `/<slug>-chapter-<n>`. The chapter list is not part of the page the
 * site sends: it is fetched from `/?_chapters_html=1` and comes back as JSON holding an HTML fragment. Chapters that
 * cost coins hand out no pages at all, so they are left out.
 */
@MangaSourceParser("MISTSCANS", "Mist Scans", "en")
internal class MistScans(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MISTSCANS, pageSize = 40) {

	override val configKeyDomain = ConfigKey.Domain("mistscans.org")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
		)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val doc = webClient.httpGet(browseUrl(SortOrder.UPDATED, MangaListFilter.EMPTY).build()).parseHtml()
		return MangaListFilterOptions(
			availableTags = parseTags(doc),
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		// The browse page is a single page of forty titles: it takes no page number and ignores one.
		if (page > 1) {
			return emptyList()
		}
		val doc = webClient.httpGet(browseUrl(order, filter).build()).parseHtml()
		return doc.select("a[data-type][data-status]").mapNotNull(::parseListManga)
	}

	private fun browseUrl(order: SortOrder, filter: MangaListFilter): HttpUrl.Builder {
		val builder = "https://$domain/".toHttpUrl().newBuilder()
			.addQueryParameter("browse", "1")
		filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { builder.addQueryParameter("q", it) }
		filter.tags.forEach { builder.addQueryParameter("tag[]", it.key) }
		when (order) {
			SortOrder.POPULARITY -> builder.addQueryParameter("sort", "views")
			SortOrder.RATING -> builder.addQueryParameter("sort", "rating")
			SortOrder.ALPHABETICAL -> builder.addQueryParameter("sort", "az")
			SortOrder.ALPHABETICAL_DESC -> builder.addQueryParameter("sort", "za")
			else -> Unit // the site lists the latest first by itself
		}
		when (filter.states.oneOrThrowIfMany()) {
			MangaState.ONGOING -> builder.addQueryParameter("status", "ongoing")
			MangaState.FINISHED -> builder.addQueryParameter("status", "completed")
			else -> Unit
		}
		return builder
	}

	private fun parseListManga(a: Element): Manga? {
		val slug = a.attr("href").trim('/').nullIfEmpty() ?: return null
		val title = a.selectFirst("h2")?.textOrNull() ?: return null
		return Manga(
			id = generateUid(slug),
			title = title,
			altTitles = emptySet(),
			url = slug,
			publicUrl = "https://$domain/$slug",
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = a.selectFirst("img")?.let { it.attrOrNull("data-src") ?: it.attrOrNull("src") }
				?.takeUnless { it.startsWith("data:") },
			tags = emptySet(),
			state = parseState(a.attrOrNull("data-status")),
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet("https://$domain/${manga.url}").parseHtml()
		return manga.copy(
			title = doc.selectFirst("h1")?.textOrNull() ?: manga.title,
			altTitles = parseAltTitles(doc),
			coverUrl = doc.selectFirst("meta[property=og:image]")?.attrOrNull("content") ?: manga.coverUrl,
			tags = parseTags(doc),
			state = parseState(doc.infoValue("Status")) ?: manga.state,
			authors = doc.infoValue("Author")?.let { setOf(it) } ?: manga.authors,
			description = doc.selectFirst("#series-desc")?.textOrNull(),
			chapters = loadChapters(doc, manga.url),
		)
	}

	private suspend fun loadChapters(doc: Document, slug: String): List<MangaChapter> {
		val inline = doc.select("a.chapter-row[data-ch-uid]")
		if (inline.isNotEmpty()) {
			return inline.mapNotNull(::parseChapter)
		}
		val seriesUid = doc.selectFirst("#chapters-list[data-series-uid]")?.attrOrNull("data-series-uid")
			?: return emptyList()
		val url = "https://$domain/".toHttpUrl().newBuilder()
			.addQueryParameter("_chapters_html", "1")
			.addQueryParameter("series_uid", seriesUid)
			.addQueryParameter("series_slug", slug)
			.addQueryParameter("part", "0")
			.build()
		val rowsHtml = webClient.httpGet(url).parseJson().optString("rows_html")
		if (rowsHtml.isEmpty()) {
			return emptyList()
		}
		return Jsoup.parse(rowsHtml).select("a.chapter-row[data-ch-uid]").mapNotNull(::parseChapter)
	}

	private fun parseChapter(a: Element): MangaChapter? {
		// A chapter that costs coins opens no pages
		if (a.attrOrNull("data-ch-locked") == "1" || a.attrOrNull("data-ch-paid") == "1") {
			return null
		}
		val url = a.attrAsRelativeUrl("data-ch-url")
		val label = a.attrOrNull("data-ch-label").orEmpty()
		return MangaChapter(
			id = generateUid(url),
			title = null,
			number = CHAPTER_NUMBER_REGEX.find(label)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f,
			volume = 0,
			url = url,
			scanlator = null,
			uploadDate = a.attrOrNull("data-ch-date")?.toLongOrNull()?.times(1000L) ?: 0L,
			branch = null,
			source = source,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("img.reader-page").mapNotNull { img ->
			val url = img.attrOrNull("data-src") ?: img.attrOrNull("src") ?: return@mapNotNull null
			if (url.startsWith("data:")) {
				return@mapNotNull null
			}
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	private fun parseTags(doc: Document): Set<MangaTag> = doc.select("a[href*=\"tag%5B%5D=\"]").mapNotNullToSet { a ->
		val key = a.attr("href").substringAfter("tag%5B%5D=", "").substringBefore('&').nullIfEmpty()
			?.let { URLDecoder.decode(it, Charsets.UTF_8.name()) } ?: return@mapNotNullToSet null
		val title = a.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null
		MangaTag(title = title, key = key, source = source)
	}

	private fun parseAltTitles(doc: Document): Set<String> {
		val titles = doc.selectFirst("h1 + p[title]")?.textOrNull() ?: return emptySet()
		return titles.split('·').mapNotNullToSet { it.trim().nullIfEmpty() }
	}

	private fun parseState(value: String?): MangaState? = when (value?.lowercase()) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"hiatus" -> MangaState.PAUSED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	// A label and its value sit in the same row: <span class="text-xs">Author</span> ... <span class="text-sm">Kin</span>
	private fun Document.infoValue(label: String): String? = select("span.text-xs")
		.firstOrNull { it.text().equals(label, ignoreCase = true) }
		?.parent()?.parent()?.selectFirst("span.text-sm")?.textOrNull()

	private companion object {
		val CHAPTER_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")
	}
}
