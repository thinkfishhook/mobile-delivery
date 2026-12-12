package delivery

import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import kotlin.io.path.*
import kotlinx.serialization.json.*

// Runs one pipeline stage on a clean snapshot of an exact commit and reports it so the result is
// readable from a phone: the job is the stage, one headline annotation says what failed, and the
// job summary says what the failure blocks. Logs and structured evidence stay in artifacts.
class StageRun(
    private val root: Path,
    private val config: DeliveryConfig,
    private val commands: Commands,
    private val env: Map<String, String>,
    private val applications: Path = Path.of("/Applications"),
) {
    fun output(stage: PipelineStage): Path = root.resolve("build/pipeline/${stage.key}")

    fun run(stage: PipelineStage, sha: String) {
        val checks = config.verification.checks(stage)
        val output = output(stage)
        output.toFile().deleteRecursively()
        diskSpaceWarning(env["RUNNER_NAME"], freeBytes())?.let {
            annotate(Annotation("warning", it, stage.title))
            stepSummary("\n> [!WARNING]\n> $it\n")
        }
        if (checks.isEmpty()) {
            passed(stage, sha, "No ${stage.title.lowercase()} checks are configured.")
            return
        }
        try {
            val stageEnv = if (env["GITHUB_ACTIONS"] == "true") env else localXcode()
            GitSource(root, config, commands, "HEAD").snapshot(sha) { checkout ->
                Verification(config, commands, stageEnv, annotateTests = false)
                    .verify(checkout, output, checks)
            }
        } catch (error: Exception) {
            failed(stage, sha, error)
            throw error
        } finally {
            // In Actions the runnerCleanup step does this after evidence is retained.
            if (env["GITHUB_ACTIONS"] != "true") removeFinishedSnapshotDerivedData(env, commands)
        }
        val tests = runCatching {
            json
                .parseToJsonElement(output.resolve("tests.json").readText())
                .jsonObject
                .values
                .sumOf { it.jsonObject.getValue("tests").jsonPrimitive.int }
        }
            .getOrDefault(0)
        fun count(number: Int, noun: String) = "$number $noun${if (number == 1) "" else "s"}"
        val quarantined =
            if (checks.quarantine.isEmpty()) "" else "; ${checks.quarantine.size} quarantined"
        passed(
            stage,
            sha,
            "${count(checks.commands.size, "command")} passed; ${count(tests, "test")} passed$quarantined.",
            checks.quarantine,
        )
    }

    // In Actions the select-xcode step exports DEVELOPER_DIR. On a Mac whose default Xcode is not
    // the configured one, use the matching installed Xcode, as that step would.
    private fun localXcode(): Map<String, String> {
        val current =
            commands.execute(listOf("xcodebuild", "-version"), env = buildEnvironment(env))
        val version = current.stdout.lineSequence().firstOrNull().orEmpty().trim()
        if (current.exit != 0 || version == "Xcode ${config.xcode}") return env
        val search = findXcode(config, commands, env, applications)
        val directory =
            search.directory
                ?: throw IllegalStateException(
                    "Xcode ${config.xcode} from .github/delivery.json is not installed on this Mac. Install it as /Applications/Xcode_${config.xcode}.app, or change `xcode` in .github/delivery.json.\nInstalled:\n${search.installed.joinToString("\n") { "- $it" }.ifEmpty { "- none under $applications" }}"
                )
        println("Using Xcode ${config.xcode} at $directory; the default is $version.")
        return env + ("DEVELOPER_DIR" to directory)
    }

    private fun passed(
        stage: PipelineStage,
        sha: String,
        detail: String,
        quarantine: List<QuarantinedTest> = emptyList(),
    ) {
        writeStageResult(root, stage, sha, "passed", detail)
        println("${stage.title} passed on $sha. $detail")
        writeRunSummary(
            root,
            env,
            RunSummary("completed", "${stage.title} passed on $sha", emptyList(), emptyList()),
            stepSummary = false,
        )
        val quarantined =
            if (quarantine.isEmpty()) ""
            else
                "\nQuarantined, not run:\n\n" +
                    quarantine.joinToString("") { "- `${it.test}`: ${it.reason}\n" }
        stepSummary(
            "\n## ${stage.title}: passed\n\nCommit `${sha.take(12)}`: $detail\n$quarantined"
        )
    }

    private fun failed(stage: PipelineStage, sha: String, error: Exception) {
        val failure = error as? VerificationFailure
        val headline = stageHeadline(error, env["RUNNER_NAME"], freeBytes())
        writeStageResult(root, stage, sha, "failed", headline)
        annotate(Annotation("error", headline, stage.title))
        annotateTestFailures(failure?.testFailures.orEmpty())
        writeRunSummary(
            root,
            env,
            RunSummary(
                "failed",
                "${stage.title} failed on $sha: $headline",
                listOf(stage.blocks),
                emptyList(),
                testFailures = failure?.testFailures.orEmpty(),
                failingCommand = failure?.failingCommand,
                verificationFailureKind = failure?.kind,
            ),
            stepSummary = false,
        )
        stepSummary(
            buildString {
                append("\n## ${stage.title}: failed\n\n")
                append("Commit `${sha.take(12)}`: ${summaryCell(headline)}\n\n")
                append("### What this blocks\n\n${stage.blocks}\n")
                append(failureTable(failure?.testFailures.orEmpty()))
                append(
                    "\nLogs, test reports and `run-summary.json` are in this run's stage evidence artifact.\n"
                )
            }
        )
    }

    private fun stepSummary(text: String) = appendStepSummary(env, text)

    private fun freeBytes(): Long = root.toFile().usableSpace
}

