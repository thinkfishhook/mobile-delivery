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
                    validatePipelineCaller(path.name, name.toString(), document, job, buildNames)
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
}

// The caller job grants the union of the shared jobs' permissions; each shared job lowers them to
// its own minimum. Package writes the ledger; the reporters read checks; signoff reads statuses.
internal val pipelineCallerPermissions =
    linkedMapOf(
        "contents" to "write",
        "actions" to "read",
        "checks" to "read",
        "issues" to "write",
        "statuses" to "read",
    )

private val requiredPipelineSecrets =
    pipelineSecrets.keys - setOf("IOS_BUILD_FILES", "IOS_EMBEDDED_PROFILES")

// A shared Pipeline caller: named secrets only, the switch from the repository variable, an
// explicit
// credential scope, and pushes only from integration branches, so receipt tags and untrusted
// pull_request_target code never run it.
internal fun validatePipelineCaller(
    file: String,
    name: String,
    document: Map<*, *>,
    job: Map<*, *>,
    buildEnvironment: List<String> = emptyList(),
) {
    val caller = "$file job $name"
    require(job["name"] == "Pipeline") {
        "$caller: name the caller job Pipeline so its jobs read Pipeline / Commit stage"
    }
    require(buildEnvironment.isEmpty()) {
        "$caller: the Pipeline passes no secrets to stage commands; apps that declare build_environment keep their existing CI and deploy workflows"
    }
    val effective =
        if (job.containsKey("permissions")) job["permissions"] else document["permissions"]
    require(effective == pipelineCallerPermissions) {
        "$caller: permissions must be exactly { ${pipelineCallerPermissions.entries.joinToString(", ") { "${it.key}: ${it.value}" }} }; each shared job lowers them to its minimum"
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
    val push = triggers["push"] as? Map<*, *>
    val branches = (push?.get("branches") as? List<*>).orEmpty()
    require("push" !in triggers || (branches.isNotEmpty() && push?.get("tags") == null)) {
        "$caller: filter Pipeline pushes to integration branches so receipt tags cannot run it"
    }
    require(!branch.isNullOrBlank() && ("push" !in triggers || branch in branches)) {
        "$caller: with: branch must name the integration branch the push trigger filters"
    }
    for (input in listOf("runner", "light-runner", "acceptance-runner", "package-runner")) {
        if (input != "runner" && input !in inputs) continue
        require(isRunsOn(inputs[input].toString())) {
            "$caller: with: $input must be a JSON runs-on value such as '\"macos-26\"', '[\"self-hosted\", \"macOS\"]' or '{\"group\": \"default\", \"labels\": [\"self-hosted\"]}'"
        }
    }
    val switch = inputs["delivery-enabled"]
    require(switch == "\${{ vars.IOS_DELIVERY_ENABLED }}" || switch == "false") {
        "$caller: with: delivery-enabled must be \${{ vars.IOS_DELIVERY_ENABLED }}, or 'false' for stages only"
    }
    val scope = inputs["credential-scope"]
    require(scope in credentialScopes) {
        "$caller: with: credential-scope must be environment or repository"
    }
    val secrets = job["secrets"]
    require(secrets != "inherit") {
        "$caller: pass the named delivery secrets, never secrets: inherit"
    }
    require(secrets != null || switch == "false") {
        "$caller: pass the named delivery secrets the Pipeline declares, or set delivery-enabled: 'false'"
    }
    val named = (secrets as? Map<*, *>).orEmpty()
    require(secrets == null || secrets is Map<*, *>) { "$caller: secrets must map named secrets" }
    require(named.keys.all { it in pipelineSecrets.keys }) {
        "$caller: the Pipeline declares only the secrets ${pipelineSecrets.keys}"
    }
    require(secrets == null || requiredPipelineSecrets.all { named[it] == "\${{ secrets.$it }}" }) {
        "$caller: bind each delivery secret by its own name, such as ASC_KEY_ID: \${{ secrets.ASC_KEY_ID }}"
    }
    require(
        named.values.none {
            Regex("github[.]token|GITHUB_TOKEN|\\bvars[.]").containsMatchIn(it.toString())
        }
    ) {
        "$caller: delivery secrets carry only named secrets"
    }
    named.values.forEach { secretReferences(it.toString()) }
    if (scope == "repository") {
        // Repository secrets have no environment branch rules: only the filtered integration
        // push may run the jobs that bind them.
        require(triggers.keys.all { it in setOf("push", "pull_request") }) {
            "$caller: repository-scoped credentials allow only push and pull_request triggers"
        }
        require(
            branches == listOf(branch) &&
                push?.get("branches-ignore") == null &&
                push?.get("tags-ignore") == null
        ) {
            "$caller: repository-scoped credentials require push: { branches: [$branch] }"
        }
    }
}

// A runs-on value as JSON: a label, a list of labels, or a runner group with optional labels.
private fun isRunsOn(value: String): Boolean {
    fun labels(element: JsonElement?) =
        element is JsonPrimitive && element.isString ||
            element is JsonArray &&
                element.isNotEmpty() &&
                element.all { it is JsonPrimitive && it.isString }
    return when (val runner = runCatching { Json.parseToJsonElement(value) }.getOrNull()) {
        is JsonObject ->
            runner.isNotEmpty() &&
                runner.keys.all { it in setOf("group", "labels") } &&
                runner["group"].let { it == null || it is JsonPrimitive && it.isString } &&
                runner["labels"].let { it == null || labels(it) }
        else -> labels(runner)
    }
}

// Package and Deploy internal re-check the app's caller at run time, as jobPolicy does for the
// legacy callers: the caller file is the app workflow named by GITHUB_WORKFLOW_REF.
internal fun validatePipelineRun(root: Path, env: Map<String, String>) {
    val file =
        requireNotNull(workflowFile(env["GITHUB_WORKFLOW_REF"])) {
            "The Pipeline requires GITHUB_WORKFLOW_REF naming the app's caller workflow"
        }
    val document = workflowDocument(root.resolve(".github/workflows/$file").readText())
    val callers =
        yamlMapping(document["jobs"]).filter { (_, value) ->
            Regex("[\\w.-]+/[\\w.-]+/\\.github/workflows/pipeline\\.ya?ml@[a-f0-9]{40}")
                .matches(yamlMapping(value)["uses"].toString())
        }
    require(callers.size == 1) {
        ".github/workflows/$file: call the shared Pipeline from exactly one SHA-pinned job"
    }
    val (name, value) = callers.entries.single()
    val job = yamlMapping(value)
    val configuration = root.resolve(".github/delivery.json")
    val buildNames =
        if (configuration.exists())
            Json.parseToJsonElement(configuration.readText())
                .jsonObject["build_environment"]
                ?.jsonArray
                ?.map { it.jsonPrimitive.content }
                .orEmpty()
        else emptyList()
    validatePipelineCaller(file, name.toString(), document, job, buildNames)
    val inputs = yamlMapping(job["with"])
    require(
        inputs["branch"] == env["DELIVERY_ACTION_BRANCH"] &&
            inputs["credential-scope"] == env["DELIVERY_CREDENTIAL_SCOPE"]
    ) {
        ".github/workflows/$file: the caller's branch and credential-scope differ from this run's"
    }
}
