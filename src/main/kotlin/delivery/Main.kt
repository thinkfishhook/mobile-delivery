package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    try {
        runTask(
            args,
            Path.of(System.getProperty("user.dir")).toAbsolutePath(),
            System.getenv(),
            ProcessCommands(),
        )
    } catch (error: Exception) {
        System.err.println("Delivery stopped: ${error.displayMessage()}")
        exitProcess(1)
    }
}

internal fun runTask(
    args: Array<String>,
    root: Path,
    env: Map<String, String>,
    commands: Commands,
) {
    val mode = args.firstOrNull() ?: error("Specify a delivery task")
    if (mode in PipelineCli.nouns) {
        PipelineCli.run(args.toList(), root, env, commands)
        return
    }
    when (mode) {
        "archive-local" -> {
            localArchive(args.drop(1), root, env, commands)
            return
        }
        "configureComposite" -> {
            configureComposite(env, root)
            return
        }
        "compositeSummary" -> {
            compositeSummary(root, env)
            return
        }
        "jobPolicy" -> {
            JobPolicy(env).validate(root)
            return
        }
        "gate" -> {
            gate(env)
            return
        }
        // Checks this repository's composites and CI workflows; it needs no app configuration.
        "workflowChecks" -> {
            WorkflowChecks().validate(root)
            commands.run(listOf("git", "diff", "--check"), cwd = root)
            println("Composites and CI workflows keep the delivery safety properties.")
            return
        }
        "callerChecks" -> {
            CallerChecks().validate(root, args.getOrNull(1) ?: "thinkfishhook/mobile-delivery")
            println(
                "App callers keep the shared action permissions, queue and workflow boundaries."
            )
            return
        }
        "runnerCleanup" -> {
            runnerCleanup(root, env, commands)
            return
        }
        "installAsc" -> {
            installAsc(Toolchain.bundled, commands, env)
            return
        }
    }
    if (mode in SplitTool.modes) {
        try {
            SplitTool(root, DeliveryConfig.load(root, env), commands, env).run(mode)
        } catch (error: Exception) {
            if (error is CredentialProblem)
                annotate(Annotation("error", error.secret, "mobile-delivery-owner"))
            if (error is InvalidReceiptName)
                annotate(Annotation("error", "RECEIPT_RECORD", "mobile-delivery-owner"))
            writeRunSummary(
                root,
                env,
                RunSummary(
                    "failed",
                    "Split operation $mode failed",
                    listOfNotNull(error.displayMessage()),
                    emptyList(),
                    testFailures = (error as? VerificationFailure)?.testFailures.orEmpty(),
                    failingCommand = (error as? VerificationFailure)?.failingCommand,
                    verificationFailureKind = (error as? VerificationFailure)?.kind,
                ),
            )
            throw error
        }
        return
    }
    val config = DeliveryConfig.load(root, env, mode)
    when (mode) {
        "validate" -> {
            if (env["DELIVERY_OPERATION"] == "verify-signing") {
                env["GITHUB_OUTPUT"]?.let {
                    Path.of(it).appendText("discover=${!credentialPresence(env).hasProfiles()}\n")
                }
            }
            println("Delivery configuration, inputs, variables and secret presence validated.")
        }
        "setupAndroid" -> setupAndroid(root, config, commands, env)
        "selectXcode" -> selectXcode(config, commands, env)
        "verifySigning" ->
            try {
                Signing(config, commands, env).withIdentity(diagnostic = true) {
                    println("Signing identity verified; no archive or upload performed.")
                }
            } catch (problem: CredentialProblem) {
                reportCredentialProblem(problem, root, config, commands, env)
                throw problem
            }
        "verify" ->
            try {
                Verification(config, commands, env)
                    .verify(root, root.resolve("build/ci-verification"))
            } catch (error: VerificationFailure) {
                writeRunSummary(
                    root,
                    env,
                    RunSummary(
                        "failed",
                        "See the run evidence",
                        listOfNotNull(error.displayMessage()),
                        emptyList(),
                        testFailures = error.testFailures,
                        failingCommand = error.failingCommand,
                        verificationFailureKind = error.kind,
                    ),
                )
                throw error
            }
        "bootstrap" -> bootstrap(args.drop(1), config, commands, env)
        else -> DeliveryTool(root, config, commands, env).run(mode)
    }
}

@kotlinx.serialization.Serializable
data class WorkflowInputs(
    val branch: String? = null,
    val operation: String? = null,
    val sha: String? = null,
    @kotlinx.serialization.SerialName("expected_attempt") val expectedAttempt: String? = null,
    val reason: String? = null,
    val rollout: String? = null,
    @kotlinx.serialization.SerialName("new_attempt") val newAttempt: Boolean = false,
)

@kotlinx.serialization.Serializable
data class WorkflowEvent(val schedule: String? = null, val inputs: WorkflowInputs? = null)

private val inputJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

// Composite setup forwards typed dispatch values through DELIVERY_INPUTS.
// Blank fields from triggers that do not supply them are treated as absent.
fun workflowInputs(env: Map<String, String>): WorkflowInputs? =
    env["DELIVERY_INPUTS"]?.let { text ->
        val raw = inputJson.decodeFromString<WorkflowInputs>(text)
        fun String?.value() = this?.takeIf { it.isNotBlank() }
        WorkflowInputs(
            raw.branch.value(),
            raw.operation.value(),
            raw.sha.value(),
            raw.expectedAttempt.value(),
            raw.reason.value(),
            raw.rollout.value(),
            raw.newAttempt,
        )
    }

internal fun requireActionsWriter(env: Map<String, String>, branch: String) {
    require(env["GITHUB_ACTIONS"] == "true" && env["GITHUB_REF"] == "refs/heads/$branch") {
        "Delivery tasks run only in queued $branch Actions jobs"
    }
}
