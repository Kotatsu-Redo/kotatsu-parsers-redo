package org.koitharu.kotatsu.parsers.site.ja

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Headers
import okhttp3.HttpUrl
import org.json.JSONObject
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
import org.koitharu.kotatsu.parsers.util.json.asTypedList
import org.koitharu.kotatsu.parsers.util.json.getFloatOrDefault
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNullToSet
import org.koitharu.kotatsu.parsers.util.json.toStringSet
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.time.Instant
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("RAWKUMA", "Rawkuma", "ja")
internal class Rawkuma(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.RAWKUMA, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("rawkuma.net")

	override val sourceLocale: Locale = Locale.ENGLISH

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = false,
		)

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Referer", "https://$domain/")
		.build()

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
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

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val (sort, sortOrder) = when (order) {
			SortOrder.UPDATED -> "updated" to "desc"
			SortOrder.NEWEST -> "created" to "desc"
			SortOrder.POPULARITY -> "views" to "desc"
			SortOrder.ALPHABETICAL -> "title" to "asc"
			SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
			else -> "updated" to "desc"
		}
		val url = urlBuilder().apply {
			addPathSegments("api/v1/series")
			filter.query?.trim()?.nullIfEmpty()?.let { addQueryParameter("q", it) }
			filter.tags.oneOrThrowIfMany()?.let { addQueryParameter("genre", it.key) }
			filter.states.oneOrThrowIfMany()?.let { state ->
				when (state) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "completed"
					MangaState.PAUSED -> "hiatus"
					else -> null
				}
			}?.let { addQueryParameter("status", it) }
			filter.types.oneOrThrowIfMany()?.let { type ->
				when (type) {
					ContentType.MANGA -> "manga"
					ContentType.MANHWA -> "manhwa"
					ContentType.MANHUA -> "manhua"
					else -> null
				}
			}?.let { addQueryParameter("type", it) }
			addQueryParameter("sort", sort)
			addQueryParameter("order", sortOrder)
			addQueryParameter("page", page.toString())
			addQueryParameter("limit", pageSize.toString())
		}.build()

		val json = webClient.httpGet(url).parseJson()
		return json.optJSONArray("data")?.mapJSONNotNull { parseManga(it) }.orEmpty()
	}

	override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
		val slug = manga.url.removePrefix("/series/").removePrefix("/manga/").trimEnd('/')
		val detailDeferred = async {
			val url = urlBuilder().addPathSegments("api/v1/series").addPathSegment(slug).build()
			webClient.httpGet(url).parseJson().getJSONObject("data")
		}
		val chaptersDeferred = async {
			val url = urlBuilder()
				.addPathSegments("api/v1/series")
				.addPathSegment(slug)
				.addPathSegment("chapters")
				.addQueryParameter("view", "index")
				.build()
			webClient.httpGet(url).parseJson().optJSONArray("data")
		}

		val detail = detailDeferred.await()
		val chapters = chaptersDeferred.await()?.mapChapters(reversed = true) { index, ch ->
			val rawNumber = ch.opt("number")?.takeUnless { it == JSONObject.NULL }?.toString()?.removeSuffix(".0")
				?: return@mapChapters null
			val number = ch.getFloatOrDefault("number", index + 1f)
			val url = "/series/$slug/chapter/$rawNumber"
			val chTitle = ch.getStringOrNull("title")
			MangaChapter(
				id = generateUid(url),
				title = if (chTitle != null) "Chapter $rawNumber: $chTitle" else "Chapter $rawNumber",
				number = number,
				volume = 0,
				url = url,
				scanlator = null,
				uploadDate = parseIsoDate(ch.getStringOrNull("publishedAt")),
				branch = null,
				source = source,
			)
		}.orEmpty()

		val tags = detail.optJSONArray("genres")?.mapJSONNotNullToSet { item ->
			val key = item.getStringOrNull("slug") ?: return@mapJSONNotNullToSet null
			val name = item.getStringOrNull("name") ?: key
			MangaTag(key = key, title = name.toTitleCase(sourceLocale), source = source)
		}.orEmpty()

		val authors = buildSet {
			detail.optJSONArray("authors")?.mapJSONNotNullToSet { it.getStringOrNull("name") }?.let(::addAll)
			detail.optJSONArray("artists")?.mapJSONNotNullToSet { it.getStringOrNull("name") }?.let(::addAll)
		}

		manga.copy(
			title = detail.getStringOrNull("title") ?: manga.title,
			altTitles = detail.optJSONArray("altTitles")?.toStringSet().orEmpty().ifEmpty { manga.altTitles },
			rating = parseRating(detail).takeIf { it != RATING_UNKNOWN } ?: manga.rating,
			coverUrl = detail.getStringOrNull("coverUrl") ?: manga.coverUrl,
			largeCoverUrl = detail.getStringOrNull("backdropUrl") ?: manga.largeCoverUrl,
			description = detail.getStringOrNull("synopsis") ?: manga.description,
			tags = tags.ifEmpty { manga.tags },
			state = parseState(detail) ?: manga.state,
			authors = authors.ifEmpty { manga.authors },
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val match = CHAPTER_URL_REGEX.matchEntire(chapter.url)
			?: throw ParseException("Invalid chapter URL: ${chapter.url}", chapter.url)
		val (slug, chapterNumber) = match.destructured
		val url = urlBuilder()
			.addPathSegments("api/v1/series")
			.addPathSegment(slug)
			.addPathSegment("chapters")
			.addPathSegment(chapterNumber)
			.build()

		val images = webClient.httpGet(url).parseJson()
			.optJSONObject("data")
			?.optJSONArray("images")
			?.asTypedList<JSONObject>()
			?.sortedBy { it.getIntOrDefault("imageIndex", 0) }
			.orEmpty()

		return images.mapNotNull { img ->
			val imageUrl = img.getStringOrNull("url") ?: return@mapNotNull null
			MangaPage(
				id = generateUid(imageUrl),
				url = imageUrl,
				preview = null,
				source = source,
			)
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val first = link.pathSegments.firstOrNull()
		if (first != "series" && first != "manga") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		val url = "/series/$slug"
		return resolver.resolveManga(this, url = url, id = generateUid(url))
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val url = urlBuilder().addPathSegments("api/v1/genres").build()
		val data = webClient.httpGet(url).parseJson().optJSONArray("data") ?: return emptySet()
		return data.asTypedList<JSONObject>()
			.filter { (it.getStringOrNull("seriesCount")?.toIntOrNull() ?: 0) > 0 }
			.groupBy { (it.getStringOrNull("name") ?: it.getStringOrNull("slug").orEmpty()).trim().lowercase(sourceLocale) }
			.values
			.mapNotNullTo(linkedSetOf()) { terms ->
				val term = terms.maxByOrNull { it.getStringOrNull("seriesCount")?.toIntOrNull() ?: 0 }
					?: return@mapNotNullTo null
				val slug = term.getStringOrNull("slug") ?: return@mapNotNullTo null
				val name = term.getStringOrNull("name")?.trim() ?: slug
				MangaTag(
					key = slug,
					title = name.toTitleCase(sourceLocale),
					source = source,
				)
			}
	}

	private fun parseManga(obj: JSONObject): Manga? {
		val slug = obj.getStringOrNull("slug") ?: return null
		val title = obj.getStringOrNull("title") ?: return null
		val url = "/series/$slug"
		return Manga(
			id = generateUid(url),
			title = title,
			altTitles = emptySet(),
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			rating = parseRating(obj),
			contentRating = null,
			coverUrl = obj.getStringOrNull("coverUrl"),
			tags = emptySet(),
			state = parseState(obj),
			authors = emptySet(),
			source = source,
		)
	}

	private fun parseState(obj: JSONObject): MangaState? = when (obj.getStringOrNull("status")?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"hiatus" -> MangaState.PAUSED
		else -> null
	}

	private fun parseRating(obj: JSONObject): Float {
		val raw = obj.getStringOrNull("rating")?.toFloatOrNull() ?: obj.getFloatOrDefault("rating", -1f)
		return if (raw > 0f) (raw / 10f).coerceIn(0f, 1f) else RATING_UNKNOWN
	}

	private fun parseIsoDate(raw: String?): Long {
		if (raw.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
	}

	private companion object {
		val CHAPTER_URL_REGEX = Regex("""/series/([^/]+)/chapter/([^/]+)/?""")
	}
}
