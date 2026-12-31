package org.koitharu.kotatsu.parsers.site.id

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
import org.koitharu.kotatsu.parsers.util.parseJsonArray
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.time.Instant
import java.util.EnumSet

@MangaSourceParser("KOMIKU", "Komiku", "id")
internal class Komiku(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.KOMIKU, 24) {

	override val configKeyDomain = ConfigKey.Domain("komiku.to", "komiku.org")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isMultipleTagsSupported = true,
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
		val query = filter.query?.trim().orEmpty()
		val url = urlBuilder().apply {
			if (query.isNotEmpty()) {
				addPathSegments("api/search")
				addQueryParameter("q", query)
			} else {
				addPathSegments("api/comics")
				addQueryParameter(
					"sort",
					when (order) {
						SortOrder.UPDATED -> "latest"
						SortOrder.NEWEST -> "new"
						SortOrder.POPULARITY -> "popular"
						SortOrder.POPULARITY_WEEK -> "trending"
						SortOrder.ALPHABETICAL -> "title"
						else -> "latest"
					},
				)
				if (filter.tags.isNotEmpty()) {
					addQueryParameter("genre", filter.tags.joinToString(",") { it.key })
				}
				filter.states.oneOrThrowIfMany()?.let { state ->
					when (state) {
						MangaState.ONGOING -> "ongoing"
						MangaState.FINISHED -> "completed"
						MangaState.PAUSED -> "hiatus"
						else -> null
					}
				}?.let { addQueryParameter("status", it) }
				val types = filter.types.mapNotNull { type ->
					when (type) {
						ContentType.MANGA -> "manga"
						ContentType.MANHWA -> "manhwa"
						ContentType.MANHUA -> "manhua"
						else -> null
					}
				}
				if (types.isNotEmpty()) {
					addQueryParameter("tipe", types.joinToString(","))
				}
			}
			addQueryParameter("page", page.toString())
		}.build()

