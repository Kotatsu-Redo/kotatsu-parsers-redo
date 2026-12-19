package org.koitharu.kotatsu.parsers.site.ar

import okhttp3.HttpUrl
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.text.SimpleDateFormat
import java.util.*

@MangaSourceParser("MANGATUK", "MangaTuk", "ar")
internal class MangaTuk(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MANGATUK, pageSize = 30) {

	override val configKeyDomain = ConfigKey.Domain("mangatuk.com")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.RATING,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
			MangaState.ABANDONED,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val sort = when (order) {
			SortOrder.POPULARITY -> "popular"
			SortOrder.UPDATED -> "latest_updates"
			SortOrder.NEWEST -> "latest"
			SortOrder.ALPHABETICAL -> "alphabetical"
			SortOrder.RATING -> "rating"
			else -> "popular"
		}
		val status = when (filter.states.oneOrThrowIfMany()) {
			MangaState.ONGOING -> "ongoing"
			MangaState.FINISHED -> "completed"
			MangaState.PAUSED -> "hiatus"
			MangaState.ABANDONED -> "cancelled"
			else -> null
		}
		val url = urlBuilder("api").apply {
			addPathSegments("api/catalog/search")
			if (!filter.query.isNullOrBlank()) {
				addQueryParameter("q", filter.query)
			}
			addQueryParameter("sort", sort)
			if (status != null) {
				addQueryParameter("status", status)
			}
			if (filter.tags.isNotEmpty()) {
				addQueryParameter("includeGenres", filter.tags.joinToString(",") { it.key })
			}
			if (filter.tagsExclude.isNotEmpty()) {
				addQueryParameter("excludeGenres", filter.tagsExclude.joinToString(",") { it.key })
			}
			addQueryParameter("limit", pageSize.toString())
			addQueryParameter("offset", ((page - 1) * pageSize).toString())
		}.build()

		val data = webClient.httpGet(url).parseJson().getJSONArray("data")
		return data.mapJSON { parseManga(it) }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url
			.removePrefix("/series/")
			.removePrefix("/manga/")
			.substringBefore('/')
		val url = urlBuilder("api")
			.addPathSegments("api/catalog/series/by-slug")
			.addPathSegment(slug)
			.build()
		val json = webClient.httpGet(url).parseJson()
		return parseManga(json, includeChapters = true)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val url = urlBuilder("api")
			.addPathSegments(chapter.url.trimStart('/'))
			.build()
		val pages = webClient.httpGet(url).parseJsonArray()
		val contentHost = getDomain("content")
		return pages.mapJSON { page ->
			val imageUrl = page.getString("imageUrl")
			MangaPage(
				id = generateUid(imageUrl.toRelativeUrl(contentHost)),
				url = imageUrl,
				preview = null,
				source = source,
			)
		}
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val segments = link.pathSegments.filter(String::isNotBlank)
		if (segments.size < 2 || segments[0] !in setOf("series", "manga")) {
			return null
		}
		val url = urlBuilder("api")
			.addPathSegments("api/catalog/series/by-slug")
			.addPathSegment(segments[1])
			.build()
		val json = webClient.httpGet(url).parseJson()
		return parseManga(json, includeChapters = true)
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val url = urlBuilder("api")
			.addPathSegments("api/catalog/genres")
			.build()
		return webClient.httpGet(url).parseJsonArray().mapJSONNotNullToSet { g ->
			val key = g.getStringOrNull("id") ?: return@mapJSONNotNullToSet null
			val title = g.getStringOrNull("name")?.toTitleCase(sourceLocale) ?: return@mapJSONNotNullToSet null
			MangaTag(key = key, title = title, source = source)
		}
	}

	private fun parseManga(json: JSONObject, includeChapters: Boolean = false): Manga {
		val slug = json.getString("slug")
		val relUrl = "/series/$slug"
		val tags = json.optJSONArray("genres")?.mapJSONNotNullToSet { g ->
			val key = g.getStringOrNull("id") ?: return@mapJSONNotNullToSet null
			val title = g.getStringOrNull("name")?.toTitleCase(sourceLocale) ?: return@mapJSONNotNullToSet null
			MangaTag(key = key, title = title, source = source)
		}.orEmpty()
		val altTitles = json.getStringOrNull("associatedNames")
			?.lines()
			?.mapNotNullToSet { it.trim().ifEmpty { null } }
			.orEmpty()
		val chapters = if (includeChapters) {
			val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
				timeZone = TimeZone.getTimeZone("UTC")
			}
			val spaceFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).apply {
				timeZone = TimeZone.getTimeZone("UTC")
			}
			json.optJSONArray("chapters")?.mapChapters(reversed = false) { i, ch ->
				if (ch.optJSONObject("coinAccess")?.getBooleanOrDefault("locked", false) == true) {
					return@mapChapters null
				}
				val chapterId = ch.getString("id")
				val chapterUrl = "/api/catalog/chapters/$chapterId/pages"
				val numberStr = ch.getStringOrNull("number")
				val number = numberStr?.toFloatOrNull() ?: (i + 1f)
				val chapterTitle = buildString {
					append("الفصل ")
					append(numberStr ?: (i + 1).toString())
					ch.getStringOrNull("title")?.takeIf { it.isNotBlank() }?.let {
						append(" - ")
						append(it)
					}
				}
				val dateStr = ch.getStringOrNull("publishedAt")
				val uploadDate = if (dateStr != null) {
					isoFormat.parseSafe(dateStr).takeIf { it > 0L } ?: spaceFormat.parseSafe(dateStr)
				} else {
					0L
				}
				MangaChapter(
					id = generateUid(chapterUrl),
					title = chapterTitle,
					number = number,
					volume = 0,
					url = chapterUrl,
					scanlator = ch.getStringOrNull("uploadedByTeamName"),
					uploadDate = uploadDate,
					branch = null,
					source = source,
				)
			}
		} else {
			null
		}

		return Manga(
			id = generateUid(relUrl),
			title = json.getString("title"),
			altTitles = altTitles,
			url = relUrl,
			publicUrl = relUrl.toAbsoluteUrl(domain),
			rating = json.getStringOrNull("ratingAvg")?.toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN,
			contentRating = if (json.getBooleanOrDefault("isMature", false)) {
				ContentRating.ADULT
			} else {
				ContentRating.SAFE
			},
			coverUrl = json.getStringOrNull("coverImage"),
			tags = tags,
			state = when (json.getStringOrNull("status")) {
				"ongoing" -> MangaState.ONGOING
				"completed" -> MangaState.FINISHED
				"hiatus" -> MangaState.PAUSED
				"cancelled" -> MangaState.ABANDONED
				else -> null
			},
			authors = setOfNotNull(json.getStringOrNull("author")),
			description = json.getStringOrNull("description"),
			chapters = chapters,
			source = source,
		)
	}
}
