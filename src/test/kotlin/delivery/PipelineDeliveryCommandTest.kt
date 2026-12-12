package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

// Package and Deploy internal as the shared Pipeline runs them, with GitHub faked at `gh api`.
class PipelineDeliveryCommandTest {
    private val sha = "a".repeat(40)
    private val newer = "b".repeat(40)

    private class Remote(var tip: String, val jobs: List<Pair<String, String>>) {
        val reads = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val commands =
            RecordingCommands().apply {
                respond = { call ->
                    val path = call.args.getOrNull(2).orEmpty().removePrefix("repos/owner/repo/")
                    when {
                        call.args.take(2) == listOf("gh", "api") && "--input" in call.args -> {
                            writes += path
                            CommandResult(0, "{}", "")
                        }
                        call.args.take(2) == listOf("gh", "api") -> {
                            reads += path.substringBefore('?')
                            CommandResult(0, read(path.substringBefore('?')).toString(), "")
                        }
                        call.args.take(2) == listOf("git", "rev-parse") ->
                            CommandResult(0, "a".repeat(40), "")
                        else -> error("Unexpected command ${call.args}")
                    }
                }
            }

        private fun read(path: String): JsonElement =
            when (path) {
                "git/ref/heads/trunk" ->
                    buildJsonObject {
                        putJsonObject("object") {
                            put("type", "commit")
                            put("sha", tip)
                        }
                    }
                "actions/runs/777" ->
                    buildJsonObject {
                        put("id", 777)
                        put("run_attempt", 1)
                        put("head_sha", "a".repeat(40))
                        put("event", "push")
                        put("head_branch", "trunk")
                        put("path", ".github/workflows/common-workflow.yml")
                        putJsonObject("head_repository") { put("full_name", "owner/repo") }
                    }
                "actions/runs/777/attempts/1/jobs" ->
                    buildJsonObject {
                        putJsonArray("jobs") {
                            jobs.forEach { (name, conclusion) ->
                                addJsonObject {
                                    put("name", "Common Workflow / $name")
                                    put("conclusion", conclusion)
                                    put("head_sha", "a".repeat(40))
                                }
                            }
                        }
                    }
                else -> error("Unexpected API read $path")
            }
    }

    private class Run(val output: String, val error: Throwable?, val root: Path) {
        val outputs = root.resolve("output").readText()
        val summary = root.resolve("summary.md").let { if (it.exists()) it.readText() else "" }
        val errors = output.lines().filter { it.startsWith("::error") }
    }

    private fun run(
        root: Path,
        remote: Remote,
        vararg args: String,
        env: Map<String, String> = emptyMap(),
    ): Run {
        root.resolve(".github").createDirectories().resolve("delivery.json").apply {
            if (!exists()) writeText(resource("delivery.json"))
        }
        root.resolve("output").writeText("")
        val base =
            mapOf(
                "GITHUB_ACTIONS" to "true",
                "GITHUB_EVENT_NAME" to "push",
                "GITHUB_REF" to "refs/heads/trunk",
                "GITHUB_SHA" to sha,
                "GITHUB_REPOSITORY" to "owner/repo",
                "GITHUB_WORKFLOW_REF" to
                    "owner/repo/.github/workflows/common-workflow.yml@refs/heads/trunk",
                "GITHUB_RUN_ID" to "777",
                "GITHUB_RUN_ATTEMPT" to "1",
                "GITHUB_OUTPUT" to root.resolve("output").toString(),
                "GITHUB_STEP_SUMMARY" to root.resolve("summary.md").toString(),
                "DELIVERY_ACTION_BRANCH" to "trunk",
                "IOS_DELIVERY_ENABLED" to "true",
                "ASC_KEY_ID" to "SYNTHETICKEY",
                "ASC_ISSUER_ID" to "00000000-0000-0000-0000-000000000000",
                "ASC_PRIVATE_KEY" to "synthetic-private-key",
                "IOS_DISTRIBUTION_P12_BASE64" to "c3ludGhldGlj",
                "IOS_DISTRIBUTION_P12_PASSWORD" to "synthetic",
                "IOS_PROFILE_BASE64" to "c3ludGhldGlj",
                "IOS_RECEIPT_TOKEN" to "synthetic-receipt-token",
                "DELIVERY_COMMIT_CONFIGURATION" to configurationDigest(config),
                "DELIVERY_ACCEPTANCE_CONFIGURATION" to configurationDigest(config),
            )
        val (output, error) =
            captured { runTask(arrayOf(*args), root, base + env, remote.commands) }
        return Run(output, error, root)
    }

