package org.koitharu.kotatsu.parsers.site.keyoapp.en

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.model.MangaSource
import java.util.EnumSet

internal class GenzToonsTest {

	@Test
	fun listUsesTheAjaxEndpointAndAppliesKotatsuFilters() = runTest {
		val card = """
			<a href="/sample-series" data-type="manhua" data-status="completed">
				<img alt="Sample Series" data-src="https://cdn.example/cover.avif">
				<h2>Sample Series</h2>
				<span class="font-semibold">4.5</span>
				<div class="flex flex-wrap gap-1"><span>Action</span><span>Romance</span></div>
				<div><span>Author:</span><span>Writer One</span></div>
				<p>A short synopsis.</p>
			</a>
			<a href="/text-only" data-type="novel" data-status="ongoing"><h2>Text-only Novel</h2></a>
		""".trimIndent()
		val context = MockContext { request ->
			jsonResponse(request, JSONObject().put("html", card).put("has_more", true).toString())
		}
		val parser = GenzToons(context)
		val configKeys = ArrayList<ConfigKey<*>>()
		parser.onCreateConfig(configKeys)
		assertTrue(configKeys.any { it is ConfigKey.Domain })
		assertTrue(configKeys.any { it is ConfigKey.UserAgent })
		val action = MangaTag("Action", "action", MangaParserSource.SURYASCANS)
		val romance = MangaTag("Romance", "romance", MangaParserSource.SURYASCANS)

		val items = parser.getListPage(
			page = 2,
			order = SortOrder.POPULARITY_WEEK,
			filter = MangaListFilter(
				query = "  moon  ",
				tags = linkedSetOf(action, romance),
				states = EnumSet.of(MangaState.FINISHED),
				types = EnumSet.of(ContentType.MANHUA),
			),
		)

		assertEquals(1, items.size, "text-only novels should not enter the image reader")
		val item = items.single()
		assertEquals("Sample Series", item.title)
		assertEquals("/sample-series", item.url)
		assertEquals("https://genztoons.net/sample-series", item.publicUrl)
		assertEquals("https://cdn.example/cover.avif", item.coverUrl)
		assertEquals(MangaState.FINISHED, item.state)
		assertEquals(0.9f, item.rating, 0.001f)
		assertEquals(setOf("action", "romance"), item.tags.map { it.key }.toSet())
		assertEquals(setOf("Writer One"), item.authors)
		assertTrue(item.tags.all { it.source == MangaParserSource.SURYASCANS })

		val request = context.requests.single()
		assertEquals("search", request.url.queryParameter("_ajax"))
		assertEquals("20", request.url.queryParameter("offset"))
		assertEquals("trending", request.url.queryParameter("sort"))
		assertEquals("moon", request.url.queryParameter("q"))
		assertEquals("manhua", request.url.queryParameter("type"))
		assertEquals("completed", request.url.queryParameter("status"))
		assertEquals(setOf("action", "romance"), request.url.queryParameterValues("tag[]").toSet())
		assertEquals("TestAgent/1.0", request.header("User-Agent"))
		assertEquals("https://genztoons.net/", request.header("Referer"))
	}

