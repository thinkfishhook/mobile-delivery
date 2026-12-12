package delivery

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

private val subject = "c".repeat(40)

// A clean pipeline checkout: app commands write JUnit reports into the snapshot they run in.
internal class StageApp(private val failing: Map<String, String> = emptyMap()) {
    val ran = mutableListOf<Pair<String, Path?>>()
    val worktrees = mutableListOf<String>()
    val commands =
        RecordingCommands().apply {
            respond = { call ->
                when (val name = call.args.first()) {
                    "uname" -> CommandResult(0, "arm64", "")
                    "defaults" -> CommandResult(1, "", "no custom DerivedData location")
                    "xcodebuild" -> CommandResult(0, "Xcode ${config.xcode}", "")
                    "git" -> {
                        if (call.args.getOrNull(1) == "worktree" && call.args[2] == "add") {
                            Path.of(call.args[4]).createDirectories()
                            worktrees += call.args.last()
                        }
                        CommandResult(
                            0,
                            if (call.args.getOrNull(1) == "rev-parse") subject else "",
                            "",
                        )
                    }
                    else -> {
                        ran += name to call.cwd
                        val report = call.args.getOrNull(1)
                        if (report != null) {
                            val failure = failing[name]
                            call.cwd!!
                                .resolve(report)
                                .createDirectories()
                                .resolve("TEST-$name.xml")
                                .writeText(
                                    if (failure == null) "<testsuite tests=\"1\"/>"
                                    else
                                        """<testsuite tests="2" failures="1"><testcase classname="com.example.LoginTests" name="signIn"><failure message="$failure"/></testcase><testcase classname="com.example.LoginTests" name="signOut"/></testsuite>"""
                                )
                        }
                        CommandResult(if (name in failing) 65 else 0, "", "")
                    }
                }
            }
        }
}

internal fun stagedConfiguration(acceptance: Boolean = true) = buildJsonObject {
    json.parseToJsonElement(resource("delivery.json")).jsonObject.forEach { (k, v) ->
        if (k != "verification") put(k, v)
    }
    putJsonObject("verification") {
        putJsonObject("stages") {
            putJsonObject("commit") {
                putJsonArray("commands") {
                    addJsonArray {
                        add("unit-tests")
                        add("build/unit")
                    }
                }
                putJsonArray("test_reports") { add("build/unit") }
            }
            if (acceptance)
                putJsonObject("acceptance") {
                    putJsonArray("commands") {
                        addJsonArray {
                            add("ui-tests")
                            add("build/ui")
                        }
                    }
                    putJsonArray("test_reports") { add("build/ui") }
                }
        }
    }
}
    .toString()

internal fun captured(action: () -> Unit): Pair<String, Throwable?> {
    val output = ByteArrayOutputStream()
    val original = System.out
    System.setOut(PrintStream(output, true))
    val error =
        try {
            action()
            null
        } catch (failure: Exception) {
            failure
        } finally {
            System.setOut(original)
        }
    return output.toString() to error
}

class PipelineStageCommandTest {
    private fun app(root: Path, text: String = stagedConfiguration()) {
        root.resolve(".github").createDirectories().resolve("delivery.json").writeText(text)
    }

    @Test
    fun `commit stage runs only commit checks in a clean snapshot of the exact commit`() =
        temp { root ->
            app(root)
            val fixture = StageApp()
            val summary = root.resolve("summary.md")
            val (_, error) =
                captured {
                    runTask(
                        arrayOf("stage", "commit", "--sha", subject),
                        root,
                        mapOf("GITHUB_STEP_SUMMARY" to summary.toString()),
                        fixture.commands,
                    )
                }
            assertNull(error)
            assertEquals(listOf("unit-tests"), fixture.ran.map { it.first })
            assertEquals(listOf(subject), fixture.worktrees)
            assertNotEquals(root, fixture.ran.single().second)
            assertContains(summary.readText(), "## Commit stage: passed")
            assertContains(summary.readText(), "1 command passed; 1 test passed.")
            assertTrue(root.resolve("build/pipeline/commit/tests.json").exists())
        }

    // CordKeeper pins Xcode 26.6; the developer's default Xcode was 27.2, and the local Commit
    // stage
    // stopped with "found Xcode 27.2" although Actions picks the matching install itself.
    private fun xcodes(dir: Path, default: String, versions: Map<String, String>): StageApp {
        val apps = dir.resolve("Applications")
        versions.keys.forEach { apps.resolve(it).resolve("Contents/Developer").createDirectories() }
        return StageApp().also { app ->
            val respond = app.commands.respond
            app.commands.respond = { call ->
                if (call.args == listOf("xcodebuild", "-version")) {
                    val selected = call.env["DEVELOPER_DIR"]
                    val name =
                        versions.keys.firstOrNull { selected == "$apps/$it/Contents/Developer" }
                    CommandResult(0, "Xcode ${name?.let(versions::getValue) ?: default}", "")
                } else respond!!(call)
            }
        }
    }

