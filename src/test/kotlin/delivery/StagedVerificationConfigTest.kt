package delivery

import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

class StagedVerificationConfigTest {
    private fun withVerification(verification: JsonObject) = buildJsonObject {
        json.parseToJsonElement(resource("delivery.json")).jsonObject.forEach { (k, v) ->
            put(k, v)
        }
        put("verification", verification)
    }
        .toString()

    private fun stage(command: String, report: String, evidence: String? = null) = buildJsonObject {
        putJsonArray("commands") { addJsonArray { add(command) } }
        putJsonArray("test_reports") { add(report) }
        if (evidence != null) putJsonArray("evidence") { add(evidence) }
    }

    private val staged =
        withVerification(
            buildJsonObject {
                putJsonObject("stages") {
                    put("commit", stage("unit-tests", "build/unit", "build/lint"))
                    put("acceptance", stage("ui-tests", "build/ui.xcresult", "build/ui-logs"))
                }
            }
        )

    @Test
    fun `legacy flat verification is the whole commit stage with an empty acceptance stage`() {
        val legacy = config.verification
        assertNull(legacy.stages)
        assertEquals(legacy.commands, legacy.checks(PipelineStage.COMMIT).commands)
        assertEquals(legacy.testReports, legacy.checks(PipelineStage.COMMIT).testReports)
        assertEquals(legacy.evidence, legacy.checks(PipelineStage.COMMIT).evidence)
        assertTrue(legacy.checks(PipelineStage.ACCEPTANCE).isEmpty())
        assertEquals(legacy.checks(PipelineStage.COMMIT), legacy.combined())
    }

    @Test
    fun `staged verification keeps each stage and combines them commit first`() {
        val verification = DeliveryConfig.parse(staged).verification
        assertEquals(
            listOf(listOf("unit-tests")),
            verification.checks(PipelineStage.COMMIT).commands,
        )
        assertEquals(
            listOf("build/ui.xcresult"),
            verification.checks(PipelineStage.ACCEPTANCE).testReports,
        )
        val combined = verification.combined()
        assertEquals(listOf(listOf("unit-tests"), listOf("ui-tests")), combined.commands)
        assertEquals(listOf("build/unit", "build/ui.xcresult"), combined.testReports)
        assertEquals(listOf("build/lint", "build/ui-logs"), combined.evidence)
    }

    @Test
    fun `the pipeline example keeps UI tests out of the commit stage`() {
        val verification =
            DeliveryConfig.parse(
                    java.nio.file.Path.of(System.getProperty("delivery.root"))
                        .resolve("examples/common-workflow/.github/delivery.json")
                        .readText()
                )
                .verification
        assertEquals(
            listOf("build/tests/UnitTests.xcresult"),
            verification.checks(PipelineStage.COMMIT).testReports,
        )
        assertEquals(
            listOf("build/tests/UITests.xcresult"),
            verification.checks(PipelineStage.ACCEPTANCE).testReports,
        )
    }

    @Test
    fun `a staged configuration may omit the acceptance stage`() {
        val verification =
            DeliveryConfig.parse(
                    withVerification(
                        buildJsonObject {
                            putJsonObject("stages") { put("commit", stage("unit", "build/unit")) }
                        }
                    )
                )
                .verification
        assertTrue(verification.checks(PipelineStage.ACCEPTANCE).isEmpty())
        assertEquals(listOf(listOf("unit")), verification.combined().commands)
    }

    @Test
    fun `legacy verification keeps its existing encoding and configuration digest`() {
        val encoded =
            json.encodeToString(
                VerificationConfig.serializer(),
                VerificationConfig(listOf(listOf("test")), listOf("build/unit")),
            )
        assertEquals(
            """
            {
                "commands": [
                    [
                        "test"
                    ]
                ],
                "test_reports": [
                    "build/unit"
                ],
                "evidence": []
            }
            """
                .trimIndent(),
            encoded,
        )
    }

    private fun quarantined(vararg tests: JsonObject) = buildJsonObject {
        putJsonObject("stages") {
            put("commit", stage("unit", "build/unit"))
            putJsonObject("acceptance") {
                putJsonArray("commands") { addJsonArray { add("ui") } }
                putJsonArray("test_reports") { add("build/ui") }
                putJsonArray("xcodebuild_wrappers") { add("ui") }
                putJsonArray("quarantine") { tests.forEach { add(it) } }
            }
        }
    }

