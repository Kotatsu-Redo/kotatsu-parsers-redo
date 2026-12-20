package org.koitharu.kotatsu.parsers.site.en

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNullToSet
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toChapterHtml
import java.time.Instant
import java.util.EnumSet
import java.util.Locale

/**
 * Fenrir Realm exposes its catalogue and chapter metadata through a public JSON API. The reader itself runs a
 * Turnstile check and loads the protected chapter body in the browser, so chapter text is extracted from the rendered
 * reader rather than trying to mint a read token or decrypt the API response outside the site's browser flow.
 */
@MangaSourceParser("FENRIR_REALM", "Fenrir Realm", "en", ContentType.NOVEL)
internal class FenrirRealm(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.FENRIR_REALM, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("fenrirealm.com")

	override val defaultSortOrder: SortOrder = SortOrder.UPDATED

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.UPDATED,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isMultipleTagsSupported = true,
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	@Volatile
	private var genresCache: List<Genre>? = null

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Referer", "https://$domain/")
		.build()

	private fun getApiHeaders(): Headers = getRequestHeaders().newBuilder()
		.set("Accept", "application/json")
		.build()

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val genres = loadGenres()
		return MangaListFilterOptions(
			availableTags = genres.mapTo(linkedSetOf<MangaTag>()) { genre ->
				MangaTag(title = genre.name, key = genre.uuid, source = source)
			},
			availableStates = EnumSet.of(
				MangaState.ONGOING,
				MangaState.FINISHED,
				MangaState.PAUSED,
				MangaState.ABANDONED,
			),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = apiUrl("series").newBuilder()
			.addQueryParameter("page", page.toString())
			.addQueryParameter("per_page", PAGE_SIZE.toString())
			.addQueryParameter("sort", order.toApiSort())
			.apply {
				val statuses = filter.states.flatMap { it.toApiStatuses() }.distinct()
				if (statuses.isEmpty()) {
					addQueryParameter("status", "any")
				} else {
					statuses.forEach { addQueryParameter("statuses[]", it) }
				}
				filter.query?.trim()?.nullIfEmpty()?.let { addQueryParameter("search", it) }
			}
			.build()

		val selectedGenres = if (filter.tags.isEmpty()) {
			emptyList()
		} else {
			loadGenres()
		}
		val filteredUrl = if (selectedGenres.isEmpty()) {
			url
		} else {
			url.newBuilder().apply {
				filter.tags.forEach { tag ->
					val id = selectedGenres.firstOrNull {
						it.uuid == tag.key || it.slug == tag.key || it.id.toString() == tag.key
					}?.id ?: tag.key.toIntOrNull()
					id?.let { addQueryParameter("genres[]", it.toString()) }
				}
			}.build()
		}

		val response = webClient.httpGet(filteredUrl, getApiHeaders()).parseJson()
		val items = response.optJSONArray("data") ?: return emptyList()
		return items.mapJSONNotNull { item ->
			val type = item.getStringOrNull("type")?.lowercase(Locale.ROOT)
			if (type != null && type !in NOVEL_TYPES) return@mapJSONNotNull null
			item.toManga()
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = extractSeriesSlug(manga.url)
		val details = fetchSeries(slug).toManga()
			?: throw ParseException("Fenrir Realm did not return series details", manga.url)
		return details.copy(chapters = fetchChapters(slug))
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val chapterUrl = page.url.toAbsoluteUrl(domain)
		val raw = runCatchingCancellable {
			context.evaluateJs(chapterUrl, READER_CONTENT_SCRIPT, READER_TIMEOUT_MS)
		}.getOrNull()
		val readerHtml = raw?.decodeWebViewString()?.takeIf { it.isNotBlank() }
			?: requestReaderVerification(chapterUrl)

		val document = Jsoup.parseBodyFragment(readerHtml, chapterUrl)
		val reader = document.selectFirst(READER_CONTAINER_SELECTOR)
			?: requestReaderVerification(chapterUrl)
		val content = reader.clone()
		content.select(
			"script, style, iframe, svg, noscript, [aria-hidden=true], .reader-attribution, " +
				"[data-fr-attr], [aria-label='Advertisement'], [role=complementary]",
		).remove()
		removeAttributions(content)
		stripInvisibleCharacters(content)

		val html = content.toChapterHtml(chapterUrl)
		if (Jsoup.parseBodyFragment(html).text().isBlank()) {
			requestReaderVerification(chapterUrl)
		}
		return context.htmlPageUrl(html)
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (!link.host.equals(domain, ignoreCase = true) || link.pathSegments.firstOrNull() != "series") {
			return null
		}
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		return fetchSeries(slug).toManga()
	}

	private suspend fun loadGenres(): List<Genre> {
		genresCache?.let { return it }
		val response = webClient.httpGet(apiUrl("taxonomies", "genres"), getApiHeaders()).parseRaw()
		val array = JSONArray(response)
		val genres = array.mapJSONNotNull { item ->
			val id = item.optInt("id", -1).takeIf { it > 0 } ?: return@mapJSONNotNull null
			val uuid = item.getStringOrNull("uuid") ?: return@mapJSONNotNull null
			val name = item.getStringOrNull("name") ?: return@mapJSONNotNull null
			val slug = item.getStringOrNull("slug") ?: return@mapJSONNotNull null
			Genre(id = id, uuid = uuid, name = name, slug = slug)
		}
		genresCache = genres
		return genres
	}

	private suspend fun fetchSeries(slug: String): JSONObject =
		webClient.httpGet(apiUrl("series", slug), getApiHeaders()).parseJson()

	private suspend fun fetchChapters(slug: String): List<MangaChapter> {
		val array = JSONArray(webClient.httpGet(apiUrl("series", slug, "chapters"), getApiHeaders()).parseRaw())
		val chapters = ArrayList<MangaChapter>(array.length())
		for (index in 0 until array.length()) {
			val item = array.optJSONObject(index) ?: continue
			val price = item.optJSONObject("locked")?.optDouble("price", 0.0) ?: 0.0
			if (price > 0.0) continue

			val numberValue = item.optDouble("number", Double.NaN)
			val number = if (numberValue.isNaN()) {
				(item.optInt("index", index) + 1).toFloat()
			} else {
				numberValue.toFloat()
			}
			val chapterSlug = item.getStringOrNull("slug")?.trim()?.nullIfEmpty()
				?: number.toDouble().formatNumber().nullIfEmpty()
				?: item.getStringOrNull("uuid")
				?: continue
			val group = item.optJSONObject("group")
			val groupSlug = group?.getStringOrNull("slug")?.trim()?.nullIfEmpty()
			val groupName = group?.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: groupSlug
			val part = item.getStringOrNull("part")?.trim()?.nullIfEmpty()
			val branch = listOfNotNull(
				groupName,
				part?.let { if (it.startsWith("part", ignoreCase = true)) it else "Part $it" },
			).joinToString(" · ").nullIfEmpty()
			val readerPath = buildString {
				append("/series/").append(slug.trim('/')).append('/')
				if (groupSlug != null) append(groupSlug.trim('/')).append('/')
				append(chapterSlug.trim('/'))
			}
			val title = item.getStringOrNull("title")?.trim()?.nullIfEmpty()
				?: stripChapterPrefix(item.getStringOrNull("name"), number)
			val uuid = item.getStringOrNull("uuid")
			val uploadDate = parseDate(item.getStringOrNull("created_at"))

			chapters.add(
				MangaChapter(
					id = generateUid(uuid ?: readerPath),
					title = title,
					number = number,
					volume = 0,
					url = readerPath,
					scanlator = null,
					uploadDate = uploadDate,
					branch = branch,
					source = source,
				),
			)
		}
		return chapters
	}

	private fun JSONObject.toManga(): Manga? {
		val slug = getStringOrNull("slug")?.trim()?.nullIfEmpty() ?: return null
		val title = getStringOrNull("title")?.trim()?.nullIfEmpty() ?: return null
		val uuid = getStringOrNull("uuid") ?: slug
		val tags = optJSONArray("genres")?.mapJSONNotNullToSet { genre ->
			val name = genre.getStringOrNull("name")?.trim()?.nullIfEmpty() ?: return@mapJSONNotNullToSet null
			val key = genre.getStringOrNull("uuid") ?: genre.getStringOrNull("slug") ?: name
			MangaTag(title = name, key = key, source = source)
		}.orEmpty()
		val author = getStringOrNull("author")?.trim()?.nullIfEmpty()
			?: optJSONObject("user")?.let { user ->
				user.getStringOrNull("name")?.trim()?.nullIfEmpty()
					?: user.getStringOrNull("username")?.trim()?.nullIfEmpty()
			}
		val cover = (getStringOrNull("cover") ?: getStringOrNull("cover_url"))
			?.trim()?.nullIfEmpty()?.toAbsoluteUrl(domain)
		val status = getStringOrNull("status")?.lowercase(Locale.ROOT)
		val explicitRating = getStringOrNull("content_rating")?.lowercase(Locale.ROOT)
		val rating = when (explicitRating) {
			"adult", "explicit", "18+" -> ContentRating.ADULT
			"suggestive" -> ContentRating.SUGGESTIVE
			"safe", "general" -> ContentRating.SAFE
			else -> if (tags.any { it.title.equals("Adult", ignoreCase = true) }) ContentRating.ADULT else null
		}
		return Manga(
			id = generateUid(uuid),
			title = title,
			altTitles = emptySet(),
			url = "/series/$slug",
			publicUrl = "https://$domain/series/$slug",
			rating = RATING_UNKNOWN,
			contentRating = rating,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = tags,
			state = status.toMangaState(),
			authors = setOfNotNull(author),
			description = getStringOrNull("description")?.trim()?.nullIfEmpty(),
			source = source,
		)
	}

	private fun apiUrl(vararg segments: String): HttpUrl = "https://$domain".toHttpUrl().newBuilder().apply {
		addPathSegment("api")
		addPathSegment("new")
		addPathSegment("v2")
		segments.forEach { addPathSegment(it) }
	}.build()

	private fun extractSeriesSlug(url: String): String {
		val path = url.substringBefore("~~").substringBefore('?').substringBefore('#')
		val slug = path.trim('/').substringAfterLast('/')
		return slug.nullIfEmpty() ?: throw ParseException("Invalid Fenrir Realm series URL", url)
	}

	private fun SortOrder.toApiSort(): String = when (this) {
		SortOrder.UPDATED -> "updated"
		SortOrder.NEWEST -> "latest"
		else -> "popular"
	}

	private fun MangaState.toApiStatuses(): List<String> = when (this) {
		MangaState.ONGOING -> listOf("on-going")
		MangaState.FINISHED -> listOf("completed")
		MangaState.PAUSED -> listOf("hiatus", "on-hold")
		MangaState.ABANDONED -> listOf("dropped")
		else -> emptyList()
	}

	private fun String?.toMangaState(): MangaState? = when (this?.replace('_', '-')?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing", "on-going" -> MangaState.ONGOING
		"completed", "complete" -> MangaState.FINISHED
		"hiatus", "on-hold", "on hold" -> MangaState.PAUSED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun String?.decodeWebViewString(): String? {
		val value = this?.trim()?.takeIf { it.isNotEmpty() } ?: return null
		if (!value.startsWith('"') || !value.endsWith('"')) return value
		return runCatching {
			JSONObject("{\"value\":$value}").getString("value")
		}.getOrDefault(value.removeSurrounding("\""))
	}

	private fun requestReaderVerification(url: String): Nothing {
		context.requestCloudflareVerification(this, url)
	}

	private fun removeAttributions(root: Element) {
		root.select("p, div, span, small").forEach { element ->
			val text = element.text().trim()
			if (text.startsWith("Copy reference:", ignoreCase = true) ||
				text.startsWith("Bookmark:", ignoreCase = true)
			) {
				element.remove()
			}
		}
	}

	private fun stripInvisibleCharacters(root: Element) {
		for (element in root.getAllElements()) {
			for (textNode in element.textNodes()) {
				textNode.text(INVISIBLE_CHARACTERS.replace(textNode.text(), ""))
			}
		}
	}

	private fun stripChapterPrefix(name: String?, number: Float): String? {
		val text = name?.trim()?.nullIfEmpty() ?: return null
		val prefix = Regex("(?i)^chapter\\s*${Regex.escape(number.formatNumber())}\\s*[-–—:：.]?\\s*")
		return prefix.replaceFirst(text, "").trim().nullIfEmpty()
	}

	private fun parseDate(value: String?): Long =
		value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrDefault(0L) } ?: 0L

	private fun Double.formatNumber(): String =
		if (isFinite() && this % 1.0 == 0.0) toLong().toString() else toString()

	private fun Float.formatNumber(): String =
		if (isFinite() && this % 1f == 0f) toInt().toString() else toString()

	private data class Genre(
		val id: Int,
		val uuid: String,
		val name: String,
		val slug: String,
	)

	private companion object {
		const val PAGE_SIZE = 24
		const val READER_TIMEOUT_MS = 60_000L
		const val READER_CONTAINER_SELECTOR = "[id^=reader-area-], .reader-area.touch-manipulation, div.content-area"
		val INVISIBLE_CHARACTERS = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF\\x{E0000}-\\x{E007F}\\x{E0100}-\\x{E01EF}]")
		val NOVEL_TYPES = setOf("novel", "web_novel", "light_novel", "original_novel")
		val READER_CONTENT_SCRIPT = """
			(() => {
				const roots = document.querySelectorAll('[id^="reader-area-"], .reader-area.touch-manipulation, div.content-area');
				for (const root of roots) {
					const paragraphs = [...root.querySelectorAll('p')].filter((p) =>
						p.getAttribute('aria-hidden') !== 'true' && !p.closest('[aria-hidden="true"]')
					);
					const text = paragraphs.map((p) => p.innerText || p.textContent || '').join('\n').trim();
					if (paragraphs.length > 0 && text &&
						!/^(?:verifying access|confirm you['’]re human to continue reading)/i.test(text)
					) {
						return root.outerHTML;
					}
				}
				return null;
			})()
		""".trimIndent()
	}
}
