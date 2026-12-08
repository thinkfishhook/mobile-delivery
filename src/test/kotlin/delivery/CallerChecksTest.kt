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

    @Test
    fun `pipeline example calls the shared workflow with one pin and read-only permissions`() =
        temp { root ->
            val repository = Path.of(System.getProperty("delivery.root"))
            val example = repository.resolve("examples/pipeline/.github")
            val workflow = root.resolve(".github/workflows/pipeline.yml")
            workflow.parent.createDirectories()
            example.resolve("delivery.json").copyTo(root.resolve(".github/delivery.json"))
            val original = example.resolve("workflows/pipeline.yml").readText()
            workflow.writeText(original)
            CallerChecks().validate(root)
            val pin = Regex("pipeline\\.yml@([a-f0-9]{40})").find(original)!!.groupValues[1]
            for ((change, problem) in
                listOf(
                    original.replace("pipeline.yml@$pin", "pipeline.yml@v1") to
                        "full immutable SHA",
                    original.replace("pipeline.yml@$pin", "release.yml@$pin") to
                        "unknown shared workflow",
                    original.replace("    with:\n", "    secrets: inherit\n    with:\n") to
                        "no secrets",
                    original.replace(
                        "permissions: { contents: read, statuses: read }",
                        "permissions: { contents: write, statuses: read }",
                    ) to "permissions",
                    original.replace("  pull_request:\n", "  pull_request_target:\n") to
                        "pull_request_target",
                    original.replace("  push:\n    branches: [main]\n", "  push:\n") to "branches",
                    original.replace("      branch: main\n", "      branch: release\n") to "branch",
                    original.replace("runner: '\"macos-26\"'", "runner: macos-26") to "JSON",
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
