package org.koitharu.kotatsu.parsers.site.en

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.model.MangaSource
import java.util.EnumSet

internal class FlameComicsTest {

	@Test
	fun filterOptionsAndListFiltersUseGraphicSeriesMetadata() = runTest {
		val browse = browseResponse(
			series(
				id = 1,
				title = "Action Manhwa",
				type = "Manhwa",
				categories = listOf("Action", "Fantasy"),
				year = 2022,
				status = "Ongoing",
			),
			series(
				id = 2,
				title = "Rise of the Phoenix",
				type = "Comic",
				categories = listOf("Action", "Horror"),
				year = 2021,
				status = "Completed",
			),
			series(
				id = 3,
				title = "Русская любовь",
				type = "Russian",
				categories = listOf("Romance"),
				year = 2020,
				status = "Cancelled",
			).put("altTitles", JSONArray().put("Russian Romance")),
			series(
				id = 4,
				title = "Coming Soon Manga",
				type = "Manga",
				categories = listOf("Fantasy"),
				year = 2023,
				status = "Coming Soon",
			),
			series(
				id = 5,
				title = "Manhua Hiatus",
				type = "Manhua",
				categories = listOf("Action"),
				year = 2024,
				status = "Hiatus",
			),
			JSONObject()
				.put("series_id", 6)
				.put("title", "Text Only Web Novel")
				.put("type", "Web Novel")
				.put("categories", JSONArray().put("Web Novel Only"))
				.put("year", 2025)
				.put("status", "Ongoing"),
			JSONObject()
				.put("series_id", 7)
				.put("title", "Unsupported Type")
				.put("type", "Unknown Type")
				.put("categories", JSONArray().put("Unsupported Only"))
				.put("year", 2026)
				.put("status", "Ongoing"),
			novel(id = 1, title = "Deferred Novel", categories = listOf("Novel Only")),
		)
		val context = MockContext { request ->
			when {
				request.url.encodedPath == "/" -> htmlResponse(request, BUILD_ID_HTML)
				request.url.encodedPath.endsWith("/browse.json") -> jsonResponse(request, browse)
				else -> error("Unexpected request: ${request.url}")
			}
		}
		val parser = FlameComics(context)
		assertTrue(parser.filterCapabilities.isYearSupported)
		assertTrue(parser.filterCapabilities.isYearRangeSupported)
		assertTrue(parser.filterCapabilities.isMultipleTagsSupported)
		assertTrue(parser.filterCapabilities.isTagsExclusionSupported)
		assertTrue(parser.filterCapabilities.isSearchWithFiltersSupported)

		val options = parser.getFilterOptions()
		assertEquals(setOf("action", "fantasy", "horror", "romance"), options.availableTags.map { it.key }.toSet())
		assertTrue(options.availableTags.all { it.source == MangaParserSource.FLAMECOMICS })
		assertFalse(
			options.availableTags.any { it.key in setOf("novel only", "web novel only", "unsupported only") },
		)
		assertEquals(
			setOf(ContentType.MANHWA, ContentType.COMICS, ContentType.OTHER, ContentType.MANGA, ContentType.MANHUA),
			options.availableContentTypes,
		)
		assertEquals(
			setOf(
				MangaState.ONGOING,
				MangaState.FINISHED,
				MangaState.ABANDONED,
				MangaState.UPCOMING,
				MangaState.PAUSED,
			),
			options.availableStates,
		)
		assertFalse(ContentType.NOVEL in options.availableContentTypes)

		val action = options.availableTags.single { it.key == "action" }
		val horror = options.availableTags.single { it.key == "horror" }
		val filtered = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(
				query = " phoenix ",
				tags = setOf(action, horror),
				states = EnumSet.of(MangaState.FINISHED),
				types = EnumSet.of(ContentType.COMICS),
				yearFrom = 2021,
				yearTo = 2021,
			),
		)
		assertEquals(listOf("Rise of the Phoenix"), filtered.map { it.title })

