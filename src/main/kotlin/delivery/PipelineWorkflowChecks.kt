package delivery

// Stage composites a reusable workflow may run from its own checkout at the called commit.
internal const val PIPELINE_CHECKOUT = ".mobile-delivery"
internal val pipelineInputs =
    setOf(
        "branch",
        "runner",
        "light-runner",
        "acceptance-runner",
        "commit-timeout-minutes",
        "acceptance-timeout-minutes",
        "delivery-enabled",
        "package-runner",
        "package-timeout-minutes",
        "deploy-timeout-minutes",
    )
internal val pipelineComposites =
    setOf(
        "signoff-check",
        "commit-stage",
        "acceptance-stage",
        "package",
        "deploy-internal",
        "report-failure",
    )

// Each delivery job's independent reporter: its role for report-failure.
private val pipelineReporters =
    linkedMapOf(
        "report-package" to ("package" to "package"),
        "report-deploy" to ("deploy" to "deploy"),
    )

// Named secrets the Common Workflow declares. Only Package and Deploy internal reference them.
internal val pipelineSecrets =
    linkedMapOf(
        "ASC_KEY_ID" to setOf("package", "deploy"),
        "ASC_ISSUER_ID" to setOf("package", "deploy"),
        "ASC_PRIVATE_KEY" to setOf("package", "deploy"),
        "IOS_DISTRIBUTION_P12_BASE64" to setOf("package"),
        "IOS_DISTRIBUTION_P12_PASSWORD" to setOf("package"),
        "IOS_PROFILE_BASE64" to setOf("package"),
        "IOS_RECEIPT_TOKEN" to setOf("deploy"),
        "IOS_BUILD_FILES" to setOf("package"),
        "IOS_EMBEDDED_PROFILES" to setOf("package"),
    )

// Package and Deploy internal: the minimum token permissions and the composite inputs each secret
// binds. Package writes the preparation ledger (contents), lists artifacts and reads this run's
// stage jobs (actions) and closes credential incidents after a successful use (issues). Deploy
// internal reads the ledger and receipts, downloads this run's package (actions) and closes
// credential and red-streak incidents (issues); receipt tags use the receipt token, not this one.
private data class DeliveryJobPolicy(
    val name: String,
    val composite: String,
    val needs: Any,
    val condition: String,
    val permissions: Map<String, String>,
    val bindings: Map<String, String>,
)

private val deliveryJobs =
    linkedMapOf(
        "package" to
            DeliveryJobPolicy(
                "Package",
                "package",
                listOf("commit", "acceptance"),
                "github.event_name == 'push' && github.ref == format('refs/heads/{0}', inputs.branch) && inputs.delivery-enabled != 'false'",
                linkedMapOf("contents" to "write", "actions" to "read", "issues" to "write"),
                linkedMapOf(
                    "asc-key-id" to "ASC_KEY_ID",
                    "asc-issuer-id" to "ASC_ISSUER_ID",
                    "asc-private-key" to "ASC_PRIVATE_KEY",
                    "distribution-p12" to "IOS_DISTRIBUTION_P12_BASE64",
                    "distribution-p12-password" to "IOS_DISTRIBUTION_P12_PASSWORD",
                    "provisioning-profile" to "IOS_PROFILE_BASE64",
                    "build-files" to "IOS_BUILD_FILES",
                    "embedded-profiles" to "IOS_EMBEDDED_PROFILES",
                ),
            ),
        "deploy" to
            DeliveryJobPolicy(
                "Deploy internal",
                "deploy-internal",
                "package",
                "github.event_name == 'push' && github.ref == format('refs/heads/{0}', inputs.branch) && needs.package.outputs.packaged == 'true'",
                linkedMapOf("contents" to "read", "actions" to "read", "issues" to "write"),
                linkedMapOf(
                    "asc-key-id" to "ASC_KEY_ID",
                    "asc-issuer-id" to "ASC_ISSUER_ID",
                    "asc-private-key" to "ASC_PRIVATE_KEY",
                    "receipt-token" to "IOS_RECEIPT_TOKEN",
                ),
            ),
    )

