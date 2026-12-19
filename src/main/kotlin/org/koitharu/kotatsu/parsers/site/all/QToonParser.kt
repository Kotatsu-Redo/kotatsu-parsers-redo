package org.koitharu.kotatsu.parsers.site.all

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal abstract class QToonParser(
	context: MangaLoaderContext,
	source: MangaParserSource,
	private val siteLang: String,
	private val flagCode: String,
) : PagedMangaParser(context, source, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("qtoon.org")

	private val availableTags = suspendLazy(initializer = ::fetchAvailableTags)
	private val listingPages = ConcurrentHashMap<String, Int>()

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = false,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val sort = when (order) {
			SortOrder.POPULARITY -> "popular"
			SortOrder.RATING -> "rating"
			SortOrder.ALPHABETICAL -> "az"
			else -> "latest"
		}
		val baseUrl = urlBuilder()
			.addPathSegment("browse")
			.addQueryParameter("sort", sort)
			.apply {
				filter.query?.trim()?.nullIfEmpty()?.let { addQueryParameter("q", it) }
				filter.tags.oneOrThrowIfMany()?.let { addQueryParameter("genre", it.key) }
			}
			.build()

		val flagSelector = ".cover-lang-flags .fi-$flagCode"
		val cacheKeyPrefix = baseUrl.toString()
		if (page == 1) {
			listingPages.clear()
		}
		var sitePage = listingPages["$cacheKeyPrefix $page"] ?: page
		var attempts = 0

		while (attempts < MAX_SKIP_PAGES) {
			attempts++
			val pageUrl = baseUrl.newBuilder()
				.setQueryParameter("page", sitePage.toString())
				.build()
			val doc = webClient.httpGet(pageUrl).parseHtml()
			val cards = doc.select("#genre-media-flow .manga-item")
			val mangas = cards
				.filter { it.selectFirst(flagSelector) != null }
				.mapNotNull { card ->
					val a = card.selectFirst("a") ?: return@mapNotNull null
					val relUrl = a.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
					val title = card.selectFirst(".mangaName")?.textOrNull() ?: return@mapNotNull null
					Manga(
						id = generateUid(relUrl),
						url = relUrl,
						publicUrl = buildPublicUrl(relUrl),
						coverUrl = card.selectFirst("img")?.src(),
						title = title,
						altTitles = emptySet(),
						rating = RATING_UNKNOWN,
						tags = emptySet(),
						authors = emptySet(),
						state = null,
						source = source,
						contentRating = null,
					)
				}
			val hasNextPage = cards.size >= PAGE_SIZE
			sitePage++
			if (mangas.isNotEmpty() || !hasNextPage) {
				listingPages["$cacheKeyPrefix ${page + 1}"] = sitePage
				return mangas
			}
		}

		return emptyList()
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/browse").parseHtml()
		return doc.select("a.banner-item[href*=genre=]").mapNotNullToSet { a ->
			val href = a.attrAsAbsoluteUrlOrNull("href") ?: return@mapNotNullToSet null
			val key = href.toHttpUrl().queryParameter("genre")?.trim()?.nullIfEmpty()
				?: return@mapNotNullToSet null
			val title = a.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null
			MangaTag(
				key = key,
				title = title,
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val detailUrl = manga.url.toAbsoluteUrl(domain).toHttpUrl().newBuilder()
			.setQueryParameter("lang", siteLang)
			.build()
		val doc = webClient.httpGet(detailUrl).parseHtml()

		val title = doc.selectFirst("h1.title")?.textOrNull() ?: manga.title
		val coverUrl = doc.selectFirst("img.image")?.src() ?: manga.coverUrl
		val authors = doc.select("a.detail-author-link").mapNotNullToSet { it.textOrNull() }
		val state = when {
			doc.selectFirst(".detail-meta-chip.chip-ongoing") != null -> MangaState.ONGOING
			doc.selectFirst(".detail-meta-chip.chip-done") != null -> MangaState.FINISHED
			else -> null
		}
		val description = doc.selectFirst("#syn-clamp")?.textOrNull()
		val altTitles = doc.selectFirst("#alt-titles")
			?.textNodes()
			?.mapNotNullToSet { it.text().trim().nullIfEmpty() }
			.orEmpty()

		val cachedTagsByTitle = availableTags.peek()
			?.associateBy { it.title.lowercase(Locale.ROOT) }
			.orEmpty()
		val tags = doc.select(".detail-meta-chip[class*=detail-meta-chip--], ul.tag a")
			.mapNotNullToSet { el ->
				val tagTitle = el.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null
				cachedTagsByTitle[tagTitle.lowercase(Locale.ROOT)] ?: MangaTag(
					key = tagTitle.lowercase(Locale.ROOT).replace(' ', '-'),
					title = tagTitle,
					source = source,
				)
			}

		val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
		val chapters = doc.select("#episode-list > li[data-ep-num]").mapNotNull { row ->
			val link = row.selectFirst(".ch-langs a[data-lang=\"$siteLang\"]") ?: return@mapNotNull null
			val href = link.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
			val name = row.selectFirst("h3.name")?.textOrNull() ?: link.textOrNull()
			val number = row.attr("data-ep-num").toFloatOrNull() ?: 0f
			val uploadDate = dateFormat.parseSafe(row.selectFirst("p.time")?.textOrNull())
			MangaChapter(
				id = generateUid(href),
				title = name,
				number = number,
				volume = 0,
				url = href,
				scanlator = null,
				uploadDate = uploadDate,
				branch = null,
				source = source,
			)
		}.sortedBy { it.number }

		return manga.copy(
			title = title,
			publicUrl = buildPublicUrl(manga.url),
			coverUrl = coverUrl,
			authors = authors,
			state = state,
			description = description,
			altTitles = altTitles,
			tags = tags,
			chapters = chapters,
		)
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (!link.host.equals(domain, ignoreCase = true)) {
			return null
		}
		val linkLang = link.queryParameter("lang")
		if (linkLang != null && !linkLang.equals(siteLang, ignoreCase = true)) {
			return null
		}
		val firstSegment = link.pathSegments.firstOrNull() ?: return null
		if (firstSegment !in SERIES_PATHS) {
			return null
		}
		val relUrl = link.encodedPath
		return resolver.resolveManga(
			parser = this,
			url = relUrl,
			id = generateUid(relUrl),
		)
	}

	private fun buildPublicUrl(relUrl: String): String = relUrl.toAbsoluteUrl(domain)
		.toHttpUrl()
		.newBuilder()
		.setQueryParameter("lang", siteLang)
		.build()
		.toString()

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("#rdr-panels img[data-src]").mapIndexed { index, img ->
			val imgUrl = img.attrAsAbsoluteUrl("data-src")
			MangaPage(
				id = generateUid("${chapter.url}#$index"),
				url = imgUrl,
				preview = null,
				source = source,
			)
		}
	}

	companion object {
		private const val PAGE_SIZE = 48
		private const val MAX_SKIP_PAGES = 15
		private val SERIES_PATHS = setOf("manga", "manhwa", "manhua", "novel", "comic", "one_shot")
	}

	@MangaSourceParser("QTOON_EN", "QToon (English)", "en")
	class English(context: MangaLoaderContext) :
		QToonParser(context, MangaParserSource.QTOON_EN, "en", "us")

	@MangaSourceParser("QTOON_ES", "QToon (Spanish)", "es")
	class Spanish(context: MangaLoaderContext) :
		QToonParser(context, MangaParserSource.QTOON_ES, "es", "es")

	@MangaSourceParser("QTOON_FR", "QToon (French)", "fr")
	class French(context: MangaLoaderContext) :
		QToonParser(context, MangaParserSource.QTOON_FR, "fr", "fr")

	@MangaSourceParser("QTOON_PTBR", "QToon (Portuguese)", "pt")
	class PortugueseBR(context: MangaLoaderContext) :
		QToonParser(context, MangaParserSource.QTOON_PTBR, "pt-BR", "br")
}
