package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.AbstractMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.text.SimpleDateFormat
import java.util.*

@MangaSourceParser("IKIRU", "Ikiru", "id")
internal class Ikiru(context: MangaLoaderContext) :
	AbstractMangaParser(context, MangaParserSource.IKIRU) {

	override val configKeyDomain = ConfigKey.Domain("v1.ikiru.wtf")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ADDED,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isAuthorSearchSupported = false,
		)

	private val tagsMutex = Mutex()

	@Volatile
	private var cachedTags: Set<MangaTag>? = null

	@Volatile
	private var knownPageSize: Int = DEFAULT_PAGE_SIZE

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		// Enable WebView-based Cloudflare interception; do not override userAgentKey with desktop UA
		// so Turnstile fingerprint matches Android WebView when solving challenges.
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("User-Agent", config[userAgentKey])
		.add("Referer", "https://$domain/")
		.add("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
		.build()

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val builder = request.newBuilder()
		val existingUa = request.header("User-Agent")
		if (existingUa == null || existingUa.startsWith("okhttp/", ignoreCase = true)) {
			builder.header("User-Agent", config[userAgentKey])
		}
		if (request.header("Referer") == null) {
			builder.header("Referer", "https://$domain/")
		}
		return chain.proceed(builder.build())
	}

	override suspend fun getFavicons(): Favicons = Favicons(
		favicons = setOf(Favicon(FAVICON_URL, 180, null)),
		referer = "https://$domain/",
	)

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = getOrFetchTags(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	private suspend fun getOrFetchTags(): Set<MangaTag> {
		cachedTags?.let { return it }
		return tagsMutex.withLock {
			cachedTags?.let { return@withLock it }
			val tags = fetchTags()
			if (tags.isNotEmpty()) {
				cachedTags = tags
			}
			tags
		}
	}

	private suspend fun fetchTags(): Set<MangaTag> {
		val url = HttpUrl.Builder()
			.scheme("https")
			.host(domain)
			.addPathSegments("api/v1/genres")
			.build()
		val json = webClient.httpGet(url, apiHeaders()).parseJson()
		requireSuccess(json, url)
		val rawData = json.opt("data")
		val array = when (rawData) {
			is JSONArray -> rawData
			is JSONObject -> rawData.optJSONArray("genres") ?: rawData.optJSONArray("allGenres")
			else -> null
		} ?: return emptySet()

		return array.mapJSONNotNullToSet { item ->
			val slug = item.getStringOrNull("slug") ?: item.getStringOrNull("id") ?: return@mapJSONNotNullToSet null
			val name = item.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: slug
			MangaTag(
				title = name.toTitleCase(sourceLocale),
				key = slug,
				source = source,
			)
		}
	}

	override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val pageSize = knownPageSize.coerceAtLeast(1)
		val page = (offset / pageSize) + 1
		val sliceStart = offset % pageSize

		val url = buildSeriesListUrl(page, order, filter)
		val json = webClient.httpGet(url, apiHeaders()).parseJson()
		requireSuccess(json, url)

		val pagination = json.optJSONObject("pagination")
		val returnedPage = pagination?.getIntOrDefault("page", page) ?: page
		if (returnedPage < page) {
			return emptyList()
		}

		val array = extractSeriesArray(json) ?: return emptyList()
		val items = array.mapJSONNotNull(::parseSeriesSummary)
		if (items.isEmpty()) {
			return emptyList()
		}

		val explicitLimit = pagination?.let {
			it.getIntOrDefault("limit", it.getIntOrDefault("perPage", it.getIntOrDefault("pageSize", 0)))
		} ?: 0
		val hasNextPage = pagination?.getBooleanOrDefault("hasNextPage", false) ?: false
		if (explicitLimit > 0) {
			knownPageSize = explicitLimit
		} else if (page == 1 && hasNextPage) {
			knownPageSize = items.size
		}

		return if (sliceStart == 0) items else items.drop(sliceStart)
	}

	private fun buildSeriesListUrl(page: Int, order: SortOrder, filter: MangaListFilter): HttpUrl {
		return HttpUrl.Builder()
			.scheme("https")
			.host(domain)
			.addPathSegments("api/v1/series")
			.addQueryParameter("page", page.toString())
			.addQueryParameter("sort", mapSortOrder(order))
			.apply {
				val query = filter.query?.trim()
				if (!query.isNullOrEmpty()) {
					addQueryParameter("q", query)
				}
				if (filter.tags.isNotEmpty()) {
					addQueryParameter("genre", filter.tags.joinToString(",") { it.key })
				}
				if (filter.tagsExclude.isNotEmpty()) {
					addQueryParameter("exclude", filter.tagsExclude.joinToString(",") { it.key })
				}
				filter.types.oneOrThrowIfMany()?.let { contentType ->
					mapContentType(contentType)?.let { addQueryParameter("type", it) }
				}
				filter.states.oneOrThrowIfMany()?.let { state ->
					mapMangaState(state)?.let { addQueryParameter("status", it) }
				}
			}
			.build()
	}

	private fun extractSeriesArray(json: JSONObject): JSONArray? {
		return when (val data = json.opt("data")) {
			is JSONArray -> data
			is JSONObject -> data.optJSONArray("series") ?: data.optJSONArray("mangas")
			else -> null
		}
	}

	private fun parseSeriesSummary(item: JSONObject): Manga? {
		val slug = item.getStringOrNull("slug") ?: return null
		val relativeUrl = "/manga/$slug"
		val title = item.getStringOrNull("title")?.trim()?.nullIfEmpty() ?: slug
		val coverUrl = (item.getStringOrNull("coverUrl") ?: item.getStringOrNull("featuredImage"))
			?.toAbsoluteUrl(domain)
		val score = item.getDoubleOrDefault("rating", item.getDoubleOrDefault("score", -1.0))
		val rating = if (score > 0.0) (score / 10.0).toFloat().coerceIn(0f, 1f) else RATING_UNKNOWN
		val contentRating = if (item.has("isAdult")) {
			if (item.getBooleanOrDefault("isAdult", false)) ContentRating.ADULT else ContentRating.SAFE
		} else {
			null
		}

		return Manga(
			id = generateUid(relativeUrl),
			title = title,
			altTitles = emptySet(),
			url = relativeUrl,
			publicUrl = buildPublicUrl(slug),
			rating = rating,
			contentRating = contentRating,
			coverUrl = coverUrl,
			tags = parseSeriesTags(item),
			state = parseState(item.getStringOrNull("status")),
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = extractSlug(manga.url)
		val url = HttpUrl.Builder()
			.scheme("https")
			.host(domain)
			.addPathSegments("api/v1/series")
			.addPathSegment(slug)
			.build()

		val json = webClient.httpGet(url, apiHeaders()).parseJson()
		requireSuccess(json, url)
		val data = json.optJSONObject("data")
			?: throw ParseException("Missing series data", url.toString())

		val title = data.getStringOrNull("title")?.trim()?.nullIfEmpty() ?: manga.title
		val coverUrl = data.getStringOrNull("coverUrl")?.toAbsoluteUrl(domain) ?: manga.coverUrl
		val altTitles = data.optJSONArray("altTitles")
			?.toStringSet()
			?.mapNotNullTo(LinkedHashSet()) { alt ->
				alt.trim().takeIf { it.isNotEmpty() && !it.equals(title, ignoreCase = true) }
			}
			?: emptySet()

		val score = data.getDoubleOrDefault("rating", data.getDoubleOrDefault("score", -1.0))
		val rating = if (score > 0.0) (score / 10.0).toFloat().coerceIn(0f, 1f) else manga.rating
		val contentRating = if (data.getBooleanOrDefault("isAdult", false)) {
			ContentRating.ADULT
		} else {
			ContentRating.SAFE
		}

		val authors = LinkedHashSet<String>()
		addAuthorsField(data.opt("author"), authors)
		addAuthorsField(data.opt("artist"), authors)

		val description = data.getStringOrNull("synopsis")?.let { raw ->
			val text = if (raw.contains('<') && raw.contains('>')) {
				Jsoup.parseBodyFragment(raw).text()
			} else {
				raw
			}
			text.trim().nullIfEmpty()
		} ?: manga.description

		val tags = parseSeriesTags(data).ifEmpty { manga.tags }
		val state = parseState(data.getStringOrNull("status")) ?: manga.state

		val chaptersArray = when (val rawChapters = data.opt("chapters")) {
			is JSONArray -> rawChapters
			is JSONObject -> rawChapters.optJSONArray("chapters")
			else -> null
		} ?: JSONArray()

		val chapters = ArrayList<MangaChapter>(chaptersArray.length())
		val seenIds = HashSet<Long>(chaptersArray.length())
		for (i in 0 until chaptersArray.length()) {
			val ch = chaptersArray.optJSONObject(i) ?: continue
			val number = ch.getFloatOrDefault("chapterNumber", ch.getFloatOrDefault("number", (i + 1).toFloat()))
			val numberStr = formatChapterNumber(number)
			// Preserve legacy "/manga/<slug>/chapter-<n>" key so existing libraries keep read history
			val relUrl = "/manga/$slug/chapter-$numberStr"
			val chapterId = generateUid(relUrl)
			if (!seenIds.add(chapterId)) continue
			val uploadDate = parseDate(
				ch.getStringOrNull("publishedAt")
					?: ch.getStringOrNull("updatedAt")
					?: ch.getStringOrNull("createdAt"),
			)
			chapters.add(
				MangaChapter(
					id = chapterId,
					title = cleanChapterTitle(ch.getStringOrNull("title"), numberStr),
					number = number,
					volume = 0,
					url = relUrl,
					scanlator = null,
					uploadDate = uploadDate,
					branch = null,
					source = source,
				),
			)
		}
		chapters.sortBy(MangaChapter::number)

		return manga.copy(
			id = generateUid("/manga/$slug"),
			title = title,
			altTitles = altTitles,
			url = "/manga/$slug",
			publicUrl = buildPublicUrl(slug),
			rating = rating,
			contentRating = contentRating,
			coverUrl = coverUrl,
			description = description,
			tags = tags,
			state = state,
			authors = authors,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val (slug, number) = parseChapterKey(chapter.url)
		val url = HttpUrl.Builder()
			.scheme("https")
			.host(domain)
			.addPathSegments("api/v1/series")
			.addPathSegment(slug)
			.addPathSegment("chapters")
			.addPathSegment(number)
			.build()

		val json = webClient.httpGet(url, apiHeaders()).parseJson()
		requireSuccess(json, url)
		val pagesArray = json.optJSONObject("data")?.optJSONArray("pages")
			?: json.optJSONArray("data")
			?: throw ParseException("Missing chapter pages", url.toString())

		val indexedPages = ArrayList<Pair<Int, String>>(pagesArray.length())
		for (i in 0 until pagesArray.length()) {
			when (val entry = pagesArray.opt(i)) {
				is JSONObject -> {
					val imageUrl = (entry.getStringOrNull("imageUrl") ?: entry.getStringOrNull("filePath"))
						?.trim()
						?.nullIfEmpty()
						?: continue
					val pageNumber = entry.getIntOrDefault("pageNumber", i)
					indexedPages.add(pageNumber to imageUrl.toAbsoluteUrl(domain))
				}
				is String -> {
					val imageUrl = entry.trim().takeIf { it.isNotEmpty() } ?: continue
					indexedPages.add(i to imageUrl.toAbsoluteUrl(domain))
				}
			}
		}
		if (indexedPages.isEmpty()) {
			throw ParseException("No pages found for chapter", url.toString())
		}
		indexedPages.sortBy { it.first }

		return indexedPages.mapIndexed { idx, (pageNumber, imageUrl) ->
			MangaPage(
				id = generateUid("${chapter.url}#$pageNumber-$idx"),
				url = imageUrl,
				preview = null,
				source = source,
			)
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val host = link.host
		val isIkiruHost = host.equals(domain, ignoreCase = true) ||
			host.equals(BASE_DOMAIN, ignoreCase = true) ||
			host.endsWith(".$BASE_DOMAIN", ignoreCase = true)
		if (!isIkiruHost) return null

		val segments = link.pathSegments.filter { it.isNotEmpty() }
		if (segments.size < 2 || segments[0] !in LINK_PREFIXES) return null
		val slug = segments[1]
		val relativeUrl = "/manga/$slug"
		return getDetails(
			Manga(
				id = generateUid(relativeUrl),
				title = slug,
				altTitles = emptySet(),
				url = relativeUrl,
				publicUrl = buildPublicUrl(slug),
				rating = RATING_UNKNOWN,
				contentRating = null,
				coverUrl = null,
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			),
		)
	}

	private fun parseSeriesTags(jo: JSONObject): Set<MangaTag> {
		val array = jo.optJSONArray("genres")?.takeIf { it.length() > 0 }
			?: jo.optJSONArray("genreNames")
			?: return emptySet()
		val tagLookup = cachedTags?.associateBy { it.title.lowercase(Locale.ROOT) }.orEmpty()
		val result = LinkedHashSet<MangaTag>(array.length())
		for (i in 0 until array.length()) {
			when (val entry = array.opt(i)) {
				is JSONObject -> {
					val slug = entry.getStringOrNull("slug") ?: entry.getStringOrNull("id") ?: continue
					val name = entry.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: slug
					result.add(
						MangaTag(
							title = name.toTitleCase(sourceLocale),
							key = slug,
							source = source,
						),
					)
				}
				is String -> {
					val name = entry.trim().takeIf { it.isNotEmpty() } ?: continue
					val matched = tagLookup[name.lowercase(Locale.ROOT)]
					result.add(
						matched ?: MangaTag(
							title = name.toTitleCase(sourceLocale),
							key = name.lowercase(Locale.ROOT).replace(' ', '-'),
							source = source,
						),
					)
				}
			}
		}
		return result
	}

	private fun parseState(raw: String?): MangaState? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"hiatus" -> MangaState.PAUSED
		"cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun addAuthorsField(raw: Any?, destination: MutableSet<String>) {
		when (raw) {
			is String -> addAuthors(raw, destination)
			is JSONArray -> {
				for (i in 0 until raw.length()) {
					when (val item = raw.opt(i)) {
						is String -> addAuthors(item, destination)
						is JSONObject -> item.getStringOrNull("name")?.let { addAuthors(it, destination) }
					}
				}
			}
		}
	}

	private fun addAuthors(raw: String, destination: MutableSet<String>) {
		for (part in raw.split(',')) {
			val cleaned = part.trim()
			if (cleaned.isNotEmpty() && cleaned != "-") {
				destination.add(cleaned)
			}
		}
	}

	private fun parseChapterKey(url: String): Pair<String, String> {
		LEGACY_CHAPTER_REGEX.find(url)?.let { match ->
			return match.groupValues[1] to match.groupValues[2]
		}
		V1_CHAPTER_REGEX.find(url)?.let { match ->
			return match.groupValues[1] to match.groupValues[2]
		}
		throw ParseException("Invalid chapter url: $url", url)
	}

	private fun extractSlug(rawUrl: String): String {
		val path = rawUrl.trim().substringBefore('?').substringBefore('#')
		return when {
			path.contains("/manga/") -> path.substringAfter("/manga/").substringBefore('/')
			path.contains("/series/") -> path.substringAfter("/series/").substringBefore('/')
			else -> path.trim('/')
		}
	}

	private fun formatChapterNumber(number: Float): String {
		return if (number % 1.0f == 0.0f) {
			number.toInt().toString()
		} else {
			number.toString()
		}
	}

	private fun cleanChapterTitle(rawTitle: String?, numberStr: String): String {
		val raw = rawTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return "Chapter $numberStr"
		val matched = CHAPTER_TITLE_REGEX.findAll(raw).lastOrNull()?.value ?: return raw
		return if (matched.startsWith("chapter", ignoreCase = true)) {
			"Chapter${matched.substring(7)}"
		} else {
			matched
		}
	}

	private fun parseDate(raw: String?): Long {
		val str = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return 0L
		val normalized = when {
			str.endsWith("Z") -> str.dropLast(1) + "+0000"
			TIMEZONE_COLON_REGEX.containsMatchIn(str) -> TIMEZONE_COLON_REGEX.replace(str, "$1$2")
			else -> str
		}
		synchronized(DATE_FORMATS) {
			for (fmt in DATE_FORMATS) {
				val time = runCatching { fmt.parse(normalized)?.time }.getOrNull()
				if (time != null) return time
			}
		}
		return 0L
	}

	private fun requireSuccess(json: JSONObject, url: HttpUrl) {
		if (json.has("success") && !json.getBooleanOrDefault("success", true)) {
			throw ParseException(json.getStringOrNull("message") ?: "Request failed", url.toString())
		}
	}

	private fun mapSortOrder(order: SortOrder): String = when (order) {
		SortOrder.UPDATED -> "update"
		SortOrder.POPULARITY -> "popular"
		SortOrder.ADDED -> "added"
		SortOrder.RATING -> "rating"
		SortOrder.ALPHABETICAL -> "title"
		else -> "update"
	}

	private fun mapContentType(type: ContentType): String? = when (type) {
		ContentType.MANGA -> "Manga"
		ContentType.MANHWA -> "Manhwa"
		ContentType.MANHUA -> "Manhua"
		else -> null
	}

	private fun mapMangaState(state: MangaState): String? = when (state) {
		MangaState.ONGOING -> "Ongoing"
		MangaState.FINISHED -> "Completed"
		else -> null
	}

	private fun apiHeaders(): Headers = getRequestHeaders().newBuilder()
		.add("Accept", "application/json, text/plain, */*")
		.build()

	private fun buildPublicUrl(slug: String): String = "https://$domain/series/$slug"

	private companion object {
		const val BASE_DOMAIN = "ikiru.wtf"
		const val FAVICON_URL = "https://ikiru.id/afavicon-180.png"
		const val DEFAULT_PAGE_SIZE = 20

		val LINK_PREFIXES = setOf("series", "manga")
		val LEGACY_CHAPTER_REGEX = Regex("""/manga/([^/]+)/chapter-([\d.]+)/?$""")
		val V1_CHAPTER_REGEX = Regex("""/series/([^/]+)/chapters?/([\d.]+)/?$""")
		val CHAPTER_TITLE_REGEX = Regex("""(Chapter\s*[\d.]+(?:\s*[:\-].*)?)""", RegexOption.IGNORE_CASE)
		val TIMEZONE_COLON_REGEX = Regex("""([+-]\d{2}):(\d{2})$""")

		val DATE_FORMATS = arrayOf(
			SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US),
			SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US),
			SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).apply {
				timeZone = TimeZone.getTimeZone("UTC")
			},
			SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
				timeZone = TimeZone.getTimeZone("UTC")
			},
			SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
				timeZone = TimeZone.getTimeZone("UTC")
			},
		)
	}
}
