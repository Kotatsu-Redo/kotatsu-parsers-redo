package org.koitharu.kotatsu.parsers.site.en

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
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
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toChapterHtml
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.time.Instant
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale

/**
 * The live catalogue API supports the same status and genre controls as the site, plus search and sorting. Kotatsu's
 * filter model has no standalone Originals switch, so the site's Originals toggle is exposed as a virtual tag.
 */
@MangaSourceParser("WETRIEDTLS", "We Tried TLS", "en", ContentType.NOVEL)
internal class WeTriedTlsParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.WETRIEDTLS, pageSize = PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("wetriedtls.com")

	override val defaultSortOrder: SortOrder = SortOrder.ADDED

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.ADDED,
		SortOrder.ADDED_ASC,
		SortOrder.UPDATED,
		SortOrder.UPDATED_ASC,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_ASC,
		SortOrder.RATING,
		SortOrder.RATING_ASC,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isMultipleTagsSupported = true,
		isTagsExclusionSupported = true,
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	@Volatile
	private var tagIndexCache: TagIndex? = null

	private val originalsTag: MangaTag
		get() = MangaTag("Originals", ORIGINALS_TAG_KEY, source)

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Referer", "https://$domain/")
		.build()

	private fun getApiHeaders(): Headers = getRequestHeaders().newBuilder()
		.set("Accept", "application/json")
		.build()

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val tags = loadTagIndex().availableTags
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(
				MangaState.ONGOING,
				MangaState.FINISHED,
				MangaState.PAUSED,
				MangaState.ABANDONED,
			),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val tags = loadTagIndexOrEmpty()
		val state = filter.states.oneOrThrowIfMany()
		val includeOriginals = filter.tags.any { it.key == ORIGINALS_TAG_KEY }
		val excludeOriginals = filter.tagsExclude.any { it.key == ORIGINALS_TAG_KEY }
		if (includeOriginals && excludeOriginals) return emptyList()

		// The API's `original=false` is ignored. Canceled and Dropped are separate site statuses but map to one
		// Kotatsu state. Scan the matching catalogue in those two cases, then page the locally filtered results.
		if (excludeOriginals || state == MangaState.ABANDONED) {
			val scanFilter = if (state == MangaState.ABANDONED) {
				filter.copy(states = emptySet())
			} else {
				filter
			}
			val rows = fetchAllCatalog(scanFilter, order)
			val matches = rows.filter { row ->
				(!excludeOriginals || !row.getBooleanOrDefault("is_original", false)) &&
					(state != MangaState.ABANDONED || row.isAbandoned())
			}
			val start = (((page - 1).coerceAtLeast(0).toLong() * PAGE_SIZE).coerceAtMost(matches.size.toLong())).toInt()
			return matches.drop(start).take(PAGE_SIZE).mapNotNull { it.toManga(tags) }
		}

		val url = buildCatalogUrl(page.coerceAtLeast(1), PAGE_SIZE, order, filter)
		return responseItems(webClient.httpGet(url, getApiHeaders()).parseJson(), url.toString())
			.mapNotNull { it.toManga(tags) }
	}

	private suspend fun fetchAllCatalog(filter: MangaListFilter, order: SortOrder): List<JSONObject> {
		val result = ArrayList<JSONObject>()
		var page = 1
		while (page <= MAX_CATALOG_SCAN_PAGES) {
			val url = buildCatalogUrl(page, API_MAX_PAGE_SIZE, order, filter)
			val response = webClient.httpGet(url, getApiHeaders()).parseJson()
			val rows = responseItems(response, url.toString())
			result.addAll(rows)

			val meta = response.optJSONObject("meta")
			val pageSize = meta?.getIntOrDefault("per_page", API_MAX_PAGE_SIZE)
				?.takeIf { it > 0 } ?: API_MAX_PAGE_SIZE
			val lastPage = meta?.getIntOrDefault("last_page", -1)
				?.takeIf { it > 0 }
				?: if (rows.size < pageSize) page else page + 1
			if (rows.isEmpty() || page >= lastPage) return result
			page++
		}
		val nextPageUrl = buildCatalogUrl(page, API_MAX_PAGE_SIZE, order, filter).toString()
		throw ParseException("The filtered catalogue is unexpectedly large", nextPageUrl)
	}

	private fun buildCatalogUrl(page: Int, perPage: Int, order: SortOrder, filter: MangaListFilter): HttpUrl {
		val (orderBy, direction) = order.toApiSort()
		return apiUrl("query").newBuilder().apply {
			addQueryParameter("adult", "true")
			addQueryParameter("language", "en")
			addQueryParameter("series_type", "Novel")
			addQueryParameter("query_string", filter.query?.trim().orEmpty())
			addQueryParameter("page", page.toString())
			addQueryParameter("perPage", perPage.toString())
			addQueryParameter("orderBy", orderBy)
			addQueryParameter("order", direction)
			addQueryParameter("tag_match", "all")

			filter.states.oneOrThrowIfMany()
				?.takeUnless { it == MangaState.ABANDONED }
				?.toApiStatus()
				?.let { addQueryParameter("status", it) }

			val includedIds = filter.tags.apiTagIds()
			if (includedIds.isNotEmpty()) {
				addQueryParameter("tags_ids", includedIds.toJsonArray().toString())
			}
			val excludedIds = filter.tagsExclude.apiTagIds()
			if (excludedIds.isNotEmpty()) {
				addQueryParameter("excluded_tags_ids", excludedIds.toJsonArray().toString())
			}
			if (filter.tags.any { it.key == ORIGINALS_TAG_KEY }) {
				addQueryParameter("original", "true")
			}
		}.build()
	}

	private fun responseItems(response: JSONObject, url: String): List<JSONObject> {
		val data = response.optJSONArray("data")
			?: throw ParseException("Invalid We Tried TLS catalogue response", url)
		return buildList(data.length()) {
			for (index in 0 until data.length()) {
				data.optJSONObject(index)?.let(::add)
			}
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val tagIndex = loadTagIndexOrEmpty()
		val slug = manga.url.toSeriesSlug()
		val url = apiUrl("series", slug)
		val response = webClient.httpGet(url, getApiHeaders()).parseJson()
		val details = response.toManga(tagIndex)
			?: throw ParseException("We Tried TLS did not return novel details", url.toString())
		val seriesId = response.getIntOrDefault("id", -1)
			.takeIf { it > 0 }
			?: throw ParseException("We Tried TLS returned an invalid series id", url.toString())
		return details.copy(chapters = fetchChapters(seriesId, slug))
	}

	private suspend fun fetchChapters(seriesId: Int, slug: String): List<MangaChapter> {
		// The separate `/paid` endpoint only adds chapters that the public reader API cannot serve.
		return fetchChapterPages(seriesId, slug, FREE_CHAPTER_PAGE_SIZE)
			.distinctBy { it.url }
			.sortedWith(compareBy<MangaChapter> { it.number }.thenBy { it.uploadDate })
	}

	private suspend fun fetchChapterPages(
		seriesId: Int,
		slug: String,
		perPage: Int,
	): List<MangaChapter> {
		val chapters = ArrayList<MangaChapter>()
		var page = 1
		while (page <= MAX_CHAPTER_PAGES) {
			val url = chapterListUrl(seriesId, page, perPage)
			val response = webClient.httpGet(url, getApiHeaders()).parseJson()
			val rows = response.optJSONArray("data")
				?: throw ParseException("Invalid We Tried TLS chapter list", url.toString())
			for (index in 0 until rows.length()) {
				val row = rows.optJSONObject(index) ?: continue
				row.toMangaChapter(slug)?.let(chapters::add)
			}
			val meta = response.optJSONObject("meta")
			val pageSize = meta?.getIntOrDefault("per_page", perPage)?.takeIf { it > 0 } ?: perPage
			val lastPage = meta?.getIntOrDefault("last_page", -1)
				?.takeIf { it > 0 }
				?: if (rows.length() < pageSize) page else page + 1
			if (rows.length() == 0 || page >= lastPage) return chapters
			page++
		}
		val nextPageUrl = chapterListUrl(seriesId, page, perPage).toString()
		throw ParseException("The chapter list is unexpectedly large", nextPageUrl)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val publicUrl = page.url.toAbsoluteUrl(domain)
		val httpUrl = publicUrl.toHttpUrlOrNull()
			?: throw ParseException("Unexpected We Tried TLS chapter URL", page.url)
		if (!httpUrl.host.equals(domain, ignoreCase = true) && !httpUrl.host.equals("www.$domain", ignoreCase = true)) {
			throw ParseException("Unexpected We Tried TLS chapter host", page.url)
		}
		val seriesIndex = httpUrl.pathSegments.indexOf("series")
		val slug = httpUrl.pathSegments.getOrNull(seriesIndex + 1)?.nullIfEmpty()
		val chapterSlug = httpUrl.pathSegments.getOrNull(seriesIndex + 2)?.nullIfEmpty()
			?: throw ParseException("Unexpected We Tried TLS chapter URL", page.url)
		if (seriesIndex < 0 || slug == null) {
			throw ParseException("Unexpected We Tried TLS chapter URL", page.url)
		}

		val apiChapterUrl = apiUrl("chapter", slug, chapterSlug)
		val response = webClient.httpGet(apiChapterUrl, getApiHeaders()).parseJson()
		val chapter = response.optJSONObject("chapter")
			?: throw ParseException("We Tried TLS did not return chapter content", publicUrl)
		val price = chapter.getIntOrDefault("price", 0)
		if (response.getBooleanOrDefault("paywall", false)) {
			val message = if (price > 0) {
				"This chapter is premium on We Tried TLS ($price coins) and can only be unlocked on the website"
			} else {
				"This chapter is premium on We Tried TLS and can only be unlocked on the website"
			}
			throw ParseException(message, publicUrl)
		}

		val rawHtml = chapter.getStringOrNull("chapter_content")?.trim()?.nullIfEmpty()
		if (rawHtml == null) {
			if (price > 0) {
				throw ParseException("This chapter is premium on We Tried TLS and can only be unlocked on the website", publicUrl)
			}
			throw ParseException("Chapter content is empty", publicUrl)
		}
		val html = cleanChapterHtml(rawHtml, publicUrl, chapter)
		return context.htmlPageUrl(html)
	}

	private fun cleanChapterHtml(rawHtml: String, baseUrl: String, chapter: JSONObject): String {
		val original = Jsoup.parseBodyFragment(rawHtml, baseUrl).body()
		val body = original.clone()
		val seriesTitle = chapter.optJSONObject("series")?.getStringOrNull("title")
		val chapterName = chapter.getStringOrNull("chapter_name")
		val chapterTitle = chapter.getStringOrNull("chapter_title")
		val expectedHeadings = buildList {
			seriesTitle?.let(::add)
			chapterName?.let(::add)
			chapterTitle?.let(::add)
			if (!chapterName.isNullOrBlank() && !chapterTitle.isNullOrBlank()) {
				add("$chapterName: $chapterTitle")
			}
		}

		var first = body.children().firstOrNull()
		while (first != null && first.isLeadingSiteChrome(expectedHeadings)) {
			val next = first.nextElementSibling()
			first.remove()
			first = next
		}

		var last = body.children().lastOrNull()
		while (last != null && last.isTrailingSiteChrome()) {
			val previous = last.previousElementSibling()
			last.remove()
			last = previous
		}
		if (last?.text()?.replace('\u00a0', ' ')?.trim()?.equals("Footnotes:", ignoreCase = true) == true) {
			last.remove()
		}

		for (element in body.getAllElements()) {
			for (node in element.textNodes()) {
				val text = node.getWholeText()
				val cleanedText = text.replace("** **", "").replace("****", "")
				if (cleanedText != text) node.text(cleanedText)
			}
		}

		val cleaned = body.toChapterHtml(baseUrl)
		val cleanedDoc = Jsoup.parseBodyFragment(cleaned)
		return if (cleanedDoc.text().isNotBlank() || cleanedDoc.selectFirst("img") != null) {
			cleaned
		} else {
			original.toChapterHtml(baseUrl)
		}
	}

	private fun Element.isLeadingSiteChrome(expectedHeadings: List<String>): Boolean {
		val text = text().trim()
		return text.isVisualSpacer() ||
			selectFirst("hr") != null ||
			isDecorativeDivider(text) ||
			isSiteCreditOrPromo(text) ||
			isRepeatedHeading(text, expectedHeadings)
	}

	private fun Element.isTrailingSiteChrome(): Boolean {
		val text = text().trim()
		return text.isVisualSpacer() ||
			selectFirst("hr") != null ||
			isDecorativeDivider(text) ||
			isSiteCreditOrPromo(text)
	}

	private fun String.isVisualSpacer(): Boolean =
		all { it.isWhitespace() || it == '\u00a0' || it == '\u200b' || it == '\ufeff' }

	private fun isDecorativeDivider(text: String): Boolean {
		val line = text.filterNot { it.isWhitespace() || it == '\u00a0' }
		return line.length >= 3 && line.all { it in DIVIDER_CHARACTERS }
	}

	private fun isSiteCreditOrPromo(text: String): Boolean {
		val lower = text.trim().lowercase(Locale.ROOT)
		val compact = lower.filterNot(Char::isWhitespace)
		return compact.contains("wetriedtranslation") ||
			lower.startsWith("translator") ||
			lower.startsWith("translated by") ||
			lower.startsWith("translation by") ||
			lower.startsWith("translation:") ||
			lower.startsWith("editor") ||
			lower.startsWith("proofreader") ||
			lower.startsWith("proofreading") ||
			lower.startsWith("typesetter") ||
			lower.startsWith("discord") ||
			lower.startsWith("join our discord") ||
			lower.contains("dsc.gg") ||
			lower.contains("discord.gg") ||
			lower.contains("discord.com") ||
			lower.contains("ko-fi") ||
			lower.contains("patreon")
	}

	private fun isRepeatedHeading(text: String, expectedHeadings: List<String>): Boolean {
		if (text.trim().startsWith('◈')) return true
		val normalized = text.normalizeHeading()
		return normalized.isNotEmpty() && expectedHeadings.any { it.normalizeHeading() == normalized }
	}

	private fun String.normalizeHeading(): String =
		filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (!link.host.equals(domain, ignoreCase = true) && !link.host.equals("www.$domain", ignoreCase = true)) {
			return null
		}
		if (link.pathSegments.firstOrNull() != "series") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		return resolver.resolveManga(this, url = seriesPath(slug))
	}

	private fun JSONObject.toManga(tagIndex: TagIndex): Manga? {
		val type = getStringOrNull("series_type")
		if (type != null && !type.equals("Novel", ignoreCase = true)) return null
		val slug = getStringOrNull("series_slug")?.trim()?.nullIfEmpty() ?: return null
		val title = getStringOrNull("title")?.plainText()?.nullIfEmpty() ?: return null
		val relativeUrl = seriesPath(slug)
		val cover = getStringOrNull("thumbnail")?.let { thumbnail ->
			optimizedCoverUrl(thumbnail, COVER_WIDTH)
		}
		val largeCover = getStringOrNull("thumbnail")?.let { thumbnail ->
			optimizedCoverUrl(thumbnail, LARGE_COVER_WIDTH)
		}
		val rating = getDoubleOrDefault("rating", 0.0)
			.takeIf { it.isFinite() && it > 0.0 }
			?.div(MAX_SITE_RATING)
			?.toFloat()
			?.coerceIn(0f, 1f)
			?: RATING_UNKNOWN
		val alternativeTitles = getStringOrNull("alternative_names")
			?.split('|', ';')
			?.mapNotNullTo(LinkedHashSet()) { it.plainText().trim().nullIfEmpty() }
			?.filterNotTo(LinkedHashSet()) { it.equals(title, ignoreCase = true) }
			.orEmpty()

		return Manga(
			id = generateUid(relativeUrl),
			title = title,
			altTitles = alternativeTitles,
			url = relativeUrl,
			publicUrl = seriesPageUrl(slug).toString(),
			rating = rating,
			contentRating = getContentRating(),
			coverUrl = cover,
			largeCoverUrl = largeCover,
			tags = getTags(tagIndex),
			state = if (getBooleanOrDefault("is_coming_soon", false)) {
				MangaState.UPCOMING
			} else {
				getStringOrNull("status").toMangaState()
			},
			authors = getAuthors(),
			description = getStringOrNull("description")?.toPlainDescription(),
			source = source,
		)
	}

	private fun JSONObject.getTags(tagIndex: TagIndex): Set<MangaTag> = buildSet {
		val tags = optJSONArray("tags") ?: JSONArray()
		for (index in 0 until tags.length()) {
			val tag = tags.optJSONObject(index) ?: continue
			val id = tag.optInt("id", INVALID_TAG_ID)
			val title = tag.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: continue
			add(tagIndex.tagsById[id] ?: MangaTag(title, id.takeIf { it > 0 }?.toString() ?: title, source))
		}
		if (getBooleanOrDefault("is_original", false)) {
			add(originalsTag)
		}
	}

	private fun JSONObject.getContentRating(): ContentRating {
		val tags = optJSONArray("tags") ?: return ContentRating.SAFE
		val names = (0 until tags.length()).mapNotNull { tags.optJSONObject(it)?.getStringOrNull("name") }
		return when {
			names.any { it.equals("Adult", ignoreCase = true) } -> ContentRating.ADULT
			names.any { it.equals("Mature", ignoreCase = true) } -> ContentRating.SUGGESTIVE
			else -> ContentRating.SAFE
		}
	}

	private fun JSONObject.getAuthors(): Set<String> = buildSet {
		getStringOrNull("author")?.trim()?.nullIfEmpty()?.let(::add)
		val authors = optJSONArray("authors") ?: return@buildSet
		for (index in 0 until authors.length()) {
			val value = when (val item = authors.opt(index)) {
				is JSONObject -> item.getStringOrNull("name")
				is String -> item
				else -> null
			}
			value?.trim()?.nullIfEmpty()?.let(::add)
		}
	}

	private fun JSONObject.toMangaChapter(slug: String): MangaChapter? {
		if (isLockedOrPaid()) return null
		val chapterSlug = getStringOrNull("chapter_slug")?.trim()?.nullIfEmpty() ?: return null
		val number = getStringOrNull("index")?.trim()?.toDoubleOrNull()
			?.takeIf { it.isFinite() && it >= 0.0 }
			?: CHAPTER_NUMBER_REGEX.find(chapterSlug)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
				?.takeIf { it.isFinite() && it >= 0.0 }
			?: 0.0
		val numberFloat = number.toFloat().takeIf(Float::isFinite) ?: return null
		val name = getStringOrNull("chapter_name")?.plainText()?.trim()?.nullIfEmpty()
		val rawTitle = getStringOrNull("chapter_title")?.plainText()?.trim()?.nullIfEmpty()
		val title = chapterDisplayTitle(name, rawTitle)
		val url = chapterPath(slug, chapterSlug)
		return MangaChapter(
			id = generateUid(url),
			title = title,
			number = numberFloat,
			volume = 0,
			url = url,
			scanlator = null,
			uploadDate = getStringOrNull("created_at").toEpochMillis(),
			branch = null,
			source = source,
		)
	}

	private fun chapterDisplayTitle(name: String?, rawTitle: String?): String? {
		val title = rawTitle?.let { CHAPTER_PREFIX_REGEX.replaceFirst(it, "") }?.trim()?.nullIfEmpty()
		if (title != null) return title
		return name?.let { CHAPTER_PREFIX_REGEX.replaceFirst(it, "") }?.trim()?.nullIfEmpty()
	}

	private fun JSONObject.isLockedOrPaid(): Boolean =
		getDoubleOrDefault("price", 0.0) > 0.0 ||
			getDoubleOrDefault("shard_cost", 0.0) > 0.0 ||
			getBooleanOrDefault("is_locked", false) ||
			getBooleanOrDefault("is_paid", false) ||
			getBooleanOrDefault("is_premium", false) ||
			getBooleanOrDefault("paywall", false) ||
			(optJSONObject("locked")?.getDoubleOrDefault("price", 0.0) ?: 0.0) > 0.0

	private fun JSONObject.isAbandoned(): Boolean = when (getStringOrNull("status")?.lowercase(Locale.ROOT)) {
		"dropped", "canceled", "cancelled" -> true
		else -> false
	}

	private fun String?.toMangaState(): MangaState? = when (this?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete", "finished" -> MangaState.FINISHED
		"hiatus", "on hiatus" -> MangaState.PAUSED
		"dropped", "canceled", "cancelled" -> MangaState.ABANDONED
		"upcoming", "coming soon" -> MangaState.UPCOMING
		else -> null
	}

	private fun MangaState.toApiStatus(): String? = when (this) {
		MangaState.ONGOING -> "Ongoing"
		MangaState.FINISHED -> "Completed"
		MangaState.PAUSED -> "Hiatus"
		else -> null
	}

	private fun SortOrder.toApiSort(): Pair<String, String> = when (this) {
		SortOrder.ADDED -> "created_at" to "desc"
		SortOrder.ADDED_ASC -> "created_at" to "asc"
		SortOrder.UPDATED -> "latest" to "desc"
		SortOrder.UPDATED_ASC -> "latest" to "asc"
		SortOrder.POPULARITY -> "total_views" to "desc"
		SortOrder.POPULARITY_ASC -> "total_views" to "asc"
		SortOrder.RATING -> "rating" to "desc"
		SortOrder.RATING_ASC -> "rating" to "asc"
		SortOrder.ALPHABETICAL -> "title" to "asc"
		SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
		else -> "created_at" to "desc"
	}

	private fun Set<MangaTag>.apiTagIds(): List<Int> = flatMap { tag ->
		if (tag.key == ORIGINALS_TAG_KEY) {
			emptyList()
		} else {
			tag.key.split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { id -> id > 0 } }
		}
	}.distinct()

	private fun List<Int>.toJsonArray(): JSONArray = JSONArray().also { array ->
		for (id in this) array.put(id)
	}

	private suspend fun loadTagIndexOrEmpty(): TagIndex =
		runCatchingCancellable { loadTagIndex() }.getOrDefault(TagIndex.EMPTY)

	private suspend fun loadTagIndex(): TagIndex {
		tagIndexCache?.let { return it }
		val response = JSONArray(webClient.httpGet(apiUrl("tags"), getApiHeaders()).parseRaw())
		val candidates = LinkedHashMap<String, TagCandidate>()
		for (index in 0 until response.length()) {
			val item = response.optJSONObject(index) ?: continue
			val id = item.optInt("id", INVALID_TAG_ID).takeIf { it > 0 } ?: continue
			val title = item.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: continue
			val count = item.optJSONObject("meta")?.getIntOrDefault("series_count", 0) ?: 0
			if (count <= 0) continue
			val nameKey = title.lowercase(Locale.ROOT)
			val candidate = TagCandidate(id, title, count)
			val old = candidates[nameKey]
			if (old == null || candidate.seriesCount > old.seriesCount) {
				candidates[nameKey] = candidate
			}
		}

		val availableTags = LinkedHashSet<MangaTag>()
		val tagsById = LinkedHashMap<Int, MangaTag>()
		for (candidate in candidates.values.sortedBy { it.title.lowercase(Locale.ROOT) }) {
			val tag = MangaTag(candidate.title, candidate.id.toString(), source)
			availableTags.add(tag)
			tagsById[candidate.id] = tag
		}
		availableTags.add(originalsTag)
		val result = TagIndex(availableTags, tagsById)
		tagIndexCache = result
		return result
	}

	private fun String.toSeriesSlug(): String {
		val url = toAbsoluteUrl(domain).toHttpUrlOrNull()
			?: throw ParseException("Unexpected We Tried TLS series URL", this)
		val seriesIndex = url.pathSegments.indexOf("series")
		return url.pathSegments.getOrNull(seriesIndex + 1)?.nullIfEmpty()
			?: throw ParseException("Missing We Tried TLS series slug", this)
	}

	private fun seriesPath(slug: String): String =
		urlBuilder().addPathSegment("series").addPathSegment(slug).build().encodedPath

	private fun seriesPageUrl(slug: String): HttpUrl =
		urlBuilder().addPathSegment("series").addPathSegment(slug).build()

	private fun chapterPath(slug: String, chapterSlug: String): String =
		urlBuilder()
			.addPathSegment("series")
			.addPathSegment(slug)
			.addPathSegment(chapterSlug)
			.build()
			.encodedPath

	private fun apiUrl(vararg segments: String): HttpUrl = API_BASE.toHttpUrl().newBuilder().apply {
		segments.forEach { addPathSegment(it) }
	}.build()

	private fun chapterListUrl(seriesId: Int, page: Int, perPage: Int): HttpUrl =
		apiUrl("chapters", seriesId.toString()).newBuilder()
			.addQueryParameter("page", page.toString())
			.addQueryParameter("perPage", perPage.toString())
			.addQueryParameter("order", "asc")
			.build()

	private fun optimizedCoverUrl(rawUrl: String, width: Int): String? {
		val thumbnail = rawUrl.trim().toHttpUrlOrNull() ?: return null
		if (!thumbnail.host.equals(COVER_HOST, ignoreCase = true)) return thumbnail.toString()
		return urlBuilder()
			.addPathSegment("_next")
			.addPathSegment("image")
			.addQueryParameter("url", thumbnail.toString())
			.addQueryParameter("w", width.toString())
			.addQueryParameter("q", "75")
			.build()
			.toString()
	}

	private fun String.plainText(): String = Jsoup.parseBodyFragment(this).text()

	private fun String.toPlainDescription(): String? {
		val body = Jsoup.parseBodyFragment(this).body()
		val paragraphs = body.select("p")
			.mapNotNull { it.text().trim().nullIfEmpty() }
		return paragraphs.ifEmpty { listOf(body.text().trim()).filter(String::isNotEmpty) }
			.joinToString("\n\n")
			.nullIfEmpty()
	}

	private fun String?.toEpochMillis(): Long = this?.let {
		runCatching { Instant.parse(it).toEpochMilli() }.getOrDefault(0L)
	} ?: 0L

	private data class TagCandidate(val id: Int, val title: String, val seriesCount: Int)

	private data class TagIndex(
		val availableTags: Set<MangaTag>,
		val tagsById: Map<Int, MangaTag>,
	) {
		companion object {
			val EMPTY = TagIndex(emptySet(), emptyMap())
		}
	}

	private companion object {
		const val API_BASE = "https://api.wetriedtls.com"
		const val COVER_HOST = "media.reaperscans.net"
		const val ORIGINALS_TAG_KEY = "__wetriedtls_originals__"
		const val INVALID_TAG_ID = -1
		const val PAGE_SIZE = 20
		const val API_MAX_PAGE_SIZE = 200
		const val FREE_CHAPTER_PAGE_SIZE = 500
		const val MAX_CATALOG_SCAN_PAGES = 1000
		const val MAX_CHAPTER_PAGES = 1000
		const val COVER_WIDTH = 384
		const val LARGE_COVER_WIDTH = 640
		const val MAX_SITE_RATING = 5.0
		const val DIVIDER_CHARACTERS = "-‐‑‒–—―−─━﹘﹣－═_~"
		val CHAPTER_NUMBER_REGEX = Regex(
			"""(?:chapter|chap|ch)[\s_-]*([0-9]+(?:\.[0-9]+)?)""",
			RegexOption.IGNORE_CASE,
		)
		val CHAPTER_PREFIX_REGEX = Regex(
			"""^\s*(?:chapter|chap(?:ter)?|ch\.?)\s*\d+(?:\.\d+)?(?:\s*[:\-–—.]?\s*)""",
			RegexOption.IGNORE_CASE,
		)
	}
}
