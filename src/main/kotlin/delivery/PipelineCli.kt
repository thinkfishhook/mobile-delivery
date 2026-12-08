package delivery

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ContextCliktError
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.CoreNoOpCliktCommand
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import java.nio.file.Path

// Noun-verb commands share one engine between a developer's Mac and Actions: flags locally, and
// the same options from environment variables in composites. Legacy camelCase modes stay in
// runTask until they migrate.
internal object PipelineCli {
    val nouns = setOf("stage", "signoff", "package", "deploy")

    fun run(args: List<String>, root: Path, env: Map<String, String>, commands: Commands) {
        val engine = Engine(root, env, commands)
        val cli =
            Root()
                .subcommands(
                    Stage()
                        .subcommands(
                            PipelineStage.entries.map { StageCommand(it, engine) } +
                                StageSummaryCommand(engine)
                        ),
                    SignoffCommand(engine).subcommands(SignoffCheckCommand(engine)),
                    Package()
                        .subcommands(
                            PackagePrepareCommand(engine),
                            JobSummaryCommand(DeliveryJob.PACKAGE, engine),
                        ),
                    Deploy()
                        .subcommands(
                            DeployInternalCommand(engine),
                            DeploySummaryCommand(engine),
                        ),
                )
                .context { readEnvvar = { env[it] } }
        try {
            cli.parse(args)
        } catch (error: CliktError) {
            val text = cli.getFormattedHelp(error) ?: error.message.orEmpty()
            if (error.statusCode == 0) println(text)
            else {
                // Usage errors list the failing command's valid subcommands and options.
                val usage = (error as? ContextCliktError)?.context?.command?.getFormattedHelp()
                val problem = text.lines().lastOrNull { it.startsWith("Error:") } ?: text
                throw IllegalArgumentException(
                    listOfNotNull(problem, usage.takeIf { problem != text }).joinToString("\n\n")
                )
            }
        }
    }

    private fun requireBranch(branch: String?) =
        requireNotNull(branch?.takeIf { it.isNotBlank() }) {
            "Set the integration branch with --branch or DELIVERY_ACTION_BRANCH"
        }

    private class Engine(val root: Path, val env: Map<String, String>, val commands: Commands) {
        fun config(path: String?) =
            DeliveryConfig.load(root, env + listOfNotNull(path?.let { "DELIVERY_CONFIG" to it }))

        fun sha(requested: String?) = subjectSha(root, commands, env, requested)

        fun repository(requested: String?) = signoffRepository(requested, root, commands, env)

        fun signoff(repository: String) = Signoff(root, commands, env, repository)
    }

    private fun CoreCliktCommand.shaOption() =
        option(
            "--sha",
            envvar = "DELIVERY_SHA",
            help =
                "Commit to verify. Defaults to the pull request head, the pushed commit or HEAD.",
        )

    private fun CoreCliktCommand.configOption() =
        option(
            "--config",
            envvar = "DELIVERY_CONFIG",
            help = "Delivery configuration path. Defaults to ${DeliveryConfig.DEFAULT_PATH}.",
        )

    private fun CoreCliktCommand.repositoryOption() =
        option(
            "--repo",
            envvar = "GITHUB_REPOSITORY",
            help = "GitHub owner/repository. Defaults to the checkout's GitHub repository.",
        )

    private class Root : CoreNoOpCliktCommand(name = "mobile-delivery") {
        override fun help(context: Context) = "Mobile delivery pipeline commands."
    }

    private class Stage : CoreNoOpCliktCommand(name = "stage") {
        override fun help(context: Context) =
            "Run one pipeline stage on a clean snapshot of an exact commit."
    }

    private class StageCommand(private val stage: PipelineStage, private val engine: Engine) :
        CoreCliktCommand(name = stage.key) {
        override fun help(context: Context) =
            when (stage) {
                PipelineStage.COMMIT ->
                    "Run the fast checks that gate integration: lint, compile and unit tests."
                PipelineStage.ACCEPTANCE ->
                    "Run the slow UI and integration tests that gate promotion."
            }

        private val sha by shaOption()
        private val config by configOption()

        override fun run() =
            StageRun(engine.root, engine.config(config), engine.commands, engine.env)
                .run(stage, engine.sha(sha))
    }

    private class StageSummaryCommand(private val engine: Engine) :
        CoreCliktCommand(name = "summary") {
        override fun help(context: Context) =
            "Report a stage job that stopped before the stage reported its own result."

        private val stage by argument().choice(PipelineStage.entries.associateBy { it.key })
        private val outcome by
            option("--outcome", envvar = "DELIVERY_PHASE_OUTCOME", help = "The job status.")

        override fun run() =
            summarizeStage(
                engine.root,
                engine.env + listOfNotNull(outcome?.let { "DELIVERY_PHASE_OUTCOME" to it }),
                stage,
            )
    }

