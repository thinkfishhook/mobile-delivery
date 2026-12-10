package delivery

import java.nio.file.Path
import kotlin.io.path.*

// Package and Deploy internal run inside the shared Pipeline after its stages. The job checks out
// the caller; the composite owns engine installation, its ordered phases, the sealed package,
// bounded evidence and the summary step. Credentials reach only the phase that uses them.
internal class DeliveryCompositeChecks {
    private val phases =
        mapOf(
            "package" to
                listOf(
                    "selectXcode",
                    "setupAndroid",
                    "installAsc",
                    "package prepare",
                    "package summary",
                    "runnerCleanup",
                ),
            "deploy-internal" to listOf("installAsc", "deploy internal", "deploy summary internal"),
        )
    private val summaries =
        mapOf("package" to "package summary", "deploy-internal" to "deploy summary internal")
    private val operations =
        mapOf("package" to "package prepare", "deploy-internal" to "deploy internal")
    private val engineIds = listOf("engine-key", "engine-cache", "engine-gradle", "engine-install")
    private val switches =
        mapOf(
            "DELIVERY_ACTION_BRANCH" to "\${{ inputs.branch }}",
            "IOS_DELIVERY_ENABLED" to "\${{ inputs.delivery-enabled }}",
        )
    private val bindings =
        mapOf(
            "github-token" to "GH_TOKEN",
            "receipt-token" to "IOS_RECEIPT_TOKEN",
            "asc-key-id" to "ASC_KEY_ID",
            "asc-issuer-id" to "ASC_ISSUER_ID",
            "asc-private-key" to "ASC_PRIVATE_KEY",
            "distribution-p12" to "IOS_DISTRIBUTION_P12_BASE64",
            "distribution-p12-password" to "IOS_DISTRIBUTION_P12_PASSWORD",
            "provisioning-profile" to "IOS_PROFILE_BASE64",
            "embedded-profiles" to EMBEDDED_PROFILES,
            "build-files" to BUILD_FILES_INPUT,
        )
    private val allowed =
        mapOf(
            "package" to
                setOf(
                    "github-token",
                    "asc-key-id",
                    "asc-issuer-id",
                    "asc-private-key",
                    "distribution-p12",
                    "distribution-p12-password",
                    "provisioning-profile",
                    "embedded-profiles",
                    "build-files",
                ),
            "deploy-internal" to
                setOf(
                    "github-token",
                    "receipt-token",
                    "asc-key-id",
                    "asc-issuer-id",
                    "asc-private-key",
                ),
        )

    private fun phase(step: Map<*, *>) =
        Regex("mobile-delivery ([A-Za-z][A-Za-z ]*)")
            .matchEntire(step["run"].toString().trim())
            ?.groupValues
            ?.get(1)

    private fun artifact(step: Map<*, *>) =
        step["uses"].toString().startsWith("actions/upload-artifact@")

