package org.koitharu.kotatsu.parsers.site.en

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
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
import org.koitharu.kotatsu.parsers.util.htmlPageUrl
import org.koitharu.kotatsu.parsers.util.json.getDoubleOrDefault
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseRaw
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.selectFirstOrThrow
import org.koitharu.kotatsu.parsers.util.src
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.textPages
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toChapterHtml
import org.koitharu.kotatsu.parsers.util.toTitleCase
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("NOVELARCHIVE", "Novel Archive", "en", ContentType.NOVEL)
internal class NovelArchiveParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.NOVELARCHIVE, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("novelarchive.st")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
		isMultipleTagsSupported = true,
		isTagsExclusionSupported = true,
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Referer", "https://$domain/library")
		.build()

	private suspend fun getApiJson(url: String, challengeUrl: String = "https://$domain/library"): JSONObject {
		val headers = Headers.headersOf(
			"Accept",
			"application/json",
			"Referer",
			challengeUrl,
		)
		val body = try {
			webClient.httpGet(url, headers).parseRaw()
		} catch (e: HttpStatusException) {
			if (e.statusCode == 403 || e.statusCode == 503) {
				context.requestCloudflareVerification(this, challengeUrl)
			}
			throw e
		}
		val trimmed = body.trimStart()
		if (!trimmed.startsWith("{")) {
			context.requestCloudflareVerification(this, challengeUrl)
		}
		return JSONObject(trimmed)
	}

	private suspend fun loadLibraryDocViaWebView(url: String, readySelector: String): Document? {
		// WebViewExecutor.evaluateJs polls synchronously until the script returns a non-null/non-blank value.
		// Never return a Promise (Android WebView serializes Promises immediately as "{}").
		val script = """
			(() => {
				const title = (document.title || "").toLowerCase();
				const bodyText = (document.body && document.body.innerText ? document.body.innerText : "").toLowerCase();
				if (
					title.includes("just a moment") ||
					title.includes("attention required") ||
					bodyText.includes("sorry, you have been blocked") ||
					document.querySelector("iframe[src*='challenges.cloudflare.com'], .cf-turnstile, script[src*='challenge-platform']") !== null
				) {
					return "$CLOUDFLARE_MARKER";
				}
				const ready = document.querySelector("$readySelector") !== null;
				const empty = document.querySelector("#library-empty:not(.hidden)") !== null;
				if (ready || empty) {
					return document.documentElement ? document.documentElement.outerHTML : null;
				}
				return null;
			})();
		""".trimIndent()

		val raw = runCatchingCancellable {
			context.evaluateJs(url, script, timeout = 25000L)
		}.getOrNull()?.decodeJsString() ?: return null

		if (raw.isBlank() || raw == "{}") {
			return null
		}
		if (raw == CLOUDFLARE_MARKER || isCloudflarePage(raw)) {
			context.requestCloudflareVerification(this, url)
		}
		return Jsoup.parse(raw, url)
	}

	private fun String.decodeJsString(): String {
		val trimmed = trim()
		if (trimmed == "null" || trimmed == "undefined" || trimmed == "{}") return ""
		if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
			return runCatching { JSONArray("[$trimmed]").getString(0) }.getOrDefault(trimmed)
		}
		return trimmed
	}

	private fun isCloudflarePage(html: String): Boolean {
		val head = html.take(4096).lowercase(Locale.ROOT)
		return (head.contains("just a moment") && head.contains("cloudflare")) ||
			head.contains("attention required! | cloudflare") ||
			head.contains("cf-turnstile")
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val apiTags = runCatchingCancellable {
			val json = getApiJson("https://$domain/api/novels/genres")
			val arr = json.optJSONArray("genres") ?: JSONArray()
			buildSet {
				for (i in 0 until arr.length()) {
					val item = arr.opt(i) ?: continue
					when (item) {
						is JSONObject -> {
							val value = item.getStringOrNull("value") ?: item.getStringOrNull("label") ?: continue
							val label = item.getStringOrNull("label") ?: value.toTitleCase(sourceLocale)
							add(MangaTag(title = label, key = value, source = source))
						}
						is String -> {
							val value = item.trim().nullIfEmpty() ?: continue
							add(MangaTag(title = value.toTitleCase(sourceLocale), key = value, source = source))
						}
					}
				}
			}
		}.getOrDefault(emptySet())

		val tags = apiTags.ifEmpty {
			val doc = loadLibraryDocViaWebView("https://$domain/library", "#library-genre-filters button[data-genre]")
			doc?.select("#library-genre-filters button[data-genre]")?.mapNotNullTo(linkedSetOf()) { btn ->
				val key = btn.attr("data-genre").trim().nullIfEmpty() ?: return@mapNotNullTo null
				val label = btn.attr("title").trim().nullIfEmpty()
					?: btn.text().trim().removePrefix("+ ").removePrefix("− ").nullIfEmpty()
					?: key.toTitleCase(sourceLocale)
				MangaTag(title = label, key = key, source = source)
			}.orEmpty()
		}

		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(
				MangaState.ONGOING,
				MangaState.FINISHED,
				MangaState.PAUSED,
			),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val libraryUrl = buildLibraryUrl(page, order, filter)

		// Render the client-side /library page in the app's WebView (handles full pagination, search, sorts, genres)
		val webDoc = loadLibraryDocViaWebView(libraryUrl, "article.book-card a[href*='/novel?id=']")
		if (webDoc != null) {
			val cards = parseLibraryCards(webDoc)
			if (cards.isNotEmpty() || webDoc.selectFirst("#library-empty:not(.hidden)") != null) {
				return cards
			}
			val fallback = parseHomeNovels(webDoc)
			if (fallback.isNotEmpty()) {
				return fallback
			}
		}

		// Fallback for headless JVM environments where WebView is not available: try /api/novels, then SSR homepage
		val apiUrl = "https://$domain/api/novels".toHttpUrl().newBuilder().apply {
			addQueryParameter("page", page.toString())
			addQueryParameter("per_page", pageSize.toString())
			filter.query?.trim()?.nullIfEmpty()?.let {
				addQueryParameter("search", it)
				addQueryParameter("fuzzy", "1")
			}
			if (filter.tags.isNotEmpty()) {
				addQueryParameter("genres_include", filter.tags.joinToString(",") { it.key })
			}
			if (filter.tagsExclude.isNotEmpty()) {
				addQueryParameter("genres_exclude", filter.tagsExclude.joinToString(",") { it.key })
			}
			when (order) {
				SortOrder.POPULARITY -> addQueryParameter("sort", "popular")
				SortOrder.RATING -> addQueryParameter("sort", "rating")
				else -> Unit
			}
			when (filter.states.oneOrThrowIfMany()) {
				MangaState.ONGOING -> addQueryParameter("status", "ongoing")
				MangaState.FINISHED -> addQueryParameter("status", "completed")
				MangaState.PAUSED -> addQueryParameter("status", "hiatus")
				else -> Unit
			}
		}.build()

		return try {
			val json = getApiJson(apiUrl.toString())
			val novels = json.optJSONArray("novels") ?: return emptyList()
			novels.mapJSONNotNull { it.toManga() }
		} catch (e: Exception) {
			if (e is kotlinx.coroutines.CancellationException) throw e
			if (page == 1 && filter.query.isNullOrBlank() && filter.tags.isEmpty() && filter.tagsExclude.isEmpty() &&
				filter.states.isEmpty()
			) {
				val homeDoc = webClient.httpGet("https://$domain/").parseHtml()
				val homeNovels = parseHomeNovels(homeDoc)
				if (homeNovels.isNotEmpty()) {
					return homeNovels
				}
			}
			throw e
		}
	}

	private fun buildLibraryUrl(page: Int, order: SortOrder, filter: MangaListFilter): String =
		"https://$domain/library".toHttpUrl().newBuilder().apply {
			if (page > 1) {
				addQueryParameter("page", page.toString())
			}
			filter.query?.trim()?.nullIfEmpty()?.let {
				addQueryParameter("search", it)
			}
			if (filter.tags.isNotEmpty()) {
				addQueryParameter("gi", filter.tags.joinToString(",") { it.key })
			}
			if (filter.tagsExclude.isNotEmpty()) {
				addQueryParameter("ge", filter.tagsExclude.joinToString(",") { it.key })
			}
			when (order) {
				SortOrder.POPULARITY -> addQueryParameter("sort", "popular")
				SortOrder.RATING -> addQueryParameter("sort", "rating")
				else -> Unit
			}
			when (filter.states.oneOrThrowIfMany()) {
				MangaState.ONGOING -> addQueryParameter("status", "ongoing")
				MangaState.FINISHED -> addQueryParameter("status", "completed")
				MangaState.PAUSED -> addQueryParameter("status", "hiatus")
				else -> Unit
			}
		}.build().toString()

	internal fun parseLibraryCards(doc: Document): List<Manga> {
		val cards = doc.select("article.book-card")
		val seen = HashSet<String>(cards.size)
		return cards.mapNotNull { card ->
			val link = card.selectFirst("a[href*=/novel?id=]") ?: return@mapNotNull null
			val id = extractNovelId(link.attr("href")) ?: return@mapNotNull null
			if (id in seen) return@mapNotNull null

			val relUrl = "/novel?id=$id"
			val img = card.selectFirst("img.book-cover, img")
			val title = card.selectFirst("h3, h4")?.textOrNull()
				?: img?.attr("alt")?.trim()?.nullIfEmpty()
				?: return@mapNotNull null
			seen.add(id)
			val cover = img?.src()?.takeUnless { it.startsWith("data:") || it.contains("picsum.photos") }
				?: "https://$domain/api/novels/$id/cover?w=640&q=72&format=webp"
			val author = card.select("p").firstNotNullOfOrNull { p ->
				val txt = p.text().trim()
				if (txt.startsWith("by ", ignoreCase = true)) {
					txt.substring(3).trim().takeUnless { it.isEmpty() || it.equals("Unknown", ignoreCase = true) }
				} else {
					null
				}
			}
			val rating = card.selectFirst("span.text-amber-300")?.text()?.trim()?.toFloatOrNull()
				?.takeIf { it > 0f }
				?.let { (it / 5f).coerceIn(0f, 1f) }
				?: RATING_UNKNOWN

			Manga(
				id = generateUid(relUrl),
				title = title,
				altTitles = emptySet(),
				url = relUrl,
				publicUrl = relUrl.toAbsoluteUrl(domain),
				rating = rating,
				contentRating = null,
				coverUrl = cover,
				largeCoverUrl = cover,
				tags = emptySet(),
				state = null,
				authors = setOfNotNull(author),
				source = source,
			)
		}
	}

	private fun parseHomeNovels(doc: Document): List<Manga> {
		val links = doc.select("a[href^=/novel?id=]")
		val seen = HashSet<String>()
		val results = ArrayList<Manga>()
		for (a in links) {
			val href = a.attr("href").trim()
			val id = extractNovelId(href) ?: continue
			if (id in seen) continue
			val relUrl = "/novel?id=$id"
			val container = a.parent()?.takeIf {
				it.select("a[href^=/novel?id=]").mapNotNull { el -> extractNovelId(el.attr("href")) }.distinct().size == 1
			} ?: a
			val title = a.selectFirst("h4, h3")?.textOrNull()
				?: container.selectFirst("h4, h3, a[href^=/novel?id=]:not(:has(img))")?.textOrNull()
				?: a.selectFirst("img[alt]")?.attr("alt")?.removeSuffix(" cover")?.trim()?.nullIfEmpty()
				?: continue
			val cover = (a.selectFirst("img")?.src() ?: container.selectFirst("img")?.src())
				?: "https://$domain/api/novels/$id/cover?w=640&q=72&format=webp"
			seen.add(id)
			results.add(
				Manga(
					id = generateUid(relUrl),
					title = title,
					altTitles = emptySet(),
					url = relUrl,
					publicUrl = relUrl.toAbsoluteUrl(domain),
					rating = RATING_UNKNOWN,
					contentRating = null,
					coverUrl = cover,
					largeCoverUrl = cover,
					tags = emptySet(),
					state = null,
					authors = emptySet(),
					source = source,
				),
			)
		}
		return results
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val novelId = extractNovelId(manga.url)
			?: throw ParseException("Missing novel id", manga.publicUrl)
		val publicUrl = "https://$domain/novel?id=$novelId"

		// Try the JSON API first for exact chapter names; fall back to the SSR HTML page if API is gated.
		val apiResult = runCatchingCancellable {
			val response = webClient.httpGet(
				"https://$domain/api/novels/$novelId",
				Headers.headersOf("Accept", "application/json", "Referer", publicUrl),
			)
			val raw = response.parseRaw().trimStart()
			if (raw.startsWith("{")) JSONObject(raw).optJSONObject("novel") else null
		}.getOrNull()

		if (apiResult != null) {
			return parseDetailsFromJson(apiResult, novelId, manga)
		}

		val doc = webClient.httpGet(publicUrl).parseHtml()
		return parseDetailsFromHtml(doc, novelId, manga)
	}

	private fun parseDetailsFromJson(novel: JSONObject, novelId: String, fallback: Manga): Manga {
		val base = novel.toManga() ?: fallback
		val chapterNames = novel.optJSONArray("chapter_names")
		val chapters = if (chapterNames != null && chapterNames.length() > 0) {
			List(chapterNames.length()) { index ->
				val num = index + 1
				val name = chapterNames.optString(index).trim().nullIfEmpty() ?: "Chapter $num"
				val relUrl = "/reader?novel=$novelId&chapter=$num"
				MangaChapter(
					id = generateUid(relUrl),
					title = name,
					number = num.toFloat(),
					volume = 0,
					url = relUrl,
					scanlator = null,
					uploadDate = 0L,
					branch = null,
					source = source,
				)
			}
		} else {
			val total = novel.getIntOrDefault("total_chapters", 0).coerceAtLeast(0)
			buildNumberedChapters(novelId, total)
		}
		return base.copy(
			description = novel.getStringOrNull("description") ?: base.description,
			chapters = chapters,
		)
	}

	private fun parseDetailsFromHtml(doc: Document, novelId: String, fallback: Manga): Manga {
		val title = doc.selectFirst("h1#novel-title")?.textOrNull() ?: fallback.title
		val cover = doc.selectFirst("img#novel-cover")?.src() ?: fallback.coverUrl
		val description = doc.selectFirst("#novel-description")?.textOrNull() ?: fallback.description
		val author = doc.selectFirst("#novel-author")?.textOrNull()
		val statusText = doc.selectFirst("#novel-status")?.textOrNull()
		val tags = doc.select("#novel-genres a, #novel-genres span").mapNotNullTo(linkedSetOf()) { el ->
			val name = el.text().trim().nullIfEmpty() ?: return@mapNotNullTo null
			MangaTag(title = name, key = name, source = source)
		}

		var totalChapters = doc.selectFirst("#novel-total-chapters")?.text()
			?.replace(NON_DIGITS, "")?.toIntOrNull() ?: 0
		if (totalChapters <= 0) {
			for (a in doc.select("a[href*=/reader?]")) {
				val chNum = CHAPTER_PARAM_REGEX.find(a.attr("href"))?.groupValues?.getOrNull(1)?.toIntOrNull()
				if (chNum != null && chNum > totalChapters) {
					totalChapters = chNum
				}
			}
		}

		return fallback.copy(
			title = title,
			coverUrl = cover,
			largeCoverUrl = cover,
			description = description,
			authors = if (author != null) setOf(author) else fallback.authors,
			state = parseState(statusText) ?: fallback.state,
			tags = tags.ifEmpty { fallback.tags },
			chapters = buildNumberedChapters(novelId, totalChapters),
		)
	}

	private fun buildNumberedChapters(novelId: String, totalChapters: Int): List<MangaChapter> =
		List(totalChapters) { index ->
			val num = index + 1
			val relUrl = "/reader?novel=$novelId&chapter=$num"
			MangaChapter(
				id = generateUid(relUrl),
				title = "Chapter $num",
				number = num.toFloat(),
				volume = 0,
				url = relUrl,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			)
		}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
		textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val url = page.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(url).parseHtml()
		val article = doc.selectFirstOrThrow("article#reader-article, article.reading-content")
		return context.htmlPageUrl(article.toChapterHtml(url))
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.host != domain) return null
		val id = link.queryParameter("id") ?: link.queryParameter("novel") ?: return null
		if (id.isBlank()) return null
		val relUrl = "/novel?id=$id"
		val doc = webClient.httpGet(relUrl.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("h1#novel-title")?.textOrNull() ?: return null
		val cover = doc.selectFirst("img#novel-cover")?.src()
		return Manga(
			id = generateUid(relUrl),
			title = title,
			altTitles = emptySet(),
			url = relUrl,
			publicUrl = relUrl.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	private fun JSONObject.toManga(): Manga? {
		val id = getStringOrNull("id") ?: getStringOrNull("_id") ?: return null
		val title = getStringOrNull("title") ?: return null
		val relUrl = "/novel?id=$id"
		val cover = (getStringOrNull("cover_url")
			?: getStringOrNull("novel_image")
			?: getStringOrNull("image_url"))
			?.takeUnless { it.startsWith("data:") }
			?.toAbsoluteUrl(domain)
			?: "https://$domain/api/novels/$id/cover?w=640&q=72&format=webp"
		val rawRating = getDoubleOrDefault("rating", 0.0).toFloat()
		val rating = when {
			rawRating <= 0f -> RATING_UNKNOWN
			rawRating > 5f -> (rawRating / 10f).coerceIn(0f, 1f)
			else -> (rawRating / 5f).coerceIn(0f, 1f)
		}
		val author = getStringOrNull("author")?.takeUnless { it.equals("Unknown", ignoreCase = true) }
		val status = getStringOrNull("release_status") ?: getStringOrNull("ongoing")
		return Manga(
			id = generateUid(relUrl),
			title = title,
			altTitles = emptySet(),
			url = relUrl,
			publicUrl = relUrl.toAbsoluteUrl(domain),
			rating = rating,
			contentRating = null,
			coverUrl = cover,
			largeCoverUrl = cover,
			tags = parseGenres(opt("genres")),
			state = parseState(status),
			authors = setOfNotNull(author),
			description = getStringOrNull("description"),
			source = source,
		)
	}

	private fun parseGenres(raw: Any?): Set<MangaTag> {
		val result = LinkedHashSet<MangaTag>()
		when (raw) {
			is JSONArray -> {
				for (i in 0 until raw.length()) {
					val name = raw.optString(i).trim().nullIfEmpty() ?: continue
					if (!name.equals("Unknown", ignoreCase = true)) {
						result.add(MangaTag(title = name, key = name, source = source))
					}
				}
			}
			is String -> {
				raw.split("•", ",").forEach { part ->
					val name = part.trim().nullIfEmpty() ?: return@forEach
					if (!name.equals("Unknown", ignoreCase = true)) {
						result.add(MangaTag(title = name, key = name, source = source))
					}
				}
			}
		}
		return result
	}

	private fun parseState(raw: String?): MangaState? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing", "releasing", "true" -> MangaState.ONGOING
		"completed", "complete", "finished", "false" -> MangaState.FINISHED
		"hiatus", "on hiatus", "paused" -> MangaState.PAUSED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private fun extractNovelId(url: String): String? =
		ID_PARAM_REGEX.find(url)?.groupValues?.getOrNull(1)?.nullIfEmpty()

	private companion object {
		const val CLOUDFLARE_MARKER = "__CF_CHALLENGE__"
		val ID_PARAM_REGEX = Regex("""[?&](?:id|novel)=([^&]+)""")
		val CHAPTER_PARAM_REGEX = Regex("""[?&]chapter=(\d+)""")
		val NON_DIGITS = Regex("""\D+""")
	}
}
