package delivery

import java.nio.file.Path
import kotlinx.serialization.json.*

// A failure only the owner can repair: a switch, a missing secret or the credential scope.
internal class OwnerAction(message: String) : IllegalArgumentException(message)

// The stage jobs of this run do not prove this commit passed every stage.
internal class NotACandidate(message: String) : IllegalArgumentException(message)

internal val credentialScopes = setOf("environment", "repository")

// The Pipeline gates Package and Deploy internal on the existing switch, validated as gate does.
internal fun deliverySwitch(env: Map<String, String>): Boolean {
    val value = env["IOS_DELIVERY_ENABLED"]
    if (value !in setOf("true", "false"))
        throw OwnerAction(
            "IOS_DELIVERY_ENABLED must be exactly true or false; found '${value ?: "unset"}'. Set the repository or ios-delivery environment variable explicitly."
        )
    return value == "true"
}

internal fun requireCredentialScope(env: Map<String, String>) {
    val scope = env["DELIVERY_CREDENTIAL_SCOPE"]
    if (scope !in credentialScopes)
        throw OwnerAction(
            "credential-scope must be environment or repository; found '${scope ?: "unset"}'. Set it on the Pipeline caller."
        )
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
            "Skipped: superseded. ${short(sha)} is no longer the $branch tip (now ${short(tip)}); the newer commit's Pipeline delivers instead."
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
        }
        outputs(mapOf(job.flag to "false"))
        writeStageResult(root, job, sha, "failed", headline)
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
                is CredentialProblem,
                is OwnerAction,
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

// Package and Deploy internal for the shared Pipeline. Both run only for an integration push,
// skip a commit that is no longer the branch tip, and reuse the CI preparation and automatic
// deployment operations unchanged.
internal class CandidateDelivery(
    private val root: Path,
    private val env: Map<String, String>,
    private val commands: Commands,
) {
    fun prepare(branch: String, verified: Map<PipelineStage, String?>) =
        deliver(DeliveryJob.PACKAGE, branch) { tool, request, config ->
            requireSecrets(appleSecrets + signingSecrets)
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
            requireSecrets(appleSecrets + "IOS_RECEIPT_TOKEN")
            tool.deployCandidate(request, branch)?.let {
                "TestFlight internal has ${it.version}/${it.number}; receipt deploy/testflight/${it.version}/${it.number}."
            }
        }

    private fun requireSecrets(names: Set<String>) {
        val missing = names.filter { env[it].isNullOrBlank() }
        if (missing.isNotEmpty())
            throw OwnerAction(missing.joinToString(" ", transform = ::missingSecret))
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
            requireCredentialScope(env)
            val config = DeliveryConfig.load(root, env)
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
