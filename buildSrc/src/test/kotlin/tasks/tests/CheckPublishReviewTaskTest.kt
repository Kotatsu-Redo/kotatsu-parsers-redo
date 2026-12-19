package tasks.tests

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CheckPublishReviewTaskTest {

	@TempDir
	lateinit var tempDir: File

	@Test
	fun routineParserChangesAllowAutoPublish() {
		val repo = initRepo()
		writeFile(repo, "${SITE_DIR}en/SampleSite.kt", parserFile("SAMPLE_SITE"))
		writeFile(repo, ".github/summary.yaml", "sources: 1\n")
		val base = commitAll(repo, "base")

		writeFile(repo, "${SITE_DIR}en/SampleSite.kt", parserFile("SAMPLE_SITE", extraLine = "val v = 2"))
		writeFile(repo, "${SITE_DIR}en/NewSite.kt", parserFile("NEW_SITE"))
		writeFile(repo, ".github/summary.yaml", "sources: 2\n")
		writeFile(repo, "docs/NOTES.md", "updated docs\n")
		commitAll(repo, "routine update")

		val (needsReview, reasons) = runCheck(repo, base)
		assertFalse(needsReview, "Expected auto-publish allowed, got:\n$reasons")
	}

	@Test
	fun coreOrProtectedFileRequiresReview() {
		val repo = initRepo()
		writeFile(repo, "${SITE_DIR}en/SampleSite.kt", parserFile("SAMPLE_SITE"))
		writeFile(repo, "src/main/kotlin/org/koitharu/kotatsu/parsers/core/CoreHelper.kt", "class CoreHelper\n")
		val base = commitAll(repo, "base")

		writeFile(repo, "${SITE_DIR}en/SampleSite.kt", parserFile("SAMPLE_SITE", extraLine = "val v = 2"))
		writeFile(repo, "src/main/kotlin/org/koitharu/kotatsu/parsers/core/CoreHelper.kt", "class CoreHelper { val x = 1 }\n")
		commitAll(repo, "touch core")

		val (needsReview, reasons) = runCheck(repo, base)
		assertTrue(needsReview)
		assertTrue(reasons.contains("outside the parser sources"), reasons)
		assertTrue(reasons.contains("CoreHelper.kt"), reasons)
	}

	@Test
	fun deletingUpToLimitIsAllowedAndAboveLimitRequiresReview() {
		val repo = initRepo()
		for (i in 1..4) {
			writeFile(repo, "${SITE_DIR}en/Site$i.kt", parserFile("SITE_$i"))
		}
		val base = commitAll(repo, "base")

		for (i in 1..3) {
			File(repo, "${SITE_DIR}en/Site$i.kt").delete()
		}
		commitAll(repo, "delete 3")

		val (needsReviewThree, reasonsThree) = runCheck(repo, base)
		assertFalse(needsReviewThree, "Expected 3 deletions to be within limit, got:\n$reasonsThree")

		File(repo, "${SITE_DIR}en/Site4.kt").delete()
		commitAll(repo, "delete 4th")

		val (needsReviewFour, reasonsFour) = runCheck(repo, base)
		assertTrue(needsReviewFour)
		assertTrue(reasonsFour.contains("4 files deleted"), reasonsFour)
		assertTrue(reasonsFour.contains("4 parser sources removed"), reasonsFour)
	}

	@Test
	fun addingManyBrokenAnnotationsRequiresReview() {
		val repo = initRepo()
		writeFile(
			repo,
			"${SITE_DIR}all/MultiSite.kt",
			"""
			package org.koitharu.kotatsu.parsers.site.all

			@MangaSourceParser("MULTI_1", "M1", "en")
			class M1

			@MangaSourceParser("MULTI_2", "M2", "en")
			class M2

			@MangaSourceParser("MULTI_3", "M3", "en")
			class M3

			@MangaSourceParser("MULTI_4", "M4", "en")
			class M4
			""".trimIndent() + "\n",
		)
		val base = commitAll(repo, "base")

		writeFile(
			repo,
			"${SITE_DIR}all/MultiSite.kt",
			"""
			package org.koitharu.kotatsu.parsers.site.all

			@Broken
			@MangaSourceParser("MULTI_1", "M1", "en")
			class M1

			@Broken("site closed")
			@MangaSourceParser("MULTI_2", "M2", "en")
			class M2

			@Broken
			@MangaSourceParser("MULTI_3", "M3", "en")
			class M3

			@org.koitharu.kotatsu.parsers.Broken
			@MangaSourceParser("MULTI_4", "M4", "en")
			class M4
			""".trimIndent() + "\n",
		)
		commitAll(repo, "mark 4 broken")

		val (needsReview, reasons) = runCheck(repo, base)
		assertTrue(needsReview)
		assertTrue(reasons.contains("4 sources newly marked `@Broken`"), reasons)
	}

	@Test
	fun alreadyBrokenSourcesAndCommentsOrStringsDoNotCountAsNewlyBroken() {
		val repo = initRepo()
		writeFile(
			repo,
			"${SITE_DIR}all/OldBroken.kt",
			"""
			package org.koitharu.kotatsu.parsers.site.all

			@Broken
			@MangaSourceParser("BROKEN_1", "B1", "en")
			class B1

			@Broken
			@MangaSourceParser("BROKEN_2", "B2", "en")
			class B2

			@Broken
			@MangaSourceParser("BROKEN_3", "B3", "en")
			class B3

			@Broken
			@MangaSourceParser("BROKEN_4", "B4", "en")
			class B4
			""".trimIndent() + "\n",
		)
		val base = commitAll(repo, "base")

		// Edit existing @Broken reasons + add comments/strings mentioning @Broken
		writeFile(
			repo,
			"${SITE_DIR}all/OldBroken.kt",
			"""
			package org.koitharu.kotatsu.parsers.site.all

			// @Broken in comment
			/* @Broken in block comment */
			@Broken("updated reason 1")
			@MangaSourceParser("BROKEN_1", "B1", "en")
			class B1 { val msg = "@Broken in string" }

			@Broken("updated reason 2")
			@MangaSourceParser("BROKEN_2", "B2", "en")
			class B2

			@Broken("updated reason 3")
			@MangaSourceParser("BROKEN_3", "B3", "en")
			class B3

			@Broken("updated reason 4")
			@MangaSourceParser("BROKEN_4", "B4", "en")
			class B4
			""".trimIndent() + "\n",
		)
		commitAll(repo, "edit reasons only")

		val (needsReview, reasons) = runCheck(repo, base)
		assertFalse(needsReview, "Expected existing @Broken edits not to trigger review, got:\n$reasons")
	}

	@Test
	fun removingManySourcesInsideSingleFileRequiresReview() {
		val repo = initRepo()
		writeFile(
			repo,
			"${SITE_DIR}all/MultiSite.kt",
			"""
			package org.koitharu.kotatsu.parsers.site.all

			@MangaSourceParser("KEEP_1", "K1", "en")
			class K1

			@MangaSourceParser("DROP_1", "D1", "en")
			class D1

			@MangaSourceParser("DROP_2", "D2", "en")
			class D2

			@MangaSourceParser("DROP_3", "D3", "en")
			class D3

			@MangaSourceParser("DROP_4", "D4", "en")
			class D4
			""".trimIndent() + "\n",
		)
		val base = commitAll(repo, "base")

		writeFile(
			repo,
			"${SITE_DIR}all/MultiSite.kt",
			"""
			package org.koitharu.kotatsu.parsers.site.all

			@MangaSourceParser("KEEP_1", "K1", "en")
			class K1
			""".trimIndent() + "\n",
		)
		commitAll(repo, "remove 4 sources from one file")

		val (needsReview, reasons) = runCheck(repo, base)
		assertTrue(needsReview)
		assertTrue(reasons.contains("4 parser sources removed"), reasons)
	}

	private fun runCheck(repo: File, baseCommit: String): Pair<Boolean, String> {
		val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
		val outFile = File(tempDir, "out/needsReview.txt")
		val reasonFile = File(tempDir, "out/reasons.md")
		val task = project.tasks.register("checkPublishReviewTest", CheckPublishReviewTask::class.java) {
			bundleUrl.set("https://example.invalid")
			apiVersion.set(2)
			comparedWith.set(baseCommit)
			gitDir.set(repo.absolutePath)
			maxDeletedFiles.set(3)
			maxRemovedSources.set(3)
			maxNewlyBroken.set(3)
			outputFile.set(outFile)
			this.reasonFile.set(reasonFile)
		}.get()
		task.run()
		val raw = outFile.readText().trim()
		assertTrue(raw == "true" || raw == "false", "Unexpected output: $raw")
		return (raw == "true") to reasonFile.readText()
	}

	private fun initRepo(): File {
		val repo = File(tempDir, "repo-${System.nanoTime()}").apply { mkdirs() }
		git(repo, "init")
		git(repo, "config", "user.email", "test@example.com")
		git(repo, "config", "user.name", "Test")
		return repo
	}

	private fun commitAll(repo: File, message: String): String {
		git(repo, "add", "-A")
		git(repo, "commit", "-m", message)
		return git(repo, "rev-parse", "HEAD")
	}

	private fun writeFile(repo: File, relativePath: String, content: String) {
		val file = File(repo, relativePath)
		file.parentFile.mkdirs()
		file.writeText(content)
	}

	private fun parserFile(sourceName: String, broken: Boolean = false, extraLine: String = ""): String = buildString {
		appendLine("package org.koitharu.kotatsu.parsers.site.en")
		appendLine()
		if (broken) appendLine("@Broken")
		appendLine("""@MangaSourceParser("$sourceName", "$sourceName", "en")""")
		appendLine("class $sourceName {")
		if (extraLine.isNotEmpty()) appendLine("\t$extraLine")
		appendLine("}")
	}

	private fun git(repo: File, vararg args: String): String {
		val process = ProcessBuilder("git", *args)
			.directory(repo)
			.redirectErrorStream(true)
			.start()
		val output = process.inputStream.readBytes().toString(Charsets.UTF_8).trim()
		assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")} failed: $output")
		return output
	}
}
