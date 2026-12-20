package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.closeQuietly
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@MangaSourceParser("COMIX", "Comix", "en", ContentType.MANGA)
internal class Comix(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.COMIX, BROWSE_PAGE_LIMIT) {

    override val configKeyDomain = ConfigKey.Domain(
        "comix.li",
        "comix.st",
        "comix.ws",
        "comix.name",
        "comix.to",
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
    }

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isYearSupported = true,
            isYearRangeSupported = true,
            isAuthorSearchSupported = true,
        )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.RELEVANCE,
        SortOrder.UPDATED,
        SortOrder.RATING,
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
    )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchAvailableTags(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED,
            MangaState.UPCOMING,
        ),
        availableContentRating = EnumSet.allOf(ContentRating::class.java),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHWA,
            ContentType.MANHUA,
            ContentType.OTHER,
        ),
        availableDemographics = EnumSet.of(
            Demographic.SHOUNEN,
            Demographic.SHOUJO,
            Demographic.SEINEN,
            Demographic.JOSEI,
        ),
    )

    private fun fetchAvailableTags(): Set<MangaTag> = setOf(
        MangaTag(key = "6", title = "Action", source = source),
        MangaTag(key = "87264", title = "Adult", source = source),
        MangaTag(key = "7", title = "Adventure", source = source),
        MangaTag(key = "8", title = "Boys Love", source = source),
        MangaTag(key = "9", title = "Comedy", source = source),
        MangaTag(key = "10", title = "Crime", source = source),
        MangaTag(key = "11", title = "Drama", source = source),
        MangaTag(key = "87265", title = "Ecchi", source = source),
        MangaTag(key = "12", title = "Fantasy", source = source),
        MangaTag(key = "13", title = "Girls Love", source = source),
        MangaTag(key = "40", title = "Harem", source = source),
        MangaTag(key = "87266", title = "Hentai", source = source),
        MangaTag(key = "14", title = "Historical", source = source),
        MangaTag(key = "15", title = "Horror", source = source),
        MangaTag(key = "16", title = "Isekai", source = source),
        MangaTag(key = "17", title = "Magical Girls", source = source),
        MangaTag(key = "87267", title = "Mature", source = source),
        MangaTag(key = "18", title = "Mecha", source = source),
        MangaTag(key = "19", title = "Medical", source = source),
        MangaTag(key = "20", title = "Mystery", source = source),
        MangaTag(key = "21", title = "Philosophical", source = source),
        MangaTag(key = "22", title = "Psychological", source = source),
        MangaTag(key = "23", title = "Romance", source = source),
        MangaTag(key = "24", title = "Sci-Fi", source = source),
        MangaTag(key = "25", title = "Slice of Life", source = source),
        MangaTag(key = "87268", title = "Smut", source = source),
        MangaTag(key = "26", title = "Sports", source = source),
        MangaTag(key = "27", title = "Superhero", source = source),
        MangaTag(key = "28", title = "Thriller", source = source),
        MangaTag(key = "29", title = "Tragedy", source = source),
        MangaTag(key = "30", title = "Wuxia", source = source),
    )

    private val siteKeys = SiteKeys(
        baseUrl = { "https://$domain" },
        fetchText = ::fetchSiteText,
        readSecureKey = ::readSecureKey,
    )

    private val tagIdCache = ConcurrentHashMap<String, List<String>>()

    private fun apiUrlBuilder(): HttpUrl.Builder = "https://$domain/api/v1".toHttpUrl().newBuilder()

    private fun mangaApiBuilder(mangaUrl: String): HttpUrl.Builder = apiUrlBuilder()
        .addPathSegment("manga")
        .addPathSegment(extractHashId(mangaUrl))

    private fun extractHashId(mangaUrl: String): String = mangaUrl
        .substringAfter("/title/", mangaUrl.removePrefix("/"))
        .substringBefore('/')
        .substringBefore('-')

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim().orEmpty()
        val includedTagIds = LinkedHashSet<String>()
        for ((title, key) in filter.tags) {
            val id = key.toIntOrNull()?.let { key } ?: resolveTagId(title)
            if (id != null) includedTagIds.add(id)
        }
        val excludedTagIds = LinkedHashSet<String>()
        for ((title, key) in filter.tagsExclude) {
            val id = key.toIntOrNull()?.let { key } ?: resolveTagId(title)
            if (id != null) excludedTagIds.add(id)
        }
        val authorIds = filter.author?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { resolveTagIds("author", it) }
            .orEmpty()

        val url = apiUrlBuilder()
            .addPathSegment("manga")
            .apply {
                when (order) {
                    SortOrder.RELEVANCE -> {
                        val field = if (query.isNotEmpty()) "relevance" else "chapter_updated_at"
                        addQueryParameter("order[$field]", "desc")
                    }
                    SortOrder.UPDATED -> addQueryParameter("order[chapter_updated_at]", "desc")
                    SortOrder.RATING -> addQueryParameter("order[score]", "desc")
                    SortOrder.POPULARITY -> addQueryParameter("order[views_30d]", "desc")
                    SortOrder.NEWEST -> addQueryParameter("order[created_at]", "desc")
                    SortOrder.ALPHABETICAL -> addQueryParameter("order[title]", "asc")
                    SortOrder.ALPHABETICAL_DESC -> addQueryParameter("order[title]", "desc")
                    else -> addQueryParameter("order[chapter_updated_at]", "desc")
                }

                includedTagIds.forEach { addQueryParameter("genres_in[]", it) }
                excludedTagIds.forEach { addQueryParameter("genres_ex[]", it) }
                authorIds.forEach { addQueryParameter("authors[]", it) }

                filter.states.forEach { state ->
                    val value = when (state) {
                        MangaState.ONGOING -> "releasing"
                        MangaState.FINISHED -> "finished"
                        MangaState.PAUSED -> "on_hiatus"
                        MangaState.ABANDONED -> "discontinued"
                        MangaState.UPCOMING -> "not_yet_released"
                        else -> null
                    }
                    if (value != null) addQueryParameter("statuses[]", value)
                }

                filter.types.forEach { type ->
                    val value = when (type) {
                        ContentType.MANGA -> "manga"
                        ContentType.MANHWA -> "manhwa"
                        ContentType.MANHUA -> "manhua"
                        ContentType.OTHER -> "other"
                        else -> null
                    }
                    if (value != null) addQueryParameter("types[]", value)
                }

                filter.demographics.forEach { demo ->
                    val value = when (demo) {
                        Demographic.SHOUJO -> "1"
                        Demographic.SHOUNEN -> "2"
                        Demographic.JOSEI -> "3"
                        Demographic.SEINEN -> "4"
                        else -> null
                    }
                    if (value != null) addQueryParameter("demographics[]", value)
                }

                val selectedRatings = filter.contentRating.ifEmpty { setOf(ContentRating.SAFE) }
                if (ContentRating.SAFE in selectedRatings) addQueryParameter("content_rating[]", "safe")
                if (ContentRating.SUGGESTIVE in selectedRatings) {
                    addQueryParameter("content_rating[]", "suggestive")
                    addQueryParameter("content_rating[]", "erotica")
                }
                if (ContentRating.ADULT in selectedRatings) addQueryParameter("content_rating[]", "pornographic")

                if (filter.year != YEAR_UNKNOWN) {
                    addQueryParameter("year_from", filter.year.toString())
                    addQueryParameter("year_to", filter.year.toString())
                } else {
                    if (filter.yearFrom != YEAR_UNKNOWN) addQueryParameter("year_from", filter.yearFrom.toString())
                    if (filter.yearTo != YEAR_UNKNOWN) addQueryParameter("year_to", filter.yearTo.toString())
                }

                if (query.isNotEmpty()) {
                    addQueryParameter("keyword", query)
                }
                addQueryParameter("page", page.toString())
                addQueryParameter("limit", BROWSE_PAGE_LIMIT.toString())
            }
            .build()

        val response = readApiJson(url, "/browse")
        val items = response.optJSONObject("result")?.optJSONArray("items")
            ?: throw ParseException("Comix browse response missing items", url.toString())
        return (0 until items.length()).map { i ->
            parseMangaFromJson(items.getJSONObject(i))
        }
    }

    override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
        val hashId = extractHashId(manga.url)
        val detailDeferred = async {
            val detailUrl = mangaApiBuilder(manga.url).build()
            val result = readApiJson(detailUrl, "/title/$hashId").optJSONObject("result")
                ?: throw ParseException("Comix manga detail missing result", detailUrl.toString())
            parseMangaFromJson(result)
        }
        val chaptersDeferred = async { getChapters(hashId) }
        detailDeferred.await().copy(chapters = chaptersDeferred.await())
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val hashId = extractHashId(seed.url)
        val url = mangaApiBuilder(seed.url).addPathSegment("recommended").build()
        val items = readApiJson(url, "/title/$hashId").optJSONObject("result")?.optJSONArray("items")
            ?: return emptyList()
        return (0 until items.length()).map { i ->
            parseMangaFromJson(items.getJSONObject(i))
        }
    }

    private suspend fun getChapters(hashId: String): List<MangaChapter> {
        val first = fetchChapterPage(hashId, 1)
        val firstItems = first.optJSONArray("items") ?: JSONArray()
        val lastPage = first.optJSONObject("meta")?.let { meta ->
            meta.optInt("lastPage", meta.optInt("last_page", 1))
        } ?: 1

        val allItems = ArrayList<JSONObject>(firstItems.length())
        for (i in 0 until firstItems.length()) {
            firstItems.optJSONObject(i)?.let(allItems::add)
        }

        if (lastPage > 1) {
            val rest = coroutineScope {
                (2..lastPage).map { page ->
                    async { fetchChapterPage(hashId, page).optJSONArray("items") }
                }.awaitAll()
            }
            for (pageItems in rest) {
                if (pageItems == null) continue
                for (i in 0 until pageItems.length()) {
                    pageItems.optJSONObject(i)?.let(allItems::add)
                }
            }
        }

        val sorted = allItems
            .distinctBy { it.optLong("id") }
            .sortedBy { it.optDouble("number", 0.0) }

        val chaptersBuilder = ChaptersListBuilder(sorted.size)
        for (ch in sorted) {
            val chapterId = ch.optLong("id")
            val number = ch.optDouble("number", 0.0).toFloat()
            val volume = ch.optIntOrNull("volume")?.coerceAtLeast(0) ?: 0
            val name = ch.optString("name").nullIfEmpty()
            val group = ch.optJSONObject("group")
            val creator = ch.optJSONObject("creator")
            val isOfficial = ch.optBoolean("isOfficial") || ch.optBoolean("is_official")
            val scanlator = group?.optString("name")?.nullIfEmpty()
                ?: creator?.optString("name")?.nullIfEmpty()
                ?: if (isOfficial) "Official" else "Unknown"
            val label = number.toChapterUrlPart()
            val title = if (name != null) "Chapter $label: $name" else "Chapter $label"
            val rawUrl = ch.optString("url").nullIfEmpty()
            val chapterUrl = when {
                rawUrl == null -> "/title/$hashId/$chapterId-chapter-$label"
                rawUrl.startsWith("/") -> rawUrl
                else -> "/$rawUrl"
            }
            val uploadDate = ch.optLongOrNull("createdAt")?.let { raw ->
                if (raw < SECONDS_TIMESTAMP_LIMIT) raw * 1000L else raw
            } ?: parseRelativeDate(ch.optString("createdAtFormatted"))

            chaptersBuilder.add(
                MangaChapter(
                    id = generateUid("$scanlator-$chapterId"),
                    title = title,
                    number = number,
                    volume = volume,
                    url = chapterUrl,
                    uploadDate = uploadDate,
                    source = source,
                    scanlator = scanlator,
                    branch = scanlator,
                ),
            )
        }
        return chaptersBuilder.toList()
    }

    private suspend fun fetchChapterPage(hashId: String, page: Int): JSONObject {
        val url = apiUrlBuilder()
            .addPathSegment("manga")
            .addPathSegment(hashId)
            .addPathSegment("chapters")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", CHAPTER_PAGE_LIMIT.toString())
            .addQueryParameter("order[number]", "desc")
            .addQueryParameter("v", "0")
            .addQueryParameter("w", "0")
            .build()
        return readApiJson(url, "/title/$hashId").optJSONObject("result")
            ?: throw ParseException("Comix chapter page $page missing result", url.toString())
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterId = chapter.url.substringAfterLast("/").substringBefore("-")
        val url = apiUrlBuilder()
            .addPathSegment("chapters")
            .addPathSegment(chapterId)
            .addQueryParameter("v", "0")
            .addQueryParameter("w", "0")
            .build()
        val response = readApiJson(url, chapter.url)
        val pagesRoot = response.optJSONObject("result")?.optJSONObject("pages")
        val baseUrl = pagesRoot?.optString("baseUrl").orEmpty().trimEnd('/')
        val pages = pagesRoot?.optJSONArray("items")
            ?: response.optJSONObject("result")?.optJSONArray("pages")
            ?: JSONArray()
        val altDomains = pagesRoot?.optJSONArray("alt")
            ?.let { alt -> (0 until alt.length()).mapNotNull { alt.optString(it).nullIfEmpty() } }
            .orEmpty()
        val alt2 = pagesRoot?.optString("alt2")?.nullIfEmpty()
        val altNode = pagesRoot?.optString("alt_node")?.nullIfEmpty()
            ?: pagesRoot?.optString("node")?.nullIfEmpty()

        return (0 until pages.length()).map { i ->
            val item = pages.optJSONObject(i)
            val rawUrl = item?.getString("url") ?: pages.get(i).toString()
            val imageUrl = if (rawUrl.startsWith("http", ignoreCase = true) || baseUrl.isBlank()) {
                rawUrl
            } else {
                "$baseUrl/${rawUrl.trimStart('/')}"
            }
            val parsedUrl = imageUrl.toHttpUrlOrNull()
            val altHosts = parsedUrl?.host?.let { altHostsFor(it, i, altDomains, alt2, altNode) }.orEmpty()
            val fragment = if (altHosts.isEmpty()) PAGE_FRAGMENT else "$PAGE_FRAGMENT:${altHosts.joinToString(",")}"
            MangaPage(
                id = generateUid("$chapterId-$i"),
                url = "${imageUrl.substringBefore('#')}#$fragment",
                preview = null,
                source = source,
            )
        }
    }

    private fun altHostsFor(
        host: String,
        index: Int,
        altDomains: List<String>,
        alt2: String?,
        altNode: String?,
    ): List<String> {
        val label = host.substringBefore('.')
        val primaryDomain = host.substringAfter('.')
        val domains = listOfNotNull(
            primaryDomain,
            altDomains.getOrNull(index % altDomains.size.coerceAtLeast(1)),
            alt2,
        ).distinct()
        val labels = listOfNotNull(label, altNode).distinct()
        return labels.flatMap { l -> domains.map { "$l.$it" } }.filter { it != host }
    }

    private suspend fun readApiJson(url: HttpUrl, from: String): JSONObject {
        val (response, key) = callApi(url, from)
        val raw = if (response.header("x-enc") == ENCRYPTED_BODY_VERSION) {
            response.use { key.decrypt(it.body.bytes()) }
        } else {
            response.use { it.body.string() }
        }
        return runCatching { JSONObject(raw) }.getOrElse { e ->
            throw ParseException("Comix API returned invalid JSON", url.toString(), e)
        }
    }

    private suspend fun callApi(url: HttpUrl, from: String, retried: Boolean = false): Pair<Response, SiteKey> {
        val key = siteKeys.current()
        val signedUrl = url.newBuilder().addQueryParameter("_", key.sign(url)).build()
        val referer = if (from.startsWith("http")) from else "https://$domain/${from.removePrefix("/")}"
        val request = Request.Builder()
            .get()
            .url(signedUrl)
            .tag(MangaSource::class.java, source)
            .header("Accept", "application/json")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("X-Rt", "0")
            .header("Referer", referer)
            .build()

        val response = context.httpClient.newCall(request).await()
        if (response.isSuccessful) {
            siteKeys.noteBuild(response.header("x-build-id"))
            return response to key
        }

        val code = response.code
        val message = response.message
        val refusal = response.use { res ->
            if (res.body.contentType()?.subtype == "json") {
                runCatching { JSONObject(res.body.string()) }.getOrNull()
            } else {
                null
            }
        }
        val refusalError = refusal?.optString("error")?.nullIfEmpty()
        val refusalCode = refusal?.optString("code")?.nullIfEmpty()
        when {
            refusalError == CAPTCHA_REQUIRED -> {
                requestSiteCaptcha("https://$domain$WAF_CHALLENGE_PATH")
            }
            refusalCode in KEY_REFUSALS && !retried -> {
                siteKeys.onKeyRetired()
                return callApi(url, from, retried = true)
            }
            code == 502 && !retried -> {
                delay(BAD_GATEWAY_RETRY_DELAY)
                return callApi(url, from, retried = true)
            }
        }
        throw HttpStatusException(message, code, url.toString())
    }

    private suspend fun fetchSiteText(url: HttpUrl): String {
        val response = webClient.httpGet(url)
        if (response.request.url.encodedPath == WAF_CHALLENGE_PATH) {
            response.closeQuietly()
            requestSiteCaptcha(url.toString())
        }
        return response.use { it.body.string() }
    }

    private suspend fun readSecureKey(baseUrl: String, secureSource: String): SiteKey? {
        val stripped = EXPORT_TAIL_REGEX.replace(secureSource, "")
        val host = baseUrl.toHttpUrl().host
        val script = """
            (() => {
                'use strict';
                const findKey = () => {
                    for (const name of Object.getOwnPropertyNames(globalThis)) {
                        let holder;
                        try { holder = globalThis[name]; } catch (e) { continue; }
                        if (!holder || typeof holder !== 'object') continue;
                        const proto = Object.getPrototypeOf(holder);
                        if (proto !== null && proto !== Object.prototype) continue;
                        for (const key of Object.getOwnPropertyNames(holder)) {
                            let value;
                            try { value = holder[key]; } catch (e) { continue; }
                            if (!value || typeof value !== 'object' || typeof value.kid !== 'string' || typeof value.material !== 'function') continue;
                            const material = value.material();
                            if (material && material.length === 1088) return value.kid + ',' + Array.from(material).join(',');
                        }
                    }
                    return null;
                };
                const existing = findKey();
                if (existing) return existing;
                if (typeof globalThis.window === 'undefined') globalThis.window = globalThis;
                if (typeof globalThis.self === 'undefined') globalThis.self = globalThis;
                if (typeof globalThis.location === 'undefined') {
                    globalThis.location = { host: '$host', hostname: '$host', origin: '$baseUrl', href: '$baseUrl/', protocol: 'https:', pathname: '/' };
                }
                if (typeof globalThis.document === 'undefined') {
                    globalThis.document = { domain: '$host', location: globalThis.location, addEventListener() {}, removeEventListener() {}, querySelector() { return null; } };
                }
                if (typeof globalThis.addEventListener === 'undefined') globalThis.addEventListener = () => {};
                if (typeof globalThis.setTimeout === 'undefined') globalThis.setTimeout = () => 0;
                if (typeof globalThis.clearTimeout === 'undefined') globalThis.clearTimeout = () => {};
                if (typeof globalThis.setInterval === 'undefined') globalThis.setInterval = () => 0;
                if (typeof globalThis.clearInterval === 'undefined') globalThis.clearInterval = () => {};
                if (typeof globalThis.navigator === 'undefined' || !globalThis.navigator.appCodeName) {
                    Object.defineProperty(globalThis, 'navigator', { value: { appCodeName: 'Mozilla' }, configurable: true });
                }
                $stripped
                return findKey();
            })()
        """.trimIndent()

        val raw = context.evaluateJs(baseUrl, script, KEY_READ_TIMEOUT_MS)?.trim() ?: return null
        val unwrapped = if (raw.startsWith('"')) {
            (runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: raw).trim()
        } else {
            raw
        }
        if (unwrapped.isEmpty() || unwrapped == "null") return null
        val parts = unwrapped.split(',')
        if (parts.size != SiteKey.MATERIAL_SIZE + 1) return null
        val material = ByteArray(SiteKey.MATERIAL_SIZE) { i ->
            parts[i + 1].toIntOrNull()?.toByte() ?: return null
        }
        return SiteKey.of(parts[0], material)
    }

    private fun requestSiteCaptcha(url: String): Nothing {
        try {
            context.requestBrowserAction(this, url)
        } catch (e: UnsupportedOperationException) {
            throw ParseException(SITE_CAPTCHA_MESSAGE, url, e)
        }
    }

    private suspend fun resolveTagId(name: String): String? {
        for (type in arrayOf("genre", "tag")) {
            val ids = resolveTagIds(type, name)
            if (ids.isNotEmpty()) return ids.first()
        }
        return null
    }

    private suspend fun resolveTagIds(type: String, name: String): List<String> {
        val cacheKey = "$type\u0000${name.trim().lowercase(Locale.US)}"
        tagIdCache[cacheKey]?.let { return it }
        val url = apiUrlBuilder()
            .addPathSegments("tags/search")
            .addQueryParameter("type", type)
            .addQueryParameter("q", name.trim())
            .addQueryParameter("limit", "20")
            .build()
        val headers = Headers.headersOf(
            "Accept", "application/json",
            "X-Requested-With", "XMLHttpRequest",
            "Referer", "https://$domain/browse",
        )
        val hits = runCatchingCancellable {
            webClient.httpGet(url, headers).parseJson().optJSONArray("result")
        }.getOrNull()
        val ids = if (hits != null && hits.length() > 0) {
            val all = (0 until hits.length()).mapNotNull { hits.optJSONObject(it) }
            val exact = all.filter { it.optString("label").equals(name.trim(), ignoreCase = true) }
            exact.ifEmpty { all }.mapNotNull { it.optIntOrNull("id")?.toString() }
        } else {
            emptyList()
        }
        tagIdCache[cacheKey] = ids
        return ids
    }

    private fun parseMangaFromJson(json: JSONObject): Manga {
        val rawUrl = json.optString("url")
        val hashId = json.optString("hid")
            .ifBlank { json.optString("hash_id") }
            .ifBlank { extractHashId(rawUrl) }
        val title = json.getString("title")
        val description = json.optString("synopsis", "").nullIfEmpty()
        val poster = json.optJSONObject("poster")
        val coverUrl = poster?.optString("large", "")?.nullIfEmpty()
            ?: poster?.optString("medium", "")?.nullIfEmpty()
            ?: poster?.optString("small", "")?.nullIfEmpty()
        val status = json.optString("status", "")
        val rating = json.optDouble("ratedAvg", Double.NaN)
            .takeUnless { it.isNaN() }
            ?: json.optDouble("rated_avg", 0.0)

        val state = when (status) {
            "finished" -> MangaState.FINISHED
            "releasing" -> MangaState.ONGOING
            "on_hiatus" -> MangaState.PAUSED
            "discontinued" -> MangaState.ABANDONED
            "not_yet_released" -> MangaState.UPCOMING
            else -> null
        }

        return Manga(
            id = generateUid(hashId),
            url = "/title/$hashId",
            publicUrl = "https://$domain/title/$hashId",
            coverUrl = coverUrl?.toAbsoluteUrl(domain),
            title = title,
            altTitles = parseAltTitles(json),
            description = description,
            rating = if (rating > 0) (rating / 10.0).toFloat() else RATING_UNKNOWN,
            tags = parseTerms(json),
            authors = parseAuthors(json),
            state = state,
            source = source,
            contentRating = parseContentRating(json),
        )
    }

    private fun parseContentRating(json: JSONObject): ContentRating {
        val rating = json.optString("contentRating")
            .ifBlank { json.optString("content_rating") }
            .lowercase(Locale.ROOT)
        return when (rating) {
            "suggestive", "erotica" -> ContentRating.SUGGESTIVE
            "pornographic" -> ContentRating.ADULT
            else -> ContentRating.SAFE
        }
    }

    private fun parseTerms(json: JSONObject): Set<MangaTag> {
        val tags = LinkedHashSet<MangaTag>()
        for (key in TERM_KEYS) {
            val array = json.optJSONArray(key) ?: continue
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val title = item.optString("title").nullIfEmpty()
                    ?: item.optString("name").nullIfEmpty()
                    ?: continue
                val id = item.optIntOrNull("id")?.toString() ?: title
                tags.add(MangaTag(key = id, title = title, source = source))
            }
        }
        return tags
    }

    private fun parseAltTitles(json: JSONObject): Set<String> {
        val titles = json.optJSONArray("altTitles") ?: json.optJSONArray("alt_titles") ?: return emptySet()
        return (0 until titles.length()).mapNotNullTo(LinkedHashSet()) { i ->
            titles.optString(i).trim().nullIfEmpty()
        }
    }

    private fun parseAuthors(json: JSONObject): Set<String> {
        val result = LinkedHashSet<String>()
        for (key in arrayOf("authors", "author", "artists")) {
            val array = json.optJSONArray(key) ?: continue
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optString("title").nullIfEmpty() ?: item.optString("name").nullIfEmpty()
                if (name != null) result.add(name)
            }
        }
        return result
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val fragment = original.url.fragment
        val isPageImage = fragment == PAGE_FRAGMENT || fragment?.startsWith("$PAGE_FRAGMENT:") == true
        val request = if (isPageImage) {
            original.newBuilder().removeHeader("Referer").removeHeader("Origin").build()
        } else {
            original
        }
        val altHosts = fragment?.substringAfter("$PAGE_FRAGMENT:", "")
            ?.split(',')?.filter { it.isNotBlank() }
            .orEmpty()
        return if (isPageImage && altHosts.isNotEmpty()) {
            retryOnAltHosts(chain, request, altHosts)
        } else {
            chain.proceed(request)
        }
    }

    private fun retryOnAltHosts(chain: Interceptor.Chain, request: Request, altHosts: List<String>): Response {
        var failed: Response? = null
        var error: IOException? = null
        val urls = listOf(request.url) + altHosts.mapIndexed { i, host ->
            request.url.newBuilder()
                .host(host)
                .setQueryParameter("r", (i + 1).toString())
                .build()
        }
        for (url in urls) {
            failed?.closeQuietly()
            failed = null
            try {
                val response = chain.proceed(request.newBuilder().url(url).build())
                if (response.isSuccessful) return response
                failed = response
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                error = e
            }
        }
        return failed ?: throw error!!
    }

    private fun parseRelativeDate(date: String?): Long {
        if (date.isNullOrBlank()) return 0L
        val match = RELATIVE_DATE_REGEX.find(date.trim().lowercase(Locale.ROOT).removeSuffix(" ago")) ?: return 0L
        val (amountStr, unit) = match.destructured
        val amount = amountStr.toIntOrNull() ?: return 0L
        val calendar = Calendar.getInstance()
        when (unit) {
            "s", "sec", "secs" -> calendar.add(Calendar.SECOND, -amount)
            "m", "min", "mins" -> calendar.add(Calendar.MINUTE, -amount)
            "h", "hr", "hrs" -> calendar.add(Calendar.HOUR_OF_DAY, -amount)
            "d", "day", "days" -> calendar.add(Calendar.DAY_OF_YEAR, -amount)
            "w", "week", "weeks" -> calendar.add(Calendar.WEEK_OF_YEAR, -amount)
            "mo", "mos", "month", "months" -> calendar.add(Calendar.MONTH, -amount)
            "y", "yr", "yrs", "year", "years" -> calendar.add(Calendar.YEAR, -amount)
        }
        return calendar.timeInMillis
    }

    private fun JSONObject.optIntOrNull(key: String): Int? = if (has(key) && !isNull(key)) optInt(key) else null

    private fun JSONObject.optLongOrNull(key: String): Long? = if (has(key) && !isNull(key)) optLong(key) else null

    private fun Float.toChapterUrlPart(): String = if (this % 1f == 0f) {
        toInt().toString()
    } else {
        toString().trimEnd('0').trimEnd('.')
    }

    private class SiteKeys(
        private val baseUrl: () -> String,
        private val fetchText: suspend (HttpUrl) -> String,
        private val readSecureKey: suspend (baseUrl: String, secureSource: String) -> SiteKey?,
    ) {
        private val mutex = Mutex()
        private var cached: Key? = null
        private var retryAt: TimeMark? = null
        private var rereadFor: String? = null

        suspend fun current(): SiteKey = mutex.withLock {
            val homeUrl = baseUrl().toHttpUrl()
            cached?.takeIf { it.host == homeUrl.host }?.let { return@withLock it.siteKey }
            if (retryAt?.hasNotPassedNow() == true) {
                throw ParseException(KEY_ERROR, homeUrl.toString())
            }
            val key = extract(homeUrl)
            if (key == null) {
                retryAt = TimeSource.Monotonic.markNow() + READ_RETRY
                throw ParseException(KEY_ERROR, homeUrl.toString())
            }
            cached = key
            key.siteKey
        }

        suspend fun onKeyRetired() {
            mutex.withLock { cached = null }
        }

        suspend fun noteBuild(buildId: String?) {
            if (buildId == null) return
            mutex.withLock {
                val ours = cached?.build ?: return
                if (buildId != rereadFor && isNewerBuild(buildId, ours)) {
                    rereadFor = buildId
                    cached = null
                }
            }
        }

        private suspend fun extract(homeUrl: HttpUrl): Key? {
            val homeHtml = fetchText(homeUrl)
            val mainPath = MAIN_SCRIPT_REGEX.find(homeHtml)?.groupValues?.get(1) ?: return null
            val mainUrl = homeUrl.resolve(mainPath) ?: return null
            val build = BUILD_ID_REGEX.find(mainUrl.pathSegments.last())?.groupValues?.get(1) ?: return null
            val secureName = SECURE_IMPORT_REGEX.find(fetchText(mainUrl))?.groupValues?.get(1) ?: return null
            val secureUrl = mainUrl.resolve(secureName) ?: return null
            val siteKey = readSecureKey(homeUrl.toString(), fetchText(secureUrl)) ?: return null
            return Key(siteKey, build, homeUrl.host)
        }

        private class Key(val siteKey: SiteKey, val build: String, val host: String)

        private companion object {
            private val MAIN_SCRIPT_REGEX = Regex("""<script[^>]+src=["']([^"']*?/dist/main-[^"']+)["']""")
            private val SECURE_IMPORT_REGEX = Regex("""\./(secure-[\w-]+\.js)""")
            private val BUILD_ID_REGEX = Regex("""^main-([a-z0-9]+)-""")
            private const val KEY_ERROR = "Couldn't read the Comix site key, try again later"
            private val READ_RETRY = 1.minutes

            private fun isNewerBuild(theirs: String, ours: String): Boolean {
                val theirNumber = theirs.toLongOrNull(36) ?: return false
                val ourNumber = ours.toLongOrNull(36) ?: return false
                return theirNumber > ourNumber
            }
        }
    }

    private class SiteKey private constructor(
        private val id: String,
        private val inner: IntArray,
        private val outer: IntArray,
        private val mask: ByteArray,
    ) {
        fun sign(url: HttpUrl): String {
            val payload = (SIGNED_PREFIX + canonical(url)).toByteArray(StandardCharsets.UTF_8)
            val digest = compress(outer, compress(inner, payload))
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.copyOf(12))
            return "$id~$encoded"
        }

        fun decrypt(data: ByteArray): String {
            require(data.size >= 2) { "Encrypted response is too short" }
            val start = ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)
            val rotation = start % MASK_SIZE
            val deflated = ByteArray(data.size - 2) { i ->
                (data[i + 2].toInt() xor mask[(rotation + i) % MASK_SIZE].toInt()).toByte()
            }
            return deflated.inflateRaw()
        }

        companion object {
            private const val MASK_SIZE = 1024
            const val MATERIAL_SIZE = 64 + MASK_SIZE
            private const val SIGNED_PREFIX = "z|"

            fun of(id: String, material: ByteArray): SiteKey {
                val words = { from: Int -> IntArray(8) { material.readIntBigEndian(from + it * 4) } }
                return SiteKey(id, words(0), words(32), material.copyOfRange(64, 64 + MASK_SIZE))
            }

            private fun ByteArray.readIntBigEndian(offset: Int): Int =
                ((this[offset].toInt() and 0xFF) shl 24) or
                    ((this[offset + 1].toInt() and 0xFF) shl 16) or
                    ((this[offset + 2].toInt() and 0xFF) shl 8) or
                    (this[offset + 3].toInt() and 0xFF)

            private fun ByteArray.inflateRaw(): String {
                val inflater = Inflater(true)
                return try {
                    InflaterInputStream(ByteArrayInputStream(this), inflater).use { input ->
                        input.readBytes().toString(StandardCharsets.UTF_8)
                    }
                } finally {
                    inflater.end()
                }
            }

            private fun canonical(url: HttpUrl): String {
                val path = url.encodedPath.removePrefix("/api/v1")
                val indexes = HashMap<String, Int>()
                val params = (0 until url.querySize)
                    .filter { url.queryParameterName(it) != "_" }
                    .map { i ->
                        val name = url.queryParameterName(i)
                        val value = url.queryParameterValue(i).orEmpty()
                        val base = name.substringBefore('[')
                        if (name.endsWith("[]")) {
                            val index = indexes.getOrDefault(base, 0)
                            indexes[base] = index + 1
                            Param(base, "", index, "$base[$index]=$value")
                        } else {
                            Param(base, name.removePrefix(base), 0, "$name=$value")
                        }
                    }
                    .sortedWith(compareBy(Param::base, Param::nested, Param::index))
                if (params.isEmpty()) return path
                return path + "?" + params.joinToString("&") { it.text }
            }

            private class Param(val base: String, val nested: String, val index: Int, val text: String)

            private fun compress(iv: IntArray, message: ByteArray): ByteArray {
                val blocks = (message.size + 8) / 64 + 1
                val padded = message.copyOf(blocks * 64)
                padded[message.size] = 0x80.toByte()
                val bitLength = (message.size.toLong() + 64) * 8
                for (i in 0 until 8) {
                    padded[padded.size - 1 - i] = (bitLength ushr (8 * i)).toByte()
                }

                val h = iv.copyOf()
                val w = IntArray(64)
                for (block in 0 until blocks) {
                    val offset = block * 64
                    for (i in 0 until 16) {
                        w[i] = padded.readIntBigEndian(offset + i * 4)
                    }
                    for (i in 16 until 64) {
                        val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                        val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                        w[i] = w[i - 16] + s0 + w[i - 7] + s1
                    }

                    var a = h[0]
                    var b = h[1]
                    var c = h[2]
                    var d = h[3]
                    var e = h[4]
                    var f = h[5]
                    var g = h[6]
                    var hh = h[7]
                    for (i in 0 until 64) {
                        val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                        val t1 = hh + s1 + ((e and f) xor (e.inv() and g)) + K[i] + w[i]
                        val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                        val t2 = s0 + ((a and b) xor (a and c) xor (b and c))
                        hh = g
                        g = f
                        f = e
                        e = d + t1
                        d = c
                        c = b
                        b = a
                        a = t1 + t2
                    }
                    h[0] += a
                    h[1] += b
                    h[2] += c
                    h[3] += d
                    h[4] += e
                    h[5] += f
                    h[6] += g
                    h[7] += hh
                }

                return ByteArray(32) { (h[it / 4] ushr (24 - 8 * (it % 4))).toByte() }
            }

            private val K = longArrayOf(
                0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
                0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
                0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
                0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
                0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
                0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
                0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
                0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
            ).let { k -> IntArray(k.size) { k[it].toInt() } }
        }
    }

    private companion object {
        private const val BROWSE_PAGE_LIMIT = 28
        private const val CHAPTER_PAGE_LIMIT = 100
        private const val ENCRYPTED_BODY_VERSION = "3"
        private const val CAPTCHA_REQUIRED = "captcha_required"
        private val KEY_REFUSALS = setOf("key_retired", "invalid_token")
        private const val WAF_CHALLENGE_PATH = "/@waf/challenge"
        private val BAD_GATEWAY_RETRY_DELAY = 5.seconds
        private const val KEY_READ_TIMEOUT_MS = 20000L
        private const val SITE_CAPTCHA_MESSAGE =
            "Comix wants you to solve its captcha. Open the site in the browser, solve it and try again."
        private val EXPORT_TAIL_REGEX = Regex("""export\s*\{[^}]*\}\s*;?\s*$""")

        private val TERM_KEYS = arrayOf("genres", "genre", "tags", "theme", "demographics", "demographic", "formats")
        private const val PAGE_FRAGMENT = "comix-page"
        private const val SECONDS_TIMESTAMP_LIMIT = 10_000_000_000L
        private val RELATIVE_DATE_REGEX =
            Regex("""^(\d+)\s*(s|m|h|d|w|mo|mos|y|yr|yrs|min|mins|sec|secs|hr|hrs|day|days|week|weeks|month|months|year|years)$""")
    }
}
