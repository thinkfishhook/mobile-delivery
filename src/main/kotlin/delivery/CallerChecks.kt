package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlinx.serialization.json.*

/** Structural validation of an app checkout, without a copy of this tool's action sources. */
class CallerChecks {
    fun validate(root: Path, repository: String = "thinkfishhook/mobile-delivery") {
        require(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+").matches(repository)) {
            "callerChecks requires an owner/repository name"
        }
        val pins = mutableSetOf<String>()
        val configuration = root.resolve(".github/delivery.json")
        val buildNames =
            if (configuration.exists()) {
                Json.parseToJsonElement(configuration.readText())
                    .jsonObject["build_environment"]
                    ?.jsonArray
                    ?.map { it.jsonPrimitive.content }
                    .orEmpty()
            } else emptyList()
        requireBuildEnvironmentNames(buildNames)
        val actions =
            setOf(
                "ci",
                "testflight-deploy",
                "ai-review",
                "report-failure",
                "verify",
                "select-xcode",
                "testflight",
                "maintenance",
                "app-store-release",
                "app-store-rollout",
            )
        val directory = root.resolve(".github/workflows")
        require(directory.isDirectory()) { "Missing .github/workflows" }
        for (path in
            directory.listDirectoryEntries().filter { it.extension in setOf("yml", "yaml") }) {
            val document = workflowDocument(path.readText())
            for ((name, value) in yamlMapping(document["jobs"])) {
                val job = yamlMapping(value)
                val workflow = job["uses"]?.toString()
                if (workflow != null && workflow.startsWith("$repository/")) {
                    val match =
                        requireNotNull(
                            Regex(
                                    "${Regex.escape(repository)}/\\.github/workflows/([a-z-]+)\\.ya?ml@([a-f0-9]{40})"
                                )
                                .matchEntire(workflow)
                        ) {
                            "${path.name}: pin the shared workflow to a full immutable SHA"
                        }
                    require(match.groupValues[1] == "pipeline") {
                        "${path.name}: unknown shared workflow ${match.groupValues[1]}"
                    }
                    pins += match.groupValues[2]
                    validatePipelineCaller(path.name, name.toString(), document, job)
                }
                for (step in workflowSteps(job)) {
                    val reference = step["uses"]?.toString() ?: continue
                    if (!reference.startsWith("$repository/")) continue
                    val match =
                        requireNotNull(
                            Regex("${Regex.escape(repository)}/([a-z-]+)@([a-f0-9]{40})")
                                .matchEntire(reference)
                        ) {
                            "${path.name}: pin shared actions to full immutable SHAs"
                        }
                    val action = match.groupValues[1]
                    require(action in actions) { "${path.name}: unknown shared action $action" }
                    pins += match.groupValues[2]
                    require(
                        document["env"] == null &&
                            job["env"] == null &&
                            (step["env"] as? Map<*, *>).orEmpty().keys.all { it in buildNames }
                    ) {
                        "${path.name}: credentials belong to named action inputs"
                    }
                    when (action) {
                        "ai-review" -> validateHostedReviewWorkflow(document, name.toString())
                        "report-failure" -> validateReportingJob(document, name.toString())
                        else ->
                            CompositeChecks()
                                .validateCaller(
                                    root,
                                    path.name,
                                    name.toString(),
                                    "./$action",
                                    repository,
                                )
                    }
                    if (action in setOf("verify", "select-xcode")) {
                        val on = document["on"] ?: document[true]
                        val events =
                            when (on) {
                                is Map<*, *> -> on.keys
                                is List<*> -> on
                                else -> listOf(on)
                            }
                        if (events.any { it in setOf("pull_request", "pull_request_target") }) {
                            val credentials =
                                appleSecrets +
                                    signingSecrets +
                                    "IOS_RECEIPT_TOKEN" +
                                    EMBEDDED_PROFILES
                            require(
                                secretReferences(document.toString()).none { it in credentials }
                            ) {
                                "${path.name}: keep deployment secrets out of the PR workflow"
                            }
                        }
                        require(
                            secretReferences(job.toString()).all { it in buildNames } &&
                                !Regex("github[.]token|GH_TOKEN|IOS_RECEIPT_TOKEN")
                                    .containsMatchIn(job.toString())
                        ) {
                            "${path.name}: read-only verification must not receive credentials"
                        }
                    }
                }
            }
        }
        val localActions = root.resolve(".github/actions")
        if (localActions.isDirectory()) {
            localActions
                .walk()
                .filter { it.isRegularFile() && it.name in setOf("action.yml", "action.yaml") }
                .forEach { path ->
                    val document = workflowDocument(path.readText())
                    workflowSteps(yamlMapping(document["runs"])).forEach { step ->
                        val reference = step["uses"]?.toString().orEmpty()
                        if (reference.startsWith("$repository/")) {
                            val match =
                                requireNotNull(
                                    Regex("${Regex.escape(repository)}/([a-z-]+)@([a-f0-9]{40})")
                                        .matchEntire(reference)
                                ) {
                                    "${path.name}: pin nested shared actions to full immutable SHAs"
                                }
                            require(match.groupValues[1] in actions) {
                                "${path.name}: unknown nested shared action"
                            }
                            pins += match.groupValues[2]
                        }
                    }
                }
        }
        require(pins.size == 1) {
            "Use one coherent full SHA for all shared actions; found ${pins.size} pins"
        }
    }

    // The shared Pipeline needs no secrets, reads statuses for signoff and runs pushes only from
    // integration branches, so receipt tags and untrusted pull_request_target code never run it.
    private fun validatePipelineCaller(
        file: String,
        name: String,
        document: Map<*, *>,
        job: Map<*, *>,
    ) {
        val caller = "$file job $name"
        require(job["secrets"] == null) {
            "$caller: the Pipeline needs no secrets; remove secrets: from the caller job"
        }
        val permissions = linkedMapOf("contents" to "read", "statuses" to "read")
        val effective =
            if (job.containsKey("permissions")) job["permissions"] else document["permissions"]
        require(effective == permissions) {
            "$caller: permissions must be exactly { contents: read, statuses: read }"
        }
        val triggers =
            (document["on"] ?: document[true]).let {
                when (it) {
                    is Map<*, *> -> it
                    is List<*> -> it.associateWith { null }
                    else -> mapOf(it to null)
                }
            }
        require("pull_request_target" !in triggers) {
            "$caller: run the Pipeline on pull_request, never pull_request_target"
        }
        val inputs = (job["with"] as? Map<*, *>).orEmpty()
        val branch = inputs["branch"]?.toString()
        val branches = ((triggers["push"] as? Map<*, *>)?.get("branches") as? List<*>).orEmpty()
        require(
            "push" !in triggers ||
                (branches.isNotEmpty() && (triggers["push"] as Map<*, *>)["tags"] == null)
        ) {
            "$caller: filter Pipeline pushes to integration branches so receipt tags cannot run it"
        }
        require(!branch.isNullOrBlank() && ("push" !in triggers || branch in branches)) {
            "$caller: with: branch must name the integration branch the push trigger filters"
        }
        val runner = runCatching {
            Json.parseToJsonElement(inputs["runner"].toString())
        }
            .getOrNull()
        require(
            runner is JsonPrimitive && runner.isString ||
                runner is JsonArray &&
                    runner.isNotEmpty() &&
                    runner.all { it is JsonPrimitive && it.isString }
        ) {
            "$caller: with: runner must be a JSON runs-on value such as '\"macos-26\"' or '[\"self-hosted\", \"macOS\"]'"
        }
    }
}
