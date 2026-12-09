package delivery

import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class ArchiveBuildFilesTest {
    private val file = ArchiveBuildFile("SDK_FILE", "app/config", FileEncoding.BASE64)
    private val raw = """{"SDK_FILE":"YWJj"}"""
    private val commands = RecordingCommands()

    private fun stage(
        root: Path,
        path: String = file.path,
        input: String? = raw,
        action: () -> Unit,
    ) =
        withArchiveBuildFiles(
            root,
            listOf(file.copy(path = path)),
            input,
            commands,
            emptyMap(),
            action,
        )

    @Test
    fun `bad file inputs identify the declared name without printing payloads`() = temp { root ->
        for (value in
            listOf(
                null,
                "{}",
                "[]",
                "malformed-hidden-value",
                """{"SDK_FILE":null}""",
                """{"SDK_FILE":"invalid-hidden-value"}""",
            )) {
            val error =
                assertFailsWith<IllegalArgumentException> {
                    stage(root, input = value) { fail("archive invoked") }
                }
            assertContains(error.message.orEmpty(), file.input)
            assertFalse("hidden-value" in error.toString())
        }
        assertTrue(commands.calls.isEmpty())
        assertTrue(root.listDirectoryEntries().isEmpty())
    }

    // GNU base64 wraps at 76 columns, and a value pasted into GitHub can end in a newline.
    @Test
    fun `wrapped base64 decodes to the same file`() = temp { root ->
        root.resolve("app").createDirectories()
        var staged = ""
        stage(root, input = """{"SDK_FILE":"YW\nJj\r\n"}""") {
            staged = root.resolve(file.path).readText()
        }
        assertEquals("abc", staged)
    }

    @Test
    fun `invalid paths and reserved credential names cannot become file inputs`() {
        for (path in
            listOf(
                "../outside",
                "/abs",
                "safe/../outside",
                "x/./y",
                "x//y",
                "x/",
                ".Git/config",
                "D:\\outside",
                "line\nbreak",
            )) assertFailsWith<IllegalArgumentException> { file.copy(path = path) }
        for (name in
            listOf(
                "ASC_PRIVATE_KEY",
                "IOS_RECEIPT_TOKEN",
                "GH_TOKEN",
                "PATH",
                "DELIVERY_BUILD_FILES",
            )) assertFailsWith<IllegalArgumentException> { file.copy(input = name) }
        assertFailsWith<IllegalArgumentException> {
            config.copy(buildFiles = listOf(file), buildEnvironment = listOf(file.input))
        }
        assertFailsWith<IllegalArgumentException> {
            config.copy(buildFiles = listOf(file, file.copy(path = file.path.uppercase())))
        }
    }

    @Test
    fun `reject linked existing and missing tracked destinations and unwind partial staging`() =
        temp { root ->
            val tree = root.resolve("worktree").createDirectory()
            val outside = root.resolve("original").apply { writeText("untouched") }
            tree.resolve("link").createSymbolicLinkPointingTo(outside)
            tree.resolve("escape").createSymbolicLinkPointingTo(root)
            tree.resolve("existing").writeText("untouched")
            for (path in
                listOf(
                    "link",
                    "escape/original",
                    "existing",
                    "deleted",
                    "tracked-dir",
                    "submodule/file",
                )) {
                commands.response("deleted\u0000tracked-dir/file\u0000submodule\u0000")
                assertFailsWith<IllegalArgumentException> {
                    withArchiveBuildFiles(
                        tree,
                        listOf(file, file.copy(path = path)),
                        raw,
                        commands,
                        emptyMap(),
                    ) {
                        fail("archive invoked")
                    }
                }
                assertFalse(tree.resolve("app").exists())
                assertEquals("untouched", outside.readText())
                assertEquals("untouched", tree.resolve("existing").readText())
            }
        }

    @Test
    fun `remove staged files after errors and cancellation while preserving other outputs`() =
        temp { root ->
            for (error in
                listOf(IllegalStateException("failure"), CancellationException("cancelled"))) {
                assertSame(
                    error,
                    assertFails {
                        stage(root) {
                            assertEquals("abc", root.resolve(file.path).readText())
                            root.resolve("app/generated").writeText("from build")
                            throw error
                        }
                    },
                )
                assertFalse(root.resolve(file.path).exists())
                assertEquals("from build", root.resolve("app/generated").readText())
            }
        }
}
