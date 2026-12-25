package delivery

import java.nio.file.Path
import java.time.Clock
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.io.path.*
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

internal const val STAGES_REPLACE_LEGACY =
    "verification.stages replaces verification.commands, verification.test_reports and verification.evidence; move them into verification.stages.commit"

// Every delivery job shares this environment and queued concurrency group; the group is the run
// lock. Concurrency groups are per repository, so apps never queue behind each other.
const val DELIVERY_ENVIRONMENT = "ios-delivery"

@Serializable data class AscAsset(val name: String, val sha256: String)

@Serializable data class JdkAsset(val url: String, val sha256: String)

@Serializable data class JdkToolchain(val version: String, val assets: Map<String, JdkAsset>)

// The asc release the tool is written against ships with the tool, not with each app.
@Serializable
data class Toolchain(
    val asc: String,
    @SerialName("asc_assets") val ascAssets: Map<String, AscAsset>,
    val jdk: JdkToolchain,
) {
    companion object {
        val bundled by lazy { json.decodeFromString<Toolchain>(resource("tool.json")) }
    }
}

@Serializable
enum class EmbeddedKind {
    @SerialName("extension") EXTENSION,
    @SerialName("watch_app") WATCH_APP,
    @SerialName("watch_extension") WATCH_EXTENSION,
}

@Serializable
data class ProvisionedTarget(
    val target: String,
    @SerialName("bundle_id") val bundleId: String,
    // Preserve existing stage and receipt digests for phone extensions.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val kind: EmbeddedKind = EmbeddedKind.EXTENSION,
)

@Serializable
enum class ProfileSource {
    @SerialName("discover") DISCOVER,
    @SerialName("explicit") EXPLICIT,
}

@Serializable
data class XcodeApp(
    // The .xcodeproj holding the app target; its signing is overlaid for the archive.
    val project: String,
    // Archive through this workspace instead (CocoaPods or multi-project apps).
    val workspace: String? = null,
    val scheme: String,
    // The application target whose Release configuration is signed for distribution.
    val target: String,
    // File name for the archive and IPA.
    val name: String,
    @SerialName("embedded_targets") val embeddedTargets: List<ProvisionedTarget> = emptyList(),
    @SerialName("profile_source")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val profileSource: ProfileSource? = null,
)

// A test a stage leaves out until it is fixed: `Target/Class` or `Target/Class/method`.
@Serializable data class QuarantinedTest(val test: String, val reason: String)

// The checks one pipeline stage runs on a clean snapshot of the commit.
@Serializable
data class StageChecks(
    // Each command runs in order in a clean snapshot of the commit, without deployment secrets.
    val commands: List<List<String>>,
    // JUnit report directories (TEST-*.xml) or .xcresult bundles the commands write. Each must
    // report at least one test and no failures; they are deleted before the commands run.
    @SerialName("test_reports") val testReports: List<String>,
    // Extra directories kept with the run's evidence.
    val evidence: List<String> = emptyList(),
    // Tests this stage leaves out, each with the reason. Each command that runs `xcodebuild`, or
    // a script in `xcodebuild_wrappers`, gets one `-skip-testing:<test>` argument per entry. The
    // headline counts them, so a quarantine is never silent.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val quarantine: List<QuarantinedTest> = emptyList(),
    // Scripts or tools that pass their extra arguments on to `xcodebuild`, by repository path. A
    // command that runs one gets the quarantine and unattended flags a plain `xcodebuild` gets.
    @SerialName("xcodebuild_wrappers")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val xcodebuildWrappers: List<String> = emptyList(),
) {
    fun isEmpty() = commands.isEmpty() && testReports.isEmpty() && evidence.isEmpty()

    // The commands as they run: only xcodebuild and its wrappers get this stage's quarantine and
    // the unattended flags; other tools, such as lint scripts, run exactly as written.
    fun runnable(): List<List<String>> = commands.map { command ->
        if (!passesToXcodebuild(command, xcodebuildWrappers)) command
        else withUnattendedFlags(command + quarantine.map { "-skip-testing:${it.test}" })
    }

    // Stages combine with each one's quarantine applied to its own commands only.
    operator fun plus(other: StageChecks) =
        StageChecks(
            runnable() + other.runnable(),
            testReports + other.testReports,
            evidence + other.evidence,
        )

    companion object {
        val NONE = StageChecks(emptyList(), emptyList())
    }
}

