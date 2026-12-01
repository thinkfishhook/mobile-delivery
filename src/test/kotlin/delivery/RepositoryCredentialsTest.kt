package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class RepositoryCredentialsTest {
    @Test
    fun `disabled push still selects verification while enabled preparation diagnoses missing repository inputs`() =
        temp { root ->
            val sha = "a".repeat(40)
            val output = root.resolve("output").apply { writeText("") }
            val env =
                mapOf(
                    "GITHUB_ACTIONS" to "true",
                    "GITHUB_REPOSITORY" to "owner/repo",
                    "GITHUB_JOB" to "ci",
                    "GITHUB_EVENT_NAME" to "push",
                    "GITHUB_REF" to "refs/heads/main",
                    "GITHUB_SHA" to sha,
                    "GITHUB_WORKFLOW_REF" to "owner/repo/.github/workflows/ci.yml@refs/heads/main",
                    "GITHUB_RUN_ID" to "5",
                    "GITHUB_RUN_ATTEMPT" to "1",
                    "GITHUB_OUTPUT" to output.toString(),
                    "DELIVERY_VALIDATION_MODE" to "ci",
                    "DELIVERY_INPUTS" to """{"branch":"main"}""",
                )
            for (enabled in listOf("false", "true")) {
                val commands =
                    RecordingCommands().apply {
                        response("""{"object":{"type":"commit","sha":"$sha"}}""")
                    }
                val tool =
                    SplitTool(root, config, commands, env + ("IOS_DELIVERY_ENABLED" to enabled))
                tool.run("selectSplit")
                assertTrue(Regex("selected<<[^\n]+\ntrue").containsMatchIn(output.readText()))
                commands.response(sha)
                val failure =
                    assertFailsWith<IllegalArgumentException> { tool.run("preparePackage") }
                if (enabled == "true")
                    for (name in
                        listOf("ASC_KEY_ID", "ASC_ISSUER_ID", "ASC_PRIVATE_KEY")) assertContains(
                        failure.message.orEmpty(),
                        "gh secret set $name --repo OWNER/REPO",
                    )
                else assertContains(failure.message.orEmpty(), "Delivery disabled")
                output.writeText("")
            }
        }

    @Test
    fun `private repository callers restrict privileged events and refs and retain credential free PR checks`() =
        temp { root ->
            val examples =
                Path.of(System.getProperty("delivery.root"), "examples/xcode/.github/workflows")
            val workflows = root.resolve(".github/workflows").createDirectories()
            examples.listDirectoryEntries("*.yml").forEach { it.copyTo(workflows.resolve(it.name)) }
            CallerChecks().validate(root)
            for (file in workflows.listDirectoryEntries("*.yml")) {
                val text = file.readText()
                if ("    environment:" !in text) continue
                file.writeText(
                    text
                        .lines()
                        .filterNot { it.startsWith("    environment:") }
                        .joinToString("\n")
                        .replace(
                            "github.event_name == 'workflow_dispatch' || github.event.workflow_run.conclusion == 'success'",
                            "(github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main') || (github.event.workflow_run.event == 'push' && github.event.workflow_run.conclusion == 'success')",
                        )
                        .replace(
                            Regex("(?m)^(  (?:maintenance|release|rollout):)$"),
                            "$1\n    if: github.ref == 'refs/heads/main'",
                        )
                )
            }
            val ci = workflows.resolve("ci.yml")
            val trusted = ci.readText()
            for (unsafe in
                listOf(
                    trusted.replace("  push:", "  pull_request_target:\n  push:"),
                    trusted.replace("branches: [main]", "branches: ['**']"),
                )) {
                ci.writeText(unsafe)
                assertFailsWith<IllegalArgumentException> { CallerChecks().validate(root) }
            }
            ci.writeText(trusted)
            CallerChecks().validate(root)
            val pr = workflows.resolve("pr-checks.yml")
            val readOnly = pr.readText()
            pr.writeText(
                readOnly.replace(
                    "SOURCE_RESULT:",
                    "UNEXPECTED_TOKEN: \${{ secrets.IOS_RECEIPT_TOKEN }}\n          SOURCE_RESULT:",
                )
            )
            assertFailsWith<IllegalArgumentException> { CallerChecks().validate(root) }
            pr.writeText(readOnly)
            val deploy = workflows.resolve("testflight-deploy.yml")
            deploy.writeText(deploy.readText().replace(" && github.ref == 'refs/heads/main'", ""))
            assertFailsWith<IllegalArgumentException> { CallerChecks().validate(root) }
        }
}