    private val passed = listOf("Commit stage" to "success", "Acceptance stage" to "success")

    @Test
    fun `a superseded candidate is skipped without reserving anything and never cancels the run`() =
        temp { root ->
            val remote = Remote(tip = newer, jobs = passed)
            val result = run(root, remote, "package", "prepare")
            assertNull(result.error)
            assertTrue(result.errors.isEmpty())
            assertContains(result.output, "::notice title=Package::Skipped: superseded.")
            assertContains(result.summary, "## Package: skipped: superseded")
            assertTrue(Regex("packaged<<[^\\n]+\\nfalse").containsMatchIn(result.outputs))
            assertEquals(listOf("git/ref/heads/trunk"), remote.reads)
            assertTrue(remote.writes.isEmpty())
            assertTrue(remote.commands.calls.none { "cancel" in it.args.joinToString(" ") })
        }

    @Test
    fun `deploy internal skips a superseded candidate before reading the ledger`() = temp { root ->
        val remote = Remote(tip = newer, jobs = passed)
        val result = run(root, remote, "deploy", "internal")
        assertNull(result.error)
        assertContains(result.output, "::notice title=Deploy internal::Skipped: superseded.")
        assertContains(result.summary, "## Deploy internal: skipped: superseded")
        assertTrue(Regex("published<<[^\\n]+\\nfalse").containsMatchIn(result.outputs))
        assertEquals(listOf("git/ref/heads/trunk"), remote.reads)
    }

    @Test
    fun `a commit whose acceptance stage did not pass is never packaged`() = temp { root ->
        val remote =
            Remote(
                tip = sha,
                jobs = listOf("Commit stage" to "success", "Acceptance stage" to "failure"),
            )
        val result = run(root, remote, "package", "prepare")
        assertIs<NotACandidate>(result.error)
        assertTrue(
            result.errors
                .first()
                .startsWith("::error title=Package::Not a Candidate: Acceptance stage")
        )
        assertEquals(1, result.errors.size)
        assertContains(result.summary, "### What this blocks")
        assertTrue(remote.writes.isEmpty(), "nothing reserved: ${remote.writes}")
        assertTrue(remote.commands.calls.none { it.args.first() in setOf("xcodebuild", "asc") })
    }

    @Test
    fun `the delivery switch is validated exactly and false skips both jobs`() = temp { root ->
        val remote = Remote(tip = sha, jobs = passed)
        val disabled =
            run(root, remote, "package", "prepare", env = mapOf("IOS_DELIVERY_ENABLED" to "false"))
        assertNull(disabled.error)
        assertContains(disabled.output, "::notice title=Package::Delivery disabled")
        assertTrue(remote.commands.calls.isEmpty())
        val invalid =
            run(root, remote, "deploy", "internal", env = mapOf("IOS_DELIVERY_ENABLED" to ""))
        assertIs<OwnerAction>(invalid.error)
        assertTrue(
            invalid.errors
                .first()
                .startsWith(
                    "::error title=Deploy internal::Owner action: IOS_DELIVERY_ENABLED must be exactly true or false"
                )
        )
        assertContains(invalid.summary, "Owner: IOS_DELIVERY_ENABLED must be exactly true or false")
        assertContains(invalid.summary, "Then use Re-run failed jobs; the stages do not run again.")
    }

