package org.koitharu.kotatsu.parsers.site.fr

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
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
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toRelativeUrl
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.text.Normalizer
import java.util.EnumSet

/**
 * Parser for Mangas Kaï (mangaskai.com), the site that replaced mangas-origines.fr.
 *
 * The old WordPress/Madara site was rebuilt as a Nuxt app backed by a small JSON API:
 *  - `GET /wp/oeuvres`                  the whole catalogue, as positional arrays;
 *  - `GET /wp/fiche/{slug}`             one series with its complete chapter list;
 *  - `GET /wp/chapitre/{slug}/{chap}`   the pages of one chapter.
 *
 * The source id stays MANGASORIGINES so existing users keep their saved source and library.
 * Manga and chapter ids are derived from the legacy `/oeuvre/...` paths so that favorites and
 * reading history saved before the migration still match; URLs containing the old `?style=list`
 * suffix are still accepted by [getPages].
 */
@MangaSourceParser("MANGASORIGINES", "Mangas Kaï", "fr")
internal class MangasOrigines(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MANGASORIGINES, pageSize = 60) {

	override val configKeyDomain = ConfigKey.Domain("mangaskai.com")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
		isMultipleTagsSupported = true,
		isTagsExclusionSupported = true,
		isAuthorSearchSupported = true,
	)

	private companion object {
		// The catalogue is a single document; keep it briefly so that typing a search or opening the
		// filter sheet does not download it again each time.
		private const val CATALOGUE_TTL_MS = 2 * 60 * 1000L

		private const val LEGACY_UPLOADS_PATH = "/wp-content/uploads/"
		private const val IMAGE_BASE_PATH = "/i/w/"

		// Indices of the positional arrays in the "s" list of /wp/oeuvres.
		private const val F_TITLE = 1
		private const val F_SLUG = 2
		private const val F_COVER = 3
		private const val F_LARGE_COVER = 4
		private const val F_TYPE = 5
		private const val F_GENRES = 6
		private const val F_WEEK_VIEWS = 7
		private const val F_VIEWS = 8
		private const val F_RATING = 9
		private const val F_FINISHED = 10
		private const val F_CHAPTER_COUNT = 11
		private const val F_UPDATED = 12
		private const val F_AUTHOR = 13
		private const val F_LATEST_CHAPTER = 15

		private val CHAPTER_NUMBER_REGEX = Regex("""(\d+)(?:[-_.](\d+))?""")
		private val ALT_TITLES_SEPARATOR = Regex("""\s*[,;|]\s*""")
		private val DIACRITICS_REGEX = Regex("""\p{Mn}+""")
		private val NON_WORD_REGEX = Regex("""[^\p{L}\p{N}]+""")
		private val WHITESPACE_REGEX = Regex("""\s+""")
	}

	private class CatalogueEntry(
		val manga: Manga,
		val type: ContentType?,
		val author: String,
		val views: Long,
		val weekViews: Long,
		val updatedAt: Long,
		val searchKey: String,
	)

	private class Catalogue(
		val entries: List<CatalogueEntry>,
		val tags: Set<MangaTag>,
	)

	private val catalogueMutex = Mutex()
	private var cachedCatalogue: Catalogue? = null
	private var cachedAt = 0L

	/**
	 * Library entries saved from the old mangas-origines.fr site keep its cover urls
	 * (`https://mangas-origines.fr/wp-content/uploads/2026/04/cover-193x278.webp`), which now 404.
	 * The new site still serves those uploads under `/i/w/`, so redirect them there.
	 */
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val path = request.url.encodedPath
		val index = path.indexOf(LEGACY_UPLOADS_PATH)
		if (index == -1) return chain.proceed(request)
		val newUrl = request.url.newBuilder()
			.scheme("https")
			.host(domain)
			.encodedPath(IMAGE_BASE_PATH + path.substring(index + LEGACY_UPLOADS_PATH.length))
			.build()
		return chain.proceed(request.newBuilder().url(newUrl).build())
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val catalogue = loadCatalogue()
		return MangaListFilterOptions(
			availableTags = catalogue.tags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
			availableContentTypes = EnumSet.of(
				ContentType.MANGA,
				ContentType.MANHWA,
				ContentType.MANHUA,
			),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		if (page < 1) return emptyList()
		var list = loadCatalogue().entries

		val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalize)
		if (!query.isNullOrEmpty()) {
			val words = query.split(' ').filter { it.isNotEmpty() }
			if (words.isNotEmpty()) {
				list = list.filter { entry -> words.all { it in entry.searchKey } }
			}
		}
		filter.author?.takeIf { it.isNotBlank() }?.let { author ->
			val needle = normalize(author)
			if (needle.isNotEmpty()) {
				list = list.filter { needle in normalize(it.author) }
			}
		}
		if (filter.states.isNotEmpty()) {
			list = list.filter { it.manga.state in filter.states }
		}
		if (filter.types.isNotEmpty()) {
			list = list.filter { it.type != null && it.type in filter.types }
		}
		if (filter.tags.isNotEmpty()) {
			list = list.filter { it.manga.tags.containsAll(filter.tags) }
		}
		if (filter.tagsExclude.isNotEmpty()) {
			list = list.filter { entry -> entry.manga.tags.none { filter.tagsExclude.contains(it) } }
		}

		val sorted = if (query.isNullOrEmpty()) {
			sortByOrder(list, order)
		} else {
			// Put an exact title match first: a query made of common words can match many series and
			// the one being searched for must stay on the first page.
			list.sortedWith(
				compareBy<CatalogueEntry> { searchRank(it, query) }.thenByDescending { it.updatedAt },
			)
		}
		val from = (page - 1) * pageSize
		if (from >= sorted.size) return emptyList()
		return sorted.subList(from, minOf(from + pageSize, sorted.size)).map { it.manga }
	}

	private fun sortByOrder(list: List<CatalogueEntry>, order: SortOrder): List<CatalogueEntry> = when (order) {
		SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.ADDED -> list.sortedByDescending { it.updatedAt }
		SortOrder.UPDATED_ASC, SortOrder.NEWEST_ASC, SortOrder.ADDED_ASC -> list.sortedBy { it.updatedAt }
		SortOrder.POPULARITY, SortOrder.POPULARITY_MONTH, SortOrder.POPULARITY_YEAR ->
			list.sortedByDescending { it.views }
		SortOrder.POPULARITY_ASC -> list.sortedBy { it.views }
		SortOrder.POPULARITY_WEEK, SortOrder.POPULARITY_TODAY, SortOrder.POPULARITY_HOUR ->
			list.sortedByDescending { it.weekViews }
		SortOrder.RATING -> list.sortedByDescending { it.manga.rating }
		SortOrder.RATING_ASC -> list.sortedBy { it.manga.rating }
		SortOrder.ALPHABETICAL -> list.sortedBy { it.manga.title.lowercase(sourceLocale) }
		SortOrder.ALPHABETICAL_DESC -> list.sortedByDescending { it.manga.title.lowercase(sourceLocale) }
		else -> list
	}

	private fun searchRank(entry: CatalogueEntry, query: String): Int {
		val title = normalize(entry.manga.title)
		return when {
			title == query -> 0
			title.startsWith(query) -> 1
			query in title -> 2
			else -> 3
		}
	}

	private suspend fun loadCatalogue(): Catalogue = catalogueMutex.withLock {
		val now = System.currentTimeMillis()
		cachedCatalogue?.takeIf { now - cachedAt < CATALOGUE_TTL_MS }?.let { return@withLock it }
		val catalogUrl = urlBuilder().addPathSegment("wp").addPathSegment("oeuvres").build()
		val catalogue = parseCatalogue(webClient.httpGet(catalogUrl).parseJson())
		cachedCatalogue = catalogue
		cachedAt = now
		catalogue
	}

	private fun parseCatalogue(json: JSONObject): Catalogue {
		val imageBase = json.getStringOrNull("base")?.takeIf { it.isNotEmpty() }
			?: ("https://$domain$IMAGE_BASE_PATH")
		val types = json.optJSONArray("types") ?: JSONArray()
		val genres = parseCatalogueTags(json.optJSONArray("genres"))
		val series = json.optJSONArray("s") ?: JSONArray()
		val entries = ArrayList<CatalogueEntry>(series.length())

		for (i in 0 until series.length()) {
			val row = series.optJSONArray(i) ?: continue
			val slug = row.optString(F_SLUG).trim().takeIf { it.isNotEmpty() } ?: continue
			val rawType = row.optInt(F_TYPE, -1)
			val typeName = if (rawType in 0 until types.length()) types.optString(rawType) else ""
			// Web novels are served as text, not pages: they cannot be read here.
			if (typeName == "webnovel") continue
			// A few entries have no chapter at all; they cannot be opened usefully.
			if (row.optInt(F_CHAPTER_COUNT, 0) <= 0 || row.optJSONArray(F_LATEST_CHAPTER) == null) continue
			val title = row.optString(F_TITLE).trim().ifEmpty { slug }
			val author = row.optStringOrNull(F_AUTHOR)?.trim().orEmpty()
			val tags = LinkedHashSet<MangaTag>()
			row.optJSONArray(F_GENRES)?.let { genreIndices ->
				for (j in 0 until genreIndices.length()) {
					genres.getOrNull(genreIndices.optInt(j, -1))?.let(tags::add)
				}
			}
			val rating = row.optDouble(F_RATING, 0.0)
			val url = "/manga/$slug/"
			val cover = resolveImageUrl(row.optStringOrNull(F_COVER), imageBase)
			val largeCover = resolveImageUrl(row.optStringOrNull(F_LARGE_COVER), imageBase)
			val manga = Manga(
				id = legacyMangaId(slug),
				title = title,
				altTitles = emptySet(),
				url = url,
				publicUrl = url.toAbsoluteUrl(domain),
				rating = if (rating > 0.0) (rating / 5.0).toFloat().coerceIn(0f, 1f) else RATING_UNKNOWN,
				contentRating = null,
				coverUrl = cover,
				tags = tags,
				state = if (row.optInt(F_FINISHED) == 1) MangaState.FINISHED else MangaState.ONGOING,
				authors = if (author.isEmpty()) emptySet() else setOf(author),
				largeCoverUrl = largeCover?.takeIf { it != cover },
				source = source,
			)
			entries.add(
				CatalogueEntry(
					manga = manga,
					type = parseContentType(typeName),
					author = author,
					views = row.optLong(F_VIEWS),
					weekViews = row.optLong(F_WEEK_VIEWS),
					updatedAt = row.optLong(F_UPDATED),
					searchKey = normalize("$title $author $slug"),
				),
			)
		}
		// Offer only the genres some listed series actually has; the catalogue also carries unused
		// ones such as "Novel" that the filters cannot use.
		val usedTagKeys = HashSet<String>()
		for (entry in entries) {
			entry.manga.tags.mapTo(usedTagKeys) { it.key }
		}
		val usedTags = genres.filterNotNull().filterTo(LinkedHashSet()) { it.key in usedTagKeys }
		return Catalogue(entries, usedTags)
	}

	private fun parseCatalogueTags(genresJson: JSONArray?): List<MangaTag?> {
		if (genresJson == null) return emptyList()
		val genres = ArrayList<MangaTag?>(genresJson.length())
		for (i in 0 until genresJson.length()) {
			val genre = genresJson.optJSONArray(i)
			val name = genre?.optString(0)?.trim().orEmpty()
			val slug = genre?.optString(1)?.trim().orEmpty()
			genres.add(
				if (name.isEmpty() || slug.isEmpty()) {
					null
				} else {
					MangaTag(key = slug, title = name.toTagTitle(), source = source)
				},
			)
		}
		return genres
	}

	override suspend fun getDetails(manga: Manga): Manga {
		// Also accepts the "/oeuvre/{slug}/" urls saved from the old mangas-origines.fr site.
		val slug = extractSlug(manga.url)
			?: throw ParseException("Cannot extract the manga slug", manga.url)
		val ficheUrl = urlBuilder().addPathSegment("wp").addPathSegment("fiche").addPathSegment(slug).build()
		val s = webClient.httpGet(ficheUrl).parseJson().optJSONObject("s")
			?: throw ParseException("Missing manga details", ficheUrl.toString())
		val canonicalSlug = s.getStringOrNull("slug")?.trim()?.takeIf { it.isNotEmpty() } ?: slug
		val ficheTitle = s.getStringOrNull("t")?.trim()?.takeIf { it.isNotEmpty() }
		val tags = parseFicheTags(s.optJSONArray("genres"))
		val authors = buildSet {
			addAll(parseNames(s.optJSONArray("auteurs")))
			addAll(parseNames(s.optJSONArray("artistes")))
		}
		val rating = s.optDouble("note", 0.0)
		val cover = resolveImageUrl(s.getStringOrNull("couv"))

		return manga.copy(
			title = ficheTitle ?: manga.title,
			altTitles = parseAltTitles(s.getStringOrNull("autres"), authors).ifEmpty { manga.altTitles },
			// The canonical url stays unchanged; only the absolute browser link is updated.
			publicUrl = "/manga/$canonicalSlug/".toAbsoluteUrl(domain),
			rating = if (rating > 0.0) (rating / 5.0).toFloat().coerceIn(0f, 1f) else manga.rating,
			coverUrl = cover?.let(::thumbnailUrl) ?: manga.coverUrl,
			largeCoverUrl = cover ?: manga.largeCoverUrl,
			tags = tags.ifEmpty { manga.tags },
			state = parseStatus(s.getStringOrNull("statut")) ?: manga.state,
			authors = authors.ifEmpty { manga.authors },
			description = s.getStringOrNull("synopsis")?.trim()?.takeIf { it.isNotEmpty() } ?: manga.description,
			chapters = parseChapters(s.optJSONArray("chapitres"), canonicalSlug),
		)
	}

	/**
	 * Resolves both the new "/manga/{slug}/" links and the old "/oeuvre/{slug}/" ones. Going through
	 * here rather than through the default seed keeps the legacy id, so a link found in the wild
	 * matches the entry in the library.
	 */
	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val host = link.host.removePrefix("www.")
		if (host != domain.removePrefix("www.")) return null
		val segments = link.pathSegments.filter { it.isNotEmpty() }
		val slug = when (segments.firstOrNull()?.lowercase(sourceLocale)) {
			"manga", "oeuvre" -> segments.getOrNull(1)
			else -> null
		}?.takeIf { it.isNotEmpty() } ?: return null
		val url = "/manga/$slug/"
		val seed = Manga(
			id = legacyMangaId(slug),
			title = slug,
			altTitles = emptySet(),
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
		return getDetails(seed)
	}

	private fun parseFicheTags(genres: JSONArray?): Set<MangaTag> {
		if (genres == null) return emptySet()
		val result = LinkedHashSet<MangaTag>(genres.length())
		for (i in 0 until genres.length()) {
			val genre = genres.optJSONObject(i) ?: continue
			val name = genre.getStringOrNull("nom")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
			val slug = genre.getStringOrNull("slug")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
			result.add(MangaTag(key = slug, title = name.toTagTitle(), source = source))
		}
		return result
	}

	private fun parseChapters(chapters: JSONArray?, slug: String): List<MangaChapter> {
		if (chapters == null) return emptyList()
		val count = chapters.length()
		val result = ArrayList<MangaChapter>(count)
		val seenSlugs = HashSet<String>(count)
		val usedNumbers = HashSet<Float>(count)
		// The API lists chapters newest first. Slugs are not always "chapitre-N" ("chapitre-80-1",
		// "chapitre-72-fin", "chapter-12", "volume-8", ..), so keep the site's order rather than
		// sorting by number.
		for (i in count - 1 downTo 0) {
			val chapter = chapters.optJSONObject(i) ?: continue
			val chapterSlug = chapter.getStringOrNull("slug")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
			if (!seenSlugs.add(chapterSlug)) continue
			var number = parseChapterNumber(chapterSlug) ?: 0f
			if (number > 0f && !usedNumbers.add(number)) {
				// Two chapters share the same parsed number (e.g. "chapitre-72" and
				// "chapitre-72-fin"): keep the order but leave the duplicate unnumbered.
				number = 0f
			}
			val name = chapter.getStringOrNull("nom")?.trim()?.takeIf { it.isNotEmpty() }
			val subtitle = chapter.getStringOrNull("ext")?.trim()?.takeIf { it.isNotEmpty() }
			val date = chapter.optLong("date", 0L)
			val legacyUrl = "/oeuvre/$slug/$chapterSlug/"
			result.add(
				MangaChapter(
					id = generateUid(legacyUrl),
					title = when {
						name != null && subtitle != null -> "$name - $subtitle"
						name != null -> name
						else -> subtitle
					},
					number = number,
					volume = 0,
					url = "/manga/$slug/$chapterSlug/",
					scanlator = null,
					uploadDate = if (date > 0L) date * 1000L else 0L,
					branch = null,
					source = source,
				),
			)
		}
		return result
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		// Accept both the new "/manga/{slug}/{chapter}/" urls and legacy chapter urls, possibly
		// saved with the old "?style=list" query suffix.
		val path = chapter.url.substringBefore('?').substringBefore('#').trim('/')
			.split('/').filter { it.isNotEmpty() }
		val chapterSlug = path.lastOrNull()?.takeIf { it.isNotEmpty() }
		val slug = path.getOrNull(path.size - 2)?.takeIf { it.isNotEmpty() }
		if (chapterSlug == null || slug == null) {
			throw ParseException("Cannot parse the chapter url", chapter.url)
		}
		val apiUrl = urlBuilder()
			.addPathSegment("wp")
			.addPathSegment("chapitre")
			.addPathSegment(slug)
			.addPathSegment(chapterSlug)
			.build()
		val json = webClient.httpGet(apiUrl).parseJson()
		val pages = json.optJSONArray("pages") ?: JSONArray()
		val result = ArrayList<MangaPage>(pages.length())
		val seenUrls = HashSet<String>(pages.length())
		for (i in 0 until pages.length()) {
			val image = pages.optJSONObject(i)?.getStringOrNull("u") ?: continue
			val url = resolveImageUrl(image)?.toRelativeUrl(domain) ?: continue
			if (!seenUrls.add(url)) continue
			result.add(
				MangaPage(
					id = generateUid(url),
					url = url,
					preview = null,
					source = source,
				),
			)
		}
		if (result.isEmpty()) {
			if (!json.getStringOrNull("texte").isNullOrBlank()) {
				throw ParseException("This chapter is text (webnovel), it has no images", apiUrl.toString())
			}
			throw ParseException("No chapter images found", apiUrl.toString())
		}
		return result
	}

	// --- helpers ---

	/** Absolute urls and site-relative paths are used as is; bare paths hang off the image base. */
	private fun resolveImageUrl(path: String?, imageBase: String = "https://$domain$IMAGE_BASE_PATH"): String? {
		val trimmed = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
		return when {
			trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
			trimmed.startsWith("//") -> "https:$trimmed"
			trimmed.startsWith("/") -> trimmed.toAbsoluteUrl(domain)
			else -> imageBase.trimEnd('/') + "/" + trimmed.trimStart('/')
		}
	}

	/** "chapitre-198" -> 198, "chapitre-80-1" -> 80.1, "chapitre-72-fin" -> 72, "volume-8" -> 8. */
	private fun parseChapterNumber(chapterSlug: String): Float? {
		val match = CHAPTER_NUMBER_REGEX.find(chapterSlug) ?: return null
		val decimals = match.groupValues[2]
		val number = if (decimals.isEmpty()) match.groupValues[1] else match.groupValues[1] + "." + decimals
		return number.toFloatOrNull()
	}

	private fun parseNames(names: JSONArray?): Set<String> {
		if (names == null) return emptySet()
		val out = LinkedHashSet<String>(names.length())
		for (i in 0 until names.length()) {
			val raw = names.opt(i)
			if (raw == null || raw == JSONObject.NULL) continue
			val name = raw.toString().trim()
			if (name.isNotEmpty() && !name.equals("null", ignoreCase = true) &&
				!name.equals("Cherche un artiste", ignoreCase = true)
			) {
				out.add(name)
			}
		}
		return out
	}

	private fun parseAltTitles(raw: String?, authors: Set<String>): Set<String> {
		if (raw.isNullOrBlank()) return emptySet()
		return raw.split(ALT_TITLES_SEPARATOR)
			.mapNotNullTo(LinkedHashSet()) { part ->
				part.trim().takeIf { title ->
					title.length > 1 &&
						title !in authors &&
						!title.equals("Auteur indépendant", ignoreCase = true)
				}
			}
	}

	private fun parseStatus(status: String?): MangaState? = when (status?.trim()?.lowercase(sourceLocale)) {
		"on-going", "ongoing", "en cours" -> MangaState.ONGOING
		"end", "ended", "completed", "complete", "terminé", "termine" -> MangaState.FINISHED
		"on-hold", "on hold", "hiatus", "pause", "paused" -> MangaState.PAUSED
		"canceled", "cancelled", "abandoned", "abandonné" -> MangaState.ABANDONED
		"upcoming", "à venir" -> MangaState.UPCOMING
		else -> null
	}

	private fun parseContentType(typeName: String): ContentType? = when (typeName) {
		"manga" -> ContentType.MANGA
		"manhwa" -> ContentType.MANHWA
		"manhua" -> ContentType.MANHUA
		else -> null
	}

	private fun extractSlug(url: String): String? {
		val clean = url.substringBefore('?').substringBefore('#').trim('/')
		return clean.substringAfterLast('/').takeIf { it.isNotEmpty() }
	}

	private fun JSONArray.optStringOrNull(index: Int): String? = opt(index)?.takeUnless {
		it === JSONObject.NULL
	}?.toString()?.takeIf { it.isNotEmpty() }

	private fun legacyMangaId(slug: String): Long = generateUid("/oeuvre/$slug/")

	/** The fiche cover is the large one (`w960` or the raw upload); derive the list thumbnail from it. */
	private fun thumbnailUrl(url: String): String = when {
		"/w960." in url -> url.replace("/w960.", "/w360.")
		url.contains("/api/medias/mangas/couvertures/") && !url.contains("-w360.") -> {
			val dot = url.lastIndexOf('.')
			if (dot > 0) url.substring(0, dot) + "-w360" + url.substring(dot) else url
		}
		else -> url
	}

	private fun String.toTagTitle(): String = trim().replaceFirstChar { char ->
		if (char.isLowerCase()) char.titlecase(sourceLocale) else char.toString()
	}

	/** Lower-cased, accent-free text so that "maitres" matches "Maîtres". */
	private fun normalize(text: String): String {
		return Normalizer.normalize(text.lowercase(sourceLocale), Normalizer.Form.NFD)
			.replace(DIACRITICS_REGEX, "")
			.replace(NON_WORD_REGEX, " ")
			.replace(WHITESPACE_REGEX, " ")
			.trim()
	}
}
