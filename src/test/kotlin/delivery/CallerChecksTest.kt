package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class CallerChecksTest {
    @Test
    fun `caller checks operate without tool sources and reject mutable or incoherent pins`() =
        temp { root ->
            val path = root.resolve(".github/workflows/verify.yml")
            path.parent.createDirectories()
            val valid =
                """
                name: Dependency PR verification
                on: { pull_request: { types: [opened, synchronize] } }
                permissions: { contents: read }
                jobs:
                  verify:
                    runs-on: macos-26
                    steps:
                      - uses: thinkfishhook/mobile-delivery/verify@${"a".repeat(40)}
                      - uses: thinkfishhook/mobile-delivery/select-xcode@${"a".repeat(40)}
                """
                    .trimIndent()
            path.writeText(valid)
            runTask(arrayOf("callerChecks"), root, emptyMap(), RecordingCommands())
            val setup = root.resolve(".github/actions/setup/action.yml")
            setup.parent.createDirectories()
            setup.writeText(
                """runs: { using: composite, steps: [{ uses: 'thinkfishhook/mobile-delivery/select-xcode@${"b".repeat(40)}' }] }"""
            )
            assertFails { CallerChecks().validate(root) }
            setup.deleteExisting()

            for (changed in
                listOf(
                    valid.replace("verify@${"a".repeat(40)}", "verify@v1"),
                    valid.replace(
                        "select-xcode@${"a".repeat(40)}",
                        "select-xcode@${"b".repeat(40)}",
                    ),
                    valid.replace("steps:", "env: { ASC_PRIVATE_KEY: secret }\n    steps:"),
                    valid.replace(
                        "- uses:",
                        "- env: { KEY: '${'$'}{{ secrets.OPENAI_API_KEY }}' }\n        uses:",
                    ),
                )) {
                path.writeText(changed)
                assertFails {
                    runTask(arrayOf("callerChecks"), root, emptyMap(), RecordingCommands())
                }
            }
        }

    @Test
    fun `declared app values survive while delivery and provider credentials remain forbidden`() =
        temp { root ->
            root
                .resolve(".github")
                .createDirectories()
                .resolve("delivery.json")
                .writeText("""{"build_environment":["ANALYTICS_KEY"]}""")
            val path = root.resolve(".github/workflows/verify.yml")
            path.parent.createDirectories()
            val valid =
                """
                name: Verification
                on: { pull_request: null }
                permissions: { contents: read }
                jobs:
                  verify:
                    runs-on: macos-26
                    steps:
                      - uses: thinkfishhook/mobile-delivery/verify@${"a".repeat(40)}
                        env: { ANALYTICS_KEY: '${'$'}{{ secrets.ANALYTICS_KEY }}' }
                """
                    .trimIndent()
            path.writeText(valid)
            CallerChecks().validate(root)
            for (key in listOf("ASC_PRIVATE_KEY", "OPENAI_API_KEY", "GITHUB_TOKEN")) {
                path.writeText(valid.replace("ANALYTICS_KEY", key))
                assertFails { CallerChecks().validate(root) }
            }
        }

    private fun pipelineExample(root: Path): Path {
        val repository = Path.of(System.getProperty("delivery.root"))
        val example = repository.resolve("examples/pipeline/.github")
        val workflows = root.resolve(".github/workflows").createDirectories()
        example.resolve("delivery.json").copyTo(root.resolve(".github/delivery.json"), true)
        example.resolve("workflows").listDirectoryEntries("*.yml").forEach {
            it.copyTo(workflows.resolve(it.name), true)
        }
        return workflows.resolve("pipeline.yml")
    }

    @Test
    fun `pipeline example replaces CI and deployment with one pinned call and named secrets`() =
        temp { root ->
            val repository = Path.of(System.getProperty("delivery.root"))
            val workflow = pipelineExample(root)
            val original = workflow.readText()
            CallerChecks().validate(root)
            val pin = Regex("pipeline\\.yml@([a-f0-9]{40})").find(original)!!.groupValues[1]
            val permissions =
                "permissions: { contents: write, actions: read, checks: read, issues: write, statuses: read }"
            for ((change, problem) in
                listOf(
                    original.replace("pipeline.yml@$pin", "pipeline.yml@v1") to
                        "full immutable SHA",
                    original.replace("pipeline.yml@$pin", "release.yml@$pin") to
                        "unknown shared workflow",
                    original.replace("    secrets:\n", "    secrets: inherit\n    other:\n") to
                        "secrets: inherit",
                    original.replace(
                        "ASC_PRIVATE_KEY: \${{ secrets.ASC_PRIVATE_KEY }}",
                        "ASC_PRIVATE_KEY: \${{ secrets.OTHER_KEY }}",
                    ) to "by its own name",
                    original.replace(
                        "      IOS_RECEIPT_TOKEN: \${{ secrets.IOS_RECEIPT_TOKEN }}\n",
                        "      IOS_RECEIPT_TOKEN: \${{ secrets.IOS_RECEIPT_TOKEN }}\n      GH_TOKEN: \${{ github.token }}\n",
                    ) to "declares only",
                    original.replace(permissions, "permissions: write-all") to "permissions",
                    original.replace(
                        permissions,
                        permissions.replace("actions: read", "actions: write"),
                    ) to "permissions",
                    original.replace("    name: Pipeline\n", "    name: Delivery\n") to
                        "name the caller job Pipeline",
                    original.replace(
                        "delivery-enabled: \${{ vars.IOS_DELIVERY_ENABLED }}",
                        "delivery-enabled: true",
                    ) to "delivery-enabled",
                    original.replace(
                        "credential-scope: environment",
                        "credential-scope: organization",
                    ) to "credential-scope",
                    original.replace("  pull_request:\n", "  pull_request_target:\n") to
                        "pull_request_target",
                    original.replace("  push:\n    branches: [main]\n", "  push:\n") to "branches",
                    original.replace("      branch: main\n", "      branch: release\n") to "branch",
                    original.replace("runner: '\"macos-26\"'", "runner: macos-26") to "JSON",
                    original.replace(
                        "runner: '\"macos-26\"'",
                        "runner: '\"macos-26\"'\n      light-runner: ubuntu-latest",
                    ) to "light-runner",
                    original.replace(
                        "runner: '\"macos-26\"'",
                        "runner: '\"macos-26\"'\n      package-runner: '{\"group\": 1}'",
                    ) to "package-runner",
                )) {
                assertNotEquals(original, change)
                workflow.writeText(change)
                val failure = assertFails { CallerChecks().validate(root) }
                assertContains(failure.message.orEmpty(), problem)
            }
            workflow.writeText(original)
            root
                .resolve(".github/workflows/maintenance.yml")
                .writeText(
                    repository
                        .resolve("examples/xcode/.github/workflows/maintenance.yml")
                        .readText()
                )
            val failure = assertFails { CallerChecks().validate(root) }
            assertContains(failure.message.orEmpty(), "one coherent full SHA")
        }

    @Test
    fun `pipeline callers support repository secrets only for filtered integration pushes`() =
        temp { root ->
            val workflow = pipelineExample(root)
            val repository =
                workflow
                    .readText()
                    .replace("credential-scope: environment", "credential-scope: repository")
            workflow.writeText(repository)
            CallerChecks().validate(root)
            for ((change, problem) in
                listOf(
                    repository.replace(
                        "    branches: [main]\n  pull_request:",
                        "    branches: [main, release]\n  pull_request:",
                    ) to "branches: [main]",
                    repository.replace(
                        "  pull_request:\n",
                        "  workflow_dispatch:\n  pull_request:\n",
                    ) to "only push and pull_request",
                )) {
                assertNotEquals(repository, change)
                workflow.writeText(change)
                assertContains(
                    assertFails { CallerChecks().validate(root) }.message.orEmpty(),
                    problem,
                )
            }
        }

    @Test
    fun `a stages-only pipeline caller needs no secrets but apps with build environment values stay on CI`() =
        temp { root ->
            val workflow = pipelineExample(root)
            val stagesOnly =
                workflow
                    .readText()
                    .replace(
                        "delivery-enabled: \${{ vars.IOS_DELIVERY_ENABLED }}",
                        "delivery-enabled: 'false'",
                    )
                    .substringBefore("    # Named secrets only.")
            workflow.writeText(stagesOnly)
            CallerChecks().validate(root)
            workflow.writeText(
                stagesOnly.replace(
                    "delivery-enabled: 'false'",
                    "delivery-enabled: \${{ vars.IOS_DELIVERY_ENABLED }}",
                )
            )
            assertContains(
                assertFails { CallerChecks().validate(root) }.message.orEmpty(),
                "pass the named delivery secrets",
            )
            workflow.writeText(stagesOnly)
            val configuration = root.resolve(".github/delivery.json")
            configuration.writeText(
                configuration
                    .readText()
                    .replaceFirst("{", "{\n  \"build_environment\": [\"SDK_KEY\"],")
            )
            assertContains(
                assertFails { CallerChecks().validate(root) }.message.orEmpty(),
                "build_environment",
            )
        }

    @Test
    fun `package and deploy re-check the app caller at run time`() = temp { root ->
        pipelineExample(root)
        val env =
            mapOf(
                "GITHUB_WORKFLOW_REF" to "owner/app/.github/workflows/pipeline.yml@refs/heads/main",
                "DELIVERY_ACTION_BRANCH" to "main",
                "DELIVERY_CREDENTIAL_SCOPE" to "environment",
            )
        validatePipelineRun(root, env)
        assertContains(
            assertFails {
                validatePipelineRun(root, env + ("DELIVERY_CREDENTIAL_SCOPE" to "repository"))
            }
                .message
                .orEmpty(),
            "credential-scope",
        )
        assertContains(
            assertFails { validatePipelineRun(root, env + ("DELIVERY_ACTION_BRANCH" to "release")) }
                .message
                .orEmpty(),
            "branch",
        )
        val workflow = root.resolve(".github/workflows/pipeline.yml")
        workflow.writeText(
            workflow.readText().replace("    secrets:\n", "    secrets: inherit\n    other:\n")
        )
        assertFails { validatePipelineRun(root, env) }
    }

    @Test
    fun `native and KMP examples pass caller policy and reject unsafe manual deployment`() =
        temp { root ->
            val repository = Path.of(System.getProperty("delivery.root"))
            for (example in listOf("xcode", "kmp")) {
                val source = repository.resolve("examples/$example/.github/workflows")
                assertTrue(source.isDirectory(), "Missing $example callers")
                val target = root.resolve(".github/workflows").createDirectories()
                target.listDirectoryEntries().forEach { it.deleteExisting() }
                source.listDirectoryEntries("*.yml").forEach { it.copyTo(target.resolve(it.name)) }
                CallerChecks().validate(root)
                val deploy = target.resolve("testflight-deploy.yml")
                val original = deploy.readText()
                for (changed in
                    listOf(
                        original.replace(
                            "  deploy:\n",
                            "  deploy:\n    if: github.ref == 'refs/heads/main'\n",
                        ),
                        original.replace(
                            "  workflow_dispatch:",
                            "  workflow_dispatch:\n    inputs: { artifact_id: { type: string } }",
                        ),
                    )) {
                    deploy.writeText(changed)
                    assertFails { CallerChecks().validate(root) }
                }
            }
        }
}
