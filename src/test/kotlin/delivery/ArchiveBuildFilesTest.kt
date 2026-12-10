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
    // Drippy's archive failed at once on a missing shared scheme, and with build files set the
    // job said only that output was suppressed.
    @Test
    fun `a failed archive with build files shows Xcode's error lines but never a file value`() {
        val plist =
            """
            <key>API_KEY</key><string>AIzaSyD-synthetic-api-key-0123456789</string>
            <key>BUNDLE_ID</key><string>com.example.app</string>
            """
        val log =
            """
            Command line invocation: xcodebuild -project Example.xcodeproj -scheme Example archive
            note: Using codesigning identity override
            xcodebuild: error: The project named "Example" does not contain a scheme named "Example".
            /src/App/Firebase.swift:12:5: error: cannot find 'Configure' in scope
            /src/App/Firebase.swift:12:5: error: cannot find 'Configure' in scope
            warning: key AIzaSyD-synthetic-api-key-0123456789 echoed by a build script
            error: GoogleService-Info.plist has API_KEY AIzaSyD-synthetic-api-key-0123456789
            ** ARCHIVE FAILED **
            """
                .trimIndent()
        assertEquals(
            listOf(
                "xcodebuild: error: The project named \"Example\" does not contain a scheme named \"Example\".",
                "/src/App/Firebase.swift:12:5: error: cannot find 'Configure' in scope",
                "(an error line that quotes a build file was withheld)",
            ),
            archiveDiagnostics(log, listOf(plist.toByteArray()), public = "com.example.app"),
        )
        // A public identifier the configuration already names is not withheld.
        assertEquals(
            listOf("error: No profile for team matching 'com.example.app' found"),
            archiveDiagnostics(
                "error: No profile for team matching 'com.example.app' found",
                listOf(plist.toByteArray()),
                public = "\"bundle_id\":\"com.example.app\"",
            ),
        )
        assertEquals(
            10,
            archiveDiagnostics((1..20).joinToString("\n") { "error: $it" }, emptyList(), "").size,
        )
    }

    // Drippy's first archive after adding Sign in with Apple failed on its App Store profile.
    @Test
    fun `a profile that lacks a capability is an owner action naming the profile secret`() {
        val source = Path.of("/var/folders/T/delivery-source-1/source")
        val log =
            """
            $source/App.xcodeproj: error: Provisioning profile "App Store" doesn't include the Sign In with Apple capability. (in target 'App' from project 'App')
            $source/App.xcodeproj: error: Provisioning profile "App Store" doesn't include the com.apple.developer.applesignin entitlement. (in target 'App' from project 'App')
            """
                .trimIndent()
        val diagnostics = archiveDiagnostics(log, emptyList(), "", source = source)
        assertEquals(
            "App.xcodeproj: error: Provisioning profile \"App Store\" doesn't include the Sign In with Apple capability. (in target 'App' from project 'App')",
            diagnostics.first(),
        )
        val app = ProvisionedTarget("App", "com.example.app")
        val widget = ProvisionedTarget("AppWidget", "com.example.app.widget")
        val problem = assertNotNull(profileProblem(diagnostics, app, listOf(app, widget)))
        assertIs<OwnerAction>(problem)
        assertEquals(
            "Provisioning profile \"App Store\" for target `App` doesn't include the Sign In with Apple capability.",
            problem.message,
        )
        assertEquals(
            "Regenerate \"App Store\" in the Apple Developer portal so it includes the Sign In with Apple capability, then set it again as `IOS_PROFILE_BASE64` as docs/credentials.md shows. Then use Re-run failed jobs; the stages do not run again.",
            problem.fix,
        )
        val extension =
            profileProblem(
                listOf(
                    "error: Provisioning profile \"Widget\" doesn't include the App Groups capability. (in target 'AppWidget' from project 'App')"
                ),
                app,
                listOf(app, widget),
            )
        assertContains(
            extension!!.fix,
            "the `com.example.app.widget` entry of `IOS_EMBEDDED_PROFILES`",
        )
        assertNull(profileProblem(listOf("error: cannot find 'x' in scope"), app, listOf(app)))
    }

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
