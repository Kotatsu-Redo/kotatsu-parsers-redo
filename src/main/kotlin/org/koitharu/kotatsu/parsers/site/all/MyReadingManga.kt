package org.koitharu.kotatsu.parsers.site.all

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import org.koitharu.kotatsu.parsers.network.UserAgents
import org.koitharu.kotatsu.parsers.util.attrAsAbsoluteUrlOrNull
import org.koitharu.kotatsu.parsers.util.attrAsRelativeUrl
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.mapToSet
import org.koitharu.kotatsu.parsers.util.oneOrThrowIfMany
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.src
import org.koitharu.kotatsu.parsers.util.textOrNull
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("MYREADINGMANGA", "MyReadingManga", type = ContentType.HENTAI)
internal class MyReadingManga(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MYREADINGMANGA, 18) {

	override val configKeyDomain = ConfigKey.Domain("myreadingmanga.info")

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("User-Agent", UserAgents.CHROME_MOBILE)
		.build()

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
		)

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.RELEVANCE,
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
	)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchTags(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED,
		),
		availableContentRating = EnumSet.of(ContentRating.ADULT),
		availableLocales = setOf(
			Locale.ENGLISH,
			Locale.FRENCH,
			Locale.JAPANESE,
			Locale.CHINESE,
			Locale.GERMAN,
			Locale.ITALIAN,
			Locale.KOREAN,
			Locale.TRADITIONAL_CHINESE,
			Locale("es"), // Spanish
			Locale("pt"), // Portuguese
			Locale("ru"), // Russian
			Locale("tr"), // Turkish
			Locale("vi"), // Vietnamese
			Locale("ar"), // Arabic
			Locale("id"), // Indonesian (Bahasa)
			Locale("th"), // Thai
			Locale("pl"), // Polish
			Locale("sv"), // Swedish
			Locale("nl"), // Dutch (Flemish Dutch)
			Locale("hu"), // Hungarian
			Locale("hi"), // Hindi
			Locale("he"), // Hebrew
			Locale("el"), // Greek
			Locale("fi"), // Finnish
			Locale("fil"), // Filipino
			Locale("da"), // Danish
			Locale("cs"), // Czech
			Locale("hr"), // Croatian
			Locale("bg"), // Bulgarian
			Locale("zh", "HK"), // Cantonese
			Locale("fa"), // Persian
			Locale("sk"), // Slovak
			Locale("ro"), // Romanian
			Locale("no"), // Norwegian
			Locale("ms"), // Malay
			Locale("lt"), // Lithuanian
		),
	)

	private fun getLanguageSlug(locale: Locale?): String? {
		return when {
			locale?.language == "en" -> "english"
			locale?.language == "ja" -> "jp"
			locale?.language == "fr" -> "french"
			locale?.language == "zh" && locale.country == "TW" -> "traditional-chinese"
			locale?.language == "zh" && locale.country == "HK" -> "cantonese"
			locale?.language == "zh" -> "chinese"
			locale?.language == "de" -> "german"
			locale?.language == "it" -> "italian"
			locale?.language == "ko" -> "korean"
			locale?.language == "es" -> "spanish"
			locale?.language == "pt" -> "portuguese"
			locale?.language == "ru" -> "russian"
			locale?.language == "tr" -> "turkish"
			locale?.language == "vi" -> "vietnamese"
			locale?.language == "ar" -> "arabic"
			locale?.language == "id" || locale?.language == "in" -> "bahasa"
			locale?.language == "th" -> "thai"
			locale?.language == "pl" -> "polish"
			locale?.language == "sv" -> "swedish"
			locale?.language == "nl" -> "flemish-dutch"
			locale?.language == "hu" -> "hungarian"
			locale?.language == "hi" -> "hindi"
			locale?.language == "he" || locale?.language == "iw" -> "hebrew"
			locale?.language == "el" -> "greek"
			locale?.language == "fi" -> "finnish"
			locale?.language == "fil" -> "filipino"
			locale?.language == "da" -> "danish"
			locale?.language == "cs" -> "czech"
			locale?.language == "hr" -> "croatian"
			locale?.language == "bg" -> "bulgarian"
			locale?.language == "fa" -> "persian"
			locale?.language == "sk" -> "slovak"
			locale?.language == "ro" -> "romanian"
			locale?.language == "no" || locale?.language == "nb" -> "norwegian-bokmal"
			locale?.language == "ms" -> "malay"
			locale?.language == "lt" -> "lithuanian"
			else -> null // all
		}
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder().apply {
			if (page > 1) {
				addPathSegment("page")
				addPathSegment(page.toString())
			}

			addQueryParameter(
				"ep_sort",
				when (order) {
					SortOrder.NEWEST -> "date"
					SortOrder.NEWEST_ASC -> "date_asc"
					SortOrder.RELEVANCE -> "relevance"
					else -> "date"
				},
			)
			addQueryParameter("s", filter.query.orEmpty())

			getLanguageSlug(filter.locale)?.let { langSlug ->
				addQueryParameter("ep_filter_lang", langSlug)
			}

			filter.states.oneOrThrowIfMany()?.let { state ->
				val statusParam = when (state) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "completed"
					MangaState.PAUSED -> "hiatus"
					MangaState.ABANDONED -> "dropped"
					else -> null
				}
				if (statusParam != null) {
					addQueryParameter("ep_filter_status", statusParam)
				}
			}

			if (filter.tags.isNotEmpty()) {
				val genres = mutableListOf<String>()
				val categories = mutableListOf<String>()
				val postTags = mutableListOf<String>()
				for (tag in filter.tags) {
					when {
						tag.key.startsWith(TAG_PREFIX_CATEGORY) -> categories.add(tag.key.removePrefix(TAG_PREFIX_CATEGORY))
						tag.key.startsWith(TAG_PREFIX_POST_TAG) -> postTags.add(tag.key.removePrefix(TAG_PREFIX_POST_TAG))
						else -> genres.add(tag.key.removePrefix(TAG_PREFIX_GENRE))
					}
				}
				if (genres.isNotEmpty()) {
					addQueryParameter("ep_filter_genre", genres.joinToString(","))
				}
				if (categories.isNotEmpty()) {
					addQueryParameter("ep_filter_category", categories.joinToString(","))
				}
				if (postTags.isNotEmpty()) {
					addQueryParameter("ep_filter_post_tag", postTags.joinToString(","))
				}
			}
		}.build()

		val doc = webClient.httpGet(url).parseHtml()
		return parseMangaList(doc)
	}

	private fun parseMangaList(doc: Document): List<Manga> {
		return doc.select("article:not(.category-video)").mapNotNull { element ->
			val titleElement = element.selectFirst("h2.entry-title a")
				?: element.selectFirst("a[rel]")
				?: return@mapNotNull null
			val thumbnailElement = element.selectFirst("a.entry-image-link img")
			val relativeUrl = titleElement.attrAsRelativeUrl("href")

			Manga(
				id = generateUid(relativeUrl),
				title = cleanTitle(titleElement.text()),
				altTitles = emptySet(),
				url = relativeUrl,
				publicUrl = relativeUrl.toAbsoluteUrl(domain),
				rating = RATING_UNKNOWN,
				contentRating = ContentRating.ADULT,
				coverUrl = removeThumbnailResize(findImageSrc(thumbnailElement)),
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val rawTitle = doc.selectFirst("h1.entry-title, h1")?.textOrNull()
		val title = rawTitle ?: manga.title

		val altTitles = mutableSetOf<String>()
		val altTitleElement = doc.selectFirst("p.alt-title-class")
		if (altTitleElement != null) {
			var nextElement = altTitleElement.nextElementSibling()
			while (nextElement != null && nextElement.tagName() == "p" &&
				!nextElement.hasClass("info-class") && !nextElement.hasClass("chapter-class")
			) {
				val altTitle = nextElement.textOrNull()
				if (altTitle != null) {
					altTitles.add(altTitle)
				}
				nextElement = nextElement.nextElementSibling()
			}
		}

		val descParts = mutableListOf<String>()
		val scanlatedBy = doc.selectFirst(".entry-terms:has(a[href*=group])")
			?.select("a[href*=group]")
			?.mapNotNull { it.textOrNull() }
			?.takeIf { it.isNotEmpty() }
			?.joinToString(prefix = "Scanlated by: ")
		if (scanlatedBy != null) {
			descParts.add(scanlatedBy)
		}

		val descriptionElement = doc.selectFirst("p.info-class")
		if (descriptionElement != null) {
			var nextElement = descriptionElement.nextElementSibling()
			while (nextElement != null && nextElement.tagName() == "p" &&
				!nextElement.hasClass("chapter-class") && !nextElement.hasClass("alt-title-class")
			) {
				nextElement.textOrNull()?.let(descParts::add)
				nextElement = nextElement.nextElementSibling()
			}
		}

		if (descParts.isEmpty() || (descParts.size == 1 && scanlatedBy != null)) {
			val extendedDescription = doc.select(".entry-content p:not(p:containsOwn(|)):not(.chapter-class + p)")
				.mapNotNull { it.textOrNull() }
				.joinToString("\n")
				.ifEmpty {
					doc.select("div.entry-content p strong")
						.mapNotNull { it.textOrNull() }
						.joinToString("\n")
				}
			if (extendedDescription.isNotEmpty()) {
				descParts.add(extendedDescription)
			}
		}

		val description = descParts.joinToString("\n\n").ifEmpty { title }

		val authorFromTitle = title.substringAfter("[", "").substringBefore("]").trim()
		val authorFromTag = doc.select("span.entry-tags a[href*='/tag/']")
			.firstOrNull { it.text().contains("(") && it.text().contains(")") }
			?.textOrNull()
		val author = authorFromTag ?: authorFromTitle

		val genres = buildSet {
			doc.select("span.entry-terms:has(span:contains(Genre:)) a, .entry-header p a[href*=genre]").forEach { element ->
				val key = element.attr("href").substringAfterLast("/genre/").substringBefore("/").trim()
				val tagTitle = element.text().removeSuffix(",").trim()
				if (key.isNotEmpty() && tagTitle.isNotEmpty()) {
					add(MangaTag(title = tagTitle.toTitleCase(), key = "$TAG_PREFIX_GENRE$key", source = source))
				}
			}
			doc.select("span.entry-categories a[href]").forEach { element ->
				val key = element.attr("href").trimEnd('/').substringAfterLast('/').trim()
				val tagTitle = element.text().removeSuffix(",").trim()
				if (key.isNotEmpty() && tagTitle.isNotEmpty()) {
					add(MangaTag(title = tagTitle.toTitleCase(), key = "$TAG_PREFIX_CATEGORY$key", source = source))
				}
			}
			doc.select("span.entry-tags a[href*=/tag/]").forEach { element ->
				val key = element.attr("href").substringAfterLast("/tag/").substringBefore("/").trim()
				val tagTitle = element.text().removeSuffix(",").trim()
				if (key.isNotEmpty() && tagTitle.isNotEmpty()) {
					add(MangaTag(title = tagTitle.toTitleCase(), key = "$TAG_PREFIX_POST_TAG$key", source = source))
				}
			}
		}

		val state = when (doc.selectFirst("a[href*=status]")?.textOrNull()) {
			"Ongoing" -> MangaState.ONGOING
			"Completed" -> MangaState.FINISHED
			"Hiatus" -> MangaState.PAUSED
			"Dropped" -> MangaState.ABANDONED
			else -> null
		}

		val coverUrl = manga.coverUrl ?: runCatchingCancellable {
			val searchUrl = urlBuilder()
				.addQueryParameter("s", manga.url.toAbsoluteUrl(domain))
				.build()
			val searchDoc = webClient.httpGet(searchUrl).parseHtml()
			removeThumbnailResize(findImageSrc(searchDoc.selectFirst("div.ep-search-content div.entry-content img")))
		}.getOrNull()

		val chapters = parseChapters(doc, manga.url)

		return manga.copy(
			title = rawTitle?.let(::cleanTitle)?.ifEmpty { null } ?: manga.title,
			altTitles = altTitles,
			coverUrl = coverUrl,
			description = description,
			tags = genres,
			state = state,
			authors = setOfNotNull(author.takeIf { it.isNotEmpty() && it != title }),
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()

		val images = (doc.select("div.entry-content img") + doc.select("div.separator img[data-src]"))
			.mapNotNull { findImageSrc(it) }
			.filterNot { src ->
				src.contains("GH-") || src.contains("nucarnival")
			}
			.distinct()

		return images.map { url ->
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	private suspend fun fetchTags(): Set<MangaTag> {
		val searchUrl = urlBuilder().addQueryParameter("s", "").build()
		val doc = webClient.httpGet(searchUrl).parseHtml()
		val tags = linkedSetOf<MangaTag>()

		doc.select("div.ep-filter-widget div.term[data-term-slug]").forEach { term ->
			val slug = term.attr("data-term-slug").trim()
			val href = term.selectFirst("a")?.attr("href").orEmpty()
			val title = term.selectFirst("a")?.textOrNull()?.toTitleCase() ?: return@forEach
			if (slug.isEmpty()) return@forEach

			val prefix = when {
				"ep_filter_genre=" in href -> TAG_PREFIX_GENRE
				"ep_filter_category=" in href -> TAG_PREFIX_CATEGORY
				"ep_filter_post_tag=" in href -> TAG_PREFIX_POST_TAG
				else -> return@forEach
			}
			tags.add(
				MangaTag(
					title = title,
					key = "$prefix$slug",
					source = source,
				),
			)
		}

		if (tags.isNotEmpty()) {
			return tags
		}

		return doc.select(".tagcloud a[href*=/genre/]").mapToSet { element ->
			MangaTag(
				title = element.text().substringBefore(" (").trim().toTitleCase(),
				key = TAG_PREFIX_GENRE + element.attr("href").trimEnd('/').substringAfterLast('/'),
				source = source,
			)
		}
	}

	private fun cleanTitle(title: String): String =
		title.replace(TITLE_REGEX, "").substringBeforeLast("(").trim()

	private fun removeThumbnailResize(thumbnailUrl: String?): String? =
		thumbnailUrl?.replace(RESIZED_THUMBNAIL_REGEX, "")

	private fun findImageSrc(element: Element?): String? {
		element ?: return null

		return when {
			element.attr("data-src").contains(EXTENSION_REGEX) ->
				element.attrAsAbsoluteUrlOrNull("data-src")
			element.attr("data-cfsrc").contains(EXTENSION_REGEX) ->
				element.attrAsAbsoluteUrlOrNull("data-cfsrc")
			element.attr("src").contains(EXTENSION_REGEX) ->
				element.attrAsAbsoluteUrlOrNull("src")
			element.hasAttr("data-lazy-src") ->
				element.attrAsAbsoluteUrlOrNull("data-lazy-src")
			else -> element.src()
		}
	}

	private fun parseChapters(document: Document, mangaRelativeUrl: String): List<MangaChapter> {
		val chapters = mutableListOf<MangaChapter>()
		val baseRelativeUrl = mangaRelativeUrl.removeSuffix("/")
		val date = parseDate(document.selectFirst("time.entry-time")?.text().orEmpty())

		// Look for chapter information
		val chapterClass = document.selectFirst("div.chapter-class")

		// Check if there's a chapter title after the chapter-class div
		var chapterTitle: String? = null
		if (chapterClass != null) {
			var nextElement = chapterClass.nextElementSibling()
			while (nextElement != null && nextElement.tagName() != "div") {
				if (nextElement.tagName() == "p" && nextElement.text().contains("Chapter", ignoreCase = true)) {
					chapterTitle = nextElement.textOrNull()
					break
				}
				nextElement = nextElement.nextElementSibling()
			}
		}

		// Check for pagination
		val paginationInContent = document
			.select("div.entry-pagination a.page-numbers, div.chapter-class .entry-pagination a.page-numbers, a.page-numbers")
			.mapNotNull { it.text().toIntOrNull() }
			.maxOrNull()

		if (paginationInContent != null && paginationInContent > 1) {
			// Multiple-page manga with chapters
			for (i in 1..paginationInContent) {
				val title = when {
					chapterTitle != null && i == 1 -> chapterTitle
					chapterTitle != null -> chapterTitle.replace("1", i.toString())
					else -> "Part $i"
				}
				val chapterUrl = if (i == 1) baseRelativeUrl else "$baseRelativeUrl/$i/"

				chapters.add(
					MangaChapter(
						id = generateUid("$baseRelativeUrl/$i"),
						title = title,
						number = i.toFloat(),
						url = chapterUrl,
						uploadDate = date,
						source = source,
						scanlator = null,
						branch = null,
						volume = 0,
					),
				)
			}
		} else {
			// Single page manga or no pagination found
			chapters.add(
				MangaChapter(
					id = generateUid(baseRelativeUrl),
					title = chapterTitle ?: "Complete",
					number = 1f,
					url = baseRelativeUrl,
					uploadDate = date,
					source = source,
					scanlator = null,
					branch = null,
					volume = 0,
				),
			)
		}

		return chapters
	}

	private fun parseDate(date: String): Long {
		if (date.isBlank()) return 0L
		return try {
			SimpleDateFormat("MMMM d, yyyy", Locale.US).parse(date)?.time ?: 0L
		} catch (_: Exception) {
			0L
		}
	}

	private companion object {
		const val TAG_PREFIX_GENRE = "genre:"
		const val TAG_PREFIX_CATEGORY = "cat:"
		const val TAG_PREFIX_POST_TAG = "tag:"
		val TITLE_REGEX = Regex("""\[[^]]*]""")
		val EXTENSION_REGEX = Regex("""\.(jpg|png|jpeg|webp)""", RegexOption.IGNORE_CASE)
		val RESIZED_THUMBNAIL_REGEX = Regex("""-\d+x\d+(?=\.\w+$)""")
	}
}