@Serializable
data class VerificationStages(
    // Fast checks that gate integration: format, lint, static analysis, compile, unit tests.
    val commit: StageChecks,
    // Slow UI and integration tests that gate promotion of the integration tip.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val acceptance: StageChecks? = null,
)

// Either the legacy flat list, which is all commit stage, or explicit stages. Legacy fields keep
// their encoding so existing verification receipts keep the same configuration digest.
@Serializable
data class VerificationConfig(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commands: List<List<String>> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("test_reports")
    val testReports: List<String> = emptyList(),
    val evidence: List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val stages: VerificationStages? = null,
) {
    fun checks(stage: PipelineStage): StageChecks =
        when (stage) {
            PipelineStage.COMMIT -> stages?.commit ?: StageChecks(commands, testReports, evidence)
            PipelineStage.ACCEPTANCE -> stages?.acceptance ?: StageChecks.NONE
        }

    // Every stage in pipeline order: the single gate verification has always been.
    fun combined(): StageChecks =
        PipelineStage.entries.fold(StageChecks.NONE) { all, stage -> all + checks(stage) }
}

@Serializable
data class ReleaseNotes(
    // Markdown files added or changed here since the last delivery become the TestFlight notes.
    val directory: String = "release-notes.d",
    val fallback: String,
)

@Serializable
enum class BuildNumbering {
    @SerialName("reservation_sequence") RESERVATION_SEQUENCE,
    @SerialName("commit_count") COMMIT_COUNT,
}

