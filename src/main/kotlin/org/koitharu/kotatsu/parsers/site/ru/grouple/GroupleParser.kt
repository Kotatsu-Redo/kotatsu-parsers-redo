package org.koitharu.kotatsu.parsers.site.ru.grouple

import androidx.collection.MutableScatterMap
import androidx.collection.ScatterMap
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.internal.closeQuietly
import okio.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.AbstractMangaParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getFloatOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNullToSet
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.net.HttpURLConnection
import java.text.SimpleDateFormat
import java.util.*

private const val NSFW_ALERT = "сексуальные сцены"
private const val NOTHING_FOUND = "Ничего не найдено"
private const val MIN_IMAGE_SIZE = 1024L
private const val HEADER_ACCEPT = "Accept"
private const val RELATED_TITLE = "Связанные произведения"
private const val COPYRIGHT_ALERT = "Запрещена публикация произведения"
private const val NO_CHAPTERS = "В этой манге еще нет ни одной главы"

internal abstract class GroupleParser(
    context: MangaLoaderContext,
    source: MangaParserSource,
    private val siteId: Int,
) : AbstractMangaParser(context, source), MangaParserAuthProvider, Interceptor {

    @Volatile
    private var cachedPagesServer: String? = null

    override val userAgentKey = ConfigKey.UserAgent(
        "Mozilla/5.0 (X11; U; UNICOS lcLinux; en-US) Gecko/20140730 (KHTML, like Gecko, Safari/419.3) Arora/0.8.0",
    )
    private val splitTranslationsKey = ConfigKey.SplitByTranslations(false)
    private val tagsIndex = suspendLazy(initializer = ::fetchTagsMap)

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept-Language", "ru,en-US;q=0.7,en;q=0.3")
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.ALPHABETICAL,
        SortOrder.ADDED,
    )

    override val authUrl: String
        get() {
            val targetUri = "https://${domain}/".urlEncoded()
            return "https://3.grouple.co/internal/auth/sso?siteId=$siteId&=targetUri=$targetUri"
        }

    override suspend fun isAuthorized(): Boolean = hasAuthCookie()

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearRangeSupported = true,
        )

    // Each site has its own categories and age ratings (AllHentai and SelfManga have no age ratings at all), so only
    // what the site's advanced search knows is offered. Ongoing is left out: the search has no working filter for it
    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val filters = runCatchingCancellable { tagsIndex.get() }.getOrNull()
        return MangaListFilterOptions(
            availableTags = fetchAvailableTags(),
            availableStates = EnumSet.of(MangaState.FINISHED, MangaState.ABANDONED, MangaState.UPCOMING),
            availableContentTypes = EnumSet.noneOf(ContentType::class.java).apply {
                if (filters == null) return@apply
                TYPE_CATEGORIES.forEach { (type, category) -> if (category in filters.categories) add(type) }
                if (filters.byTitle.containsKey(SINGLE_FILTER)) add(ContentType.ONE_SHOT)
            },
            availableContentRating = EnumSet.noneOf(ContentRating::class.java).apply {
                if (filters == null) return@apply
                RATING_LIMITATIONS.forEach { (rating, names) ->
                    if (names.any { it in filters.limitations }) add(rating)
                }
            },
        )
    }

    override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val userTag = filter.tags.singleOrNull()?.takeIf { it.isUserTag() }
        return when {
            filter.isEmpty() -> getCatalog(offset, order)
            userTag != null && filter.copy(tags = emptySet()).isEmpty() -> getByUserTag(offset, order, userTag)
            else -> getByAdvancedSearch(offset, order, filter)
        }
    }

    /**
     * The old engine still renders the catalog on the server. Keep using it where it does, so the order and the
     * titles of the old mirrors stay exactly as they were; the new engine's page is an empty grid, and only then
     * the JSON API is used.
     */
    private suspend fun getCatalog(offset: Int, order: SortOrder): List<Manga> {
        val doc = webClient.httpGet(
            urlBuilder()
                .addPathSegment("list")
                .addQueryParameter("sortType", getLegacySortKey(order))
                .addQueryParameter("offset", offset.toString())
                .build(),
        ).parseHtml()
        val legacy = doc.body().let { body -> body.getElementById("mangaBox") ?: body.getElementById("mangaResults") }
        if (legacy != null) {
            val tiles = legacy.selectFirst("div.tiles.row")
            if (tiles != null) {
                return tiles.select("div.tile").mapNotNull(::parseManga)
            }
            if (legacy.getElementsContainingOwnText(NOTHING_FOUND).isNotEmpty()) {
                return emptyList()
            }
        }
        return getCatalogFromApi(offset, order)
    }

    /**
     * The new engine's catalog: the page is an empty grid the site fills from its own JSON API. Every mirror
     * serves that API, the ones on the new engine and the old ones alike.
     */
    private suspend fun getCatalogFromApi(offset: Int, order: SortOrder): List<Manga> {
        val json = webClient.httpGet(
            urlBuilder()
                .addPathSegment("api")
                .addPathSegment("catalog")
                .addPathSegment("search")
                .addQueryParameter("q", "")
                .addQueryParameter("offset", offset.toString())
                .addQueryParameter("sortType", getApiSortKey(order))
                .addQueryParameter("years", "$YEAR_MIN,$YEAR_MAX")
                .build(),
        ).parseJson()
        return json.optJSONArray("list")?.mapJSONNotNull(::parseCatalogItem).orEmpty()
    }

    /**
     * A tag opened from a title's page. Its listing is still rendered by the server, but in the new card markup
     * rather than the old tiles.
     */
    private suspend fun getByUserTag(offset: Int, order: SortOrder, tag: MangaTag): List<Manga> {
        val doc = webClient.httpGet(
            urlBuilder()
                .addPathSegment("list")
                .addPathSegment("tag")
                .addPathSegment(tag.key)
                .addQueryParameter("sortType", getApiSortKey(order))
                .addQueryParameter("offset", offset.toString())
                .build(),
        ).parseHtml()
        val cards = doc.select("a.entity-card-tile")
        if (cards.isNotEmpty()) {
            return cards.mapNotNull(::parseCard)
        }
        val tiles = doc.selectFirst("div.tiles.row")
        if (tiles == null) {
            if (doc.getElementsContainingOwnText(NOTHING_FOUND).isNotEmpty()) {
                return emptyList()
            }
            doc.parseFailed("No tiles found")
        }
        return tiles.select("div.tile").mapNotNull(::parseManga)
    }

    private suspend fun getByAdvancedSearch(
        offset: Int,
        order: SortOrder,
        filter: MangaListFilter,
    ): List<Manga> {
        val root = advancedSearch(offset, order, filter).parseHtml()
        val tiles = root.selectFirst("div.tiles.row")
        if (tiles == null) {
            if (root.getElementsContainingOwnText(NOTHING_FOUND).isNotEmpty()) {
                return emptyList()
            }
            root.parseFailed("No tiles found")
        }
        return tiles.select("div.tile").mapNotNull(::parseManga)
    }

    private fun parseCatalogItem(jo: JSONObject): Manga? {
        val linkName = jo.optJSONObject("elementId")?.getStringOrNull("linkName") ?: return null
        val title = jo.getStringOrNull("name") ?: return null
        val relUrl = "/$linkName"
        val rate = jo.optJSONObject("rating")?.getFloatOrDefault("rate", 0f) ?: 0f
        return Manga(
            id = generateUid(relUrl),
            title = title,
            altTitles = emptySet(),
            url = relUrl,
            publicUrl = relUrl.toAbsoluteUrl(domain),
            rating = if (rate > 0f) (rate / 10f).coerceAtMost(1f) else RATING_UNKNOWN,
            contentRating = if (isNsfwSource) ContentRating.ADULT else null,
            coverUrl = jo.getStringOrNull("picUrl"),
            tags = jo.optJSONArray("elements")?.mapJSONNotNullToSet(::parseCatalogTag).orEmpty(),
            state = jo.getStringOrNull("productionStatus")?.toMangaState(),
            authors = emptySet(),
            description = jo.getStringOrNull("description"),
            source = source,
        )
    }

    private fun parseCatalogTag(jo: JSONObject): MangaTag? {
        val type = jo.getStringOrNull("typeName") ?: return null
        if (type != "genre" && type != "tag") {
            return null
        }
        val name = jo.getStringOrNull("name")?.toTitleCase() ?: return null
        val id = jo.optLong("id", 0L)
        if (id == 0L) {
            return null
        }
        return MangaTag(
            title = if (type == "tag") "#$name" else name,
            key = id.toString(),
            source = source,
        )
    }

    private fun parseCard(node: Element): Manga? {
        val href = node.attrAsRelativeUrlOrNull("href") ?: return null
        val title = node.selectFirst("div.entity-card-tile__title")?.textOrNull() ?: return null
        val rating = node.selectFirst("app-user-rating-value span")
            ?.textOrNull()?.toFloatOrNull()?.div(10f)?.takeIf { it in 0f..1f } ?: RATING_UNKNOWN
        return Manga(
            id = generateUid(href),
            title = title,
            altTitles = emptySet(),
            url = href,
            publicUrl = href.toAbsoluteUrl(domain),
            rating = rating,
            contentRating = if (isNsfwSource) ContentRating.ADULT else null,
            coverUrl = node.selectFirst("img.ui-cover")?.attrAsAbsoluteUrlOrNull("data-src")
                ?: node.selectFirst("img")?.attrAsAbsoluteUrlOrNull("src"),
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun String.toMangaState(): MangaState? = when (this) {
        "FINISHED" -> MangaState.FINISHED
        "PROGRESS" -> MangaState.ONGOING
        "ABANDONED", "ABANDONED_POPULAR" -> MangaState.ABANDONED
        "UPCOMING", "WAIT_UPLOAD" -> MangaState.UPCOMING
        "PAUSED" -> MangaState.PAUSED
        else -> null
    }

    /**
     * The catalog API carries no description, and a title's page may be without one: the entity API has it,
     * keyed by the same link name as the page. Used only when the page has none.
     */
    private suspend fun fetchDescription(manga: Manga): String? = runCatchingCancellable {
        val linkName = manga.url.substringBefore('?').substringBefore('#').trim('/').substringAfterLast('/')
        if (linkName.isEmpty()) {
            return@runCatchingCancellable null
        }
        webClient.httpGet(
            urlBuilder()
                .addPathSegment("api")
                .addPathSegment("catalog")
                .addPathSegment("creation")
                .addQueryParameter("linkName", linkName)
                .build(),
        ).parseJson().getStringOrNull("description")
    }.getOrNull()

    override suspend fun getDetails(manga: Manga): Manga {
        val response = webClient.httpGet(manga.url.toAbsoluteUrl(domain))
        val doc = response.parseHtml()
        val detailsRoot = doc.body().selectFirst("div.cr-hero-container")
        val root = detailsRoot ?: doc.body().requireElementById("mangaBox").run {
            selectFirst("div.leftContent") ?: this
        }
        val newEngine = detailsRoot != null
        val dateFormat = SimpleDateFormat("dd.MM.yy", Locale.US)
        val coverImg = root.selectFirst("div.subject-cover")?.selectFirst("img")
        val newCover = detailsRoot?.selectFirst("img.cr-hero-poster__img")
        val translations = if (config[splitTranslationsKey]) {
            root.selectFirst("div.translator-selection")
                ?.select(".translator-selection-item")
                ?.associate {
                    it.id().removePrefix("tr-").toLong() to it.selectFirst(".translator-selection-name")?.textOrNull()
                }
        } else {
            null
        }
        val newSource = getSource(response.request.url)
        val chaptersList = doc.body().getElementById("chapters-list") ?: root.getElementById("chapters-list")
        var isRestricted = false
        // On the new pages the notices sit outside the hero block, so the whole page is searched
        if (chaptersList == null && doc.body().getElementsContainingOwnText(NO_CHAPTERS).isEmpty()) {
            if (doc.body().getElementsContainingOwnText(COPYRIGHT_ALERT).isNotEmpty()) {
                isRestricted = true
            } else if (!newEngine) {
                root.parseFailed("No chapters found")
            }
        }
        val newProductionStatus = detailsRoot?.selectFirst("[data-production-status]")
            ?.attr("data-production-status")
        val newRating = detailsRoot?.selectFirst(".cr-hero-rating__item--main .cr-hero-rating__value")
            ?.textOrNull()?.toFloatOrNull()?.div(10f)
        val newDescription = detailsRoot?.selectFirst(".cr-description__content, [itemprop='description']:not(meta):not(.comments-item__content)")?.html()
        val newAuthors = detailsRoot?.select(".cr-main-person-item")?.mapNotNullToSet { item ->
            item.selectFirst(".cr-main-person-item__name")?.textOrNull()
        }.orEmpty()
        val hashRegex = Regex("window.user_hash\\s*=\\s*\'([^\']+)\'")
        val userHash = doc.select("script").firstNotNullOfOrNull { it.html().findGroupValue(hashRegex) }
        val hasNsfwAlert = root.select(".alert-warning").any { it.ownText().contains(NSFW_ALERT) }
        val tagLinks = root.select(
            "div.subject-meta a.element-link, " +
                ".subject-meta a.element-link, " +
                ".elem_genre a, " +
                ".subject-tags a, " +
                ".cr-tags a.cr-tags__item, " +
                "a.element-link[href*='/genre/'], " +
                "a[href*='/list/genre/'], " +
                "a[href*='/genre/'], " +
                "a[href*='/list/tag/'], " +
                "a[href*='/tag/']",
        ) + doc.select(".cr-tags a.cr-tags__item")
        val tags = tagLinks.mapNotNullTo(manga.tags.toMutableSet()) { a ->
            val tagHref = a.attrOrNull("href").orEmpty()
            val isUserTag = "/list/tag/" in tagHref || "/tag/" in tagHref
            val title = a.textOrNull()
                ?.replace("#", "")
                ?.trim()
                ?.toTitleCase()
                ?.takeIf { it.isNotEmpty() }
                ?.let { if (isUserTag) "#$it" else it }
                ?: return@mapNotNullTo null
            val href = a.attrOrNull("href")
            val key = when {
                href.isNullOrEmpty() -> title.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-')
                "/list/genre/" in href -> href.substringAfter("/list/genre/").substringBefore('/').substringBefore('?')
                "/list/tag/" in href -> href.substringAfter("/list/tag/").substringBefore('/').substringBefore('?')
                "/genre/" in href -> href.substringAfter("/genre/").substringBefore('/').substringBefore('?')
                "/tag/" in href -> href.substringAfter("/tag/").substringBefore('/').substringBefore('?')
                else -> href.removeSuffix('/').substringAfterLast('/').substringBefore('?')
            }.ifEmpty {
                title.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-')
            }
            if (key.isEmpty()) return@mapNotNullTo null
            MangaTag(
                title = title,
                key = key,
                source = source,
            )
        }
        // The catalog render puts the same genre on both the legend and the card, with two different keys:
        // a numeric id from the API and the site's slug. Two MangaTag objects with one title are not a set
        // duplicate, so keep the slug: it is the key the filter options and the advanced search use.
        val uniqueTags = tags
            .groupBy { it.title }
            .mapValues { (title, variants) ->
                variants.singleOrNull() ?: variants.firstOrNull { !it.key.isNumeric() }
                    ?: variants.first()
            }.values.toSet()
        return manga.copy(
            source = newSource,
            title = doc.metaValue("name") ?: manga.title,
            altTitles = root.selectFirst(".all-names-popover")?.select(".name")?.mapNotNullToSet {
                it.textOrNull()
            } ?: detailsRoot?.select(".cr-hero-names__alt span span:not(.cr-hero-names__alt-separator)")
                ?.mapNotNullToSet { it.textOrNull() }
                ?.takeIf { it.isNotEmpty() }
            ?: manga.altTitles,
            publicUrl = response.request.url.toString(),
            description = newDescription
                ?: root.selectFirst("div.manga-description")?.html()
                ?: fetchDescription(manga),
            rating = newRating ?: manga.rating,
            largeCoverUrl = coverImg?.attrAsAbsoluteUrlOrNull("data-full"),
            coverUrl = manga.coverUrl
                ?: newCover?.attrAsAbsoluteUrlOrNull("src")
                ?: coverImg?.attrAsAbsoluteUrlOrNull("data-thumb")?.replace("_p.", "."),
            tags = uniqueTags,
            state = when {
                isRestricted -> MangaState.RESTRICTED
                newProductionStatus != null -> when (newProductionStatus) {
                    "FINISHED" -> MangaState.FINISHED
                    "PROGRESS" -> MangaState.ONGOING
                    "ABANDONED", "ABANDONED_POPULAR" -> MangaState.ABANDONED
                    "UPCOMING", "WAIT_UPLOAD" -> MangaState.UPCOMING
                    "PAUSED" -> MangaState.PAUSED
                    else -> manga.state
                }
                else -> manga.state
            },
            authors = newAuthors.ifEmpty {
                root.select(".elem_author,.elem_illustrator,.elem_screenwriter")
                    .select("a.person-link")
                    .mapNotNullToSet { it.textOrNull() }
            } + manga.authors,
            // Never below what the list said: everything on AllHentai is adult, whatever its page shows
            contentRating = when (root.selectFirst("a[href*='/list/limitation/']")?.textOrNull()?.trim()?.uppercase()) {
                "NC-17" -> ContentRating.ADULT
                "PG-13", "R" -> ContentRating.SUGGESTIVE
                else -> if (hasNsfwAlert) ContentRating.SUGGESTIVE else ContentRating.SAFE
            }.coerceAtLeast(manga.contentRating ?: ContentRating.SAFE),
            chapters = (
                chaptersList?.select("tr.item-row")?.takeIf { it.isNotEmpty() }
                    ?: chaptersList?.select("a.chapter-link")
            )?.flatMapChapters(reversed = true) { rowOrLink ->
                val (tr, a) = if (rowOrLink.tagName() == "tr") {
                    val trNode = rowOrLink
                    val aNode = trNode.selectFirst("a.chapter-link") ?: return@flatMapChapters emptyList()
                    trNode to aNode
                } else {
                    val aNode = rowOrLink
                    val trNode = aNode.selectFirstParent("tr") ?: return@flatMapChapters emptyList()
                    trNode to aNode
                }

                val href = a.attrAsRelativeUrl("href")
                val number = parseChapterNumber(href, tr, a)
                val volume = parseChapterVolume(href, tr)
                val chapterTitle = a.ownText().ifBlank { a.text() }.removePrefix(manga.title).trim().nullIfEmpty()
                val uploadDate = parseChapterUploadDate(tr, dateFormat)

                if (translations.isNullOrEmpty() || a.attr("data-translations").isEmpty()) {
                    var translators = ""
                    val translatorElement = a.attr("title")
                    if (translatorElement.isNotBlank()) {
                        translators = translatorElement.replace("(Переводчик),", "&").removeSuffix(" (Переводчик)")
                    }
                    listOf(
                        MangaChapter(
                            id = generateUid(href),
                            title = chapterTitle,
                            number = number,
                            volume = volume,
                            url = href.withQueryParam("d", userHash),
                            uploadDate = uploadDate,
                            scanlator = translators,
                            source = newSource,
                            branch = null,
                        ),
                    )
                } else {
                    val translationData = runCatching { JSONArray(a.attr("data-translations")) }.getOrNull()
                        ?: return@flatMapChapters emptyList()
                    translationData.mapJSON { jo ->
                        val personId = jo.getLong("personId")
                        val link = href.withQueryParam("tran", personId.toString())
                        MangaChapter(
                            id = generateUid(link),
                            title = chapterTitle,
                            number = number,
                            volume = volume,
                            url = link.withQueryParam("d", userHash),
                            uploadDate = parseChapterAnyDate(jo.getStringOrNull("dateCreated"), dateFormat),
                            scanlator = null,
                            source = newSource,
                            branch = translations[personId],
                        )
                    }
                }
            }.orEmpty(),
        )
    }

    private fun parseChapterNumber(href: String, tr: Element, a: Element): Float {
        HREF_CHAPTER_NUMBER_REGEX.find(href)
            ?.groupValues
            ?.getOrNull(1)
            ?.replace(',', '.')
            ?.toFloatOrNull()
            ?.let { return it }

        val titleText = a.ownText().ifBlank { a.text() }.replace("новое", "", ignoreCase = true).trim()
        TITLE_CHAPTER_NUMBER_REGEX.find(titleText)
            ?.groupValues
            ?.getOrNull(1)
            ?.replace(',', '.')
            ?.toFloatOrNull()
            ?.let { return it }

        val raw = tr.attr("data-num")
        raw.replace(',', '.').toFloatOrNull()?.let { value ->
            return if (raw.contains('.') || raw.contains(',')) {
                value
            } else {
                value / 10f
            }
        }
        return 0f
    }

    private fun parseChapterVolume(href: String, tr: Element): Int {
        tr.attr("data-vol").toIntOrNull()?.let { return it }
        return HREF_VOLUME_REGEX.find(href)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    private fun parseChapterUploadDate(tr: Element, shortDateFormat: SimpleDateFormat): Long {
        val dateTd = tr.selectFirst("td.date") ?: return 0L
        val dateText = dateTd.attrOrNull("data-date") ?: dateTd.textOrNull()
        parseChapterAnyDate(dateText, shortDateFormat).takeIf { it != 0L }?.let { return it }
        return parseChapterAnyDate(dateTd.attrOrNull("data-date-raw"), shortDateFormat)
    }

    private fun parseChapterAnyDate(dateText: String?, shortDateFormat: SimpleDateFormat): Long {
        if (dateText.isNullOrBlank()) {
            return 0L
        }
        shortDateFormat.parseSafe(dateText).takeIf { it != 0L }?.let { return it }
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).parseSafe(dateText).takeIf { it != 0L }?.let {
            return it
        }
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).parseSafe(dateText).takeIf { it != 0L }?.let {
            return it
        }
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).parseSafe(dateText).takeIf { it != 0L }?.let {
            return it
        }
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).parseSafe(dateText)
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        if (chapter.source != source && chapter.source is ParserMangaSource) { // handle redirects between websites
            return context.newParserInstance(chapter.source).getPages(chapter)
        }
        val url = chapter.url.toAbsoluteUrl(domain).toHttpUrl().newBuilder().setQueryParameter("mtr", "1").build()
        val doc = webClient.httpGet(url).parseHtml()
        val scripts = doc.select("script")
        for (script in scripts) {
            val data = script.html()
            var pos = data.indexOf("rm_h.readerDoInit(")
            if (pos != -1) {
                parsePagesV2(data, pos)?.let { return it }
            }
            pos = data.indexOf("rm_h.readerInit( 0,")
            if (pos != -1) {
                parsePagesV1(data, pos)?.let { return it }
            }
            pos = data.indexOf(".readerInit(")
            if (pos != -1) {
                parsePagesV3(data, pos).let { return it }
            }
        }
        doc.parseFailed("Pages list not found at ${chapter.url}")
    }

    override suspend fun getPageUrl(page: MangaPage): String {
        val parts = page.url.split('|')
        if (parts.size < 2) {
            return page.url
        }
        val path = parts.last()
        // fast path
        cachedPagesServer?.let { host ->
            val url = concatUrl("https://$host/", path)
            if (tryHead(url)) {
                return url
            } else {
                cachedPagesServer = null
            }
        }
        // slow path
        val candidates = HashSet<String>((parts.size - 1) * 2)
        for (i in 0 until parts.size - 1) {
            val server = parts[i].trim().ifEmpty { "https://$domain/" }
            candidates.add(concatUrl(server, path))
            candidates.add(concatUrl(server, path.substringBeforeLast('?')))
        }
        return try {
            channelFlow {
                for (url in candidates) {
                    launch {
                        if (tryHead(url)) {
                            send(url)
                        }
                    }
                }
            }.first().also {
                cachedPagesServer = it.toHttpUrlOrNull()?.host
            }
        } catch (e: NoSuchElementException) {
            candidates.randomOrNull() ?: throw ParseException("No page url candidates", page.url, e)
        }
    }

    // Genres only: user tags ("#…") cannot be combined with other filters or excluded, so they are not offered here.
    // One opened from a title's page still lists its titles, through the tag's own page
    private suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://${domain}/list/genres/sort_name").parseHtml()
        return doc.select("a.element-link[href*='/list/genre/']").mapToSet { a ->
            MangaTag(
                title = a.text().toTitleCase(),
                key = a.attr("href").substringAfter("/list/genre/").substringBefore('/').substringBefore('?'),
                source = source,
            )
        }
    }

    private fun MangaTag.isUserTag() = title.startsWith('#')

    override suspend fun getUsername(): String {
        val root = webClient.httpGet("https://grouple.co/").parseHtml().body()
        val element = root.selectFirst("img.user-avatar") ?: throw AuthRequiredException(source)
        val res = element.parent()?.text()
        return if (res.isNullOrEmpty()) {
            root.parseFailed("Cannot find username")
        } else res
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.header(HEADER_ACCEPT).isNullOrEmpty()) {
            return chain.proceed(request).checkIfAuthRequired()
        }
        val ext = request.url.pathSegments.lastOrNull()?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        return if (ext == "jpg" || ext == "jpeg" || ext == "png" || ext == "webp") {
            chain.proceed(
                request.newBuilder().header(HEADER_ACCEPT, "image/webp,image/png;q=0.9,image/jpeg,*/*;q=0.8").build(),
            )
        } else {
            chain.proceed(request).checkIfAuthRequired()
        }
    }

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.add(splitTranslationsKey)
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val doc = webClient.httpGet(seed.url.toAbsoluteUrl(domain)).parseHtml()
        val body = doc.body()
        val root = body.getElementById("mangaBox")
        val relatedHeader = root?.select("h4")?.firstOrNull {
            it.ownText().contains(RELATED_TITLE, ignoreCase = true)
        }
        val relatedContainer = relatedHeader?.nextElementSibling()
            ?: root?.selectFirst("div.tiles.row:has(.tile), .related-titles, .recommendations")
            ?: body.selectFirst("div.tiles.row:has(.tile)")
            ?: return emptyList()
        return relatedContainer.select("div.tile").mapNotNull(::parseManga)
    }

    protected open fun getSource(url: HttpUrl): MangaSource = when (url.host) {
        in SeiMangaParser.domains -> MangaParserSource.SEIMANGA
        in MintMangaParser.domains -> MangaParserSource.MINTMANGA
        in ReadmangaParser.domains -> MangaParserSource.READMANGA_RU
        in SelfMangaParser.domains -> MangaParserSource.SELFMANGA
        in UsagiParser.domains -> MangaParserSource.USAGI
        else -> source
    }

    private fun getLegacySortKey(sortOrder: SortOrder) = when (sortOrder) {
        SortOrder.ALPHABETICAL -> "name"
        SortOrder.POPULARITY -> "rate"
        SortOrder.UPDATED -> "updated"
        SortOrder.ADDED,
        SortOrder.NEWEST,
            -> "created"

        SortOrder.RATING -> "votes"
        else -> "rate"
    }

    private fun getApiSortKey(sortOrder: SortOrder) = when (sortOrder) {
        SortOrder.ALPHABETICAL -> "NAME"
        SortOrder.POPULARITY -> "POPULARITY"
        SortOrder.UPDATED -> "DATE_UPDATE"
        SortOrder.ADDED -> "YEAR"
        SortOrder.NEWEST -> "DATE_CREATE"
        SortOrder.RATING -> "USER_RATING"
        else -> "RATING"
    }

    private suspend fun advancedSearch(offset: Int, order: SortOrder, filter: MangaListFilter): Response {
        require(filter.tags.none { it.isUserTag() } && filter.tagsExclude.none { it.isUserTag() }) {
            "Tags marked with # can only be used on their own"
        }
        val filters = if (filter.tags.isEmpty() && filter.tagsExclude.isEmpty() && filter.types.isEmpty() && filter.contentRating.isEmpty()) {
            null
        } else {
            tagsIndex.get()
        }
        val tagsMap = filters?.byTitle
        val url = urlBuilder()
            .addPathSegment("search")
            .addPathSegment("advancedResults")
        url.addQueryParameter("q", filter.query)
        url.addQueryParameter("offset", offset.toString())
        filter.tags.forEach { tag ->
            val tagId = requireNotNull(tagsMap?.get(tag.title.lowercase())) { "Tag ${tag.title} not found" }
            url.addQueryParameter(tagId, "in")
        }
        filter.tagsExclude.forEach { tag ->
            val tagId = requireNotNull(tagsMap?.get(tag.title.lowercase())) { "Tag ${tag.title} not found" }
            url.addQueryParameter(tagId, "ex")
        }
        url.addQueryParameter(
            "years",
            buildString {
                append(filter.yearFrom.ifZero { YEAR_MIN })
                append(',')
                append(filter.yearTo.ifZero { YEAR_MAX })
            },
        )
        url.addQueryParameter(
            "sortType",
            getApiSortKey(order),
        )
        filter.states.forEach { state ->
            when (state) {
                MangaState.FINISHED -> "s_completed"
                MangaState.ABANDONED -> "s_abandoned_popular"
                MangaState.UPCOMING -> "s_wait_upload"
                else -> null
            }?.let {
                url.addQueryParameter(it, "in")
            }
        }
        if (filters != null) {
            if (ContentType.ONE_SHOT in filter.types) {
                filters.byTitle[SINGLE_FILTER]?.let { url.addQueryParameter(it, "in") }
            }
            url.addAnyOf(filters.categories, filter.types.mapNotNull { TYPE_CATEGORIES[it] })
            url.addAnyOf(filters.limitations, filter.contentRating.flatMap { RATING_LIMITATIONS[it].orEmpty() })
        }

        return webClient.httpGet(url.build())
    }

    /**
     * Several values given as "in" must all match, and a title has a single category and a single age rating. So one
     * value is asked for as it is, and several by leaving out all the others the site has.
     */
    private fun HttpUrl.Builder.addAnyOf(all: Map<String, String>, wanted: Collection<String>) {
        val present = wanted.filterTo(HashSet()) { it in all }
        when {
            present.isEmpty() -> Unit
            present.size == 1 -> addQueryParameter(all.getValue(present.single()), "in")
            else -> all.forEach { (name, id) -> if (name !in present) addQueryParameter(id, "ex") }
        }
    }

    private suspend fun tryHead(url: String): Boolean = runCatchingCancellable {
        webClient.httpHead(url).use { response ->
            response.isSuccessful && !response.isPumpkin() && response.headersContentLength() >= MIN_IMAGE_SIZE
        }
    }.getOrDefault(false)

    private fun Response.isPumpkin(): Boolean = request.url.host == "upload.wikimedia.org"

    private fun parseManga(node: Element): Manga? {
        val imgDiv = node.selectFirst("div.img") ?: return null
        val descDiv = node.selectFirst("div.desc") ?: return null
        if (descDiv.selectFirst("i.fa-user") != null || descDiv.selectFirst("i.fa-external-link") != null) {
            return null // skip author
        }
        val href = imgDiv.selectFirst("a")?.attrAsAbsoluteUrlOrNull("href") ?: return null
        val title = descDiv.selectFirst("h3")?.selectFirst("a")?.text() ?: return null
        val tileInfo = descDiv.selectFirst("div.tile-info")
        val relUrl = href.toRelativeUrl(domain)
        if (relUrl.contains("://")) {
            return null
        }
        val author = tileInfo?.selectFirst("a.person-link")?.text()
        return Manga(
            id = generateUid(relUrl),
            url = relUrl,
            publicUrl = href,
            title = title,
            altTitles = setOfNotNull(descDiv.selectFirst("h5")?.textOrNull()),
            coverUrl = imgDiv.selectFirst("img.lazy")?.attrAsAbsoluteUrlOrNull("data-original")?.replace("_p.", "."),
            rating = runCatching {
                node.selectFirst(".compact-rate")?.attr("title")?.toFloatOrNull()?.div(10f)
            }.getOrNull() ?: RATING_UNKNOWN,
            authors = setOfNotNull(author),
            contentRating = if (isNsfwSource) ContentRating.ADULT else null,
            tags = runCatching {
                tileInfo?.select("a.element-link")?.mapToSet {
                    val href = it.attr("href")
                    val isUserTag = "/list/tag/" in href || "/tag/" in href
                    val title = it.text().toTitleCase()
                    MangaTag(
                        title = if (isUserTag) "#$title" else title,
                        key = href.substringAfterLast('/').substringBefore('?'),
                        source = source,
                    )
                }
            }.getOrNull().orEmpty(),
            state = when {
                node.selectFirst("div.tags")?.selectFirst("span.mangaCompleted") != null -> MangaState.FINISHED

                else -> null
            },
            source = source,
        )
    }

    private fun parsePagesV1(data: String, pos: Int): List<MangaPage>? {
        val json = data.substring(pos).substringAfter('(').substringBefore('\n').substringBeforeLast(')')
        if (json.isEmpty()) {
            return null
        }
        val ja = JSONArray("[$json]")
        val pages = ja.getJSONArray(1)
        val servers = ja.getJSONArray(3).mapJSON { it.getString("path") }
        val serversStr = servers.joinToString("|")
        return (0 until pages.length()).map { i ->
            val page = pages.getJSONArray(i)
            val primaryServer = page.getString(0)
            val url = page.getString(2)
            val fullSrc = if ("$primaryServer|$serversStr|$url".contains("one-way.work")) {
                // domain that does not need a token
                "$primaryServer|$serversStr|${url}".substringBefore("?")
            } else {
                "$primaryServer|$serversStr|$url"
            }
            MangaPage(
                id = generateUid(url),
                url = fullSrc,
                preview = null,
                source = source,
            )
        }
    }

    private fun parsePagesV2(data: String, pos: Int): List<MangaPage>? {
        val json = data.substring(pos).substringAfter('(').substringBefore('\n').substringBeforeLast(')')
        if (json.isEmpty()) {
            return null
        }
        val ja = JSONArray("[$json]")
        val pages = ja.getJSONArray(0)
        val servers = ja.getJSONArray(2).mapJSON { it.getString("path") }
        val serversStr = servers.joinToString("|")
        return (0 until pages.length()).map { i ->
            val page = pages.getJSONArray(i)
            val primaryServer = page.getString(0)
            val url = page.getString(2)
            val fullSrc = if ("$primaryServer|$serversStr|$url".contains("one-way.work")) {
                // domain that does not need a token
                "$primaryServer|$serversStr|${url}".substringBefore("?")
            } else {
                "$primaryServer|$serversStr|$url"
            }
            MangaPage(
                id = generateUid(url),
                url = fullSrc,
                preview = null,
                source = source,
            )
        }
    }

    private fun parsePagesV3(data: String, pos: Int): List<MangaPage> {
        val json = JSONArray(
            data.substring(pos)
                .substringBetween("(", ")")
                .removePrefix("chapterInfo,")
                .substringBeforeLast(','),
        )
        return (0 until json.length()).map { i ->
            val ja = json.getJSONArray(i)
            val server = ja.getString(0).ifEmpty { "https://$domain" }
            val url = ja.getString(2)
            val fullUrl = concatUrl(server, url)
            MangaPage(
                id = generateUid(url),
                url = if (fullUrl.contains("one-way.work")) {
                    // domain that does not need a token
                    fullUrl.substringBefore("?")
                } else {
                    fullUrl
                },
                preview = null,
                source = source,
            )
        }
    }

    /** The advanced search's own ids for what it filters by, keyed by their lower-cased names */
    private class SearchFilters(
        val byTitle: ScatterMap<String, String>,
        val categories: Map<String, String>,
        val limitations: Map<String, String>,
    )

    private suspend fun fetchTagsMap(): SearchFilters {
        val url = "https://$domain/search/advanced"
        val document = webClient.httpGet(url).parseHtml()
        val result = MutableScatterMap<String, String>()
        val categories = HashMap<String, String>()
        val limitations = HashMap<String, String>()

        document.select("script:containsData(window.__FILTERS.)").forEach { script ->
            FILTERS_REGEX.findAll(script.data()).forEach { match ->
                val type = match.groupValues[1]
                val prefix = if (type == "searchFilters") "s_" else "el_"
                val values = JSONObject(match.groupValues[2])
                values.keys().forEach { id ->
                    val title = values.optString(id)
                    if (title.isNotBlank()) {
                        val param = prefix + id.lowercase(Locale.ROOT)
                        result[title.lowercase()] = param
                        when (type) {
                            "category" -> categories[title.lowercase()] = param
                            "limitation" -> limitations[title.lowercase()] = param
                        }
                    }
                }
            }
        }

        if (result.isEmpty()) {
            document.body().selectFirst("form.search-form")?.select("div.form-group")
                ?.find { it.selectFirst("li.property") != null }
                ?.select("li.property")
                ?.forEach { li ->
                    val name = li.text().lowercase()
                    val id = li.selectFirstOrThrow("input").id()
                    result[name] = id
                }
        }
        if (result.isEmpty()) {
            throw ParseException("Genres filter element not found", url)
        }
        return SearchFilters(result, categories, limitations)
    }

    private fun String.withQueryParam(name: String, value: String?): String {
        if (value == null) return this
        return toAbsoluteUrl(domain)
            .toHttpUrl()
            .newBuilder()
            .setQueryParameter(name, value)
            .build()
            .toString()
            .toRelativeUrl(domain)
    }

    @Throws(IOException::class)
    private fun Response.checkIfAuthRequired(): Response {
        val lastPathSegment = request.url.pathSegments.lastOrNull()
        if (lastPathSegment == "login") {
            closeQuietly()
            throw AuthRequiredException(source)
        }
        if (code == HttpURLConnection.HTTP_NOT_FOUND) {
            if (!hasAuthCookie()) {
                closeQuietly()
                throw AuthRequiredException(source)
            } else {
                return newBuilder().code(HttpURLConnection.HTTP_OK).build()
            }
        }
        return this
    }

    private fun hasAuthCookie() = context.cookieJar.getCookies(domain).any { it.name == "gwt" }

    private companion object {
        private val HREF_VOLUME_REGEX = Regex("""/vol(\d+)/""", RegexOption.IGNORE_CASE)
        private val HREF_CHAPTER_NUMBER_REGEX = Regex("""/vol\d+/([0-9]+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
        private val TITLE_CHAPTER_NUMBER_REGEX = Regex("""([0-9]+(?:[.,]\d+)?)\s*$""")
        // Names as the advanced search spells them, lower-cased
        private val TYPE_CATEGORIES = mapOf(
            ContentType.MANGA to "манга",
            ContentType.MANHWA to "манхва",
            ContentType.MANHUA to "маньхуа",
            ContentType.COMICS to "комикс",
            ContentType.DOUJINSHI to "додзинси",
        )
        private val RATING_LIMITATIONS = mapOf(
            ContentRating.SAFE to listOf("g", "pg"),
            ContentRating.SUGGESTIVE to listOf("pg-13", "r"),
            ContentRating.ADULT to listOf("nc-17"),
        )
        private const val SINGLE_FILTER = "сингл"
        private val FILTERS_REGEX = Regex(
            """window\.__FILTERS\.(genre|category|limitation|another|searchFilters)\s*=\s*([{].*?[}])\s*;""",
            RegexOption.DOT_MATCHES_ALL,
        )
    }
}
