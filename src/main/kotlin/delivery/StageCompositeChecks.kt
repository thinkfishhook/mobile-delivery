package delivery

import java.nio.file.Path
import kotlin.io.path.*

// Stage composites run inside the shared Pipeline workflow. The job checks out the caller; the
// composite owns engine installation, the ordered stage phases, evidence and the summary step.
internal class StageCompositeChecks {
    private val phases =
        mapOf(
            "signoff-check" to listOf("signoff check"),
            "commit-stage" to
                listOf(
                    "signoff check",
                    "selectXcode",
                    "setupAndroid",
                    "stage commit",
                    "stage summary commit",
                ),
            "acceptance-stage" to
                listOf(
                    "selectXcode",
                    "setupAndroid",
                    "stage acceptance",
                    "stage summary acceptance",
                    "runnerCleanup",
                ),
        )
    private val stages = mapOf("commit-stage" to "commit", "acceptance-stage" to "acceptance")
    private val engineIds = listOf("engine-key", "engine-cache", "engine-gradle", "engine-install")
    private val unsigned = "steps.signoff.outputs.signed-off != 'true'"
    private val android = "steps.engine-install.outputs.android == 'true'"

    private fun phase(step: Map<*, *>) =
        Regex("mobile-delivery ([A-Za-z][A-Za-z ]*)")
            .matchEntire(step["run"].toString().trim())
            ?.groupValues
            ?.get(1)

    private fun engine(steps: List<Map<*, *>>) = engineIds.map { id ->
        steps.find { it["id"] == id }
    }

    private fun artifact(step: Map<*, *>) =
        step["uses"].toString().startsWith("actions/upload-artifact@")

    fun validate(root: Path) {
        if (phases.keys.none { root.resolve("$it/action.yml").exists() }) return
        // Every composite shares one engine cache key and installation.
        val shared =
            engine(
                workflowSteps(
                    yamlMapping(
                        workflowDocument(root.resolve("verify/action.yml").readText())["runs"]
                    )
                )
            )
        for ((action, expected) in phases) {
            val file = "$action/action.yml"
            val path = root.resolve(file)
            require(path.isRegularFile()) { "$file: required stage composite is missing" }
            val document = workflowDocument(path.readText())
            val runs = yamlMapping(document["runs"])
            require(runs["using"] == "composite") { "$file: expected runs.using: composite" }
            val steps = workflowSteps(runs)
            require(steps.none { it["uses"].toString().startsWith("actions/checkout@") }) {
                "$file: checkout belongs to the calling job, before the stage composite"
            }
            require(engine(steps) == shared && steps.take(4).map { it["id"] } == engineIds) {
                "$file: engine cache and installation steps must match the verify composite and run first"
            }
            require(steps.mapNotNull(::phase) == expected) {
                "$file: stage phases must be exactly $expected in order"
            }
            steps.forEach { step ->
                step["uses"]?.let {
                    require(Regex("[\\w./-]+@[a-f0-9]{40}").matches(it.toString())) {
                        "$file: pin third-party actions to a full SHA"
                    }
                }
            }
            require(secretReferences(document.toString()).isEmpty()) {
                "$file: stage composites receive no secrets"
            }
            val allowed = if (action == "acceptance-stage") emptySet() else setOf("github-token")
            require((document["inputs"] as? Map<*, *>).orEmpty().keys.all { it in allowed }) {
                "$file: inputs are limited to $allowed"
            }
            if (action in stages)
                require(
                    ((document["outputs"] as? Map<*, *>)?.get("configuration") as? Map<*, *>)?.get(
                        "value"
                    ) == "\${{ steps.engine-install.outputs.configuration }}"
                ) {
                    "$file: report the verified configuration: outputs.configuration from steps.engine-install"
                }
            validateToken(file, steps)
            if (action == "commit-stage") validateSignoffFallback(file, steps)
            stages[action]?.let { validateReporting(file, steps, it) }
            if (action == "acceptance-stage") requireRunnerCleanupLast(file, steps)
        }
    }

    // The job token reaches only the status read, as GH_TOKEN.
    private fun validateToken(file: String, steps: List<Map<*, *>>) {
        steps.forEach { step ->
            require(
                !Regex("github\\s*\\.\\s*token", RegexOption.IGNORE_CASE)
                    .containsMatchIn(step.toString())
            ) {
                "$file: the job token arrives only through the github-token input"
            }
            if ("inputs.github-token" in step.toString())
                require(
                    phase(step) == "signoff check" &&
                        (step["env"] as? Map<*, *>) ==
                            mapOf("GH_TOKEN" to "\${{ inputs.github-token }}") &&
                        "inputs.github-token" !in step.filterKeys { it != "env" }.toString()
                ) {
                    "$file: github-token binds only GH_TOKEN on the signoff check"
                }
        }
    }

    // One rule for pull requests and pushes: a signed-off commit passes; otherwise run the stage.
    private fun validateSignoffFallback(file: String, steps: List<Map<*, *>>) {
        val signoff = steps.indexOfFirst { phase(it) == "signoff check" }
        require(steps[signoff]["id"] == "signoff") { "$file: the signoff check needs id: signoff" }
        val guarded =
            steps.withIndex().filter { (_, step) ->
                phase(step) in setOf("selectXcode", "setupAndroid", "stage commit") ||
                    step["uses"].toString().startsWith("android-actions/setup-android@")
            }
        require(
            guarded.all { (index, step) ->
                index > signoff &&
                    step["if"] ==
                        if (phase(step) in setOf("selectXcode", "stage commit")) unsigned
                        else "$unsigned && $android"
            }
        ) {
            "$file: run Xcode selection, Android setup and the commit stage only without a signoff: if: $unsigned"
        }
    }

    private fun validateReporting(file: String, steps: List<Map<*, *>>, stage: String) {
        val evidence = steps.filter(::artifact)
        require(
            evidence.size == 1 &&
                evidence.single()["if"] == "always()" &&
                yamlMapping(evidence.single()["with"]).let {
                    it["retention-days"] == 90 && "build/pipeline/$stage" in it["path"].toString()
                }
        ) {
            "$file: always retain build/pipeline/$stage evidence for 90 days"
        }
        val summary = steps.last { phase(it) != "runnerCleanup" }
        require(
            phase(summary) == "stage summary $stage" &&
                summary["if"] == "always() && steps.engine-install.outcome == 'success'" &&
                (summary["env"] as? Map<*, *>) ==
                    mapOf("DELIVERY_PHASE_OUTCOME" to "\${{ job.status }}")
        ) {
            "$file: finish with the stage summary step after every outcome"
        }
    }
}