private val stageJobs =
    linkedMapOf(
        "signoff" to Triple("Signoff", "signoff-check", setOf("contents", "statuses")),
        "commit" to Triple("Commit stage", "commit-stage", setOf("contents", "statuses")),
        "acceptance" to Triple("Acceptance stage", "acceptance-stage", setOf("contents")),
    )

// Jobs that run no app checks use the caller's light runner, so a caller can keep every job on its
// own runners.
private const val LIGHT_RUNNER = "\${{ fromJSON(inputs.light-runner) }}"
private const val SIGNOFF_RUNNER =
    "\${{ needs.signoff.outputs.signed-off == 'true' && fromJSON(inputs.light-runner) || fromJSON(inputs.runner) }}"
private const val INTEGRATION_PUSH =
    "github.event_name == 'push' && github.ref == format('refs/heads/{0}', inputs.branch)"

internal fun isPipelineWorkflow(document: Map<*, *>): Boolean {
    val on = document["on"] ?: document[true]
    return (on as? Map<*, *>)?.containsKey("workflow_call") == true &&
        yamlMapping(document["jobs"]).values.any { job ->
            workflowSteps(yamlMapping(job)).any {
                it["uses"].toString().startsWith("./$PIPELINE_CHECKOUT/")
            }
        }
}

// The Common Workflow: stage jobs named for the stage, the signoff fallback rule, newest-wins
// acceptance on integration pushes, read-only permissions and composites from the called commit.
internal fun validatePipelineWorkflow(document: Map<*, *>, file: String) {
    require(document["permissions"] == emptyMap<Any, Any>()) {
        "$file: set workflow permissions: {} and grant read-only permissions per stage job"
    }
    val call = yamlMapping(yamlMapping(document["on"] ?: document[true])["workflow_call"])
    require((call["secrets"] as? Map<*, *>).orEmpty().keys == pipelineSecrets.keys) {
        "$file: declare exactly the named delivery secrets ${pipelineSecrets.keys}"
    }
    require((call["secrets"] as Map<*, *>).values.all { yamlMapping(it)["required"] == false }) {
        "$file: delivery secrets are optional so a disabled Common Workflow needs none"
    }
    val inputs = yamlMapping(call["inputs"]).keys
    require(inputs == pipelineInputs) {
        "$file: expected inputs $pipelineInputs; Fish Hook apps keep delivery credentials in the ios-delivery environment, so there is no credential choice"
    }
    val jobs = yamlMapping(document["jobs"])
    val expected = stageJobs.keys + deliveryJobs.keys + pipelineReporters.keys
    require(jobs.keys == expected) { "$file: expected jobs $expected" }
    for ((id, value) in jobs) require(
        yamlMapping(value)["runs-on"].toString().let { it.startsWith("\${{") && "inputs." in it }
    ) {
        "$file job $id: take runs-on from a caller input; callers may keep every job on their own runners"
    }
    require(yamlMapping(jobs["signoff"])["runs-on"] == LIGHT_RUNNER) {
        "$file job signoff: run the signoff check on the caller's light-runner: runs-on: $LIGHT_RUNNER"
    }
    // Secrets reach only Package and Deploy internal, each only the ones it uses.
    for ((id, value) in jobs) {
        val references = secretReferences(yamlMapping(value).toString())
        require(references.all { id in pipelineSecrets[it].orEmpty() }) {
            "$file job $id: secrets reach only Package and Deploy internal; found ${references.filter { id !in pipelineSecrets[it].orEmpty() }}"
        }
    }
    for ((id, expected) in stageJobs) {
        val (name, composite, scopes) = expected
        val job = yamlMapping(jobs[id])
        require(job["name"] == name) { "$file job $id: name the job after its stage: $name" }
        require(yamlMapping(job["permissions"]) == scopes.associateWith { "read" }) {
            "$file job $id: permissions must be exactly ${scopes.associateWith { "read" }}"
        }
        val concurrency = job["concurrency"] as? Map<*, *>
        require(concurrency?.get("group")?.toString()?.contains("ios-delivery") != true) {
            "$file job $id: stage jobs never join the ios-delivery ledger queue"
        }
        require(job["environment"] == null) {
            "$file job $id: stage jobs never use the ios-delivery environment"
        }
        validateStageSteps(file, id, composite, workflowSteps(job))
    }
    for (stage in PipelineStage.entries) require(
        yamlMapping(yamlMapping(jobs[stage.key])["outputs"] ?: emptyMap<Any, Any>())[
            "configuration"] == "\${{ steps.stage.outputs.configuration }}"
    ) {
        "$file job ${stage.key}: report the verified configuration: outputs: { configuration: \${{ steps.stage.outputs.configuration }} }"
    }
    for ((id, policy) in deliveryJobs) validateDeliveryJob(file, id, policy, yamlMapping(jobs[id]))
    for ((id, target) in pipelineReporters) validatePipelineReporter(
        file,
        id,
        target.first,
        target.second,
        jobs,
    )
    val commit = yamlMapping(jobs["commit"])
    require(commit["needs"] == "signoff" && commit["runs-on"] == SIGNOFF_RUNNER) {
        "$file job commit: a signed-off commit passes on the light-runner; any other runs the commit stage. Use needs: signoff and runs-on: $SIGNOFF_RUNNER"
    }
    val acceptance = yamlMapping(jobs["acceptance"])
    require(acceptance["needs"] == "commit") {
        "$file job acceptance: needs: commit, so acceptance follows a passing commit stage"
    }
    require(acceptance["if"] == INTEGRATION_PUSH) {
        "$file job acceptance: run only for an integration push: if: $INTEGRATION_PUSH"
    }
    val group = yamlMapping(acceptance["concurrency"])
    require(
        group.keys == setOf("group", "cancel-in-progress") &&
            group["cancel-in-progress"] == false &&
            group["group"].toString().contains("inputs.branch")
    ) {
        "$file job acceptance: newest wins: use one branch group, cancel-in-progress: false and no queue"
    }
}

