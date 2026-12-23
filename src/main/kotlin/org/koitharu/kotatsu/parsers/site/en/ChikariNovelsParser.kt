package org.koitharu.kotatsu.parsers.site.en

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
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
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.htmlPageUrl
import org.koitharu.kotatsu.parsers.util.json.getBooleanOrDefault
import org.koitharu.kotatsu.parsers.util.json.getDoubleOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNullToSet
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toChapterHtml
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("CHIKARI_NOVELS", "Chikari Novels", "en", ContentType.NOVEL)
internal class ChikariNovelsParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.CHIKARI_NOVELS, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("chikari.moe")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.NEWEST,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isMultipleTagsSupported = true,
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders() = super.getRequestHeaders().newBuilder()
		.add("Accept", "application/json")
		.add("Referer", "https://$domain/")
		.build()

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val genres = JSONArray(webClient.httpGet(apiUrl("genres")).parseRaw())
			.mapJSONNotNullToSet { genre ->
				val slug = genre.getStringOrNull("slug") ?: return@mapJSONNotNullToSet null
				val name = genre.getStringOrNull("name") ?: return@mapJSONNotNullToSet null
				MangaTag(title = name, key = slug, source = source)
			}

		return MangaListFilterOptions(
			availableTags = genres,
			availableStates = EnumSet.of(
				MangaState.ONGOING,
				MangaState.FINISHED,
			),
			availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.ADULT),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = apiUrl("series").toHttpUrl().newBuilder().apply {
			addQueryParameter("type", "novel")
			addQueryParameter("limit", pageSize.toString())
			addQueryParameter("offset", ((page - 1).coerceAtLeast(0) * pageSize).toString())
			addQueryParameter("sort", order.toApiSort())
			addQueryParameter(
				"adult",
				(filter.contentRating.oneOrThrowIfMany() == ContentRating.ADULT).toString(),
			)

			filter.query?.trim()?.nullIfEmpty()?.let { addQueryParameter("q", it) }
			filter.tags.forEach { addQueryParameter("genre", it.key) }
			filter.states.forEach { state ->
				state.toApiStatus()?.let { addQueryParameter("status", it) }
			}
		}.build()

		return webClient.httpGet(url).parseJson()
			.getJSONArray("items")
			.mapJSONNotNull { it.toManga() }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.slug()
		val details = webClient.httpGet(apiUrl("novels/$slug")).parseJson()
		val parsed = details.toManga() ?: manga
		val chapters = fetchAllChapters(slug)
		return parsed.copy(chapters = chapters)
	}

	private suspend fun fetchAllChapters(slug: String): List<MangaChapter> {
		val result = ArrayList<MangaChapter>()
		val seen = HashSet<String>()
		var offset = 0
		var total: Int
		do {
			val url = apiUrl("novels/$slug/chapters").toHttpUrl().newBuilder()
				.addQueryParameter("limit", CHAPTER_PAGE_SIZE.toString())
				.addQueryParameter("offset", offset.toString())
				.addQueryParameter("order", "asc")
				.build()
			val response = webClient.httpGet(url).parseJson()
			val items = response.getJSONArray("items")
			total = response.optInt("total", items.length())
			for (index in 0 until items.length()) {
				val chapter = items.getJSONObject(index).toChapter(slug) ?: continue
				if (seen.add(chapter.url)) {
					result.add(chapter)
				}
			}
			offset += items.length()
		} while (items.length() > 0 && offset < total)

		return result.sortedBy { it.number }
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
		textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val url = page.url.toAbsoluteUrl(domain)
		val json = webClient.httpGet(url).parseJson()
		val rawBody = json.getStringOrNull("body").orEmpty().trim()
		val html = formatChapterBody(rawBody, url)
		return context.htmlPageUrl(html)
	}

	private fun formatChapterBody(rawBody: String, baseUrl: String): String {
		if (rawBody.isEmpty()) {
			return ""
		}
		if (BLOCK_HTML_REGEX.containsMatchIn(rawBody)) {
			return Jsoup.parseBodyFragment(rawBody, baseUrl).body().toChapterHtml(baseUrl)
		}
		val normalized = rawBody.replace("\r\n", "\n").replace('\r', '\n').trim()
		val html = normalized.split(PARAGRAPH_BREAK)
			.map { it.trim() }
			.filter { it.isNotEmpty() }
			.joinToString("\n") { paragraph ->
				val safe = escapeUnknownTags(paragraph).replace("\n", "<br>")
				"<p>$safe</p>"
			}
		return Jsoup.parseBodyFragment(html, baseUrl).body().toChapterHtml(baseUrl)
	}

	private fun escapeUnknownTags(text: String): String {
		val sb = StringBuilder(text.length + 16)
		var i = 0
		while (i < text.length) {
			val c = text[i]
			if (c == '<') {
				val match = SAFE_HTML_TAG_REGEX.matchAt(text, i)
				if (match != null) {
					sb.append(match.value)
					i = match.range.last + 1
				} else {
					sb.append("&lt;")
					i++
				}
			} else if (c == '&' && !HTML_ENTITY_REGEX.matchesAt(text, i)) {
				sb.append("&amp;")
				i++
			} else {
				sb.append(c)
				i++
			}
		}
		return sb.toString()
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.host != domain || link.pathSegments.firstOrNull() != "novels") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		return webClient.httpGet(apiUrl("novels/$slug")).parseJson().toManga()
	}

	private fun JSONObject.toManga(): Manga? {
		val slug = getStringOrNull("slug") ?: return null
		val title = getStringOrNull("title") ?: return null
		val cover = getStringOrNull("cover_url")
		return Manga(
			id = generateUid(slug),
			title = title,
			altTitles = optJSONArray("alt_titles")?.stringSet().orEmpty()
				.filterNotTo(linkedSetOf()) { it.equals(title, ignoreCase = true) },
			url = "/novels/$slug",
			publicUrl = "https://$domain/novels/$slug",
			rating = getDoubleOrDefault("rating", 0.0)
				.takeIf { it > 0.0 }
				?.div(10.0)
				?.toFloat()
				?: RATING_UNKNOWN,
			contentRating = if (getBooleanOrDefault("is_nsfw", false)) {
				ContentRating.ADULT
			} else {
				ContentRating.SAFE
			},
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = parseTags(),
			state = getStringOrNull("status").toMangaState(),
			authors = optJSONArray("authors")?.mapJSONNotNullToSet {
				it.getStringOrNull("name")
			}.orEmpty(),
			description = getStringOrNull("description"),
			source = source,
		)
	}

	private fun JSONObject.parseTags(): Set<MangaTag> = buildSet {
		optJSONArray("genres")?.mapJSONNotNull { genre ->
			val slug = genre.getStringOrNull("slug") ?: return@mapJSONNotNull null
			val name = genre.getStringOrNull("name") ?: return@mapJSONNotNull null
			MangaTag(title = name, key = slug, source = source)
		}?.let(::addAll)
	}

	private fun JSONObject.toChapter(slug: String): MangaChapter? {
		val number = getDoubleOrDefault("number", -1.0)
		if (!number.isFinite() || number < 0.0) return null
		val numberString = number.toPlainString()
		val url = "/api/novels/$slug/chapters/$numberString/read"
		val title = getStringOrNull("title")?.trim()?.removeSuffix("\ufeff")?.nullIfEmpty()
		val volume = getStringOrNull("volume")?.toDoubleOrNull()?.toInt() ?: 0
		return MangaChapter(
			id = generateUid(url),
			title = title,
			number = number.toFloat(),
			volume = volume,
			url = url,
			scanlator = null,
			uploadDate = parseIsoDate(getStringOrNull("created_at")),
			branch = null,
			source = source,
		)
	}

	private fun Manga.slug(): String = url.substringBefore('?').trimEnd('/').substringAfterLast('/')

	private fun apiUrl(path: String): String = "https://$domain/api/${path.trimStart('/')}"

	private fun JSONArray.stringSet(): Set<String> = buildSet {
		for (index in 0 until length()) {
			optString(index).nullIfEmpty()?.let(::add)
		}
	}

	private fun Double.toPlainString(): String = BigDecimal.valueOf(this).stripTrailingZeros().toPlainString()

	private fun parseIsoDate(value: String?): Long {
		// The offset (Z or +02:00) counts; a time without one is UTC; the fraction of a second is dropped
		val raw = value?.trim()?.nullIfEmpty()?.replaceFirst(Regex("""\.\d+"""), "") ?: return 0L
		for (pattern in arrayOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss")) {
			val format = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
			runCatching { format.parse(raw)?.time }.getOrNull()?.let { return it }
		}
		return 0L
	}

	private fun SortOrder.toApiSort(): String = when (this) {
		SortOrder.POPULARITY -> "popular"
		SortOrder.RATING -> "top_rated"
		SortOrder.NEWEST -> "added"
		else -> "updated"
	}

	private fun MangaState.toApiStatus(): String? = when (this) {
		MangaState.ONGOING -> "releasing"
		MangaState.FINISHED -> "completed"
		else -> null
	}

	private fun String?.toMangaState(): MangaState? = when (this?.lowercase(Locale.ROOT)) {
		"releasing", "ongoing" -> MangaState.ONGOING
		"completed", "finished" -> MangaState.FINISHED
		"hiatus", "on_hiatus" -> MangaState.PAUSED
		"cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private companion object {
		const val PAGE_SIZE = 24
		const val CHAPTER_PAGE_SIZE = 500
		val PARAGRAPH_BREAK = Regex("\\n[ \\t]*\\n+")
		val BLOCK_HTML_REGEX = Regex("<(?:p|div|section|article|h[1-6]|blockquote)\\b", RegexOption.IGNORE_CASE)
		val SAFE_HTML_TAG_REGEX = Regex(
			"</?(?:b|i|u|s|em|strong|br|hr|span|sup|sub|small|mark|del|ins|code|pre|img|a|center)\\b[^>]*>",
			RegexOption.IGNORE_CASE,
		)
		val HTML_ENTITY_REGEX = Regex("&(?:#\\d+|#x[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]+);")
	}
}
