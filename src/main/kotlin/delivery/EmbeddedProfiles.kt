package delivery

import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.*
import kotlinx.serialization.json.*

internal const val EMBEDDED_PROFILES = "IOS_EMBEDDED_PROFILES_BASE64"

internal class ProfileInput(val bytes: ByteArray, val decoded: ProvisioningProfile)

internal fun embeddedProfileProblem(target: ProvisionedTarget, reason: String) =
    CredentialProblem(
        EMBEDDED_PROFILES,
        "$EMBEDDED_PROFILES for ${target.target} (${target.bundleId}): $reason",
        "Supply a base64 manual App Store profile for ${target.bundleId} in the embedded-profiles input.",
    )

internal fun readEmbeddedProfiles(
    config: DeliveryConfig,
    commands: Commands,
    env: Map<String, String>,
    temp: Path,
    identities: Set<String>,
): Map<String, ProfileInput> {
    val targets = config.ios.embeddedTargets
    if (targets.isEmpty()) return emptyMap()
    val profiles =
        try {
            json.parseToJsonElement(env[EMBEDDED_PROFILES].orEmpty().ifBlank { "{}" }).jsonObject
        } catch (_: Exception) {
            throw embeddedProfileProblem(
                targets.first(),
                "Expected a JSON object keyed by bundle ID.",
            )
        }
    return targets
        .mapIndexed { index, target ->
            val encoded = profiles[target.bundleId] as? JsonPrimitive
            if (encoded == null || !encoded.isString || encoded.content.isBlank())
                throw embeddedProfileProblem(target, "Missing profile.")
            val input =
                try {
                    val bytes = Base64.getDecoder().decode(encoded.content)
                    val file =
                        temp.resolve("extension-$index.mobileprovision").apply { writeBytes(bytes) }
                    val plist =
                        parsePlist(
                            commands.run(
                                listOf("security", "cms", "-D", "-i", file.toString()),
                                env = buildEnvironment(env),
                            )
                        )
                    ProfileInput(
                        bytes,
                        validateProfile(
                            plist,
                            config,
                            identityCertificates = identities,
                            target = target,
                        ),
                    )
                } catch (problem: CredentialProblem) {
                    throw problem
                } catch (_: Exception) {
                    throw embeddedProfileProblem(target, "Invalid base64 or provisioning profile.")
                }
            target.bundleId to input
        }
        .toMap()
}

internal fun <T> withInstalledProfiles(
    home: Path,
    profiles: List<ProfileInput>,
    action: () -> T,
): T {
    val directory = home.resolve("Library/MobileDevice/Provisioning Profiles").createDirectories()
    require(profiles.distinctBy { it.decoded.uuid.lowercase() }.size == profiles.size) {
        "Provisioning profiles have duplicate UUIDs"
    }
    fun install(index: Int): T {
        if (index == profiles.size) return action()
        val input = profiles[index]
        val uuid = input.decoded.uuid
        require(Regex("[A-Za-z0-9-]+").matches(uuid)) { "Invalid profile UUID" }
        val file = directory.resolve("$uuid.mobileprovision")
        require(!file.exists(NOFOLLOW_LINKS) || file.isRegularFile(NOFOLLOW_LINKS)) {
            "Installed provisioning profile must be a regular file, not a link"
        }
        val previous = if (file.exists()) file.readBytes() else null
        try {
            file.writeBytes(input.bytes)
            return install(index + 1)
        } finally {
            if (previous == null) file.deleteIfExists() else file.writeBytes(previous)
        }
    }
    return install(0)
}
