package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test
import org.yaml.snakeyaml.Yaml

class DeliveryCompositeChecksTest {
    private val repository = Path.of(System.getProperty("delivery.root"))
    private val actions = listOf("verify", "package", "deploy-internal")

    private fun copy(root: Path) = actions.forEach { action ->
        val target = root.resolve("$action/action.yml")
        target.parent.createDirectories()
        repository.resolve("$action/action.yml").copyTo(target, overwrite = true)
    }

    private fun rejects(
        action: String,
        message: String,
        change: (MutableMap<String, Any?>, MutableList<MutableMap<String, Any?>>) -> Unit,
    ) = temp { root ->
        copy(root)
        DeliveryCompositeChecks().validate(root)
        val path = root.resolve("$action/action.yml")
        val document = Yaml().load<Map<String, Any?>>(path.readText()).toMutableMap()
        val runs = yamlMapping(document["runs"]).entries.associate { it.key.toString() to it.value }
        val steps =
            workflowSteps(runs)
                .map { step ->
                    step.entries.associate { it.key.toString() to it.value }.toMutableMap()
                }
                .toMutableList()
        change(document, steps)
        document["runs"] = runs + ("steps" to steps)
        path.writeText(Yaml().dump(document))
        val failure = assertFails { DeliveryCompositeChecks().validate(root) }
        assertContains(failure.message.orEmpty(), message)
    }

    private fun MutableList<MutableMap<String, Any?>>.phase(command: String) = single {
        it["run"] == "mobile-delivery $command"
    }

    @Test
    fun `delivery composites keep the shared engine their phases and the sealed package`() =
        temp { root ->
            copy(root)
            DeliveryCompositeChecks().validate(root)
            DeliveryCompositeChecks().validate(repository)
        }

    @Test
    fun `deployment never builds or retains a package`() {
        rejects("deploy-internal", "phases") { _, steps ->
            steps.add(
                4,
                mutableMapOf("shell" to "bash", "run" to "mobile-delivery package prepare"),
            )
        }
        rejects("deploy-internal", "never builds") { _, steps ->
            steps.add(
                5,
                mutableMapOf(
                    "uses" to "actions/upload-artifact@043fb46d1a93c77aae656e7c1c64a875d1fc6a0a",
                    "with" to
                        mapOf(
                            "name" to "\${{ steps.prepare.outputs.artifact_name }}",
                            "path" to "build",
                            "retention-days" to 14,
                        ),
                ),
            )
        }
        rejects("deploy-internal", "artifact-selection") { document, _ ->
            document["inputs"] =
                yamlMapping(document["inputs"]) + ("artifact-name" to mapOf("required" to true))
        }
    }

    @Test
    fun `credentials reach only the phase that uses them`() {
        rejects("package", "escaped") { _, steps ->
            steps.phase("installAsc")["env"] =
                mapOf("ASC_PRIVATE_KEY" to "\${{ inputs.asc-private-key }}")
        }
        rejects("deploy-internal", "escaped") { document, steps ->
            document["inputs"] =
                yamlMapping(document["inputs"]) + ("distribution-p12" to mapOf("required" to true))
            steps.phase("deploy internal")["env"] =
                yamlMapping(steps.phase("deploy internal")["env"]) +
                    ("IOS_DISTRIBUTION_P12_BASE64" to "\${{ inputs.distribution-p12 }}")
        }
        rejects("package", "secrets context") { _, steps ->
            steps.phase("package prepare")["env"] =
                yamlMapping(steps.phase("package prepare")["env"]) +
                    ("KEY" to "\${{ secrets.KEY }}")
        }
        rejects("package", "job token") { _, steps ->
            steps.phase("selectXcode")["env"] = mapOf("GH_TOKEN" to "\${{ github.token }}")
        }
        rejects("package", "checkout") { _, steps ->
            steps.add(
                4,
                mutableMapOf("uses" to "actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1"),
            )
        }
    }

    @Test
    fun `package retains the sealed package exactly as CI does and always reports`() {
        rejects("package", "sealed package") { _, steps ->
            steps.removeIf { it["id"] == "package" }
        }
        rejects("package", "sealed package") { _, steps ->
            steps.single { it["id"] == "package" }["if"] = "always()"
        }
        rejects("package", "evidence") { _, steps ->
            steps.removeIf { it["name"] == "Retain package evidence" }
        }
        rejects("package", "summary") { _, steps -> steps.removeLast() }
        rejects("deploy-internal", "credential scope") { _, steps ->
            steps[3]["env"] = yamlMapping(steps[3]["env"]) - "DELIVERY_CREDENTIAL_SCOPE"
        }
    }
}
