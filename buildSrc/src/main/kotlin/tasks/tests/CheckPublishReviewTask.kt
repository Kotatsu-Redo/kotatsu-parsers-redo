package tasks.tests

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.io.File

private const val REASON_ITEM_LIMIT = 10
private val PUBLISH_REVISION = Regex("[0-9a-f]{7,40}")
private val PUBLISH_COMMIT_NAME = Regex("[0-9A-Za-z._/~^-]{1,200}")
private val PARSER_DECLARATION = Regex("""@MangaSourceParser\(\s*(?:name\s*=\s*)?"([A-Z0-9_]+)"""")
private val BROKEN_USAGE = Regex("""(?<![A-Za-z0-9_])@(?:[A-Za-z0-9_.]+\.)?Broken(?=$|[(\s])""")

/**
 * Decides whether the changes between the last publication and HEAD are routine enough for a trusted non-owner
 * publisher to publish automatically, or suspicious/high-impact enough to require `parsers-bundle-review` approval.
 *
 * Fails closed (`true`) whenever there is no published commit in git history to compare against, whenever any file
 * outside the parser sources/docs changed (core, util, network, contract, build, tests, workflows — same boundary as
 * `.github/CODEOWNERS` and [isFreeToChange]), or whenever deletions / source removals / newly `@Broken` annotations
 * exceed their configured thresholds.
 */
abstract class CheckPublishReviewTask : DefaultTask() {

	/** The directory holding the manifests of publications. */
	@get:Input
	abstract val bundleUrl: Property<String>

	@get:Input
	abstract val apiVersion: Property<Int>

	@get:Input
	@get:Optional
	abstract val publicKey: Property<String>

	/** Optional commit to compare against instead of fetching the last published manifest (for tests or local runs). */
	@get:Input
	@get:Optional
	abstract val comparedWith: Property<String>

	/** Where git is run: the directory of the checkout, whose HEAD is what would be published. */
	@get:Input
	abstract val gitDir: Property<String>

	/** Maximum number of deleted files allowed before requiring manual approval. */
	@get:Input
	abstract val maxDeletedFiles: Property<Int>

	/** Maximum number of removed `@MangaSourceParser` sources allowed before requiring manual approval. */
	@get:Input
	abstract val maxRemovedSources: Property<Int>

	/** Maximum number of newly `@Broken` sources allowed before requiring manual approval. */
	@get:Input
	abstract val maxNewlyBroken: Property<Int>

	/** Writes `true` if manual approval is required for a trusted non-owner publisher, or `false` if auto-publish is safe. */
	@get:OutputFile
	abstract val outputFile: RegularFileProperty

	/** Writes a markdown summary explaining the decision. */
	@get:OutputFile
	abstract val reasonFile: RegularFileProperty

	init {
		// Depends on git and on the network, which Gradle does not look at
		outputs.upToDateWhen { false }
	}

	@TaskAction
	fun run() {
		val directory = File(gitDir.get())
		val (needsReview, summary) = evaluate(directory)
		outputFile.get().asFile.apply {
			parentFile.mkdirs()
			writeText(needsReview.toString())
		}
		reasonFile.get().asFile.apply {
			parentFile.mkdirs()
			writeText(summary)
		}
		if (needsReview) {
			logger.lifecycle("Auto-publish check: manual review REQUIRED.\n$summary")
		} else {
			logger.lifecycle("Auto-publish check: changes are within routine parser-only limits.")
		}
	}

	private fun evaluate(directory: File): Pair<Boolean, String> {
		val baseResolution = resolveBaseCommit(directory)
		if (baseResolution.commit == null) {
			val reason = baseResolution.failureReason ?: "Could not determine the last published commit."
			return true to buildSummary(base = null, reasons = listOf(reason))
		}
		val base = baseResolution.commit

		val changed = diffFiles(directory, base, "d")
		val deleted = diffFiles(directory, base, "D")
		val allTouched = (changed + deleted).distinct().sorted()

		val reasons = ArrayList<String>()

		val protectedFiles = allTouched.filterNot(::isFreeToChange)
		if (protectedFiles.isNotEmpty()) {
			val plural = if (protectedFiles.size == 1) "file" else "files"
			reasons += "${protectedFiles.size} $plural outside the parser sources changed (core/contract/build/workflow/test): " +
				formatSample(protectedFiles)
		}

		val deletedLimit = maxDeletedFiles.get().coerceAtLeast(0)
		val distinctDeleted = deleted.distinct().sorted()
		if (distinctDeleted.size > deletedLimit) {
			reasons += "${distinctDeleted.size} files deleted (auto-publish limit: $deletedLimit): " +
				formatSample(distinctDeleted)
		}

		val oldSources = LinkedHashMap<String, Boolean>()
		val newSources = LinkedHashMap<String, Boolean>()
		var totalOldBroken = 0
		var totalNewBroken = 0

		for (file in allTouched) {
			if (!file.startsWith(SITE_DIR) || !file.endsWith(".kt")) continue
			val oldText = gitOptional(directory, "show", "$base:./$file")
			val newText = gitOptional(directory, "show", "HEAD:./$file")
			if (oldText != null) {
				val stripped = stripComments(oldText)
				for ((name, isBroken) in declaredSources(stripped)) {
					oldSources[name] = isBroken
				}
				totalOldBroken += countBrokenAnnotations(stripped)
			}
			if (newText != null) {
				val stripped = stripComments(newText)
				for ((name, isBroken) in declaredSources(stripped)) {
					newSources[name] = isBroken
				}
				totalNewBroken += countBrokenAnnotations(stripped)
			}
		}

		val removedSources = oldSources.keys.filter { it !in newSources }.sorted()
		val removedLimit = maxRemovedSources.get().coerceAtLeast(0)
		if (removedSources.size > removedLimit) {
			reasons += "${removedSources.size} parser sources removed (auto-publish limit: $removedLimit): " +
				formatSample(removedSources)
		}

		val newlyBrokenSources = newSources.entries
			.filter { (name, isBroken) -> isBroken && oldSources[name] != true }
			.map { it.key }
			.sorted()
		val rawAddedBroken = (totalNewBroken - totalOldBroken).coerceAtLeast(0)
		val effectiveNewlyBroken = maxOf(newlyBrokenSources.size, rawAddedBroken)
		val brokenLimit = maxNewlyBroken.get().coerceAtLeast(0)
		if (effectiveNewlyBroken > brokenLimit) {
			val details = if (newlyBrokenSources.isNotEmpty()) {
				": ${formatSample(newlyBrokenSources)}"
			} else {
				""
			}
			reasons += "$effectiveNewlyBroken sources newly marked `@Broken` (auto-publish limit: $brokenLimit)$details"
		}

		val needsReview = reasons.isNotEmpty()
		return needsReview to buildSummary(base = base, reasons = reasons)
	}

	private class BaseResolution(val commit: String?, val failureReason: String? = null)

	private fun resolveBaseCommit(directory: File): BaseResolution {
		val explicit = comparedWith.orNull?.takeIf { it.isNotBlank() }
		if (explicit != null) {
			if (explicit.startsWith("-") || !PUBLISH_COMMIT_NAME.matches(explicit)) {
				throw GradleException("`$explicit` does not look like a commit: give `comparedWith` a commit hash, tag, or branch")
			}
			val resolved = gitOptional(directory, "rev-parse", "--verify", "--quiet", "$explicit^{commit}")
				?: throw GradleException("`comparedWith` ($explicit) is not a commit of the repository in $directory")
			return BaseResolution(resolved)
		}

		val published = fetchPublication(bundleUrl.get(), apiVersion.get(), publicKey.orNull)
			?: return BaseResolution(null, "No prior publication was found to compare against.")

		if (gitRequired(directory, "rev-parse", "--is-shallow-repository") != "false") {
			throw GradleException(
				"The checkout in $directory is shallow, or not a git repository, so the published revision ${published.revision} " +
					"cannot be looked for in it: check out with the full history (fetch-depth: 0).",
			)
		}

		val revision = published.revision
		val commit = if (PUBLISH_REVISION.matches(revision)) {
			gitOptional(directory, "rev-parse", "--verify", "--quiet", "$revision^{commit}")
		} else {
			null
		}
		if (commit == null) {
			return BaseResolution(
				null,
				"The last published revision `$revision` is not in this repository's history, so changes cannot be inspected.",
			)
		}
		return BaseResolution(commit)
	}

	private fun diffFiles(directory: File, base: String, filter: String): List<String> {
		val output = gitRequired(
			directory, "-c", "core.quotepath=false", "diff", "--name-only", "--relative", "-z", "--no-renames",
			"--diff-filter=$filter", base, "HEAD",
		)
		return output.split('\u0000').filter { it.isNotEmpty() }
	}

	private fun buildSummary(base: String?, reasons: List<String>): String = buildString {
		appendLine("### Trusted publisher auto-publish check")
		appendLine()
		if (reasons.isEmpty()) {
			appendLine("Changes since `${base?.take(10) ?: "unknown"}` are routine parser-source updates within auto-publish limits.")
		} else {
			val baseNote = if (base != null) " since `${base.take(10)}`" else ""
			appendLine("Manual approval (`parsers-bundle-review`) is required for non-owner runs$baseNote:")
			appendLine()
			for (reason in reasons) {
				appendLine("- $reason")
			}
		}
	}

	private fun formatSample(items: List<String>): String {
		val shown = items.take(REASON_ITEM_LIMIT).joinToString(", ") { "`$it`" }
		val remaining = items.size - REASON_ITEM_LIMIT
		return if (remaining > 0) "$shown, and $remaining more" else shown
	}

	private fun gitRequired(directory: File, vararg args: String): String {
		val (exitCode, output) = git(directory, *args)
		if (exitCode != 0) {
			throw GradleException("git ${args.joinToString(" ")} failed with exit code $exitCode in $directory")
		}
		return output
	}

	private fun gitOptional(directory: File, vararg args: String): String? {
		val (exitCode, output) = git(directory, *args)
		return if (exitCode == 0) output else null
	}

	private fun git(directory: File, vararg args: String): Pair<Int, String> {
		try {
			val process = ProcessBuilder("git", *args)
				.directory(directory)
				.redirectError(ProcessBuilder.Redirect.DISCARD)
				.start()
			val output = process.inputStream.readBytes().toString(Charsets.UTF_8).trimEnd('\n', '\r')
			return process.waitFor() to output
		} catch (e: java.io.IOException) {
			throw GradleException("git could not be run in $directory: $e", e)
		}
	}

	companion object {
		/**
		 * Extracts every `@MangaSourceParser` declared in [strippedText] (already stripped of comments) along with
		 * whether a `@Broken` annotation stands on the same declaration.
		 */
		internal fun declaredSources(strippedText: String): List<Pair<String, Boolean>> {
			val lines = strippedText.split('\n').map { it.trim() }
			fun standsWithAnnotations(line: String) = line.startsWith("@") || line.isEmpty()

			return PARSER_DECLARATION.findAll(strippedText).map { match ->
				val startLine = strippedText.substring(0, match.range.first).count { it == '\n' }
				val closeParen = findClosingParen(strippedText, strippedText.indexOf('(', match.range.first))
				val endOffset = if (closeParen >= 0) closeParen else match.range.last
				val endLine = strippedText.substring(0, endOffset).count { it == '\n' }

				var first = startLine
				while (first > 0 && standsWithAnnotations(lines[first - 1])) first--
				var last = endLine
				while (last < lines.size - 1 && standsWithAnnotations(lines[last + 1])) last++

				val isBroken = (first..last).any { BROKEN_USAGE.containsMatchIn(lines[it]) }
				match.groupValues[1] to isBroken
			}.distinct().toList()
		}

		private fun findClosingParen(text: String, openIndex: Int): Int {
			if (openIndex < 0) return -1
			var depth = 0
			var inString = false
			var escape = false
			var i = openIndex
			while (i < text.length) {
				val c = text[i]
				if (inString) {
					if (escape) {
						escape = false
					} else if (c == '\\') {
						escape = true
					} else if (c == '"') {
						inString = false
					}
				} else {
					when (c) {
						'"' -> inString = true
						'(' -> depth++
						')' -> {
							depth--
							if (depth == 0) return i
						}
					}
				}
				i++
			}
			return -1
		}

		internal fun countBrokenAnnotations(strippedText: String): Int {
			val withoutStrings = blankStringContents(strippedText)
			return BROKEN_USAGE.findAll(withoutStrings).count()
		}

		private fun blankStringContents(text: String): String {
			val out = StringBuilder(text.length)
			var i = 0
			val n = text.length
			while (i < n) {
				val c = text[i]
				when {
					c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"' -> {
						out.append("\"\"\"")
						i += 3
						while (i < n) {
							if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
								out.append("\"\"\"")
								i += 3
								break
							}
							out.append(if (text[i] == '\n') '\n' else ' ')
							i++
						}
					}
					c == '"' -> {
						out.append('"')
						i++
						var escape = false
						while (i < n) {
							val sc = text[i]
							i++
							if (escape) {
								escape = false
								out.append(' ')
							} else if (sc == '\\') {
								escape = true
								out.append(' ')
							} else if (sc == '"') {
								out.append('"')
								break
							} else {
								out.append(if (sc == '\n') '\n' else ' ')
							}
						}
					}
					else -> {
						out.append(c)
						i++
					}
				}
			}
			return out.toString()
		}

		/** Replaces Kotlin line and block comments with spaces while preserving newlines and string literals. */
		internal fun stripComments(text: String): String {
			val out = StringBuilder(text.length)
			var i = 0
			val n = text.length
			while (i < n) {
				val c = text[i]
				val next = if (i + 1 < n) text[i + 1] else '\u0000'
				when {
					// Triple-quoted string
					c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"' -> {
						out.append("\"\"\"")
						i += 3
						while (i < n) {
							if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
								out.append("\"\"\"")
								i += 3
								break
							}
							out.append(text[i])
							i++
						}
					}
					// Normal string literal
					c == '"' -> {
						out.append(c)
						i++
						var escape = false
						while (i < n) {
							val sc = text[i]
							out.append(sc)
							i++
							if (escape) {
								escape = false
							} else if (sc == '\\') {
								escape = true
							} else if (sc == '"') {
								break
							}
						}
					}
					// Line comment
					c == '/' && next == '/' -> {
						while (i < n && text[i] != '\n') {
							out.append(' ')
							i++
						}
					}
					// Block comment (supports nesting as in Kotlin)
					c == '/' && next == '*' -> {
						var depth = 1
						out.append("  ")
						i += 2
						while (i < n && depth > 0) {
							if (text[i] == '/' && i + 1 < n && text[i + 1] == '*') {
								depth++
								out.append("  ")
								i += 2
							} else if (text[i] == '*' && i + 1 < n && text[i + 1] == '/') {
								depth--
								out.append("  ")
								i += 2
							} else {
								out.append(if (text[i] == '\n') '\n' else ' ')
								i++
							}
						}
					}
					else -> {
						out.append(c)
						i++
					}
				}
			}
			return out.toString()
		}
	}
}
