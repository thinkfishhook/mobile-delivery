package delivery

// Stage composites a reusable workflow may run from its own checkout at the called commit.
internal const val PIPELINE_CHECKOUT = ".mobile-delivery"
internal val pipelineComposites = setOf("signoff-check", "commit-stage", "acceptance-stage")

private val stageJobs =
    linkedMapOf(
        "signoff" to Triple("Signoff", "signoff-check", setOf("contents", "statuses")),
        "commit" to Triple("Commit stage", "commit-stage", setOf("contents", "statuses")),
        "acceptance" to Triple("Acceptance stage", "acceptance-stage", setOf("contents")),
    )

private const val SIGNOFF_RUNNER =
    "\${{ needs.signoff.outputs.signed-off == 'true' && 'ubuntu-latest' || fromJSON(inputs.runner) }}"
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

// The shared Pipeline: stage jobs named for the stage, the signoff fallback rule, newest-wins
// acceptance on integration pushes, read-only permissions and composites from the called commit.
internal fun validatePipelineWorkflow(document: Map<*, *>, file: String) {
    require(secretReferences(document.toString()).isEmpty()) {
        "$file: stage jobs receive no secrets"
    }
    require(document["permissions"] == emptyMap<Any, Any>()) {
        "$file: set workflow permissions: {} and grant read-only permissions per stage job"
    }
    val jobs = yamlMapping(document["jobs"])
    require(jobs.keys == stageJobs.keys) { "$file: expected jobs ${stageJobs.keys}" }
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
        validateStageSteps(file, id, composite, workflowSteps(job))
    }
    val commit = yamlMapping(jobs["commit"])
    require(commit["needs"] == "signoff" && commit["runs-on"] == SIGNOFF_RUNNER) {
        "$file job commit: a signed-off commit passes on ubuntu-latest; any other runs the commit stage. Use needs: signoff and runs-on: $SIGNOFF_RUNNER"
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
        "$location: check out the shared pipeline into $PIPELINE_CHECKOUT before its stage composite"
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
    if (id != "signoff") {
        val app = steps.indexOfFirst { step ->
            step["uses"].toString().startsWith("actions/checkout@") &&
                (step["with"] as? Map<*, *>)?.get("path") == null
        }
        require(
            app in 0 until tool &&
                yamlMapping(steps[app]["with"]) ==
                    mapOf("fetch-depth" to 0, "persist-credentials" to false)
        ) {
            "$location: check out the app with full history before the shared pipeline"
        }
    }
}
