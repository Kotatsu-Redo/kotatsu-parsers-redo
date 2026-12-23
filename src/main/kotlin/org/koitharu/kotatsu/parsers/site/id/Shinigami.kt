package org.koitharu.kotatsu.parsers.site.id

import okhttp3.Headers
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.text.SimpleDateFormat
import java.util.*

@MangaSourceParser("SHINIGAMI", "Shinigami", "id")
internal class Shinigami(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.SHINIGAMI, 30) {

	override val configKeyDomain = ConfigKey.Domain("s1.shinigami.mx", "shinigami.mx")

	private val apiSuffix = "api.shinigami.io/v1"
	private val fallbackCdn = "https://storage.shngm.id"

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("referer", "https://$domain/")
		.add("origin", "https://$domain")
		.add("accept", "application/json, text/plain, */*")
		.add("dnt", "1")
		.add("sec-gpc", "1")
		.add("sec-fetch-dest", "empty")
		.build()

	// The site's public links are /series/<id>, the API's are /manga/detail/<id>
	override suspend fun resolveLink(resolver: LinkResolver, link: okhttp3.HttpUrl): Manga? {
		val mangaId = link.pathSegments.getOrNull(1)
			?.takeIf { link.pathSegments.firstOrNull() == "series" && it.isNotBlank() }
			?: return null
		return resolver.resolveManga(this, url = "/manga/detail/$mangaId", id = generateUid(mangaId))
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_ASC,
		SortOrder.RATING,
		SortOrder.RATING_ASC,
		SortOrder.ALPHABETICAL,
	)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		return MangaListFilterOptions(
			availableTags = fetchTags(),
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
	}

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = false,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildString {
			append("https://")
			append(apiSuffix)
			append("/manga/list")
			append("?offset=")
			append((page - 1) * pageSize)
			append("&limit=")
			append(pageSize)

			append("&sort=")
			append(
				when (order) {
					SortOrder.UPDATED -> "latest"
					SortOrder.NEWEST -> "new_manga"
					SortOrder.POPULARITY, SortOrder.POPULARITY_ASC -> "popularity"
					SortOrder.RATING, SortOrder.RATING_ASC -> "rating"
					SortOrder.ALPHABETICAL -> "title"
					else -> "latest"
				},
			)
			append("&sort_order=")
			append(
				when (order) {
					SortOrder.POPULARITY_ASC, SortOrder.RATING_ASC, SortOrder.ALPHABETICAL -> "asc"
					else -> "desc"
				},
			)

			filter.states.oneOrThrowIfMany()?.let {
				val status = when (it) {
					MangaState.FINISHED -> "completed"
					MangaState.ONGOING -> "ongoing"
					MangaState.PAUSED -> "hiatus"
					else -> null
				}
				if (status != null) {
					append("&status=")
					append(status)
				}
			}

			if (filter.types.isNotEmpty()) {
				val formats = filter.types.mapNotNull {
					when (it) {
						ContentType.MANGA -> "manga"
						ContentType.MANHUA -> "manhua"
						ContentType.MANHWA -> "manhwa"
						else -> null
					}
				}
				if (formats.isNotEmpty()) {
					append("&format=")
					append(formats.joinToString(","))
				}
			}

			if (filter.tags.isNotEmpty()) {
				append("&genre=")
				append(filter.tags.joinToString(",") { it.key })
			}

			if (!filter.query.isNullOrEmpty()) {
				append("&q=")
				append(filter.query.urlEncoded())
			}
		}

		val json = webClient.httpGet(url).parseJson()
		val data = json.getJSONArray("data")

