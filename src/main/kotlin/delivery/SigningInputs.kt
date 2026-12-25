package delivery

import java.io.IOException
import java.nio.file.Path
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Base64
import javax.naming.ldap.LdapName
import kotlin.io.path.*

// Keep raw credentials in memory/private temporary files, without generated value logging.
// Only fully decoded and validated inputs can enter a keychain session.
internal class SigningInputs
private constructor(
    val p12: ByteArray,
    val profile: ByteArray,
    val plist: PlistDict,
    val provisioningProfile: ProvisioningProfile,
    val embedded: Map<String, ProfileInput>,
    val commonCertificates: Set<String>,
    val discovered: Boolean,
) {
    companion object {
        private fun invalidP12() =
            CredentialProblem(
                "IOS_DISTRIBUTION_P12_BASE64",
                "IOS_DISTRIBUTION_P12_BASE64 is not a base64 PKCS#12 export",
                "base64 < distribution.p12 | tr -d '\\n' | gh secret set IOS_DISTRIBUTION_P12_BASE64 --env ios-delivery",
            )

        // The caller owns this private directory and removes it under the signing lock.
        fun read(
            config: DeliveryConfig,
            commands: Commands,
            env: Map<String, String>,
            temp: Path,
        ): SigningInputs {
            val discover = config.ios.discoverProfiles(env)
            val names = listOf("IOS_DISTRIBUTION_P12_BASE64", "IOS_DISTRIBUTION_P12_PASSWORD")
            (names + if (discover) appleSecrets else setOf("IOS_PROFILE_BASE64")).forEach {
                require(!env[it].isNullOrBlank()) { missingSecret(it) }
            }
            val p12 =
                try {
                    Base64.getDecoder().decode(env.getValue(names[0]))
                } catch (_: IllegalArgumentException) {
                    throw invalidP12()
                }
            // The JDK PKCS12 provider also accepts JKS for compatibility. A PFX must be
            // an ASN.1 SEQUENCE; reject other keystore formats before that fallback.
            if (p12.firstOrNull() != 0x30.toByte()) throw invalidP12()
            val password = env.getValue(names[1]).toCharArray()
            val store = KeyStore.getInstance("PKCS12")
            try {
                store.load(p12.inputStream(), password)
            } catch (error: IOException) {
                if (error.cause is UnrecoverableKeyException) {
                    throw CredentialProblem(
                        names[1],
                        "IOS_DISTRIBUTION_P12_PASSWORD doesn't open IOS_DISTRIBUTION_P12_BASE64",
                        "gh secret set IOS_DISTRIBUTION_P12_PASSWORD --env ios-delivery",
                    )
                }
                throw invalidP12()
            } finally {
                password.fill('\u0000')
            }
            val now = Instant.now()
            // Only leaf certificates for identities are used for signing; chain certificates
            // may have different validity windows and are diagnosed by macOS trust checks.
            store
                .aliases()
                .asSequence()
                .filter { store.isKeyEntry(it) }
                .forEach { alias ->
                    val certificate =
                        store.getCertificate(alias) as? X509Certificate ?: return@forEach
                    val state =
                        when {
                            now.isAfter(certificate.notAfter.toInstant()) ->
                                "expired on ${certificate.notAfter.toInstant()}"
                            now.isBefore(certificate.notBefore.toInstant()) ->
                                "is not valid until ${certificate.notBefore.toInstant()}"
                            else -> null
                        }
                    if (state != null) {
                        val name =
                            LdapName(certificate.subjectX500Principal.name)
                                .rdns
                                .firstOrNull { it.type.equals("CN", ignoreCase = true) }
                                ?.value
                                ?.toString()
                                .orEmpty()
                                .replace(Regex("[\\p{Cntrl}]"), " ")
                                .replace("\"", "'")
                        throw CredentialProblem(
                            names[0],
                            "IOS_DISTRIBUTION_P12_BASE64: the distribution certificate \"$name\" $state.",
                            "Renew it in Apple Developer → Certificates, then run:\n" +
                                "base64 < distribution.p12 | tr -d '\\n' | gh secret set IOS_DISTRIBUTION_P12_BASE64 --env ios-delivery",
                        )
                    }
                }
            val identities =
                store
                    .aliases()
                    .asSequence()
                    .filter { store.isKeyEntry(it) }
                    .mapNotNull { store.getCertificate(it) as? X509Certificate }
                    .map { digest(it.encoded, "SHA-1").uppercase() }
                    .toSet()
            val profile: ByteArray
            val plist: PlistDict
            val host: ProvisioningProfile
            val embedded: Map<String, ProfileInput>
            if (discover) {
                val resolved = ProfileDiscovery(config, commands, env, identities, temp).resolve()
                val phone = resolved.getValue(config.bundleId)
                profile = phone.input.bytes
                plist = phone.plist
                host = phone.input.decoded
                embedded = (resolved - config.bundleId).mapValues { it.value.input }
            } else {
                profile = Base64.getDecoder().decode(env.getValue("IOS_PROFILE_BASE64"))
                val file = temp.resolve("app.mobileprovision").apply { writeBytes(profile) }
                plist =
                    parsePlist(
                        commands.run(
                            listOf("security", "cms", "-D", "-i", file.toString()),
                            env = buildEnvironment(env),
                        )
                    )
                host = validateProfile(plist, config, now, identities)
                embedded = readEmbeddedProfiles(config, commands, env, temp, identities)
            }
            var common = host.certificates.intersect(identities)
            for (target in config.ios.embeddedTargets) {
                common = common.intersect(embedded.getValue(target.bundleId).decoded.certificates)
                if (common.isEmpty() && discover)
                    throw OwnerAction(
                        "No common distribution certificate for ${target.bundleId}. Use a single signing identity for all targets."
                    )
                if (common.isEmpty())
                    throw embeddedProfileProblem(
                        target,
                        "No distribution identity shared with the other configured profiles.",
                    )
            }
            return SigningInputs(
                p12,
                profile,
                plist,
                host,
                embedded,
                if (embedded.isEmpty()) host.certificates else common,
                discover,
            )
        }
    }
}