// The reporter runs report-failure from the shared checkout, after every outcome of its job but a
// skip, with no secrets and the reporter's fixed permissions and serialization.
private fun validatePipelineReporter(
    file: String,
    id: String,
    operation: String,
    role: String,
    jobs: Map<*, *>,
) {
    val location = "$file job $id"
    val job = yamlMapping(jobs[id])
    require(
        job["needs"] == operation && job["if"] == "always() && needs.$operation.result != 'skipped'"
    ) {
        "$location: report $operation after every outcome: needs: $operation, if: always() && needs.$operation.result != 'skipped'"
    }
    require(job["runs-on"] == LIGHT_RUNNER && job["environment"] == null) {
        "$location: report on the caller's light-runner without the ios-delivery environment: runs-on: $LIGHT_RUNNER"
    }
    require(
        job["permissions"] ==
            mapOf(
                "contents" to "read",
                "actions" to "read",
                "checks" to "read",
                "issues" to "write",
            )
    ) {
        "$location: reporter permissions must be exactly Contents/Actions/Checks read and Issues write"
    }
    require(
        job["concurrency"] ==
            mapOf(
                "group" to "mobile-delivery-reporting",
                "queue" to "max",
                "cancel-in-progress" to false,
            )
    ) {
        "$location: serialize reporters with mobile-delivery-reporting, queue: max, cancel-in-progress: false"
    }
    val steps = workflowSteps(job)
    require(steps.size == 2) { "$location: check out the Common Workflow, then report" }
    validateStageSteps(file, id, "report-failure", steps)
    require(
        steps.last()["with"] ==
            mapOf(
                "role" to role,
                "operation-job" to yamlMapping(jobs[operation])["name"],
                "integration-branch" to "\${{ inputs.branch }}",
            )
    ) {
        "$location: report role $role for the ${yamlMapping(jobs[operation])["name"]} job on inputs.branch"
    }
}