		val multipleTags = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(tags = setOf(action, horror)),
		)
		assertEquals(listOf("Rise of the Phoenix"), multipleTags.map { it.title })

		val comicsOnly = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(types = EnumSet.of(ContentType.COMICS)),
		)
		assertEquals(listOf("Rise of the Phoenix"), comicsOnly.map { it.title })

		val finishedOnly = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(states = EnumSet.of(MangaState.FINISHED)),
		)
		assertEquals(listOf("Rise of the Phoenix"), finishedOnly.map { it.title })

		val exactYear = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(year = 2020),
		)
		assertEquals(listOf("Русская любовь"), exactYear.map { it.title })

		val yearRange = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(yearFrom = 2021, yearTo = 2022),
		)
		assertEquals(setOf("Action Manhwa", "Rise of the Phoenix"), yearRange.map { it.title }.toSet())

		val russianType = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(types = EnumSet.of(ContentType.OTHER)),
		)
		assertEquals(listOf("Русская любовь"), russianType.map { it.title })

		val abandonedOnly = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(states = EnumSet.of(MangaState.ABANDONED)),
		)
		assertEquals(listOf("Русская любовь"), abandonedOnly.map { it.title })

		val cyrillicSearch = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(query = "любовь"),
		)
		assertEquals(listOf("Русская любовь"), cyrillicSearch.map { it.title })

		val alternateTitleSearch = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(query = "russian-romance"),
		)
		assertEquals(listOf("Русская любовь"), alternateTitleSearch.map { it.title })

		val withoutAction = parser.getList(
			order = SortOrder.ALPHABETICAL,
			filter = MangaListFilter(tagsExclude = setOf(action)),
		)
		assertEquals(setOf("Русская любовь", "Coming Soon Manga"), withoutAction.map { it.title }.toSet())
	}

	@Test
	fun updatedSortUsesLatestChapterTimestampAndIgnoresNovelOrUnknownTypeIdCollisions() = runTest {
		val browse = browseResponse(
			series(1, "Alpha", "Manga", listOf("Action"), 2022, "Ongoing", popularityRank = 4),
			series(2, "Beta", "Manhwa", listOf("Action"), 2021, "Ongoing", popularityRank = 1),
			series(3, "Gamma", "Comic", listOf("Action"), 2020, "Completed", popularityRank = 3),
			series(4, "No Chapter Data", "Manhua", listOf("Action"), 2019, "Hiatus", popularityRank = 2),
			novel(id = 1, title = "Novel With Colliding ID", categories = listOf("Action")),
		)
		val latest = latestResponse(
			latestSeries(1, 200L, 500L),
			latestSeries(2, 700L),
			latestSeries(3, 300L),
			latestSeries(4),
			JSONObject()
				.put("series_id", 1)
				.put("novel_id", 1)
				.put("type", "Web Novel")
				.put("title", "Novel With Colliding ID")
				.put("chapters", JSONArray().put(chapter(9_999L))),
			JSONObject()
				.put("series_id", 1)
				.put("type", "Unsupported Type")
				.put("chapters", JSONArray().put(chapter(10_000L))),
		)
		val context = MockContext { request ->
			when {
				request.url.encodedPath == "/" -> htmlResponse(request, BUILD_ID_HTML)
				request.url.encodedPath.endsWith("/browse.json") -> jsonResponse(request, browse)
				request.url.encodedPath.endsWith("/latest.json") -> jsonResponse(request, latest)
				else -> error("Unexpected request: ${request.url}")
			}
		}
		val parser = FlameComics(context)
		assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)
		assertEquals(
			setOf(SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC),
			parser.availableSortOrders,
		)

		val updated = parser.getList(SortOrder.UPDATED, MangaListFilter.EMPTY)
		val popular = parser.getList(SortOrder.POPULARITY, MangaListFilter.EMPTY)
		val alphabeticalDesc = parser.getList(SortOrder.ALPHABETICAL_DESC, MangaListFilter.EMPTY)

		assertEquals(listOf("Beta", "Alpha", "Gamma", "No Chapter Data"), updated.map { it.title })
		assertEquals(listOf("Beta", "No Chapter Data", "Gamma", "Alpha"), popular.map { it.title })
		assertEquals(listOf("No Chapter Data", "Gamma", "Beta", "Alpha"), alphabeticalDesc.map { it.title })
		assertEquals(5, context.requests.size, "Only the updated sort should fetch latest data")
		assertTrue(context.requests.none { "/series/" in it.url.encodedPath })
	}

	@Test
	fun readerImagesUseNumericOrderAndNextImageUrl() = runTest {
		val images = JSONObject()
			.put("10", JSONObject().put("name", "10.jpg"))
			.put("2", JSONObject().put("name", "2.jpg"))
			.put("0", JSONObject().put("name", "0.jpg"))
			.put("1", JSONObject().put("name", "1.jpg"))
		val reader = JSONObject().put(
			"pageProps",
			JSONObject().put("chapter", JSONObject().put("images", images)),
		).toString()
		val context = MockContext { request ->
			when {
				request.url.encodedPath == "/" -> htmlResponse(request, BUILD_ID_HTML)
				request.url.encodedPath.endsWith("/series/28/reader-token.json") -> jsonResponse(request, reader)
				else -> error("Unexpected request: ${request.url}")
			}
		}
		val parser = FlameComics(context)
		val chapter = MangaChapter(
			id = 42L,
			title = null,
			number = 1f,
			volume = 0,
			url = "28?reader-token",
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = MangaParserSource.FLAMECOMICS,
		)

		val pages = parser.getPages(chapter)

		assertEquals(
			listOf("0.jpg", "1.jpg", "2.jpg", "10.jpg"),
			pages.map { it.url.toHttpUrl().queryParameter("url")!!.substringAfterLast('/') },
		)
		assertTrue(pages.all { it.url.toHttpUrl().encodedPath == "/_next/image" })
		assertTrue(pages.all { it.url.toHttpUrl().queryParameter("w") == "1920" })
		assertTrue(pages.all { it.preview?.toHttpUrl()?.queryParameter("w") == "384" })
		assertEquals("/_next/data/test-build/series/28/reader-token.json", context.requests.last().url.encodedPath)
	}

	@Test
	fun detailsReadMetadataAndKeepNewestDuplicateChapterNumber() = runTest {
		val detail = JSONObject()
			.put("series_id", 1)
			.put("title", "Detail Manga")
			.put("type", "Manhwa")
			.put("tags", JSONArray().put("Action").put("Fantasy"))
			.put("author", JSONArray().put("Writer One").put("Writer Two"))
			.put("status", "Coming Soon")
			.put("cover", "thumbnail.webp")
			.put("description", "Description")
		val chapterList = JSONArray()
			.put(
				JSONObject()
					.put("chapter_id", 11)
					.put("chapter", "2.00")
					.put("title", "Chapter 2 older upload")
					.put("token", "chapter-two-older")
					.put("release_date", 1_700_000_100L),
			)
			.put(
				JSONObject()
					.put("chapter_id", 12)
					.put("chapter", "2.00")
					.put("title", "Chapter 2")
					.put("token", "chapter-two-latest")
					.put("release_date", 1_700_000_200L),
			)
			.put(
				JSONObject()
					.put("chapter_id", 10)
					.put("chapter", "1.00")
					.put("title", "Chapter 1")
					.put("token", "chapter-one")
					.put("release_date", 1_700_000_000L)
					.put("language", "English"),
			)
		val detailResponse = JSONObject().put(
			"pageProps",
			JSONObject().put("series", detail).put("chapters", chapterList),
		).toString()
		val context = MockContext { request ->
			when {
				request.url.encodedPath == "/" -> htmlResponse(request, BUILD_ID_HTML)
				request.url.encodedPath.endsWith("/series/1.json") -> jsonResponse(request, detailResponse)
				else -> error("Unexpected request: ${request.url}")
			}
		}
		val parser = FlameComics(context)

		val details = parser.getDetails(seedManga())

		assertEquals(setOf("action", "fantasy"), details.tags.map { it.key }.toSet())
		assertTrue(details.tags.all { it.source == MangaParserSource.FLAMECOMICS })
		assertEquals(setOf("Writer One", "Writer Two"), details.authors)
		assertEquals(MangaState.UPCOMING, details.state)
		assertEquals(listOf("Chapter 1", "Chapter 2"), details.chapters?.map { it.title })
		assertEquals(listOf(1f, 2f), details.chapters?.map { it.number })
		assertEquals("1?chapter-two-latest", details.chapters?.lastOrNull()?.url)
	}

	private fun series(
		id: Int,
		title: String,
		type: String,
		categories: List<String>,
		year: Int,
		status: String,
		popularityRank: Int = id,
	): JSONObject = JSONObject()
		.put("series_id", id)
		.put("title", title)
		.put("type", type)
		.put("categories", JSONArray().apply { categories.forEach { put(it) } })
		.put("year", year)
		.put("status", status)
		.put("cover", "thumbnail.webp")
		.put("author", JSONArray().put("Author"))
		.put("popularityRank", popularityRank)

	private fun novel(id: Int, title: String, categories: List<String>): JSONObject = JSONObject()
		.put("novel_id", id)
		.put("title", title)
		.put("type", "Web Novel")
		.put("categories", JSONArray().apply { categories.forEach { put(it) } })
		.put("year", 2023)
		.put("status", "Ongoing")

	private fun browseResponse(vararg entries: JSONObject): String = JSONObject()
		.put("pageProps", JSONObject().put("series", JSONArray().apply { entries.forEach { put(it) } }))
		.toString()

	private fun latestSeries(id: Int, vararg releaseDates: Long): JSONObject = JSONObject()
		.put("series_id", id)
		.put("chapters", JSONArray().apply { releaseDates.forEach { put(chapter(it)) } })

	private fun chapter(releaseDate: Long): JSONObject = JSONObject().put("release_date", releaseDate)

	private fun latestResponse(vararg entries: JSONObject): String = JSONObject()
		.put("pageProps", JSONObject().put("allSeries", JSONArray().apply { entries.forEach { put(it) } }))
		.toString()

	private fun seedManga() = Manga(
		id = 1L,
		title = "Detail Manga",
		altTitles = emptySet(),
		url = "1",
		publicUrl = "https://flamecomics.xyz/series/1",
		rating = RATING_UNKNOWN,
		contentRating = null,
		coverUrl = null,
		tags = emptySet(),
		state = null,
		authors = emptySet(),
		source = MangaParserSource.FLAMECOMICS,
	)

	private class MockContext(
		private val handler: (Request) -> Response,
	) : MangaLoaderContext() {

		val requests = ArrayList<Request>()

		override val parsers: ParsersBundle
			get() = ParsersBundleImpl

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
		const val BUILD_ID_HTML = "<script src=\"/_next/static/test-build/_buildManifest.js\"></script>"

		fun htmlResponse(request: Request, body: String): Response = Response.Builder()
			.request(request)
			.protocol(Protocol.HTTP_1_1)
			.code(200)
			.message("OK")
			.body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
			.build()

		fun jsonResponse(request: Request, body: String): Response = Response.Builder()
			.request(request)
			.protocol(Protocol.HTTP_1_1)
			.code(200)
			.message("OK")
			.body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
			.build()
	}
}