    fun validate(root: Path) {
        if (phases.keys.none { root.resolve("$it/action.yml").exists() }) return
        val shared =
            workflowSteps(
                    yamlMapping(
                        workflowDocument(root.resolve("verify/action.yml").readText())["runs"]
                    )
                )
                .filter { it["id"] in engineIds }
        for ((action, expected) in phases) {
            val file = "$action/action.yml"
            val path = root.resolve(file)
            require(path.isRegularFile()) { "$file: required delivery composite is missing" }
            val document = workflowDocument(path.readText())
            val runs = yamlMapping(document["runs"])
            require(runs["using"] == "composite") { "$file: expected runs.using: composite" }
            val steps = workflowSteps(runs)
            require(steps.none { it["uses"].toString().startsWith("actions/checkout@") }) {
                "$file: checkout belongs to the calling job, before the delivery composite"
            }
            val engine =
                steps.take(4).map { step ->
                    if (step["id"] != "engine-install") step
                    else
                        step +
                            ("env" to yamlMapping(step["env"]).filterKeys { it !in switches.keys })
                }
            require(engine == shared && steps.take(4).map { it["id"] } == engineIds) {
                "$file: engine cache and installation steps must match the verify composite and run first"
            }
            require(yamlMapping(steps[3]["env"]).filterKeys { it in switches.keys } == switches) {
                "$file: pass the branch and delivery switch to engine setup"
            }
            require(steps.mapNotNull(::phase) == expected) {
                "$file: delivery phases must be exactly $expected in order"
            }
            if (action == "package") requireRunnerCleanupLast(file, steps)
            val inputs = yamlMapping(document["inputs"])
            require(
                inputs.keys.none {
                    Regex("(?i)artifact|run.?id|archive|ipa").containsMatchIn(it.toString())
                }
            ) {
                "$file: no manual artifact-selection inputs"
            }
            require(secretReferences(document.toString()).isEmpty()) {
                "$file: composites receive named inputs, not the secrets context"
            }
            val operation = operations.getValue(action)
            for (step in steps) {
                step["uses"]?.let {
                    require(Regex("[\\w./-]+@[a-f0-9]{40}").matches(it.toString())) {
                        "$file: pin third-party actions to a full SHA"
                    }
                }
                val env = (step["env"] as? Map<*, *>).orEmpty()
                for ((input, variable) in bindings) {
                    val reference = Regex("inputs\\.${Regex.escape(input)}(?![A-Za-z0-9_-])")
                    val references = env.filterValues { reference.containsMatchIn(it.toString()) }
                    require(
                        references.all { (key, value) ->
                            key == variable &&
                                value == "\${{ inputs.$input }}" &&
                                phase(step) == operation &&
                                input in allowed.getValue(action)
                        }
                    ) {
                        "$file: credential $input escaped its operation boundary"
                    }
                    require(
                        !reference.containsMatchIn(step.filterKeys { it != "env" }.toString())
                    ) {
                        "$file: credentials belong only in phase environments"
                    }
                }
                require(
                    !Regex("github\\s*\\.\\s*token", RegexOption.IGNORE_CASE)
                        .containsMatchIn(step.toString())
                ) {
                    "$file: the job token arrives only through the github-token input"
                }
                if (artifact(step))
                    require(
                        yamlMapping(step["with"])["retention-days"] ==
                            PREPARED_PACKAGE_RETENTION_DAYS
                    ) {
                        "$file: bounded package and evidence retention is required"
                    }
            }
            val sealed = steps.filter {
                yamlMapping(it["with"] ?: emptyMap<Any, Any>())["name"] ==
                    "\${{ steps.prepare.outputs.artifact_name }}"
            }
            val evidence = steps.filter { artifact(it) && it["if"] == "always()" && it !in sealed }
            require(
                evidence.size == 1 &&
                    "build/pipeline/$action" in
                        yamlMapping(evidence.single()["with"])["path"].toString()
            ) {
                "$file: always retain build/pipeline/$action evidence"
            }
            if (action == "package") {
                val prepare = steps.single { phase(it) == operation }
                require(
                    prepare["id"] == "prepare" &&
                        sealed.size == 1 &&
                        steps.indexOf(sealed.single()) > steps.indexOf(prepare) &&
                        sealed.single()["if"] == "steps.prepare.outputs.retain == 'true'" &&
                        yamlMapping(sealed.single()["with"])["if-no-files-found"] == "error"
                ) {
                    "$file: retain the sealed package after preparation, exactly as CI does"
                }
            } else {
                require(sealed.isEmpty() && steps.count(::artifact) == 1) {
                    "$file: deployment never builds or retains a package; it uploads this run's sealed one"
                }
            }
            val summary = steps.last { phase(it) != "runnerCleanup" }
            require(
                phase(summary) == summaries.getValue(action) &&
                    summary["if"] == "always() && steps.engine-install.outcome == 'success'" &&
                    (summary["env"] as? Map<*, *>) ==
                        mapOf("DELIVERY_PHASE_OUTCOME" to "\${{ job.status }}")
            ) {
                "$file: finish with the summary step after every outcome"
            }
        }
    }
}