    @Test
    fun `a local stage uses the installed Xcode delivery json names when it is not the default`() =
        temp { dir ->
            val root = dir.resolve("app").createDirectories()
            app(root)
            val staged = DeliveryConfig.load(root, emptyMap())
            val fixture =
                xcodes(
                    dir,
                    "27.2",
                    mapOf("Xcode.app" to "27.2", "Xcode_${staged.xcode}.app" to staged.xcode),
                )
            val (out, error) =
                captured {
                    StageRun(
                            root,
                            staged,
                            fixture.commands,
                            emptyMap(),
                            dir.resolve("Applications"),
                        )
                        .run(PipelineStage.COMMIT, subject)
                }
            assertNull(error, out)
            val matching =
                "${dir.resolve("Applications/Xcode_${staged.xcode}.app/Contents/Developer")}"
            assertContains(out, "Using Xcode ${staged.xcode} at $matching")
            assertTrue(
                fixture.commands.calls
                    .filter { it.args.first() == "unit-tests" }
                    .all { it.env["DEVELOPER_DIR"] == matching }
            )
        }

    @Test
    fun `a local stage without the configured Xcode says what is installed and how to fix it`() =
        temp { dir ->
            val root = dir.resolve("app").createDirectories()
            app(root)
            val staged = DeliveryConfig.load(root, emptyMap())
            val fixture = xcodes(dir, "27.2", mapOf("Xcode.app" to "27.2"))
            val (out, error) =
                captured {
                    StageRun(
                            root,
                            staged,
                            fixture.commands,
                            emptyMap(),
                            dir.resolve("Applications"),
                        )
                        .run(PipelineStage.COMMIT, subject)
                }
            assertNotNull(error, out)
            assertContains(
                out,
                "::error title=Commit stage::Xcode ${staged.xcode} from .github/delivery.json is not installed on this Mac",
            )
            assertContains(
                error!!.message.orEmpty(),
                "- Xcode 27.2: ${dir.resolve("Applications/Xcode.app/Contents/Developer")}",
            )
            assertContains(out, "or change `xcode` in .github/delivery.json")
            assertTrue(fixture.ran.isEmpty())
        }

    // Each local signoff left a DerivedData folder for its deleted snapshot behind.
    @Test
    fun `a local stage removes the DerivedData its finished snapshot left`() = temp { dir ->
        val root = dir.resolve("app").createDirectories()
        app(root)
        val home = dir.resolve("home")
        fun derived(name: String, workspace: String) =
            home.resolve("Library/Developer/Xcode/DerivedData/$name").createDirectories().also {
                it.resolve("info.plist")
                    .writeText(
                        "<plist><dict><key>WorkspacePath</key><string>$workspace</string></dict></plist>"
                    )
            }
        val orphan = derived("App-aaa", "${dir.resolve("delivery-source-1/source")}/App.xcodeproj")
        val yours = derived("App-bbb", "$root/App.xcodeproj")
        val (out, error) =
            captured {
                runTask(
                    arrayOf("stage", "commit", "--sha", subject),
                    root,
                    mapOf("HOME" to home.toString()),
                    StageApp().commands,
                )
            }
        assertNull(error, out)
        assertFalse(orphan.exists())
        assertTrue(yours.exists())
        assertContains(out, "Removed 1 Xcode DerivedData folder left by finished source snapshots.")
    }

    @Test
    fun `acceptance stage runs the slow checks and legacy configuration has none`() = temp { root ->
        app(root)
        val fixture = StageApp()
        runTask(
            arrayOf("stage", "acceptance"),
            root,
            mapOf("DELIVERY_SHA" to subject),
            fixture.commands,
        )
        assertEquals(listOf("ui-tests"), fixture.ran.map { it.first })

        app(root, resource("delivery.json"))
        val legacy = StageApp()
        val summary = root.resolve("summary.md")
        runTask(
            arrayOf("stage", "acceptance", "--sha", subject),
            root,
            mapOf("GITHUB_STEP_SUMMARY" to summary.toString()),
            legacy.commands,
        )
        assertEquals(emptyList(), legacy.ran)
        assertContains(summary.readText(), "## Acceptance stage: passed")
        assertContains(summary.readText(), "No acceptance stage checks are configured")
    }