	@Test
	fun filterOptionsAreDiscoveredFromTheBrowseUi() = runTest {
		val browseHtml = """
			<html><body>
				<div class="fsel-field"><p id="fsel-type-label">Type</p>
					<a class="fsel-opt" href="/?browse=1&type=manhwa"><span class="fsel-opt-label">Manhwa</span></a>
					<a class="fsel-opt" href="/?browse=1&type=manhua"><span class="fsel-opt-label">Manhua</span></a>
					<a class="fsel-opt" href="/?browse=1&type=manga"><span class="fsel-opt-label">Manga</span></a>
					<a class="fsel-opt" href="/?browse=1&type=mangatoon"><span class="fsel-opt-label">Mangatoon</span></a>
					<a class="fsel-opt" href="/?browse=1&type=novel"><span class="fsel-opt-label">Novel</span></a>
				</div>
				<div class="fsel-field"><p id="fsel-status-label">Status</p>
					<a class="fsel-opt" href="/?browse=1&status=ongoing"><span class="fsel-opt-label">Ongoing</span></a>
					<a class="fsel-opt" href="/?browse=1&status=completed"><span class="fsel-opt-label">Completed</span></a>
				</div>
				<div class="fsel-field"><p id="fsel-genres-label">Genres</p>
					<a class="fsel-opt" href="/?browse=1&tag[]=action"><span class="fsel-opt-label">action</span></a>
					<a class="fsel-opt" href="/?browse=1&tag[]=broadcast%20jockey"><span class="fsel-opt-label">broadcast jockey</span></a>
				</div>
			</body></html>
		""".trimIndent()
		val context = MockContext { request -> htmlResponse(request, browseHtml) }
		val parser = GenzToons(context)

		val options = parser.getFilterOptions()
		assertEquals(setOf("action", "broadcast jockey"), options.availableTags.map { it.key }.toSet())
		assertTrue(options.availableTags.all { it.title.first().isUpperCase() })
		assertTrue(options.availableTags.all { it.source == MangaParserSource.SURYASCANS })
		assertEquals(
			setOf(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA, ContentType.OTHER),
			options.availableContentTypes,
		)
		assertFalse(ContentType.NOVEL in options.availableContentTypes)
		assertEquals(setOf(MangaState.ONGOING, MangaState.FINISHED), options.availableStates)
		assertEquals("1", context.requests.single().url.queryParameter("browse"))
	}

	@Test
	fun faviconProxyUrlsGetARecognizedImageExtension() = runTest {
		val faviconHtml = """
			<html><head>
				<link rel="icon" href="https://wsrv.nl/?url=cdn.example/site-icon">
				<link rel="apple-touch-icon" href="https://wsrv.nl/?url=cdn.example/site-icon">
			</head></html>
		""".trimIndent()
		val context = MockContext { request -> htmlResponse(request, faviconHtml) }

		val favicons = GenzToons(context).getFavicons()

		assertTrue(favicons.isNotEmpty())
		assertTrue(favicons.all { it.type == "png" })
		assertTrue(favicons.all { it.url.substringBefore('?').endsWith("/favicon.png") })
	}