internal fun appendStepSummary(env: Map<String, String>, text: String) {
    env["GITHUB_STEP_SUMMARY"]?.let {
        Path.of(it).writeText(text, options = arrayOf(CREATE, APPEND))
    }
}

internal fun stageResult(root: Path, stage: PipelineJob): Path =
    root.resolve("build/pipeline/${stage.key}/result.json")

// Structured stage evidence for agents: which commit, which result, and the one-line headline.
internal fun writeStageResult(
    root: Path,
    stage: PipelineJob,
    sha: String,
    result: String,
    headline: String,
) {
    val file = stageResult(root, stage)
    file.parent.createDirectories()
    file.writeText(
        json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("stage", stage.title)
                put("sha", sha)
                put("result", result)
                put("headline", headline)
            },
        ) + "\n"
    )
}

// The composite's last step reports a stage that stopped before it could report itself, such as
// a failed Xcode selection, so the failed job still has a stage headline and what it blocks.
internal fun summarizeStage(root: Path, env: Map<String, String>, stage: PipelineJob) {
    if (stageResult(root, stage).exists()) return
    when (env["DELIVERY_PHASE_OUTCOME"]) {
        "failure" -> {
            val headline = stage.stopped
            annotate(Annotation("error", headline, stage.title))
            appendStepSummary(
                env,
                "\n## ${stage.title}: failed\n\n$headline.\n\n### What this blocks\n\n${stage.blocks}\n",
            )
        }
        "cancelled" ->
            appendStepSummary(
                env,
                "\n## ${stage.title}: cancelled\n\nThe job was cancelled before the stage reported a result.\n",
            )
    }
}

// One line naming what failed: the failing tests when there are any, else the failing command.
internal fun stageHeadline(
    error: Throwable,
    runner: String? = null,
    freeBytes: Long? = null,
): String {
    val failure = error as? VerificationFailure
    val tests = failure?.testFailures.orEmpty().map { shortTestName(it.test) }.distinct()
    val command = failure?.failingCommand
    val cause =
        failure
            ?.takeIf { it.kind == FailureKind.INFRASTRUCTURE }
            ?.let { infrastructureCause(it.failingCommand?.tail.orEmpty(), it.testFailures) }
    val line =
        when {
            cause != null ->
                "Runner ${runner?.let { "$it " }.orEmpty()}needs attention: $cause" +
                    freeBytes?.let { " (${gigabytes(it)})" }.orEmpty()
            tests.isNotEmpty() ->
                "${tests.size} failing test${if (tests.size == 1) "" else "s"}: " +
                    tests.take(3).joinToString(", ") +
                    if (tests.size > 3) " and ${tests.size - 3} more" else ""
            command != null ->
                "${command.command.take(120)} failed${command.exit?.let { " (exit $it)" }.orEmpty()}"
            else -> {
                val message = error.displayMessage().orEmpty().lineSequence().first()
                testGateHeadline(message) ?: message
            }
        }
    return line.replace(Regex("[\\r\\n]+"), " ").take(300)
}

// The test gate counts tests, failures, errors and skips; a phone reader needs the words.
private fun testGateHeadline(message: String): String? {
    val match =
        Regex("Test gate failed: (.+): \\[(\\d+), (\\d+), (\\d+), (\\d+)]").find(message)
            ?: return null
    val (path, tests, failed, errored, skipped) = match.destructured
    val report = path.substringAfterLast('/')
    if (tests.toInt() <= 0) return "$report: no tests ran; the test gate needs at least one"
    val counted =
        listOf(failed to "failed", errored to "errored", skipped to "skipped")
            .filter { it.first.toInt() > 0 }
            .map { "${it.first} ${it.second}" }
    val words =
        if (counted.size <= 1) counted.joinToString()
        else counted.dropLast(1).joinToString(", ") + " and " + counted.last()
    return "$report: $words of $tests tests; the test gate requires every test to run and pass"
}

// Drop the package of a JUnit class and the bundle of an Xcode test identifier.
internal fun shortTestName(test: String): String =
    if ('/' in test) test.split('/').takeLast(2).joinToString("/")
    else test.replace(Regex("^(?:[a-z_][a-z0-9_]*\\.)+"), "")

// The commit a stage verifies: an explicit commit, the pull request head, the pushed commit, or
// HEAD locally. Pull requests use the head commit so signoff and the stage name the same tree.
internal fun subjectSha(
    root: Path,
    commands: Commands,
    env: Map<String, String>,
    requested: String?,
): String {
    val candidate =
        requested?.takeIf { it.isNotBlank() }
            ?: pullRequest(env)?.get("head")?.jsonObject?.get("sha")?.jsonPrimitive?.content
            ?: env["GITHUB_SHA"]?.takeIf { it.isNotBlank() }
            ?: "HEAD"
    if (Regex("[a-f0-9]{40}").matches(candidate)) return candidate
    val resolved =
        commands
            .run(
                listOf("git", "rev-parse", "--verify", "$candidate^{commit}"),
                cwd = root,
                env = buildEnvironment(env),
            )
            .trim()
    require(Regex("[a-f0-9]{40}").matches(resolved)) { "Cannot resolve $candidate to a commit" }
    return resolved
}

internal fun pullRequest(env: Map<String, String>): JsonObject? {
    if (env["GITHUB_EVENT_NAME"]?.startsWith("pull_request") != true) return null
    val path =
        requireNotNull(env["GITHUB_EVENT_PATH"]) { "Pull request events need GITHUB_EVENT_PATH" }
    return json.parseToJsonElement(Path.of(path).readText()).jsonObject["pull_request"]?.jsonObject
}
