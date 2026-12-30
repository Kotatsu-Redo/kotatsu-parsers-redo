package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("LITENOVEL", "LiteNovel", "id", ContentType.NOVEL)
internal class LiteNovel(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.LITENOVEL, pageSize = 16) {

	override val configKeyDomain = ConfigKey.Domain("litenovel.id")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
		)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	private suspend fun loadDoc(url: String): Document {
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
			val label = input.parent()?.selectFirst("label")?.text()?.trim()?.nullIfEmpty() ?: key
			MangaTag(title = label, key = key, source = source)
		}
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val path = if (page > 1) "/advanced-search/page/$page/" else "/advanced-search/"
		val url = "https://$domain$path".toHttpUrl().newBuilder()
			.addQueryParameter("title", filter.query?.trim().orEmpty())
			.addQueryParameter(
				"order",
				when (order) {
					SortOrder.NEWEST -> "latest"
					SortOrder.POPULARITY -> "popular"
					SortOrder.ALPHABETICAL -> "title"
					else -> "update"
				},
			)
			.addQueryParameter(
				"status",
				when (filter.states.oneOrThrowIfMany()) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "completed"
					else -> ""
				},
			)
			.apply {
				// The form returns no results unless at least one country is selected.
				listOf("china", "jepang", "korea", "unknown").forEach { addQueryParameter("country[]", it) }
				filter.tags.forEach { addQueryParameter("genre[]", it.key) }
			}.build()
		return loadDoc(url.toString()).select(".flexbox2-content").mapNotNull { it.toManga() }
	}

	private fun Element.toManga(): Manga? {
		val link = selectFirst("a[href*=/series/]") ?: return null
		val path = link.attrAsRelativeUrlOrNull("href") ?: return null
		val title = link.attr("title").trim().nullIfEmpty()
			?: link.text().trim().nullIfEmpty()
			?: return null
		val cover = selectFirst("img")?.let { img ->
			img.attrAsAbsoluteUrlOrNull("src") ?: img.attrAsAbsoluteUrlOrNull("data-src")
		}
		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			coverUrl = cover,
			rating = parseRating(selectFirst(".score")?.text()),
			contentRating = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			description = selectFirst(".synops p")?.text()?.trim()?.nullIfEmpty(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = loadDoc(manga.url.toAbsoluteUrl(domain))
		val title = doc.selectFirst(".series-titlex h2")?.text()?.trim()?.nullIfEmpty() ?: manga.title
		val alt = doc.selectFirst(".series-titlex > span")?.text()?.trim()?.nullIfEmpty()
		val authors = doc.select(".series-infolist li").firstOrNull {
			it.selectFirst("b")?.text()?.trim()?.equals("Author", ignoreCase = true) == true
		}?.selectFirst("span")?.text()?.trim()?.takeIf { it.isNotEmpty() && it != "-" }
		val state = parseState(doc.selectFirst(".series-infoz .status")?.text())
		val chapterDateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.ROOT).apply { isLenient = false }
		val chapters = doc.select("ul.series-chapterlists li a[href]").mapChapters(reversed = true) { _, a ->
			val path = a.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
			val rawTitle = a.attr("title").trim().nullIfEmpty()
				?: a.selectFirst("span:not(.date)")?.text()?.trim()?.nullIfEmpty()
				?: a.text().trim().nullIfEmpty()
			val number = rawTitle?.let {
				CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull()
					?: VOLUME_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull()
			} ?: 0f
			MangaChapter(
				id = generateUid(path),
				title = rawTitle,
				number = number,
				volume = 0,
				url = path,
				scanlator = null,
				uploadDate = chapterDateFormat.parseSafe(a.selectFirst(".date")?.text()?.trim()),
				branch = null,
				source = source,
			)
		}
		val tags = doc.select(".series-genres a[href]").mapNotNullTo(LinkedHashSet()) { a ->
			val name = a.text().trim().nullIfEmpty() ?: return@mapNotNullTo null
			val key = a.attr("href").trimEnd('/').substringAfterLast('/').nullIfEmpty() ?: name
			MangaTag(title = name, key = key, source = source)
		}
		val cover = doc.selectFirst(".series-thumb img")?.let { img ->
			img.attrAsAbsoluteUrlOrNull("src") ?: img.attrAsAbsoluteUrlOrNull("data-src")
		} ?: manga.coverUrl
		val rating = doc.selectFirst("[itemprop=ratingValue]")?.let { el ->
			parseRating(el.attr("content").ifBlank { el.text() })
		}?.takeIf { it != RATING_UNKNOWN } ?: manga.rating
		return manga.copy(
			title = title,
			altTitles = setOfNotNull(alt?.takeUnless { it.equals(title, ignoreCase = true) }),
			coverUrl = cover,
			authors = setOfNotNull(authors).ifEmpty { manga.authors },
			description = doc.select(".series-synops p").mapNotNull { it.text().trim().nullIfEmpty() }
				.joinToString("\n\n").nullIfEmpty() ?: manga.description,
			tags = tags.ifEmpty { manga.tags },
			state = state ?: manga.state,
			rating = rating,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val url = page.url.toAbsoluteUrl(domain)
		val doc = loadDoc(url)
		val container = doc.selectFirst("div.tldariinggrissendiribrojangancopy")
			?: doc.selectFirst("#content")
			?: throw ParseException("LiteNovel: isi chapter tidak ditemukan", url)
		val body = container.clone()
		body.select(".ads, .advertisement, .adsbygoogle, script, style, ins, iframe, noscript").remove()
		if (body.text().isBlank() && body.selectFirst("img") == null) {
			throw ParseException("LiteNovel: chapter kosong", url)
		}
		return context.htmlPageUrl(body.toChapterHtml(url))
	}

	private fun parseState(value: String?): MangaState? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete", "tamat", "finished" -> MangaState.FINISHED
		"hiatus", "paused" -> MangaState.PAUSED
		else -> null
	}

	private fun parseRating(text: String?): Float {
		val value = text?.let { RATING_NUMBER.find(it)?.value?.replace(',', '.')?.toFloatOrNull() }
			?: return RATING_UNKNOWN
		return when {
			value <= 0f -> RATING_UNKNOWN
			value <= 1f -> value
			value <= 5f -> (value / 5f).coerceIn(0f, 1f)
			else -> (value / 10f).coerceIn(0f, 1f)
		}
	}

	private companion object {
		val CHAPTER_NUMBER = Regex("""(?i)\b(?:bab|chapter|chap|ch|episode)\s*[-:#]?\s*(\d+(?:\.\d+)?)""")
		val VOLUME_NUMBER = Regex("""(?i)\bvolume\s*[-:#]?\s*(\d+(?:\.\d+)?)""")
		val RATING_NUMBER = Regex("""\d+(?:[.,]\d+)?""")
	}
}