    @Test
    fun `quarantined tests are left out of the stage and named with their reasons`() =
        temp { root ->
            val configuration =
                json.parseToJsonElement(stagedConfiguration()).jsonObject.let { document ->
                    val verification = document.getValue("verification").jsonObject
                    val stages = verification.getValue("stages").jsonObject
                    val acceptance = stages.getValue("acceptance").jsonObject
                    JsonObject(
                        document +
                            ("verification" to
                                JsonObject(
                                    verification +
                                        ("stages" to
                                            JsonObject(
                                                stages +
                                                    ("acceptance" to
                                                        JsonObject(
                                                            acceptance +
                                                                ("xcodebuild_wrappers" to
                                                                    buildJsonArray {
                                                                        add("ui-tests")
                                                                    }) +
                                                                ("quarantine" to
                                                                    buildJsonArray {
                                                                        addJsonObject {
                                                                            put(
                                                                                "test",
                                                                                "AppUITests/LoginTests/testSignIn",
                                                                            )
                                                                            put(
                                                                                "reason",
                                                                                "Emulator timeout in run 12",
                                                                            )
                                                                        }
                                                                        addJsonObject {
                                                                            put(
                                                                                "test",
                                                                                "AppUITests/WidgetTests",
                                                                            )
                                                                            put(
                                                                                "reason",
                                                                                "Fails every time since #25",
                                                                            )
                                                                        }
                                                                    })
                                                        ))
                                            ))
                                ))
                    )
                }
            app(root, configuration.toString())
            val fixture = StageApp()
            val summary = root.resolve("summary.md")
            val (out, error) =
                captured {
                    runTask(
                        arrayOf("stage", "acceptance", "--sha", subject),
                        root,
                        mapOf("GITHUB_STEP_SUMMARY" to summary.toString()),
                        fixture.commands,
                    )
                }
            assertNull(error)
            assertEquals(
                listOf(
                    "ui-tests",
                    "build/ui",
                    "-skip-testing:AppUITests/LoginTests/testSignIn",
                    "-skip-testing:AppUITests/WidgetTests",
                    "-skipPackagePluginValidation",
                    "-skipMacroValidation",
                ),
                fixture.commands.calls.single { it.args.first() == "ui-tests" }.args,
            )
            assertContains(out, "1 command passed; 1 test passed; 2 quarantined.")
            assertContains(
                summary.readText(),
                "Quarantined, not run:\n\n- `AppUITests/LoginTests/testSignIn`: Emulator timeout in run 12\n- `AppUITests/WidgetTests`: Fails every time since #25\n",
            )
        }

    @Test
    fun `a failing stage names the stage, the failing test and what it blocks`() = temp { root ->
        app(root)
        val fixture = StageApp(failing = mapOf("ui-tests" to "Expected the home screen"))
        val summary = root.resolve("summary.md")
        val (stdout, error) =
            captured {
                runTask(
                    arrayOf("stage", "acceptance", "--sha", subject),
                    root,
                    mapOf("GITHUB_STEP_SUMMARY" to summary.toString()),
                    fixture.commands,
                )
            }
        assertNotNull(error)
        val annotations = stdout.lines().filter { it.startsWith("::error") }
        assertEquals(
            "::error title=Acceptance stage::1 failing test: LoginTests.signIn",
            annotations.first(),
        )
        assertTrue(annotations.size <= 10)
        val text = summary.readText()
        assertContains(text, "## Acceptance stage: failed")
        assertContains(text, "### What this blocks")
        assertContains(text, "This commit is not a Candidate; no TestFlight build from it.")
        assertContains(text, "Expected the home screen")
        val run =
            json.parseToJsonElement(root.resolve("build/delivery/run-summary.json").readText())
        assertEquals("failed", run.jsonObject.getValue("runHealth").jsonPrimitive.content)
        assertEquals(
            "com.example.LoginTests.signIn",
            run.jsonObject
                .getValue("testFailures")
                .jsonArray
                .single()
                .jsonObject
                .getValue("test")
                .jsonPrimitive
                .content,
        )
    }

    @Test
    fun `a failing command without tests is the commit stage headline`() = temp { root ->
        app(
            root,
            stagedConfiguration(acceptance = false)
                .replace(
                    """["unit-tests","build/unit"]""",
                    """["lint"],["unit-tests","build/unit"]""",
                ),
        )
        val fixture = StageApp(failing = mapOf("lint" to ""))
        val (stdout, error) =
            captured {
                runTask(
                    arrayOf("stage", "commit", "--sha", subject),
                    root,
                    emptyMap(),
                    fixture.commands,
                )
            }
        assertNotNull(error)
        assertContains(stdout, "::error title=Commit stage::lint failed (exit 65)\n")
        assertEquals(listOf("lint"), fixture.ran.map { it.first })
    }

