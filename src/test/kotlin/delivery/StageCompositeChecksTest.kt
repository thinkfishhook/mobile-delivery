package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test
import org.yaml.snakeyaml.Yaml

class StageCompositeChecksTest {
    private val repository = Path.of(System.getProperty("delivery.root"))
    private val actions = listOf("verify", "signoff-check", "commit-stage", "acceptance-stage")

    private fun copy(root: Path) = actions.forEach { action ->
        val target = root.resolve("$action/action.yml")
        target.parent.createDirectories()
        repository.resolve("$action/action.yml").copyTo(target, overwrite = true)
    }

    // Change one stage composite's parsed document and expect the checks to refuse it.
    private fun rejects(
        action: String,
        message: String,
        change: (MutableMap<String, Any?>, MutableList<MutableMap<String, Any?>>) -> Unit,
    ) = temp { root ->
        copy(root)
        StageCompositeChecks().validate(root)
        val path = root.resolve("$action/action.yml")
        @Suppress("UNCHECKED_CAST")
        val document = Yaml().load<Map<String, Any?>>(path.readText()).toMutableMap()
        val runs = yamlMapping(document["runs"]).entries.associate { it.key.toString() to it.value }
        val steps =
            workflowSteps(runs).map { step ->
                step.entries.associate { it.key.toString() to it.value }.toMutableMap()
            }
        val mutable = steps.toMutableList()
        change(document, mutable)
        document["runs"] = runs + ("steps" to mutable)
        path.writeText(Yaml().dump(document))
        val failure = assertFails { StageCompositeChecks().validate(root) }
        assertContains(failure.message.orEmpty(), message)
    }

    private fun MutableList<MutableMap<String, Any?>>.phase(command: String) = single {
        it["run"] == "mobile-delivery $command"
    }

    @Test
    fun `stage composites keep the shared engine and their ordered stage phases`() = temp { root ->
        copy(root)
        StageCompositeChecks().validate(root)
        StageCompositeChecks().validate(repository)
    }

    @Test
    fun `the commit stage runs only when the exact commit has no signoff`() {
        rejects("commit-stage", "signoff") { _, steps -> steps.phase("stage commit").remove("if") }
        rejects("commit-stage", "signoff") { _, steps ->
            steps.phase("selectXcode")["if"] = "always()"
        }
        rejects("commit-stage", "phases") { _, steps ->
            steps.remove(steps.phase("signoff check"))
        }
    }

    @Test
    fun `only the signoff read receives the job token`() {
        rejects("commit-stage", "github-token") { _, steps ->
            steps.phase("stage commit")["env"] = mapOf("GH_TOKEN" to "\${{ inputs.github-token }}")
        }
        rejects("acceptance-stage", "inputs") { document, _ ->
            document["inputs"] = mapOf("github-token" to mapOf("default" to "\${{ github.token }}"))
        }
        rejects("acceptance-stage", "secrets") { _, steps ->
            steps.phase("stage acceptance")["env"] = mapOf("KEY" to "\${{ secrets.KEY }}")
        }
    }

    @Test
    fun `stage composites pin actions, leave checkout to the job and always keep evidence`() {
        rejects("acceptance-stage", "pin") { _, steps ->
            steps.single { it["uses"].toString().startsWith("actions/upload-artifact@") }["uses"] =
                "actions/upload-artifact@v7"
        }
        rejects("commit-stage", "checkout") { _, steps ->
            steps.add(
                0,
                mutableMapOf(
                    "uses" to "actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1",
                    "with" to mapOf("fetch-depth" to 0, "persist-credentials" to false),
                ),
            )
        }
        rejects("acceptance-stage", "evidence") { _, steps ->
            steps.single { it["uses"].toString().startsWith("actions/upload-artifact@") }["if"] =
                "success()"
        }
        rejects("commit-stage", "summary") { _, steps -> steps.remove(steps.last()) }
        rejects("signoff-check", "engine") { _, steps ->
            steps.single { it["id"] == "engine-cache" }["with"] =
                mapOf("path" to "/tmp/engine", "key" to "fixed")
        }
    }

    @Test
    fun `stage composites report the configuration they verified`() {
        rejects("acceptance-stage", "configuration") { document, _ -> document.remove("outputs") }
        rejects("commit-stage", "configuration") { document, _ ->
            document["outputs"] =
                mapOf("signed-off" to yamlMapping(document["outputs"])["signed-off"])
        }
    }
}