	@Test
	fun detailsChaptersAndReaderPagesUseTheCurrentMarkup() = runTest {
		val detailHtml = """
			<html><head>
				<link rel="canonical" href="https://genztoons.net/sample-series">
				<meta property="og:image" content="https://cdn.example/full-cover.avif">
			</head><body>
				<h1>Sample Series</h1><p style="font-style:italic;">Alternate Title</p>
				<div class="metadata">
					<div><div class="label"><span class="text-xs">Author</span></div><span class="text-sm font-medium">Writer One</span></div>
					<div><div class="label"><span class="text-xs">Artist</span></div><span class="text-sm font-medium">Artist Two</span></div>
					<div><div class="text-xs">Status</div><div><span class="text-sm font-bold">Completed</span></div></div>
					<div><div class="text-xs">Type</div><div><span class="text-sm font-bold">MANHWA</span></div></div>
				</div>
				<div><a href="/?browse=1&tag[]=action">Action</a><a href="/?browse=1&tag[]=romance">Romance</a></div>
				<p id="series-desc">A <strong>complete</strong> description.</p>
				<div id="chapters-list" data-series-uid="abc123" data-series-slug="sample-series"></div>
			</body></html>
		""".trimIndent()
		val rowsHtml = """
			<a class="chapter-row" href="/sample-series-chapter-10"
				data-ch-url="/sample-series-chapter-10" data-ch-label="Chapter 10"
				data-title="chapter 10" data-index="1" data-ch-date="1700000010" data-ch-locked="0"></a>
			<a class="chapter-row" href="/sample-series-chapter-9"
				data-ch-url="/sample-series-chapter-9" data-ch-label="Chapter 9: Special"
				data-title="chapter 9" data-index="2" data-ch-date="1700000000" data-ch-locked="1"></a>
		""".trimIndent()
		val readerHtml = """
			<html><body><div id="strip-reader">
				<img class="reader-page" data-page="1" src="https://cdn.example/page-1.avif">
				<img class="reader-page" data-page="2" src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"
					data-src="https://cdn.example/page-2.avif">
			</div></body></html>
		""".trimIndent()
		val context = MockContext { request ->
			when {
				request.url.encodedPath == "/sample-series" -> htmlResponse(request, detailHtml)
				request.url.queryParameter("_chapters_html") == "1" -> jsonResponse(
					request,
					JSONObject().put("success", true).put("chapter_count", 2).put("rows_html", rowsHtml).toString(),
				)
				request.url.encodedPath == "/sample-series-chapter-10" -> htmlResponse(request, readerHtml)
				else -> error("Unexpected request: ${request.url}")
			}
		}
		val parser = GenzToons(context)

		val manga = parser.getDetails(seedManga())
		assertEquals("Sample Series", manga.title)
		assertEquals(setOf("Alternate Title"), manga.altTitles)
		assertEquals(setOf("Writer One", "Artist Two"), manga.authors)
		assertEquals("https://cdn.example/full-cover.avif", manga.coverUrl)
		assertEquals("A <strong>complete</strong> description.", manga.description)
		assertEquals(MangaState.FINISHED, manga.state)
		assertEquals(setOf("action", "romance"), manga.tags.map { it.key }.toSet())
		assertEquals(1, manga.chapters?.size, "locked chapters should be excluded from the image reader")
		val chapters = requireNotNull(manga.chapters)
		assertEquals(listOf(10f), chapters.map { it.number })
		assertNull(chapters.single().title)
		assertEquals(1_700_000_010_000L, chapters.single().uploadDate)
		assertEquals("/sample-series", manga.url)
		assertEquals("https://genztoons.net/sample-series", manga.publicUrl)

		val pages = parser.getPages(chapters.single())
		assertEquals(
			listOf("https://cdn.example/page-1.avif", "https://cdn.example/page-2.avif"),
			pages.map { it.url },
		)
		assertEquals(2, pages.map { it.id }.distinct().size)
		assertTrue(pages.all { it.source == MangaParserSource.SURYASCANS })
		assertEquals("sample-series", context.requests.first { it.url.queryParameter("_chapters_html") == "1" }
			.url.queryParameter("series_slug"))
	}

	private fun seedManga() = Manga(
		id = 1L,
		title = "Sample Series",
		altTitles = emptySet(),
		url = "/sample-series",
		publicUrl = "https://genztoons.net/sample-series",
		rating = RATING_UNKNOWN,
		contentRating = null,
		coverUrl = null,
		tags = emptySet(),
		state = null,
		authors = emptySet(),
		source = MangaParserSource.SURYASCANS,
	)

	private class MockContext(
		private val handler: (Request) -> Response,
	) : MangaLoaderContext() {

		val requests = ArrayList<Request>()

		override val parsers: org.koitharu.kotatsu.parsers.ParsersBundle
			get() = org.koitharu.kotatsu.parsers.core.ParsersBundleImpl

		override val httpClient: OkHttpClient = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val request = chain.request()
				requests += request
				handler(request)
			}
			.build()

		override val cookieJar: CookieJar = CookieJar.NO_COOKIES

		@Deprecated("Provide a base url")
		override suspend fun evaluateJs(script: String): String? = throw UnsupportedOperationException()

		override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? =
			throw UnsupportedOperationException()

		override fun getDefaultUserAgent(): String = "TestAgent/1.0"

		override fun getConfig(source: MangaSource) = SourceConfigMock()

		override fun createBitmap(width: Int, height: Int): Bitmap = throw UnsupportedOperationException()

		override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response
	}

	private companion object {
		private fun htmlResponse(request: Request, body: String): Response = Response.Builder()
			.request(request)
			.protocol(Protocol.HTTP_1_1)
			.code(200)
			.message("OK")
			.body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
			.build()

		private fun jsonResponse(request: Request, body: String): Response = Response.Builder()
			.request(request)
			.protocol(Protocol.HTTP_1_1)
			.code(200)
			.message("OK")
			.body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
			.build()
	}
}
