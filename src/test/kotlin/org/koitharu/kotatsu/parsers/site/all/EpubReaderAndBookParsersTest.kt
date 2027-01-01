package org.koitharu.kotatsu.parsers.site.all

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.site.en.NovelArchiveParser
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class EpubReaderAndBookParsersTest {

	@Test
	fun epubReaderParsesSpineTocMetadataAndInlinesImages() {
		val epubBytes = buildSampleEpub()
		val epub = EpubReader.parse(epubBytes, "https://example.org/book.epub")
		assertEquals("Sample Book", epub.title)
		assertEquals(listOf("Jane Doe"), epub.authors)
		assertEquals("A short description.", epub.description)
		assertEquals(2, epub.chapters.size)
		assertEquals("Prologue", epub.chapters[0].title)
		assertEquals("Chapter One", epub.chapters[1].title)

		val html = epub.renderChapterHtml(epub.chapters[1].path, MangaLoaderContextMock)!!
		val doc = Jsoup.parseBodyFragment(html)
		assertTrue(doc.text().contains("Hello chapter one"))
		val imgSrc = doc.selectFirst("img")!!.attr("src")
		assertTrue(imgSrc.startsWith("data:image/png;base64,"), "Expected inlined PNG data URI, got $imgSrc")
	}

	@Test
	fun epubReaderUnwrapsNestedZipContainingEpub() {
		val innerEpub = buildSampleEpub()
		val outerZip = ByteArrayOutputStream().use { baos ->
			ZipOutputStream(baos).use { zos ->
				zos.putNextEntry(ZipEntry("book.epub"))
				zos.write(innerEpub)
				zos.closeEntry()
			}
			baos.toByteArray()
		}
		val epub = EpubReader.parse(outerZip, "https://example.org/book.zip")
		assertEquals("Sample Book", epub.title)
		assertEquals(2, epub.chapters.size)
	}

	@Test
	fun epubReaderFindsNestedEpubAfterOtherEntries() {
		val innerEpub = buildSampleEpub()
		val outerZip = ByteArrayOutputStream().use { baos ->
			ZipOutputStream(baos).use { zos ->
				// a small image comes first: it must not hide the wrapped book that follows
				zos.putNextEntry(ZipEntry("cover.jpg"))
				zos.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
				zos.closeEntry()
				zos.putNextEntry(ZipEntry("book.epub"))
				zos.write(innerEpub)
				zos.closeEntry()
			}
			baos.toByteArray()
		}
		val epub = EpubReader.parse(outerZip, "https://example.org/book.zip")
		assertEquals("Sample Book", epub.title)
		assertEquals(2, epub.chapters.size)
	}

	@Test
	fun epubReaderSkipsNonLinearSpineItems() {
		val epub = EpubReader.parse(
			buildSampleEpub(
				extraManifest = """<item id="notes" href="Text/notes.xhtml" media-type="application/xhtml+xml"/>""",
				extraSpine = """<itemref idref="notes" linear="no"/>""",
				extraEntries = mapOf(
					"OEBPS/Text/notes.xhtml" to "<html><body><p>Translator notes.</p></body></html>".toByteArray(),
				),
			),
			"https://example.org/book.epub",
		)
		assertEquals(listOf("Prologue", "Chapter One"), epub.chapters.map { it.title })
	}

	@Test
	fun epubReaderRejectsArchivesWithTooMuchText() {
		val chunk = ByteArray(4 * 1024 * 1024) { 'a'.code.toByte() }
		val bytes = ByteArrayOutputStream().use { baos ->
			ZipOutputStream(baos).use { zos ->
				// 17 x 4 MiB is over the 64 MiB budget for text entries
				repeat(17) { index ->
					zos.putNextEntry(ZipEntry("OEBPS/Text/big$index.xhtml"))
					zos.write(chunk)
					zos.closeEntry()
				}
			}
			baos.toByteArray()
		}
		assertThrows(ParseException::class.java) {
			EpubReader.parse(bytes, "https://example.org/huge.epub")
		}
	}

	@Test
	fun weLibSkipsLazyLoadPlaceholdersAndReadsDataSrcCover() {
		val parser = WeLibParser(MangaLoaderContextMock)
		val html = """
			<div class="book-list">
				<div class="book-card border-b">
					<a href="/md5/7cdffc57a98d34c7f0b96af8ece5592a">
						<img src="data:image/gif;base64,R0lGODlhAQABAAAAACw="
							data-src="https://img.y-cdn-y.com/covers/proxy?url=lazy"
							data-title="Children of Dune" data-author="Frank Herbert" />
					</a>
					<div>
						<a href="/md5/7cdffc57a98d34c7f0b96af8ece5592a"><h2>Children of Dune</h2></a>
						<div class="overflow-x-auto"><span class="font-semibold text-sm uppercase">epub</span></div>
					</div>
				</div>
			</div>
		""".trimIndent()
		val cards = parser.parseBookCards(html, "https://welib.gl/popular?interval=24h&offset=0&limit=25", requireEpub = true)
		assertEquals(1, cards.size)
		assertEquals("https://img.y-cdn-y.com/covers/proxy?url=lazy", cards[0].coverUrl)
	}

	@Test
	fun annasArchiveParsesVisibleAndCommentedSearchCards() {
		val parser = AnnasArchiveParser(MangaLoaderContextMock)
		val html = """
			<div class="results">
				<div class="card">
					<a href="/md5/0123456789abcdef0123456789abcdef">
						<img src="/covers/first.jpg"/>
						<h3>First Book</h3>
					</a>
					<div class="italic">Author One</div>
				</div>
				<!--
				<div class="card">
					<a href="/md5/fedcba9876543210fedcba9876543210">
						<h3>Second Commented Book</h3>
					</a>
					<div class="italic">Author Two</div>
				</div>
				-->
			</div>
		""".trimIndent()

		val results = parser.parseSearchResults(html, "https://annas-archive.gl/search?q=test&ext=epub")
		assertEquals(2, results.size)
		assertEquals("First Book", results[0].title)
		assertEquals("/md5/0123456789abcdef0123456789abcdef", results[0].url)
		assertEquals(setOf("Author One"), results[0].authors)
		assertEquals("Second Commented Book", results[1].title)
		assertEquals("/md5/fedcba9876543210fedcba9876543210", results[1].url)
		assertEquals(ContentType.BOOK, MangaParserSource.ANNAS_ARCHIVE.contentType)
	}

	@Test
	fun annasArchiveRewritesBrokenZLibCoversAndParsesListLayout() {
		val parser = AnnasArchiveParser(MangaLoaderContextMock)
		val html = """
			<div class="js-aarecord-list-outer">
				<div class="flex pt-3 pb-3 border-b">
					<a href="/md5/362b0ca3fd8beea4c3b6f9272295da7b" class="custom-a">
						<img src="https://covers.z-lib.gd/covers400/collections/userbooks/abc.jpg" alt=""/>
					</a>
					<div class="max-w-full">
						<a href="/md5/362b0ca3fd8beea4c3b6f9272295da7b" class="js-vim-focus font-semibold text-lg">The Great Book</a>
						<a href="/search?q=Ada+Lovelace"><span class="icon-[mdi--user-edit]"></span> Ada Lovelace</a>
					</div>
				</div>
			</div>
		""".trimIndent()
		val results = parser.parseSearchResults(html, "https://annas-archive.gl/search?q=a&ext=epub")
		assertEquals(1, results.size)
		assertEquals("The Great Book", results[0].title)
		assertEquals(setOf("Ada Lovelace"), results[0].authors)
		assertEquals(
			"https://s3proxy-alp2-covers.cdn-zlib.sk/covers400/collections/userbooks/abc.jpg",
			results[0].coverUrl,
		)
	}

	@Test
	fun weLibParsesPopularAndSearchBookCardsAndFiltersEpub() {
		val parser = WeLibParser(MangaLoaderContextMock)
		val html = """
			<div class="book-list">
				<div class="book-card border-b">
					<a href="/md5/7cdffc57a98d34c7f0b96af8ece5592a">
						<img src="https://img.y-cdn-y.com/covers/proxy?url=abc&amp;md5=7cdffc57a98d34c7f0b96af8ece5592a"
							data-title="Children of Dune" data-author="Frank Herbert" />
					</a>
					<div>
						<a href="/md5/7cdffc57a98d34c7f0b96af8ece5592a"><h2>Children of Dune</h2></a>
						<p><a href="/search?q=Frank%20Herbert">Frank Herbert</a></p>
						<span title="4.0 / 5">4.0</span>
						<p class="line-clamp-2">The desert planet of Arrakis.<button class="read-more-btn">Read more…</button></p>
						<div class="overflow-x-auto"><span class="font-semibold text-sm uppercase">epub · PDF</span></div>
					</div>
				</div>
				<div class="book-card border-b">
					<a href="/md5/b915e7c337fe32e5ea2cfdbf8bfb27b0">
						<img src="https://img.y-cdn-y.com/covers/proxy?url=def" data-title="PDF Only Book" data-author="Some Author" />
					</a>
					<div>
						<a href="/md5/b915e7c337fe32e5ea2cfdbf8bfb27b0"><h2>PDF Only Book</h2></a>
						<div class="overflow-x-auto"><span class="font-semibold text-sm uppercase">pdf</span></div>
					</div>
				</div>
			</div>
		""".trimIndent()

		val epubOnly = parser.parseBookCards(html, "https://welib.gl/popular?interval=24h&offset=0&limit=25", requireEpub = true)
		assertEquals(1, epubOnly.size)
		assertEquals("Children of Dune", epubOnly[0].title)
		assertEquals("/md5/7cdffc57a98d34c7f0b96af8ece5592a", epubOnly[0].url)
		assertEquals(setOf("Frank Herbert"), epubOnly[0].authors)
		assertEquals(0.8f, epubOnly[0].rating)
		assertEquals("The desert planet of Arrakis.", epubOnly[0].description)
		assertEquals(ContentType.BOOK, MangaParserSource.WELIB.contentType)

		val allCards = parser.parseBookCards(html, "https://welib.gl/search?q=dune&ext=epub", requireEpub = false)
		assertEquals(2, allCards.size)
		assertEquals("PDF Only Book", allCards[1].title)
		assertEquals(setOf("Some Author"), allCards[1].authors)
	}

	@Test
	fun libraryGenesisStreamsLargeEpubFastWithEarlyStop() = runTest {
		val parser = LibraryGenesisParser(MangaLoaderContextMock)
		val stub = Manga(
			id = 2L,
			title = "Witches of New England",
			altTitles = emptySet(),
			url = "/ads.php?md5=8af07c82691b85219bc01c78e56d4779",
			publicUrl = "https://libgen.li/ads.php?md5=8af07c82691b85219bc01c78e56d4779",
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = MangaParserSource.LIBGEN,
		)
		val startMs = System.currentTimeMillis()
		val details = parser.getDetails(stub)
		val pages = parser.getPages(details.chapters!!.first())
		val dataUrl = parser.getPageUrl(pages.single())
		val elapsedMs = System.currentTimeMillis() - startMs
		val prefix = "data:text/html;charset=utf-8;base64,"
		assertTrue(dataUrl.startsWith(prefix), "Expected HTML data URL")
		val html = String(MangaLoaderContextMock.decodeBase64(dataUrl.removePrefix(prefix)), Charsets.UTF_8)
		assertTrue(Jsoup.parse(html).text().length > 10_000, "Expected full book text")
		assertTrue(elapsedMs < 35_000L, "Expected early-stop streaming of 9MB EPUB in <35s, took ${elapsedMs}ms")
	}

	@Test
	fun zLibraryGuestLiteraReaderLoadsChaptersWithoutLogin() = runTest {
		val parser = ZLibraryParser(MangaLoaderContextMock)
		val list = parser.getListPage(1, org.koitharu.kotatsu.parsers.model.SortOrder.POPULARITY, org.koitharu.kotatsu.parsers.model.MangaListFilter.EMPTY)
		assertTrue(list.isNotEmpty(), "Expected popular books without login")
		val detailsStart = System.currentTimeMillis()
		val details = parser.getDetails(list.first())
		val detailsElapsed = System.currentTimeMillis() - detailsStart
		assertTrue(detailsElapsed < 5_000L, "Expected fast Z-Library details (<5s), took ${detailsElapsed}ms")
		val chapters = details.chapters.orEmpty()
		assertTrue(chapters.isNotEmpty(), "Expected at least one book chapter")
		val pages = parser.getPages(chapters.first())
		assertEquals(1, pages.size)
		val dataUrl = parser.getPageUrl(pages.single())
		val prefix = "data:text/html;charset=utf-8;base64,"
		assertTrue(dataUrl.startsWith(prefix), "Expected HTML data URL, got ${dataUrl.take(60)}")
		val html = String(MangaLoaderContextMock.decodeBase64(dataUrl.removePrefix(prefix)), Charsets.UTF_8)
		assertTrue(Jsoup.parse(html).text().length > 5_000, "Expected full guest book text via Litera Reader")
	}

	@Test
	fun zLibraryMapsEapiBookJson() {
		val parser = ZLibraryParser(MangaLoaderContextMock)
		val json = JSONObject(
			"""
			{
				"id": 123456,
				"hash": "abc123",
				"title": "Dune",
				"author": "Frank Herbert",
				"cover": "https://covers.example.org/dune.jpg",
				"description": "Desert planet.",
				"extension": "epub"
			}
			""".trimIndent(),
		)
		val manga = with(parser) { json.toManga() }!!
		assertEquals("Dune", manga.title)
		assertEquals("/book/123456/abc123", manga.url)
		assertEquals(setOf("Frank Herbert"), manga.authors)
		assertEquals("Desert planet.", manga.description)
		assertEquals(ContentType.BOOK, MangaParserSource.ZLIBRARY.contentType)
		assertEquals(
			"https://s3proxy-alp2-covers.cdn-zlib.sk/covers299/collections/userbooks/abc.jpg",
			EpubReader.normalizeZLibCoverUrl("https://s3proxy-alp2-covers.cdn-zlib.sk/covers299/collections//abc.jpg"),
		)
	}

	@Test
	fun zLibraryParsesGuestWebSearchBookcardsAndClassicLayout() {
		val parser = ZLibraryParser(MangaLoaderContextMock)
		val modernHtml = """
			<div id="searchResultBox">
				<z-bookcard id="555123" href="/book/555123/deadbeef/dune-frank-herbert.html" rating="4.8">
					<img slot="cover" data-src="https://covers.z-lib.gd/covers299/books/555123.jpg" />
					<div slot="title">Dune</div>
					<div slot="author">Frank Herbert</div>
				</z-bookcard>
			</div>
		""".trimIndent()
		val modern = parser.parseWebSearchResults(modernHtml, "https://z-lib.gd/s/dune?extensions%5B%5D=epub")
		assertEquals(1, modern.size)
		assertEquals("Dune", modern[0].title)
		assertEquals("/book/555123/deadbeef", modern[0].url)
		assertEquals(setOf("Frank Herbert"), modern[0].authors)
		assertEquals("https://s3proxy-alp2-covers.cdn-zlib.sk/covers299/books/555123.jpg", modern[0].coverUrl)

		val classicHtml = """
			<div class="resItemBox">
				<img data-src="https://covers.z-lib.gd/covers400/books/999.jpg" />
				<h3><a href="/book/999/cafebabe">Foundation</a></h3>
				<div class="authors"><a href="/g/Isaac+Asimov">Isaac Asimov</a></div>
			</div>
		""".trimIndent()
		val classic = parser.parseWebSearchResults(classicHtml, "https://z-lib.gd/s/foundation?extensions%5B%5D=epub")
		assertEquals(1, classic.size)
		assertEquals("Foundation", classic[0].title)
		assertEquals("/book/999/cafebabe", classic[0].url)
		assertEquals(setOf("Isaac Asimov"), classic[0].authors)
		assertEquals("https://s3proxy-alp2-covers.cdn-zlib.sk/covers400/books/999.jpg", classic[0].coverUrl)

		val slugHtml = """
			<div id="searchResultBox">
				<z-bookcard
					id="129491147"
					href="/book/YA90bNgxXE/le-quartette-dalexandrie.html"
					rating="0.0">
					<img data-src="https://s3proxy-alp2-covers.cdn-zlib.sk/covers100/collections/userbooks/88b7.jpg" />
					<div slot="title">Le quartette d'Alexandrie</div>
					<div slot="author">Hérodote &amp; Diodore</div>
				</z-bookcard>
			</div>
		""".trimIndent()
		val slugResults = parser.parseWebSearchResults(slugHtml, "https://z-lib.gd/s/alexandry?extensions%5B%5D=epub")
		assertEquals(1, slugResults.size)
		assertEquals("Le quartette d'Alexandrie", slugResults[0].title)
		assertEquals("/book/YA90bNgxXE", slugResults[0].url)
		assertEquals("https://z-lib.gd/book/YA90bNgxXE/le-quartette-dalexandrie.html", slugResults[0].publicUrl)
		assertEquals(setOf("Hérodote & Diodore"), slugResults[0].authors)
	}

	@Test
	fun novelArchiveSsrDetailsAndChapterWorkLive() = runTest {
		val parser = NovelArchiveParser(MangaLoaderContextMock)
		assertEquals(ContentType.NOVEL, MangaParserSource.NOVELARCHIVE.contentType)
		val stub = Manga(
			id = 1L,
			title = "Chaotic Sword God",
			altTitles = emptySet(),
			url = "/novel?id=69fe19c0a5f4c7d1b734e0c3",
			publicUrl = "https://novelarchive.st/novel?id=69fe19c0a5f4c7d1b734e0c3",
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = MangaParserSource.NOVELARCHIVE,
		)
		val details = parser.getDetails(stub)
		assertTrue(details.title.isNotBlank())
		val chapters = details.chapters.orEmpty()
		assertTrue(chapters.isNotEmpty(), "Expected SSR details to populate chapters")

		val pages = parser.getPages(chapters.first())
		assertEquals(1, pages.size)
		val pageUrl = parser.getPageUrl(pages.single())
		val prefix = "data:text/html;charset=utf-8;base64,"
		assertTrue(pageUrl.startsWith(prefix))
		val decoded = String(MangaLoaderContextMock.decodeBase64(pageUrl.removePrefix(prefix)), Charsets.UTF_8)
		assertTrue(Jsoup.parse(decoded).text().length > 100, "Expected non-trivial chapter text")
	}

	private fun buildSampleEpub(
		extraManifest: String = "",
		extraSpine: String = "",
		extraEntries: Map<String, ByteArray> = emptyMap(),
	): ByteArray {
		val containerXml = """
			<?xml version="1.0" encoding="UTF-8"?>
			<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
				<rootfiles>
					<rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
				</rootfiles>
			</container>
		""".trimIndent()
		val contentOpf = """
			<?xml version="1.0" encoding="UTF-8"?>
			<package xmlns="http://www.idpf.org/2007/opf" version="2.0">
				<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
					<dc:title>Sample Book</dc:title>
					<dc:creator>Jane Doe</dc:creator>
					<dc:description>A short description.</dc:description>
				</metadata>
				<manifest>
					<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
					<item id="cover" href="Text/cover.xhtml" media-type="application/xhtml+xml"/>
					<item id="ch0" href="Text/ch0.xhtml" media-type="application/xhtml+xml"/>
					<item id="ch1" href="Text/ch1.xhtml" media-type="application/xhtml+xml"/>
					<item id="img1" href="Images/pic.png" media-type="image/png"/>
					$extraManifest
				</manifest>
				<spine toc="ncx">
					<itemref idref="cover"/>
					<itemref idref="ch0"/>
					<itemref idref="ch1"/>
					$extraSpine
				</spine>
			</package>
		""".trimIndent()
		val tocNcx = """
			<?xml version="1.0" encoding="UTF-8"?>
			<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
				<navMap>
					<navPoint id="p1"><navLabel><text>Prologue</text></navLabel><content src="Text/ch0.xhtml"/></navPoint>
					<navPoint id="p2"><navLabel><text>Chapter One</text></navLabel><content src="Text/ch1.xhtml"/></navPoint>
				</navMap>
			</ncx>
		""".trimIndent()
		val coverXhtml = "<html><body><img src=\"../Images/pic.png\"/></body></html>"
		val ch0Xhtml = "<html><body><p>Welcome to the prologue.</p></body></html>"
		val ch1Xhtml = "<html><body><p>Hello chapter one.</p><img src=\"../Images/pic.png\"/></body></html>"
		val tinyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

		return ByteArrayOutputStream().use { baos ->
			ZipOutputStream(baos).use { zos ->
				fun add(name: String, bytes: ByteArray) {
					zos.putNextEntry(ZipEntry(name))
					zos.write(bytes)
					zos.closeEntry()
				}
				add("mimetype", "application/epub+zip".toByteArray(Charsets.UTF_8))
				add("META-INF/container.xml", containerXml.toByteArray(Charsets.UTF_8))
				add("OEBPS/content.opf", contentOpf.toByteArray(Charsets.UTF_8))
				add("OEBPS/toc.ncx", tocNcx.toByteArray(Charsets.UTF_8))
				add("OEBPS/Text/cover.xhtml", coverXhtml.toByteArray(Charsets.UTF_8))
				add("OEBPS/Text/ch0.xhtml", ch0Xhtml.toByteArray(Charsets.UTF_8))
				add("OEBPS/Text/ch1.xhtml", ch1Xhtml.toByteArray(Charsets.UTF_8))
				add("OEBPS/Images/pic.png", tinyPng)
				extraEntries.forEach { (name, bytes) -> add(name, bytes) }
			}
			baos.toByteArray()
		}
	}
}
