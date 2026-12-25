package delivery

import java.nio.channels.Channels
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import kotlin.io.path.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal const val BUILD_FILES_INPUT = "DELIVERY_BUILD_FILES"

// A base64 secret may be wrapped, as GNU base64 writes it, or end in a pasted newline.
internal fun decodeBase64Secret(value: String): ByteArray =
    Base64.getDecoder().decode(value.filterNot(Char::isWhitespace))

@Serializable
enum class FileEncoding {
    @SerialName("base64") BASE64
}

@Serializable
data class ArchiveBuildFile(val input: String, val path: String, val encoding: FileEncoding) {
    init {
        requireBuildEnvironmentNames(listOf(input))
        require(
            path.none { it.isISOControl() || it == '\\' || it == ':' } &&
                path.split('/').none {
                    it.isBlank() || it == "." || it == ".." || it.equals(".git", ignoreCase = true)
                }
        ) {
            "build_files destination for $input must be a relative file inside the worktree"
        }
    }
}

private fun decodeBuildFiles(
    files: List<ArchiveBuildFile>,
    raw: String?,
): Map<ArchiveBuildFile, ByteArray> {
    val inputs =
        try {
            json.parseToJsonElement(raw.orEmpty().ifBlank { "{}" }).jsonObject
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException(
                "Expected a build-files JSON object for ${files.joinToString { it.input }}"
            )
        }
    return files.associateWith { file ->
        val value = inputs[file.input] as? JsonPrimitive
        require(value != null && value.isString && value.content.isNotBlank()) {
            "Missing required build file input ${file.input}"
        }
        try {
            when (file.encoding) {
                FileEncoding.BASE64 -> decodeBase64Secret(value.content)
            }
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid base64 for build file input ${file.input}")
        }
    }
}

private val fileMode =
    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
private val dirMode =
    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

private fun stageFile(
    root: Path,
    file: ArchiveBuildFile,
    bytes: ByteArray,
    tracked: Set<String>,
    created: MutableList<Path>,
) {
    val destination = root.resolve(file.path)
    require(tracked.none { it.startsWith("${file.path.lowercase()}/") }) {
        "Build file input ${file.input} conflicts with a tracked directory"
    }
    var parent = root
    for (component in root.relativize(destination)) {
        val path = parent.resolve(component)
        require(root.relativize(path).toString().lowercase() !in tracked) {
            "Build file input ${file.input} conflicts with a tracked path"
        }
        if (path == destination) {
            require(!path.exists(NOFOLLOW_LINKS)) {
                "Destination already exists for build file input ${file.input}"
            }
            Files.newByteChannel(path, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), fileMode).use {
                channel ->
                created.add(path.parent.toRealPath().resolve(path.fileName))
                Channels.newOutputStream(channel).write(bytes)
            }
        } else if (!path.exists(NOFOLLOW_LINKS)) {
            Files.createDirectory(path, dirMode)
            created.add(path.toRealPath())
        } else {
            require(path.isDirectory(NOFOLLOW_LINKS)) {
                "Unsafe parent directory for build file input ${file.input}"
            }
        }
        parent = path
    }
}

internal fun <T> withArchiveBuildFiles(
    source: Path,
    files: List<ArchiveBuildFile>,
    raw: String?,
    commands: Commands,
    environment: Map<String, String>,
    action: () -> T,
): T {
    if (files.isEmpty()) return action()
    val payloads = decodeBuildFiles(files, raw)
    val root = source.toRealPath()
    // Consult HEAD as well as the filesystem. A prior phase may have deleted a tracked file.
    val tracked =
        commands
            .run(
                listOf("git", "ls-tree", "-r", "-z", "--name-only", "HEAD"),
                cwd = root,
                env = buildEnvironment(environment),
            )
            .split('\u0000')
            .filter { it.isNotEmpty() }
            .map { it.lowercase() }
            .toSet()
    val created = mutableListOf<Path>()
    fun cleanup() =
        synchronized(created) {
            for (path in created.asReversed()) {
                // Build phases can rename directories. Never follow a replacement symlink on
                // cleanup.
                if (path.parent.exists() && path.parent.toRealPath() == path.parent) {
                    try {
                        Files.deleteIfExists(path)
                    } catch (_: DirectoryNotEmptyException) {
                        // Xcode added another file. The enclosing worktree owns that directory now.
                    }
                }
            }
            created.clear()
        }
    val hook = Thread(::cleanup, "archive-build-file-cleanup")
    try {
        synchronized(created) {
            Runtime.getRuntime().addShutdownHook(hook)
            for ((file, bytes) in payloads) stageFile(root, file, bytes, tracked, created)
        }
        return action()
    } finally {
        try {
            cleanup()
        } finally {
            // During process shutdown the registered hook also performs idempotent cleanup.
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                /* JVM is shutting down. */
            }
        }
    }
}

private const val WITHHELD = "(an error line that quotes a build file was withheld)"

// Xcode's own `error:` lines from an archive whose build had file inputs, at most `limit`. A
// line that contains 10 or more characters of any build file value is withheld, unless the
// public configuration already names that value, so no file content reaches the job log.
internal fun archiveDiagnostics(
    log: String,
    files: List<ByteArray>,
    public: String,
    limit: Int = 10,
    source: Path? = null,
): List<String> {
    val values =
        files
            .flatMap { bytes ->
                bytes.decodeToString().split(Regex("[\\s\"'=<>;,]+")).flatMap {
                    listOf(it) + it.split(Regex("[:/]+"))
                }
            }
            .filter { it.length >= 10 && it !in public }
            .toSet()
    return log.lineSequence()
        .map(String::trim)
        .filter { Regex("(^|\\s)(fatal )?error:").containsMatchIn(it) }
        .distinct()
        .map { line -> source?.let { line.replace("$it/", "") } ?: line }
        .map { line -> if (values.any { it in line }) WITHHELD else line.take(300) }
        .take(limit)
        .toList()
}

// Xcode refuses a profile that lacks a capability or entitlement the target now uses. Only the
// owner can regenerate the profile.
internal fun profileProblem(
    diagnostics: List<String>,
    app: ProvisionedTarget,
    targets: List<ProvisionedTarget>,
    discovered: Boolean = false,
): OwnerAction? {
    val pattern =
        Regex(
            "Provisioning profile \"([^\"]+)\" doesn't include the (.+?)\\. \\(in target '([^']+)'"
        )
    val match = diagnostics.firstNotNullOfOrNull { pattern.find(it) } ?: return null
    val (profile, missing, target) = match.destructured
    if (discovered)
        return OwnerAction(
            "Provisioning profile \"$profile\" for target `$target` doesn't include the $missing.",
            "Enable the capability for `$target` in Apple Developer and regenerate its App Store profile. Run Check signing, then retry Package.",
        )
    val secret =
        targets
            .find { it.target == target && it != app }
            ?.let { "the `${it.bundleId}` entry of `IOS_EMBEDDED_PROFILES`" }
            ?: "`IOS_PROFILE_BASE64`"
    return OwnerAction(
        "Provisioning profile \"$profile\" for target `$target` doesn't include the $missing.",
        "Regenerate \"$profile\" in the Apple Developer portal so it includes the $missing, then set it again as $secret as docs/credentials.md shows. Then use Re-run failed jobs; the stages do not run again.",
    )
}
