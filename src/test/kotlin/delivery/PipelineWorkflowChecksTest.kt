package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class PipelineWorkflowChecksTest {
    private val repository = Path.of(System.getProperty("delivery.root"))
    private val original = repository.resolve(".github/workflows/pipeline.yml").readText()

    private fun checked(text: String, file: String = "pipeline.yml") = temp { root ->
        for (action in
            listOf(
                "verify",
                "select-xcode",
                "testflight",
                "maintenance",
                "app-store-release",
                "app-store-rollout",
                "signoff-check",
                "commit-stage",
                "acceptance-stage",
            )) {
            val target = root.resolve("$action/action.yml")
            target.parent.createDirectories()
            repository.resolve("$action/action.yml").copyTo(target)
        }
        root.resolve(".github/workflows").createDirectories().resolve(file).writeText(text)
        WorkflowChecks().validate(root)
    }

    private fun rejects(message: String, change: (String) -> String) {
        val changed = change(original)
        assertNotEquals(original, changed, "fixture change did not apply")
        val failure = assertFails { checked(changed) }
        assertContains(failure.message.orEmpty(), message)
    }

    @Test
    fun `the shared pipeline names its stage jobs and passes the safety checks`() {
        checked(original)
        val jobs = yamlMapping(workflowDocument(original)["jobs"])
        assertEquals(
            listOf("Signoff", "Commit stage", "Acceptance stage"),
            jobs.values.map { yamlMapping(it)["name"] },
        )
    }

    @Test
    fun `a signed-off commit passes on Linux and any other commit runs the commit stage`() {
        rejects("signoff") {
            it.replace(
                "runs-on: \${{ needs.signoff.outputs.signed-off == 'true' && 'ubuntu-latest' || fromJSON(inputs.runner) }}",
                "runs-on: \${{ fromJSON(inputs.runner) }}",
            )
        }
        rejects("signoff") { it.replace("    needs: signoff\n", "") }
    }

    @Test
    fun `acceptance runs only for integration pushes with newest-wins concurrency`() {
        rejects("newest wins") {
            it.replace(
                "      group: pipeline-acceptance-\${{ inputs.branch }}\n",
                "      group: pipeline-acceptance-\${{ inputs.branch }}\n      queue: max\n",
            )
        }
        rejects("newest wins") {
            it.replace(
                "pipeline-acceptance-\${{ inputs.branch }}\n      cancel-in-progress: false",
                "pipeline-acceptance-\${{ inputs.branch }}\n      cancel-in-progress: true",
            )
        }
        rejects("ios-delivery") {
            it.replace("pipeline-acceptance-\${{ inputs.branch }}", "ios-delivery")
        }
        rejects("integration push") {
            it.replace(
                "    if: github.event_name == 'push' && github.ref == format('refs/heads/{0}', inputs.branch)\n",
                "",
            )
        }
        rejects("needs") { it.replace("    needs: commit\n", "    needs: signoff\n") }
    }

    @Test
    fun `stage composites come only from this repository at the called commit`() {
        rejects("job.workflow_sha") {
            it.replaceFirst("ref: \${{ job.workflow_sha }}", "ref: trunk")
        }
        rejects("before") {
            it.replaceFirst(
                "      - name: Check out the shared pipeline at the called commit\n        uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n        with:\n          repository: \${{ job.workflow_repository }}\n          ref: \${{ job.workflow_sha }}\n          path: .mobile-delivery\n          persist-credentials: false\n",
                "",
            )
        }
        val failure = assertFails {
            checked(
                """
                name: Elsewhere
                on: { push: { branches: [trunk] } }
                permissions: { contents: read }
                jobs:
                  commit:
                    runs-on: macos-26
                    steps:
                      - uses: ./.mobile-delivery/commit-stage
                """
                    .trimIndent(),
                "elsewhere.yml",
            )
        }
        assertContains(failure.message.orEmpty(), "pinned")
    }

    @Test
    fun `stage jobs hold read-only permissions and no secrets`() {
        rejects("permissions") {
            it.replace(
                "    permissions: { contents: read }\n    # Newest",
                "    permissions: { contents: write }\n    # Newest",
            )
        }
        rejects("permissions") { it.replace("permissions: {}\n", "") }
        rejects("secrets") {
            it.replace(
                "        uses: ./.mobile-delivery/acceptance-stage\n",
                "        uses: ./.mobile-delivery/acceptance-stage\n        env: { KEY: '\${{ secrets.KEY }}' }\n",
            )
        }
        rejects("name") { it.replace("name: Acceptance stage\n", "name: UI tests\n") }
    }
}
