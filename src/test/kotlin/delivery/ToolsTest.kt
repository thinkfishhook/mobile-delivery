package delivery

import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class ToolsTest {
    @Test
    fun `bootstrap defaults to environment secrets and writes repository secrets only on explicit selection`() =
        temp { root ->
            val key = root.resolve("key.p8").apply { writeText("synthetic PRIVATE KEY") }
            val asc =
                root.resolve("asc.json").apply {
                    writeText(
                        """{"key_id":"fake-key","issuer_id":"fake-issuer","private_key_path":"$key"}"""
                    )
                }
            val args =
                listOf(
                    "--asc-config",
                    asc.toString(),
                    "--p12",
                    key.toString(),
                    "--p12-password-file",
                    key.toString(),
                    "--profile",
                    key.toString(),
                )
            for (scope in listOf(null, "environment", "repository")) {
                val commands = RecordingCommands().apply { response(neutralProfileXml) }
                bootstrap(
                    args + scope?.let { listOf("--secret-scope", it) }.orEmpty(),
                    config,
                    commands,
                    mapOf("GITHUB_REPOSITORY" to "owner/app"),
                )
                val writes = commands.calls.filter { it.args.first() == "gh" }
                assertEquals(6, writes.size)
                for (call in writes) {
                    assertEquals(listOf("gh", "secret", "set"), call.args.take(3))
                    assertEquals(
                        listOf("--repo", "owner/app") +
                            (if (scope == "repository") emptyList()
                            else listOf("--env", "ios-delivery")),
                        call.args.drop(4),
                    )
                    assertFalse(call.input.isNullOrEmpty())
                }
            }
            val commands = RecordingCommands()
            assertFailsWith<IllegalArgumentException> {
                bootstrap(
                    args + listOf("--secret-scope", "organisation"),
                    config,
                    commands,
                    emptyMap(),
                )
            }
            assertTrue(commands.calls.isEmpty())
        }

    @Test
    fun `bootstrap rejects a retired app environment file before reading files or writing secrets`() {
        val commands = RecordingCommands()
        val flags =
            listOf("--asc-config", "--p12", "--p12-password-file", "--profile", "--app-build-env")
        val failure =
            assertFailsWith<IllegalArgumentException> {
                bootstrap(flags.flatMap { listOf(it, "nonexistent") }, config, commands, emptyMap())
            }
        assertContains(failure.message.orEmpty(), "Supply --asc-config")
        assertTrue(commands.calls.isEmpty())
    }

    @Test
    fun `unsupported ASC runner names available platforms and a usable iOS runner`() {
        val commands = RecordingCommands()
        commands.responses += CommandResult(0, "Darwin\n", "")
        commands.responses += CommandResult(0, "x86_64\n", "")
        val failure =
            assertFailsWith<IllegalArgumentException> {
                installAsc(Toolchain.bundled, commands, emptyMap())
            }
        assertContains(failure.message.orEmpty(), "Darwin/x86_64")
        assertContains(failure.message.orEmpty(), "macOS/arm64")
        assertContains(failure.message.orEmpty(), "Linux/x86_64")
        assertContains(failure.message.orEmpty(), "runs-on: macos-26")
        assertContains(failure.message.orEmpty(), "arm64 self-hosted Mac")
        assertEquals(
            listOf(listOf("uname", "-s"), listOf("uname", "-m")),
            commands.calls.map { it.args },
        )
    }

    @Test
    fun `supported ASC platforms come from the configured assets`() {
        val commands = RecordingCommands()
        commands.responses += CommandResult(0, "Unknown", "")
        commands.responses += CommandResult(0, "arch", "")
        val toolchain =
            Toolchain.bundled.copy(
                ascAssets = mapOf("Linux/aarch64" to Toolchain.bundled.ascAssets.values.first())
            )
        val failure =
            assertFailsWith<IllegalArgumentException> {
                installAsc(toolchain, commands, emptyMap())
            }
        assertContains(failure.message.orEmpty(), "Supported platforms: Linux/aarch64.")
        assertFalse("Linux/x86_64" in failure.message.orEmpty())
    }
}
