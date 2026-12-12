package delivery

import java.nio.file.Path
import kotlin.io.path.*

// Every Xcode under applications (plus DEVELOPER_DIR), preferred names first, with the first one
// whose actual version is the configured one.
internal class XcodeSearch(val directory: String?, val installed: List<String>)

internal fun findXcode(
    config: DeliveryConfig,
    commands: Commands,
    env: Map<String, String>,
    applications: Path = Path.of("/Applications"),
): XcodeSearch {
    val environment = buildEnvironment(env)
    val preferred = listOf("Xcode_${config.xcode}.app", "Xcode-${config.xcode}.app", "Xcode.app")
    val apps =
        if (applications.isDirectory())
            applications.listDirectoryEntries("Xcode*.app").filter { it.isDirectory() }
        else emptyList()
    val candidates =
        apps
            .sortedWith(
                compareBy<Path> {
                        preferred.indexOf(it.name).takeIf { index -> index >= 0 } ?: preferred.size
                    }
                    .thenBy { it.name }
            )
            .map { it.resolve("Contents/Developer").toString() } +
            listOfNotNull(env["DEVELOPER_DIR"])
    val installed = mutableListOf<String>()
    for (directory in candidates.distinct()) {
        val result =
            commands.execute(
                listOf("xcodebuild", "-version"),
                env = environment + ("DEVELOPER_DIR" to directory),
            )
        val version = result.stdout.lineSequence().firstOrNull().orEmpty().trim()
        if (result.exit == 0 && version == "Xcode ${config.xcode}")
            return XcodeSearch(directory, installed)
        installed +=
            "${if (result.exit == 0 && version.isNotEmpty()) version else "unreadable (exit ${result.exit})"}: $directory"
    }
    return XcodeSearch(null, installed)
}

fun selectXcode(
    config: DeliveryConfig,
    commands: Commands,
    env: Map<String, String>,
    applications: Path = Path.of("/Applications"),
) {
    val platform = commands.run(listOf("uname", "-s"), env = buildEnvironment(env)).trim()
    require(platform == "Darwin") { "selectXcode requires macOS; found $platform" }
    val search = findXcode(config, commands, env, applications)
    val directory =
        search.directory
            ?: error(
                "Expected Xcode ${config.xcode}; no installed Xcode matched. Installed versions and paths:\n${search.installed.joinToString("\n").ifEmpty { "None found under $applications" }}\nInstall the configured Xcode on this runner or correct delivery.json's xcode value."
            )
    require('\n' !in directory && '\r' !in directory) {
        "Xcode path cannot contain line breaks: select an installation with a single-line path"
    }
    val output =
        requireNotNull(env["GITHUB_ENV"]) {
            "selectXcode requires GITHUB_ENV to export DEVELOPER_DIR for subsequent steps"
        }
    Path.of(output).appendText("DEVELOPER_DIR=$directory\n")
    println("Selected Xcode ${config.xcode}: $directory")
}
