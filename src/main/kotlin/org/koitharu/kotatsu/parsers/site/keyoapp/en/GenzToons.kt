package org.koitharu.kotatsu.parsers.site.keyoapp.en

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Favicon
import org.koitharu.kotatsu.parsers.model.Favicons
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
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.attrAsAbsoluteUrlOrNull
import org.koitharu.kotatsu.parsers.util.attrOrNull
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.toJSONObjectOrNull
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.util.EnumSet
import java.util.Locale

/**
 * The site's current interface is a small AJAX catalogue, not the older layout used by KeyoappParser.
 * Keep this parser independent so a Genz-specific selector or request change
 * cannot alter the other Keyoapp sources.
 */
internal open class GenzToons(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.SURYASCANS, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("genztoons.net", "genzupdates.com")

	override val defaultSortOrder: SortOrder = SortOrder.UPDATED

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
		isMultipleTagsSupported = true,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/")
		.set("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
		.build()

	override suspend fun getFavicons(): Favicons {
		val parsed = super.getFavicons()
		val normalized = parsed.map { icon ->
			val iconUrl = icon.url.toHttpUrlOrNull() ?: return@map icon
			if (iconUrl.host == "wsrv.nl" && iconUrl.encodedPath == "/" && iconUrl.queryParameter("url") != null) {
				Favicon(
					url = iconUrl.newBuilder().encodedPath("/favicon.png").build().toString(),
					size = icon.size,
					rel = null,
				)
			} else {
				icon
			}
		}
		return Favicons(normalized, parsed.referer)
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val document = webClient.httpGet(
			urlBuilder().addQueryParameter("browse", "1").build(),
			getRequestHeaders(),
		).parseHtml()

		val tags = filterOptionLinks(document, "genres").mapNotNull { element ->
			val key = element.queryParameter("tag[]")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
			val title = element.selectFirst(".fsel-opt-label")?.textOrNull()
				?: element.textOrNull()
				?: return@mapNotNull null
			MangaTag(
				title = title.replaceFirstChar { it.titlecase(Locale.ROOT) },
				key = key,
				source = source,
			)
		}.toSet()

		// Discover options from the site's own browse UI. Novel is deliberately omitted: its chapters
		// are prose in #reader-content, whereas Kotatsu's MangaPage contract is image-page based.
		val types = filterOptionLinks(document, "type").mapNotNull { element ->
			val key = element.queryParameter("type") ?: return@mapNotNull null
			if (key.equals("novel", ignoreCase = true)) return@mapNotNull null
			siteTypeToContentType(key)
		}.toEnumSetOrFallback(FALLBACK_CONTENT_TYPES)

		val states = filterOptionLinks(document, "status").mapNotNull { element ->
			val value = element.queryParameter("status") ?: return@mapNotNull null
			siteStateToMangaState(value)
		}.toEnumSetOrFallback(FALLBACK_STATES)

		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = states,
			availableContentTypes = types,
		)
	}

	override suspend fun getListPage(
		page: Int,
		order: SortOrder,
		filter: MangaListFilter,
	): List<Manga> {
		val offset = (page.coerceAtLeast(1) - 1) * PAGE_SIZE
		val url = urlBuilder().apply {
			addQueryParameter("_ajax", "search")
			addQueryParameter("offset", offset.toString())
			sortToSiteValue(order)?.let { addQueryParameter("sort", it) }
			filter.query?.trim()?.takeIf(String::isNotEmpty)?.let { addQueryParameter("q", it) }
			filter.types.oneOrThrowIfMany()?.let { type ->
				addQueryParameter("type", contentTypeToSiteType(type))
			}
			filter.states.oneOrThrowIfMany()?.let { state ->
				addQueryParameter("status", mangaStateToSiteValue(state))
			}
			filter.tags.forEach { tag ->
				tag.key.takeIf(String::isNotBlank)?.let { addQueryParameter("tag[]", it) }
			}
		}.build()

		val response = webClient.httpGet(url, getRequestHeaders())
		val baseUrl = response.request.url
		val json = response.parseJson()
		if (!json.has("html")) {
			throw ParseException("Search response does not contain result markup", url.toString())
		}
		val html = json.getStringOrNull("html").orEmpty()
		if (html.isBlank()) return emptyList()

		val document = Jsoup.parseBodyFragment(html, baseUrl.toString())
		return document.select("a[href][data-type][data-status]")
			.mapNotNull { parseMangaCard(it, baseUrl) }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val requestUrl = manga.publicUrl.toHttpUrlOrNull()
			?.takeIf { isSupportedHost(it.host) }
			?: manga.url.toAbsoluteUrl(domain).toHttpUrl()
		val document = webClient.httpGet(requestUrl, getRequestHeaders()).parseHtml()
		val book = document.findBookMetadata()
		val seriesElement = document.selectFirst("#chapters-list[data-series-slug]")
		if (seriesElement == null && book == null) {
			throw ParseException("Series metadata not found", requestUrl.toString())
		}
		val canonicalUrl = document.selectFirst("link[rel=canonical]")
			?.attrAsAbsoluteUrlOrNull("href")
			?.toHttpUrlOrNull()
			?: document.location().toHttpUrlOrNull()
			?: requestUrl
		val slug = seriesElement?.attrOrNull("data-series-slug")
			?: seriesSlug(canonicalUrl)
			?: seriesSlug(requestUrl)
			?: throw ParseException("Cannot determine series slug", requestUrl.toString())

		val title = document.selectFirst("h1")?.textOrNull()
			?: book?.title
			?: manga.title.takeUnless { it.isBlank() || it == UNKNOWN_TITLE }
			?: throw ParseException("Cannot parse series title", requestUrl.toString())
		if (title.equals("Untitled", ignoreCase = true)) {
			throw ParseException("Series was not found", requestUrl.toString())
		}

		val type = document.valueForLabel("Type")
		if (type.equals("NOVEL", ignoreCase = true)) {
			throw ParseException("Text-only novel chapters are not supported", requestUrl.toString())
		}

		val path = seriesPath(slug)
		val publicUrl = canonicalUrl.newBuilder()
			.encodedPath(path)
			.query(null)
			.fragment(null)
			.build()
			.toString()
		val description = document.selectFirst("#series-desc")?.html()?.trim()?.nullIfEmpty()
			?: book?.description
		val altTitle = document.selectFirst("h1 + p")?.textOrNull()
			?: document.selectFirst("p[style*=italic]")?.textOrNull()
		val creators = (document.creatorValues("Author") + document.creatorValues("Artist"))
			.ifEmpty { book?.authors.orEmpty() }
		val tags = document.parseGenreLinks(source).ifEmpty {
			book?.genres.orEmpty().mapTo(LinkedHashSet()) { genre ->
				MangaTag(
					title = genre.replaceFirstChar { it.titlecase(Locale.ROOT) },
					key = genre.lowercase(Locale.ROOT),
					source = source,
				)
			}
		}
		val cover = document.selectFirst("meta[property=og:image]")
			?.attrAsAbsoluteUrlOrNull("content")
			?: book?.image?.toAbsoluteUrl(domain)
		val chapters = getChapters(slug)

		return manga.copy(
			id = generateUid(path),
			title = title,
			altTitles = setOfNotNull(altTitle?.takeUnless { it.equals(title, ignoreCase = true) }),
			url = path,
			publicUrl = publicUrl,
			coverUrl = cover ?: manga.coverUrl,
			largeCoverUrl = cover ?: manga.largeCoverUrl,
			tags = tags.ifEmpty { manga.tags },
			state = document.valueForLabel("Status")?.let(::parseMangaState) ?: manga.state,
			authors = creators.ifEmpty { manga.authors },
			description = description ?: manga.description,
			chapters = chapters,
			source = source,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val requestUrl = chapter.url.toAbsoluteUrl(domain).toHttpUrl()
		val document = webClient.httpGet(requestUrl, getRequestHeaders()).parseHtml()
		val images = document.select("img.reader-page")
		if (images.isEmpty()) {
			val pageText = document.body()?.text().orEmpty()
			val message = when {
				pageText.contains("This Chapter is locked", ignoreCase = true) -> "Chapter is locked"
				document.selectFirst("#reader-content") != null -> "Text-only chapters are not supported"
				else -> "Reader pages not found"
			}
			throw ParseException(message, requestUrl.toString())
		}

		val pages = images.mapIndexedNotNull { index, image ->
			val url = image.attrAsAbsoluteUrlOrNull("data-src")
					?: image.attrAsAbsoluteUrlOrNull("data-lazy-src")
					?: image.attrAsAbsoluteUrlOrNull("src")
				?: return@mapIndexedNotNull null
			val pageNumber = image.attrOrNull("data-page")?.toIntOrNull() ?: index + 1
			MangaPage(
				id = generateUid("${chapter.url}#page=$pageNumber"),
				url = url,
				preview = null,
				source = source,
			)
		}
		if (pages.isEmpty()) {
			throw ParseException("Reader contains no usable image URLs", requestUrl.toString())
		}
		return pages
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (!isSupportedHost(link.host)) return null
		val path = normalizeSeriesPath(link) ?: return null
		val publicUrl = link.newBuilder().query(null).fragment(null).build().toString()
		val seed = Manga(
			id = generateUid(path),
			title = UNKNOWN_TITLE,
			altTitles = emptySet(),
			url = link.encodedPath,
			publicUrl = publicUrl,
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
		return getDetails(seed)
	}

	private suspend fun getChapters(slug: String): List<MangaChapter> {
		val url = urlBuilder()
			.addQueryParameter("_chapters_html", "1")
			.addQueryParameter("series_slug", slug)
			.build()
		val response = webClient.httpGet(url, getRequestHeaders())
		val baseUrl = response.request.url
		val json = response.parseJson()
		if (json.has("success") && !json.optBoolean("success", false)) {
			throw ParseException("The site could not load this series' chapters", url.toString())
		}
		val rowsHtml = json.getStringOrNull("rows_html").orEmpty()
		if (rowsHtml.isBlank()) {
			if (json.optInt("chapter_count", 0) > 0) {
				throw ParseException("Chapter list markup is missing", url.toString())
			}
			return emptyList()
		}

		val rowsDocument = Jsoup.parseBodyFragment(rowsHtml, baseUrl.toString())
		val rows = rowsDocument.select("a.chapter-row[href]")
		if (rows.isEmpty() && json.optInt("chapter_count", 0) > 0) {
			throw ParseException("Chapter rows were not found", url.toString())
		}
		// Locked chapters have no reader images and cannot be consumed by Kotatsu's image-page reader.
		val readableRows = rows.filterNot { it.isLockedChapter() }
		return readableRows.mapChapters(reversed = true) { _, row ->
			val chapterUrl = row.attrAsAbsoluteUrlOrNull("data-ch-url")
				?: row.attrAsAbsoluteUrlOrNull("href")
				?: return@mapChapters null
			val parsedUrl = chapterUrl.toHttpUrlOrNull() ?: return@mapChapters null
			if (!isSupportedHost(parsedUrl.host)) return@mapChapters null
			val path = parsedUrl.encodedPath
			val label = row.attrOrNull("data-ch-label")
				?: row.selectFirst(".ch-title-full, .ch-title")?.textOrNull()
				?: return@mapChapters null
			val rawTitle = row.attrOrNull("data-title").orEmpty()
			val number = parseChapterNumber(label) ?: parseChapterNumber(rawTitle) ?: 0f
			val volume = parseVolume(label) ?: parseVolume(rawTitle) ?: 0
			val title = label.takeUnless(::isPlainChapterLabel)
			MangaChapter(
				id = generateUid(path),
				title = title,
				number = number,
				volume = volume,
				url = path,
				scanlator = null,
				uploadDate = parseUnixTimestamp(row.attrOrNull("data-ch-date")),
				branch = null,
				source = source,
			)
		}
	}

	private fun Element.isLockedChapter(): Boolean = when (attrOrNull("data-ch-locked")?.lowercase(Locale.ROOT)) {
		"1", "true", "yes" -> true
		else -> false
	}

	private fun parseMangaCard(card: Element, baseUrl: HttpUrl): Manga? {
		if (card.attrOrNull("data-type").equals("novel", ignoreCase = true)) return null
		val absoluteUrl = card.attrAsAbsoluteUrlOrNull("href")?.toHttpUrlOrNull() ?: return null
		if (absoluteUrl.host != baseUrl.host) return null
		val path = normalizeSeriesPath(absoluteUrl) ?: return null
		val title = card.selectFirst("h2")?.textOrNull()
			?: card.selectFirst("img")?.attrOrNull("alt")
			?: return null
		val publicUrl = baseUrl.newBuilder()
			.encodedPath(path)
			.query(null)
			.fragment(null)
			.build()
			.toString()
		val cover = card.selectFirst("img")?.let { image ->
			image.attrAsAbsoluteUrlOrNull("data-src")
				?: image.attrAsAbsoluteUrlOrNull("data-lazy-src")
				?: image.attrAsAbsoluteUrlOrNull("src")
		}
		val author = card.select("span").firstOrNull {
			it.text().trim().equals("Author:", ignoreCase = true)
		}?.parent()?.children()?.lastOrNull()?.textOrNull()
		val rating = card.select("span.font-semibold")
			.firstNotNullOfOrNull { it.text().trim().toFloatOrNull() }
			?.takeIf { it > 0f && it <= 5f }
			?.div(5f)
			?: RATING_UNKNOWN
		val tags = card.select("div.flex.flex-wrap.gap-1 > span").mapNotNull { tagElement ->
			val tagTitle = tagElement.textOrNull() ?: return@mapNotNull null
			MangaTag(
				title = tagTitle.replaceFirstChar { it.titlecase(Locale.ROOT) },
				key = tagTitle.lowercase(Locale.ROOT),
				source = source,
			)
		}.toSet()

		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = publicUrl,
			rating = rating,
			contentRating = null,
			coverUrl = cover,
			tags = tags,
			state = card.attrOrNull("data-status")?.let(::parseMangaState),
			authors = setOfNotNull(author),
			description = card.selectFirst("p")?.html()?.trim()?.nullIfEmpty(),
			source = source,
		)
	}

	private fun Document.creatorValues(label: String): Set<String> = select("span.text-xs")
		.filter { it.ownText().trim().equals(label, ignoreCase = true) }
		.mapNotNull { value ->
			value.parent()?.parent()?.selectFirst("span.text-sm.font-medium")?.textOrNull()
		}
		.toSet()

	private fun Document.valueForLabel(label: String): String? {
		val labelElement = select("div.text-xs").firstOrNull {
			it.ownText().trim().equals(label, ignoreCase = true)
		} ?: return null
		return labelElement.parent()?.selectFirst("span.font-bold")?.textOrNull()
	}

	private fun Document.parseGenreLinks(source: MangaParserSource): Set<MangaTag> =
		select("a[href*='tag']").mapNotNull { linkElement ->
			val key = linkElement.queryParameter("tag[]")?.takeIf(String::isNotBlank)
				?: return@mapNotNull null
			val title = linkElement.textOrNull() ?: return@mapNotNull null
			MangaTag(
				title = title.replaceFirstChar { it.titlecase(Locale.ROOT) },
				key = key,
				source = source,
			)
		}.toSet()

	private fun Document.findBookMetadata(): BookMetadata? {
		for (script in select("script[type=application/ld+json]")) {
			val root = script.data().toJSONObjectOrNull()
				?: script.html().toJSONObjectOrNull()
				?: continue
			val graph = root.optJSONArray("@graph")
			if (graph != null) {
				for (index in 0 until graph.length()) {
					val entry = graph.optJSONObject(index) ?: continue
					if (entry.getStringOrNull("@type").equals("Book", ignoreCase = true)) {
						return entry.toBookMetadata()
					}
				}
			} else if (root.getStringOrNull("@type").equals("Book", ignoreCase = true)) {
				return root.toBookMetadata()
			}
		}
		return null
	}

	private fun JSONObject.toBookMetadata(): BookMetadata = BookMetadata(
		title = getStringOrNull("name"),
		description = getStringOrNull("description"),
		image = when (val imageValue = opt("image")) {
			is String -> imageValue
			is JSONObject -> imageValue.getStringOrNull("url")
			is JSONArray -> imageValue.optString(0).nullIfEmpty()
			else -> null
		},
		authors = jsonNames(opt("author")),
		genres = jsonNames(opt("genre")),
	)

	private fun jsonNames(value: Any?): Set<String> = when (value) {
		is String -> setOf(value).filterTo(LinkedHashSet(), String::isNotBlank)
		is JSONObject -> setOfNotNull(value.getStringOrNull("name"))
		is JSONArray -> buildSet {
			repeat(value.length()) { index ->
				when (val item = value.opt(index)) {
					is String -> item.takeIf(String::isNotBlank)?.let(::add)
					is JSONObject -> item.getStringOrNull("name")?.let(::add)
				}
			}
		}
		else -> emptySet()
	}

	private fun filterOptionLinks(document: Document, group: String): List<Element> =
		document.getElementById("fsel-$group-label")
			?.parent()
			?.select("a.fsel-opt[href]")
			?.toList()
			.orEmpty()

	private fun Element.queryParameter(name: String): String? =
		attrAsAbsoluteUrlOrNull("href")?.toHttpUrlOrNull()?.queryParameter(name)

	private fun sortToSiteValue(order: SortOrder): String? = when (order) {
		SortOrder.UPDATED -> "latest"
		SortOrder.POPULARITY -> "popular"
		SortOrder.POPULARITY_WEEK -> "trending"
		SortOrder.RATING -> "rating"
		SortOrder.ALPHABETICAL -> "az"
		SortOrder.ALPHABETICAL_DESC -> "za"
		// Omit sort for relevance queries so the site's own search ranking can apply.
		SortOrder.RELEVANCE -> null
		else -> "latest"
	}

	private fun contentTypeToSiteType(type: ContentType): String = when (type) {
		ContentType.MANGA -> "manga"
		ContentType.MANHWA -> "manhwa"
		ContentType.MANHUA -> "manhua"
		ContentType.COMICS -> "comic"
		ContentType.OTHER -> "mangatoon"
		ContentType.NOVEL -> throw UnsupportedOperationException("Text-only novels are not supported")
		else -> throw UnsupportedOperationException("Unsupported GenzToons content type: $type")
	}

	private fun siteTypeToContentType(type: String): ContentType? = when (type.lowercase(Locale.ROOT)) {
		"manga" -> ContentType.MANGA
		"manhwa" -> ContentType.MANHWA
		"manhua" -> ContentType.MANHUA
		"comic", "comics" -> ContentType.COMICS
		// The site exposes MangaToon as its own catalogue type; Kotatsu has no exact counterpart.
		"mangatoon" -> ContentType.OTHER
		else -> null
	}

	private fun mangaStateToSiteValue(state: MangaState): String = when (state) {
		MangaState.ONGOING -> "ongoing"
		MangaState.FINISHED -> "completed"
		else -> throw UnsupportedOperationException("Unsupported GenzToons status: $state")
	}

	private fun siteStateToMangaState(state: String): MangaState? = when (state.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete", "finished" -> MangaState.FINISHED
		else -> null
	}

	private fun parseMangaState(state: String): MangaState? = when (state.trim().lowercase(Locale.ROOT)) {
		"ongoing", "active" -> MangaState.ONGOING
		"completed", "complete", "finished" -> MangaState.FINISHED
		"dropped", "cancelled", "canceled", "abandoned" -> MangaState.ABANDONED
		"paused", "hiatus", "on hold" -> MangaState.PAUSED
		"upcoming", "coming soon" -> MangaState.UPCOMING
		else -> null
	}

	private fun parseChapterNumber(label: String): Float? {
		val match = CHAPTER_NUMBER_REGEX.find(label)
			?: PLAIN_NUMBER_REGEX.matchEntire(label)
			?: return null
		return match.groupValues.lastOrNull()?.toFloatOrNull()
	}

	private fun parseVolume(label: String): Int? = VOLUME_NUMBER_REGEX.find(label)
		?.groupValues
		?.getOrNull(1)
		?.toIntOrNull()

	private fun isPlainChapterLabel(label: String): Boolean =
		PLAIN_CHAPTER_LABEL_REGEX.matches(label.trim())

	private fun parseUnixTimestamp(value: String?): Long {
		val timestamp = value?.toLongOrNull() ?: return 0L
		return if (timestamp in 1 until MILLISECOND_TIMESTAMP_THRESHOLD) {
			timestamp * MILLIS_PER_SECOND
		} else {
			timestamp
		}
	}

	private fun seriesSlug(url: HttpUrl): String? {
		val segments = url.pathSegments.filter(String::isNotBlank)
		return when {
			segments.size == 1 -> segments[0].takeUnless(::isReservedSlug)
			segments.size == 2 && segments[0].equals("series", ignoreCase = true) ->
				segments[1].takeUnless(::isReservedSlug)
			else -> null
		}?.takeUnless { SERIES_CHAPTER_SUFFIX_REGEX.containsMatchIn(it) }
	}

	private fun normalizeSeriesPath(url: HttpUrl): String? = seriesSlug(url)?.let(::seriesPath)

	private fun seriesPath(slug: String): String = "/$slug"

	private fun isReservedSlug(slug: String): Boolean = slug.lowercase(Locale.ROOT) in RESERVED_SLUGS

	private fun isSupportedHost(host: String): Boolean =
		host.removePrefix("www.").lowercase(Locale.ROOT) in SUPPORTED_HOSTS

	private data class BookMetadata(
		val title: String?,
		val description: String?,
		val image: String?,
		val authors: Set<String>,
		val genres: Set<String>,
	)

	private companion object {

		const val PAGE_SIZE = 20
		const val UNKNOWN_TITLE = "Unknown title"
		const val MILLIS_PER_SECOND = 1_000L
		const val MILLISECOND_TIMESTAMP_THRESHOLD = 10_000_000_000L

		val FALLBACK_CONTENT_TYPES = setOf(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.OTHER,
		)
		val FALLBACK_STATES = setOf(MangaState.ONGOING, MangaState.FINISHED)
		val SUPPORTED_HOSTS = setOf("genztoons.net", "genzupdates.com")
		val RESERVED_SLUGS = setOf("browse", "latest", "recent", "leaderboard", "search", "series")

		val CHAPTER_NUMBER_REGEX = Regex(
			"""(?i)\b(?:chapter|ch(?:apter)?|chater|episode|ep\.?)[\s.#:-]*(\d+(?:\.\d+)?)""",
		)
		val PLAIN_NUMBER_REGEX = Regex("""^\s*(\d+(?:\.\d+)?)\s*$""")
		val VOLUME_NUMBER_REGEX = Regex("""(?i)\b(?:volume|vol\.?)[\s.#:-]*(\d+)""")
		val PLAIN_CHAPTER_LABEL_REGEX = Regex(
			"""(?i)^(?:chapter|ch(?:apter)?|chater|episode|ep\.?)[\s.#:-]*\d+(?:\.\d+)?$""",
		)
		val SERIES_CHAPTER_SUFFIX_REGEX = Regex("""-chapter(?:-\d+(?:\.\d+)?)?$""", RegexOption.IGNORE_CASE)
	}
}

private fun <E : Enum<E>> List<E>.toEnumSetOrFallback(fallback: Set<E>): Set<E> {
	val result = if (isEmpty()) fallback else toSet()
	return if (result.isEmpty()) emptySet() else EnumSet.copyOf(result)
}
