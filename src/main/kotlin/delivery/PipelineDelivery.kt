package delivery

import java.nio.file.Path
import kotlinx.serialization.json.*

// A failure only the owner can repair: a switch, a missing secret or the integration branch.
// `fix` becomes the incident's next step; a rerun alone would fail the same way.
internal open class OwnerAction(
    message: String,
    val fix: String = "$message Then use Re-run failed jobs; the stages do not run again.",
) : IllegalArgumentException(message)

internal const val CREDENTIALS_DOC =
    "https://github.com/thinkfishhook/mobile-delivery/blob/trunk/docs/common-workflow.md#credentials"

// GitHub passes an unset secret as an empty string and silently creates a missing environment, so
// an absent credential is found by name before Package or Deploy internal reads or reserves
// anything.
internal class MissingCredentials(val job: DeliveryJob, val names: List<String>) :
    OwnerAction(
        "`$DELIVERY_ENVIRONMENT` environment is missing ${spoken(names)}. Fish Hook apps keep signing credentials in the `$DELIVERY_ENVIRONMENT` environment.",
        "Set each of these in the `$DELIVERY_ENVIRONMENT` environment as docs/credentials.md shows: ${spoken(names)}. Then use Re-run failed jobs; the stages do not run again.",
    )

private fun spoken(items: List<String>) =
    if (items.size <= 1) items.joinToString()
    else items.dropLast(1).joinToString(", ") + " and " + items.last()

// The Common Workflow numbers every build `<commit count>.<attempt>`. A delivery.json that
// configures
// another numbering contradicts it; saying `commit_count` is accepted.
internal fun numberingConflict(root: Path, env: Map<String, String>): String? {
    val name = env["DELIVERY_CONFIG"]?.takeIf { it.isNotBlank() } ?: DeliveryConfig.DEFAULT_PATH
    val configured =
        json
            .parseToJsonElement(root.resolve(name).toFile().readText())
            .jsonObject["build_numbering"]
            ?.jsonPrimitive
            ?.content ?: return null
    if (configured == "commit_count") return null
    return "`$name` sets `build_numbering` to `$configured`, but the Common Workflow numbers every build `<commit count>.<attempt>`. Remove `build_numbering`."
}

// Each credential the job binds, by the secret name the owner sets: the named secrets, then each
// declared build file input and extension profile inside IOS_BUILD_FILES and IOS_EMBEDDED_PROFILES.
internal fun missingCredentials(
    job: DeliveryJob,
    config: DeliveryConfig,
    env: Map<String, String>,
): List<String> {
    val discover = job == DeliveryJob.PACKAGE && config.ios.discoverProfiles(env)
    val named =
        when (job) {
            DeliveryJob.PACKAGE -> appleSecrets + if (discover) identitySecrets else signingSecrets
            DeliveryJob.DEPLOY_INTERNAL -> appleSecrets + "IOS_RECEIPT_TOKEN"
        }
    val missing = named.filter { env[it].isNullOrBlank() }.map { "`$it`" }
    if (job != DeliveryJob.PACKAGE) return missing
    return missing +
        entries(
            "IOS_BUILD_FILES",
            env[BUILD_FILES_INPUT],
            config.buildFiles.map { it.input },
            "build file inputs",
        ) +
        entries(
            "IOS_EMBEDDED_PROFILES",
            env[EMBEDDED_PROFILES],
            if (discover) emptyList() else config.ios.embeddedTargets.map { it.bundleId },
            "extension profiles",
        )
}

