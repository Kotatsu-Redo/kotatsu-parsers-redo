package tasks.tests

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Picks which sampled sources failed in the pull request's test run and should be re-tested against `master`
 * (`HEAD~1`) to tell pre-existing site breakage apart from regressions introduced by the pull request.
 */
abstract class SelectBaselineTestsTask : DefaultTask() {

	/** Where selectParserTests wrote `sampled.txt`. */
	@get:Internal
	abstract val testsDir: DirectoryProperty

	/** The JUnit XML of the pull request's test run. */
	@get:Internal
	abstract val resultsDir: DirectoryProperty

	/** Where `baseline.txt` is written. */
	@get:Internal
	abstract val outputDir: DirectoryProperty

	init {
		outputs.upToDateWhen { false }
	}

	@TaskAction
	fun run() {
		val dir = testsDir.get().asFile
		val sampled = File(dir, "sampled.txt").takeIf { it.isFile }?.readText().orEmpty()
			.split(',')
			.map { it.trim() }
			.filter { it.isNotEmpty() }
			.distinct()
			.sorted()
		val cases = if (sampled.isEmpty()) emptyMap() else ParserTestJudgment.readCases(resultsDir.get().asFile)
		val failedSampled = sampled.filter { source ->
			ParserTestJudgment.judge(cases[source].orEmpty()).first.needsBaselineCheck
		}
		val out = outputDir.get().asFile
		out.mkdirs()
		File(out, "baseline.txt").writeText(failedSampled.joinToString(","))
		logger.lifecycle(
			"Sampled sources to check against baseline: ${failedSampled.size} of ${sampled.size}",
		)
	}
}
