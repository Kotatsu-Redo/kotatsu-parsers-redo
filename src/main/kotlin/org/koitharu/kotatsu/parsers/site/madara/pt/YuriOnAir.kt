package org.koitharu.kotatsu.parsers.site.madara.pt

import okhttp3.Interceptor
import okhttp3.Response
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser

@MangaSourceParser("YURIONAIR", "Yuri On Air", "pt")
internal class YURIONAIR(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.YURIONAIR, "yurionair.top", 20) {

	override val withoutAjax = true
	override val datePattern = "dd/MM/yyyy"
	override val tagPrefix = "manga-genero/"

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val url = request.url
		if (url.host != "staticflickr.com" && !url.host.endsWith(".staticflickr.com")) {
			return chain.proceed(request)
		}
		// Flickr serves "_o" downsized; "_6k" returns the largest version it holds
		val upgradedPath = url.encodedPath.replace(ORIGINAL_SIZE, "_6k.")
		val upgradedRequest = request.newBuilder()
			.url(url.newBuilder().host("live.staticflickr.com").encodedPath(upgradedPath).build())
			.header("Referer", "https://$domain/")
			.build()
		val response = chain.proceed(upgradedRequest)
		if (response.code != 404 || upgradedPath == url.encodedPath) {
			return response
		}
		response.close()
		val fallbackRequest = upgradedRequest.newBuilder()
			.url(upgradedRequest.url.newBuilder().encodedPath(url.encodedPath).build())
			.build()
		return chain.proceed(fallbackRequest)
	}

	private companion object {
		private val ORIGINAL_SIZE = Regex("_o\\.(?=[a-z]+$)")
	}
}
