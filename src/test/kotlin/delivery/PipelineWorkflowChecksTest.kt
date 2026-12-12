package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class PipelineWorkflowChecksTest {
    private val repository = Path.of(System.getProperty("delivery.root"))
    private val original = repository.resolve(".github/workflows/common-workflow.yml").readText()

    private fun checked(text: String, file: String = "common-workflow.yml") = temp { root ->
        for (action in
            listOf(
                "verify",
                "select-xcode",
                "testflight",
                "reconcile",
                "app-store-release",
                "app-store-rollout",
                "signoff-check",
                "commit-stage",
                "acceptance-stage",
                "package",
                "deploy-internal",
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
            listOf(
                "Signoff",
                "Commit stage",
                "Acceptance stage",
                "Package",
                "Deploy internal",
                "Report Package",
                "Report Deploy internal",
            ),
            jobs.values.map { yamlMapping(it)["name"] },
        )
    }

    @Test
    fun `a signed-off commit passes on the light runner and any other commit runs the commit stage`() {
        rejects("signoff") {
            it.replace(
                "runs-on: \${{ needs.signoff.outputs.signed-off == 'true' && fromJSON(inputs.light-runner) || fromJSON(inputs.runner) }}",
                "runs-on: \${{ fromJSON(inputs.runner) }}",
            )
        }
        rejects("signoff") { it.replace("    needs: signoff\n", "") }
    }

    @Test
    fun `every job runs on a runner the caller chooses`() {
        val jobs = yamlMapping(workflowDocument(original)["jobs"])
        for (id in listOf("signoff", "report-package", "report-deploy")) assertEquals(
            "\${{ fromJSON(inputs.light-runner) }}",
            yamlMapping(jobs[id])["runs-on"],
        )
        val document = workflowDocument(original)
        val call = yamlMapping(yamlMapping(document["on"] ?: document[true])["workflow_call"])
        val inputs = yamlMapping(call["inputs"])
        assertEquals("\"ubuntu-latest\"", yamlMapping(inputs["light-runner"])["default"])
        rejects("caller input") {
            it.replaceFirst(
                "runs-on: \${{ fromJSON(inputs.light-runner) }}",
                "runs-on: ubuntu-latest",
            )
        }
        rejects("light-runner") {
            it.replaceFirst(
                "runs-on: \${{ fromJSON(inputs.light-runner) }}",
                "runs-on: \${{ fromJSON(inputs.runner) }}",
            )
        }
        rejects("light-runner") {
            it.replace(
                "needs.signoff.outputs.signed-off == 'true' && fromJSON(inputs.light-runner)",
                "needs.signoff.outputs.signed-off == 'true' && 'ubuntu-latest'",
            )
        }
        rejects("runs-on") {
            it.replace(
                "    needs: deploy\n    if: always() && needs.deploy.result != 'skipped'\n    runs-on: \${{ fromJSON(inputs.light-runner) }}\n",
                "    needs: deploy\n    if: always() && needs.deploy.result != 'skipped'\n    runs-on: ubuntu-latest\n",
            )
        }
        rejects("runs-on") {
            it.replace(
                "runs-on: \${{ fromJSON(inputs.acceptance-runner != '' && inputs.acceptance-runner || inputs.runner) }}",
                "runs-on: macos-26",
            )
        }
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
                "      - name: Check out the Common Workflow at the called commit\n        uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n        with:\n          repository: \${{ job.workflow_repository }}\n          ref: \${{ job.workflow_sha }}\n          path: .mobile-delivery\n          persist-credentials: false\n",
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
                "    permissions: { contents: read }\n    outputs:",
                "    permissions: { contents: write }\n    outputs:",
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

    private val packageIf =
        "    if: github.event_name == 'push' && github.ref == format('refs/heads/{0}', inputs.branch) && inputs.delivery-enabled != 'false'\n"

    @Test
    fun `only a candidate that passed both stages is packaged and only its package is deployed`() {
        rejects("needs") {
            it.replace("    needs: [commit, acceptance]\n", "    needs: commit\n")
        }
        rejects("integration push") { it.replace(packageIf, "") }
        rejects("integration push") {
            it.replace("&& needs.package.outputs.packaged == 'true'", "")
        }
        rejects("needs") { it.replace("    needs: package\n", "    needs: acceptance\n") }
        rejects("configuration") {
            it.replace(
                "acceptance-configuration: \${{ needs.acceptance.outputs.configuration }}",
                "acceptance-configuration: \${{ needs.commit.outputs.configuration }}",
            )
        }
        rejects("configuration") {
            it.replaceFirst("      configuration: \${{ steps.stage.outputs.configuration }}\n", "")
        }
    }

    @Test
    fun `package and deploy hold the delivery lock and their minimum permissions`() {
        rejects("ios-delivery") {
            it.replaceFirst(
                "concurrency: { group: ios-delivery, queue: max, cancel-in-progress: false }",
                "concurrency: { group: ios-delivery, cancel-in-progress: true }",
            )
        }
        rejects("permissions") {
            it.replace(
                "permissions: { contents: read, actions: read, issues: write }",
                "permissions: { contents: write, actions: read, issues: write }",
            )
        }
        rejects("permissions") {
            it.replace(
                "permissions: { contents: write, actions: read, issues: write }",
                "permissions: { contents: write, actions: write, issues: write }",
            )
        }
        rejects("ios-delivery environment") {
            it.replaceFirst(
                "    environment: { name: ios-delivery, deployment: false }\n",
                "    environment: { name: '\${{ inputs.environment }}', deployment: false }\n",
            )
        }
        rejects("ios-delivery environment") {
            it.replaceFirst(
                "    environment: { name: ios-delivery, deployment: false }\n",
                "",
            )
        }
    }

    @Test
    fun `credentials always come from the ios-delivery environment`() {
        val document = workflowDocument(original)
        val call = yamlMapping(yamlMapping(document["on"] ?: document[true])["workflow_call"])
        assertFalse("credential-scope" in yamlMapping(call["inputs"]))
        val jobs = yamlMapping(document["jobs"])
        for (id in listOf("package", "deploy")) assertEquals(
            mapOf("name" to "ios-delivery", "deployment" to false),
            yamlMapping(jobs[id])["environment"],
        )
        rejects("expected inputs") {
            it.replace(
                "    inputs:\n      branch:\n",
                "    inputs:\n      credential-scope:\n        type: string\n        default: environment\n      branch:\n",
            )
        }
    }

    @Test
    fun `secrets reach only package and deploy and only the ones each uses`() {
        rejects("secrets reach only") {
            it.replace(
                "        uses: ./.mobile-delivery/acceptance-stage\n",
                "        uses: ./.mobile-delivery/acceptance-stage\n        env: { KEY: '\${{ secrets.ASC_PRIVATE_KEY }}' }\n",
            )
        }
        rejects("secrets reach only") {
            it.replace(
                "          receipt-token: \${{ secrets.IOS_RECEIPT_TOKEN }}\n",
                "          receipt-token: \${{ secrets.IOS_RECEIPT_TOKEN }}\n          distribution-p12: \${{ secrets.IOS_DISTRIBUTION_P12_BASE64 }}\n",
            )
        }
        rejects("environment") {
            it.replace(
                "    permissions: { contents: read }\n    outputs:",
                "    permissions: { contents: read }\n    environment: ios-delivery\n    outputs:",
            )
        }
        rejects("declare exactly") {
            it.replace("      IOS_RECEIPT_TOKEN:\n", "      RECEIPT_TOKEN:\n")
        }
        rejects("bind exactly") {
            it.replace(
                "asc-private-key: \${{ secrets.ASC_PRIVATE_KEY }}\n          receipt-token",
                "asc-private-key: \${{ secrets.ASC_KEY_ID }}\n          receipt-token",
            )
        }
    }

    @Test
    fun `package and deploy failures reach the independent reporter`() {
        rejects("report role package") {
            it.replace("          role: package\n", "          role: ci\n")
        }
        rejects("report deploy after every outcome") {
            it.replace(
                "    if: always() && needs.deploy.result != 'skipped'\n",
                "    if: needs.deploy.result == 'failure'\n",
            )
        }
        rejects("Issues write") {
            it.replace(
                "    permissions: { contents: read, actions: read, checks: read, issues: write }\n    concurrency: { group: mobile-delivery-reporting",
                "    permissions: { contents: write, actions: read, checks: read, issues: write }\n    concurrency: { group: mobile-delivery-reporting",
            )
        }
        rejects("secrets reach only") {
            it.replace(
                "          operation-job: Package\n",
                "          operation-job: Package\n          github-token: \${{ secrets.IOS_RECEIPT_TOKEN }}\n",
            )
        }
    }
}
