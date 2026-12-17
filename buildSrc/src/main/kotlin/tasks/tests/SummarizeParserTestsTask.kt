package tasks.tests

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import tasks.model.Failure
import tasks.model.TestCase
import java.io.File
import java.util.Properties

/**
 * What says a site is gone, in the failure of the test that lists its manga: its name is not known any more, the page
 * of the list is not there, what is there is not what the parser reads, or it lists nothing. Anything else that test
 * fails of says nothing of that: a refusal, a time-out, a picture that does not load, a sign-in asked for.
 */
private val SITE_GONE = Regex(
	"""java\.net\.UnknownHostException|parsers\.exception\.(NotFound|Parse)Exception|Status=(404|410)\b|""" +
		"""Manga list for 'list' is empty""",
)

/** What a test that works on one manga of the list fails of when there was none to take: the list came back empty. */
private const val NO_MANGA_TO_TAKE = "java.util.NoSuchElementException"

/** The tests that only pass with a list of manga in hand: one of them passing says the list came back. */
private val NEED_A_LIST = setOf("details", "pages", "link", "search", "tags", "tags_multiple")

/**
 * Reads how the live tests of the sources selectParserTests chose went, and says whether a person has to look at it
 * before the change is merged.
 *
 * It never fails because tests failed: that is what it reports. A failure caused by Cloudflare is told apart because
 * it says something about the site and about where the tests run, and nothing about the code. Small failures, see
 * [ParserTestJudgment.isSmall], are shown and let through.
 *
 * When a shared base class, helper, or core file changed, sampled sources that failed on the pull request may be
 * re-tested against `master` ([baselineResultsDir]). Failures that reproduce on `master` are reported as pre-existing
 * and do not block the verdict, while new regressions still fail the check.
 *
 * A source that a pull request removes cannot be tested in it, so it is judged by a run made as the base commit has it
 * ([removedResultsDir]): its removal is vouched for only when that run shows its site to be gone. A source that works,
 * and one the tests could not reach, are for a person to look at.
 *
 * So is any change outside the parser sources (the tests, the build, the workflows, the core): no result vouches for
 * it, however good.
 */
abstract class SummarizeParserTestsTask : DefaultTask() {

	/** Where selectParserTests wrote, and where this writes. */
	@get:Internal
	abstract val testsDir: DirectoryProperty

	/** The JUnit XML of the test task. */
	@get:Internal
	abstract val resultsDir: DirectoryProperty

	/** The JUnit XML of the baseline run for failed sampled sources, made in a checkout of the base commit. It may not exist. */
	@get:Internal
	abstract val baselineResultsDir: DirectoryProperty

	/** The JUnit XML of the run for the removed sources, made in a checkout of the base commit. It may not exist. */
	@get:Internal
	abstract val removedResultsDir: DirectoryProperty

	@get:Internal
	abstract val outputDir: DirectoryProperty

	init {
		outputs.upToDateWhen { false }
	}

	private enum class Removal(val title: String) {
		GONE("no longer works"),
		WORKS("still works"),
		LISTS("still lists manga"),
		CLOUDFLARE("Cloudflare"),
		UNCLEAR("cannot be told"),
		NOT_RUN("not run"),
	}