		return data.mapJSON { jo ->
			val id = jo.getString("manga_id")
			val cover = jo.getStringOrNull("cover_image_url")?.takeIf { it.isNotBlank() }
				?: jo.getStringOrNull("cover_portrait_url")?.takeIf { it.isNotBlank() }
			Manga(
				id = generateUid(id),
				url = "/manga/detail/$id",
				publicUrl = "https://$domain/series/$id",
				title = jo.getString("title"),
				altTitles = emptySet(),
				coverUrl = cover,
				largeCoverUrl = jo.getStringOrNull("cover_portrait_url"),
				authors = emptySet(),
				tags = emptySet(),
				state = null,
				description = null,
				contentRating = null,
				source = source,
				rating = RATING_UNKNOWN,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val json = webClient.httpGet("https://$apiSuffix${manga.url}").parseJson()
		val jo = json.getJSONObject("data")
		val id = jo.getString("manga_id")
		val taxonomy = jo.optJSONObject("taxonomy")

		val cover = jo.getStringOrNull("cover_image_url")?.takeIf { it.isNotBlank() }
			?: jo.getStringOrNull("cover_portrait_url")?.takeIf { it.isNotBlank() }

		return manga.copy(
			title = jo.getStringOrNull("title")?.takeIf { it.isNotBlank() } ?: manga.title,
			altTitles = jo.getStringOrNull("alternative_title")
				?.split("|")
				?.map { it.trim() }
				?.filter { it.isNotEmpty() }
				?.toSet()
				.orEmpty(),
			coverUrl = cover ?: manga.coverUrl,
			largeCoverUrl = jo.getStringOrNull("cover_portrait_url") ?: manga.largeCoverUrl,
			tags = taxonomy?.optJSONArray("Genre")?.mapJSONToSet { x ->
				MangaTag(
					key = x.getString("slug"),
					title = x.getString("name").toTitleCase(sourceLocale),
					source = source,
				)
			} ?: manga.tags,
			authors = taxonomy?.optJSONArray("Author")?.mapJSONToSet { x ->
				x.getString("name")
			} ?: manga.authors,
			state = when (jo.getIntOrDefault("status", 0)) {
				1 -> MangaState.ONGOING
				2 -> MangaState.FINISHED
				3 -> MangaState.PAUSED
				else -> null
			},
			description = jo.getStringOrNull("description"),
			chapters = getChapters(id),
		)
	}

	private suspend fun getChapters(mangaId: String): List<MangaChapter> {
		val chapters = ArrayList<MangaChapter>()
		val seenCursors = HashSet<String>()
		var cursor: String? = null

		repeat(200) {
			val url = buildString {
				append("https://")
				append(apiSuffix)
				append("/chapter/")
				append(mangaId)
				// A page of 100: the default one has 12 chapters, which 200 requests do not cover for long series
				append("/list?limit=100")
				if (cursor != null) {
					append("&cursor=")
					append(cursor!!.urlEncoded())
				}
			}
			val json = webClient.httpGet(url).parseJson()
			val data = json.getJSONArray("data")

			chapters += data.mapJSON { jo ->
				val chapterId = jo.getString("chapter_id")
				MangaChapter(
					id = generateUid(chapterId),
					title = jo.getStringOrNull("chapter_title")?.takeIf { it.isNotBlank() },
					number = jo.getFloatOrDefault("chapter_number", 0f),
					url = "chapter/detail/$chapterId",
					scanlator = null,
					uploadDate = jo.getStringOrNull("release_date")?.parseDate() ?: 0L,
					branch = null,
					source = source,
					volume = 0,
				)
			}

			val meta = json.optJSONObject("meta")
			val next = meta?.getStringOrNull("next_cursor")?.takeIf { it.isNotBlank() }
			val hasNext = meta?.getBooleanOrDefault("has_next", false) ?: false
			if (!hasNext || next == null || !seenCursors.add(next)) {
				return chapters.sortedBy { it.number }
			}
			cursor = next
		}
		return chapters.sortedBy { it.number }
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val json = webClient.httpGet("https://$apiSuffix/${chapter.url}").parseJson()
		val data = json.getJSONObject("data")
		val baseUrl = data.getStringOrNull("base_url")
			?.takeIf { it.isNotBlank() }
			?.trimEnd('/')
			?: fallbackCdn

		val chapterData = data.getJSONObject("chapter")
		val basePath = chapterData.getString("path")
		val files = chapterData.getJSONArray("data")

		return List(files.length()) { i ->
			val imageUrl = "$baseUrl$basePath${files.getString(i)}"
			MangaPage(
				id = generateUid(imageUrl),
				url = imageUrl,
				preview = null,
				source = source,
			)
		}
	}

	private suspend fun fetchTags(): Set<MangaTag> {
		val json = webClient.httpGet("https://$apiSuffix/taxonomy/list?type=genre&limit=100&offset=0").parseJson()

		return json.getJSONArray("data").mapJSONToSet { x ->
			MangaTag(
				key = x.getString("slug"),
				title = x.getString("name").toTitleCase(sourceLocale),
				source = source,
			)
		}
	}

	private fun String.parseDate(): Long {
		val normalized = replace(Regex("\\.\\d+"), "")
		val patterns = listOf(
			"yyyy-MM-dd'T'HH:mm:ss'Z'",
			"yyyy-MM-dd'T'HH:mm:ssXXX",
			"yyyy-MM-dd'T'HH:mm:ss",
		)
		for (pattern in patterns) {
			try {
				val parsed = SimpleDateFormat(pattern, Locale.US)
					.apply { timeZone = TimeZone.getTimeZone("UTC") }
					.parse(normalized)
				if (parsed != null) return parsed.time
			} catch (_: Exception) {
				// coba pola berikutnya
			}
		}
		return 0L
	}
}
