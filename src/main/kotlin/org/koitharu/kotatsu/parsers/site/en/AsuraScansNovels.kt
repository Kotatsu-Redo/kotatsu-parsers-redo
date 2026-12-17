package org.koitharu.kotatsu.parsers.site.en

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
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
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.htmlPageUrl
import org.koitharu.kotatsu.parsers.util.json.getDoubleOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseSafe
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toChapterHtml
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("ASURASCANS_NOVELS", "Asura Novels", "en", ContentType.NOVEL)
internal class AsuraScansNovels(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.ASURASCANS_NOVELS, pageSize = PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("asurascans.com")

	private val apiUrl get() = "https://api.$domain/api"

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	@Volatile
	private var cachedGenreOptions: Set<MangaTag>? = null

	@Volatile
	private var genreTagsById: Map<Int, MangaTag> = emptyMap()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isMultipleTagsSupported = true,
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
		availableTags = fetchGenreOptions(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
		),
	)

	private suspend fun fetchGenreOptions(): Set<MangaTag> {
		cachedGenreOptions?.let { return it }
		val genres = webClient.httpGet("$apiUrl/genres").parseJson().optJSONArray("data")
		val byId = LinkedHashMap<Int, MangaTag>()
		if (genres != null) {
			for (index in 0 until genres.length()) {
				val json = genres.optJSONObject(index) ?: continue
				val title = json.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: continue
				val key = json.getStringOrNull("slug")?.trim()?.nullIfEmpty() ?: title.toGenreSlug()
				val tag = MangaTag(title = title, key = key, source = source)
				val id = json.optInt("id", INVALID_ID)
				if (id != INVALID_ID) byId[id] = tag
			}
		}
		val result = LinkedHashSet(byId.values)
		genreTagsById = byId
		cachedGenreOptions = result
		return result
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = "$apiUrl/novel-series".toHttpUrl().newBuilder().apply {
			addQueryParameter("limit", pageSize.toString())
			addQueryParameter("offset", ((page - 1).coerceAtLeast(0) * pageSize).toString())

			filter.query?.trim()?.nullIfEmpty()?.let { addQueryParameter("search", it) }
			if (filter.tags.isNotEmpty()) {
				addQueryParameter("genres", filter.tags.joinToString(",") { it.key })
			}
			filter.states.oneOrThrowIfMany()?.toApiStatus()?.let { addQueryParameter("status", it) }

			val (sort, direction) = order.toApiSort()
			addQueryParameter("sort", sort)
			direction?.let { addQueryParameter("order", it) }
		}.build()

		val data = webClient.httpGet(url).parseJson().optJSONArray("data") ?: return emptyList()
		return data.mapJSONNotNull { it.toManga() }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.toSeriesSlug()
		val response = webClient.httpGet(seriesApiUrl(slug)).parseJson()
		val series = response.optJSONObject("series")
			?: throw ParseException("Novel details are missing", manga.publicUrl)
		val details = series.toManga()
			?: throw ParseException("Novel metadata is incomplete", manga.publicUrl)
		val dateFormat = newDateFormat()
		val chapters = response.optJSONArray("chapters")
			?.mapJSONNotNull { it.toChapter(slug, dateFormat) }
			.orEmpty()
			.sortedWith(compareBy<MangaChapter> { it.number }.thenBy { it.uploadDate })

		return manga.copy(
			title = details.title,
			altTitles = details.altTitles,
			publicUrl = details.publicUrl,
			rating = details.rating,
			contentRating = details.contentRating,
			coverUrl = details.coverUrl ?: manga.coverUrl,
			largeCoverUrl = details.largeCoverUrl ?: manga.largeCoverUrl,
			tags = details.tags,
			state = details.state,
			authors = details.authors,
			description = details.description,
			chapters = chapters,
		)
	}

	private fun JSONObject.toManga(): Manga? {
		val slug = getStringOrNull("slug")?.trim()?.nullIfEmpty() ?: return null
		val title = getStringOrNull("title")?.trim()?.nullIfEmpty() ?: return null
		val url = "/novels/$slug"
		val cover = getStringOrNull("cover_url")?.trim()?.nullIfEmpty()?.toAbsoluteUrl(domain)
		val rating = getDoubleOrDefault("rating", 0.0)
			.takeIf { it > 0.0 }
			?.div(10.0)
			?.toFloat()
			?.coerceIn(0f, 1f)
			?: RATING_UNKNOWN
		val altTitles = getStringOrNull("alternative_titles")
			?.split('•')
			?.mapNotNullTo(LinkedHashSet()) { it.trim().nullIfEmpty() }
			?.filterNotTo(LinkedHashSet()) { it.equals(title, ignoreCase = true) }
			.orEmpty()
		val description = getStringOrNull("description")?.toPlainDescription()

		return Manga(
			id = generateUid(url),
			title = title,
			altTitles = altTitles,
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			rating = rating,
			contentRating = null,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = parseGenreTags(),
			state = getStringOrNull("status").toMangaState(),
			authors = setOfNotNull(getStringOrNull("author")?.trim()?.nullIfEmpty()),
			description = description,
			source = source,
		)
	}

	private fun JSONObject.parseGenreTags(): Set<MangaTag> {
		val result = LinkedHashSet<MangaTag>()
		val ids = optJSONArray("genre_ids")
		if (ids != null) {
			for (index in 0 until ids.length()) {
				genreTagsById[ids.optInt(index, INVALID_ID)]?.let(result::add)
			}
		}
		if (result.isNotEmpty()) return result

		val names = optJSONArray("genres") ?: return emptySet()
		for (index in 0 until names.length()) {
			val title = names.optString(index).trim().nullIfEmpty() ?: continue
			val tag = cachedGenreOptions?.firstOrNull { it.title.equals(title, ignoreCase = true) }
				?: MangaTag(title = title, key = title.toGenreSlug(), source = source)
			result.add(tag)
		}
		return result
	}

	private fun JSONObject.isLockedOrPaid(): Boolean =
		optBoolean("is_locked") || optBoolean("is_paid") || optBoolean("is_premium") ||
			getDoubleOrDefault("shard_cost", 0.0) > 0.0

	private fun JSONObject.toChapter(slug: String, dateFormat: SimpleDateFormat): MangaChapter? {
		// Locked and paid chapters are intentionally not exposed in the chapter list.
		if (isLockedOrPaid()) return null
		val number = getDoubleOrDefault("number", Double.NaN)
		if (!number.isFinite() || number < 0.0) return null
		val numberText = number.toPlainChapterNumber()
		val url = "/novels/$slug/chapter/$numberText"
		val title = getStringOrNull("title")?.trim()?.nullIfEmpty()

		return MangaChapter(
			id = generateUid(url),
			title = title?.let { "Chapter $numberText: $it" } ?: "Chapter $numberText",
			number = number.toFloat(),
			volume = 0,
			url = url,
			scanlator = null,
			uploadDate = dateFormat.parseSafe(getStringOrNull("published_at")),
			branch = null,
			source = source,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val (rawSlug, chapterNumber) = chapterUrlRegex.find(page.url)?.destructured
			?: throw ParseException("Unexpected Asura Novels chapter URL", page.url)
		val slug = rawSlug.removeSiteToken()
		val json = webClient.httpGet(chapterApiUrl(slug, chapterNumber)).parseJson()
		if (json.isLockedOrPaid()) {
			throw ParseException("This Asura Novels chapter is locked and is not available to read", page.url)
		}
		val rawHtml = json.getStringOrNull("content_html")?.trim()?.nullIfEmpty()
			?: throw ParseException("Chapter content is empty", page.url)
		val baseUrl = page.url.toAbsoluteUrl(domain)
		return context.htmlPageUrl(cleanChapterHtml(rawHtml, baseUrl))
	}

	private fun cleanChapterHtml(html: String, baseUrl: String): String {
		val body = Jsoup.parseBodyFragment(html, baseUrl).body()
		var lastParagraph = body.select("p").lastOrNull()
		while (
			lastParagraph != null &&
			lastParagraph.text().contains("Back to homepage") &&
			lastParagraph.text().contains("Reporting chapter:")
		) {
			lastParagraph.remove()
			lastParagraph = body.select("p").lastOrNull()
		}
		return body.toChapterHtml(baseUrl)
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: okhttp3.HttpUrl): Manga? {
		if (link.pathSegments.firstOrNull() != "novels") return null
		val slug = link.pathSegments.getOrNull(1)?.removeSiteToken()?.nullIfEmpty() ?: return null
		return resolver.resolveManga(this, url = "/novels/$slug")
	}

	private fun seriesApiUrl(slug: String) = "$apiUrl/novel-series".toHttpUrl().newBuilder()
		.addPathSegment(slug)
		.build()

	private fun chapterApiUrl(slug: String, chapterNumber: String) =
		"$apiUrl/novel-series".toHttpUrl().newBuilder()
			.addPathSegment(slug)
			.addPathSegment("chapter")
			.addPathSegment(chapterNumber)
			.build()

	private fun String.toSeriesSlug(): String {
		val segments = substringBefore('?').substringBefore('#').split('/').filter(String::isNotEmpty)
		val novelsIndex = segments.indexOf("novels")
		val rawSlug = segments.getOrNull(novelsIndex + 1)
			?: throw ParseException("Unexpected Asura Novels series URL", this)
		return rawSlug.removeSiteToken()
			.nullIfEmpty()
			?: throw ParseException("Missing Asura Novels slug", this)
	}

	private fun String.removeSiteToken(): String = siteTokenRegex.replace(this, "")

	private fun String.toPlainDescription(): String? {
		val body = Jsoup.parseBodyFragment(this).body()
		val paragraphs = body.select("p").mapNotNull { it.text().trim().nullIfEmpty() }
		return (paragraphs.ifEmpty { listOf(body.text().trim()) })
			.joinToString("\n\n")
			.nullIfEmpty()
	}

	private fun String.toGenreSlug(): String =
		genreSlugRegex.replace(lowercase(Locale.ROOT), "-").trim('-')

	private fun String?.toMangaState(): MangaState? = when (this?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"complete", "completed", "finished" -> MangaState.FINISHED
		"hiatus", "paused" -> MangaState.PAUSED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun MangaState.toApiStatus(): String? = when (this) {
		MangaState.ONGOING -> "ongoing"
		MangaState.FINISHED -> "complete"
		MangaState.PAUSED -> "hiatus"
		MangaState.ABANDONED -> "dropped"
		else -> null
	}

	private fun SortOrder.toApiSort(): Pair<String, String?> = when (this) {
		SortOrder.POPULARITY -> "popular" to null
		SortOrder.UPDATED -> "update" to null
		SortOrder.RATING -> "rating" to null
		SortOrder.NEWEST -> "newest" to null
		SortOrder.ALPHABETICAL -> "name" to "asc"
		SortOrder.ALPHABETICAL_DESC -> "name" to "desc"
		else -> "popular" to null
	}

	private fun Double.toPlainChapterNumber(): String =
		BigDecimal.valueOf(this).stripTrailingZeros().toPlainString()

	private fun newDateFormat() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
		timeZone = TimeZone.getTimeZone("UTC")
	}

	private companion object {
		const val PAGE_SIZE = 20
		const val INVALID_ID = Int.MIN_VALUE
		val siteTokenRegex = Regex("""-[0-9a-f]{8}$""", RegexOption.IGNORE_CASE)
		val genreSlugRegex = Regex("[^\\p{L}\\p{N}]+")
		val chapterUrlRegex = Regex("""/novels/([^/]+)/chapter/([^/?#]+)""")
	}
}