private fun validateDeliveryJob(
    file: String,
    id: String,
    policy: DeliveryJobPolicy,
    job: Map<*, *>,
) {
    val location = "$file job $id"
    require(job["name"] == policy.name) { "$location: name the job ${policy.name}" }
    require(job["needs"] == policy.needs) {
        "$location: needs: ${policy.needs}; only a Candidate that passed every stage is delivered"
    }
    require(job["if"] == policy.condition) {
        "$location: run only on an integration push: if: ${policy.condition}"
    }
    require(yamlMapping(job["permissions"]) == policy.permissions) {
        "$location: permissions must be exactly ${policy.permissions}"
    }
    val concurrency = job["concurrency"] as? Map<*, *>
    require(
        concurrency ==
            mapOf("group" to "ios-delivery", "queue" to "max", "cancel-in-progress" to false)
    ) {
        "$location: join the delivery run lock: concurrency: { group: ios-delivery, queue: max, cancel-in-progress: false }"
    }
    require(job["environment"] == mapOf("name" to DELIVERY_ENVIRONMENT, "deployment" to false)) {
        "$location: Fish Hook apps keep delivery credentials in the ios-delivery environment: environment: { name: $DELIVERY_ENVIRONMENT, deployment: false }"
    }
    val steps = workflowSteps(job)
    validateStageSteps(file, id, policy.composite, steps)
    val with = yamlMapping(steps.last()["with"] ?: emptyMap<Any, Any>())
    val credentials = with.filterValues { secretReferences(it.toString()).isNotEmpty() }
    require(
        credentials == policy.bindings.mapValues { "\${{ secrets.${it.value} }}" } &&
            with.keys.containsAll(listOf("branch", "delivery-enabled")) &&
            with["branch"] == "\${{ inputs.branch }}" &&
            with["delivery-enabled"] == "\${{ inputs.delivery-enabled }}"
    ) {
        "$location: bind exactly ${policy.bindings} from secrets, and the branch and switch from inputs"
    }
    if (id == "package")
        require(
            PipelineStage.entries.all {
                with["${it.key}-configuration"] == "\${{ needs.${it.key}.outputs.configuration }}"
            }
        ) {
            "$location: pass each stage's verified configuration from needs.<stage>.outputs.configuration"
        }
}

private fun validateStageSteps(
    file: String,
    id: String,
    composite: String,
    steps: List<Map<*, *>>,
) {
    val location = "$file job $id"
    val stage = steps.indexOfFirst { it["uses"] == "./$PIPELINE_CHECKOUT/$composite" }
    require(stage == steps.lastIndex) { "$location: finish with ./$PIPELINE_CHECKOUT/$composite" }
    val tool = steps.indexOfFirst { step ->
        val with = step["with"] as? Map<*, *>
        step["uses"].toString().startsWith("actions/checkout@") &&
            with?.get("path") == PIPELINE_CHECKOUT
    }
    require(tool in 0 until stage) {
        "$location: check out the Common Workflow into $PIPELINE_CHECKOUT before its stage composite"
    }
    require(
        yamlMapping(steps[tool]["with"]) ==
            mapOf(
                "repository" to "\${{ job.workflow_repository }}",
                "ref" to "\${{ job.workflow_sha }}",
                "path" to PIPELINE_CHECKOUT,
                "persist-credentials" to false,
            )
    ) {
        "$location: check out \${{ job.workflow_repository }} at \${{ job.workflow_sha }} without persisted credentials"
    }
    if (id != "signoff" && !id.startsWith("report-")) {
        val app = steps.indexOfFirst { step ->
            step["uses"].toString().startsWith("actions/checkout@") &&
                (step["with"] as? Map<*, *>)?.get("path") == null
        }
        require(
            app in 0 until tool &&
                yamlMapping(steps[app]["with"]) ==
                    mapOf("fetch-depth" to 0, "persist-credentials" to false)
        ) {
            "$location: check out the app with full history before the Common Workflow"
        }
    }
}
