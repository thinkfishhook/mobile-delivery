package delivery

import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.*

// Local archives use an explicitly selected existing identity, never a key export/import.
// Share the delivery signing lock because both paths temporarily install a profile.
internal fun <T> withExistingSigningIdentity(
    config: DeliveryConfig,
    commands: Commands,
    env: Map<String, String>,
    profile: Path,
    certificate: String,
    embedded: Map<String, Path> = emptyMap(),
    action: (SigningIdentity) -> T,
): T {
    require(Regex("[0-9A-F]{40}").matches(certificate)) {
        "--identity must be the full SHA-1 fingerprint of one distribution identity"
    }
    val home = Path.of(env.getValue("HOME")).toRealPath()
    return withSigningLock(home) {
        val temp = createTempDirectory("local-archive-profile-")
        try {
            // Snapshot the input so the bytes validated are the bytes installed.
            val environment = buildEnvironment(env)
            val inputs =
                config.provisioningTargets.associate { target ->
                    val path =
                        if (target.bundleId == config.bundleId) profile
                        else
                            requireNotNull(embedded[target.bundleId]) {
                                "Missing --extension-profile for ${target.target} (${target.bundleId})"
                            }
                    val bytes = path.readBytes()
                    val copy = temp.resolve("app.mobileprovision").apply { writeBytes(bytes) }
                    val decoded =
                        try {
                            validateProfile(
                                parsePlist(
                                    commands.run(
                                        listOf("security", "cms", "-D", "-i", copy.toString()),
                                        env = environment,
                                    )
                                ),
                                config,
                                target = target,
                            )
                        } catch (problem: CredentialProblem) {
                            val reason =
                                problem.message
                                    .orEmpty()
                                    .lineSequence()
                                    .first()
                                    .removePrefix("IOS_PROFILE_BASE64: ")
                            if (target.bundleId != config.bundleId)
                                throw IllegalArgumentException(
                                    "Local provisioning profile rejected for ${target.target}. Supply a matching --extension-profile for ${target.bundleId}."
                                )
                            throw IllegalArgumentException(
                                "Local provisioning profile rejected: $reason Supply a matching manual App Store profile with --profile.",
                                problem,
                            )
                        }
                    require(
                        UUID.fromString(decoded.uuid)
                            .toString()
                            .equals(decoded.uuid, ignoreCase = true)
                    ) {
                        "Profile UUID must be a canonical UUID"
                    }
                    require(certificate in decoded.certificates) {
                        "Selected identity is not in the provisioning profile for ${target.target}; supply ${if (target.bundleId == config.bundleId) "--profile" else "--extension-profile ${target.bundleId}=PATH"}"
                    }
                    target.bundleId to ProfileInput(bytes, decoded)
                }
            require(embedded.keys == config.ios.embeddedTargets.map { it.bundleId }.toSet()) {
                "Unexpected --extension-profile bundle ID"
            }
            val valid =
                distributionIdentities(
                    commands.run(
                        listOf("security", "find-identity", "-v", "-p", "codesigning"),
                        env = environment,
                    )
                )
            require(certificate in valid) {
                "Selected distribution identity is not available and valid in the current keychain search list"
            }
            withInstalledProfiles(home, inputs.values.toList()) {
                action(
                    SigningIdentity(
                        inputs.getValue(config.bundleId).decoded.uuid,
                        certificate,
                        embedded.keys.associateWith { inputs.getValue(it).decoded.uuid },
                    )
                )
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
