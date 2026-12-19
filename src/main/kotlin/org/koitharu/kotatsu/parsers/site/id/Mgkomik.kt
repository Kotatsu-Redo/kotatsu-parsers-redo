package org.koitharu.kotatsu.parsers.site.id

import okhttp3.Headers
import okhttp3.HttpUrl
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
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("MGKOMIK", "MgKomik", "id")
internal class Mgkomik(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MGKOMIK, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("one.mgkomik.to", "web1.mgkomik.cc", "web2.mgkomik.cc")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
		SortOrder.RELEVANCE,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isYearSupported = true,
		)

	private val availableTags = suspendLazy(soft = true, initializer = ::fetchTags)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
		.set("Referer", "https://$domain/")
		.build()

	private val xhrHeaders: Headers
		get() = getRequestHeaders().newBuilder()
			.set("X-Requested-With", "XMLHttpRequest")
			.build()

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.pathSegments.firstOrNull() != "komik") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		return resolver.resolveManga(
			this,
			url = "/komik/$slug/",
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder()
			.addPathSegments("api/browse")
			.apply {
				filter.query?.trim()?.nullIfEmpty()?.let {
					addQueryParameter("q", it)
				}
				mapOrder(order)?.let {
					addQueryParameter("order", it)
				}
				filter.states.oneOrThrowIfMany()?.let { state ->
					val value = when (state) {
						MangaState.ONGOING -> "ongoing"
						MangaState.FINISHED -> "completed"
						MangaState.PAUSED -> "hiatus"
						else -> return emptyList()
					}
					addQueryParameter("status", value)
				}
				filter.types.forEach { type ->
					val value = when (type) {
						ContentType.MANGA -> "manga"
						ContentType.MANHWA -> "manhwa"
						ContentType.MANHUA -> "manhua"
						else -> null
					}
					if (value != null) {
						addQueryParameter("types[]", value)
					}
				}
				if (filter.year != YEAR_UNKNOWN) {
					addQueryParameter("year", filter.year.toString())
				}
				if (filter.tags.size > 1) {
					addQueryParameter("op", "and")
				}
				filter.tags.forEach { tag ->
					addQueryParameter("genres[]", tag.key)
				}
				filter.tagsExclude.forEach { tag ->
					addQueryParameter("exclude[]", tag.key)
				}
				addQueryParameter("page", page.toString())
			}
			.build()

		val json = webClient.httpGet(url, xhrHeaders).parseJson()
		val html = json.getStringOrNull("html") ?: return emptyList()
		val doc = Jsoup.parseBodyFragment(html, "https://$domain/")
		return doc.select("article.card").mapNotNull(::parseCard)
	}

	private fun parseCard(card: Element): Manga? {
		val cover = card.selectFirst("a.card-cover") ?: return null
		val href = cover.attrAsRelativeUrlOrNull("href") ?: return null
		val title = card.selectFirst(".card-title")?.textOrNull() ?: return null
		return Manga(
			id = generateUid(href),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			title = title,
			altTitles = emptySet(),
			coverUrl = cover.selectFirst("> img")?.src(),
			rating = RATING_UNKNOWN,
			contentRating = sourceContentRating,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val info = doc.select("dl.info-table > div").mapNotNull { row ->
			val key = row.selectFirst("dt")?.textOrNull() ?: return@mapNotNull null
			val value = row.selectFirst("dd")?.textOrNull()?.takeUnless { it == "-" }
			key to value
		}.toMap()

		val tags = doc.select(".d-genres a.chip").mapNotNullTo(LinkedHashSet()) { chip ->
			val href = chip.attrAsRelativeUrlOrNull("href") ?: return@mapNotNullTo null
			if (!href.startsWith("/genre/")) return@mapNotNullTo null
			val key = href.removePrefix("/genre/").trimEnd('/').nullIfEmpty() ?: return@mapNotNullTo null
			val title = chip.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullTo null
			MangaTag(title = title, key = key, source = source)
		}

		val altTitles = doc.select(".info-alts li").mapNotNullToSet { it.textOrNull() }
		val authors = setOfNotNull(info["Author"], info["Artist"])
		val rating = doc.selectFirst("#rateAvg")?.textOrNull()?.toFloatOrNull()?.div(5f) ?: RATING_UNKNOWN

		return manga.copy(
			title = doc.selectFirst("h1.d-title")?.textOrNull() ?: manga.title,
			altTitles = altTitles,
			coverUrl = doc.selectFirst("#dCover")?.src() ?: manga.coverUrl,
			authors = authors,
			description = doc.selectFirst(".info-syn .syn-body")?.textOrNull(),
			rating = rating,
			tags = tags,
			state = parseState(doc.selectFirst(".d-badges [class*=st-txt-]")?.textOrNull()) ?: manga.state,
			chapters = parseChapters(doc),
		)
	}

	private fun parseChapters(doc: Document): List<MangaChapter> {
		val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)
		return doc.select("#chList > li").mapChapters(reversed = true) { index, item ->
			val link = item.selectFirst("a") ?: return@mapChapters null
			val href = link.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
			val title = link.selectFirst(".ch-name")?.textOrNull()
			val number = item.attr("data-n").toFloatOrNull() ?: (index + 1f)
			MangaChapter(
				id = generateUid(href),
				title = title,
				number = number,
				volume = 0,
				url = href,
				scanlator = null,
				uploadDate = dateFormat.parseSafe(link.selectFirst("time")?.attrOrNull("datetime")),
				branch = null,
				source = source,
			)
		}
	}

	override suspend fun getRelatedManga(seed: Manga): List<Manga> {
		val doc = webClient.httpGet(seed.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("[data-dpane=mirip] article.card").mapNotNull(::parseCard)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		val pages = doc.select("figure.rd-page img").mapNotNull { img ->
			val src = img.src() ?: return@mapNotNull null
			MangaPage(
				id = generateUid(src),
				url = src,
				preview = null,
				source = source,
			)
		}
		if (pages.isEmpty()) {
			throw ParseException("Cannot find chapter pages", doc.location())
		}
		return pages
	}

	private suspend fun fetchTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/search/").parseHtml()
		val tags = doc.select("#genrePick button[data-g]").mapNotNullTo(LinkedHashSet()) { button ->
			val key = button.attrOrNull("data-g") ?: return@mapNotNullTo null
			val title = button.ownText().trim().nullIfEmpty()?.toTitleCase(sourceLocale) ?: return@mapNotNullTo null
			MangaTag(title = title, key = key, source = source)
		}
		if (tags.isEmpty()) {
			throw ParseException("Cannot find genre list", doc.location())
		}
		return tags
	}

	private fun mapOrder(order: SortOrder): String? = when (order) {
		SortOrder.UPDATED -> "latest"
		SortOrder.POPULARITY -> "trending"
		SortOrder.RATING -> "rating"
		SortOrder.NEWEST -> "new"
		SortOrder.ALPHABETICAL -> "alphabet"
		SortOrder.ALPHABETICAL_DESC -> "za"
		SortOrder.RELEVANCE -> null
		else -> "latest"
	}

	private fun parseState(value: String?): MangaState? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing", "on-going" -> MangaState.ONGOING
		"completed", "complete", "end", "finished" -> MangaState.FINISHED
		"hiatus", "on-hold", "paused" -> MangaState.PAUSED
		else -> null
	}
}
