package org.koitharu.kotatsu.parsers.site.es

import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.SinglePageMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getFloatOrDefault
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNullToSet
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.time.Instant
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("PLATINUMLILYSCAN", "Platinum Lily Scan", "es")
internal class PlatinumLilyScan(context: MangaLoaderContext) :
	SinglePageMangaParser(context, MangaParserSource.PLATINUMLILYSCAN) {

	override val configKeyDomain = ConfigKey.Domain("platinumlilyscan.com")

	private val availableTags = suspendLazy(initializer = ::fetchAvailableTags)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
		),
		availableContentRating = EnumSet.of(
			ContentRating.SAFE,
			ContentRating.SUGGESTIVE,
			ContentRating.ADULT,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.DOUJINSHI,
			ContentType.ONE_SHOT,
		),
	)

	override suspend fun getList(order: SortOrder, filter: MangaListFilter): List<Manga> {
		val array = fetchSeriesArray()
		val query = filter.query?.trim()?.nullIfEmpty()
		val requiredTags = filter.tags.mapToSet { it.key }
		val excludedTags = filter.tagsExclude.mapToSet { it.key }

		val matched = ArrayList<Pair<JSONObject, Manga>>(array.length())
		for (i in 0 until array.length()) {
			val obj = array.optJSONObject(i) ?: continue
			if (query != null) {
				val title = obj.getStringOrNull("title").orEmpty()
				val altTitles = obj.getStringOrNull("altTitles").orEmpty()
				if (!title.contains(query, ignoreCase = true) && !altTitles.contains(query, ignoreCase = true)) {
					continue
				}
			}

			val manga = parseManga(obj) ?: continue

			if (filter.types.isNotEmpty()) {
				val contentType = parseContentType(obj.getStringOrNull("type"))
				if (contentType == null || contentType !in filter.types) continue
			}
			if (filter.states.isNotEmpty()) {
				if (manga.state == null || manga.state !in filter.states) continue
			}
			if (filter.contentRating.isNotEmpty()) {
				if (manga.contentRating == null || manga.contentRating !in filter.contentRating) continue
			}
			if (requiredTags.isNotEmpty()) {
				val mangaTagKeys = manga.tags.mapToSet { it.key }
				if (!mangaTagKeys.containsAll(requiredTags)) continue
			}
			if (excludedTags.isNotEmpty()) {
				val mangaTagKeys = manga.tags.mapToSet { it.key }
				if (excludedTags.any { it in mangaTagKeys }) continue
			}

			matched.add(obj to manga)
		}

		val sorted = when (order) {
			SortOrder.POPULARITY -> matched.sortedByDescending { (obj, _) ->
				obj.optJSONObject("_count")?.getIntOrDefault("bookmarks", 0) ?: 0
			}
			SortOrder.ALPHABETICAL -> matched.sortedBy { (_, manga) -> manga.title.lowercase(sourceLocale) }
			else -> matched.sortedByDescending { (obj, _) -> parseInstant(obj.getStringOrNull("updatedAt")) }
		}

		return sorted.map { it.second }
	}

	private suspend fun fetchSeriesArray(): JSONArray {
		return webClient.httpGet("https://$domain/api/series").parseJsonArray()
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val array = fetchSeriesArray()
		val tags = LinkedHashMap<String, MangaTag>()
		for (i in 0 until array.length()) {
			val obj = array.optJSONObject(i) ?: continue
			val genres = obj.optJSONArray("genres") ?: continue
			for (j in 0 until genres.length()) {
				val name = genres.optJSONObject(j)
					?.optJSONObject("genre")
					?.getStringOrNull("name")
					?.trim()
					?.nullIfEmpty()
					?: continue
				val key = name.lowercase(Locale.ROOT)
				tags.putIfAbsent(key, MangaTag(key = key, title = name, source = source))
			}
		}
		return tags.values.toSet()
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.removePrefix("/series/").removeSuffix("/").substringAfterLast('/')
		val obj = webClient.httpGet("https://$domain/api/series/$slug").parseJson()
		val parsed = parseManga(obj) ?: manga

		val chaptersArray = obj.optJSONArray("chapters")
		val chapters = chaptersArray?.mapJSONNotNull { ch ->
			val id = ch.getStringOrNull("id") ?: return@mapJSONNotNull null
			val number = ch.getFloatOrDefault("number", -1f)
			val chTitle = ch.getStringOrNull("title")?.trim()?.nullIfEmpty()
			val chapterUrl = "/series/$slug#$id"
			val displayName = buildString {
				append("Capítulo ")
				append(number.toString().removeSuffix(".0"))
				if (chTitle != null) {
					append(" - ")
					append(chTitle)
				}
			}
			MangaChapter(
				id = generateUid(chapterUrl),
				title = displayName,
				number = if (number >= 0f) number else 0f,
				volume = 0,
				url = chapterUrl,
				scanlator = null,
				uploadDate = parseInstant(ch.getStringOrNull("publishedAt")),
				branch = null,
				source = source,
			)
		}?.sortedBy { it.number }.orEmpty()

		return parsed.copy(chapters = chapters)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val slug = chapter.url.removePrefix("/series/").substringBefore("#")
		val chapterId = chapter.url.substringAfter("#")
		val url = "https://$domain/api/series/$slug"
		val obj = webClient.httpGet(url).parseJson()
		val chaptersArray = obj.optJSONArray("chapters")
			?: throw ParseException("Missing chapters array", url)

		for (i in 0 until chaptersArray.length()) {
			val ch = chaptersArray.optJSONObject(i) ?: continue
			if (ch.getStringOrNull("id") != chapterId) continue
			val pagesArray = ch.optJSONArray("pages") ?: return emptyList()
			val pages = ArrayList<MangaPage>(pagesArray.length())
			for (j in 0 until pagesArray.length()) {
				val imgPath = pagesArray.optJSONObject(j)?.getStringOrNull("imageUrl") ?: continue
				val imgUrl = imgPath.toAbsoluteUrl(domain)
				pages.add(
					MangaPage(
						id = generateUid("${chapter.url}#$j"),
						url = imgUrl,
						preview = null,
						source = source,
					),
				)
			}
			return pages
		}

		throw ParseException("Capítulo no encontrado: $chapterId", url)
	}

	private fun parseManga(obj: JSONObject): Manga? {
		val slug = obj.getStringOrNull("slug")?.trim()?.nullIfEmpty() ?: return null
		val title = obj.getStringOrNull("title")?.trim()?.nullIfEmpty() ?: return null
		val relUrl = "/series/$slug"
		val coverUrl = obj.getStringOrNull("coverUrl")?.toAbsoluteUrl(domain)
		val authors = buildSet {
			obj.getStringOrNull("author")?.trim()?.nullIfEmpty()?.let(::add)
			obj.getStringOrNull("artist")?.trim()?.nullIfEmpty()?.let(::add)
		}
		val altTitles = obj.getStringOrNull("altTitles")
			?.split(',', ';', '\n')
			?.mapNotNullToSet { it.trim().nullIfEmpty() }
			.orEmpty()
		val tags = obj.optJSONArray("genres")?.mapJSONNotNullToSet { item ->
			val name = item.optJSONObject("genre")?.getStringOrNull("name")?.trim()?.nullIfEmpty()
				?: return@mapJSONNotNullToSet null
			MangaTag(
				key = name.lowercase(Locale.ROOT),
				title = name,
				source = source,
			)
		}.orEmpty()

		return Manga(
			id = generateUid(relUrl),
			url = relUrl,
			publicUrl = relUrl.toAbsoluteUrl(domain),
			coverUrl = coverUrl,
			title = title,
			altTitles = altTitles,
			rating = RATING_UNKNOWN,
			tags = tags,
			authors = authors,
			state = when (obj.getStringOrNull("status")?.uppercase(Locale.ROOT)) {
				"ONGOING" -> MangaState.ONGOING
				"COMPLETED" -> MangaState.FINISHED
				"HIATUS" -> MangaState.PAUSED
				else -> null
			},
			source = source,
			contentRating = when (obj.getStringOrNull("contentRating")?.uppercase(Locale.ROOT)) {
				"SAFE" -> ContentRating.SAFE
				"SUGGESTIVE" -> ContentRating.SUGGESTIVE
				"NSFW" -> ContentRating.ADULT
				else -> null
			},
			description = obj.getStringOrNull("description"),
		)
	}

	private fun parseContentType(raw: String?): ContentType? = when (raw?.uppercase(Locale.ROOT)) {
		"MANGA" -> ContentType.MANGA
		"MANHWA" -> ContentType.MANHWA
		"MANHUA" -> ContentType.MANHUA
		"DOUJINSHI" -> ContentType.DOUJINSHI
		"ONE_SHOT" -> ContentType.ONE_SHOT
		else -> null
	}

	private fun parseInstant(raw: String?): Long {
		if (raw.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
	}
}
