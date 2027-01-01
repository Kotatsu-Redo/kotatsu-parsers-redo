package org.koitharu.kotatsu.parsers.site.fr

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.Broken
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import java.text.Normalizer
import java.util.EnumSet

/**
 * Mangas Kaï (successeur de Mangas Origines). Site Nuxt avec une API JSON publique :
 * - /wp/oeuvres : catalogue complet (tableaux positionnels), filtré/trié/paginé côté client
 * - /wp/serie/{slug} : fiche + liste complète des chapitres
 * Les pages d'un chapitre sont lues dans le HTML (div.planches img).
 */
@Broken("Duplicate of MANGASORIGINES")
@MangaSourceParser("MANGASKAI", "MangasKai", "fr")
internal class MangasKai(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MANGASKAI, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("mangaskai.com")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val catalogue = loadCatalogue()
		return MangaListFilterOptions(
			availableTags = catalogue.genres.values.toSet(),
			availableContentTypes = EnumSet.of(ContentType.MANHWA, ContentType.MANHUA, ContentType.MANGA),
		)
	}

	// region Liste

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val catalogue = loadCatalogue()
		val query = filter.query?.normalizeForSearch()?.takeUnless { it.isEmpty() }
		val tagIndexes = filter.tags.mapNotNullTo(HashSet()) { tag ->
			catalogue.genres.entries.firstOrNull { it.value.key == tag.key }?.key
		}
		val typeNames = filter.types.mapNotNullTo(HashSet()) {
			when (it) {
				ContentType.MANHWA -> "manhwa"
				ContentType.MANHUA -> "manhua"
				ContentType.MANGA -> "manga"
				else -> null
			}
		}
		var entries: List<Entry> = catalogue.entries
		if (query != null) {
			entries = entries.filter { it.searchTitle.contains(query) }
		}
		if (tagIndexes.isNotEmpty()) {
			entries = entries.filter { it.genreIndexes.containsAll(tagIndexes) }
		}
		if (typeNames.isNotEmpty()) {
			entries = entries.filter { it.type in typeNames }
		}
		entries = when (order) {
			SortOrder.POPULARITY -> entries.sortedByDescending { it.views }
			SortOrder.RATING -> entries.sortedByDescending { it.rating }
			SortOrder.ALPHABETICAL -> entries.sortedBy { it.searchTitle }
			else -> entries.sortedByDescending { it.updated }
		}
		val firstPage = if (query != null) searchPaginator.firstPage else paginator.firstPage
		val from = (page - firstPage) * pageSize
		if (from >= entries.size) {
			return emptyList()
		}
		return entries.subList(from, minOf(from + pageSize, entries.size)).map { it.toManga() }
	}

	private fun Entry.toManga(): Manga {
		val relUrl = "/manga/$slug/"
		return Manga(
			id = generateUid(relUrl),
			title = title,
			altTitles = emptySet(),
			url = relUrl,
			publicUrl = relUrl.toAbsoluteUrl(domain),
			rating = if (rating > 0f) rating / 5f else RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover.toAbsoluteUrl(domain),
			tags = emptySet(),
			state = null,
			authors = setOfNotNull(author),
			source = source,
		)
	}

	// endregion

	// region Détails

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.trim('/').substringAfterLast('/')
		val json = webClient.httpGet("https://$domain/wp/serie/$slug", apiHeaders()).parseJson()
		val title = json.getStringOrNull("t") ?: manga.title
		val chapters = json.optJSONArray("chapitres") ?: JSONArray()
		return manga.copy(
			title = title,
			coverUrl = json.getStringOrNull("couv")?.toAbsoluteUrl(domain) ?: manga.coverUrl,
			description = json.getStringOrNull("synopsis")?.replace("\r\n", "\n")?.trim(),
			tags = json.optJSONArray("genres").toTags(),
			authors = buildSet {
				json.optJSONArray("auteurs")?.forEachString { add(it) }
				json.optJSONArray("artistes")?.forEachString { add(it) }
			},
			rating = json.optDouble("note", 0.0).toFloat().takeIf { it > 0f }?.div(5f) ?: manga.rating,
			state = parseState(json.getStringOrNull("statut")),
			chapters = chapters.mapChapters(reversed = true) { i, ch ->
				val chapSlug = ch.getStringOrNull("slug") ?: return@mapChapters null
				val url = "/manga/$slug/$chapSlug/"
				val name = ch.getStringOrNull("nom") ?: chapSlug
				val extra = ch.getStringOrNull("ext")?.takeUnless { it.isBlank() }
				MangaChapter(
					id = generateUid(url),
					title = if (extra != null) "$name - $extra" else name,
					number = chapterNumber(chapSlug) ?: (i + 1f),
					volume = 0,
					url = url,
					scanlator = null,
					uploadDate = ch.optLong("date", 0L) * 1000L,
					branch = null,
					source = source,
				)
			},
		)
	}

	private fun JSONArray?.toTags(): Set<MangaTag> {
		if (this == null) return emptySet()
		val result = LinkedHashSet<MangaTag>(length())
		for (i in 0 until length()) {
			val g = optJSONObject(i) ?: continue
			val key = g.getStringOrNull("slug") ?: continue
			val title = g.getStringOrNull("nom") ?: continue
			result.add(MangaTag(title = title.toTitleCase(), key = key, source = source))
		}
		return result
	}

	private inline fun JSONArray.forEachString(action: (String) -> Unit) {
		for (i in 0 until length()) {
			optString(i).takeUnless { it.isNullOrBlank() }?.let(action)
		}
	}

	private fun parseState(raw: String?): MangaState? {
		val s = raw?.lowercase() ?: return null
		return when {
			"going" in s || "cours" in s -> MangaState.ONGOING
			"complet" in s || "finish" in s || "termin" in s || s == "end" || s == "ended" -> MangaState.FINISHED
			"cancel" in s || "abandon" in s || "drop" in s -> MangaState.ABANDONED
			"hiatus" in s || "pause" in s || "hold" in s -> MangaState.PAUSED
			else -> null
		}
	}

	private fun chapterNumber(slug: String): Float? =
		Regex("(\\d+(?:[.-]\\d+)?)").find(slug)?.value?.replace('-', '.')?.toFloatOrNull()

	// endregion

	// region Pages

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val fullUrl = chapter.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(fullUrl).parseHtml()
		val urls = doc.select("div.planches img").mapNotNull { img ->
			val src = img.attr("data-u").ifEmpty { img.attr("src") }.trim()
			src.takeIf { it.isNotEmpty() && !it.startsWith("data:") }
		}.distinct()
		if (urls.isEmpty()) {
			throw ParseException("No chapter images found", fullUrl)
		}
		return urls.map { url ->
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	// endregion

	// region Catalogue (cache)

	private class Entry(
		val id: Long,
		val title: String,
		val slug: String,
		val cover: String,
		val type: String?,
		val genreIndexes: Set<Int>,
		val views: Long,
		val rating: Float,
		val updated: Long,
		val author: String?,
	) {
		val searchTitle: String = title.normalizeForSearch()
	}

	private class Catalogue(
		val genres: Map<Int, MangaTag>,
		val entries: List<Entry>,
	)

	private val catalogueMutex = Mutex()

	@Volatile
	private var catalogueCache: Catalogue? = null

	@Volatile
	private var catalogueTime = 0L

	private suspend fun loadCatalogue(): Catalogue = catalogueMutex.withLock {
		val cached = catalogueCache
		if (cached != null && System.currentTimeMillis() - catalogueTime < CATALOGUE_TTL_MS) {
			return@withLock cached
		}
		val json = webClient.httpGet("https://$domain/wp/oeuvres", apiHeaders()).parseJson()
		val catalogue = parseCatalogue(json)
		catalogueCache = catalogue
		catalogueTime = System.currentTimeMillis()
		catalogue
	}

	private fun parseCatalogue(json: JSONObject): Catalogue {
		val types = json.optJSONArray("types")
		val genreList = json.optJSONArray("genres") ?: JSONArray()
		val genres = HashMap<Int, MangaTag>(genreList.length())
		for (i in 0 until genreList.length()) {
			val g = genreList.optJSONArray(i) ?: continue
			genres[i] = MangaTag(title = g.getString(0).toTitleCase(), key = g.getString(1), source = source)
		}
		val rows = json.getJSONArray("s")
		val entries = ArrayList<Entry>(rows.length())
		for (i in 0 until rows.length()) {
			val row = rows.optJSONArray(i) ?: continue
			// Format positionnel : [id, titre, slug, couverture (petite), couverture (grande), type, [genres], ...]
			val slug = row.optString(2).takeUnless { it.isEmpty() } ?: continue
			val type = types?.optString(row.optInt(5, -1))
			// Webnovels have no pages to read here
			if (type.equals("webnovel", ignoreCase = true)) continue
			val genreIdx = row.optJSONArray(6)
			entries.add(
				Entry(
					id = row.optLong(0),
					title = row.optString(1),
					slug = slug,
					cover = row.optString(3),
					type = type,
					genreIndexes = buildSet {
						if (genreIdx != null) for (k in 0 until genreIdx.length()) add(genreIdx.optInt(k))
					},
					views = row.optLong(8),
					rating = row.optDouble(9, 0.0).toFloat(),
					updated = row.optLong(12),
					// Column 13 holds the alternative titles, not the author
					author = null,
				),
			)
		}
		return Catalogue(genres, entries)
	}

	// endregion

	private fun apiHeaders(): Headers = Headers.Builder()
		.add("Referer", "https://$domain/catalogue/")
		.add("Accept", "application/json, */*")
		.build()

	private companion object {
		const val CATALOGUE_TTL_MS = 10 * 60 * 1000L
	}
}

private val DIACRITICS_REGEX = Regex("\\p{Mn}+")

private fun String.normalizeForSearch(): String =
	Normalizer.normalize(this, Normalizer.Form.NFD)
		.replace(DIACRITICS_REGEX, "")
		.lowercase()
		.trim()
