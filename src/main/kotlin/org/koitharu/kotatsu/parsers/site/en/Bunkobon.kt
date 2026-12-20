package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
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
import org.koitharu.kotatsu.parsers.site.all.EpubReader
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.htmlPageUrl
import org.koitharu.kotatsu.parsers.util.json.getBooleanOrDefault
import org.koitharu.kotatsu.parsers.util.json.getDoubleOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

/**
 * Bunkobon exposes a JSON catalogue and its volumes as EPUB downloads. Volumes without a public EPUB mapping (or
 * marked locked, hidden, or paid by the book API) are left out of the chapter list. For readable volumes, the
 * indexed ZIP path avoids inflating unrelated archive entries after the complete EPUB has been downloaded.
 */
@MangaSourceParser("BUNKOBON", "Bunkobon", "en", ContentType.NOVEL)
internal class BunkobonParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.BUNKOBON, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("bunkobon.moe")

	override val defaultSortOrder: SortOrder = SortOrder.POPULARITY

	// Kotatsu has no separate collection/status include-and-exclude controls. Those facets are namespaced MangaTags
	// below, so they retain Bunkobon's include/exclude behavior; the catalogue's status is still mapped to MangaState.
	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.NEWEST,
		SortOrder.NEWEST_ASC,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isMultipleTagsSupported = true,
		isTagsExclusionSupported = true,
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	@Volatile
	private var cachedFilterTags: Set<MangaTag>? = null

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/")
		.build()

	private fun getApiHeaders(): Headers = getRequestHeaders().newBuilder()
		.set("Accept", "application/json")
		.build()

	private fun getEpubHeaders(): Headers = getRequestHeaders().newBuilder()
		.set("Accept", "application/epub+zip, application/octet-stream;q=0.9, */*;q=0.8")
		.build()

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = loadFilterTags(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
			MangaState.ABANDONED,
		),
	)

	private suspend fun loadFilterTags(): Set<MangaTag> {
		cachedFilterTags?.let { return it }
		val url = apiUrl("catalog").newBuilder()
			.addQueryParameter("cat", "all")
			.addQueryParameter("sort", "popular")
			.addQueryParameter("limit", "1")
			.addQueryParameter("offset", "0")
			.build()
		val facets = webClient.httpGet(url, getApiHeaders()).parseJson().optJSONObject("facets")
			?: throw ParseException("Bunkobon did not return catalogue filters", url.toString())

		val result = LinkedHashSet<MangaTag>()
		for (category in CATEGORY_VALUES) {
			result.add(categoryTag(category))
		}
		for (status in DEFAULT_STATUS_VALUES) {
			result.add(statusTag(status))
		}
		addFacetTags(result, facets.optJSONArray("statuses"), FACET_STATUS)
		addFacetTags(result, facets.optJSONArray("genres"), FACET_GENRE)
		addFacetTags(result, facets.optJSONArray("tags"), FACET_TAG)

		return result.also { cachedFilterTags = it }
	}

	private fun addFacetTags(target: MutableSet<MangaTag>, values: JSONArray?, kind: String) {
		if (values == null) return
		for (index in 0 until values.length()) {
			val row = values.optJSONArray(index) ?: continue
			val value = row.opt(0)?.takeUnless { it === JSONObject.NULL }
				?.toString()?.trim()?.nullIfEmpty() ?: continue
			target.add(filterTag(kind, value))
		}
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildCatalogUrl(page, order, filter) ?: return emptyList()
		val response = webClient.httpGet(url, getApiHeaders()).parseJson()
		val items = response.optJSONArray("items")
			?: throw ParseException("Invalid Bunkobon catalogue response", url.toString())
		return buildList(items.length()) {
			for (index in 0 until items.length()) {
				val item = items.optJSONObject(index) ?: continue
				item.toCatalogManga()?.let(::add)
			}
		}
	}

	private fun buildCatalogUrl(page: Int, order: SortOrder, filter: MangaListFilter): HttpUrl? {
		val included = filter.tags.mapNotNull(::parseFacetTag)
		val excluded = filter.tagsExclude.mapNotNull(::parseFacetTag)

		// The site has one selected category plus any number of excluded categories. Multiple selected category tags
		// from Kotatsu are treated as a union by asking for "all" and excluding the categories outside that union.
		val includedCategories = included.asSequence()
			.filter { it.kind == FACET_CATEGORY && it.value in CATEGORY_VALUES }
			.map { it.value }
			.toSet()
		val excludedCategories = excluded.asSequence()
			.filter { it.kind == FACET_CATEGORY && it.value in CATEGORY_VALUES }
			.map { it.value }
			.toSet()
		val categoryUniverse = CATEGORY_VALUES.toSet()
		val allowedCategories = (includedCategories.ifEmpty { categoryUniverse }) - excludedCategories
		if (allowedCategories.isEmpty()) return null
		val category = if (allowedCategories.size == 1) allowedCategories.first() else "all"
		val categoriesToExclude = if (category == "all") categoryUniverse - allowedCategories else emptySet()

		// Bunkobon treats multiple statuses as OR, while genres and tags within the same facet are ANDed.
		val requestedStatuses = buildSet {
			included.asSequence()
				.filter { it.kind == FACET_STATUS }
				.forEach { add(it.value) }
			filter.states.forEach { addAll(it.toApiStatuses()) }
		}
		val excludedStatuses = excluded.asSequence()
			.filter { it.kind == FACET_STATUS }
			.map { it.value }
			.toSet()
		val allowedStatuses = requestedStatuses - excludedStatuses
		if (requestedStatuses.isNotEmpty() && allowedStatuses.isEmpty()) return null

		val includedGenres = included.filter { it.kind == FACET_GENRE }.map { it.value }.toSortedSet()
		val excludedGenres = excluded.filter { it.kind == FACET_GENRE }.map { it.value }.toSortedSet()
		val includedTags = included.filter { it.kind == FACET_TAG }.map { it.value }.toSortedSet()
		val excludedTags = excluded.filter { it.kind == FACET_TAG }.map { it.value }.toSortedSet()
		val offset = (page - 1).coerceAtLeast(0).toLong() * PAGE_SIZE

		return apiUrl("catalog").newBuilder().apply {
			addQueryParameter("cat", category)
			categoriesToExclude.sorted().forEach { addQueryParameter("exclude_cat", it) }
			addQueryParameter("sort", order.toApiSort())
			addQueryParameter("limit", PAGE_SIZE.toString())
			addQueryParameter("offset", offset.toString())
			filter.query?.trim()?.nullIfEmpty()?.let { addQueryParameter("q", it) }
			allowedStatuses.sorted().forEach { addQueryParameter("status", it) }
			excludedStatuses.sorted().forEach { addQueryParameter("exclude_status", it) }
			includedGenres.forEach { addQueryParameter("genre", it) }
			excludedGenres.forEach { addQueryParameter("exclude_genre", it) }
			includedTags.forEach { addQueryParameter("tag", it) }
			excludedTags.forEach { addQueryParameter("exclude_tag", it) }
		}.build()
	}

	private fun SortOrder.toApiSort(): String = when (this) {
		SortOrder.POPULARITY -> "popular"
		SortOrder.POPULARITY_WEEK -> "trending"
		SortOrder.NEWEST -> "newest"
		SortOrder.NEWEST_ASC -> "oldest"
		SortOrder.ALPHABETICAL -> "az"
		else -> "popular"
	}

	private fun MangaState.toApiStatuses(): List<String> = when (this) {
		MangaState.ONGOING -> listOf("ongoing")
		MangaState.FINISHED -> listOf("completed")
		MangaState.PAUSED -> listOf("hiatus", "stalled")
		MangaState.ABANDONED -> listOf("cancelled")
		else -> emptyList()
	}

	private fun JSONObject.toCatalogManga(): Manga? {
		val seriesId = getIntOrNull("ranobedbId")?.takeIf { it > 0 } ?: return null
		val category = normalizeCategory(getStringOrNull("cat") ?: getStringOrNull("lang")) ?: return null
		val title = getStringOrNull("title")?.trim()?.nullIfEmpty() ?: return null
		val url = seriesPath(seriesId, category)
		val facetNames = LinkedHashSet<String>()
		val tags = LinkedHashSet<MangaTag>()
		addStringFacetTags(tags, facetNames, optJSONArray("genres"), FACET_GENRE)
		addStringFacetTags(tags, facetNames, optJSONArray("tags"), FACET_TAG)
		tags.add(categoryTag(category))

		return Manga(
			id = generateUid("$category:$seriesId"),
			title = title,
			altTitles = emptySet(),
			url = url,
			publicUrl = seriesPageUrl(seriesId, category),
			rating = RATING_UNKNOWN,
			contentRating = facetNames.toContentRating(),
			coverUrl = seriesCoverUrl(seriesId, category),
			largeCoverUrl = seriesCoverUrl(seriesId, category),
			tags = tags,
			state = null,
			authors = emptySet(),
			description = null,
			source = source,
		)
	}

	private fun addStringFacetTags(
		target: MutableSet<MangaTag>,
		facetNames: MutableSet<String>,
		values: JSONArray?,
		kind: String,
	) {
		if (values == null) return
		for (index in 0 until values.length()) {
			val value = values.opt(index)?.takeUnless { it === JSONObject.NULL }
				?.toString()?.trim()?.nullIfEmpty() ?: continue
			facetNames.add(normalizeFacet(value))
			target.add(filterTag(kind, value))
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val route = parseRoute(manga.url, "series") ?: parseRoute(manga.publicUrl, "series")
			?: throw ParseException("Unexpected Bunkobon series URL", manga.url)
		val detailsUrl = seriesApiUrl(route.id, route.category)
		val series = webClient.httpGet(detailsUrl, getApiHeaders()).parseJson()
		val details = series.toManga(route.id, route.category)
			?: throw ParseException("Bunkobon did not return series details", detailsUrl.toString())
		val chapters = if (series.isLockedOrPaid()) {
			emptyList()
		} else {
			fetchChapters(series.optJSONArray("books"), route.category)
		}
		val apiTitle = details.title
		val title = apiTitle.takeIf { it.startsWith(manga.title) } ?: manga.title
		val altTitles = if (title == apiTitle) details.altTitles else details.altTitles + apiTitle
		return details.copy(
			title = title,
			altTitles = altTitles,
			chapters = chapters,
		)
	}

	private suspend fun fetchChapters(books: JSONArray?, category: String): List<MangaChapter> = coroutineScope {
		if (books == null || books.length() == 0) return@coroutineScope emptyList()
		val candidates = ArrayList<BookCandidate>(books.length())
		val seenIds = HashSet<Int>(books.length())
		for (index in 0 until books.length()) {
			val book = books.optJSONObject(index) ?: continue
			if (book.isLockedOrPaid()) continue
			val id = book.getIntOrNull("id")?.takeIf { it > 0 } ?: continue
			if (!seenIds.add(id)) continue
			val order = book.getDoubleOrDefault("sort_order", (index + 1).toDouble())
				.takeIf { it.isFinite() && it >= 0.0 }?.toFloat() ?: (index + 1).toFloat()
			val title = book.getStringOrNull("title")?.trim()?.nullIfEmpty()
				?: book.getStringOrNull("title_orig")?.trim()?.nullIfEmpty()
				?: book.getStringOrNull("romaji_orig")?.trim()?.nullIfEmpty()
				?: "Volume ${order.toInt()}"
			candidates.add(
				BookCandidate(
					id = id,
					title = title,
					number = order,
					uploadDate = parseDateMillis(book.opt("c_release_date")),
				),
			)
		}

		val chapters = ArrayList<MangaChapter>(candidates.size)
		for (batch in candidates.chunked(MAX_PARALLEL_BOOK_CHECKS)) {
			val results = batch.map { book ->
				async {
					if (isBookDownloadable(book.id, category)) book.toMangaChapter(category) else null
				}
			}.awaitAll()
			chapters.addAll(results.filterNotNull())
		}
		chapters.distinctBy { it.url }
			.sortedWith(compareBy<MangaChapter> { it.number }.thenBy { it.uploadDate }.thenBy { it.title.orEmpty() })
	}

	private suspend fun isBookDownloadable(bookId: Int, category: String): Boolean {
		val url = bookApiUrl(bookId, category)
		val book = try {
			webClient.httpGet(url, getApiHeaders()).parseJson()
		} catch (e: HttpStatusException) {
			if (e.statusCode == 401 || e.statusCode == 403 || e.statusCode == 404) return false
			throw e
		}
		return book.getBooleanOrDefault("hasEpubMapping", false) && !book.isLockedOrPaid()
	}

	private fun BookCandidate.toMangaChapter(category: String): MangaChapter {
		val url = bookPath(id, category)
		return MangaChapter(
			id = generateUid(url),
			title = title,
			number = number,
			volume = 0,
			url = url,
			scanlator = null,
			uploadDate = uploadDate,
			branch = null,
			source = source,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val route = parseRoute(page.url, "book")
			?: throw ParseException("Unexpected Bunkobon book URL", page.url)
		val publicUrl = bookPageUrl(route.id, route.category)
		if (!isBookDownloadable(route.id, route.category)) {
			throw ParseException("This Bunkobon volume is locked or has no public EPUB", publicUrl)
		}

		val epubUrl = readerEpubUrl(route.id, route.category)
		return webClient.httpGet(epubUrl, getEpubHeaders()).use { response ->
			val epub = EpubReader.parseIndexed(response.body.bytes(), epubUrl.toString())
			val html = epub.renderFullBookHtml(context)
			if (html.isBlank()) {
				throw ParseException("Bunkobon EPUB contains no readable text", epubUrl.toString())
			}
			context.htmlPageUrl(html)
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (!isBunkobonHost(link.host)) return null
		val path = link.pathSegments.firstOrNull()
		if (path == "series") {
			val route = parseRoute(link.toString(), "series") ?: return null
			val series = webClient.httpGet(seriesApiUrl(route.id, route.category), getApiHeaders()).parseJson()
			return series.toManga(route.id, route.category)
		}
		if (path != "book" && path != "reader") return null
		val route = parseRoute(link.toString(), path) ?: return null
		val book = try {
			webClient.httpGet(bookApiUrl(route.id, route.category), getApiHeaders()).parseJson()
		} catch (e: HttpStatusException) {
			if (e.statusCode == 401 || e.statusCode == 403 || e.statusCode == 404) return null
			throw e
		}
		val seriesId = book.optJSONObject("series")?.getIntOrNull("id")?.takeIf { it > 0 } ?: return null
		val series = webClient.httpGet(seriesApiUrl(seriesId, route.category), getApiHeaders()).parseJson()
		return series.toManga(seriesId, route.category)
	}

	private fun JSONObject.toManga(seriesId: Int, category: String): Manga? {
		val title = getStringOrNull("title")?.trim()?.nullIfEmpty() ?: return null
		val url = seriesPath(seriesId, category)
		val tagArray = optJSONArray("tags")
		val tags = LinkedHashSet<MangaTag>()
		val facetNames = LinkedHashSet<String>()
		if (tagArray != null) {
			for (index in 0 until tagArray.length()) {
				val tag = tagArray.optJSONObject(index) ?: continue
				val kind = tag.getStringOrNull("ttype")?.lowercase(Locale.ROOT)
					?.takeIf { it == FACET_GENRE || it == FACET_TAG } ?: continue
				val value = tag.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: continue
				facetNames.add(normalizeFacet(value))
				tags.add(filterTag(kind, value))
			}
		}
		getStringOrNull("publication_status")?.trim()?.nullIfEmpty()?.let { status ->
			val normalized = normalizeFacet(status)
			facetNames.add(normalized)
			tags.add(statusTag(normalized))
		}
		tags.add(categoryTag(category))

		val rating = optJSONObject("rating")?.getDoubleOrDefault("score", 0.0)
			?.takeIf { it.isFinite() && it > 0.0 }
			?.div(10.0)
			?.toFloat()
			?.coerceIn(0f, 1f)
			?: RATING_UNKNOWN

		return Manga(
			id = generateUid("$category:$seriesId"),
			title = title,
			altTitles = this.getAlternativeTitles(title),
			url = url,
			publicUrl = seriesPageUrl(seriesId, category),
			rating = rating,
			contentRating = facetNames.toContentRating(),
			coverUrl = seriesCoverUrl(seriesId, category),
			largeCoverUrl = seriesCoverUrl(seriesId, category),
			tags = tags,
			state = getStringOrNull("publication_status").toMangaState(),
			authors = this.getAuthors(),
			description = this.getDescription(category),
			source = source,
		)
	}

	private fun JSONObject.getAlternativeTitles(primaryTitle: String): Set<String> = buildSet {
		val titles = optJSONArray("titles")
		if (titles != null) {
			for (index in 0 until titles.length()) {
				val item = titles.optJSONObject(index) ?: continue
				item.getStringOrNull("title")?.trim()?.nullIfEmpty()?.let(::add)
				item.getStringOrNull("romaji")?.trim()?.nullIfEmpty()?.let(::add)
			}
		}
		listOf("title_orig", "romaji", "romaji_orig").forEach { key ->
			getStringOrNull(key)?.trim()?.nullIfEmpty()?.let(::add)
		}
		getStringOrNull("aliases")?.split('|', ';', '\n')
			?.mapNotNullTo(this) { it.trim().nullIfEmpty() }
	}.filterNot { it.equals(primaryTitle, ignoreCase = true) }.toSet()

	private fun JSONObject.getAuthors(): Set<String> = buildSet {
		val staff = optJSONArray("staff") ?: return@buildSet
		for (index in 0 until staff.length()) {
			val person = staff.optJSONObject(index) ?: continue
			if (!person.getStringOrNull("role_type").equals("author", ignoreCase = true)) continue
			val name = person.getStringOrNull("romaji")?.trim()?.nullIfEmpty()
				?: person.getStringOrNull("name")?.trim()?.nullIfEmpty()
			name?.let(::add)
		}
	}

	private fun JSONObject.getDescription(category: String): String? {
		val bookDescription = optJSONObject("book_description")
		val localized = if (category == CATEGORY_JP) {
			bookDescription?.getStringOrNull("description_ja")?.nullIfEmpty()
				?: getStringOrNull("description_ja")?.nullIfEmpty()
		} else {
			null
		}
		val raw = localized
			?: bookDescription?.getStringOrNull("description")?.nullIfEmpty()
			?: getStringOrNull("description")?.nullIfEmpty()
			?: return null
		val withoutSourceNote = raw.replace(SOURCE_NOTE_REGEX) { "From ${it.groupValues[1]}" }
		return Jsoup.parseBodyFragment(withoutSourceNote).text().trim().nullIfEmpty()
	}

	private fun JSONObject.isLockedOrPaid(): Boolean =
		getBooleanOrDefault("locked", false) ||
			getBooleanOrDefault("hidden", false) ||
			getBooleanOrDefault("paid", false) ||
			getBooleanOrDefault("is_paid", false) ||
			getBooleanOrDefault("isPaid", false) ||
			getBooleanOrDefault("is_locked", false) ||
			getBooleanOrDefault("isLocked", false) ||
			getBooleanOrDefault("premium", false) ||
			getBooleanOrDefault("is_premium", false) ||
			getBooleanOrDefault("isPremium", false) ||
			getBooleanOrDefault("paywall", false) ||
			getBooleanOrDefault("isPaywalled", false)

	private fun String?.toMangaState(): MangaState? = when (this?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete" -> MangaState.FINISHED
		"hiatus", "stalled" -> MangaState.PAUSED
		"cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun Set<String>.toContentRating(): ContentRating? = when {
		any { it in ADULT_TAGS } -> ContentRating.ADULT
		any { it in SUGGESTIVE_TAGS } -> ContentRating.SUGGESTIVE
		else -> null
	}

	private fun parseDateMillis(value: Any?): Long {
		val raw = when (value) {
			is Number -> value.toLong().toString()
			is String -> value
			else -> return 0L
		}
		val digits = raw.filter { it.isDigit() }.take(8)
		if (digits.length != 8) return 0L
		return runCatching {
			LocalDate.parse(digits, DateTimeFormatter.BASIC_ISO_DATE)
				.atStartOfDay(ZoneOffset.UTC)
				.toInstant()
				.toEpochMilli()
		}.getOrDefault(0L)
	}

	private fun parseFacetTag(tag: MangaTag): FilterFacet? {
		val separator = tag.key.indexOf(':')
		if (separator <= 0 || separator == tag.key.lastIndex) return null
		val kind = tag.key.substring(0, separator)
		if (kind !in FILTER_FACETS) return null
		val value = normalizeFacet(tag.key.substring(separator + 1)).nullIfEmpty() ?: return null
		return FilterFacet(kind, value)
	}

	private fun filterTag(kind: String, value: String): MangaTag {
		val normalized = normalizeFacet(value)
		val label = when (kind) {
			FACET_CATEGORY -> when (normalized) {
				CATEGORY_EN -> "Official English"
				CATEGORY_UT -> "Unofficial English"
				CATEGORY_JP -> "Japanese (日本語)"
				else -> value
			}
			else -> value.replaceFirstChar { it.titlecase(Locale.ROOT) }
		}
		val prefix = when (kind) {
			FACET_CATEGORY -> "Collection"
			FACET_STATUS -> "Status"
			FACET_GENRE -> "Genre"
			else -> "Tag"
		}
		return MangaTag(title = "$prefix: $label", key = "$kind:$normalized", source = source)
	}

	private fun categoryTag(value: String): MangaTag = filterTag(FACET_CATEGORY, value)

	private fun statusTag(value: String): MangaTag = filterTag(FACET_STATUS, value)

	private fun normalizeFacet(value: String): String = value.trim()
		.lowercase(Locale.ROOT)
		.replace(WHITESPACE_REGEX, " ")

	private fun normalizeCategory(value: String?): String? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"en", "t" -> CATEGORY_EN
		"ut", "mt" -> CATEGORY_UT
		"jp", "ja" -> CATEGORY_JP
		else -> null
	}

	private fun parseRoute(url: String, expectedPath: String): Route? {
		val httpUrl = url.toHttpUrlOrNull() ?: url.toAbsoluteUrl(domain).toHttpUrlOrNull() ?: return null
		if (!isBunkobonHost(httpUrl.host) || httpUrl.pathSegments.firstOrNull() != expectedPath) return null
		val id = httpUrl.pathSegments.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
		val category = normalizeCategory(httpUrl.pathSegments.getOrNull(2)) ?: return null
		return Route(id, category)
	}

	private fun isBunkobonHost(host: String): Boolean =
		host.equals(domain, ignoreCase = true) || host.equals("www.$domain", ignoreCase = true)

	private fun seriesApiUrl(id: Int, category: String): HttpUrl = apiUrl("series").newBuilder()
		.addQueryParameter("id", id.toString())
		.addQueryParameter("lang", category)
		.build()

	private fun bookApiUrl(id: Int, category: String): HttpUrl = apiUrl("books").newBuilder()
		.addQueryParameter("id", id.toString())
		.addQueryParameter("lang", category)
		.build()

	private fun readerEpubUrl(id: Int, category: String): HttpUrl = apiUrl("reader-epub").newBuilder()
		.addQueryParameter("id", id.toString())
		.addQueryParameter("lang", category)
		.build()

	private fun apiUrl(vararg segments: String): HttpUrl = "https://$domain/api".toHttpUrl().newBuilder()
		.apply { segments.forEach { addPathSegment(it) } }
		.build()

	private fun seriesPath(id: Int, category: String): String = "/series/$id/$category"

	private fun bookPath(id: Int, category: String): String = "/book/$id/$category"

	private fun seriesPageUrl(id: Int, category: String): String = seriesPath(id, category).toAbsoluteUrl(domain)

	private fun bookPageUrl(id: Int, category: String): String = bookPath(id, category).toAbsoluteUrl(domain)

	private fun seriesCoverUrl(id: Int, category: String): String =
		if (category == CATEGORY_JP) {
			"https://$domain/data/jp/covers/$id.webp"
		} else {
			"https://$domain/data/official/covers/$id.webp"
		}

	private data class Route(val id: Int, val category: String)

	private data class FilterFacet(val kind: String, val value: String)

	private data class BookCandidate(
		val id: Int,
		val title: String,
		val number: Float,
		val uploadDate: Long,
	)

	private companion object {
		const val PAGE_SIZE = 80
		const val MAX_PARALLEL_BOOK_CHECKS = 4

		const val CATEGORY_EN = "en"
		const val CATEGORY_UT = "ut"
		const val CATEGORY_JP = "jp"
		const val FACET_CATEGORY = "category"
		const val FACET_STATUS = "status"
		const val FACET_GENRE = "genre"
		const val FACET_TAG = "tag"

		val CATEGORY_VALUES = listOf(CATEGORY_EN, CATEGORY_UT, CATEGORY_JP)
		val DEFAULT_STATUS_VALUES = listOf("ongoing", "completed", "hiatus", "stalled", "cancelled", "unknown")
		val FILTER_FACETS = setOf(FACET_CATEGORY, FACET_STATUS, FACET_GENRE, FACET_TAG)
		val ADULT_TAGS = setOf("hentai", "adult", "explicit")
		val SUGGESTIVE_TAGS = setOf("ecchi", "mature")
		val WHITESPACE_REGEX = Regex("\\s+")
		val SOURCE_NOTE_REGEX = Regex("""\[From \[([^\]]+)]\([^)]+\)]""", RegexOption.IGNORE_CASE)
	}
}

private fun JSONObject.getIntOrNull(name: String): Int? =
	if (has(name) && !isNull(name)) opt(name)?.toString()?.toIntOrNull() else null