    @Test
    fun `missing credentials stop package before anything is read or reserved`() = temp { root ->
        val remote = Remote(tip = sha, jobs = passed)
        val result =
            run(
                root,
                remote,
                "package",
                "prepare",
                env = mapOf("ASC_KEY_ID" to "", "IOS_PROFILE_BASE64" to " "),
            )
        assertIs<MissingCredentials>(result.error)
        assertEquals(
            "::error title=Package::Owner action: `ios-delivery` environment is missing `ASC_KEY_ID` and `IOS_PROFILE_BASE64`. Fish Hook apps keep signing credentials in the `ios-delivery` environment.",
            result.errors.first(),
        )
        assertTrue(remote.reads.isEmpty(), "nothing read: ${remote.reads}")
        assertTrue(remote.writes.isEmpty(), "nothing reserved: ${remote.writes}")
        assertTrue(remote.commands.calls.isEmpty())
        // The incident's next step names the fix, not a rerun that would fail the same way.
        assertContains(
            result.output.lines(),
            "::notice title=mobile-delivery-next::Set each of these in the `ios-delivery` environment as docs/credentials.md shows: `ASC_KEY_ID` and `IOS_PROFILE_BASE64`. Then use Re-run failed jobs; the stages do not run again.",
        )
        assertContains(
            result.summary,
            "✗ Package: `ios-delivery` environment is missing `ASC_KEY_ID` and `IOS_PROFILE_BASE64`.",
        )
        assertContains(result.summary, "docs/common-workflow.md#credentials")
        for (value in listOf("SYNTHETICKEY", "synthetic-private-key", "c3ludGhldGlj")) assertFalse(
            value in result.output + result.summary,
            "printed a value",
        )
    }

    @Test
    fun `a numbering option other than commit count stops package before anything is read`() =
        temp { root ->
            val base = json.parseToJsonElement(resource("delivery.json")).jsonObject
            fun numbered(value: String) =
                root
                    .resolve(".github")
                    .createDirectories()
                    .resolve("delivery.json")
                    .writeText(
                        JsonObject(base + ("build_numbering" to JsonPrimitive(value))).toString()
                    )
            numbered("reservation_sequence")
            val remote = Remote(tip = sha, jobs = passed)
            val result = run(root, remote, "package", "prepare")
            assertIs<OwnerAction>(result.error)
            assertEquals(
                "::error title=Package::Owner action: `.github/delivery.json` sets `build_numbering` to `reservation_sequence`, but the Common Workflow numbers every build `<commit count>.<attempt>`. Remove `build_numbering`.",
                result.errors.first(),
            )
            assertTrue(remote.reads.isEmpty(), "nothing read: ${remote.reads}")
            assertTrue(remote.commands.calls.isEmpty())
            // A rerun reads the same commit, so the fix is a new push.
            assertContains(
                result.output.lines(),
                "::notice title=mobile-delivery-next::Remove `build_numbering` from `.github/delivery.json` and push; a rerun reads this commit's configuration again.",
            )
            assertContains(result.summary, "Owner: Remove `build_numbering`")

            // Saying what the Pipeline does anyway is no contradiction.
            numbered("commit_count")
            val agreeing = Remote(tip = sha, jobs = passed)
            val accepted = run(root, agreeing, "package", "prepare")
            assertFalse("build_numbering" in accepted.output, accepted.output)
            assertTrue(agreeing.reads.isNotEmpty())
        }

    @Test
    fun `missing declared build files and extension profiles are named by entry`() = temp { root ->
        val base = json.parseToJsonElement(resource("delivery.json")).jsonObject
        val declared = buildJsonObject {
            base.forEach { (key, value) -> if (key != "ios") put(key, value) }
            putJsonObject("ios") {
                base.getValue("ios").jsonObject.forEach { (key, value) -> put(key, value) }
                putJsonArray("embedded_targets") {
                    for (name in listOf("Widget", "Notification", "Watch")) addJsonObject {
                        put("target", name)
                        put("bundle_id", "com.example.app.$name")
                    }
                }
            }
            putJsonArray("build_files") {
                for (input in
                    listOf("FIREBASE_PLIST", "APP_XCCONFIG", "WRAPPED", "RAW_TEXT")) addJsonObject {
                    put("input", input)
                    put("path", "App/$input")
                    put("encoding", "base64")
                }
            }
        }
        root
            .resolve(".github")
            .createDirectories()
            .resolve("delivery.json")
            .writeText(declared.toString())
        val remote = Remote(tip = sha, jobs = passed)
        val result =
            run(
                root,
                remote,
                "package",
                "prepare",
                env =
                    mapOf(
                        "DELIVERY_BUILD_FILES" to
                            """{"FIREBASE_PLIST":"c3ludGhldGlj","APP_XCCONFIG":"","WRAPPED":"c3ludG\nhldGlj\n","RAW_TEXT":"SYNTHETIC_SETTING = hidden"}""",
                        "IOS_EMBEDDED_PROFILES_BASE64" to
                            """{"com.example.app.Widget":"c3ludGhldGlj","com.example.app.Notification":"","com.example.app.Watch":"not base64!"}""",
                    ),
            )
        assertIs<MissingCredentials>(result.error)
        assertContains(
            result.summary,
            "✗ Package: `ios-delivery` environment is missing `IOS_BUILD_FILES` entry `APP_XCCONFIG`, `IOS_BUILD_FILES` entry `RAW_TEXT` (not base64), `IOS_EMBEDDED_PROFILES` entry `com.example.app.Notification` and `IOS_EMBEDDED_PROFILES` entry `com.example.app.Watch` (not base64).",
        )
        assertFalse("hidden" in result.output + result.summary, "printed a value")
        assertTrue(remote.commands.calls.isEmpty())
        val malformed =
            run(
                root,
                remote,
                "package",
                "prepare",
                env = mapOf("DELIVERY_BUILD_FILES" to "not json"),
            )
        assertIs<MissingCredentials>(malformed.error)
        assertContains(
            malformed.summary,
            "`IOS_BUILD_FILES` (not a JSON object of build file inputs)",
        )
    }