    private fun CoreCliktCommand.branchOption() =
        option(
            "--branch",
            envvar = "DELIVERY_ACTION_BRANCH",
            help =
                "Integration branch whose tip is the only commit delivered, such as main or trunk.",
        )

    private class Package : CoreNoOpCliktCommand(name = "package") {
        override fun help(context: Context) =
            "Sign and seal one package of a Candidate in the shared Pipeline."
    }

    private class PackagePrepareCommand(private val engine: Engine) :
        CoreCliktCommand(name = "prepare") {
        override fun help(context: Context) =
            "Prove this run's Commit stage and Acceptance stage passed on the pushed commit, then reserve, sign and seal its package. Skips a commit that is no longer the branch tip."

        private val branch by branchOption()
        private val commit by
            option(
                "--commit-configuration",
                envvar = "DELIVERY_COMMIT_CONFIGURATION",
                help = "Configuration digest the Commit stage job reported.",
            )
        private val acceptance by
            option(
                "--acceptance-configuration",
                envvar = "DELIVERY_ACCEPTANCE_CONFIGURATION",
                help = "Configuration digest the Acceptance stage job reported.",
            )

        override fun run() =
            CandidateDelivery(engine.root, engine.env, engine.commands)
                .prepare(
                    requireBranch(branch),
                    mapOf(PipelineStage.COMMIT to commit, PipelineStage.ACCEPTANCE to acceptance),
                )
    }

    private class Deploy : CoreNoOpCliktCommand(name = "deploy") {
        override fun help(context: Context) = "Deliver a sealed package to an Audience."
    }

    private class DeployInternalCommand(private val engine: Engine) :
        CoreCliktCommand(name = "internal") {
        override fun help(context: Context) =
            "Upload this run's sealed package to the TestFlight internal group and write its receipt. Never rebuilds; skips a commit that is no longer the branch tip."

        private val branch by branchOption()

        override fun run() =
            CandidateDelivery(engine.root, engine.env, engine.commands)
                .deployInternal(requireBranch(branch))
    }

    private class DeploySummaryCommand(private val engine: Engine) :
        CoreCliktCommand(name = "summary") {
        override fun help(context: Context) =
            "Report a deploy job that stopped before it reported its own result."

        private val audience by argument().choice(mapOf("internal" to DeliveryJob.DEPLOY_INTERNAL))
        private val outcome by
            option("--outcome", envvar = "DELIVERY_PHASE_OUTCOME", help = "The job status.")

        override fun run() =
            summarizeStage(
                engine.root,
                engine.env + listOfNotNull(outcome?.let { "DELIVERY_PHASE_OUTCOME" to it }),
                audience,
            )
    }

    private class JobSummaryCommand(private val job: DeliveryJob, private val engine: Engine) :
        CoreCliktCommand(name = "summary") {
        override fun help(context: Context) =
            "Report a ${job.title} job that stopped before it reported its own result."

        private val outcome by
            option("--outcome", envvar = "DELIVERY_PHASE_OUTCOME", help = "The job status.")

        override fun run() =
            summarizeStage(
                engine.root,
                engine.env + listOfNotNull(outcome?.let { "DELIVERY_PHASE_OUTCOME" to it }),
                job,
            )
    }

    private class SignoffCommand(private val engine: Engine) : CoreCliktCommand(name = "signoff") {
        override val invokeWithoutSubcommand = true

        override fun help(context: Context) =
            "Run the commit stage on the exact pushed commit, then post a successful `$SIGNOFF_CONTEXT` commit status."

        private val sha by shaOption()
        private val config by configOption()
        private val repository by repositoryOption()

        override fun run() {
            if (currentContext.invokedSubcommand != null) return
            val subject = engine.sha(sha)
            engine.signoff(engine.repository(repository)).signOff(subject, engine.config(config))
        }
    }

    private class SignoffCheckCommand(private val engine: Engine) :
        CoreCliktCommand(name = "check") {
        override fun help(context: Context) =
            "Report whether the commit has a successful `$SIGNOFF_CONTEXT` status and write signed-off=true|false to the step output."

        private val sha by shaOption()
        private val repository by repositoryOption()
        private val output by
            option("--output", envvar = "GITHUB_OUTPUT", help = "File receiving signed-off=…")

        override fun run() {
            engine
                .signoff(engine.repository(repository))
                .check(engine.sha(sha), output?.let(Path::of))
        }
    }
}
