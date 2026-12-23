package org.koitharu.kotatsu.parsers.site.en

import okhttp3.Headers
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.asTypedList
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.time.Instant
import java.util.*

@MangaSourceParser("TOONKOTSU", "Toonkotsu", "en")
internal class Toonkotsu(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.TOONKOTSU, pageSize = 36) {

	override val configKeyDomain = ConfigKey.Domain("toonkotsu.com")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.UPDATED_ASC,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_ASC,
		SortOrder.RATING,
		SortOrder.RATING_ASC,
		SortOrder.NEWEST,
		SortOrder.NEWEST_ASC,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
		SortOrder.ADDED,
		SortOrder.ADDED_ASC,
		SortOrder.RELEVANCE,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isYearSupported = true,
			isYearRangeSupported = true,
			isOriginalLocaleSupported = true,
			isAuthorSearchSupported = true,
		)

	private val availableTags = suspendLazy {
		webClient.httpGet("https://$domain/genres").parseHtml()
			.select("a[href^=\"/tag/\"]")
			.mapNotNull { a ->
				val key = a.attr("href").removePrefix("/tag/").substringBefore('/').trim()
				val title = a.text().trim()
				if (key.isEmpty() || title.isEmpty()) null else MangaTag(title, key, source)
			}
			.distinctBy { it.key }
			.toSet()
	}

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Referer", "https://$domain/")
		.build()

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
			MangaState.ABANDONED,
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
			ContentType.COMICS,
		),
		availableDemographics = EnumSet.of(
			Demographic.SHOUNEN,
			Demographic.SHOUJO,
			Demographic.SEINEN,
			Demographic.JOSEI,
			Demographic.NONE,
		),
		availableLocales = setOf(Locale.JAPANESE, Locale.KOREAN, Locale.CHINESE, Locale.ENGLISH),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder()
			.addPathSegment("browse")
			.apply {
				addQueryParameter("page", (page - 1).coerceAtLeast(0).toString())
				addSort(order)
				addFilter(filter)
			}
			.build()
		val doc = webClient.httpGet(url).parseHtml()
		return doc.select("article.card").mapNotNull { card ->
			val href = card.selectFirst("a[href^=\"/manga/\"]")?.attr("href")
				?.takeUnless { it.isBlank() }
				?: return@mapNotNull null
			parseManga(card, href)
		}
	}

	private fun HttpUrl.Builder.addSort(order: SortOrder) {
		val sort = when (order) {
			SortOrder.UPDATED, SortOrder.UPDATED_ASC -> "updated"
			SortOrder.POPULARITY, SortOrder.POPULARITY_ASC -> "follows"
			SortOrder.RATING, SortOrder.RATING_ASC -> "rating"
			SortOrder.NEWEST, SortOrder.NEWEST_ASC -> "year"
			SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC -> "title"
			SortOrder.ADDED, SortOrder.ADDED_ASC -> "added"
			SortOrder.RELEVANCE -> "relevance"
			else -> "updated"
		}
		addQueryParameter("sort", sort)
		val reverse = when (order) {
			SortOrder.UPDATED_ASC,
			SortOrder.POPULARITY_ASC,
			SortOrder.RATING_ASC,
			SortOrder.NEWEST_ASC,
			SortOrder.ALPHABETICAL_DESC,
			SortOrder.ADDED_ASC,
			-> true
			else -> false
		}
		if (reverse) {
			addQueryParameter("dir", "asc")
		}
	}

	private fun HttpUrl.Builder.addFilter(filter: MangaListFilter) {
		filter.query?.trim()?.takeUnless { it.isEmpty() }?.let { addQueryParameter("q", it) }
		filter.author?.trim()?.takeUnless { it.isEmpty() }?.let { addQueryParameter("by", it) }
		addList("tags", filter.tags.map { it.key })
		addList("without", filter.tagsExclude.map { it.key })
		addList("status", filter.states.mapNotNull(::statusKey))
		addList("demographic", filter.demographics.mapNotNull(::demographicKey))

		val origins = filter.types.mapNotNullTo(LinkedHashSet(), ::originKey)
		(filter.originalLocale ?: filter.locale)?.let { locale ->
			originKey(locale)?.let(origins::add)
		}
		addList("origin", origins)

		// Without a rating the lists also have the 18+ titles: keep them out unless asked for or a tag is chosen
		val ratings = filter.contentRating.flatMap {
			when (it) {
				ContentRating.SAFE -> listOf("safe")
				ContentRating.SUGGESTIVE -> listOf("suggestive")
				ContentRating.ADULT -> listOf("erotica", "pornographic")
			}
		}
		addList("rating", ratings.ifEmpty { if (filter.tags.isEmpty()) listOf("safe", "suggestive") else emptyList() })

		if (filter.year != YEAR_UNKNOWN) {
			addQueryParameter("year", filter.year.toString())
		}
		if (filter.yearFrom != YEAR_UNKNOWN) {
			addQueryParameter("from", filter.yearFrom.toString())
		}
		if (filter.yearTo != YEAR_UNKNOWN) {
			addQueryParameter("to", filter.yearTo.toString())
		}
	}

	private fun HttpUrl.Builder.addList(name: String, values: Collection<String>) {
		if (values.isNotEmpty()) {
			addQueryParameter(name, values.joinToString(","))
		}
	}

	private fun parseManga(card: Element, url: String): Manga {
		val title = card.selectFirst(".name-en")?.text()?.trim()?.takeUnless { it.isEmpty() }
			?: card.selectFirst(".card-name")?.text()?.trim()?.takeUnless { it.isEmpty() }
			?: card.selectFirst(".name-native")?.text()?.trim()?.takeUnless { it.isEmpty() }
			?: url.substringAfterLast('/')
		val native = card.selectFirst(".name-native")?.text()?.trim()?.takeUnless { it.isEmpty() }
		val cover = card.selectFirst("img.cover-img")?.attrAsAbsoluteUrlOrNull("src")
		val score = card.selectFirst(".card-foot-score")?.text()?.trim()?.toFloatOrNull()
		return Manga(
			id = generateUid(url),
			title = title,
			altTitles = setOfNotNull(native?.takeUnless { it == title }),
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			rating = score?.div(10f) ?: RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val ld = doc.select("script[type=\"application/ld+json\"]").firstNotNullOfOrNull { script ->
			runCatching { JSONObject(script.data()) }.getOrNull()
		}
		val pairs = doc.select("dt").associate { dt ->
			dt.text().trim() to dt.nextElementSibling()?.text()?.trim()
		}

		val title = doc.selectFirst(".name-en")?.text()?.trim()?.takeUnless { it.isEmpty() }
			?: ld?.optString("name")?.trim()?.takeUnless { it.isEmpty() }
			?: doc.selectFirst("h1")?.text()?.trim()?.takeUnless { it.isEmpty() }
			?: manga.title
		val altTitles = linkedSetOf<String>()
		ld?.optJSONArray("alternateName")?.asTypedList<String>()?.forEach(altTitles::add)
		doc.selectFirst(".name-native")?.text()?.trim()?.takeUnless { it.isEmpty() }?.let(altTitles::add)
		altTitles.remove(title)

		val authors = linkedSetOf<String>()
		ld?.optJSONArray("author")?.let { array ->
			for (i in 0 until array.length()) {
				array.optJSONObject(i)?.optString("name")?.trim()?.takeUnless { it.isEmpty() }?.let(authors::add)
			}
		}
		if (authors.isEmpty()) {
			doc.select("a[href^=\"/author/\"]").mapTo(authors) { it.text().trim() }
			authors.remove("")
		}

		val tags = linkedSetOf<MangaTag>()
		doc.select("a[href^=\"/tag/\"]").forEach { a ->
			val key = a.attr("href").removePrefix("/tag/").substringBefore('/').trim()
			val name = a.text().trim()
			if (key.isNotEmpty() && name.isNotEmpty()) {
				tags += MangaTag(name, key, source)
			}
		}

		val cover = ld?.optString("image")?.trim()?.takeUnless { it.isEmpty() }
			?: doc.selectFirst("img.cover-img")?.attrAsAbsoluteUrlOrNull("src")

		return manga.copy(
			title = title,
			altTitles = altTitles,
			coverUrl = cover ?: manga.coverUrl,
			largeCoverUrl = cover,
			rating = pairs["Rating"]?.toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN,
			contentRating = pairs["Content rating"]?.let(::contentRating),
			tags = tags,
			state = pairs["Status"]?.let(::state),
			authors = authors,
			description = ld?.optString("description")?.trim()?.takeUnless { it.isEmpty() }.orEmpty(),
			chapters = parseChapters(doc),
		)
	}

	/**
	 * The page props carry every upload of every chapter, while the rendered list shows only the newest hundred
	 * of them and only when they fit a paged layout. Fall back to the rendered rows if the payload changes.
	 */
	private fun parseChapters(doc: Document): List<MangaChapter> {
		val flight = buildFlight(doc)
		if (flight.isNotEmpty()) {
			val chapters = parseChaptersFromFlight(flight)
			if (chapters.isNotEmpty()) {
				return chapters
			}
		}
		return parseChaptersFromHtml(doc).asReversed()
	}

	private fun parseChaptersFromFlight(flight: String): List<MangaChapter> {
		val chaptersIndex = findChaptersIndex(flight) ?: return emptyList()
		val chapters = parseJsonAt(flight, chaptersIndex + CHAPTERS_MARKER.length) as? JSONArray
			?: return emptyList()
		val context = flight.substring(0, chaptersIndex)
		val heads = parseLastArray(context, HEADS_MARKER)
		val names = parseLastArray(context, NAMES_MARKER)
		val list = ArrayList<MangaChapter>(chapters.length())
		for (i in 0 until chapters.length()) {
			val chapter = chapters.optJSONObject(i) ?: continue
			val id = chapter.optString("id")
			val separator = id.indexOf('|')
			if (separator <= 0) continue
			val uploadIndex = id.substring(0, separator).toIntOrNull() ?: continue
			val prefix = heads?.optString(uploadIndex).orEmpty()
			val key = id.substring(separator + 1)
			if (prefix.isEmpty() || key.isEmpty()) continue
			val label = chapter.optString("label").trim()
			val numberText = label.removePrefix("Ch. ").removePrefix("Ch.").trim()
				.ifEmpty { key.removePrefix("ch") }
			val group = chapter.optJSONArray("groups")
				?.optInt(0, -1)
				?.takeIf { it >= 0 }
				?.let { names?.optString(it)?.trim() }
				?.takeUnless { it.isNullOrEmpty() || it.equals(NO_GROUP, ignoreCase = true) }
			val name = chapter.optString("title").trim().takeUnless { it.isEmpty() }
			val date = CHAPTER_DATE_KEYS.asSequence()
				.map { chapter.opt(it) }
				.firstOrNull { value -> value is Number || value is String && value.isNotBlank() }
			list += MangaChapter(
				id = generateUid("/read/$prefix$key"),
				title = name,
				number = numberText.toFloatOrNull() ?: 0f,
				volume = 0,
				url = "/read/$prefix$key",
				scanlator = group,
				uploadDate = parseDate(date),
				branch = group,
				source = source,
			)
		}
		// The payload repeats a chapter once per group that uploaded it, the list shows one row per group.
		return list.distinctBy { chapter ->
			if (chapter.number > 0f) Triple(chapter.branch, chapter.volume, chapter.number) else chapter.url
		}
	}

	private fun parseChaptersFromHtml(doc: Document): List<MangaChapter> = doc.select("[data-chapter-key]")
		.distinctBy { element ->
			element.attr("href").ifEmpty { element.selectFirst("a[href^=\"/read/\"]")?.attr("href").orEmpty() }
		}
		.mapNotNull { element ->
			val link = if (element.tagName() == "a") element else element.selectFirst("a[href^=\"/read/\"]")
			val url = link?.attr("href")?.takeUnless { it.isBlank() } ?: return@mapNotNull null
			val titleAttribute = element.attr("title").ifBlank { link.attr("title") }
			val group = element.selectFirst(".chapter-row-group")?.text()?.trim()
				?.takeUnless { it.isEmpty() || it.equals(NO_GROUP, ignoreCase = true) }
				?: titleAttribute.substringAfter(" · ", "").trim().takeUnless { it.isEmpty() }
			MangaChapter(
				id = generateUid(url),
				title = link.select("span").getOrNull(1)?.text()?.trim()?.takeUnless { it.isEmpty() },
				number = element.attr("data-chapter-key").toFloatOrNull() ?: 0f,
				volume = 0,
				url = url,
				scanlator = group,
				uploadDate = element.selectFirst("time[datetime]")?.attr("datetime")?.let {
					runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
				} ?: 0L,
				branch = group,
				source = source,
			)
		}

	private fun parseDate(value: Any?): Long = when (value) {
		is Number -> value.toLong() * DAY_MILLIS
		is String -> value.trim().let { text ->
			if (text.isEmpty()) {
				0L
			} else {
				runCatching { Instant.parse(text).toEpochMilli() }.getOrElse {
					text.toLongOrNull()?.times(DAY_MILLIS) ?: 0L
				}
			}
		}
		else -> 0L
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		val pagesCount = parsePageCount(doc)
		if (pagesCount <= 0) {
			throw ParseException("No pages", chapter.url.toAbsoluteUrl(domain))
		}
		val path = chapter.url.removePrefix("/read/").substringBefore('?')
		return List(pagesCount) { index ->
			val url = "https://$IMAGE_HOST/api/page/$path/data/$index"
			MangaPage(
				id = generateUid("${chapter.url}/$index"),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	private fun parsePageCount(doc: Document): Int {
		val chapter = extractJson(buildFlight(doc), "\"chapter\":") as? JSONObject ?: return 0
		return chapter.optInt("pages", 0)
	}

	private fun buildFlight(doc: Document): String = buildString {
		for (script in doc.select("script:not([src])")) {
			val data = script.data().trim()
			if (!data.startsWith("self.__next_f.push(")) continue
			val chunk = runCatching {
				JSONArray(data.substringAfter('(').substringBeforeLast(')'))
			}.getOrNull() ?: continue
			if (chunk.optInt(0) == 1) {
				append(chunk.optString(1))
			}
		}
	}

	private fun extractJson(flight: String, marker: String): Any? {
		val index = flight.indexOf(marker)
		if (index < 0) return null
		return parseJsonAt(flight, index + marker.length)
	}

	private fun parseJsonAt(text: String, index: Int): Any? =
		runCatching { JSONTokener(text.substring(index)).nextValue() }.getOrNull()

	private fun findChaptersIndex(flight: String): Int? {
		var from = 0
		while (true) {
			val index = flight.indexOf(CHAPTERS_MARKER, from)
			if (index < 0) return null
			val value = parseJsonAt(flight, index + CHAPTERS_MARKER.length)
			if (value is JSONArray && value.optJSONObject(0)?.has("id") == true) {
				return index
			}
			from = index + CHAPTERS_MARKER.length
		}
	}

	private fun parseLastArray(context: String, marker: String): JSONArray? {
		val index = context.lastIndexOf(marker)
		if (index < 0) return null
		return parseJsonAt(context, index + marker.length) as? JSONArray
	}

	private fun state(value: String): MangaState? = when (value.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete" -> MangaState.FINISHED
		"on hiatus", "hiatus" -> MangaState.PAUSED
		"cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun contentRating(value: String): ContentRating? = when (value.lowercase(Locale.ROOT)) {
		"safe" -> ContentRating.SAFE
		"suggestive" -> ContentRating.SUGGESTIVE
		"erotica", "pornographic" -> ContentRating.ADULT
		else -> null
	}

	private fun statusKey(state: MangaState): String? = when (state) {
		MangaState.ONGOING -> "ongoing"
		MangaState.FINISHED -> "completed"
		MangaState.PAUSED -> "hiatus"
		MangaState.ABANDONED -> "cancelled"
		else -> null
	}

	private fun demographicKey(demographic: Demographic): String? = when (demographic) {
		Demographic.SHOUNEN -> "shounen"
		Demographic.SHOUJO -> "shoujo"
		Demographic.SEINEN -> "seinen"
		Demographic.JOSEI -> "josei"
		Demographic.NONE -> "none"
		else -> null
	}

	private fun originKey(type: ContentType): String? = when (type) {
		ContentType.MANGA -> "ja"
		ContentType.MANHWA -> "ko"
		ContentType.MANHUA -> "zh"
		ContentType.COMICS -> "en"
		else -> null
	}

	private fun originKey(locale: Locale): String? = when (locale.language) {
		"ja" -> "ja"
		"ko" -> "ko"
		"zh" -> "zh"
		"en" -> "en"
		else -> null
	}

	private companion object {

		const val IMAGE_HOST = "img.toonkotsu.com"
		const val NO_GROUP = "No group"
		const val DAY_MILLIS = 86_400_000L
		const val CHAPTERS_MARKER = "\"chapters\":"
		const val HEADS_MARKER = "\"heads\":"
		const val NAMES_MARKER = "\"names\":"
		val CHAPTER_DATE_KEYS = arrayOf("date", "added", "feedDate")
	}
}
