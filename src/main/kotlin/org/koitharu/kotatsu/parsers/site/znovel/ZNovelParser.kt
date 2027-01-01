package org.koitharu.kotatsu.parsers.site.znovel

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

/**
 * Shared parser for sites using the ZNovel WordPress theme.
 * Per-site differences are expressed through the open hooks below;
 * defaults match the original SakuraNovel/IndoWebNovel behaviour.
 */
internal abstract class ZNovelParser(
	context: MangaLoaderContext,
	source: MangaParserSource,
	domain: String,
	private val displayName: String,
) : PagedMangaParser(context, source, pageSize = 16) {

	override val configKeyDomain = ConfigKey.Domain(domain)

	protected open val authorSearchSupported: Boolean = true

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			isAuthorSearchSupported = authorSearchSupported,
		)

	/** Chapter upload-date pattern used on the series page. */
	protected open val chapterDatePattern: String = "dd/MM/yyyy"

	/** Whether the advanced-search form accepts author/year/type params. */
	protected open val includeAuthorYearTypeParams: Boolean = true

	/** Whether selecting multiple states is an error instead of taking the first. */
	protected open val throwOnMultipleStates: Boolean = false

	/** Whether a missing genre label falls back to the genre key. */
	protected open val useKeyAsTagLabelFallback: Boolean = false

	/** Whether chapter HTML is base64-encoded in a data-content attribute. */
	protected open val decodeBase64ChapterContent: Boolean = false

	protected open val chapterAdSelectors: String =
		".ads, .advertisement, .adsbygoogle, script, style, ins, iframe, noscript"

	protected open fun sortParam(order: SortOrder): String = when (order) {
		SortOrder.NEWEST -> "latest"
		SortOrder.POPULARITY -> "popular"
		SortOrder.RATING -> "rating"
		SortOrder.ALPHABETICAL -> "title"
		SortOrder.ALPHABETICAL_DESC -> "titlereverse"
		else -> "update"
	}

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	protected suspend fun loadDoc(url: String): Document {
		val doc = try {
			webClient.httpGet(url).parseHtml()
		} catch (e: HttpStatusException) {
			if (e.statusCode == 403 || e.statusCode == 503) {
				context.requestCloudflareVerification(this, url)
			}
			throw e
		}
		if (doc.title().contains("just a moment", ignoreCase = true) &&
			doc.selectFirst("script[src*=challenge-platform], iframe[src*=challenges.cloudflare.com]") != null
		) {
			context.requestCloudflareVerification(this, url)
		}
		return doc
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val doc = loadDoc("https://$domain/advanced-search/")
		val tags = doc.select("input[name='genre[]']").mapNotNullTo(LinkedHashSet()) { input ->
			val key = input.attr("value").trim().nullIfEmpty() ?: return@mapNotNullTo null
			val label = input.parent()?.selectFirst("label")?.text()?.trim()?.nullIfEmpty()
				?: if (useKeyAsTagLabelFallback) key else return@mapNotNullTo null
			MangaTag(title = label, key = key, source = source)
		}
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val path = if (page > 1) "/advanced-search/page/$page/" else "/advanced-search/"
		val state = if (throwOnMultipleStates) filter.states.oneOrThrowIfMany() else filter.states.firstOrNull()
		val url = "https://$domain$path".toHttpUrl().newBuilder()
			.addQueryParameter("title", filter.query?.trim().orEmpty())
			.apply {
				if (includeAuthorYearTypeParams) {
					addQueryParameter("author", filter.author?.trim().orEmpty())
					addQueryParameter("yearx", "")
				}
			}
			.addQueryParameter(
				"status", when (state) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "completed"
					else -> ""
				},
			)
			.apply {
				if (includeAuthorYearTypeParams) {
					addQueryParameter("type", "")
				}
			}
			.addQueryParameter("order", sortParam(order))
			// The form returns no results unless at least one country is selected.
			.apply {
				listOf("china", "jepang", "korea", "unknown").forEach { addQueryParameter("country[]", it) }
				filter.tags.forEach { addQueryParameter("genre[]", it.key) }
			}.build()
		return loadDoc(url.toString()).select(".flexbox2-content").mapNotNull { card -> card.toManga() }
	}

	protected open fun Element.listTitle(link: Element): String? =
		link.attr("title").trim().nullIfEmpty()
			?: selectFirst(".flexbox2-title > span")?.text()?.trim()?.nullIfEmpty()

	protected open fun Element.listCoverUrl(): String? =
		selectFirst("img")?.src()

	protected open fun parseListRating(card: Element): Float =
		parseRating(card.selectFirst(".score")?.text())

	protected fun parseRating(text: String?): Float {
		val value = text?.let { RATING_NUMBER.find(it)?.value?.replace(',', '.')?.toFloatOrNull() }
			?: return RATING_UNKNOWN
		return when {
			value <= 0f -> RATING_UNKNOWN
			value <= 1f -> value
			value <= 5f -> (value / 5f).coerceIn(0f, 1f)
			else -> (value / 10f).coerceIn(0f, 1f)
		}
	}

	protected open fun Element.listContentRating(): ContentRating? =
		if (selectFirst(".adult") != null) ContentRating.ADULT else null

	protected open fun Element.listTags(): Set<MangaTag> =
		select(".genres a[href]").mapTo(LinkedHashSet()) { it.toTag() }

	protected open fun Element.listDescription(): String? =
		selectFirst(".synops")?.text()?.trim()?.nullIfEmpty()

	private fun Element.toManga(): Manga? {
		val link = selectFirst("a[href*=/series/]") ?: return null
		val path = link.attrAsRelativeUrlOrNull("href") ?: return null
		val title = listTitle(link) ?: return null
		return Manga(
			id = generateUid(path), title = title, altTitles = emptySet(), url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			coverUrl = listCoverUrl(),
			rating = parseListRating(this),
			contentRating = listContentRating(),
			tags = listTags(),
			state = null, authors = emptySet(),
			description = listDescription(), source = source,
		)
	}

	protected fun Element.toTag(): MangaTag = MangaTag(
		title = text().trim(), key = attr("href").trimEnd('/').substringAfterLast('/'), source = source,
	)

	protected open fun parseState(value: String?): MangaState? =
		when (value?.trim()?.lowercase(Locale.ROOT)) {
			"ongoing" -> MangaState.ONGOING
			"completed", "complete", "tamat", "finished" -> MangaState.FINISHED
			"hiatus", "paused" -> MangaState.PAUSED
			else -> null
		}

	protected open fun chapterRawTitle(a: Element): String? =
		a.attr("title").trim().nullIfEmpty()
			?: a.selectFirst("span:not(.date)")?.text()?.trim()?.nullIfEmpty()

	protected open fun chapterTitle(rawTitle: String?, seriesTitle: String): String? =
		rawTitle?.removePrefix(seriesTitle)?.trim()?.trimStart('-', '–', ':')?.trim()
			?.replace(Regex("\\s+Bahasa Indonesia$", RegexOption.IGNORE_CASE), "")
			?.trim()?.nullIfEmpty()

	protected open fun parseDetailTags(doc: Document): Set<MangaTag> =
		doc.select(".series-genres a[href]").mapTo(LinkedHashSet()) { it.toTag() }

	protected open fun parseDetailCover(doc: Document, manga: Manga): String? =
		doc.selectFirst(".series-thumb img")?.src() ?: manga.coverUrl

	protected open fun parseDetailRating(doc: Document, manga: Manga): Float =
		doc.selectFirst("[itemprop=ratingValue]")?.let { el ->
			parseRating(el.attr("content").ifBlank { el.text() })
		}?.takeIf { it != RATING_UNKNOWN } ?: manga.rating

	override suspend fun getDetails(manga: Manga): Manga {
		val url = manga.url.toAbsoluteUrl(domain)
		val doc = loadDoc(url)
		val title = doc.selectFirst(".series-titlex h2")?.text()?.trim()?.nullIfEmpty() ?: manga.title
		val alt = doc.selectFirst(".series-titlex > span")?.text()?.trim()?.nullIfEmpty()
		val authors = doc.select(".series-infolist li").firstOrNull {
			it.selectFirst("b")?.text()?.trim()?.equals("Author", ignoreCase = true) == true
		}?.selectFirst("span")?.text()?.trim()?.takeIf { it.isNotEmpty() && it != "-" }
		val state = parseState(doc.selectFirst(".series-infoz .status")?.text())
		val dateFormat = SimpleDateFormat(chapterDatePattern, Locale.ROOT).apply { isLenient = false }
		val chapters = doc.select("ul.series-chapterlists li a[href]").mapChapters(reversed = true) { i, a ->
			val path = a.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
			val rawTitle = chapterRawTitle(a)
			MangaChapter(
				id = generateUid(path), title = chapterTitle(rawTitle, title),
				number = i + 1f, volume = 0,
				url = path, scanlator = null,
				uploadDate = dateFormat.parseSafe(a.selectFirst(".date")?.text()?.trim()),
				branch = null, source = source,
			)
		}
		val tags = parseDetailTags(doc)
		return manga.copy(
			title = title,
			altTitles = setOfNotNull(alt?.takeUnless { it.equals(title, ignoreCase = true) }),
			coverUrl = parseDetailCover(doc, manga),
			authors = setOfNotNull(authors).ifEmpty { manga.authors },
			description = doc.select(".series-synops p").mapNotNull { it.text().trim().nullIfEmpty() }
				.joinToString("\n\n").nullIfEmpty() ?: manga.description,
			tags = tags.ifEmpty { manga.tags }, state = state ?: manga.state,
			rating = parseDetailRating(doc, manga),
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

	protected open fun selectChapterContainer(doc: Document): Element? =
		doc.selectFirst("#content")

	override suspend fun getPageUrl(page: MangaPage): String {
		val url = page.url.toAbsoluteUrl(domain)
		val doc = loadDoc(url)
		val container = selectChapterContainer(doc)
			?: throw ParseException("$displayName: isi chapter tidak ditemukan", url)
		val body = if (decodeBase64ChapterContent) {
			// The site's own reader decodes data-content with atob + UTF-8 on DOMContentLoaded.
			val encoded = container.attr("data-content").trim()
			if (encoded.isNotEmpty()) {
				val html = try {
					context.decodeBase64(encoded).toString(Charsets.UTF_8)
				} catch (e: IllegalArgumentException) {
					throw ParseException("$displayName: data chapter tidak valid", url, e)
				}
				Jsoup.parseBodyFragment(html, url).body()
			} else {
				container.clone()
			}
		} else {
			container.clone()
		}
		body.select(chapterAdSelectors).remove()
		if (body.text().isBlank() && body.selectFirst("img") == null) {
			throw ParseException("$displayName: chapter kosong", url)
		}
		return context.htmlPageUrl(body.toChapterHtml(url))
	}

	private companion object {
		val RATING_NUMBER = Regex("""\d+(?:[.,]\d+)?""")
	}
}