    @Test
    fun `deploy internal needs only its own credentials`() = temp { root ->
        val remote = Remote(tip = newer, jobs = passed)
        val missing =
            run(root, remote, "deploy", "internal", env = mapOf("IOS_RECEIPT_TOKEN" to ""))
        assertIs<MissingCredentials>(missing.error)
        assertContains(
            missing.summary,
            "✗ Deploy internal: `ios-delivery` environment is missing `IOS_RECEIPT_TOKEN`.",
        )
        assertTrue(remote.reads.isEmpty())
        val unsigned =
            run(
                root,
                remote,
                "deploy",
                "internal",
                env = mapOf("IOS_DISTRIBUTION_P12_BASE64" to "", "IOS_PROFILE_BASE64" to ""),
            )
        assertNull(unsigned.error)
        assertContains(unsigned.summary, "## Deploy internal: skipped: superseded")
    }

    @Test
    fun `package and deploy run only for a push to the integration branch`() = temp { root ->
        val remote = Remote(tip = sha, jobs = passed)
        val result =
            run(
                root,
                remote,
                "package",
                "prepare",
                env = mapOf("GITHUB_EVENT_NAME" to "pull_request"),
            )
        assertIs<OwnerAction>(result.error)
        assertTrue(remote.commands.calls.isEmpty())
        val branch =
            run(
                root,
                remote,
                "deploy",
                "internal",
                env = mapOf("GITHUB_REF" to "refs/heads/feature", "IOS_RECEIPT_TOKEN" to ""),
            )
        assertIs<OwnerAction>(branch.error)
        assertEquals(
            "::error title=Deploy internal::Owner action: Deploy internal runs only for a push to `trunk`; this run is a push to `refs/heads/feature`. Restrict the `ios-delivery` environment to `trunk`.",
            branch.errors.first(),
        )
        assertTrue(remote.commands.calls.isEmpty())
    }

    @Test
    fun `headlines separate owner repairs from failures a rerun can fix`() {
        val owner =
            CredentialProblem(
                "IOS_DISTRIBUTION_P12_BASE64",
                "Apple Distribution certificate expired on 2026-11-01",
                "Replace it, then run:\ngh secret set IOS_DISTRIBUTION_P12_BASE64 --env ios-delivery",
            )
        assertEquals(
            "Owner action: Apple Distribution certificate expired on 2026-11-01",
            deliveryHeadline(DeliveryJob.PACKAGE, owner),
        )
        assertEquals(
            "App Store Connect command failed (HTTP 500); rerun Deploy internal",
            deliveryHeadline(
                DeliveryJob.DEPLOY_INTERNAL,
                AscError(AscErrorKind.INFRASTRUCTURE, 500),
            ),
        )
    }

