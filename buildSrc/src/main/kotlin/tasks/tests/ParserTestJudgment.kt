package tasks.tests

import org.simpleframework.xml.core.Persister
import tasks.model.TestCase
import tasks.model.TestSuite
import java.io.File

internal const val MAX_MESSAGE_LENGTH = 120
private const val MAX_FAILURES_SHOWN = 8

/**
 * Tests whose failure leaves the source working for whoever reads with it: its icon, the address it is reached at,
 * opening a link to it, a filter by language, a filter by two genres at once. They are noted, and are not a reason to
 * keep a change out.
 */
private val MINOR_TESTS = setOf("favicon", "domain", "link", "locale", "tags_multiple")

/**
 * The same, by what a failure says, in any other test: a cover that does not load, pages of the list that overlap
 * because something was published between the two, a genre that is not capitalized, two chapters with the same
 * number. A picture that does not load in `pages` is not one of them: that is reading.
 */
private val MINOR_FAILURES = listOf(
	"Request failed: ",
	"Wrong response mime type: ",
	"Pages are intersected by ",
	"Not all tags are capitalized",
	"Chapters are not distinct by branch/volume/number",
)

internal enum class SourceResult(val title: String) {
	PASSED("passed"),
	NOTED("passed, with small failures"),
	PRE_EXISTING_FAILED("already failed on master"),
	PRE_EXISTING_CLOUDFLARE("already Cloudflare on master"),
	PRE_EXISTING_AUTH("already sign-in required on master"),
	CLOUDFLARE("Cloudflare"),
	AUTH_REQUIRED("sign-in required"),
	FAILED("failed"),
	REGRESSION_FAILED("failed (regression)"),
	REGRESSION_CLOUDFLARE("Cloudflare (regression)"),
	REGRESSION_AUTH("sign-in required (regression)"),
	NOT_RUN("not run"),
	;

	val isPassing: Boolean
		get() = this == PASSED || this == NOTED

	val isPreExisting: Boolean
		get() = this == PRE_EXISTING_FAILED || this == PRE_EXISTING_CLOUDFLARE || this == PRE_EXISTING_AUTH

	val needsBaselineCheck: Boolean
		get() = this == FAILED || this == CLOUDFLARE || this == AUTH_REQUIRED
}

internal object ParserTestJudgment {

