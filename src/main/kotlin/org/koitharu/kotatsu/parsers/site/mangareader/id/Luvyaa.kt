package org.koitharu.kotatsu.parsers.site.mangareader.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.mangareader.MangaReaderParser
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import java.util.Base64
import kotlin.experimental.xor

@MangaSourceParser("LUVYAA", "Luvyaa", "id", ContentType.HENTAI)
internal class Luvyaar(context: MangaLoaderContext) :
	MangaReaderParser(context, MangaParserSource.LUVYAA, "v6.luvyaa.co", pageSize = 20, searchPageSize = 10) {

	override val datePattern = "dd/MM/yyyy"

	override val filterCapabilities: MangaListFilterCapabilities
		get() = super.filterCapabilities.copy(
			isTagsExclusionSupported = false,
		)

	private val lockedUrlsRegex = Regex("""lockedUrls\s*=\s*\[([^\]]*)]""")

	override suspend fun parseInfo(docs: Document, manga: Manga, chapters: List<MangaChapter>): Manga {
		val base = "https://$domain/".toHttpUrl()
		val lockedPaths = lockedUrlsRegex.find(docs.html())?.groupValues?.get(1)
			?.split(",")
			?.mapNotNull { raw ->
				val url = raw.trim()
					.removeSurrounding("'")
					.removeSurrounding("\"")
					.replace("\\/", "/")
				if (url.isEmpty()) null else base.resolve(url)?.encodedPath?.trimEnd('/')
			}
			?.toSet()
			.orEmpty()
		val marked = chapters.map {
			if (it.url.trimEnd('/') in lockedPaths) {
				it.copy(title = "🔒 " + (it.title ?: "Chapter ${it.number.toInt()}"))
			} else {
				it
			}
		}
		return super.parseInfo(docs, manga, marked)
	}

	// Daftar gambar dienkripsi di atribut data-p (isi) dan data-s (kunci) pada #lv-rc
	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val chapterUrl = chapter.url.toAbsoluteUrl(domain)
		val docs = webClient.httpGet(chapterUrl).parseHtml()
		val reader = docs.selectFirst("#lv-rc")
			?: throw ParseException("Gambar tidak ditemukan. Chapter Early Access hanya untuk member Premium.", chapterUrl)
		val json = JSONObject(decrypt(reader.attr("data-p"), reader.attr("data-s")))
		val images = json.getJSONArray("sources")
			.getJSONObject(0)
			.getJSONArray("images")
		return List(images.length()) { i ->
			val url = images.getString(i)
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	private fun decrypt(payload: String, key: String): String {
		val data = decodeReversed(payload)
		val keyBytes = decodeReversed(key)
		for (i in data.indices) {
			data[i] = data[i] xor keyBytes[i % keyBytes.size] xor ((i % 256) * 31).toByte()
		}
		return data.decodeToString()
	}

	private fun decodeReversed(value: String): ByteArray = Base64.getMimeDecoder().decode(value.reversed())
}
