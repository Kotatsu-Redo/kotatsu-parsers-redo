package org.koitharu.kotatsu.parsers.site.mangareader.es

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.mangareader.MangaReaderParser

@MangaSourceParser("UCHUUJINMANGAS", "Uchuujin Mangas", "es")
internal class UchuujinMangas(context: MangaLoaderContext) :
	MangaReaderParser(context, MangaParserSource.UCHUUJINMANGAS, "uchuujinmangas.com", pageSize = 20, searchPageSize = 10) {
	override val datePattern = "d 'de' MMMM 'de' yyyy"
}
