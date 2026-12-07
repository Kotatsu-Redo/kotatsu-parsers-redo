package org.koitharu.kotatsu.parsers.site.heancms.en

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.heancms.HeanCms
import org.koitharu.kotatsu.parsers.util.LinkResolver
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.json.asTypedList
import org.koitharu.kotatsu.parsers.util.json.mapJSONToSet
import org.koitharu.kotatsu.parsers.util.json.unescapeJson
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseSafe
import org.koitharu.kotatsu.parsers.util.requireSrc
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.toTitleCase
import org.koitharu.kotatsu.parsers.util.urlEncoded
import java.text.SimpleDateFormat
import java.util.*

@MangaSourceParser("LUACOMIC_COM", "Lua Comic", "en")
internal class LuaScans(context: MangaLoaderContext) :
    HeanCms(context, MangaParserSource.LUACOMIC_COM, "luacomic.org") {

    override val datePattern = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header("Referer") != null && request.header("Origin") != null) {
            return chain.proceed(request)
        }
        val newRequest = request.newBuilder().apply {
            if (request.header("Referer") == null) {
                header("Referer", "https://$domain/")
            }
            if (request.header("Origin") == null) {
                header("Origin", "https://$domain")
            }
        }.build()
        return chain.proceed(newRequest)
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val fullUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(fullUrl).parseHtml()
        return doc.select("img[data-comic-page]").map { img ->
            val url = img.requireSrc()
            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }

    override suspend fun getFilterOptions(): MangaListFilterOptions = MangaListFilterOptions(
        availableTags = fetchAvailableTags(),
        availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED, MangaState.ABANDONED),
    )

    private suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://$domain/series").parseHtml()
        val regex = Regex("\"tags\\\\?\":\\s*\\[(.+?)]\\s*[},]")
        val tags = doc.select("script").joinToString("") { it.html() }
            .let { fullHtml ->
                regex.find(fullHtml)?.groupValues?.getOrNull(1)
            }
            ?.unescapeJson()
            ?.replace(Regex(""""]\)\s*self\.__next_f\.push\(\[\d+,"""), "")
            ?.let { "[$it]" }
            ?: return emptySet()

        return JSONArray(tags).mapJSONToSet {
            MangaTag(
                key = it.getInt("id").toString(),
                title = it.getString("name").toTitleCase(sourceLocale),
                source = source,
            )
        }
    }

    /**
     * Links resolved by the library carry the public series path instead of the numeric id,
     * so the series has to be looked up from its slug before the chapters can be requested.
     */
    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val slug = link.pathSegments.getOrNull(1) ?: return null
        val manga = getListPage(1, SortOrder.UPDATED, MangaListFilter(query = slug))
            .firstOrNull {
                it.publicUrl.toHttpUrlOrNull()?.encodedPath == link.encodedPath ||
                    it.publicUrl.endsWith("/series/$slug")
            }
            ?: return null
        return getDetails(manga)
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val seriesId = manga.url.toLongOrNull() ?: findSeriesIdBySlug(manga)
        val url = reqUrl(seriesId)
        val response = webClient.httpGet(url).parseJson()
        val data = response.getJSONArray("data").asTypedList<JSONObject>()
        val dateFormat = SimpleDateFormat(datePattern, Locale.ENGLISH).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return manga.copy(
            chapters = data.mapChapters(reversed = true) { i, it ->
                val chapterUrl = "/series/${it.getJSONObject("series").getString("series_slug")}/${it.getString("chapter_slug")}"
                MangaChapter(
                    id = generateUid(it.getLong("id")),
                    title = it.getString("chapter_name"),
                    number = i + 1f,
                    volume = 0,
                    url = chapterUrl,
                    scanlator = null,
                    uploadDate = dateFormat.parseSafe(it.getString("created_at")),
                    branch = null,
                    source = source,
                )
            },
        )
    }

    /**
     * Links resolved by the library carry the public series path instead of the numeric id,
     * so the id has to be looked up before the chapters can be requested.
     */
    private suspend fun findSeriesIdBySlug(manga: Manga): Long {
        val slug = manga.publicUrl.toHttpUrlOrNull()?.pathSegments?.getOrNull(1)
            ?: manga.url.split('/').filter { it.isNotBlank() }
                .let { parts -> parts.getOrNull(parts.indexOf("series") + 1) }
        if (!slug.isNullOrBlank()) {
            val url = "https://$apiPath/query?query_string=${slug.urlEncoded()}" +
                "&series_type=Comic&perPage=20&page=1"
            val data = webClient.httpGet(url).parseJson().getJSONArray("data")
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                if (item.getString("series_slug") == slug) {
                    return item.getLong("id")
                }
            }
        }
        return manga.id
    }
}
