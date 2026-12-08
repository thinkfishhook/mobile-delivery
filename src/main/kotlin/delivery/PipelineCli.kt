package delivery

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ContextCliktError
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.CoreNoOpCliktCommand
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.option
import java.nio.file.Path

// Noun-verb commands share one engine between a developer's Mac and Actions: flags locally, and
// the same options from environment variables in composites. Legacy camelCase modes stay in
// runTask until they migrate.
internal object PipelineCli {
    val nouns = setOf("stage")

    fun run(args: List<String>, root: Path, env: Map<String, String>, commands: Commands) {
        val cli =
            Root()
                .subcommands(
                    Stage()
                        .subcommands(
                            PipelineStage.entries.map { StageCommand(it, root, env, commands) }
                        )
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

    private class Root : CoreNoOpCliktCommand(name = "mobile-delivery") {
        override fun help(context: Context) = "Mobile delivery pipeline commands."
    }

    private class Stage : CoreNoOpCliktCommand(name = "stage") {
        override fun help(context: Context) =
            "Run one pipeline stage on a clean snapshot of an exact commit."
    }

    private class StageCommand(
        private val stage: PipelineStage,
        private val root: Path,
        private val env: Map<String, String>,
        private val commands: Commands,
    ) : CoreCliktCommand(name = stage.key) {
        override fun help(context: Context) =
            when (stage) {
                PipelineStage.COMMIT ->
                    "Run the fast checks that gate integration: lint, compile and unit tests."
                PipelineStage.ACCEPTANCE ->
                    "Run the slow UI and integration tests that gate promotion."
            }

        private val sha by
            option(
                "--sha",
                envvar = "DELIVERY_SHA",
                help =
                    "Commit to verify. Defaults to the pull request head, the pushed commit or HEAD.",
            )
        private val config by
            option(
                "--config",
                envvar = "DELIVERY_CONFIG",
                help = "Delivery configuration path. Defaults to ${DeliveryConfig.DEFAULT_PATH}.",
            )

        override fun run() {
            val settings = env + listOfNotNull(config?.let { "DELIVERY_CONFIG" to it })
            StageRun(root, DeliveryConfig.load(root, settings), commands, env)
                .run(stage, subjectSha(root, commands, env, sha))
        }
    }
}