	@TaskAction
	fun run() {
		val dir = testsDir.get().asFile
		val sourcesFile = requireFile(dir, "sources.txt")
		val planFile = requireFile(dir, "plan.md")
		val selectionFile = requireFile(dir, "selection.properties")
		val selected = sourcesFile.readText().split(',').map { it.trim() }.filter { it.isNotEmpty() }
		val sampledSet = File(dir, "sampled.txt").takeIf { it.isFile }?.readText().orEmpty()
			.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
		val changedSources = selected.filter { it !in sampledSet }
		val sampledSources = selected.filter { it in sampledSet }

		val selectionProperties = Properties().apply { selectionFile.reader().use(::load) }
		val nothingChanged = selectionProperties.getProperty("nothingChanged")?.trim() == "true"
		val untested = selectionProperties.getProperty("untested")?.trim()?.toIntOrNull() ?: 0
		// Written by every selection since it was added, and a selection without it is not trusted with a green check
		val outsideSources = selectionProperties.getProperty("protected")?.trim()?.toIntOrNull()
			?: throw GradleException("$selectionFile does not say what changed outside the sources: run selectParserTests again")
		val plan = planFile.readText().trimEnd()
		// Outputs of older versions have no such file
		val removed = File(dir, "removed.txt").takeIf { it.isFile }?.readText().orEmpty()
			.split(',').map { it.trim() }.filter { it.isNotEmpty() }

		val cases = if (selected.isEmpty()) emptyMap() else ParserTestJudgment.readCases(resultsDir.get().asFile)
		val baselineDir = baselineResultsDir.orNull?.asFile
		val baselineCases = if (sampledSources.isEmpty() || baselineDir == null || !baselineDir.isDirectory) {
			emptyMap()
		} else {
			ParserTestJudgment.readCases(baselineDir)
		}

		val changedRows = changedSources.map { source -> source to ParserTestJudgment.judge(cases[source].orEmpty()) }
		val sampledRows = sampledSources.map { source ->
			source to ParserTestJudgment.judgeSampled(cases[source].orEmpty(), baselineCases[source])
		}
		val allRows = changedRows + sampledRows

		val changedNotPassed = changedRows.filter { !it.second.first.isPassing }
		val sampledFailed = sampledRows.filter { !it.second.first.isPassing && !it.second.first.isPreExisting }
		val sampledPreExisting = sampledRows.filter { it.second.first.isPreExisting }
		val noSampledVerified = changedRows.isEmpty() && sampledRows.isNotEmpty() &&
			sampledRows.none { it.second.first.isPassing }
		val noted = allRows.count { it.second.first == SourceResult.NOTED }

		val removedCases = if (removed.isEmpty()) emptyMap() else ParserTestJudgment.readCases(removedResultsDir.get().asFile)
		val removedRows = removed.map { source -> source to judgeRemoved(removedCases[source].orEmpty()) }
		val notGone = removedRows.filter { it.second.first != Removal.GONE }

		val verdict = when {
			outsideSources > 0 -> "review"
			nothingChanged -> "nothing"
			changedNotPassed.isEmpty() && sampledFailed.isEmpty() && !noSampledVerified &&
				untested == 0 && notGone.isEmpty() -> "passed"
			else -> "review"
		}

		val summary = buildString {
			appendLine("# Parser tests")
			appendLine()
			appendLine(plan)
			appendLine()
			if (sampledRows.isEmpty()) {
				if (changedRows.isNotEmpty()) {
					appendResultsTable("Results", changedRows)
				}
			} else {
				if (changedRows.isNotEmpty()) {
					appendResultsTable("Changed sources", changedRows)
				}
				appendResultsTable("Sampled sources", sampledRows)
			}
			if (removedRows.isNotEmpty()) {
				appendLine("## Removed sources")
				appendLine()
				appendLine("| Source | As it was | What that says |")
				appendLine("| --- | --- | --- |")
				for ((source, result) in removedRows) {
					appendLine("| $source | ${result.first.title} | ${result.second} |")
				}
				appendLine()
			}
			val removedWork = if (removedRows.size == 1) "the one removed source no longer works" else
				"the ${removedRows.size} removed sources no longer work"
			val passingCount = allRows.count { it.second.first.isPassing }
			val passedSmall = when {
				noted == 0 -> ""
				passingCount == 1 -> ", with small failures"
				else -> " ($noted with small failures)"
			}
			val preExistingNote = if (sampledPreExisting.isEmpty()) {
				""
			} else {
				val noun = if (sampledPreExisting.size == 1) "sampled source" else "sampled sources"
				" (${sampledPreExisting.size} $noun already failed or blocked on master)"
			}
			appendLine(
				when {
					verdict == "nothing" -> "Nothing that goes into the parsers changed, so there was nothing to test."
					verdict == "passed" && allRows.isEmpty() ->
						if (removedRows.isEmpty()) "No source needed testing." else "No source needed testing, and $removedWork."
					verdict == "passed" && passingCount == 1 && sampledPreExisting.isEmpty() ->
						if (removedRows.isEmpty()) "The one tested source passed$passedSmall." else
							"The one tested source passed$passedSmall, and $removedWork."
					verdict == "passed" -> {
						val passedText = if (sampledPreExisting.isEmpty()) {
							"All ${allRows.size} tested sources passed$passedSmall"
						} else {
							val noun = if (passingCount == 1) "source" else "sources"
							"$passingCount tested $noun passed$passedSmall$preExistingNote"
						}
						if (removedRows.isEmpty()) "$passedText." else "$passedText, and $removedWork."
					}
					else -> {
						val reasons = ArrayList<String>()
						if (outsideSources > 0) {
							reasons += if (outsideSources == 1) "1 file outside the parser sources changed" else
								"$outsideSources files outside the parser sources changed"
						}
						if (changedNotPassed.isNotEmpty()) {
							val label = if (sampledRows.isEmpty()) "tested sources" else "changed sources"
							reasons += "${changedNotPassed.size} of ${changedRows.size} $label did not pass (${countFailures(changedRows)})"
						}
						if (sampledFailed.isNotEmpty()) {
							reasons += "${sampledFailed.size} of ${sampledRows.size} sampled sources did not pass (${countFailures(sampledRows)})"
						}
						if (noSampledVerified) {
							reasons += "none of the ${sampledRows.size} sampled sources passed"
						}
						if (untested > 0) {
							reasons += if (untested == 1) "1 change could not be tested" else "$untested changes could not be tested"
						}
						if (notGone.isNotEmpty()) {
							reasons += "${notGone.size} of ${removedRows.size} removed " +
								"${if (removedRows.size == 1) "source" else "sources"} " +
								"${if (notGone.size == 1) "still works" else "still work"} or could not be judged"
						}
						val reviewLine = "${reasons.joinToString(" and ")}, so a person has to look at it."
						if (sampledPreExisting.isNotEmpty()) {
							val noun = if (sampledPreExisting.size == 1) "sampled source" else "sampled sources"
							"$reviewLine ${sampledPreExisting.size} $noun already failed or blocked on master."
						} else {
							reviewLine
						}
					}
				},
			)
		}
		val out = outputDir.get().asFile
		out.mkdirs()
		File(out, "verdict.txt").writeText(verdict)
		File(out, "summary.md").writeText(summary)
		logger.lifecycle("Verdict: $verdict")
	}

