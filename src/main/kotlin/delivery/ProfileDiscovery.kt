package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlinx.serialization.json.*

// Legacy apps supply the whole set. A bad or partial explicit set must never cause an
// implicit switch to an Apple lookup.
internal fun XcodeApp.discoverProfiles(env: Map<String, String>): Boolean {
    val supplied = listOf("IOS_PROFILE_BASE64", EMBEDDED_PROFILES).any { !env[it].isNullOrEmpty() }
    if (profileSource == ProfileSource.DISCOVER && supplied)
        throw OwnerAction(
            "Remove the explicit provisioning inputs for profile_source=discover, or set profile_source=explicit."
        )
    return profileSource != ProfileSource.EXPLICIT && !supplied
}

internal class DiscoveredProfile(val input: ProfileInput, val plist: PlistDict)

// Two read-only endpoints. Never invoke signing fetch, profile creation or capability repair.
internal class ProfileDiscovery(
    private val config: DeliveryConfig,
    private val commands: Commands,
    private val env: Map<String, String>,
    private val identities: Set<String>,
    private val temp: Path,
) {
    private val environment =
        toolEnvironment(env, "ASC_KEY_ID", "ASC_ISSUER_ID", "ASC_PRIVATE_KEY") +
            mapOf("ASC_STRICT_AUTH" to "true", "ASC_BYPASS_KEYCHAIN" to "true")

    private fun rows(vararg args: String): List<JsonObject> {
        val response =
            try {
                executeAsc(
                    commands,
                    listOf("bundle-ids", *args, "--paginate", "--output", "json"),
                    environment,
                    null,
                )
            } catch (error: AscError) {
                if (error.status == 403)
                    throw OwnerAction(
                        "Grant the App Store Connect team key read access to Certificates, Identifiers & Profiles, then retry."
                    )
                throw error.credentialProblem() ?: error
            }
        return try {
            json.parseToJsonElement(response).jsonObject.getValue("data").jsonArray.map {
                it.jsonObject
            }
        } catch (_: Exception) {
            throw CommandError("Invalid App Store Connect response during profile discovery")
        }
    }

    fun resolve(): Map<String, DiscoveredProfile> {
        val targets = config.provisioningTargets
        val ids =
            rows(
                "list",
                "--identifier",
                targets.joinToString(",") { it.bundleId },
                "--fields",
                "identifier",
            )
        val result = targets.associate { target ->
            // Apple can return other identifiers sharing the requested prefix.
            val record = ids.singleOrNull {
                (it["attributes"] as? JsonObject)?.get("identifier") ==
                    JsonPrimitive(target.bundleId)
            }
            val id = (record?.get("id") as? JsonPrimitive)?.contentOrNull
            if (id == null || !Regex("[a-zA-Z0-9-]+").matches(id))
                throw OwnerAction(
                    "Expected one accessible App ID for ${target.target} (${target.bundleId}). Check its registration and the team key."
                )
            val profiles = rows("profiles", "list", "--id", id).mapNotNull { candidate(it, target) }
            if (profiles.size != 1) {
                val reason = if (profiles.isEmpty()) "No matching" else "Multiple matching"
                throw OwnerAction(
                    "$reason active manual App Store profiles for ${target.target} (${target.bundleId}).",
                    "Check the App ID and distribution certificate in Apple Developer. Provide exactly one valid profile or supply a complete explicit set, then run Check signing.",
                )
            }
            target.bundleId to profiles.single()
        }
        if (result.values.map { it.input.decoded.uuid.lowercase() }.distinct().size != result.size)
            throw OwnerAction(
                "Provisioning profile UUIDs must be unique across the configured targets."
            )
        return result
    }

    private fun candidate(row: JsonObject, target: ProvisionedTarget): DiscoveredProfile? {
        val attributes = row["attributes"] as? JsonObject ?: throw invalid(target)
        val type =
            (attributes["profileType"] as? JsonPrimitive)?.contentOrNull ?: throw invalid(target)
        val state =
            (attributes["profileState"] as? JsonPrimitive)?.contentOrNull ?: throw invalid(target)
        if (type != "IOS_APP_STORE" || state != "ACTIVE") return null
        val file = temp.resolve("candidate.mobileprovision")
        try {
            val bytes = decodeBase64Secret(attributes.string("profileContent"))
            file.writeBytes(bytes)
            val plist =
                parsePlist(
                    commands.run(
                        listOf("security", "cms", "-D", "-i", file.toString()),
                        env = buildEnvironment(env),
                    )
                )
            val decoded =
                validateProfile(plist, config, identityCertificates = identities, target = target)
            if (!Regex("[A-Za-z0-9-]+").matches(decoded.uuid)) throw invalid(target)
            return DiscoveredProfile(ProfileInput(bytes, decoded), plist)
        } catch (_: CredentialProblem) {
            // Active profiles can still be Xcode-managed, expired or use another certificate.
            return null
        } catch (_: Exception) {
            // Unreadable candidates cannot be ignored when proving uniqueness.
            throw invalid(target)
        } finally {
            file.deleteIfExists()
        }
    }

    private fun invalid(target: ProvisionedTarget) =
        OwnerAction(
            "Cannot validate the App Store profile for ${target.target} (${target.bundleId}). Check the profile in Apple Developer and retry."
        )
}
