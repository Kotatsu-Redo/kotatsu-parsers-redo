package org.koitharu.kotatsu.parsers.site.fr

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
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
 * The enum id is kept as MANGASORIGINES so existing users keep their saved source and library.
 * For the same reason manga and chapter urls keep the `/oeuvre/{slug}/` form of the old site:
 * ids are derived from them, so favourites and reading history saved before the move still match.
 * Only [Manga.publicUrl] points at the new `/manga/{slug}/` pages.
 */
@MangaSourceParser("MANGASORIGINES", "MangasOrigines (Mangas Kaï)", "fr")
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
	)

	private companion object {
		// The catalogue is a single ~500 kB document; keep it briefly so that typing a search
		// or opening the filter sheet does not download it again each time.
		private const val CATALOGUE_TTL_MS = 2 * 60 * 1000L

		private const val LEGACY_UPLOADS_PATH = "/wp-content/uploads/"

		// Indices of the positional arrays in the "s" list of /wp/oeuvres.
		private const val F_TITLE = 1
		private const val F_SLUG = 2
		private const val F_COVER = 3
		private const val F_TYPE = 5
		private const val F_GENRES = 6
		private const val F_WEEK_VIEWS = 7
		private const val F_VIEWS = 8
		private const val F_RATING = 9
		private const val F_FINISHED = 10
		private const val F_UPDATED = 12
		private const val F_ALT_TITLES = 13
	}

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
			.encodedPath("/i/w/" + path.substring(index + LEGACY_UPLOADS_PATH.length))
			.build()
		return chain.proceed(request.newBuilder().url(newUrl).build())
	}

	private class CatalogueEntry(
		val manga: Manga,
		val type: ContentType,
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

	private val chapterNumberRegex = Regex("""(\d+)(?:[-_.](\d+))?""")
	private val altTitlesSeparator = Regex("""\s*(?:[,;|/\n]| - )\s*""")
	private val diacriticsRegex = Regex("""\p{Mn}+""")

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = loadCatalogue().tags,
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		if (page < 1) return emptyList()
		var list = loadCatalogue().entries

		if (!filter.query.isNullOrEmpty()) {
			val words = normalize(filter.query).split(' ').filter { it.isNotEmpty() }
			list = list.filter { entry -> words.all { entry.searchKey.contains(it) } }
		}
		if (filter.states.isNotEmpty()) {
			list = list.filter { filter.states.contains(it.manga.state) }
		}
		if (filter.types.isNotEmpty()) {
			list = list.filter { filter.types.contains(it.type) }
		}
		if (filter.tags.isNotEmpty()) {
			list = list.filter { it.manga.tags.containsAll(filter.tags) }
		}
		if (filter.tagsExclude.isNotEmpty()) {
			list = list.filter { entry -> entry.manga.tags.none { filter.tagsExclude.contains(it) } }
		}

		val sorted = when (order) {
			SortOrder.UPDATED -> list.sortedByDescending { it.updatedAt }
			SortOrder.POPULARITY -> list.sortedByDescending { it.views }
			SortOrder.POPULARITY_WEEK -> list.sortedByDescending { it.weekViews }
			SortOrder.RATING -> list.sortedByDescending { it.manga.rating }
			SortOrder.ALPHABETICAL -> list.sortedBy { it.manga.title.lowercase(sourceLocale) }
			SortOrder.ALPHABETICAL_DESC -> list.sortedByDescending { it.manga.title.lowercase(sourceLocale) }
			else -> list
		}
		val from = (page - 1) * pageSize
		if (from >= sorted.size) return emptyList()
		return sorted.subList(from, minOf(from + pageSize, sorted.size)).map { it.manga }
	}

	private suspend fun loadCatalogue(): Catalogue = catalogueMutex.withLock {
		val now = System.currentTimeMillis()
		cachedCatalogue?.takeIf { now - cachedAt < CATALOGUE_TTL_MS }?.let { return@withLock it }
		val catalogue = parseCatalogue(webClient.httpGet("https://$domain/wp/oeuvres").parseJson())
		cachedCatalogue = catalogue
		cachedAt = now
		catalogue
	}

	private fun parseCatalogue(json: JSONObject): Catalogue {
		val imageBase = json.getStringOrNull("base") ?: "https://$domain/i/w/"
		val types = json.optJSONArray("types") ?: JSONArray()

		// "genres" is [[name, slug, count], ..]; series reference them by position.
		val genresJson = json.optJSONArray("genres") ?: JSONArray()
		val genres = ArrayList<MangaTag?>(genresJson.length())
		for (i in 0 until genresJson.length()) {
			val genre = genresJson.optJSONArray(i)
			val name = genre?.optString(0).orEmpty()
			val slug = genre?.optString(1).orEmpty()
			genres.add(
				if (name.isEmpty() || slug.isEmpty()) null else MangaTag(key = slug, title = name, source = source),
			)
		}

		val series = json.optJSONArray("s") ?: JSONArray()
		val entries = ArrayList<CatalogueEntry>(series.length())
		for (i in 0 until series.length()) {
			val row = series.optJSONArray(i) ?: continue
			val slug = row.optString(F_SLUG).takeIf { it.isNotEmpty() } ?: continue
			// Web novels are served as text, not pages: they cannot be read here.
			val type = when (types.optString(row.optInt(F_TYPE, -1))) {
				"manga" -> ContentType.MANGA
				"manhwa" -> ContentType.MANHWA
				"manhua" -> ContentType.MANHUA
				else -> continue
			}
			val title = row.optString(F_TITLE).ifEmpty { slug }
			val tags = LinkedHashSet<MangaTag>()
			val genreIndices = row.optJSONArray(F_GENRES)
			if (genreIndices != null) {
				for (j in 0 until genreIndices.length()) {
					genres.getOrNull(genreIndices.optInt(j, -1))?.let(tags::add)
				}
			}
			val rating = row.optDouble(F_RATING, 0.0)
			val url = "/oeuvre/$slug/"
			val manga = Manga(
				id = generateUid(url),
				title = title,
				altTitles = emptySet(),
				url = url,
				publicUrl = "/manga/$slug/".toAbsoluteUrl(domain),
				rating = if (rating > 0) (rating / 5.0).toFloat().coerceIn(0f, 1f) else RATING_UNKNOWN,
				contentRating = null,
				coverUrl = resolveImageUrl(row.optString(F_COVER), imageBase),
				tags = tags,
				state = if (row.optInt(F_FINISHED) == 1) MangaState.FINISHED else MangaState.ONGOING,
				authors = emptySet(),
				source = source,
			)
			entries.add(
				CatalogueEntry(
					manga = manga,
					type = type,
					views = row.optLong(F_VIEWS),
					weekViews = row.optLong(F_WEEK_VIEWS),
					updatedAt = row.optLong(F_UPDATED),
					searchKey = normalize(title + " " + row.optString(F_ALT_TITLES)),
				),
			)
		}
		return Catalogue(entries, genres.filterNotNullTo(LinkedHashSet()))
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = pathSegments(manga.url).lastOrNull().orEmpty()
		val json = webClient.httpGet("https://$domain/wp/fiche/$slug").parseJson().getJSONObject("s")

		val genres = json.optJSONArray("genres")
		val tags = LinkedHashSet<MangaTag>()
		if (genres != null) {
			for (i in 0 until genres.length()) {
				val genre = genres.optJSONObject(i) ?: continue
				val name = genre.getStringOrNull("nom") ?: continue
				val key = genre.getStringOrNull("slug") ?: continue
				tags.add(MangaTag(key = key, title = name, source = source))
			}
		}
		val rating = json.optDouble("note", 0.0)
		val cover = json.getStringOrNull("couv")?.takeIf { it.isNotEmpty() }
			?.let { resolveImageUrl(it, "https://$domain/i/w/") }

		return manga.copy(
			title = json.getStringOrNull("t")?.takeIf { it.isNotEmpty() } ?: manga.title,
			altTitles = json.getStringOrNull("autres").orEmpty()
				.split(altTitlesSeparator)
				.mapNotNullTo(LinkedHashSet()) { name -> name.trim().takeIf { it.length > 1 } },
			publicUrl = "/manga/$slug/".toAbsoluteUrl(domain),
			rating = if (rating > 0) (rating / 5.0).toFloat().coerceIn(0f, 1f) else manga.rating,
			// Always take the fresh cover: entries saved from the old mangas-origines.fr site still
			// point at its dead image urls (404). The fiche gives w960; lists use the w360 size.
			coverUrl = cover?.replace("/w960.", "/w360.") ?: manga.coverUrl,
			largeCoverUrl = cover ?: manga.largeCoverUrl,
			tags = tags.ifEmpty { manga.tags },
			state = parseStatus(json.getStringOrNull("statut")) ?: manga.state,
			authors = buildSet {
				addAll(parseNames(json.optJSONArray("auteurs")))
				addAll(parseNames(json.optJSONArray("artistes")))
			}.ifEmpty { manga.authors },
			description = json.getStringOrNull("synopsis")?.takeIf { it.isNotBlank() } ?: manga.description,
			chapters = parseChapters(json.optJSONArray("chapitres"), slug),
		)
	}

	private fun parseChapters(chapters: JSONArray?, slug: String): List<MangaChapter> {
		if (chapters == null) return emptyList()
		val count = chapters.length()
		val result = ArrayList<MangaChapter>(count)
		val seen = HashSet<String>()
		// The API lists chapters newest first. Slugs are not always "chapitre-N" ("chapitre-80-1",
		// "chapitre-72-fin", "volume-8", ..), so keep the site's order rather than sorting by number.
		for (i in count - 1 downTo 0) {
			val chapter = chapters.optJSONObject(i) ?: continue
			val chapterSlug = chapter.getStringOrNull("slug")?.takeIf { it.isNotEmpty() } ?: continue
			if (!seen.add(chapterSlug)) continue
			// Same path as on the old site, whose chapter ids were built from it.
			val url = "/oeuvre/$slug/$chapterSlug/"
			val name = chapter.getStringOrNull("nom")?.takeIf { it.isNotBlank() }
			val subtitle = chapter.getStringOrNull("ext")?.takeIf { it.isNotBlank() }
			result.add(
				MangaChapter(
					id = generateUid(url),
					title = when {
						name != null && subtitle != null -> "$name - $subtitle"
						else -> name ?: subtitle
					},
					number = parseChapterNumber(chapterSlug) ?: (result.size + 1).toFloat(),
					volume = 0,
					url = url,
					scanlator = null,
					uploadDate = chapter.optLong("date") * 1000L,
					branch = null,
					source = source,
				),
			)
		}
		return result
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val path = pathSegments(chapter.url)
		val chapterSlug = path.lastOrNull().orEmpty()
		val slug = path.getOrNull(path.size - 2).orEmpty()
		val apiUrl = "https://$domain/wp/chapitre/$slug/$chapterSlug"
		val json = webClient.httpGet(apiUrl).parseJson()
		val pages = json.optJSONArray("pages") ?: JSONArray()
		val result = ArrayList<MangaPage>(pages.length())
		for (i in 0 until pages.length()) {
			val image = pages.optJSONObject(i)?.getStringOrNull("u")?.takeIf { it.isNotEmpty() } ?: continue
			val url = resolveImageUrl(image, "https://$domain/i/w/") ?: continue
			result.add(
				MangaPage(
					id = generateUid(url),
					url = url,
					preview = null,
					source = source,
				),
			)
		}
		if (result.isEmpty() && !json.getStringOrNull("texte").isNullOrBlank()) {
			throw ParseException("Ce chapitre est un texte (webnovel), il ne contient pas d'images", apiUrl)
		}
		return result
	}

	// --- helpers ---

	/**
	 * Path segments of a manga or chapter url, without query or fragment: chapter urls saved by
	 * the old Madara parser end with `?style=list`.
	 */
	private fun pathSegments(url: String): List<String> = url.substringBefore('#').substringBefore('?')
		.split('/').filter { it.isNotEmpty() }

	/** Absolute urls and site-relative paths are used as is; bare paths hang off the image base. */
	private fun resolveImageUrl(path: String?, imageBase: String): String? = when {
		path.isNullOrEmpty() -> null
		path.startsWith("http://") || path.startsWith("https://") -> path
		path.startsWith("/") -> path.toAbsoluteUrl(domain)
		else -> imageBase + path
	}

	/** "chapitre-198" -> 198, "chapitre-80-1" -> 80.1, "chapitre-72-fin" -> 72, "volume-8" -> 8. */
	private fun parseChapterNumber(chapterSlug: String): Float? {
		val match = chapterNumberRegex.find(chapterSlug) ?: return null
		val decimals = match.groupValues[2]
		val number = if (decimals.isEmpty()) match.groupValues[1] else match.groupValues[1] + "." + decimals
		return number.toFloatOrNull()
	}

	private fun parseNames(names: JSONArray?): Set<String> {
		if (names == null) return emptySet()
		val out = LinkedHashSet<String>()
		for (i in 0 until names.length()) {
			val name = names.optString(i).trim()
			if (name.isNotEmpty() && name != "null") out.add(name)
		}
		return out
	}

	private fun parseStatus(status: String?): MangaState? = when (status?.trim()?.lowercase(sourceLocale)) {
		"on-going", "ongoing" -> MangaState.ONGOING
		"end", "completed" -> MangaState.FINISHED
		"on-hold" -> MangaState.PAUSED
		"canceled", "cancelled" -> MangaState.ABANDONED
		"upcoming" -> MangaState.UPCOMING
		else -> null
	}

	/** Lower-cased, accent-free text so that "maitres" matches "Maîtres". */
	private fun normalize(text: String): String {
		return Normalizer.normalize(text.lowercase(sourceLocale), Normalizer.Form.NFD)
			.replace(diacriticsRegex, "")
			.replace('’', ' ')
			.replace('\'', ' ')
	}
}