    @Test
    fun `pull request stages use the head commit the developer signs off`() = temp { root ->
        app(root)
        val head = "d".repeat(40)
        val event =
            root.resolve("event.json").apply {
                writeText(
                    """{"pull_request":{"head":{"sha":"$head","repo":{"full_name":"owner/app"}}}}"""
                )
            }
        val fixture = StageApp()
        runTask(
            arrayOf("stage", "commit"),
            root,
            mapOf(
                "GITHUB_EVENT_NAME" to "pull_request",
                "GITHUB_EVENT_PATH" to event.toString(),
                "GITHUB_SHA" to "e".repeat(40),
            ),
            fixture.commands,
        )
        assertEquals(listOf(head), fixture.worktrees)
    }

    @Test
    fun `stage usage errors explain the valid commands`() = temp { root ->
        app(root)
        val failure = assertFails {
            runTask(arrayOf("stage", "integration"), root, emptyMap(), RecordingCommands())
        }
        assertContains(failure.message.orEmpty(), "commit")
        assertContains(failure.message.orEmpty(), "acceptance")
    }

    @Test
    fun `the summary step names a stage that stopped before reporting and adds nothing after`() =
        temp { root ->
            app(root)
            val summary = root.resolve("summary.md")
            val env = mapOf("GITHUB_STEP_SUMMARY" to summary.toString())
            fun summarize(stage: String, outcome: String) = captured {
                runTask(
                    arrayOf("stage", "summary", stage),
                    root,
                    env + ("DELIVERY_PHASE_OUTCOME" to outcome),
                    RecordingCommands(),
                )
            }
                .also { assertNull(it.second) }
                .first

            assertEquals("", summarize("commit", "success"))
            assertEquals(
                "::error title=Commit stage::Commit stage stopped before its checks reported a result; see the failed step\n",
                summarize("commit", "failure"),
            )
            assertContains(summary.readText(), "### What this blocks")
            assertContains(summary.readText(), "not integrated")
            summary.deleteExisting()

            val fixture = StageApp(failing = mapOf("ui-tests" to "Expected the home screen"))
            captured {
                runTask(
                    arrayOf("stage", "acceptance", "--sha", subject),
                    root,
                    env,
                    fixture.commands,
                )
            }
            val reported = summary.readText()
            assertEquals("", summarize("acceptance", "failure"))
            assertEquals(reported, summary.readText())
            val result =
                json.parseToJsonElement(
                    root.resolve("build/pipeline/acceptance/result.json").readText()
                )
            assertEquals("failed", result.jsonObject.getValue("result").jsonPrimitive.content)
            assertEquals(subject, result.jsonObject.getValue("sha").jsonPrimitive.content)
        }

    @Test
    fun `stage composites configure without the delivery job policy`() = temp { root ->
        app(root)
        for (action in listOf("commit-stage", "acceptance-stage", "signoff-check")) {
            val environment = root.resolve("$action-env").createFile()
            val output = root.resolve("$action-output").createFile()
            runTask(
                arrayOf("configureComposite"),
                root,
                mapOf(
                    "ACTION_PATH" to "/tool/$action",
                    "GITHUB_ENV" to environment.toString(),
                    "GITHUB_OUTPUT" to output.toString(),
                ),
                RecordingCommands(),
            )
            assertContains(environment.readText(), "DELIVERY_COMPOSITE")
            assertContains(environment.readText(), action)
            if (action == "signoff-check") assertEquals("", output.readText())
            else assertContains(output.readText(), "android=true")
        }
    }

    @Test
    fun `a test gate failure says what the gate counted in words`() {
        fun gate(counts: String) =
            stageHeadline(
                VerificationFailure(
                    "application-tests",
                    FailureKind.VALIDATION,
                    "Test gate failed: /tmp/delivery-source-1/source/build/tests/AppTests.xcresult: $counts",
                )
            )
        assertEquals(
            "AppTests.xcresult: 3 skipped of 204 tests; the test gate requires every test to run and pass",
            gate("[204, 0, 0, 3]"),
        )
        assertEquals(
            "AppTests.xcresult: 1 failed and 2 errored of 9 tests; the test gate requires every test to run and pass",
            gate("[9, 1, 2, 0]"),
        )
        assertEquals(
            "AppTests.xcresult: no tests ran; the test gate needs at least one",
            gate("[0, 0, 0, 0]"),
        )
    }

    @Test
    fun `short test names drop packages and test bundle targets`() {
        assertEquals("LoginTests.signIn", shortTestName("com.example.app.LoginTests.signIn"))
        assertEquals("LoginTests/testSignIn()", shortTestName("AppUITests/LoginTests/testSignIn()"))
    }
}
