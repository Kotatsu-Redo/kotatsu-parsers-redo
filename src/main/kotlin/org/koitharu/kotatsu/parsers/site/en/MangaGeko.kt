package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Headers
import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.toStringSet
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.*

@MangaSourceParser("MANGAGEKO", "MangaGeko", "en")
internal class MangaGeko(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MANGAGEKO, 24) {

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY_TODAY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.POPULARITY_MONTH,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val configKeyDomain = ConfigKey.Domain("www.mgeko.cc", "www.mgeko.com", "www.mangageko.com")

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
		availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
		availableContentRating = EnumSet.of(ContentRating.SAFE),
	)

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/browse-comics/").parseHtml()
		val raw = doc.requireElementById("inkGenres").data()
		return JSONArray(raw).toStringSet().mapToSet { genre ->
			MangaTag(
				key = genre,
				title = genre.toTitleCase(sourceLocale),
				source = source,
			)
		}
	}

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val hasOnlyQuery = query.isNotEmpty() &&
			filter.tags.isEmpty() &&
			filter.tagsExclude.isEmpty() &&
			filter.states.isEmpty() &&
			filter.types.isEmpty() &&
			filter.contentRating.isEmpty()

		if (hasOnlyQuery) {
			return getSearchResults(page, query)
		}

		val url = urlBuilder().apply {
			addPathSegment("browse-comics")
			addPathSegment("data")
			addPathSegment("")
			addQueryParameter("page", page.toString())
			addQueryParameter(
				"sort",
				when (order) {
					SortOrder.NEWEST -> "recently_added"
					SortOrder.UPDATED -> "latest"
					SortOrder.POPULARITY_TODAY -> "popular_daily"
					SortOrder.POPULARITY_WEEK -> "popular_weekly"
					SortOrder.POPULARITY_MONTH -> "popular_monthly"
					SortOrder.POPULARITY -> "popular_all_time"
					SortOrder.RATING -> "rating"
					SortOrder.ALPHABETICAL -> "az"
					SortOrder.ALPHABETICAL_DESC -> "za"
					else -> "popular_all_time"
				},
			)
			addQueryParameter("safe_mode", if (ContentRating.SAFE in filter.contentRating) "1" else "0")

			if (filter.tags.isNotEmpty()) {
				addQueryParameter("include_genres", filter.tags.joinToString(",") { it.key })
			}
			if (filter.tagsExclude.isNotEmpty()) {
				addQueryParameter("exclude_genres", filter.tagsExclude.joinToString(",") { it.key })
			}
			filter.states.oneOrThrowIfMany()?.let { state ->
				val statusParam = when (state) {
					MangaState.ONGOING -> "Ongoing"
					MangaState.FINISHED -> "Completed"
					MangaState.PAUSED -> "Hiatus"
					else -> null
				}
				if (statusParam != null) {
					addQueryParameter("status", statusParam)
				}
			}
			filter.types.oneOrThrowIfMany()?.let { type ->
				val typeParam = when (type) {
					ContentType.MANGA -> "Manga"
					ContentType.MANHWA -> "Manhwa"
					ContentType.MANHUA -> "Manhua"
					else -> null
				}
				if (typeParam != null) {
					addQueryParameter("type", typeParam)
				}
			}
			if (query.isNotEmpty()) {
				addQueryParameter("q", query)
			}
		}.build()

		val json = webClient.httpGet(url, XHR_HEADERS).parseJson()
		val numPages = json.getIntOrDefault("num_pages", 0)
		if (numPages in 1 until page) {
			return emptyList()
		}
		val doc = Jsoup.parseBodyFragment(json.optString("results_html"), "https://$domain/")
		return doc.select(".comic-card").map { parseComicCard(it) }
	}

	private fun parseComicCard(article: Element): Manga {
		val titleLink = article.selectFirstOrThrow(".comic-card__title a")
		val href = article.selectFirstOrThrow("a").attrAsRelativeUrl("href")
		return Manga(
			id = generateUid(href),
			title = titleLink.text(),
			altTitles = emptySet(),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = article.selectFirst(".comic-card__cover img")?.src(),
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	private suspend fun getSearchResults(page: Int, query: String): List<Manga> {
		val url = urlBuilder().apply {
			addPathSegment("search")
			addPathSegment("")
			addQueryParameter("search", query)
			addQueryParameter("results", page.toString())
		}.build()

		val doc = webClient.httpGet(url).parseHtml()
		return doc.select(".novel-item").mapNotNull { item ->
			val href = item.selectFirst("a")?.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
			val title = item.selectFirst(".novel-title")?.textOrNull() ?: return@mapNotNull null
			Manga(
				id = generateUid(href),
				title = title,
				altTitles = emptySet(),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				rating = RATING_UNKNOWN,
				contentRating = null,
				coverUrl = item.selectFirst(".novel-cover img")?.src(),
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		doc.selectFirstOrThrow(".novel-header")
		val chaptersDeferred = async { loadChapters(manga.url) }

		val author = doc.selectFirst(".author a")
			?.attrOrNull("title")
			?.trim()
			?.takeIf { !it.equals("updating", ignoreCase = true) }

		val description = doc.selectFirst(".description")
			?.textOrNull()
			?.substringAfter("Summary is")
			?.trim()
			?.ifEmpty { null }

		val altTitles = parseAltNames(doc.selectFirst(".alternative-title")?.ownText())

		val state = when {
			doc.selectFirst("div.header-stats strong.completed") != null -> MangaState.FINISHED
			doc.selectFirst("div.header-stats strong.ongoing") != null -> MangaState.ONGOING
			doc.selectFirst("div.header-stats strong.hiatus") != null -> MangaState.PAUSED
			else -> null
		}

		val tags = doc.select(".categories a[href*=genre]").mapNotNullToSet { a ->
			val text = a.ownTextOrNull() ?: return@mapNotNullToSet null
			MangaTag(
				key = text,
				title = text.toTitleCase(sourceLocale),
				source = source,
			)
		}

		manga.copy(
			title = doc.selectFirst("h1.novel-title")?.textOrNull() ?: manga.title,
			altTitles = altTitles,
			state = state,
			tags = tags,
			authors = setOfNotNull(author),
			coverUrl = doc.selectFirst(".cover img")?.src() ?: manga.coverUrl,
			description = description,
			chapters = chaptersDeferred.await(),
		)
	}

	private fun parseAltNames(raw: String?): Set<String> {
		if (raw.isNullOrBlank()) return emptySet()
		val separator = if (ALT_NAME_BULLET_SEMICOLON_REGEX.containsMatchIn(raw)) {
			ALT_NAME_BULLET_SEMICOLON_REGEX
		} else {
			ALT_NAME_COMMA_REGEX
		}
		return raw.split(separator)
			.map { it.trim() }
			.filter { it.isNotEmpty() && !it.equals("updating", ignoreCase = true) }
			.toSet()
	}

	private suspend fun loadChapters(mangaUrl: String): List<MangaChapter> {
		val urlChapter = mangaUrl.removeSuffix("/") + "/all-chapters/"
		val doc = webClient.httpGet(urlChapter.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("ul.chapter-list > li")
			.mapChapters(reversed = true) { i, li ->
				val url = li.selectFirstOrThrow("a").attrAsRelativeUrl("href")
				val chapterName = li.selectFirstOrThrow(".chapter-title, .chapter-number")
					.ownText()
					.removeSuffix("-eng-li")
					.trim()
				MangaChapter(
					id = generateUid(url),
					title = "Chapter $chapterName",
					number = i + 1f,
					volume = 0,
					url = url,
					scanlator = null,
					uploadDate = parseChapterDate(li.selectFirst(".chapter-update")?.attrOrNull("datetime")),
					branch = null,
					source = source,
				)
			}
	}

	private fun parseChapterDate(raw: String?): Long {
		if (raw.isNullOrBlank()) return 0L
		val normalized = raw.replace(".", "").replace("Sept", "Sep").trim()
		return runCatching {
			LocalDateTime.parse(normalized, DATE_FORMATTER).toInstant(ZoneOffset.UTC).toEpochMilli()
		}.getOrDefault(0L)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("#chapter-reader img")
			.mapNotNull { it.src()?.takeIf(String::isNotBlank) }
			.filterNot { it.startsWith("data:image") || it.contains("credits-mgeko.png") }
			.distinct()
			.map { url ->
				val finalUrl = url.toRelativeUrl(domain)
				MangaPage(
					id = generateUid(finalUrl),
					url = finalUrl,
					preview = null,
					source = source,
				)
			}
	}

	private companion object {
		val XHR_HEADERS = Headers.headersOf("X-Requested-With", "XMLHttpRequest")
		val ALT_NAME_BULLET_SEMICOLON_REGEX = Regex("[•;]")
		val ALT_NAME_COMMA_REGEX = Regex(",")

		val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
			.parseCaseInsensitive()
			.appendPattern("[MMMM][MMM] d, yyyy, h[:mm] a")
			.toFormatter(Locale.ENGLISH)
	}
}