    @Test
    fun `an owner credential failure leads with the headline then the owner marker`() =
        temp { root ->
            val report =
                DeliveryReport(
                    root,
                    mapOf("GITHUB_STEP_SUMMARY" to root.resolve("s.md").toString()),
                    DeliveryJob.DEPLOY_INTERNAL,
                )
            val (output, _) =
                captured {
                    report.failed(
                        sha,
                        CredentialProblem(
                            "IOS_RECEIPT_TOKEN",
                            "Receipts weren't written: token expired",
                            "Rotate it",
                        ),
                    )
                }
            val errors = output.lines().filter { it.startsWith("::error") }
            assertEquals(
                listOf(
                    "::error title=Deploy internal::Owner action: Receipts weren't written: token expired",
                    "::error title=mobile-delivery-owner::IOS_RECEIPT_TOKEN",
                ),
                errors,
            )
        }

    @Test
    fun `a job that stopped before reporting still names itself and what it blocks`() =
        temp { root ->
            val summary = root.resolve("summary.md")
            for ((args, title) in
                listOf(
                    arrayOf("package", "summary") to "Package",
                    arrayOf("deploy", "summary", "internal") to "Deploy internal",
                )) {
                val (output, error) =
                    captured {
                        runTask(
                            args,
                            root,
                            mapOf(
                                "GITHUB_STEP_SUMMARY" to summary.toString(),
                                "DELIVERY_PHASE_OUTCOME" to "failure",
                            ),
                            RecordingCommands(),
                        )
                    }
                assertNull(error)
                assertContains(output, "::error title=$title::$title stopped before it reported")
                assertContains(summary.readText(), "## $title: failed")
            }
        }

    @Test
    fun `stage jobs report the configuration they verified and delivery jobs configure the engine`() =
        temp { root ->
            root
                .resolve(".github")
                .createDirectories()
                .resolve("delivery.json")
                .writeText(resource("delivery.json"))
            for (action in listOf("commit-stage", "acceptance-stage")) {
                val output = root.resolve("$action-output").createFile()
                runTask(
                    arrayOf("configureComposite"),
                    root,
                    mapOf(
                        "ACTION_PATH" to "/tool/$action",
                        "GITHUB_ENV" to root.resolve("$action-env").createFile().toString(),
                        "GITHUB_OUTPUT" to output.toString(),
                    ),
                    RecordingCommands(),
                )
                assertContains(output.readText(), "configuration=${configurationDigest(config)}\n")
            }
            val example =
                Path.of(System.getProperty("delivery.root"))
                    .resolve("examples/common-workflow/.github/workflows/common-workflow.yml")
            example.copyTo(
                root.resolve(".github/workflows").createDirectories().resolve("common-workflow.yml")
            )
            for (action in listOf("package", "deploy-internal")) {
                val environment = root.resolve("$action-env").createFile()
                runTask(
                    arrayOf("configureComposite"),
                    root,
                    mapOf(
                        "ACTION_PATH" to "/tool/$action",
                        "GITHUB_ENV" to environment.toString(),
                        "GITHUB_OUTPUT" to root.resolve("$action-output").createFile().toString(),
                        "GITHUB_WORKFLOW_REF" to
                            "owner/app/.github/workflows/common-workflow.yml@refs/heads/main",
                        "DELIVERY_ACTION_BRANCH" to "main",
                        "IOS_DELIVERY_ENABLED" to "true",
                    ),
                    RecordingCommands(),
                )
                val text = environment.readText()
                for (expected in
                    listOf(
                        action,
                        "DELIVERY_ACTION_BRANCH",
                        "main",
                        "IOS_DELIVERY_ENABLED",
                    )) assertContains(text, expected)
            }
            assertFails {
                runTask(
                    arrayOf("configureComposite"),
                    root,
                    mapOf(
                        "ACTION_PATH" to "/tool/package",
                        "GITHUB_ENV" to root.resolve("rejected-env").createFile().toString(),
                        "GITHUB_OUTPUT" to root.resolve("rejected-output").createFile().toString(),
                        "GITHUB_WORKFLOW_REF" to
                            "owner/app/.github/workflows/common-workflow.yml@refs/heads/main",
                        "DELIVERY_ACTION_BRANCH" to "release",
                        "IOS_DELIVERY_ENABLED" to "true",
                    ),
                    RecordingCommands(),
                )
            }
        }
}