private fun entries(secret: String, raw: String?, keys: List<String>, what: String): List<String> {
    if (keys.isEmpty()) return emptyList()
    val values =
        try {
            json.parseToJsonElement(raw.orEmpty().ifBlank { "{}" }) as JsonObject
        } catch (_: Exception) {
            return listOf("`$secret` (not a JSON object of $what)")
        }
    return keys.mapNotNull { key ->
        val value = (values[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        when {
            value.isNullOrBlank() -> "`$secret` entry `$key`"
            runCatching { decodeBase64Secret(value) }.isFailure ->
                "`$secret` entry `$key` (not base64)"
            else -> null
        }
    }
}

// The stage jobs of this run do not prove this commit passed every stage.
internal class NotACandidate(message: String) : IllegalArgumentException(message)

// The Common Workflow gates Package and Deploy internal on the existing switch, validated as gate
// does.
internal fun deliverySwitch(env: Map<String, String>): Boolean {
    val value = env["IOS_DELIVERY_ENABLED"]
    if (value !in setOf("true", "false"))
        throw OwnerAction(
            "IOS_DELIVERY_ENABLED must be exactly true or false; found '${value ?: "unset"}'. Set the repository or ios-delivery environment variable explicitly."
        )
    return value == "true"
}

// One line naming what failed. Owner repairs say so first; anything else names the failure and
// the job to rerun, which reruns only that job.
internal fun deliveryHeadline(job: DeliveryJob, error: Throwable): String {
    val line =
        error.displayMessage().orEmpty().lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: error::class.simpleName.orEmpty()
    val headline =
        when (error) {
            is CredentialProblem,
            is OwnerAction,
            is InvalidReceiptName -> "Owner action: $line"
            is NotACandidate -> "Not a Candidate: $line"
            else -> "$line; rerun ${job.title}"
        }
    return headline.replace(Regex("[\\r\\n]+"), " ").take(300)
}

// The job summary and annotations of Package and Deploy internal, readable from a phone.
internal class DeliveryReport(
    private val root: Path,
    private val env: Map<String, String>,
    private val job: DeliveryJob,
) {
    private fun outputs(values: Map<String, String>) {
        env["GITHUB_OUTPUT"]?.let { writeEnvironment(values, Path.of(it)) }
    }

    private fun short(sha: String) = sha.take(12)

    fun disabled(sha: String) {
        val reason =
            "Delivery disabled: set IOS_DELIVERY_ENABLED=true in repository or ios-delivery environment variables when ready."
        annotate(Annotation("notice", reason, job.title))
        finish(sha, "skipped", reason, "skipped: delivery disabled", reason)
    }

    fun superseded(sha: String, branch: String, tip: String) {
        val reason =
            "Skipped: superseded. ${short(sha)} is no longer the $branch tip (now ${short(tip)}); the newer commit's Common Workflow delivers instead."
        annotate(Annotation("notice", reason, job.title))
        finish(
            sha,
            "skipped",
            reason,
            "skipped: superseded",
            "No longer the `$branch` tip (now `${short(tip)}`). Nothing was reserved or uploaded.",
        )
    }

    fun passed(sha: String, detail: String) {
        println("${job.title} passed on $sha. $detail")
        outputs(mapOf(job.flag to "true"))
        writeStageResult(root, job, sha, "passed", detail)
        writeRunSummary(
            root,
            env,
            RunSummary(
                "completed",
                "${job.title} passed on $sha: $detail",
                emptyList(),
                emptyList(),
            ),
            stepSummary = false,
        )
        appendStepSummary(env, "\n## ${job.title}: passed\n\nCommit `${short(sha)}`: $detail\n")
    }

    fun failed(sha: String, error: Throwable) {
        val headline = deliveryHeadline(job, error)
        annotate(Annotation("error", headline, job.title))
        // Machine markers for failure reporting follow the headline.
        when (error) {
            is CredentialProblem -> {
                annotate(Annotation("error", error.secret, "mobile-delivery-owner"))
                annotate(Annotation("warning", error.message!!))
            }
            is InvalidReceiptName ->
                annotate(Annotation("error", "RECEIPT_RECORD", "mobile-delivery-owner"))
            is OwnerAction -> annotate(Annotation("notice", error.fix, "mobile-delivery-next"))
        }
        outputs(mapOf(job.flag to "false"))
        writeStageResult(root, job, sha, "failed", headline)
        if (error is MissingCredentials) {
            writeRunSummary(
                root,
                env,
                RunSummary(
                    "failed",
                    "${job.title} failed on $sha: $headline",
                    listOf(job.blocks),
                    emptyList(),
                ),
                stepSummary = false,
            )
            appendStepSummary(
                env,
                "\n## ${job.title}: failed\n\n✗ ${job.title}: ${error.message}\n\nAdd each named secret to the `$DELIVERY_ENVIRONMENT` environment, then rerun ${job.title}; the stages do not run again. Nothing was reserved or uploaded. See [Credentials]($CREDENTIALS_DOC).\n\n### What this blocks\n\n${job.blocks}\n",
            )
            return
        }
        writeRunSummary(
            root,
            env,
            RunSummary(
                "failed",
                "${job.title} failed on $sha: $headline",
                listOfNotNull(job.blocks, error.displayMessage()),
                emptyList(),
            ),
            stepSummary = false,
        )
        val next =
            when (error) {
                is OwnerAction -> "Owner: ${error.fix}"
                is CredentialProblem,
                is InvalidReceiptName ->
                    "Owner: repair what the headline names, then rerun ${job.title}. The stages do not run again."
                is NotACandidate ->
                    "Only a commit that passed the Commit stage and the Acceptance stage in this run is packaged."
                else ->
                    "Logs and `run-summary.json` are in this run's ${job.title.lowercase()} evidence artifact."
            }
        appendStepSummary(
            env,
            "\n## ${job.title}: failed\n\nCommit `${short(sha)}`: ${summaryCell(headline)}\n\n### What this blocks\n\n${job.blocks}\n\n$next\n",
        )
    }

    private fun finish(
        sha: String,
        result: String,
        headline: String,
        title: String,
        detail: String,
    ) {
        outputs(mapOf(job.flag to "false"))
        writeStageResult(root, job, sha, result, headline)
        writeRunSummary(
            root,
            env,
            RunSummary(result, "${job.title} $title on $sha", emptyList(), emptyList()),
            stepSummary = false,
        )
        appendStepSummary(env, "\n## ${job.title}: $title\n\nCommit `${short(sha)}`: $detail\n")
    }
}

// Package and Deploy internal for the Common Workflow. Both run only for an integration push,
// skip a commit that is no longer the branch tip, and reuse the CI preparation and automatic
// deployment operations unchanged.
internal class CandidateDelivery(
    private val root: Path,
    private val env: Map<String, String>,
    private val commands: Commands,
) {
    fun prepare(branch: String, verified: Map<PipelineStage, String?>) =
        deliver(DeliveryJob.PACKAGE, branch) { tool, request, config ->
            val github = GitHub(env.getValue("GITHUB_REPOSITORY"), commands, env)
            val runId = request.producer.runId
            val proof =
                CandidateProof(github.api("actions/runs/$runId")!!.jsonObject) { attempt ->
                    github.pages("actions/runs/$runId/attempts/$attempt/jobs", "jobs")
                }
            val manifest =
                tool.prepareCandidate(request, branch) {
                    try {
                        proof.require(request, branch, configurationDigest(config), verified)
                    } catch (error: IllegalArgumentException) {
                        throw NotACandidate(error.message.orEmpty())
                    }
                }
            "sealed ${manifest.version}/${manifest.number} as ${manifest.artifactName}; IPA ${manifest.ipa.sha256}."
        }

    fun deployInternal(branch: String) =
        deliver(DeliveryJob.DEPLOY_INTERNAL, branch) { tool, request, _ ->
            tool.deployCandidate(request, branch)?.let {
                "TestFlight internal has ${it.version}/${it.number}; receipt deploy/testflight/${it.version}/${it.number}."
            }
        }

    // `work` returns what the job delivered, or null when the commit was superseded mid-way.
    private fun deliver(
        job: DeliveryJob,
        branch: String,
        work: (SplitTool, PreparationRequest, DeliveryConfig) -> String?,
    ) {
        val report = DeliveryReport(root, env, job)
        val sha = env["GITHUB_SHA"].orEmpty()
        try {
            if (!deliverySwitch(env)) return report.disabled(sha)
            // Preconditions before any read or reservation: the integration push, then every
            // credential by name.
            val event = env["GITHUB_EVENT_NAME"]
            val ref = env["GITHUB_REF"]
            if (event != "push" || ref != "refs/heads/$branch")
                throw OwnerAction(
                    "${job.title} runs only for a push to `$branch`; this run is a ${event ?: "run"} to `${ref.orEmpty()}`. Restrict the `$DELIVERY_ENVIRONMENT` environment to `$branch`."
                )
            val config = DeliveryConfig.load(root, env)
            if (job == DeliveryJob.PACKAGE)
                numberingConflict(root, env)?.let {
                    throw OwnerAction(
                        it,
                        "Remove `build_numbering` from `.github/delivery.json` and push; a rerun reads this commit's configuration again.",
                    )
                }
            missingCredentials(job, config, env)
                .takeIf { it.isNotEmpty() }
                ?.let {
                    throw MissingCredentials(job, it)
                }
            val request = ciPreparationRequest(env, config.bundleId, branch)
            val tool = SplitTool(root, config, commands, env)
            // The headline names an owner problem first; the owner annotation follows it.
            tool.onReceiptCredentialProblem = {}
            val tip = tool.currentTip(branch)
            if (tip != request.sha) return report.superseded(sha, branch, tip)
            val detail = work(tool, request, config)
            if (detail == null) report.superseded(sha, branch, tool.currentTip(branch))
            else report.passed(sha, detail)
        } catch (error: Exception) {
            report.failed(sha, error)
            throw error
        }
    }
}
