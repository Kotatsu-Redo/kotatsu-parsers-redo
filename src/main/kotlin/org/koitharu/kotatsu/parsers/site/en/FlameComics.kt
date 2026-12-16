package org.koitharu.kotatsu.parsers.site.en

import androidx.collection.ArraySet
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.SinglePageMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.TimeUnit

@MangaSourceParser("FLAMECOMICS", "FlameComics", "en")
internal class FlameComics(context: MangaLoaderContext) :
	SinglePageMangaParser(context, MangaParserSource.FLAMECOMICS) {

	private val commonPrefix = suspendLazy(initializer = ::fetchCommonPrefix)
	private val titleSeparatorRegex = Regex("[^\\p{L}\\p{N}]+")

	override val defaultSortOrder: SortOrder = SortOrder.UPDATED

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isYearSupported = true,
			isYearRangeSupported = true,
		)

	override val configKeyDomain = ConfigKey.Domain("flamecomics.xyz")

	override suspend fun getList(order: SortOrder, filter: MangaListFilter): List<Manga> {
		val entries = fetchBrowseSeries().mapJSONNotNull { jo ->
			val seriesId = jo.getSeriesIdOrNull() ?: return@mapJSONNotNull null
			val type = jo.getStringOrNull("type").toContentType() ?: return@mapJSONNotNull null
			if (type == ContentType.NOVEL) return@mapJSONNotNull null

			val manga = parseManga(jo)
			val entry = CatalogEntry(
				manga = manga,
				seriesId = seriesId,
				type = type,
				year = jo.getIntOrDefault("year", YEAR_UNKNOWN),
				popularityRank = jo.getIntOrDefault("popularityRank", Int.MAX_VALUE),
			)
			entry.takeIf { it.matches(filter) }
		}
		if (entries.isEmpty()) return emptyList()

		return when (order) {
			SortOrder.UPDATED -> {
				val latestUpdates = fetchLatestUpdateTimes(entries.mapTo(HashSet(entries.size)) { it.seriesId })
				entries.sortedWith(
					compareByDescending<CatalogEntry> { latestUpdates[it.seriesId] ?: 0L }
						.thenBy { it.manga.title.lowercase(Locale.ROOT) },
				)
			}

			SortOrder.POPULARITY -> entries.sortedWith(
				compareBy<CatalogEntry> { it.popularityRank }
					.thenBy { it.manga.title.lowercase(Locale.ROOT) },
			)

			SortOrder.ALPHABETICAL_DESC -> entries.sortedByDescending { it.manga.title.lowercase(Locale.ROOT) }
			else -> entries.sortedBy { it.manga.title.lowercase(Locale.ROOT) }
		}.map { it.manga }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val seriesId = manga.url.toLongOrNull()
			?: throw IllegalArgumentException("Invalid FlameComics series URL: ${manga.url}")
		return getDetailsImpl(seriesId)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val (seriesId, token) = chapter.url.split('?')
		val url = urlBuilder()
			.addPathSegment("_next")
			.addPathSegment("data")
			.addPathSegment(commonPrefix.get())
			.addPathSegment("series")
			.addPathSegment(seriesId)
			.addPathSegment("$token.json")
			.addQueryParameter("id", seriesId)
			.addQueryParameter("token", token)
			.build()
		val images = webClient.httpGet(url).parseJson().getJSONObject("pageProps")
			.getJSONObject("chapter")
			.getJSONObject("images")
			.entries<JSONObject>()
			.sortedBy { it.key.toIntOrNull() ?: Int.MAX_VALUE }
		return images.map { (i, jo) ->
			MangaPage(
				id = generateUid("$i|$token"),
				url = imageUrl(seriesId, token + "/" + jo.getString("name"), 1920),
				preview = imageUrl(seriesId, token + "/" + jo.getString("name"), 384),
				source = source,
			)
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.pathSegments.firstOrNull() != "series") return null
		val seriesId = link.pathSegments.getOrNull(1)?.toLongOrNull() ?: return null
		return getDetailsImpl(seriesId)
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val availableTags = ArraySet<MangaTag>()
		val availableStates = EnumSet.noneOf(MangaState::class.java)
		val availableContentTypes = EnumSet.noneOf(ContentType::class.java)

		val series = fetchBrowseSeries()
		for (index in 0 until series.length()) {
			val jo = series.getJSONObject(index)
			if (jo.getSeriesIdOrNull() == null) continue
			val type = jo.getStringOrNull("type").toContentType() ?: continue
			if (type == ContentType.NOVEL) continue

			jo.getTagNames().mapTo(availableTags) { it.toMangaTag() }
			availableContentTypes.add(type)
			jo.getStringOrNull("status").toMangaState()?.let(availableStates::add)
		}

		return MangaListFilterOptions(
			availableTags = availableTags,
			availableStates = availableStates,
			availableContentTypes = availableContentTypes,
		)
	}

	private suspend fun fetchBrowseSeries(): JSONArray = fetchPageProps("browse.json").getJSONArray("series")

	private suspend fun fetchLatestUpdateTimes(allowedSeriesIds: Set<Long>): Map<Long, Long> {
		val series = fetchPageProps("latest.json").getJSONArray("allSeries")
		return series.mapJSONNotNull { jo ->
			// latest.json can contain novel rows or other records that reuse an image-series ID.
			val rawType = jo.getStringOrNull("type")
			val type = rawType.toContentType()
			if (rawType != null && (type == null || type == ContentType.NOVEL)) return@mapJSONNotNull null
			val seriesId = jo.getSeriesIdOrNull() ?: return@mapJSONNotNull null
			if (seriesId !in allowedSeriesIds) return@mapJSONNotNull null
			val chapters = jo.optJSONArray("chapters") ?: return@mapJSONNotNull (seriesId to 0L)
			var latestRelease = 0L
			for (index in 0 until chapters.length()) {
				val releaseDate = chapters.optJSONObject(index)?.getLongOrDefault("release_date", 0L) ?: 0L
				if (releaseDate > latestRelease) latestRelease = releaseDate
			}
			seriesId to latestRelease
		}.toMap()
	}

	private suspend fun fetchPageProps(vararg pathSegments: String): JSONObject {
		val url = urlBuilder()
			.addPathSegment("_next")
			.addPathSegment("data")
			.addPathSegment(commonPrefix.get())
			.apply { pathSegments.forEach { addPathSegment(it) } }
			.build()
		return webClient.httpGet(url).parseJson().getJSONObject("pageProps")
	}

	private suspend fun fetchCommonPrefix(): String {
		val raw = webClient.httpGet(urlBuilder().build()).parseRaw()
		val regex = Regex("/_next/static/([^/]+)/_buildManifest\\.js")
		val prefix = raw.findGroupValue(regex)
		return checkNotNull(prefix) {
			"Unable to find common prefix in page. Looking for pattern: /_next/static/([^/]+)/_buildManifest\\.js\n" +
				"Page content sample: ${raw.take(1000)}"
		}
	}

	private fun imageUrl(seriesId: Any, url: String, width: Int) = urlBuilder()
		.addPathSegment("_next")
		.addPathSegment("image")
		.addQueryParameter(
			"url",
			urlBuilder("cdn")
				.addPathSegment("uploads")
				.addPathSegment("images")
				.addPathSegment("series")
				.addPathSegment(seriesId.toString())
				.addPathSegments(url)
				.build().toString(),
		)
		.addQueryParameter("w", width.toString())
		.addQueryParameter("q", "100")
		.build()
		.toString()

	private fun parseManga(jo: JSONObject): Manga {
		val seriesId = jo.getSeriesIdOrNull()
			?: throw IllegalArgumentException("Missing series_id in FlameComics record: ${jo.toString().take(300)}")
		val cover = jo.getStringOrNull("cover")
		val title = jo.getStringOrNull("title").orEmpty()
		return Manga(
			id = generateUid(seriesId),
			title = title,
			altTitles = jo.getStringValues("altTitles")
				.filterNotTo(LinkedHashSet()) { it.equals(title, ignoreCase = true) },
			url = seriesId.toString(),
			publicUrl = "https://${domain}/series/$seriesId",
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover?.let { imageUrl(seriesId, it, 384) },
			tags = jo.getTagNames().mapTo(LinkedHashSet()) { it.toMangaTag() },
			state = jo.getStringOrNull("status").toMangaState(),
			authors = jo.getStringValues("author").toSet(),
			largeCoverUrl = cover?.let { imageUrl(seriesId, it, 720) },
			description = jo.getStringOrNull("description"),
			source = source,
		)
	}

	private suspend fun getDetailsImpl(seriesId: Long): Manga {
		val url = urlBuilder()
			.addPathSegment("_next")
			.addPathSegment("data")
			.addPathSegment(commonPrefix.get())
			.addPathSegment("series")
			.addPathSegment("$seriesId.json")
			.addQueryParameter("id", seriesId.toString())
			.build()
		val pageProps = webClient.httpGet(url).parseJson().getJSONObject("pageProps")
		val json = pageProps.getJSONObject("series")
		val chapters = pageProps.getJSONArray("chapters")
		val orderedChapters = chapters.mapJSONIndexed { index, jo ->
			val number = jo.getFloatOrDefault("chapter", Float.NaN).takeIf { it.isFinite() }
			val chapterId = jo.getLong("chapter_id")
			OrderedChapter(
				number = number,
				sourceIndex = index,
				chapter = MangaChapter(
					id = generateUid(longOf(seriesId.toInt(), chapterId.toInt())),
					title = jo.getStringOrNull("title") ?: jo.getStringOrNull("name"),
					number = number ?: 0f,
					volume = 0,
					url = seriesId.toString() + "?" + jo.getStringOrNull("token").orEmpty(),
					scanlator = null,
					uploadDate = TimeUnit.SECONDS.toMillis(jo.getLongOrDefault("release_date", 0L)),
					branch = jo.getStringOrNull("language"),
					source = source,
				),
			)
		}.sortedWith(
			compareBy<OrderedChapter> { it.number ?: Float.POSITIVE_INFINITY }
				.thenByDescending { chapter ->
					if (chapter.number != null && chapter.number > 0f) chapter.chapter.uploadDate else Long.MIN_VALUE
				}
				.thenBy { it.sourceIndex },
		).distinctBy { it.distinctKey() }
			.map { it.chapter }
		return parseManga(json).copy(chapters = orderedChapters)
	}

	private fun CatalogEntry.matches(filter: MangaListFilter): Boolean {
		if (!manga.tags.matches(filter)) return false
		if (filter.states.isNotEmpty() && manga.state?.let(filter.states::contains) != true) return false
		if (filter.types.isNotEmpty() && type !in filter.types) return false
		if (filter.year != YEAR_UNKNOWN && year != filter.year) return false
		if (filter.yearFrom != YEAR_UNKNOWN && (year == YEAR_UNKNOWN || year < filter.yearFrom)) return false
		if (filter.yearTo != YEAR_UNKNOWN && (year == YEAR_UNKNOWN || year > filter.yearTo)) return false

		val query = filter.query?.takeIf(String::isNotBlank) ?: return true
		val normalizedQuery = normalizeTitle(query)
		if (normalizedQuery.isEmpty()) return true
		return sequenceOf(manga.title).plus(manga.altTitles.asSequence())
			.any { normalizedQuery in normalizeTitle(it) }
	}

	private fun Set<MangaTag>.matches(filter: MangaListFilter): Boolean {
		val keys = mapTo(HashSet(size)) { it.key.lowercase(Locale.ROOT).trim() }
		if (filter.tags.any { it.key.lowercase(Locale.ROOT).trim() !in keys }) return false
		if (filter.tagsExclude.any { it.key.lowercase(Locale.ROOT).trim() in keys }) return false
		return true
	}

	private fun normalizeTitle(value: String): String =
		titleSeparatorRegex.replace(value.lowercase(Locale.ROOT), " ").trim()

	private fun JSONObject.getSeriesIdOrNull(): Long? =
		getLongOrDefault("series_id", INVALID_ID).takeUnless { it == INVALID_ID }

	private fun JSONObject.getTagNames(): List<String> =
		getStringValues("categories").ifEmpty { getStringValues("tags") }

	private fun JSONObject.getStringValues(name: String): List<String> {
		val raw = opt(name) ?: return emptyList()
		val values = when (raw) {
			is JSONArray -> raw.readStringValues()
			is String -> raw.toJSONArrayOrNull()?.readStringValues() ?: listOf(raw)
			is Collection<*> -> raw.filterIsInstance<String>()
			else -> emptyList()
		}
		return values.mapNotNull { it.trim().nullIfEmpty() }
			.distinctBy { it.lowercase(Locale.ROOT) }
	}

	private fun JSONArray.readStringValues(): List<String> {
		val result = ArrayList<String>(length())
		for (index in 0 until length()) {
			val value = opt(index) as? String ?: continue
			value.trim().nullIfEmpty()?.let(result::add)
		}
		return result
	}

	private fun String?.toMangaState(): MangaState? = when (this?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		"hiatus" -> MangaState.PAUSED
		"coming soon", "upcoming" -> MangaState.UPCOMING
		else -> null
	}

	private fun String?.toContentType(): ContentType? {
		val normalized = this?.trim()?.lowercase(Locale.ROOT) ?: return null
		if ("novel" in normalized) return ContentType.NOVEL
		return when (normalized) {
			"manga" -> ContentType.MANGA
			"manhwa" -> ContentType.MANHWA
			"manhua" -> ContentType.MANHUA
			"comic", "comics" -> ContentType.COMICS
			"russian" -> ContentType.OTHER // No Russian-specific Kotatsu content type exists.
			else -> null
		}
	}

	private fun String.toMangaTag(): MangaTag {
		val key = lowercase(Locale.ROOT).trim()
		return MangaTag(
			title = key.toTitleCase(sourceLocale),
			key = key,
			source = source,
		)
	}

	private data class OrderedChapter(
		val number: Float?,
		val sourceIndex: Int,
		val chapter: MangaChapter,
	)

	private fun OrderedChapter.distinctKey(): Any {
		val number = this.number?.takeIf { it > 0f } ?: return chapter.id
		return if (chapter.volume > 0) {
			Triple(chapter.branch, chapter.volume, number)
		} else {
			chapter.branch to number
		}
	}

	private data class CatalogEntry(
		val manga: Manga,
		val seriesId: Long,
		val type: ContentType,
		val year: Int,
		val popularityRank: Int,
	)

	private companion object {
		const val INVALID_ID = Long.MIN_VALUE
	}
}
