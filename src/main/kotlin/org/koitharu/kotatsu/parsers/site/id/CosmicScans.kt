package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getBooleanOrDefault
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import java.io.IOException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@MangaSourceParser("COSMIC_SCANS", "CosmicScans.id", "id")
internal class CosmicScans(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.COSMIC_SCANS, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("04.cosmicscans.to", "02.cosmicscans.to", "01.cosmicscans.to")

	private val apiUrl = "https://cdncid.csmcscns.id/v1/manga"

	override val sourceLocale: Locale = Locale.ENGLISH

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			// The search endpoint matches creator names as well as titles, so
			// tapping an author resolves through the very same query.
			isAuthorSearchSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = GENRES.mapTo(LinkedHashSet(GENRES.size)) { (title, slug) ->
			MangaTag(key = slug, title = title, source = source)
		},
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
			MangaState.ABANDONED,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	override suspend fun getFavicons(): Favicons = Favicons(
		listOf(
			Favicon(
				url = FAVICON_URL,
				size = 192,
				rel = null,
			),
		),
		domain,
	)

	private val apiHeaders
		get() = getRequestHeaders().newBuilder()
			.set("Origin", "https://$domain")
			.set("Referer", "https://$domain/")
			.build()

	/**
	 * The listing endpoints page by passing back the `nextCursor` of the
	 * previous response, so the cursor for page N is only known once page N-1
	 * has been read.
	 */
	private val cursors = ConcurrentHashMap<String, String>()

	private val imageSessionMutex = Mutex()

	private val imageSessions = object : LinkedHashMap<String, ImageSession>(16, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageSession>?): Boolean = size > 16
	}

	private var failedImageSession: FailedImageSession? = null

	private var imageConfig: ImageConfig? = null

	@Volatile
	private var cachedImgPass: String? = null

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val firstSegment = link.pathSegments.firstOrNull()
		if (firstSegment != "series" && firstSegment != "manga") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		return resolver.resolveManga(
			this,
			url = "/series/$slug",
			id = generateUid(slug),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		// An author lookup goes through the same keyword search.
		val query = filter.query?.nullIfEmpty() ?: filter.author?.nullIfEmpty()

		if (query != null) {
			// The search endpoint answers with every match at once, uncursored.
			if (page > 1) {
				return emptyList()
			}
			val url = "$apiUrl/search".toHttpUrl().newBuilder()
				.addQueryParameter("limit", "48")
				.addQueryParameter("q", query)
				.build()
			val wantedTags = filter.tags.mapTo(HashSet(filter.tags.size)) { it.title.lowercase(Locale.ENGLISH) }
			val wantedState = filter.states.oneOrThrowIfMany()
			return webClient.httpGet(url, apiHeaders).parseJson()
				.optJSONArray("data")
				?.mapJSONNotNull { it.toManga() }
				.orEmpty()
				.filter { manga ->
					(wantedState == null || manga.state == wantedState) &&
						(wantedTags.isEmpty() || wantedTags.all { wanted ->
							manga.tags.any { it.title.lowercase(Locale.ENGLISH) == wanted }
						})
				}
		}

		val orderBy = when (order) {
			SortOrder.UPDATED -> "update"
			SortOrder.POPULARITY -> "popular"
			SortOrder.NEWEST -> "added"
			SortOrder.ALPHABETICAL -> "az"
			SortOrder.ALPHABETICAL_DESC -> "za"
			else -> "update"
		}
		val statusParam = filter.states.oneOrThrowIfMany()?.let { state ->
			when (state) {
				MangaState.ONGOING -> "Ongoing"
				MangaState.FINISHED -> "Completed"
				MangaState.PAUSED -> "Hiatus"
				MangaState.ABANDONED -> "Dropped"
				else -> return emptyList()
			}
		}
		val typeParam = filter.types.oneOrThrowIfMany()?.let { type ->
			when (type) {
				ContentType.MANGA -> "Manga"
				ContentType.MANHWA -> "Manhwa"
				ContentType.MANHUA -> "Manhua"
				else -> return emptyList()
			}
		}
		val tagSlugs = filter.tags.map { it.key }.sorted()
		val cursorKey = "$orderBy:${statusParam.orEmpty()}:${typeParam.orEmpty()}:${tagSlugs.joinToString(",")}"
		val cursor = if (page > 1) cursors["$cursorKey:$page"] ?: return emptyList() else null

		val url = "$apiUrl/filter".toHttpUrl().newBuilder()
			.addQueryParameter("limit", pageSize.toString())
			.addQueryParameter("order_by", orderBy)
			.apply {
				statusParam?.let { addQueryParameter("release_status", it) }
				typeParam?.let { addQueryParameter("type_manga", it) }
				tagSlugs.forEach { addQueryParameter("genres_slug", it) }
				cursor?.let { addQueryParameter("after", it) }
			}
			.build()

		val response = webClient.httpGet(url, apiHeaders).parseJson()
		val cursorObj = response.optJSONObject("cursor")
		val nextCursor = cursorObj?.getStringOrNull("nextCursor")
		if (nextCursor != null && cursorObj.getBooleanOrDefault("hasNext", true)) {
			cursors["$cursorKey:${page + 1}"] = nextCursor
		}
		return response.optJSONArray("data")
			?.mapJSONNotNull { it.toManga() }
			.orEmpty()
	}

	private fun JSONObject.toManga(): Manga? {
		val slug = getStringOrNull("slug") ?: return null
		val title = getStringOrNull("title") ?: return null
		return Manga(
			id = generateUid(slug),
			url = "/series/$slug",
			publicUrl = "https://$domain/series/$slug",
			title = title,
			altTitles = emptySet(),
			coverUrl = getStringOrNull("cover"),
			largeCoverUrl = getStringOrNull("big_cover") ?: getStringOrNull("cover"),
			authors = setOfNotNull(getStringOrNull("author").realName()),
			description = getStringOrNull("sinopsis"),
			tags = optJSONArray("genres").toTags() + optJSONArray("genre").toTags(),
			state = parseState(getStringOrNull("status")),
			rating = getStringOrNull("rating")?.toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN,
			contentRating = null,
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url
			.removePrefix("/manga/")
			.removePrefix("/series/")
			.trimEnd('/')
			.substringAfterLast('/')
		val data = webClient.httpGet("$apiUrl/mangaDetail/$slug", apiHeaders).parseJson()
			.optJSONObject("data")
			?: return manga

		val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}
		val seenSlugs = HashSet<String>()
		val chapters = data.optJSONArray("chapters")?.mapJSONNotNull { item ->
			val chapterSlug = item.getStringOrNull("slug") ?: return@mapJSONNotNull null
			if (item.getStringOrNull("redirect_link") != null) {
				return@mapJSONNotNull null
			}
			val numberText = item.getStringOrNull("chapterNum").orEmpty()
			val number = CHAPTER_NUMBER_REGEX.find(numberText)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
			if (!seenSlugs.add(chapterSlug)) {
				return@mapJSONNotNull null
			}
			MangaChapter(
				id = generateUid(chapterSlug),
				title = numberText.nullIfEmpty()?.let { "Chapter $it" },
				number = number,
				volume = 0,
				url = "/chapter/$chapterSlug",
				scanlator = null,
				uploadDate = dateFormat.parseSafe(item.getStringOrNull("time")),
				branch = null,
				source = source,
			)
		}
			?.sortedBy { it.number }
			.orEmpty()

		return manga.copy(
			title = data.getStringOrNull("title") ?: manga.title,
			coverUrl = data.getStringOrNull("cover") ?: manga.coverUrl,
			largeCoverUrl = data.getStringOrNull("big_cover")
				?: data.getStringOrNull("cover")
				?: manga.largeCoverUrl
				?: manga.coverUrl,
			description = data.getStringOrNull("sinopsis") ?: manga.description,
			authors = setOfNotNull(
				data.getStringOrNull("author").realName(),
				data.getStringOrNull("artist").realName(),
			).ifEmpty { manga.authors },
			tags = (data.optJSONArray("genre").toTags() + data.optJSONArray("genres").toTags())
				.ifEmpty { manga.tags },
			state = parseState(data.getStringOrNull("status")) ?: manga.state,
			rating = data.getStringOrNull("rating")?.toFloatOrNull()?.div(10f) ?: manga.rating,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val slug = chapter.url.removeSuffix("/").substringAfterLast('/')
		val data = webClient.httpGet("$apiUrl/readingPage/$slug", apiHeaders).parseJson()
			.optJSONObject("data")
			?: return emptyList()
		if (data.getStringOrNull("redirect_link") != null) {
			return emptyList()
		}
		val session = imageSession(slug)
		return List(session.pageCount) { index ->
			val pageUrl = "https://$PAGE_HOST/$slug/$index"
			MangaPage(
				id = generateUid("$slug/$index"),
				url = pageUrl,
				preview = null,
				source = source,
			)
		}
	}

	// Stable page urls: the site's image tokens expire within minutes of being minted
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		if (request.url.host != PAGE_HOST) {
			return chain.proceed(request)
		}
		val slug = request.url.pathSegments[0]
		val index = request.url.pathSegments[1].toInt()

		val session = requestImageSession(slug, rejected = null)
		val response = chain.proceed(
			request.newBuilder()
				.url(session.imageUrl(slug, index))
				.header("Origin", "https://$domain")
				.header("Referer", "https://$domain/")
				.build(),
		)
		if (response.code != 403) {
			return response
		}

		response.close()
		val renewed = requestImageSession(slug, rejected = session)
		return chain.proceed(
			request.newBuilder()
				.url(renewed.imageUrl(slug, index))
				.header("Origin", "https://$domain")
				.header("Referer", "https://$domain/")
				.build(),
		)
	}

	private fun requestImageSession(slug: String, rejected: ImageSession?): ImageSession = try {
		runBlocking { imageSession(slug, rejected) }
	} catch (e: IOException) {
		throw e
	} catch (e: Exception) {
		throw IOException(e.message, e)
	}

	// One session per chapter like the site's reader; a failed attempt replays for 10 s
	private suspend fun imageSession(slug: String, rejected: ImageSession? = null): ImageSession =
		imageSessionMutex.withLock {
			imageSessions[slug]?.takeIf { it !== rejected }?.let { return it }

			val now = System.currentTimeMillis()
			failedImageSession
				?.takeIf { it.slug == slug && now - it.failedAtMs < FAILED_SESSION_COOLDOWN_MS }
				?.let { throw it.error }

			try {
				val config = imageConfig?.takeIf { rejected == null } ?: fetchImageConfig().also { imageConfig = it }
				val keys = ImageSessionKeys()
				val pass = if (config.protectionEnabled) {
					if (rejected != null) {
						cachedImgPass = null
					}
					resolveImgPass()
				} else {
					null
				}
				if (config.protectionEnabled && pass == null) {
					context.requestCloudflareVerification(this, "https://$domain/chapter/$slug")
				}
				val body = JSONObject().apply {
					if (pass != null) {
						put("pass", pass)
					} else {
						put("turnstile_token", "dev-bypass")
					}
					put("chapter_slug", slug)
					put("pub", keys.publicKey)
					put("dev", keys.deviceKey)
				}
				val sessionJson = try {
					webClient.httpPost("$apiUrl/img/session".toHttpUrl(), body, apiHeaders)
						.parseJson()
						.optJSONObject("data")
						?: throw ParseException("Missing image session data", "$apiUrl/img/session")
				} catch (e: HttpStatusException) {
					if (pass != null && (e.statusCode == 400 || e.statusCode == 403)) {
						cachedImgPass = null
						context.requestCloudflareVerification(this, "https://$domain/chapter/$slug")
					}
					throw e
				}
				sessionJson.getStringOrNull("pass")?.let { cachedImgPass = it }
				val sealedJson = sessionJson.optJSONObject("sealed")
					?: throw ParseException("Missing sealed image session keys", "$apiUrl/img/session")
				val sealed = SealedImageSession(
					sessionId = sessionJson.getStringOrNull("sessionId")
						?: throw ParseException("Missing sessionId", "$apiUrl/img/session"),
					publicKey = sealedJson.getStringOrNull("pub")
						?: throw ParseException("Missing server public key", "$apiUrl/img/session"),
					nonce = sealedJson.getStringOrNull("iv")
						?: throw ParseException("Missing session nonce", "$apiUrl/img/session"),
					ciphertext = sealedJson.getStringOrNull("ct")
						?: throw ParseException("Missing session ciphertext", "$apiUrl/img/session"),
					version = sessionJson.getIntOrDefault("v", 1),
				)
				keys.open(sealed).also { imageSessions[slug] = it }
			} catch (e: kotlinx.coroutines.CancellationException) {
				// Not a failure of the session: the next attempt must try again, not rethrow this
				throw e
			} catch (e: Exception) {
				failedImageSession = FailedImageSession(slug, now, e)
				throw e
			}
		}

	private suspend fun resolveImgPass(): String? {
		cachedImgPass?.let { return it }
		val raw = runCatchingCancellable {
			context.evaluateJs("https://$domain/", "localStorage.getItem('cosmic_img_pass')", 5_000L)
		}.getOrNull() ?: return null
		val cleaned = raw.trim().removeSurrounding("\"").nullIfEmpty()
		if (cleaned == null || cleaned == "null" || cleaned == "undefined") {
			return null
		}
		cachedImgPass = cleaned
		return cleaned
	}

	private suspend fun fetchImageConfig(): ImageConfig {
		val data = webClient.httpGet("$apiUrl/img/config", apiHeaders).parseJson()
			.optJSONObject("data")
			?: throw ParseException("Missing image config data", "$apiUrl/img/config")
		return ImageConfig(
			protectionEnabled = data.getBooleanOrDefault("protectionEnabled", false),
		)
	}

	private fun ImageSession.imageUrl(slug: String, index: Int): String = "$apiUrl/img/r/${token(slug, index)}"

	private fun JSONArray?.toTags(): Set<MangaTag> {
		if (this == null) return emptySet()
		return (0 until length()).mapNotNullTo(LinkedHashSet()) { i ->
			val title = optString(i).trim().nullIfEmpty() ?: return@mapNotNullTo null
			val key = GENRE_SLUGS[title.lowercase(Locale.ENGLISH)]
				?: title.lowercase(Locale.ENGLISH).replace(' ', '-')
			MangaTag(key = key, title = title, source = source)
		}
	}

	/** Creator fields carry placeholders like "-" when nobody is credited. */
	private fun String?.realName(): String? = this?.trim()
		?.takeIf { it.isNotEmpty() && it.lowercase(Locale.ENGLISH) !in CREATOR_PLACEHOLDERS }

	private fun parseState(value: String?): MangaState? = when (value?.lowercase(Locale.ENGLISH)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete" -> MangaState.FINISHED
		"hiatus", "on hiatus", "on-hold", "on hold" -> MangaState.PAUSED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private class ImageConfig(
		val protectionEnabled: Boolean,
	)

	private class FailedImageSession(
		val slug: String,
		val failedAtMs: Long,
		val error: Exception,
	)

	private class SealedImageSession(
		val sessionId: String,
		val publicKey: String,
		val nonce: String,
		val ciphertext: String,
		val version: Int,
	)

	private class ImageSession(
		private val sessionId: String,
		private val signKey: ByteArray,
		private val maskKey: ByteArray,
		val pageCount: Int,
		private val version: Int,
		private val deviceKey: PrivateKey,
	) {
		// Display page to the index the server serves it under
		private val realIndices: IntArray = run {
			val traps = if (version >= 2) trapIndices(pageCount) else emptyList()
			val order = if (version == 3) shuffledOrder(pageCount) else IntArray(pageCount) { it }
			val inverse = IntArray(pageCount).also { inv -> order.forEachIndexed { i, page -> inv[page] = i } }
			IntArray(pageCount) { page ->
				traps.fold(inverse[page]) { index, trap -> if (trap <= index) index + 1 else index }
			}
		}

		fun token(slug: String, page: Int): String {
			val index = realIndices[page]
			val masked = "$slug:$index:${System.currentTimeMillis()}".encodeToByteArray().xorInPlace(maskKey)
			val token = "$sessionId.${masked.hmacSha256(signKey).base64Url()}.${masked.base64Url()}"
			if (version != 3) return token
			val signature = Signature.getInstance("SHA256withECDSA").run {
				initSign(deviceKey)
				update(masked)
				sign()
			}
			return "$token.${signature.derToRaw().base64Url()}"
		}

		private fun trapIndices(count: Int): List<Int> {
			if (count < 3) return emptyList()
			val hash = "trap".encodeToByteArray().hmacSha256(signKey)
			return List(1 + hash.uByte(0) % 2) {
				1 + hash.readUShortBigEndian(1 + 2 * it) % (count - 1)
			}.distinct().sorted()
		}

		private fun shuffledOrder(count: Int): IntArray {
			val stream = generateSequence(0, Int::inc)
				.flatMap { "shuf|$it".encodeToByteArray().hmacSha256(signKey).asSequence() }
				.take(2 * count)
				.toList()
				.toByteArray()
			val order = IntArray(count) { it }
			for (i in count - 1 downTo 1) {
				val j = stream.readUShortBigEndian(2 * i) % (i + 1)
				order[i] = order[j].also { order[j] = order[i] }
			}
			return order
		}

		// DER ECDSA signature to the raw r || s WebCrypto produces
		private fun ByteArray.derToRaw(): ByteArray {
			val rLength = uByte(3)
			val r = copyOfRange(4, 4 + rLength)
			val s = copyOfRange(6 + rLength, 6 + rLength + uByte(5 + rLength))
			return BigInteger(1, r).toFixed32() + BigInteger(1, s).toFixed32()
		}
	}

	private class ImageSessionKeys {
		private val exchange = newKeyPair()
		private val device = newKeyPair()

		val publicKey: String = publicKeyToRaw(exchange.public as ECPublicKey).base64Url()
		val deviceKey: String = device.public.encoded.base64Url()

		fun open(session: SealedImageSession): ImageSession {
			val shared = KeyAgreement.getInstance("ECDH").run {
				init(exchange.private)
				doPhase(rawToPublicKey(session.publicKey.decodeBase64Url()), true)
				generateSecret()
			}
			val sessionId = session.sessionId.encodeToByteArray()
			val aesKey = hkdfSha256(shared, sessionId)
			val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
				init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, session.nonce.decodeBase64Url()))
				updateAAD(sessionId)
				doFinal(session.ciphertext.decodeBase64Url())
			}
			require(plain.size == 66) { "Invalid image session payload" }
			return ImageSession(
				sessionId = session.sessionId,
				signKey = plain.copyOfRange(0, 32),
				maskKey = plain.copyOfRange(32, 64),
				pageCount = plain.readUShortBigEndian(64),
				version = session.version,
				deviceKey = device.private,
			)
		}

		private companion object {
			private const val CURVE_NAME = "secp256r1"
			private val HKDF_INFO = "cosmic-img-axis".encodeToByteArray()

			private fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC")
				.apply { initialize(ECGenParameterSpec(CURVE_NAME)) }
				.generateKeyPair()

			private fun publicKeyToRaw(publicKey: ECPublicKey): ByteArray = byteArrayOf(4) +
				publicKey.w.affineX.toFixed32() +
				publicKey.w.affineY.toFixed32()

			private fun rawToPublicKey(raw: ByteArray): ECPublicKey {
				require(raw.size == 65 && raw[0] == 0x04.toByte()) { "Invalid P-256 raw public key" }
				val params = AlgorithmParameters.getInstance("EC").apply {
					init(ECGenParameterSpec(CURVE_NAME))
				}.getParameterSpec(ECParameterSpec::class.java)
				val x = BigInteger(1, raw.copyOfRange(1, 33))
				val y = BigInteger(1, raw.copyOfRange(33, 65))
				val p = (params.curve.field as ECFieldFp).p
				require(y * y % p == (x * x * x + params.curve.a * x + params.curve.b) % p) {
					"Invalid P-256 raw public key: point is not on the curve"
				}
				return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
			}

			private fun hkdfSha256(ikm: ByteArray, salt: ByteArray): ByteArray {
				val mac = Mac.getInstance("HmacSHA256")
				val effectiveSalt = salt.takeIf { it.isNotEmpty() } ?: ByteArray(mac.macLength)
				mac.init(SecretKeySpec(effectiveSalt, "HmacSHA256"))
				val prk = mac.doFinal(ikm)
				mac.init(SecretKeySpec(prk, "HmacSHA256"))
				mac.update(HKDF_INFO)
				mac.update(1.toByte())
				return mac.doFinal()
			}
		}
	}

	private companion object {
		private const val PAGE_HOST = "cosmicscans.invalid"
		private const val FAILED_SESSION_COOLDOWN_MS = 10_000L
		private const val FAVICON_URL =
			"https://raw.githubusercontent.com/keiyoushi/extensions-source/main/src/id/cosmicscansid/res/mipmap-xxxhdpi/ic_launcher.png"

		/** Leading value of a chapter label such as "530.5 HBD". */
		private val CHAPTER_NUMBER_REGEX = Regex("""^\s*(\d+(?:\.\d+)?)""")

		private val CREATOR_PLACEHOLDERS = setOf("-", "--", "?", "n/a", "na", "unknown", "null")

		private val GENRES = listOf(
			"Action" to "action",
			"Adventure" to "adventure",
			"Comedy" to "comedy",
			"Cultivation" to "cultivation",
			"Delinquent" to "delinquent",
			"Drama" to "drama",
			"Ecchi" to "ecchi",
			"Fantasy" to "fantasy",
			"Harem" to "harem",
			"Historical" to "historical",
			"Horror" to "horror",
			"Isekai" to "isekai",
			"Martial Arts" to "martial-arts",
			"Murim" to "murim",
			"Mystery" to "mystery",
			"Psychological" to "psychological",
			"Reincarnation" to "reincarnation",
			"Returner" to "returner",
			"Revenge" to "revenge",
			"Romance" to "romance",
			"School Life" to "school-life",
			"Sci-Fi" to "sci-fi",
			"Seinen" to "seinen",
			"Shoujo" to "shoujo",
			"Shounen" to "shounen",
			"Slice of Life" to "slice-of-life",
			"Sports" to "sports",
			"Supernatural" to "supernatural",
			"System" to "system",
			"Thriller" to "thriller",
			"Tragedy" to "tragedy",
		)

		private val GENRE_SLUGS = GENRES.associate { (title, slug) -> title.lowercase(Locale.ENGLISH) to slug }

		private fun ByteArray.uByte(at: Int): Int = this[at].toInt() and 0xFF

		private fun ByteArray.readUShortBigEndian(offset: Int): Int =
			(uByte(offset) shl 8) or uByte(offset + 1)

		private fun ByteArray.xorInPlace(key: ByteArray): ByteArray {
			for (i in indices) {
				this[i] = (this[i].toInt() xor key[i % key.size].toInt()).toByte()
			}
			return this
		}

		private fun ByteArray.hmacSha256(key: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
			init(SecretKeySpec(key, "HmacSHA256"))
			doFinal(this@hmacSha256)
		}

		private fun BigInteger.toFixed32(): ByteArray {
			val raw = toByteArray()
			return when {
				raw.size == 32 -> raw
				raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
				else -> ByteArray(32 - raw.size) + raw
			}
		}

		private fun ByteArray.base64Url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

		private fun String.decodeBase64Url(): ByteArray = Base64.getUrlDecoder().decode(this)
	}
}
