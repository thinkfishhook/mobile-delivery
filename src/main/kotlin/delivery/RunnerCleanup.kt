package delivery

import java.nio.file.Path
import kotlin.io.path.*

// The composite step that runs `runnerCleanup`: last, after evidence and the summary.
internal const val RUNNER_CLEANUP_CONDITION =
    "always() && runner.environment == 'self-hosted' && steps.engine-install.outcome == 'success'"

internal fun requireRunnerCleanupLast(file: String, steps: List<Map<*, *>>) =
    require(
        steps.lastOrNull()?.let {
            it["run"].toString().trim() == "mobile-delivery runnerCleanup" &&
                it["if"] == RUNNER_CLEANUP_CONDITION
        } == true
    ) {
        "$file: runnerCleanup runs last, only on self-hosted runners: if: $RUNNER_CLEANUP_CONDITION"
    }

private const val GB = 1024.0 * 1024 * 1024
private const val LOW_DISK_BYTES = 20L * 1024 * 1024 * 1024

// A self-hosted runner keeps its disk between jobs, and a full disk fails the next build with
// "No space left on device". After Acceptance and Package, remove this job's build output: the
// workspace's `build` directory and the Xcode DerivedData built from this checkout or from a
// source snapshot that no longer exists. Other workspaces, running jobs and Xcode's shared caches
// are left alone.
internal fun runnerCleanup(root: Path, env: Map<String, String>, commands: Commands) {
    if (env["RUNNER_ENVIRONMENT"] != "self-hosted") {
        println("Runner cleanup runs only on self-hosted runners; nothing removed.")
        return
    }
    val workspace = root.toAbsolutePath().normalize()
    workspace.resolve("build").toFile().deleteRecursively()
    val derived = derivedDataLocation(env, commands)
    val projects =
        derived
            ?.takeIf { it.isDirectory() }
            ?.listDirectoryEntries()
            .orEmpty()
            .mapNotNull { folder -> workspacePath(folder)?.let { folder to it } }
    val removed =
        projects
            .filter { (_, path) ->
                within(Path.of(path), workspace) || finishedSnapshot(Path.of(path))
            }
            .onEach { (folder, _) -> folder.toFile().deleteRecursively() }
    val free = workspace.toFile().usableSpace
    println(
        "Removed `build` and ${removed.size} of ${projects.size} Xcode DerivedData folders in " +
            "${derived ?: "no known location"}, the ones this workspace or a finished source " +
            "snapshot built; " +
            "%.1f GB free on the runner volume.".format(free / GB)
    )
    diskWarning(free)?.let(::println)
}

// A local stage builds in a temporary snapshot too. Once the snapshot is gone, its DerivedData
// only fills the disk; the developer's own project DerivedData is left alone.
internal fun removeFinishedSnapshotDerivedData(env: Map<String, String>, commands: Commands) {
    val removed =
        derivedDataLocation(env, commands)
            ?.takeIf { it.isDirectory() }
            ?.listDirectoryEntries()
            .orEmpty()
            .filter { folder ->
                workspacePath(folder)?.let { finishedSnapshot(Path.of(it)) } == true
            }
            .onEach { it.toFile().deleteRecursively() }
    if (removed.isNotEmpty())
        println(
            "Removed ${removed.size} Xcode DerivedData folder${if (removed.size == 1) "" else "s"} left by finished source snapshots."
        )
}

// Xcode's own setting wins over the default under the home directory.
private fun derivedDataLocation(env: Map<String, String>, commands: Commands): Path? {
    val custom = runCatching {
        commands.execute(
            listOf("defaults", "read", "com.apple.dt.Xcode", "IDECustomDerivedDataLocation")
        )
    }
        .getOrNull()
        ?.takeIf { it.exit == 0 }
        ?.stdout
        ?.trim()
        ?.takeIf { it.startsWith("/") }
    return custom?.let(Path::of)
        ?: env["HOME"]?.let { Path.of(it, "Library/Developer/Xcode/DerivedData") }
}

// The stages build in a temporary `delivery-source-*/source` snapshot that is removed after
// the job, so its DerivedData is orphaned once the snapshot is gone. A running job's stays.
private fun finishedSnapshot(path: Path): Boolean {
    val names = path.normalize().map { it.toString() }
    val index = names.indexOfFirst { it.startsWith("delivery-source-") }
    if (index < 0 || names.getOrNull(index + 1) != "source") return false
    val snapshot = path.root.resolve(path.normalize().subpath(0, index + 1))
    return !snapshot.exists()
}

// Compare both as written and with symbolic links resolved.
private fun within(path: Path, workspace: Path): Boolean {
    fun real(value: Path) = runCatching { value.toRealPath() }.getOrNull()
    val candidates =
        listOfNotNull(path.normalize(), real(path) ?: real(path.parent)?.resolve(path.fileName))
    val roots = listOfNotNull(workspace, real(workspace))
    return candidates.any { candidate -> roots.any { candidate.startsWith(it) } }
}

internal fun diskWarning(free: Long): String? =
    if (free >= LOW_DISK_BYTES) null
    else
        "::warning title=Runner disk::Only %.1f GB free on the runner volume after cleanup. Free space on the runner host before the next build fills it."
            .format(free / GB)

private fun workspacePath(folder: Path): String? {
    val plist = folder.resolve("info.plist")
    if (!plist.isRegularFile()) return null
    return Regex("<key>WorkspacePath</key>\\s*<string>([^<]*)</string>")
        .find(plist.readText())
        ?.groupValues
        ?.get(1)
        ?.replace("&lt;", "<")
        ?.replace("&gt;", ">")
        ?.replace("&amp;", "&")
}
