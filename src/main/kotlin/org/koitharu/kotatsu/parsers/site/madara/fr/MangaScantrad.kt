package org.koitharu.kotatsu.parsers.site.madara.fr

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import org.koitharu.kotatsu.parsers.util.*

@MangaSourceParser("MANGA_SCANTRAD", "MangaScantrad", "fr")
internal class MangaScantrad(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.MANGA_SCANTRAD, "manga-scantrad.com") {
	override val datePattern = "d MMMM yyyy"

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val fullUrl = chapter.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(fullUrl).parseHtml()
		if (doc.getElementById("chapter-protector-data") != null) {
			return super.getPages(chapter)
		}
		if (doc.selectFirst(selectRequiredLogin) != null) {
			throw AuthRequiredException(source)
		}
		val root = doc.body().selectFirst(selectBodyPage) ?: throw ParseException(
			"No image found, try to log in",
			fullUrl,
		)
		return root.select(selectPage).flatMap { div ->
			div.selectOrThrow("img").map { img ->
				val url = (img.attrAsAbsoluteUrlOrNull("data-mst-reader-src") ?: img.requireSrc())
					.toRelativeUrl(domain)
				MangaPage(
					id = generateUid(url),
					url = url,
					preview = null,
					source = source,
				)
			}
		}
	}
}