	private fun StringBuilder.appendResultsTable(title: String, rows: List<Pair<String, Pair<SourceResult, String>>>) {
		appendLine("## $title")
		appendLine()
		appendLine("| Source | Result | What failed |")
		appendLine("| --- | --- | --- |")
		for ((source, result) in rows) {
			appendLine("| $source | ${result.first.title} | ${result.second} |")
		}
		appendLine()
	}

	private fun countFailures(rows: List<Pair<String, Pair<SourceResult, String>>>): String {
		return SourceResult.entries
			.filter { !it.isPassing && !it.isPreExisting }
			.mapNotNull { kind ->
				rows.count { it.second.first == kind }.takeIf { it > 0 }?.let { "$it ${kind.title}" }
			}
			.joinToString(", ")
	}

	private fun requireFile(dir: File, name: String): File {
		return File(dir, name).takeIf { it.isFile }
			?: throw GradleException("${File(dir, name)} is missing: run selectParserTests first")
	}

	/**
	 * What a removed source was. The test that lists its manga failing is not enough to say it no longer works: that
	 * test also loads a picture, and fails of a site that refuses the tests or asks to sign in. The removal is
	 * vouched for only on a sign that the site is gone, see [SITE_GONE], and never when a test that needs a list of
	 * manga passed, whatever else failed.
	 */
	private fun judgeRemoved(cases: List<TestCase>): Pair<Removal, String> {
		val list = cases.firstOrNull { it.testName == "list" } ?: return Removal.NOT_RUN to ""
		val failed = cases.filter { it.failure != null }
		if (failed.isEmpty()) {
			return Removal.WORKS to "its tests pass: removing it takes away a source that works"
		}
		val failure = list.failure
		if (failure == null || cases.any { it.testName in NEED_A_LIST && it.failure == null }) {
			return Removal.LISTS to ParserTestJudgment.describeAll(failed)
		}
		if (ParserTestJudgment.isCloudflare(list)) {
			return Removal.CLOUDFLARE to "cannot be told from here"
		}
		// The tests that take one manga of the list have to say the same: a list that came back whole, with a picture
		// on a host that is gone, fails the first test in the very way a site that is gone does
		val takingOne = cases.filter { it.testName == "details" || it.testName == "link" }
		val isGone = showsSiteGone(failure) && takingOne.isNotEmpty() && takingOne.all { case ->
			case.failure?.let { showsSiteGone(it) || it.type == NO_MANGA_TO_TAKE } == true
		}
		if (isGone) {
			return Removal.GONE to ParserTestJudgment.describe(list)
		}
		// Refused, timed out, asked to sign in: the site may well be there for a phone
		return Removal.UNCLEAR to ParserTestJudgment.describe(list)
	}

	private fun showsSiteGone(failure: Failure): Boolean {
		return SITE_GONE.containsMatchIn(failure.type) || SITE_GONE.containsMatchIn(failure.message)
	}
}
