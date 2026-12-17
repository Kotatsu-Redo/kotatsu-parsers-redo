package org.koitharu.kotatsu.parsers.site.galleryadults.all

import org.json.JSONArray
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.galleryadults.GalleryAdultsParser
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import java.util.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private const val CHARACTER_TAG_LABEL = "[character] "
private const val PARODY_TAG_LABEL = "[parody] "
private const val ARTIST_TAG_LABEL = "[artist] "
private const val GROUP_TAG_LABEL = "[group] "
private const val CHARACTER_KEY_PREFIX = "character:"
private const val PARODY_KEY_PREFIX = "parody:"
private const val ARTIST_KEY_PREFIX = "artist:"
private const val GROUP_KEY_PREFIX = "group:"

@MangaSourceParser("HENTAIENVY", "HentaiEnvy", type = ContentType.HENTAI)
internal class HentaiEnvy(context: MangaLoaderContext) :
	GalleryAdultsParser(context, MangaParserSource.HENTAIENVY, "hentaienvy.com", pageSize = 24) {

	override val filterCapabilities: MangaListFilterCapabilities
		get() = super.filterCapabilities.copy(
			isMultipleTagsSupported = true,
			isOriginalLocaleSupported = true,
		)

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED, SortOrder.POPULARITY)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableLocales = setOf(
			Locale.ENGLISH,
			Locale.JAPANESE,
			Locale("es"),
			Locale.FRENCH,
			Locale.KOREAN,
			Locale.GERMAN,
			Locale("ru"),
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildString {
			append("https://")
			append(domain)
			when {
				!filter.query.isNullOrEmpty() -> {
					append("/search/?key=")
					append(filter.query.urlEncoded())
					append("&")
				}

				filter.tags.size > 1 || filter.tags.any { it.isTyped() } ||
					(filter.tags.isNotEmpty() && filter.locale != null) -> {
					append("/search/?key=")
					append(buildSearchQuery(filter.tags, filter.locale))
					append("&")
				}

				else -> {
					if (filter.tags.isNotEmpty()) {
						filter.tags.oneOrThrowIfMany()?.let {
							append("/tag/")
							append(it.key)
							if (order == SortOrder.POPULARITY) {
								append("/popular")
							}
							append("/?")
						}
					} else if (filter.locale != null) {
						append("/language/")
						append(filter.locale.toLanguagePath())
						append("/?")
					} else {
						append("/?")
					}
				}
			}
			append("page=")
			append(page)
		}
		return parseMangaList(webClient.httpGet(url).parseHtml())
	}

	override fun parseMangaList(doc: Document): List<Manga> {
		return doc.select("article.hnv-gallery-card").mapNotNull { card ->
			val link = card.selectFirst("h2.hnv-gallery-card__title a[href]")
				?: card.selectFirst("a.hnv-gallery-card__cover[href]")
				?: return@mapNotNull null
			val href = link.attrAsRelativeUrl("href")
			Manga(
				id = generateUid(href),
				title = link.text().ifBlank { link.attr("aria-label").removePrefix("Open ") },
				altTitles = emptySet(),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				rating = RATING_UNKNOWN,
				contentRating = ContentRating.ADULT,
				coverUrl = card.selectFirst("a.hnv-gallery-card__cover img")?.src(),
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
	}

	override fun Element.parseTags(): Set<MangaTag> = select("a.hnv-gallery-tag[href^=/tag/]").mapToSet { a ->
		MangaTag(
			key = a.attr("href").removeSuffix("/").substringAfterLast('/'),
			title = (a.selectFirst("span.hnv-gallery-tag__name")?.textOrNull()
				?: a.attr("title")).toTitleCase(),
			source = source,
		)
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> = coroutineScope {
		(1..3).map { page ->
			async { getTagsPage(page) }
		}.awaitAll().flattenTo(androidx.collection.ArraySet(360))
	}

	private suspend fun getTagsPage(page: Int): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/tags/popular/?page=$page").parseHtml()
		return doc.select("li.hnv-legacy-taxonomy-item > a.hnv-legacy-taxonomy-item__button[href^=/tag/]")
			.mapToSet { a ->
				MangaTag(
					key = a.attr("href").removeSuffix("/").substringAfterLast('/'),
					title = (a.selectFirst("span.hnv-legacy-taxonomy-item__name")?.textOrNull()
						?: a.attr("title")).toTitleCase(),
					source = source,
				)
			}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val details = doc.selectFirstOrThrow("article.hnv-gallery-page")
		val metadata = details.selectFirst("div.hnv-gallery-metadata")

		fun entityTags(label: String, type: String, path: String): Set<MangaTag> =
			metadata?.entityGroup("$label:")
				?.select("a.hnv-gallery-tag[href^=/$path/]")
				?.mapToSet { a ->
					val name = (a.selectFirst("span.hnv-gallery-tag__name")?.textOrNull()
						?: a.attr("title")).toTitleCase()
					MangaTag(
						key = type + a.attr("href").removeSuffix("/").substringAfterLast('/'),
						title = when (type) {
							CHARACTER_KEY_PREFIX -> CHARACTER_TAG_LABEL
							PARODY_KEY_PREFIX -> PARODY_TAG_LABEL
							ARTIST_KEY_PREFIX -> ARTIST_TAG_LABEL
							else -> GROUP_TAG_LABEL
						} + name,
						source = source,
					)
				}.orEmpty()

		val tags = metadata?.entityGroup("Tags:")?.select("a.hnv-gallery-tag[href^=/tag/]")
			?.mapToSet { parseEntityTag(it) }.orEmpty()
		val authors = metadata?.entityGroup("Artists:")
			?.select("a.hnv-gallery-tag[href^=/artist/]")
			?.mapNotNullToSet { it.selectFirst("span.hnv-gallery-tag__name")?.textOrNull() }
			.orEmpty()
		val languages = metadata?.entityGroup("Languages:")
			?.select("a.hnv-gallery-tag[href^=/language/]")
			?.mapNotNull { it.selectFirst("span.hnv-gallery-tag__name")?.textOrNull() }
			.orEmpty()
		val chapterUrl = doc.selectFirstOrThrow("a.hnv-gallery-read[href]").attrAsRelativeUrl("href")
		val fullTitle = doc.getElementById("js-gallery-report-root")
			?.attr("data-title")
			?.takeIf { it.isNotBlank() }
			?: doc.selectFirst("h1#gallery-title")?.textOrNull()
			?: manga.title

		val parodies = entityTags("Parodies", PARODY_KEY_PREFIX, "parody")
		val artists = entityTags("Artists", ARTIST_KEY_PREFIX, "artist")
		val groups = entityTags("Groups", GROUP_KEY_PREFIX, "group")

		// The app shows these typed tags first; like NHentai they are not offered as filters.
		// Characters are not listed in the gallery metadata, so they cannot be shown here.
		val allTags = LinkedHashSet<MangaTag>(parodies.size + artists.size + groups.size + tags.size)
		allTags.addAll(parodies)
		allTags.addAll(artists)
		allTags.addAll(groups)
		allTags.addAll(tags)

		return manga.copy(
			title = fullTitle,
			coverUrl = doc.selectFirst("div.hnv-gallery-cover img[src]")?.src() ?: manga.coverUrl,
			tags = allTags,
			authors = authors,
			chapters = listOf(
				MangaChapter(
					id = manga.id,
					title = manga.title,
					number = 1f,
					volume = 0,
					url = chapterUrl,
					scanlator = null,
					uploadDate = 0L,
					branch = languages.joinToString(separator = " / "),
					source = source,
				),
			),
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		val reader = doc.selectFirstOrThrow("#readerApp")
		val baseUrl = reader.attr("data-reader-image-base").trimEnd('/')
		val pagesData = JSONArray(doc.requireElementById("readerPagesJson").html())
		return pagesData.mapJSON { jo ->
			val url = "$baseUrl/${jo.getInt("page")}.${jo.getString("ext")}"
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	override suspend fun getPageUrl(page: MangaPage): String = page.url

	private fun Element.entityGroup(label: String): Element? = select("div.hnv-gallery-entity-group").firstOrNull {
		it.selectFirst("span.hnv-gallery-entity-label")?.text()?.equals(label, ignoreCase = true) == true
	}

	private fun parseEntityTag(a: Element): MangaTag = MangaTag(
		key = a.attr("href").removeSuffix("/").substringAfterLast('/'),
		title = (a.selectFirst("span.hnv-gallery-tag__name")?.textOrNull()
			?: a.attr("title")).toTitleCase(),
		source = source,
	)

	private fun MangaTag.searchField(): String = when {
		key.startsWith(CHARACTER_KEY_PREFIX) -> "character"
		key.startsWith(PARODY_KEY_PREFIX) -> "parody"
		key.startsWith(ARTIST_KEY_PREFIX) -> "artist"
		key.startsWith(GROUP_KEY_PREFIX) -> "group"
		else -> "tag"
	}

	private fun MangaTag.isTyped(): Boolean = searchField() != "tag"

	private fun buildSearchQuery(tags: Collection<MangaTag>, language: Locale?): String = buildString {
		tags.forEach { tag ->
			val field = tag.searchField()
			val value = if (field == "tag") tag.key else tag.key.substringAfter(':')
			if (isNotEmpty()) append("+")
			append(field).append(":\"").append(value).append("\"")
		}
		language?.let { lc ->
			if (isNotEmpty()) append(" ")
			append(lc.toLanguagePath())
		}
	}

	override fun Locale.toLanguagePath() = when (language) {
		"ja" -> "japanese"
		"zh" -> "chinese"
		else -> getDisplayLanguage(Locale.ENGLISH).lowercase()
	}
}