@Serializable
data class DeliveryConfig(
    @SerialName("app_id") val appId: String,
    @SerialName("bundle_id") val bundleId: String,
    @SerialName("team_id") val teamId: String,
    @SerialName("internal_group") val internalGroup: String,
    val baseline: String,
    val timezone: String,
    val xcode: String,
    val ios: XcodeApp,
    val verification: VerificationConfig,
    @SerialName("tester_notes") val testerNotes: String,
    @SerialName("release_notes") val releaseNotes: ReleaseNotes,
    // Owner marker in incident issue bodies. Change it only while no incident is open.
    @SerialName("incident_marker") val incidentMarker: String = "mobile-delivery",
    // Android SDK packages installed before verification (Kotlin Multiplatform apps).
    @SerialName("android_packages") val androidPackages: List<String> = emptyList(),
    @SerialName("build_environment") val buildEnvironment: List<String> = emptyList(),
    // Keep existing verification receipt hashes stable for callers without build files.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("build_files")
    val buildFiles: List<ArchiveBuildFile> = emptyList(),
    // Optional public literals specific to this app's executable, never tool-owned SDK keys.
    @SerialName("binary_checks") val binaryChecks: BinaryChecks = BinaryChecks(),
    @SerialName("build_numbering")
    val buildNumbering: BuildNumbering = BuildNumbering.RESERVATION_SEQUENCE,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("testflight_internal_only")
    val testFlightInternalOnly: Boolean = false,
    @Transient val toolchain: Toolchain = Toolchain.bundled,
) {
    val provisioningTargets
        get() = listOf(ProvisionedTarget(ios.target, bundleId)) + ios.embeddedTargets

    init {
        require(provisioningTargets.distinctBy { it.target }.size == provisioningTargets.size) {
            "Duplicate provisioning target name"
        }
        require(provisioningTargets.distinctBy { it.bundleId }.size == provisioningTargets.size) {
            "Duplicate provisioning bundle ID"
        }
        val companions = ios.embeddedTargets.filter { it.kind == EmbeddedKind.WATCH_APP }
        require(companions.size <= 1) { "Declare at most one watch_app in ios.embedded_targets" }
        val companion = companions.singleOrNull()
        ios.embeddedTargets.forEach {
            require(
                it.target.isNotBlank() &&
                    it.target.none(Char::isISOControl) &&
                    Regex("[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+").matches(it.bundleId)
            ) {
                "Invalid embedded target name or bundle ID"
            }
            when (it.kind) {
                EmbeddedKind.WATCH_APP ->
                    require(it.bundleId.startsWith("$bundleId.")) {
                        "The watch_app bundle ID must start with $bundleId."
                    }
                EmbeddedKind.WATCH_EXTENSION ->
                    require(companion != null && it.bundleId.startsWith(companion.bundleId + ".")) {
                        "A watch_extension needs a watch_app and a bundle ID prefixed by its bundle ID"
                    }
                EmbeddedKind.EXTENSION -> Unit
            }
        }
        requireBuildEnvironmentNames(buildEnvironment)
        require(buildFiles.none { it.input in buildEnvironment }) {
            "build_files inputs must be separate from build_environment"
        }
        require(buildFiles.distinctBy { it.path.lowercase() }.size == buildFiles.size) {
            "Duplicate build_files destination"
        }
        require(
            verification.stages == null ||
                (verification.commands.isEmpty() &&
                    verification.testReports.isEmpty() &&
                    verification.evidence.isEmpty())
        ) {
            STAGES_REPLACE_LEGACY
        }
        listOfNotNull(
                verification.checks(PipelineStage.COMMIT),
                verification.stages?.acceptance,
            )
            .forEach { checks ->
                require(checks.commands.isNotEmpty() && checks.commands.none { it.isEmpty() }) {
                    "verification commands need at least one non-empty command"
                }
                require(checks.testReports.isNotEmpty()) {
                    "verification test_reports need at least one report: delivery requires passing tests"
                }
            }
        val all = verification.combined()
        require(verification.stages == null || all.testReports.distinct() == all.testReports) {
            "Each verification stage needs its own test report paths"
        }
        (all.testReports + all.evidence + releaseNotes.directory).forEach {
            require(it.isNotBlank() && !it.startsWith("/") && ".." !in it.split('/')) {
                "$it must be a path inside the repository"
            }
        }
        require(Regex("[a-z0-9-]+").matches(incidentMarker)) {
            "incident_marker may use only lowercase letters, digits and dashes"
        }
        ZoneId.of(timezone)
    }

    val asc: String
        get() = toolchain.asc

    val ascAssets: Map<String, AscAsset>
        get() = toolchain.ascAssets

    fun now(clock: Clock = Clock.systemUTC()): ZonedDateTime =
        ZonedDateTime.now(clock).withZoneSameInstant(ZoneId.of(timezone))

    companion object {
        const val DEFAULT_PATH = ".github/delivery.json"

        // Unknown keys are refused, so a misspelt setting cannot fall back to a default.
        fun parse(text: String, location: String = DEFAULT_PATH): DeliveryConfig {
            requireConfiguration(configurationProblems(text), location)
            return json.decodeFromString<DeliveryConfig>(text)
        }

        fun load(root: Path, env: Map<String, String>, mode: String? = null): DeliveryConfig {
            val name = env["DELIVERY_CONFIG"]?.takeIf { it.isNotBlank() } ?: DEFAULT_PATH
            val path = root.resolve(name)
            val text = if (path.exists()) path.readText() else null
            val parsed = text?.let {
                runCatching { json.decodeFromString<DeliveryConfig>(it) }.getOrNull()
            }
            val problems =
                (text?.let(::configurationProblems) ?: listOf("configuration file is missing"))
                    .map { "$name: $it" } +
                    (mode?.let {
                        workflowProblems(
                            it,
                            env,
                            parsed?.buildEnvironment.orEmpty(),
                            parsed?.ios?.profileSource,
                        )
                    } ?: emptyList())
            require(problems.isEmpty()) { problems.joinToString("\n", "Configuration problems:\n") }
            return parsed
                ?: json.decodeFromString<DeliveryConfig>(
                    requireNotNull(text) {
                        "Expected delivery configuration at $path; file is missing"
                    }
                )
        }
    }
}

fun resource(name: String): String =
    requireNotNull(DeliveryConfig::class.java.getResource("/$name")) {
            "Engine resource /$name is missing; reinstall mobile-delivery from the pinned source"
        }
        .readText()

// Nobody on a runner can approve a package plugin or macro whose fingerprint changed after a
// dependency update, so xcodebuild skips that prompt, as for the archive. A script that wraps
// xcodebuild passes these flags itself.
internal val UNATTENDED_XCODEBUILD_FLAGS =
    listOf("-skipPackagePluginValidation", "-skipMacroValidation")

internal fun withUnattendedFlags(command: List<String>): List<String> =
    command + UNATTENDED_XCODEBUILD_FLAGS.filter { it !in command }

// The program a command runs, past `env` with its settings and `xcrun`.
private fun program(command: List<String>): String? =
    command
        .dropWhile {
            it.substringAfterLast('/') in setOf("env", "xcrun") ||
                Regex("[A-Za-z_][A-Za-z0-9_]*=.*").matches(it)
        }
        .firstOrNull()
        ?.substringAfterLast('/')

internal fun passesToXcodebuild(command: List<String>, wrappers: List<String>): Boolean =
    program(command) == "xcodebuild" || command.any { it.removePrefix("./") in wrappers }
