package org.koitharu.kotatsu.parsers.site.galleryadults.all

import org.jsoup.internal.StringUtil
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.galleryadults.GalleryAdultsParser
import org.koitharu.kotatsu.parsers.util.*
import java.util.*

@MangaSourceParser("HENTAI3", "3Hentai", type = ContentType.HENTAI)
internal class Hentai3(context: MangaLoaderContext) :
	GalleryAdultsParser(context, MangaParserSource.HENTAI3, "3hentai.net", pageSize = 30) {

	override val selectGallery = ".doujin "
	override val selectGalleryLink = "a"
	override val selectGalleryTitle = ".title"
	override val selectTitle = "div.desc h1"
	override val pathTagUrl = "/tags-popular/"
	override val selectTags = "div.tag-listing-container"
	override val selectTag = "div.tag-container:contains(Tags)"
	override val selectAuthor = "div.tag-container:contains(Artists) .filter-elem a"
	override val selectLanguageChapter = "div.tag-container:contains(Languages) a"
	override val selectUrlChapter = "a.main-cover"
	override val idImg = ".js-main-img"

	override val filterCapabilities: MangaListFilterCapabilities
		get() = super.filterCapabilities.copy(
			isMultipleTagsSupported = true,
			isOriginalLocaleSupported = true,
		)

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_TODAY,
		SortOrder.POPULARITY_WEEK,
	)

	override suspend fun getFilterOptions() = super.getFilterOptions().copy(
		availableLocales = setOf(
			Locale.ENGLISH,
			Locale.FRENCH,
			Locale.JAPANESE,
			Locale("es"),
			Locale("ru"),
			Locale.ITALIAN,
			Locale("pt"),
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildString {
			append("https://")
			append(domain)
			when {

				!filter.query.isNullOrEmpty() -> {
					append("/search?q=")
					append(filter.query.urlEncoded())
					append("&page=")
					append(page.toString())
				}

				else -> {
					if (filter.tags.size > 1 || (filter.tags.isNotEmpty() && (filter.locale != null || filter.originalLocale != null))) {
						append("/search?q=")
						append(buildQuery(filter.tags, filter.locale ?: filter.originalLocale))
						if (order in POPULAR_ORDERS) {
							append("&sort=")
							append(getSortKey(order))
						}
						append("&page=")
						append(page.toString())
					} else if (filter.locale != null || filter.originalLocale != null) {
						append("/search?q=")
						append(buildQuery(emptySet(), filter.locale ?: filter.originalLocale))
						append("&page=")
						append(page.toString())
						if (order in POPULAR_ORDERS) {
							append("&sort=")
							append(getSortKey(order))
						}
					} else if (filter.tags.isNotEmpty()) {
						filter.tags.oneOrThrowIfMany()?.let {
							append("/tags/")
							append(it.key)
						}
						val isPopular = order in POPULAR_ORDERS
						// The site ignores ?sort=... when the tag path ends with /1.
						if (page != 1 || !isPopular) {
							append("/")
							append(page.toString())
						}
						if (isPopular) {
							append("?sort=")
							append(getSortKey(order))
						}
					} else if (order in POPULAR_ORDERS) {
						// The home page has only a five-item popular teaser, so use the
						// paginated search with a broad query to get the real popularity list.
						append("/search?q=")
						append(POPULAR_QUERY)
						append("&sort=")
						append(getSortKey(order))
						append("&page=")
						append(page)
					} else {
						append("/")
						append(page)
					}
				}
			}
		}
		val doc = webClient.httpGet(url).parseHtml()
		if (filter.isEmpty() && order !in POPULAR_ORDERS) {
			// Drop the five-item popular teaser; the catalog below it is the actual listing.
			dropPopularTeaser(doc)
		}
		return parseMangaList(doc)
	}

	override fun parseMangaList(doc: Document): List<Manga> {
		val cards = doc.select(selectGallery)
		return super.parseMangaList(doc)
			.mapIndexed { index, manga ->
				if (manga.title.isEmpty()) {
					val rawTitle = cards.getOrNull(index)
						?.selectFirst(selectGalleryTitle)
						?.text()
					if (!rawTitle.isNullOrBlank()) {
						manga.copy(title = rawTitle)
					} else {
						manga
					}
				} else {
					manga
				}
			}
			.distinctBy { it.id }
	}

	private fun dropPopularTeaser(doc: Document) {
		// The teaser is inside a 'text-center' listing container; the actual catalog is not.
		// Removing it keeps the full 25-item page and prevents duplicate ids on it.
		val catalog = doc.selectFirst(".listing-container:not(.text-center)")
			?: return
		doc.select(".listing-container.text-center").forEach { teaser ->
			if (teaser !== catalog) {
				teaser.remove()
			}
		}
	}

	override suspend fun getPageUrl(page: MangaPage): String {
		val doc = webClient.httpGet(page.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.selectFirstOrThrow(idImg).requireSrc()
	}

	private fun buildQuery(tags: Collection<MangaTag>, language: Locale?): String {
		val joiner = StringUtil.StringJoiner(" ")
		tags.forEach { tag ->
			joiner.add(tag.key)
		}
		language?.let { lc ->
			joiner.add("language:\"")
			joiner.append(lc.toLanguagePath())
			joiner.append("\"")
		}
		return joiner.complete()
	}

	private companion object {
		// A broad single-letter query makes the site's sort=popular search
		// behave as a paginated catalog ordered by popularity.
		const val POPULAR_QUERY = "a"
		val POPULAR_ORDERS = setOf(
			SortOrder.POPULARITY,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
		)

		fun getSortKey(order: SortOrder) = when (order) {
			SortOrder.POPULARITY_TODAY -> "popular-24h"
			SortOrder.POPULARITY_WEEK -> "popular-7d"
			else -> "popular"
		}
	}
}