		val json = webClient.httpGet(url).parseJson()
		return json.optJSONArray("items")?.mapJSONNotNull { parseManga(it) }.orEmpty()
	}

	override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
		val slug = manga.url.removePrefix("/manga/").trimEnd('/')
		val comicDeferred = async {
			val url = urlBuilder().addPathSegments("api/comics").addPathSegment(slug).build()
			webClient.httpGet(url).parseJson().getJSONObject("comic")
		}
		val chaptersDeferred = async {
			val url = urlBuilder().addPathSegments("api/comics").addPathSegment(slug).addPathSegment("chapters").build()
			webClient.httpGet(url).parseJson().optJSONArray("chapters")
		}

		val comic = comicDeferred.await()
		val chapters = chaptersDeferred.await()?.mapChapters(reversed = false) { index, ch ->
			val chSlug = ch.getStringOrNull("slug") ?: return@mapChapters null
			val url = "/$slug-${chSlug.replace('.', '-')}/"
			MangaChapter(
				id = generateUid(url),
				title = "Chapter ${chSlug.removePrefix("chapter-")}",
				number = ch.getFloatOrDefault("number", index + 1f),
				volume = 0,
				url = url,
				scanlator = null,
				uploadDate = parseIsoDate(ch.getStringOrNull("published_at")),
				branch = null,
				source = source,
			)
		}.orEmpty()

		val authors = setOfNotNull(
			comic.optJSONObject("creator")?.let {
				it.getStringOrNull("display_name") ?: it.getStringOrNull("username")
			},
		)

		manga.copy(
			title = comic.getStringOrNull("title") ?: manga.title,
			altTitles = comic.optJSONArray("alt_titles")?.toStringSet().orEmpty().ifEmpty { manga.altTitles },
			rating = parseRating(comic).takeIf { it != RATING_UNKNOWN } ?: manga.rating,
			coverUrl = parseCoverUrl(comic) ?: manga.coverUrl,
			description = comic.getStringOrNull("synopsis") ?: manga.description,
			tags = parseTags(comic).ifEmpty { manga.tags },
			state = parseState(comic) ?: manga.state,
			authors = authors.ifEmpty { manga.authors },
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val match = CHAPTER_URL_REGEX.matchEntire(chapter.url)
			?: throw ParseException("Invalid chapter URL: ${chapter.url}", chapter.url)
		val (slug, number, decimal) = match.destructured
		val chapterNumber = if (decimal.isEmpty()) number else "$number.$decimal"
		val url = urlBuilder()
			.addPathSegments("api/comics")
			.addPathSegment(slug)
			.addPathSegment("chapters")
			.addPathSegment(chapterNumber)
			.addPathSegment("pages")
			.build()

		val json = webClient.httpGet(url).parseJson()
		return json.optJSONArray("pages")?.mapJSONNotNull { page ->
			val src = page.getStringOrNull("src") ?: return@mapJSONNotNull null
			MangaPage(
				id = generateUid(src),
				url = src,
				preview = null,
				source = source,
			)
		}.orEmpty()
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.pathSegments.firstOrNull() != "manga") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		val url = "/manga/$slug/"
		return resolver.resolveManga(this, url = url, id = generateUid(url))
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val url = urlBuilder().addPathSegments("api/taxonomies").build()
		val genreTaxonomy = webClient.httpGet(url).parseJsonArray()
			.asTypedList<JSONObject>()
			.firstOrNull { it.getStringOrNull("key") == "genre" }
			?: return emptySet()
		// Some genres share a display name under different slugs; keep the one with the most titles
		return genreTaxonomy.optJSONArray("terms")
			?.asTypedList<JSONObject>()
			?.filter { it.getIntOrDefault("object_count", 0) > 0 && !it.getStringOrNull("slug").isNullOrBlank() }
			?.groupBy { (it.getStringOrNull("name") ?: it.getString("slug")).trim().lowercase(sourceLocale) }
			?.values
			?.mapNotNullTo(linkedSetOf()) { terms ->
				val term = terms.maxByOrNull { it.getIntOrDefault("object_count", 0) } ?: return@mapNotNullTo null
				val slug = term.getStringOrNull("slug") ?: return@mapNotNullTo null
				val name = term.getStringOrNull("name")?.trim() ?: slug
				MangaTag(
					key = slug,
					title = name.toTitleCase(sourceLocale),
					source = source,
				)
			}
			.orEmpty()
	}

	private fun parseManga(obj: JSONObject): Manga? {
		val slug = obj.getStringOrNull("slug") ?: return null
		val title = obj.getStringOrNull("title") ?: return null
		val url = "/manga/$slug/"
		return Manga(
			id = generateUid(url),
			title = title,
			altTitles = emptySet(),
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			rating = parseRating(obj),
			contentRating = null,
			coverUrl = parseCoverUrl(obj),
			tags = parseTags(obj),
			state = parseState(obj),
			authors = emptySet(),
			source = source,
		)
	}

	private fun parseCoverUrl(obj: JSONObject): String? {
		val variants = obj.optJSONObject("thumbnail")?.optJSONObject("variants") ?: return null
		return variants.keys().asSequence().firstNotNullOfOrNull { variants.getStringOrNull(it) }
	}

	private fun parseState(obj: JSONObject): MangaState? = when (obj.optJSONObject("status")?.getStringOrNull("slug")) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"hiatus" -> MangaState.PAUSED
		else -> null
	}

	private fun parseRating(obj: JSONObject): Float {
		val stats = obj.optJSONObject("stats") ?: return RATING_UNKNOWN
		val count = stats.getIntOrDefault("rating_count", 0)
		val avg = stats.getFloatOrDefault("rating_avg", 0f)
		return if (count > 0 && avg > 0f) (avg / 5f).coerceIn(0f, 1f) else RATING_UNKNOWN
	}

	private fun parseTags(obj: JSONObject): Set<MangaTag> = obj.optJSONArray("genres")?.mapJSONNotNullToSet { genre ->
		val key = genre.getStringOrNull("slug") ?: return@mapJSONNotNullToSet null
		val name = genre.getStringOrNull("name") ?: key
		MangaTag(
			key = key,
			title = name.toTitleCase(sourceLocale),
			source = source,
		)
	}.orEmpty()

	private fun parseIsoDate(raw: String?): Long {
		if (raw.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
	}

	private companion object {
		val CHAPTER_URL_REGEX = Regex("""/(.+)-chapter-0*(\d+)(?:[.-](\d+))?/?""")
	}
}