	/** The test cases by source from a directory of JUnit XML files. */
	fun readCases(dir: File): Map<String, List<TestCase>> {
		val serializer = Persister()
		val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".xml") }.orEmpty().sortedBy { it.name }
		return files.flatMap { serializer.read(TestSuite::class.java, it).testCases }
			.filter { it.isValid() }
			.groupBy { it.source }
	}

	fun judge(cases: List<TestCase>): Pair<SourceResult, String> {
		if (cases.isEmpty()) {
			return SourceResult.NOT_RUN to ""
		}
		val failed = cases.filter { it.failure != null }
		if (failed.isEmpty()) {
			return SourceResult.PASSED to ""
		}
		val (small, hard) = failed.partition(::isSmall)
		if (hard.isEmpty()) {
			return SourceResult.NOTED to describeAll(small)
		}
		val kind = when {
			hard.all(::isCloudflare) -> SourceResult.CLOUDFLARE
			hard.all(::isAuthRequired) -> SourceResult.AUTH_REQUIRED
			else -> SourceResult.FAILED
		}
		return kind to describeAll(hard + small)
	}

	/**
	 * Judges a sampled source by comparing its PR test results against a baseline run on `master`.
	 *
	 * - If the PR passed (or only had small failures), no baseline is needed.
	 * - If no baseline results exist for the source, the PR result stands as-is (fail-safe).
	 * - If every hard-failing test on the PR also hard-failed on `master` (or both runs hit Cloudflare / auth),
	 *   the failure is classified as pre-existing on `master` rather than a regression of the PR.
	 * - If at least one hard-failing test on the PR did not hard-fail on `master`, it is flagged as a regression.
	 */
	fun judgeSampled(prCases: List<TestCase>, baselineCases: List<TestCase>?): Pair<SourceResult, String> {
		val pr = judge(prCases)
		if (!pr.first.needsBaselineCheck || baselineCases.isNullOrEmpty()) {
			return pr
		}
		val base = judge(baselineCases)
		if (pr.first == SourceResult.CLOUDFLARE && base.first == SourceResult.CLOUDFLARE) {
			return SourceResult.PRE_EXISTING_CLOUDFLARE to pr.second
		}
		if (pr.first == SourceResult.AUTH_REQUIRED && base.first == SourceResult.AUTH_REQUIRED) {
			return SourceResult.PRE_EXISTING_AUTH to pr.second
		}

		val (prSmall, prHard) = prCases.filter { it.failure != null }.partition(::isSmall)
		val (_, baseHard) = baselineCases.filter { it.failure != null }.partition(::isSmall)
		val baseHardTests = baseHard.mapTo(HashSet()) { it.testName }
		val newHard = prHard.filter { it.testName !in baseHardTests }

		if (newHard.isEmpty()) {
			val preExistingKind = when {
				prHard.all(::isCloudflare) -> SourceResult.PRE_EXISTING_CLOUDFLARE
				prHard.all(::isAuthRequired) -> SourceResult.PRE_EXISTING_AUTH
				else -> SourceResult.PRE_EXISTING_FAILED
			}
			return preExistingKind to describeAll(prHard + prSmall)
		}

		val regressionKind = when {
			newHard.all(::isCloudflare) -> SourceResult.REGRESSION_CLOUDFLARE
			newHard.all(::isAuthRequired) -> SourceResult.REGRESSION_AUTH
			else -> SourceResult.REGRESSION_FAILED
		}
		val preExistingCount = prHard.size - newHard.size
		val baseDescription = describeAll(newHard + prSmall)
		val description = if (preExistingCount > 0) {
			val noun = if (preExistingCount == 1) "other test" else "other tests"
			"$baseDescription<br>($preExistingCount $noun also failed on master)"
		} else {
			baseDescription
		}
		return regressionKind to description
	}

	/** A failure that leaves the source working for whoever reads with it, see [MINOR_TESTS] and [MINOR_FAILURES]. */
	fun isSmall(case: TestCase): Boolean {
		if (case.testName in MINOR_TESTS) {
			return true
		}
		if (case.testName == "pages") {
			return false
		}
		val failure = checkNotNull(case.failure)
		return MINOR_FAILURES.any { failure.message.contains(it) }
	}

	fun isCloudflare(case: TestCase): Boolean {
		val failure = checkNotNull(case.failure)
		return listOf(failure.type, failure.message, failure.text).any { it.contains("CloudFlareProtectedException") }
	}

	fun isAuthRequired(case: TestCase): Boolean {
		val failure = checkNotNull(case.failure)
		return listOf(failure.type, failure.message, failure.text).any { it.contains("AuthRequiredException") }
	}

	fun describeAll(failed: List<TestCase>): String {
		val lines = failed.take(MAX_FAILURES_SHOWN).map { case -> "${case.testName}: ${describe(case)}" }
		val more = failed.size - lines.size
		return (lines + listOfNotNull("and $more more".takeIf { more > 0 })).joinToString("<br>")
	}

	/** The first line of what was said of a failure, short and safe to put in a cell of a table. */
	fun describe(case: TestCase): String {
		val failure = checkNotNull(case.failure)
		val line = failure.message.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
			?: failure.text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
			?: failure.type
		val short = if (line.length > MAX_MESSAGE_LENGTH) line.take(MAX_MESSAGE_LENGTH - 1) + "…" else line
		return short.replace("|", "\\|").replace("<", "&lt;").replace(">", "&gt;")
	}
}
