package org.koitharu.kotatsu.parsers.util

import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaParserSource

internal class TextChaptersTest {

	private val prefix = "data:text/html;charset=utf-8;base64,"

	@Test
	fun htmlPageUrlRoundTrip() {
		val html = "<p>Zażółć gęślą jaźń 日本語 &amp; more</p>"
		val url = MangaLoaderContextMock.htmlPageUrl(html)
		assertTrue(url.startsWith(prefix))
		val decoded = String(MangaLoaderContextMock.decodeBase64(url.removePrefix(prefix)), Charsets.UTF_8)
		assertEquals(html, decoded)
	}

	@Test
	fun plainTextToHtmlEscapesAndSplits() {
		val html = plainTextToHtml("First <b>line</b> & more\nsecond line\n\n\nSecond \"para\"\r\n\r\nThird")
		assertEquals(
			"<p>First &lt;b&gt;line&lt;/b&gt; &amp; more<br>second line</p>\n" +
				"<p>Second &quot;para&quot;</p>\n" +
				"<p>Third</p>",
			html,
		)
		assertEquals("", plainTextToHtml("  \n\n "))
	}

	@Test
	fun textPagesSinglePageWithStableId() {
		val source = MangaParserSource.entries.first()
		val chapter = MangaChapter(
			id = 1L,
			title = "c",
			number = 1f,
			volume = 0,
			url = "/novel/1/chapter-1",
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = source,
		)
		val pages = textPages(chapter, source)
		assertEquals(1, pages.size)
		assertEquals(chapter.url, pages[0].url)
		assertEquals(source, pages[0].source)
		assertEquals(pages[0].id, textPages(chapter, source)[0].id)
		assertFalse(pages[0].id == textPages(chapter.copy(url = "/novel/1/chapter-2"), source)[0].id)
	}

	@Test
	fun toChapterHtmlCleansAndResolves() {
		val doc = Jsoup.parseBodyFragment(
			"""
			<div id="c">
			<script>alert(1)</script><style>p{}</style><iframe src="x"></iframe><ins class="ad">ad</ins>
			<noscript>no</noscript>
			<p>Hello <a href="/next">next</a> <a href="#top">top</a></p>
			<img src="/a.png">
			<img data-src="b/c.png" src="data:image/gif;base64,AAAA">
			<img src="d.png" srcset="d.png 1x, /e.png 2x">
			</div>
			""".trimIndent(),
		)
		val el = doc.getElementById("c")!!
		val html = el.toChapterHtml("https://example.org/novel/1/ch-2")
		assertFalse(html.contains("script"))
		assertFalse(html.contains("<style"))
		assertFalse(html.contains("iframe"))
		assertFalse(html.contains("<ins"))
		assertFalse(html.contains("noscript"))
		val out = Jsoup.parseBodyFragment(html)
		assertEquals("https://example.org/next", out.select("a").first()!!.attr("href"))
		assertEquals("#top", out.select("a")[1].attr("href"))
		val imgs = out.select("img")
		assertEquals("https://example.org/a.png", imgs[0].attr("src"))
		assertEquals("https://example.org/novel/1/b/c.png", imgs[1].attr("src"))
		assertFalse(imgs[1].hasAttr("data-src"))
		assertEquals(
			"https://example.org/novel/1/d.png 1x, https://example.org/e.png 2x",
			imgs[2].attr("srcset"),
		)
		assertTrue(out.text().contains("Hello"))
		// the original element is untouched
		assertTrue(el.select("script").isNotEmpty())
	}
}
