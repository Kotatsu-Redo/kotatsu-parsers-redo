package org.koitharu.kotatsu.parsers.site.madara.th

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import org.koitharu.kotatsu.parsers.util.*
import java.text.SimpleDateFormat

@MangaSourceParser("BKKMANGA", "Bkkmanga", "th")
internal class Bkkmanga(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.BKKMANGA, "bkkmanga.com", 10) {

	override val withoutAjax = true
	override val datePattern = "yyyy-MM-dd"

	// The site has no rating sort (`m_orderby=rating` returns an empty list)
	override val availableSortOrders: Set<SortOrder> = setOf(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.RELEVANCE,
	)

	/**
	 * The chapters here are only returned by `/ajax/chapters/?t=1`,
	 * without `t` the site answers with an empty body.
	 */
	override suspend fun loadChapters(mangaUrl: String, document: Document): List<MangaChapter> {
		val url = mangaUrl.toAbsoluteUrl(domain).removeSuffix('/') + "/ajax/chapters/?t=1"
		val doc = webClient.httpPost(url, emptyMap()).parseHtml()
		val dateFormat = SimpleDateFormat(datePattern, sourceLocale)
		return doc.select(selectChapter).mapChapters(reversed = true) { i, li ->
			val a = li.selectFirstOrThrow("a")
			val href = a.attrAsRelativeUrl("href")
			val name = a.selectFirst("p")?.text() ?: a.ownText()
			MangaChapter(
				id = generateUid(href),
				title = name,
				number = parseChapterNumber(name) ?: (i + 1f),
				volume = parseVolume(li),
				url = href + stylePage,
				uploadDate = parseChapterDate(dateFormat, li.selectFirst(selectDate)?.text()),
				source = source,
				scanlator = null,
				branch = null,
			)
		}
	}

	// There is no /favicon.ico on the site, only the logo from the uploads folder
	override suspend fun getFavicons(): Favicons = Favicons(
		favicons = listOf(Favicon("https://$domain/wp-content/uploads/2026/07/logo.webp", 0, null)),
		referer = "https://$domain",
	)

	// Chapter titles look like "ตอนที่ 46 ศิลานักปราชญ์ และตำแหน่งของมัน"
	private fun parseChapterNumber(title: String): Float? =
		chapterNumberRegex.find(title.toAsciiDigits())?.groupValues?.get(1)?.toFloatOrNull()

	// Chapters are grouped by volumes: li.parent.has-child > a.has-child ("เล่ม11")
	private fun parseVolume(li: Element): Int {
		val group = li.parents().firstOrNull { it.hasClass("has-child") } ?: return 0
		val text = group.selectFirst("a.has-child")?.text() ?: return 0
		return numberRegex.find(text.toAsciiDigits())?.groupValues?.get(1)?.toIntOrNull() ?: 0
	}

	private fun String.toAsciiDigits(): String = map { c ->
		if (c in '๐'..'๙') '0' + (c - '๐') else c
	}.joinToString("")

	companion object {

		private val chapterNumberRegex = Regex("ตอนที่\\s*([0-9]+(?:\\.[0-9]+)?)")
		private val numberRegex = Regex("([0-9]+(?:\\.[0-9]+)?)")
	}
}
