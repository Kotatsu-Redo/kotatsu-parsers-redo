package org.koitharu.kotatsu.parsers.site.all

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

internal abstract class NovelCoolParser(
	context: MangaLoaderContext,
	source: MangaParserSource,
	defaultDomain: String,
	private val siteLang: String,
) : PagedMangaParser(context, source, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain(defaultDomain)

	private val availableTags = suspendLazy(initializer = ::fetchAvailableTags)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isAuthorSearchSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val hasWebFilters = filter.tags.isNotEmpty() ||
			filter.tagsExclude.isNotEmpty() ||
			filter.states.isNotEmpty() ||
			!filter.author.isNullOrBlank()

		if (hasWebFilters) {
			return searchWeb(page, filter)
		}

		val query = filter.query?.trim()?.nullIfEmpty()
		val endpoint = when {
			query != null -> "$API_URL/book/search/"
			order == SortOrder.UPDATED -> "$API_URL/elite/latest/"
			else -> "$API_URL/elite/hot/"
		}

		val payload = JSONObject().apply {
			put("appId", APP_ID)
			if (query != null) {
				put("keyword", query)
			}
			put("lang", siteLang)
			put("lc_type", "manga")
			put("page", page.toString())
			put("page_size", PAGE_SIZE.toString())
			put("secret", APP_SECRET)
		}

		val json = webClient.httpPost(endpoint, payload).parseJson()
		val list = json.optJSONArray("list") ?: return emptyList()
		return list.mapJSONNotNull { item ->
			val rawUrl = item.getStringOrNull("url") ?: return@mapJSONNotNull null
			val relUrl = rawUrl.toRelativeUrl(domain)
			val title = item.getStringOrNull("name") ?: return@mapJSONNotNull null
			Manga(
				id = generateUid(relUrl),
				url = relUrl,
				publicUrl = relUrl.toAbsoluteUrl(domain),
				coverUrl = item.getStringOrNull("cover"),
				title = title,
				altTitles = emptySet(),
				rating = RATING_UNKNOWN,
				tags = emptySet(),
				authors = emptySet(),
				state = null,
				source = source,
				contentRating = null,
			)
		}
	}

	private suspend fun searchWeb(page: Int, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder()
			.addPathSegment("search")
			.addPathSegment("")
			.apply {
				addQueryParameter("name", filter.query?.trim().orEmpty())
				if (!filter.author.isNullOrBlank()) {
					addQueryParameter("author", filter.author.trim())
				}
				if (filter.tags.isNotEmpty()) {
					addQueryParameter("category_id", filter.tags.joinToString(",", prefix = ",") { it.key })
				}
				if (filter.tagsExclude.isNotEmpty()) {
					addQueryParameter("out_category_id", filter.tagsExclude.joinToString(",", prefix = ",") { it.key })
				}
				filter.states.oneOrThrowIfMany()?.let { state ->
					val completed = when (state) {
						MangaState.FINISHED -> "YES"
						MangaState.ONGOING -> "NO"
						else -> ""
					}
					if (completed.isNotEmpty()) {
						addQueryParameter("completed_series", completed)
					}
				}
				addQueryParameter("page", page.toString())
			}
			.build()

		val doc = webClient.httpGet(url).parseHtml()
		return doc.select(".book-list .book-item:not(:has(.book-type-novel))").mapNotNull { element ->
			val a = element.selectFirst("a") ?: return@mapNotNull null
			val relUrl = a.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
			val title = element.selectFirst(".book-pic")?.attrOrNull("title")
				?: element.selectFirst(".book-name")?.textOrNull()
				?: a.attrOrNull("title")
				?: return@mapNotNull null
			val img = element.selectFirst("img")
			val coverUrl = img?.attrAsAbsoluteUrlOrNull("lazy_url") ?: img?.src()
			Manga(
				id = generateUid(relUrl),
				url = relUrl,
				publicUrl = relUrl.toAbsoluteUrl(domain),
				coverUrl = coverUrl,
				title = title,
				altTitles = emptySet(),
				rating = RATING_UNKNOWN,
				tags = emptySet(),
				authors = emptySet(),
				state = null,
				source = source,
				contentRating = null,
			)
		}
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/search/").parseHtml()
		return doc.select(".category-list .category-id-item").mapNotNullToSet { div ->
			val key = div.attrOrNull("cate_id") ?: return@mapNotNullToSet null
			val title = div.attrOrNull("title")?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null
			MangaTag(
				key = key,
				title = title,
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val fullUrl = manga.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(fullUrl).parseHtml()

		val title = doc.selectFirst("h1.bookinfo-title")?.textOrNull() ?: manga.title
		val description = doc.selectFirst("div.bk-summary-txt")?.textOrNull()
		val author = doc.selectFirst(".bookinfo-author > a")?.attrOrNull("title")
			?: doc.selectFirst(".bookinfo-author > a")?.textOrNull()
		val coverUrl = doc.selectFirst(".bookinfo-pic-img")?.src() ?: manga.coverUrl
		val statusSegment = doc.selectFirst(".bk-cate-type1 a")
			?.attrAsAbsoluteUrlOrNull("href")
			?.toHttpUrl()
			?.pathSegments
			?.lastOrNull()
		val state = when (statusSegment) {
			"updated.html" -> MangaState.ONGOING
			"completed.html" -> MangaState.FINISHED
			else -> null
		}

		val cachedTagsByTitle = availableTags.peek()
			?.associateBy { it.title.lowercase(Locale.ROOT) }
			.orEmpty()
		val tags = doc.select(".bk-cates .bk-cate-item a[title]").mapNotNullToSet { a ->
			val tagTitle = a.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null
			cachedTagsByTitle[tagTitle.lowercase(Locale.ROOT)] ?: MangaTag(
				key = a.attrOrNull("href")?.removeSuffix("/")?.substringAfterLast('/')
					?: tagTitle.lowercase(Locale.ROOT),
				title = tagTitle,
				source = source,
			)
		}

		val dateFormat = SimpleDateFormat("MMM d, yyyy", Locale.ENGLISH)
		val chapters = doc.select(".chapter-item-list a").mapChapters(reversed = true) { i, a ->
			val href = a.attrAsRelativeUrl("href")
			val name = a.attrOrNull("title") ?: a.textOrNull()
			val dateText = a.selectFirst(".chapter-item-time")?.textOrNull()
			MangaChapter(
				id = generateUid(href),
				title = name,
				number = i + 1f,
				volume = 0,
				url = href,
				scanlator = null,
				uploadDate = dateFormat.parseSafe(dateText),
				branch = null,
				source = source,
			)
		}

		return manga.copy(
			title = title,
			coverUrl = coverUrl,
			description = description,
			authors = setOfNotNull(author),
			state = state,
			tags = tags,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		var doc = getHtmlFollowingJsRedirect(chapter.url.toAbsoluteUrl(domain))

		val serverUrl = doc.selectFirst("a.vision-button")?.attrAsAbsoluteUrlOrNull("href")
		if (serverUrl != null) {
			val headers = Headers.Builder()
				.set("Referer", doc.location().ifBlank { chapter.url.toAbsoluteUrl(domain) })
				.build()
			doc = getHtmlFollowingJsRedirect(serverUrl, headers)
		}

		val scriptData = doc.selectFirst("script:containsData(all_imgs_url)")?.data()
		if (scriptData != null) {
			val arrayContent = scriptData
				.substringAfter("all_imgs_url: [", "")
				.substringBefore("]")
			val images = IMAGE_URL_REGEX.findAll(arrayContent)
				.map { it.groupValues[1].replace("\\/", "/") }
				.toList()
			if (images.isNotEmpty()) {
				return images.mapIndexed { idx, img ->
					MangaPage(
						id = generateUid("${chapter.url}#$idx"),
						url = img,
						preview = null,
						source = source,
					)
				}
			}
		}

		val options = doc.selectFirst(".mangaread-pagenav > .sl-page")?.select("option").orEmpty()
		if (options.isNotEmpty()) {
			return options.mapIndexedNotNull { idx, option ->
				val pageUrl = option.attrOrNull("value") ?: return@mapIndexedNotNull null
				MangaPage(
					id = generateUid("${chapter.url}#$idx"),
					url = pageUrl,
					preview = null,
					source = source,
				)
			}
		}

		doc.parseFailed("No images found in chapter")
	}

	override suspend fun getPageUrl(page: MangaPage): String {
		if (page.url.startsWith("http://") || page.url.startsWith("https://")) {
			if (!page.url.endsWith(".html") && !page.url.contains("/chapter/")) {
				return page.url
			}
		}
		val doc = webClient.httpGet(page.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.selectFirstOrThrow(".mangaread-manga-pic").requireSrc()
	}

	private suspend fun getHtmlFollowingJsRedirect(
		initialUrl: String,
		initialHeaders: Headers? = null,
	): Document {
		var currentUrl = initialUrl
		var currentHeaders = initialHeaders
		repeat(3) {
			val doc = if (currentHeaders != null) {
				webClient.httpGet(currentUrl, currentHeaders).parseHtml()
			} else {
				webClient.httpGet(currentUrl).parseHtml()
			}
			val script = doc.selectFirst("script:containsData(window.location.href)")?.html()
				?: return doc
			val target = JS_REDIRECT_REGEX.find(script)?.groupValues?.get(1)
				?: return doc
			val base = doc.location().ifBlank { currentUrl }.toHttpUrl()
			val resolved = base.resolve(target)?.toString() ?: return doc
			if (resolved == currentUrl) return doc
			currentHeaders = Headers.Builder()
				.set("Referer", base.toString())
				.build()
			currentUrl = resolved
		}
		return if (currentHeaders != null) {
			webClient.httpGet(currentUrl, currentHeaders).parseHtml()
		} else {
			webClient.httpGet(currentUrl).parseHtml()
		}
	}

	companion object {
		private const val API_URL = "https://api.novelcool.com"
		private const val APP_ID = "202201290625004"
		private const val APP_SECRET = "c73a8590641781f203660afca1d37ada"
		private const val PAGE_SIZE = 20

		private val IMAGE_URL_REGEX = Regex("""["'](https?://[^"']+)["']""")
		private val JS_REDIRECT_REGEX = Regex("""window\.location\.href\s*=\s*["']([^"']+)["']""")
	}

	@MangaSourceParser("NOVELCOOL_EN", "NovelCool (English)", "en")
	class English(context: MangaLoaderContext) :
		NovelCoolParser(context, MangaParserSource.NOVELCOOL_EN, "www.novelcool.com", "en")

	@MangaSourceParser("NOVELCOOL_ES", "NovelCool (Spanish)", "es")
	class Spanish(context: MangaLoaderContext) :
		NovelCoolParser(context, MangaParserSource.NOVELCOOL_ES, "es.novelcool.com", "es")

	@MangaSourceParser("NOVELCOOL_DE", "NovelCool (German)", "de")
	class German(context: MangaLoaderContext) :
		NovelCoolParser(context, MangaParserSource.NOVELCOOL_DE, "de.novelcool.com", "de")

	@MangaSourceParser("NOVELCOOL_RU", "NovelCool (Russian)", "ru")
	class Russian(context: MangaLoaderContext) :
		NovelCoolParser(context, MangaParserSource.NOVELCOOL_RU, "ru.novelcool.com", "ru")

	@MangaSourceParser("NOVELCOOL_IT", "NovelCool (Italian)", "it")
	class Italian(context: MangaLoaderContext) :
		NovelCoolParser(context, MangaParserSource.NOVELCOOL_IT, "it.novelcool.com", "it")

	@MangaSourceParser("NOVELCOOL_PTBR", "NovelCool (Portuguese)", "pt")
	class PortugueseBR(context: MangaLoaderContext) :
		NovelCoolParser(context, MangaParserSource.NOVELCOOL_PTBR, "br.novelcool.com", "br")

	@MangaSourceParser("NOVELCOOL_FR", "NovelCool (French)", "fr")
	class French(context: MangaLoaderContext) :
		NovelCoolParser(context, MangaParserSource.NOVELCOOL_FR, "fr.novelcool.com", "fr")
}
