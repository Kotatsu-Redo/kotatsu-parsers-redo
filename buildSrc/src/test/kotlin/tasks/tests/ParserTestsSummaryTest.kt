package tasks.tests

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ParserTestsSummaryTest {

	@TempDir
	lateinit var tempDir: File

	@Test
	fun preExistingSampledFailuresDoNotBlockVerdictAndSplitTables() {
		val testsDir = setupTestsDir(
			sources = listOf("FLAMECOMICS", "SAMPLED_OK", "SAMPLED_DEAD", "SAMPLED_CF"),
			sampled = listOf("SAMPLED_OK", "SAMPLED_DEAD", "SAMPLED_CF"),
			protectedCount = 0,
		)
		val prResults = File(tempDir, "pr-results").apply { mkdirs() }
		writeSuite(
			File(prResults, "TEST-pr.xml"),
			listOf(
				passCase("list", "FLAMECOMICS"),
				passCase("details", "FLAMECOMICS"),
				passCase("list", "SAMPLED_OK"),
				failCase("list", "SAMPLED_DEAD", "java.net.UnknownHostException", "dead.example"),
				failCase("pages", "SAMPLED_DEAD", "java.util.NoSuchElementException", "List is empty"),
				failCase("list", "SAMPLED_CF", "CloudFlareProtectedException", "Cloudflare"),
			),
		)

		val baselineDir = File(testsDir, "baseline").apply { mkdirs() }
		writeSuite(
			File(baselineDir, "TEST-baseline.xml"),
			listOf(
				failCase("list", "SAMPLED_DEAD", "java.net.UnknownHostException", "dead.example"),
				failCase("pages", "SAMPLED_DEAD", "java.util.NoSuchElementException", "List is empty"),
				failCase("details", "SAMPLED_CF", "CloudFlareProtectedException", "Cloudflare"),
			),
		)

		val selectBaseline = runSelectBaseline(testsDir, prResults)
		assertEquals("SAMPLED_CF,SAMPLED_DEAD", selectBaseline)

		val (verdict, summary) = runSummarize(testsDir, prResults, baselineDir)
		assertEquals("passed", verdict)
		assertTrue(summary.contains("## Changed sources"))
		assertTrue(summary.contains("| FLAMECOMICS | passed |"))
		assertTrue(summary.contains("## Sampled sources"))
		assertTrue(summary.contains("| SAMPLED_OK | passed |"))
		assertTrue(summary.contains("| SAMPLED_DEAD | already failed on master |"))
		assertTrue(summary.contains("| SAMPLED_CF | already Cloudflare on master |"))
		assertTrue(summary.contains("2 sampled sources already failed or blocked on master"))
	}

	@Test
	fun protectedFilesReviewDoesNotBlamePreExistingSampledFailures() {
		val testsDir = setupTestsDir(
			sources = listOf("FLAMECOMICS", "SAMPLED_OK", "SAMPLED_DEAD"),
			sampled = listOf("SAMPLED_OK", "SAMPLED_DEAD"),
			protectedCount = 4,
		)
		val prResults = File(tempDir, "pr-results").apply { mkdirs() }
		writeSuite(
			File(prResults, "TEST-pr.xml"),
			listOf(
				passCase("list", "FLAMECOMICS"),
				passCase("list", "SAMPLED_OK"),
				failCase("list", "SAMPLED_DEAD", "java.net.UnknownHostException", "dead.example"),
			),
		)
		val baselineDir = File(testsDir, "baseline").apply { mkdirs() }
		writeSuite(
			File(baselineDir, "TEST-baseline.xml"),
			listOf(
				failCase("list", "SAMPLED_DEAD", "java.net.UnknownHostException", "dead.example"),
			),
		)

		val (verdict, summary) = runSummarize(testsDir, prResults, baselineDir)
		assertEquals("review", verdict)
		assertTrue(summary.contains("4 files outside the parser sources changed, so a person has to look at it."))
		assertTrue(summary.contains("1 sampled source already failed or blocked on master."))
		assertFalse(summary.contains("did not pass"))
	}

	@Test
	fun sampledRegressionFailsVerdictEvenWhenAnotherTestAlreadyFailedOnMaster() {
		val testsDir = setupTestsDir(
			sources = listOf("FLAMECOMICS", "SAMPLED_REGRESSED"),
			sampled = listOf("SAMPLED_REGRESSED"),
			protectedCount = 0,
		)
		val prResults = File(tempDir, "pr-results").apply { mkdirs() }
		writeSuite(
			File(prResults, "TEST-pr.xml"),
			listOf(
				passCase("list", "FLAMECOMICS"),
				failCase("tags", "SAMPLED_REGRESSED", "java.lang.AssertionError", "No tags found"),
				failCase("pages", "SAMPLED_REGRESSED", "java.lang.AssertionError", "Empty pages"),
			),
		)
		val baselineDir = File(testsDir, "baseline").apply { mkdirs() }
		writeSuite(
			File(baselineDir, "TEST-baseline.xml"),
			listOf(
				failCase("tags", "SAMPLED_REGRESSED", "java.lang.AssertionError", "No tags found"),
				passCase("pages", "SAMPLED_REGRESSED"),
			),
		)

		val (verdict, summary) = runSummarize(testsDir, prResults, baselineDir)
		assertEquals("review", verdict)
		assertTrue(summary.contains("| SAMPLED_REGRESSED | failed (regression) | pages: Empty pages<br>(1 other test also failed on master) |"))
		assertTrue(summary.contains("1 of 1 sampled sources did not pass (1 failed (regression))"))
	}

	@Test
	fun sampledFailureWithoutBaselineRemainsFailSafe() {
		val testsDir = setupTestsDir(
			sources = listOf("FLAMECOMICS", "SAMPLED_DEAD"),
			sampled = listOf("SAMPLED_DEAD"),
			protectedCount = 0,
		)
		val prResults = File(tempDir, "pr-results").apply { mkdirs() }
		writeSuite(
			File(prResults, "TEST-pr.xml"),
			listOf(
				passCase("list", "FLAMECOMICS"),
				failCase("list", "SAMPLED_DEAD", "java.net.UnknownHostException", "dead.example"),
			),
		)

		val (verdict, summary) = runSummarize(testsDir, prResults, File(testsDir, "baseline-missing"))
		assertEquals("review", verdict)
		assertTrue(summary.contains("| SAMPLED_DEAD | failed |"))
		assertTrue(summary.contains("1 of 1 sampled sources did not pass (1 failed)"))
	}

	@Test
	fun onlySharedFileChangedWithAllSampledPreExistingStillRequiresReview() {
		val testsDir = setupTestsDir(
			sources = listOf("SAMPLED_A", "SAMPLED_B"),
			sampled = listOf("SAMPLED_A", "SAMPLED_B"),
			protectedCount = 0,
		)
		val prResults = File(tempDir, "pr-results").apply { mkdirs() }
		writeSuite(
			File(prResults, "TEST-pr.xml"),
			listOf(
				failCase("list", "SAMPLED_A", "java.net.UnknownHostException", "a.example"),
				failCase("list", "SAMPLED_B", "CloudFlareProtectedException", "Cloudflare"),
			),
		)
		val baselineDir = File(testsDir, "baseline").apply { mkdirs() }
		writeSuite(
			File(baselineDir, "TEST-baseline.xml"),
			listOf(
				failCase("list", "SAMPLED_A", "java.net.UnknownHostException", "a.example"),
				failCase("list", "SAMPLED_B", "CloudFlareProtectedException", "Cloudflare"),
			),
		)

		val (verdict, summary) = runSummarize(testsDir, prResults, baselineDir)
		assertEquals("review", verdict)
		assertTrue(summary.contains("none of the 2 sampled sources passed"))
	}

	@Test
	fun backwardCompatibleWhenSampledTxtIsAbsent() {
		val testsDir = setupTestsDir(
			sources = listOf("FLAMECOMICS"),
			sampled = null,
			protectedCount = 0,
		)
		val prResults = File(tempDir, "pr-results").apply { mkdirs() }
		writeSuite(
			File(prResults, "TEST-pr.xml"),
			listOf(passCase("list", "FLAMECOMICS")),
		)

		val (verdict, summary) = runSummarize(testsDir, prResults, File(testsDir, "baseline"))
		assertEquals("passed", verdict)
		assertTrue(summary.contains("## Results"))
		assertFalse(summary.contains("## Sampled sources"))
	}

	private fun setupTestsDir(sources: List<String>, sampled: List<String>?, protectedCount: Int): File {
		val dir = File(tempDir, "parsersTests").apply { mkdirs() }
		File(dir, "sources.txt").writeText(sources.joinToString(","))
		if (sampled != null) {
			File(dir, "sampled.txt").writeText(sampled.joinToString(","))
		}
		File(dir, "plan.md").writeText("## Plan\n\nTest plan")
		File(dir, "selection.properties").writeText(
			"base=abc123\nnothingChanged=false\nuntested=0\nprotected=$protectedCount\n",
		)
		return dir
	}

	private fun runSelectBaseline(testsDir: File, resultsDir: File): String {
		val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
		val task = project.tasks.create("selectBaselineTests", SelectBaselineTestsTask::class.java)
		task.testsDir.set(testsDir)
		task.resultsDir.set(resultsDir)
		task.outputDir.set(testsDir)
		task.run()
		return File(testsDir, "baseline.txt").readText()
	}

	private fun runSummarize(testsDir: File, resultsDir: File, baselineDir: File): Pair<String, String> {
		val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
		val task = project.tasks.create("summarizeParserTests", SummarizeParserTestsTask::class.java)
		task.testsDir.set(testsDir)
		task.resultsDir.set(resultsDir)
		task.baselineResultsDir.set(baselineDir)
		task.removedResultsDir.set(File(testsDir, "removed"))
		task.outputDir.set(testsDir)
		task.run()
		return File(testsDir, "verdict.txt").readText().trim() to File(testsDir, "summary.md").readText()
	}

	private fun writeSuite(file: File, cases: List<String>) {
		val failures = cases.count { "<failure" in it }
		val xml = buildString {
			appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
			appendLine("""<testsuite name="org.koitharu.kotatsu.parsers.MangaParserTest" tests="${cases.size}" failures="$failures" errors="0">""")
			cases.forEach(::appendLine)
			appendLine("</testsuite>")
		}
		file.writeText(xml)
	}

	private fun passCase(testName: String, source: String): String =
		"""  <testcase name="1|$testName|$source" time="0.5"/>"""

	private fun failCase(testName: String, source: String, type: String, message: String): String =
		"""  <testcase name="1|$testName|$source" time="0.5"><failure type="$type" message="$message">$type: $message</failure></testcase>"""
}
