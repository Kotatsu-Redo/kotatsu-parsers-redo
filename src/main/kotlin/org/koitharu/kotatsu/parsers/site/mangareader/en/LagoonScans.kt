package org.koitharu.kotatsu.parsers.site.mangareader.en

import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.site.mangareader.MangaReaderParser
import org.koitharu.kotatsu.parsers.util.attrAsRelativeUrlOrNull
import org.koitharu.kotatsu.parsers.util.attrOrNull
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.mapNotNullToSet
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.src
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toRelativeUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.time.OffsetDateTime
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("LAGOONSCANS", "Lagoon Scans", "en")
internal class LagoonScans(context: MangaLoaderContext) :
	MangaReaderParser(context, MangaParserSource.LAGOONSCANS, "lagoonscans.com", pageSize = 40, searchPageSize = 40) {

	override val availableSortOrders: Set<SortOrder>
		get() = EnumSet.of(
			SortOrder.UPDATED,
			SortOrder.RATING,
			SortOrder.NEWEST,
			SortOrder.ALPHABETICAL,
			SortOrder.ALPHABETICAL_DESC,
		)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	private var catalogCache: Catalog? = null

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val catalog = getOrFetchCatalog()
		return MangaListFilterOptions(
			availableTags = catalog.availableTags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
			availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val catalog = getOrFetchCatalog()
		val query = filter.query?.trim()?.lowercase(Locale.ROOT).orEmpty()
		val includeKeys = filter.tags.mapTo(HashSet()) { it.key }
		val excludeKeys = filter.tagsExclude.mapTo(HashSet()) { it.key }

		val filtered = catalog.series.filter { entry ->
			if (query.isNotEmpty() &&
				!entry.titleLower.contains(query) &&
				!entry.altTitlesLower.contains(query)
			) {
				return@filter false
			}
			if (includeKeys.isNotEmpty() && !entry.genreKeys.containsAll(includeKeys)) {
				return@filter false
			}
			if (excludeKeys.isNotEmpty() && excludeKeys.any { it in entry.genreKeys }) {
				return@filter false
			}
			if (filter.states.isNotEmpty() && entry.manga.state !in filter.states) {
				return@filter false
			}
			if (filter.types.isNotEmpty() && entry.type !in filter.types) {
				return@filter false
			}
			true
		}

		val sorted = when (order) {
			SortOrder.UPDATED -> filtered.sortedByDescending { it.updatedAt }
			SortOrder.RATING -> filtered.sortedByDescending { it.manga.rating }
			SortOrder.NEWEST -> filtered.sortedByDescending { it.addedAt }
			SortOrder.ALPHABETICAL -> filtered.sortedBy { it.titleLower }
			SortOrder.ALPHABETICAL_DESC -> filtered.sortedByDescending { it.titleLower }
			else -> filtered
		}

		val fromIndex = (page - 1) * pageSize
		if (fromIndex >= sorted.size) return emptyList()
		return sorted.subList(fromIndex, minOf(fromIndex + pageSize, sorted.size)).map { it.manga }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val docs = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val chapters = docs.select("ul#cl > li").mapChapters(reversed = true) { index, element ->
			val url = element.selectFirst("a")?.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
			val dateIso = element.selectFirst("time")?.attrOrNull("datetime")
			MangaChapter(
				id = generateUid(url),
				title = element.selectFirst("span.n")?.textOrNull(),
				url = url,
				number = element.attrOrNull("data-n")?.toFloatOrNull() ?: (index + 1f),
				volume = 0,
				scanlator = null,
				uploadDate = parseIsoDate(dateIso),
				branch = null,
				source = source,
			)
		}

		val meta = buildMap {
			for (row in docs.select("div.fc dl > div")) {
				val key = row.selectFirst("dt")?.textOrNull()?.lowercase(Locale.ROOT) ?: continue
				val value = row.selectFirst("dd")?.textOrNull() ?: continue
				put(key, value)
			}
		}

		val altTitles = docs.selectFirst("section#ti p.al")?.textOrNull()
			?.split(',')
			?.mapNotNullTo(linkedSetOf()) { it.trim().nullIfEmpty() }
			.orEmpty()

		val tags = docs.select("section#ti ul.gn li a").mapNotNullToSet { a ->
			val slug = a.attr("href").trimEnd('/').substringAfterLast('/').nullIfEmpty()
				?: return@mapNotNullToSet null
			val title = (a.textOrNull() ?: slug).toTitleCase(sourceLocale)
			MangaTag(key = slug, title = title, source = source)
		}

		val authors = buildSet {
			meta["author"]?.split(',')?.mapNotNullTo(this) { it.trim().nullIfEmpty() }
			meta["artist"]?.split(',')?.mapNotNullTo(this) { it.trim().nullIfEmpty() }
		}

		val rating = docs.selectFirst("#sc")?.textOrNull()?.toFloatOrNull()
			?.takeIf { it > 0f }?.div(10f)?.coerceIn(0f, 1f)

		return manga.copy(
			title = docs.selectFirst("section#ti h1")?.textOrNull() ?: manga.title,
			altTitles = altTitles.ifEmpty { manga.altTitles },
			description = docs.selectFirst("div#syn")?.textOrNull() ?: manga.description,
			coverUrl = docs.selectFirst("img.cvr")?.src() ?: manga.coverUrl,
			rating = rating ?: manga.rating,
			state = parseState(meta["status"]) ?: manga.state,
			authors = authors.ifEmpty { manga.authors },
			tags = tags.ifEmpty { manga.tags },
			chapters = chapters,
		)
	}

	private suspend fun getOrFetchCatalog(): Catalog = mutex.withLock {
		catalogCache?.let { return@withLock it }
		val url = urlBuilder()
			.addPathSegments("wp-json/lagoon/v1/find")
			.addQueryParameter("all", "1")
			.build()
		val json = webClient.httpGet(url).parseJson()

		val genresArr = json.optJSONArray("genres") ?: JSONArray()
		val genreByIndex = ArrayList<GenreEntry?>(genresArr.length())
		for (i in 0 until genresArr.length()) {
			val item = genresArr.optJSONArray(i)
			val name = item?.optString(0)?.trim()?.nullIfEmpty()
			val slug = item?.optString(1)?.trimEnd('/')?.substringAfterLast('/')?.nullIfEmpty()
			val count = item?.optInt(2, 0) ?: 0
			genreByIndex.add(
				if (name != null && slug != null) {
					GenreEntry(
						tag = MangaTag(key = slug, title = name.toTitleCase(sourceLocale), source = source),
						count = count,
					)
				} else {
					null
				},
			)
		}

		val availableTags = genreByIndex.filterNotNull()
			.filter { it.count > 0 }
			.groupBy { it.tag.title.lowercase(sourceLocale) }
			.values
			.mapNotNullTo(linkedSetOf()) { group -> group.maxByOrNull { it.count }?.tag }

		val seriesArr = json.optJSONArray("series") ?: JSONArray()
		val series = ArrayList<SeriesEntry>(seriesArr.length())
		for (i in 0 until seriesArr.length()) {
			val item = seriesArr.optJSONArray(i) ?: continue
			val title = item.optString(1).trim().nullIfEmpty() ?: continue
			val absUrl = item.optString(5).trim().nullIfEmpty() ?: continue
			val relUrl = absUrl.toRelativeUrl(domain)
			val altRaw = item.optString(2).trim()
			val altTitles = altRaw.split(',').mapNotNullTo(linkedSetOf()) { it.trim().nullIfEmpty() }
			val cover = item.optString(8).nullIfEmpty() ?: item.optString(6).nullIfEmpty()
			val rawRating = item.optDouble(9, -1.0).toFloat()
			val rating = if (rawRating > 0f) (rawRating / 10f).coerceIn(0f, 1f) else RATING_UNKNOWN
			val state = parseState(item.optString(11))
			val type = parseType(item.optString(12))

			val genreIdxArr = item.optJSONArray(7)
			val tags = linkedSetOf<MangaTag>()
			val genreKeys = HashSet<String>()
			if (genreIdxArr != null) {
				for (j in 0 until genreIdxArr.length()) {
					val tag = genreByIndex.getOrNull(genreIdxArr.optInt(j, -1))?.tag ?: continue
					tags.add(tag)
					genreKeys.add(tag.key)
				}
			}

			series.add(
				SeriesEntry(
					manga = Manga(
						id = generateUid(relUrl),
						title = title,
						altTitles = altTitles,
						url = relUrl,
						publicUrl = relUrl.toAbsoluteUrl(domain),
						rating = rating,
						contentRating = null,
						coverUrl = cover,
						tags = tags,
						state = state,
						authors = emptySet(),
						source = source,
					),
					titleLower = title.lowercase(Locale.ROOT),
					altTitlesLower = altRaw.lowercase(Locale.ROOT),
					genreKeys = genreKeys,
					type = type,
					updatedAt = item.optLong(4, 0L),
					addedAt = item.optLong(13, 0L),
				),
			)
		}

		Catalog(availableTags = availableTags, series = series).also { catalogCache = it }
	}

	private fun parseState(raw: String?): MangaState? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "finished" -> MangaState.FINISHED
		"hiatus", "on hold" -> MangaState.PAUSED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun parseType(raw: String?): ContentType? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
		"manga" -> ContentType.MANGA
		"manhwa" -> ContentType.MANHWA
		"manhua" -> ContentType.MANHUA
		"comic", "comics" -> ContentType.COMICS
		else -> null
	}

	private fun parseIsoDate(raw: String?): Long {
		if (raw.isNullOrBlank()) return 0L
		return runCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }.getOrDefault(0L)
	}

	private class GenreEntry(
		val tag: MangaTag,
		val count: Int,
	)

	private class SeriesEntry(
		val manga: Manga,
		val titleLower: String,
		val altTitlesLower: String,
		val genreKeys: Set<String>,
		val type: ContentType?,
		val updatedAt: Long,
		val addedAt: Long,
	)

	private class Catalog(
		val availableTags: Set<MangaTag>,
		val series: List<SeriesEntry>,
	)
}
