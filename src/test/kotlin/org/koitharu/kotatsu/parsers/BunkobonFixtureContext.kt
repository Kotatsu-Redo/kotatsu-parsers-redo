package org.koitharu.kotatsu.parsers

import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.MangaSource
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A deterministic, network-free Bunkobon API/EPUB fixture for the generic pages contract test. */
internal class BunkobonFixtureContext : MangaLoaderContext() {

	override val parsers: ParsersBundle
		get() = ParsersBundleImpl

	override val cookieJar: CookieJar
		get() = CookieJar.NO_COOKIES

	private val epub = buildTinyEpub()

	override val httpClient: OkHttpClient = OkHttpClient.Builder()
		.addInterceptor { chain ->
			val request = chain.request()
			val body = when (request.url.encodedPath) {
				"/api/catalog" -> CATALOG_JSON.toResponseBody(JSON_MEDIA_TYPE)
				"/api/series" -> {
					check(request.url.queryParameter("id") == SERIES_ID.toString())
					check(request.url.queryParameter("lang") == "en")
					SERIES_JSON.toResponseBody(JSON_MEDIA_TYPE)
				}
				"/api/books" -> {
					check(request.url.queryParameter("id") == BOOK_ID.toString())
					check(request.url.queryParameter("lang") == "en")
					BOOK_JSON.toResponseBody(JSON_MEDIA_TYPE)
				}
				"/api/reader-epub" -> {
					check(request.url.queryParameter("id") == BOOK_ID.toString())
					check(request.url.queryParameter("lang") == "en")
					epub.toResponseBody(EPUB_MEDIA_TYPE)
				}
				else -> error("Unexpected Bunkobon fixture request: ${request.url}")
			}
			Response.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(body)
				.build()
		}
		.build()

	override fun getConfig(source: MangaSource) = SourceConfigMock()

	override fun getDefaultUserAgent(): String = "BunkobonFixtureTest"

	@Deprecated("Provide a base url")
	override suspend fun evaluateJs(script: String): String? = error("Unused in Bunkobon fixture test")

	override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? =
		error("Unused in Bunkobon fixture test")

	override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response =
		error("Unused in Bunkobon fixture test")

	override fun createBitmap(width: Int, height: Int): Bitmap = error("Unused in Bunkobon fixture test")

	private fun buildTinyEpub(): ByteArray {
		val output = ByteArrayOutputStream()
		ZipOutputStream(output).use { zip ->
			val mimetype = "application/epub+zip".toByteArray(Charsets.US_ASCII)
			val crc = CRC32().apply { update(mimetype) }
			zip.putNextEntry(
				ZipEntry("mimetype").apply {
					method = ZipEntry.STORED
					size = mimetype.size.toLong()
					compressedSize = mimetype.size.toLong()
					this.crc = crc.value
				},
			)
			zip.write(mimetype)
			zip.closeEntry()
			zip.putTextEntry(
				"META-INF/container.xml",
				"""<?xml version="1.0" encoding="UTF-8"?>
					<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
						<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
					</container>""".trimIndent(),
			)
			zip.putTextEntry(
				"OEBPS/content.opf",
				"""<?xml version="1.0" encoding="UTF-8"?>
					<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
						<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
							<dc:title>Fixture Volume</dc:title>
						<dc:language>en</dc:language>
						<dc:creator>Fixture Author</dc:creator>
					</metadata>
						<manifest><item id="chapter" href="Text/chapter1.xhtml" media-type="application/xhtml+xml"/></manifest>
						<spine><itemref idref="chapter"/></spine>
					</package>""".trimIndent(),
			)
			zip.putTextEntry(
				"OEBPS/Text/chapter1.xhtml",
				"""<?xml version="1.0" encoding="UTF-8"?>
					<html xmlns="http://www.w3.org/1999/xhtml">
						<head><title>Chapter One</title></head>
						<body><h1>Chapter One</h1><p>Fixture EPUB chapter text.</p></body>
					</html>""".trimIndent(),
			)
		}
		return output.toByteArray()
	}

	private companion object {
		const val SERIES_ID = 3768
		const val BOOK_ID = 13125

		const val CATALOG_JSON = """{"items":[{"ranobedbId":3768,"cat":"en","title":"Fixture Novel","genres":[],"tags":[]}],"total":1}"""
		const val SERIES_JSON = """{"id":3768,"title":"Fixture Novel","publication_status":"completed","books":[{"id":13125,"title":"Fixture Volume 1","sort_order":1,"c_release_date":20240101}]}"""
		const val BOOK_JSON = """{"id":13125,"title":"Fixture Volume 1","hasEpubMapping":true,"locked":false,"hidden":false}"""

		val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
		val EPUB_MEDIA_TYPE = "application/epub+zip".toMediaType()
	}
}

private fun ZipOutputStream.putTextEntry(path: String, content: String) {
	putNextEntry(ZipEntry(path))
	write(content.toByteArray(Charsets.UTF_8))
	closeEntry()
}
