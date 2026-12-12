package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class SplitCompositeChecksTest {
    @Test
    fun `split actions enforce phase order and automatic credential isolation`() = temp { root ->
        val repository = Path.of(System.getProperty("delivery.root"))
        for (action in listOf("ci", "testflight-deploy")) {
            val target = root.resolve("$action/action.yml")
            target.parent.createDirectories()
            repository.resolve("$action/action.yml").copyTo(target)
        }
        SplitCompositeChecks().validate(root)
        val ci = root.resolve("ci/action.yml")
        val original = ci.readText()
        ci.writeText(
            original.replace(
                "run: mobile-delivery verifySource",
                "run: mobile-delivery deployPackage",
            )
        )
        assertFails { SplitCompositeChecks().validate(root) }
        ci.writeText(original)
        val deploy = root.resolve("testflight-deploy/action.yml")
        deploy.writeText(
            deploy
                .readText()
                .replace(
                    "if: steps.select.outputs.manual == 'true' && steps.select.outputs.selected == 'true'",
                    "if: steps.select.outputs.selected == 'true'",
                )
        )
        assertFails { SplitCompositeChecks().validate(root) }
    }

    @Test
    fun `CI and manual deployment bind file payloads exclusively in archive preparation`() =
        temp { root ->
            val repository = Path.of(System.getProperty("delivery.root"))
            for (action in listOf("ci", "testflight-deploy")) {
                val dest = root.resolve("$action/action.yml")
                dest.parent.createDirectories()
                repository.resolve("$action/action.yml").copyTo(dest)
            }
            for ((action, forbidden) in
                listOf("ci" to "verifySource", "testflight-deploy" to "deployPackage")) {
                val dest = root.resolve("$action/action.yml")
                val original = dest.readText()
                val binding = "DELIVERY_BUILD_FILES: \${{ inputs.build-files }}"
                assertContains(original, binding)
                assertEquals(1, original.lines().count { it.trim() == binding })
                val steps = workflowSteps(yamlMapping(workflowDocument(original)["runs"]))
                assertEquals(
                    "\${{ inputs.build-files }}",
                    yamlMapping(
                        steps.single { it["run"] == "mobile-delivery preparePackage" }["env"]
                    )[BUILD_FILES_INPUT],
                )
                val run = "      run: mobile-delivery $forbidden"
                val envStart = if (action == "ci") "      env:\n" else ""
                dest.writeText(original.replace(run, "${envStart}        $binding\n$run"))
                val failure =
                    assertFailsWith<IllegalArgumentException> {
                        SplitCompositeChecks().validate(root)
                    }
                assertContains(
                    failure.message.orEmpty(),
                    if (action == "ci") "Verification cannot receive" else "build-files escaped",
                )
                dest.writeText(original)
            }
        }

    // An app on the Common Workflow has no Continuous Integration workflow to wait for; CordKeeper
    // kept TestFlight Deploy only to upload a branch it picks by hand.
    @Test
    fun `a manual-only deployment caller needs no upstream CI but keeps its stable name`() {
        val manual =
            """
            name: TestFlight Deploy
            on:
              workflow_dispatch:
            jobs:
              deploy:
                steps:
                  - uses: owner/tool/testflight-deploy@${"a".repeat(40)}
              report:
                if: always()
                needs: deploy
                permissions: { contents: read, actions: read, checks: read, issues: write }
                concurrency: { group: mobile-delivery-reporting, queue: max, cancel-in-progress: false }
                steps:
                  - uses: owner/tool/report-failure@${"a".repeat(40)}
                    with: { role: deploy, operation-job: deploy, integration-branch: trunk }
            """
                .trimIndent()
        fun check(text: String) =
            workflowDocument(text).let {
                validateSplitWorkflow(it, yamlMapping(yamlMapping(it["jobs"])["deploy"]), "deploy")
            }
        check(manual)
        val renamed =
            assertFailsWith<IllegalArgumentException> {
                check(manual.replace("name: TestFlight Deploy", "name: TestFlight manual deploy"))
            }
        assertContains(
            renamed.message.orEmpty(),
            "name the workflow `TestFlight Deploy` and keep `workflow_dispatch`",
        )
        val requested =
            assertFailsWith<IllegalArgumentException> {
                check(
                    manual.replace(
                        "on:\n",
                        "on:\n  workflow_run: { workflows: [Continuous Integration], types: [requested] }\n",
                    )
                )
            }
        assertContains(requested.message.orEmpty(), "types: [completed]")
    }

    @Test
    fun `deployment caller rejects manual artifact inputs main-only guards and review dependency`() {
        val valid =
            """
            name: TestFlight Deploy
            on:
              workflow_run: { workflows: [Continuous Integration], types: [completed] }
              workflow_dispatch:
            jobs:
              deploy:
                steps:
                  - uses: owner/tool/testflight-deploy@${"a".repeat(40)}
              report:
                if: always()
                needs: deploy
                permissions: { contents: read, actions: read, checks: read, issues: write }
                concurrency: { group: mobile-delivery-reporting, queue: max, cancel-in-progress: false }
                steps:
                  - uses: owner/tool/report-failure@${"a".repeat(40)}
                    with: { role: deploy, operation-job: deploy, integration-branch: trunk }
            """
                .trimIndent()
        validateSplitWorkflow(
            workflowDocument(valid),
            yamlMapping(yamlMapping(workflowDocument(valid)["jobs"])["deploy"]),
            "deploy",
        )
        for (changed in
            listOf(
                valid.replace(
                    "workflow_dispatch:",
                    "workflow_dispatch:\n    inputs: { artifact_id: { type: string } }",
                ),
                valid.replace("deploy:", "deploy:\n    if: github.ref == 'refs/heads/main'"),
                valid.replace("deploy:", "deploy:\n    needs: ai-review"),
            )) {
            val document = workflowDocument(changed)
            assertFails {
                validateSplitWorkflow(
                    document,
                    yamlMapping(yamlMapping(document["jobs"])["deploy"]),
                    "deploy",
                )
            }
        }
    }
}