    @Test
    fun `invalid staged shapes are refused with the setting to change`() {
        val cases =
            mapOf(
                buildJsonObject {
                    putJsonArray("commands") { addJsonArray { add("unit") } }
                    putJsonArray("test_reports") { add("build/unit") }
                    putJsonObject("stages") { put("commit", stage("unit", "build/unit")) }
                } to
                    "verification.stages replaces verification.commands, verification.test_reports and verification.evidence",
                buildJsonObject {
                    putJsonArray("evidence") { add("build/logs") }
                    putJsonObject("stages") { put("commit", stage("unit", "build/unit")) }
                } to
                    "verification.stages replaces verification.commands, verification.test_reports and verification.evidence",
                buildJsonObject { putJsonObject("stages") {} } to
                    "verification.stages.commit.commands is missing",
                buildJsonObject {
                    putJsonObject("stages") {
                        put("commit", stage("unit", "build/unit"))
                        put("integration", stage("ui", "build/ui"))
                    }
                } to "verification.stages.integration is unknown",
                buildJsonObject {
                    putJsonObject("stages") {
                        put("commit", stage("unit", "build/unit"))
                        putJsonObject("acceptance") {
                            putJsonArray("commands") {}
                            putJsonArray("test_reports") { add("build/ui") }
                        }
                    }
                } to "verification.stages.acceptance.commands needs at least one non-empty command",
                buildJsonObject {
                    putJsonObject("stages") {
                        putJsonObject("commit") {
                            putJsonArray("commands") { addJsonArray { add("unit") } }
                            putJsonArray("test_reports") {}
                        }
                    }
                } to
                    "verification.stages.commit.test_reports needs at least one report: delivery requires passing tests",
                buildJsonObject {
                    putJsonObject("stages") {
                        put("commit", stage("unit", "build/unit"))
                        put("acceptance", stage("ui", "build/unit"))
                    }
                } to
                    "verification.stages.acceptance.test_reports[0] is also a commit stage report; give each stage its own report path",
                buildJsonObject {
                    putJsonObject("stages") {
                        put("commit", stage("unit", "build/unit", "../outside"))
                    }
                } to "verification.stages.commit.evidence[0] must be a path inside the repository",
                buildJsonObject {} to "verification.commands is missing",
                quarantined(
                    buildJsonObject {
                        put("test", "LoginTests")
                        put("reason", "Flaky")
                    }
                ) to
                    "verification.stages.acceptance.quarantine[0].test must name Target/Class or Target/Class/method",
                quarantined(
                    buildJsonObject {
                        put("test", "AppUITests/LoginTests")
                        put("reason", " ")
                    }
                ) to
                    "verification.stages.acceptance.quarantine[0].reason must say why the test is quarantined",
                quarantined(
                    buildJsonObject {
                        put("test", "AppUITests/LoginTests/testSignIn")
                        put("reason", "Flaky")
                    },
                    buildJsonObject {
                        put("test", "AppUITests/LoginTests/testSignIn")
                        put("reason", "Again")
                    },
                ) to
                    "verification.stages.acceptance.quarantine[1] repeats AppUITests/LoginTests/testSignIn",
            )
        for ((verification, problem) in cases) {
            val failure = assertFails { DeliveryConfig.parse(withVerification(verification)) }
            assertContains(failure.message.orEmpty(), ".github/delivery.json: $problem")
        }
    }

    @Test
    fun `verify runs the commit stage then the acceptance stage as one gate`() = temp { source ->
        val ran = mutableListOf<String>()
        val commands =
            RecordingCommands().apply {
                respond = { call ->
                    when (val name = call.args.first()) {
                        "uname" -> CommandResult(0, "arm64", "")
                        "xcodebuild" -> CommandResult(0, "Xcode ${config.xcode}", "")
                        else -> {
                            ran += name
                            source
                                .resolve(if (name == "unit-tests") "build/unit" else "build/ui")
                                .createDirectories()
                                .resolve("TEST-results.xml")
                                .writeText("<testsuite tests=\"1\"/>")
                            CommandResult(0, "", "")
                        }
                    }
                }
            }
        val parsed =
            DeliveryConfig.parse(
                withVerification(
                    buildJsonObject {
                        putJsonObject("stages") {
                            put("commit", stage("unit-tests", "build/unit"))
                            put("acceptance", stage("ui-tests", "build/ui"))
                        }
                    }
                )
            )
        Verification(parsed, commands, emptyMap()).verify(source, source.resolve("evidence"))
        assertEquals(listOf("unit-tests", "ui-tests"), ran)
        val totals = source.resolve("evidence/tests.json").readText()
        assertContains(totals, "build/unit")
        assertContains(totals, "build/ui")
    }

    // CordKeeper's SwiftLint plugin bump failed the Commit stage on a runner: "Plugin
    // SwiftLintBuildToolPlugin … was disabled because it has changed". Nobody is there to approve
    // it. Quarantine's -skip-testing would break CordKeeper's Swift lint tools, which read their
    // arguments as paths, so both go only to xcodebuild and to the scripts declared to wrap it.
    @Test
    fun `only xcodebuild commands and declared wrappers get quarantine and unattended flags`() {
        val checks =
            StageChecks(
                listOf(
                    listOf("swift", "scripts/CheckUITestBoundaries.swift"),
                    listOf("xcodebuild", "test", "-scheme", "App"),
                    listOf("/usr/bin/xcrun", "xcodebuild", "test", "-skipMacroValidation"),
                    listOf("env", "SIMULATOR=iPhone", "xcodebuild", "test"),
                    listOf(
                        "env",
                        "OUT=build/unit",
                        "bash",
                        "./scripts/ui-tests.sh",
                        "-only-testing:AppUITests",
                    ),
                    listOf("bash", "scripts/check-settings.sh"),
                ),
                testReports = emptyList(),
                quarantine = listOf(QuarantinedTest("AppUITests/LoginTests", "Flaky")),
                xcodebuildWrappers = listOf("scripts/ui-tests.sh"),
            )
        val skipTesting = "-skip-testing:AppUITests/LoginTests"
        val unattended = listOf("-skipPackagePluginValidation", "-skipMacroValidation")
        val combined = (checks + StageChecks.NONE).runnable()
        assertEquals(
            listOf(
                listOf("swift", "scripts/CheckUITestBoundaries.swift"),
                listOf("xcodebuild", "test", "-scheme", "App", skipTesting) + unattended,
                listOf(
                    "/usr/bin/xcrun",
                    "xcodebuild",
                    "test",
                    "-skipMacroValidation",
                    skipTesting,
                    "-skipPackagePluginValidation",
                ),
                listOf("env", "SIMULATOR=iPhone", "xcodebuild", "test", skipTesting) + unattended,
                listOf(
                    "env",
                    "OUT=build/unit",
                    "bash",
                    "./scripts/ui-tests.sh",
                    "-only-testing:AppUITests",
                    skipTesting,
                ) + unattended,
                listOf("bash", "scripts/check-settings.sh"),
            ),
            combined,
        )
    }

    @Test
    fun `a quarantine needs an xcodebuild command or declared wrapper and every wrapper is used`() {
        fun acceptance(commands: List<String>, wrappers: List<String>) = buildJsonObject {
            putJsonObject("stages") {
                put("commit", stage("unit", "build/unit"))
                putJsonObject("acceptance") {
                    putJsonArray("commands") { addJsonArray { commands.forEach { add(it) } } }
                    putJsonArray("test_reports") { add("build/ui") }
                    putJsonArray("xcodebuild_wrappers") { wrappers.forEach { add(it) } }
                    putJsonArray("quarantine") {
                        addJsonObject {
                            put("test", "AppUITests/LoginTests")
                            put("reason", "Flaky")
                        }
                    }
                }
            }
        }
        val refused =
            mapOf(
                acceptance(listOf("bash", "scripts/ui.sh"), emptyList()) to
                    "verification.stages.acceptance.quarantine skips tests only in xcodebuild commands; list each script that passes its arguments on to xcodebuild in verification.stages.acceptance.xcodebuild_wrappers",
                acceptance(listOf("xcodebuild", "test"), listOf("scripts/ui.sh")) to
                    "verification.stages.acceptance.xcodebuild_wrappers[0] scripts/ui.sh is not run by any of the stage's commands",
                acceptance(listOf("xcodebuild", "test"), listOf("/tmp/ui.sh")) to
                    "verification.stages.acceptance.xcodebuild_wrappers[0] must be a path inside the repository",
            )
        for ((verification, problem) in refused) {
            val failure = assertFails { DeliveryConfig.parse(withVerification(verification)) }
            assertContains(failure.message.orEmpty(), ".github/delivery.json: $problem")
        }
        val wrapped =
            DeliveryConfig.parse(
                    withVerification(
                        acceptance(listOf("bash", "scripts/ui.sh"), listOf("scripts/ui.sh"))
                    )
                )
                .verification
                .checks(PipelineStage.ACCEPTANCE)
        assertEquals(
            listOf(
                listOf(
                    "bash",
                    "scripts/ui.sh",
                    "-skip-testing:AppUITests/LoginTests",
                    "-skipPackagePluginValidation",
                    "-skipMacroValidation",
                )
            ),
            wrapped.runnable(),
        )
    }
}
