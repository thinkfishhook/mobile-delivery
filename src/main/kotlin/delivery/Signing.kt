package delivery

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.io.path.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

fun digest(bytes: ByteArray, algorithm: String = "SHA-256") =
    MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }

// The manifest travels with the retained build; artifact.json stays with the run's evidence.
fun writeArchiveEvidence(output: Path, build: Build) {
    output.resolve("manifest.json").writeText(json.encodeToString(build.artifact) + "\n")
    output.resolve("artifact.json").writeText(json.encodeToString(build) + "\n")
}

data class SigningIdentity(
    val profile: String,
    val certificate: String,
    val embeddedProfiles: Map<String, String> = emptyMap(),
    val discovered: Boolean = false,
) {
    fun profiles(config: DeliveryConfig) = embeddedProfiles + (config.bundleId to profile)
}

internal data class ArchiveFiles(val ipa: ArtifactFile, val symbols: ArtifactFile?)

data class ProvisioningProfile(val uuid: String, val certificates: Set<String>)

fun validateProfile(
    profile: PlistDict,
    config: DeliveryConfig,
    now: Instant = Instant.now(),
    identityCertificates: Set<String>? = null,
    target: ProvisionedTarget = ProvisionedTarget(config.ios.target, config.bundleId),
): ProvisioningProfile {
    fun problem(description: String): Nothing =
        if (target.bundleId != config.bundleId) throw embeddedProfileProblem(target, description)
        else
            throw CredentialProblem(
                "IOS_PROFILE_BASE64",
                "IOS_PROFILE_BASE64: $description",
                "Renew it in Apple Developer → Profiles, then run:\n" +
                    "base64 < App.mobileprovision | tr -d '\\n' | gh secret set IOS_PROFILE_BASE64 --env ios-delivery",
            )
    fun safe(value: String) = value.replace(Regex("[\\p{Cntrl}]"), " ").replace("\"", "'")
    val expiry = (profile.values.getValue("ExpirationDate") as PlistDate).value
    if (expiry <= now)
        problem(
            "provisioning profile \"${safe((profile.values["Name"] as? PlistString)?.value ?: profile.string("UUID"))}\" expired on $expiry."
        )
    val entitlements = profile.dict("Entitlements")
    val teams = profile.array("TeamIdentifier").map { (it as PlistString).value }
    if (teams != listOf(config.teamId)) {
        problem("team: expected ${config.teamId}; actual ${safe(teams.joinToString())}.")
    }
    val application = entitlements.string("application-identifier")
    val expected = "${config.teamId}.${target.bundleId}"
    if (application != expected) {
        problem("application identifier: expected $expected; actual ${safe(application)}.")
    }
    if (
        entitlements.bool("get-task-allow") ||
            "ProvisionedDevices" in profile.values ||
            profile.bool("ProvisionsAllDevices") ||
            profile.bool("IsXcodeManaged")
    ) {
        problem("must be a manually managed App Store profile.")
    }
    val certificates =
        profile
            .array("DeveloperCertificates")
            .map { digest((it as PlistData).value, "SHA-1").uppercase() }
            .toSet()
    if (identityCertificates != null && certificates.intersect(identityCertificates).isEmpty()) {
        problem(
            "contains no certificate from IOS_DISTRIBUTION_P12_BASE64. Profile certificate SHA-1: ${certificates.sorted().joinToString().ifEmpty { "none" }}; P12 identity certificate SHA-1: ${identityCertificates.sorted().joinToString().ifEmpty { "none" }}."
        )
    }
    return ProvisioningProfile(profile.string("UUID"), certificates)
}

fun sourceCompilationFailed(log: String) =
    Regex(
            "^.*\\.(?:swift|m|mm|c|cc|cpp|h|hpp):\\d+:\\d+:\\s+(?:fatal )?error:|^e: (?:file://)?[^\\n]+\\.kts?:(?:\\d+:\\d+|\\s*\\(\\d+,\\s*\\d+\\))",
            RegexOption.MULTILINE,
        )
        .containsMatchIn(log)

class Signing(
    private val config: DeliveryConfig,
    private val commands: Commands,
    private val env: Map<String, String>,
) {
    private val environment = buildEnvironment(env)

    private fun run(vararg args: String) = commands.run(args.toList(), env = environment)

    private fun security(vararg args: String) = commands.security(args.toList(), environment)

    fun <T> withIdentity(diagnostic: Boolean = false, action: (SigningIdentity) -> T): T =
        withSigningLock(Path.of(env.getValue("HOME"))) {
            val temp = createTempDirectory("ios-signing-")
            try {
                val inputs = SigningInputs.read(config, commands, env, temp)
                signingSession(inputs, temp, diagnostic, action)
            } finally {
                temp.toFile().deleteRecursively()
            }
        }

    private fun <T> signingSession(
        inputs: SigningInputs,
        temp: Path,
        diagnostic: Boolean,
        action: (SigningIdentity) -> T,
    ): T {
        val identityFile = temp.resolve("identity.p12").apply { writeBytes(inputs.p12) }
        val decoded = inputs.provisioningProfile
        val keychain = temp.resolve("signing.keychain-db").toString()
        val password = UUID.randomUUID().toString() + UUID.randomUUID()
        val search =
            Regex("\"([^\"]+)\"")
                .findAll(run("security", "list-keychains", "-d", "user"))
                .map { it.groupValues[1] }
                .toList()
        try {
            security("create-keychain", "-p", password, keychain)
            run("security", "set-keychain-settings", "-lut", "21600", keychain)
            security("unlock-keychain", "-p", password, keychain)
            security(
                "import",
                identityFile.toString(),
                "-k",
                keychain,
                "-P",
                env.getValue("IOS_DISTRIBUTION_P12_PASSWORD"),
                "-T",
                "/usr/bin/codesign",
                "-T",
                "/usr/bin/security",
            )
            run(
                "security",
                "list-keychains",
                "-d",
                "user",
                "-s",
                keychain,
                *search.toTypedArray(),
            )
            val identities = run("security", "find-identity", "-v", "-p", "codesigning", keychain)
            val valid = distributionIdentities(identities)
            val matches = valid.intersect(inputs.commonCertificates)
            if (diagnostic || matches.size != 1) {
                val report =
                    signingDiagnostic(
                        inputs.commonCertificates,
                        valid,
                        run("security", "find-certificate", "-a", "-Z", keychain),
                        run("security", "find-identity", "-p", "codesigning", keychain),
                    )
                require(matches.size == 1) { report }
                println(report)
            }
            resolveCredentialIncidents(
                setOf(
                    "IOS_DISTRIBUTION_P12_BASE64",
                    "IOS_DISTRIBUTION_P12_PASSWORD",
                    "IOS_PROFILE_BASE64",
                ) + (if (inputs.embedded.isEmpty()) emptySet() else setOf(EMBEDDED_PROFILES)),
                config,
                commands,
                env,
            )
            val identity =
                SigningIdentity(
                    decoded.uuid,
                    matches.single(),
                    inputs.embedded.mapValues { it.value.decoded.uuid },
                    inputs.discovered,
                )
            if (diagnostic) {
                identity.profiles(config).forEach { (bundle, uuid) ->
                    require(Regex("[A-Za-z0-9-]+").matches(uuid)) {
                        "Invalid provisioning profile UUID"
                    }
                    println("Verified provisioning profile for $bundle ($uuid)")
                }
                return action(identity)
            }
            security(
                "set-key-partition-list",
                "-S",
                "apple-tool:,apple:,codesign:",
                "-s",
                "-k",
                password,
                keychain,
            )
            val profiles = listOf(ProfileInput(inputs.profile, decoded)) + inputs.embedded.values
            return withInstalledProfiles(Path.of(env.getValue("HOME")), profiles) {
                action(identity)
            }
        } finally {
            try {
                run("security", "list-keychains", "-d", "user", "-s", *search.toTypedArray())
            } finally {
                run("security", "delete-keychain", keychain)
            }
        }
    }

    fun <T> withProject(
        source: Path,
        build: Build,
        identity: SigningIdentity,
        action: () -> T,
    ): T {
        return withSigningProject(
            source.resolve(config.ios.project),
            config,
            build,
            identity,
            run = { args -> run(*args.toTypedArray()) },
            action = action,
        )
    }

    fun archive(source: Path, output: Path, build: Build): Path = withIdentity { identity ->
        val files = archiveWithIdentity(source, output, build, identity)
        build.artifact =
            ArtifactManifest(
                schema = if (build.preparation == null) 1 else 2,
                sha = build.sha,
                version = build.version,
                number = build.number,
                workflow =
                    requireNotNull(build.workflow) {
                        "Build ${build.number} manifest requires its originating Actions run URL; no workflow was recorded"
                    },
                artifactName = artifactName(build.number),
                ipa = files.ipa,
                symbols = files.symbols,
                symbolsAbsentReason =
                    if (files.symbols == null) "Archive contained no dSYMs" else null,
                preparation = build.preparation,
                testFlightInternalOnly = config.testFlightInternalOnly,
                profileUuids = identity.profiles(config),
            )
        writeArchiveEvidence(output, build)
        output.resolve(files.ipa.name)
    }

    // Shared native archive/export/verification path; provenance is supplied by its caller.
    internal fun archiveWithIdentity(
        source: Path,
        output: Path,
        build: Build,
        identity: SigningIdentity,
    ): ArchiveFiles {
        val archive = output.resolve("${config.ios.name}.xcarchive")
        val ipa = output.resolve("${config.ios.name}.ipa")
        val flags =
            listOf(
                "-destination",
                "generic/platform=iOS",
                "-derivedDataPath",
                output.resolve("DerivedData").toString(),
            ) + UNATTENDED_XCODEBUILD_FLAGS
        val command =
            listOf(
                "asc",
                "xcode",
                "archive",
                config.ios.workspace?.let { "--workspace" } ?: "--project",
                config.ios.workspace ?: config.ios.project,
                "--scheme",
                config.ios.scheme,
                "--configuration",
                "Release",
                "--archive-path",
                archive.toString(),
            ) + flags.map { "--xcodebuild-flag=$it" }
        withArchiveBuildFiles(
            source,
            config.buildFiles,
            env[BUILD_FILES_INPUT],
            commands,
            environment,
        ) {
            withProject(source, build, identity) {
                // App build scripts may print whole or partial file contents. With file inputs the
                // output goes to a private temporary file, never retained, and only Xcode's error
                // lines that quote no file value are reported.
                val private = config.buildFiles.isNotEmpty()
                val log =
                    if (!private) output.resolve("archive.log")
                    else
                        Files.createTempFile(
                            "archive",
                            ".log",
                            PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rw-------")
                            ),
                        )
                try {
                    commands.run(
                        command,
                        cwd = source,
                        log = log,
                        env = appEnvironment(env, config.buildEnvironment),
                    )
                } catch (error: CommandError) {
                    val diagnostics =
                        archiveDiagnostics(
                            if (log.exists()) log.readText() else "",
                            config.buildFiles.mapNotNull {
                                source.resolve(it.path).takeIf(Path::isRegularFile)?.readBytes()
                            },
                            json.encodeToString(DeliveryConfig.serializer(), config),
                            source = source,
                        )
                    profileProblem(
                            diagnostics,
                            config.provisioningTargets.first(),
                            config.provisioningTargets,
                            identity.discovered,
                        )
                        ?.let { throw it }
                    if (private)
                        throw CommandError(
                            "Archive failed with build files enabled (exit ${error.exit})" +
                                if (diagnostics.isEmpty())
                                    "; Xcode reported no error line, and its other output is not kept"
                                else
                                    ": " +
                                        diagnostics.first() +
                                        diagnostics.drop(1).joinToString("") { "\n- $it" },
                            error.exit,
                        )
                    if (sourceCompilationFailed(log.readText()))
                        throw ArtifactError("Release compilation failed; see archive.log")
                    throw error
                } finally {
                    if (private) log.deleteIfExists()
                }
            }
        }
        if (config.ios.embeddedTargets.isNotEmpty()) {
            val app =
                archive.resolve("Products/Applications").listDirectoryEntries("*.app").single()
            verifyProvisionedProducts(app, build, identity)
        }
        val options = output.resolve("ExportOptions.plist")
        options.writeText(
            buildJsonObject {
                put("method", "app-store-connect")
                if (config.testFlightInternalOnly) put("testFlightInternalTestingOnly", true)
                put("destination", "export")
                put("signingStyle", "manual")
                put("teamID", config.teamId)
                put("manageAppVersionAndBuildNumber", false)
                put("signingCertificate", identity.certificate)
                putJsonObject("provisioningProfiles") {
                    identity.profiles(config).forEach { (bundle, uuid) -> put(bundle, uuid) }
                }
            }
                .toString()
        )
        run("plutil", "-convert", "xml1", options.toString())
        commands.run(
            listOf(
                "asc",
                "xcode",
                "export",
                "--archive-path",
                archive.toString(),
                "--export-options",
                options.toString(),
                "--ipa-path",
                ipa.toString(),
            ),
            log = output.resolve("export.log"),
            env = environment,
        )
        try {
            verifyIpa(ipa, build, identity)
        } catch (error: IllegalArgumentException) {
            throw ArtifactError(error.displayMessage() ?: "Artifact validation failed")
        }
        val symbolsDirectory = archive.resolve("dSYMs")
        val symbols =
            if (
                symbolsDirectory.isDirectory() &&
                    symbolsDirectory.listDirectoryEntries().isNotEmpty()
            ) {
                val packageFile = output.resolve("symbols-${build.version}-${build.number}.zip")
                run(
                    "ditto",
                    "-c",
                    "-k",
                    "--keepParent",
                    symbolsDirectory.toString(),
                    packageFile.toString(),
                )
                ArtifactFile(
                    packageFile.fileName.toString(),
                    digest(packageFile.readBytes()),
                    packageFile.fileSize(),
                )
            } else null
        return ArchiveFiles(
            ArtifactFile(
                ipa.fileName.toString(),
                requireNotNull(build.ipaSha256) { "Verified IPA must have a SHA-256 digest" },
                requireNotNull(build.ipaBytes) { "Verified IPA must have its byte count recorded" },
            ),
            symbols,
        )
    }

    fun verifyIpa(ipa: Path, build: Build, identity: SigningIdentity? = null) {
        val temp = createTempDirectory("ipa-verification-")
        try {
            ZipFile(ipa.toFile()).use { zip ->
                val roots =
                    zip.entries()
                        .asSequence()
                        .filter { Regex("Payload/[^/]+\\.app/Info.plist").matches(it.name) }
                        .toList()
                require(roots.size == 1) { "Expected exactly one top-level app" }
                val infoFile = temp.resolve("Info.plist")
                infoFile.writeBytes(zip.getInputStream(roots.single()).readBytes())
                val info =
                    parsePlist(run("plutil", "-convert", "xml1", "-o", "-", infoFile.toString()))
                require(
                    listOf(
                        info.string("CFBundleIdentifier"),
                        info.string("CFBundleShortVersionString"),
                        info.string("CFBundleVersion"),
                    ) == listOf(config.bundleId, build.version.value, build.number.value)
                ) {
                    "IPA identity mismatch"
                }
                val executable = info.string("CFBundleExecutable")
                require('/' !in executable && executable != "..") { "Invalid executable path" }
                val binary =
                    zip.getInputStream(
                            requireNotNull(
                                zip.getEntry(
                                    roots.single().name.removeSuffix("Info.plist") + executable
                                )
                            ) {
                                "IPA $ipa names executable '$executable' in Info.plist, but its app bundle contains no matching ZIP entry"
                            }
                        )
                        .readBytes()
                validateReleaseBinary(binary, config.binaryChecks)
                require(
                    zip.entries().asSequence().none {
                        it.name.startsWith('/') || it.name.split('/').contains("..")
                    }
                ) {
                    "Unsafe IPA archive entry"
                }
            }
            run("ditto", "-x", "-k", ipa.toString(), temp.toString())
            val app = temp.resolve("Payload").listDirectoryEntries("*.app").single()
            run("codesign", "--verify", "--deep", "--strict", app.toString())
            verifyProvisionedProducts(app, build, identity)
            build.ipaSha256 = digest(ipa.readBytes())
            build.ipaBytes = ipa.fileSize()
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    private fun verifyEntitlements(bundle: Path, bundleId: String) {
        val entitlements =
            parsePlist(run("codesign", "-d", "--entitlements", ":-", bundle.toString()))
        require(
            entitlements.string("application-identifier") == "${config.teamId}.$bundleId" &&
                entitlements.string("com.apple.developer.team-identifier") == config.teamId &&
                !entitlements.bool("get-task-allow")
        ) {
            "Exported signing entitlements do not match release policy for $bundleId"
        }
    }

    // Only inspect the supported Xcode embedding locations. A matching ID in the wrong
    // container must not satisfy a declaration.
    private fun embeddedProducts(app: Path): Map<Path, EmbeddedKind> = buildMap {
        fun bundles(directory: Path, glob: String) =
            if (directory.isDirectory()) directory.listDirectoryEntries(glob) else emptyList()
        for (plugin in bundles(app.resolve("PlugIns"), "*.appex")) {
            put(plugin, EmbeddedKind.EXTENSION)
        }
        for (watch in bundles(app.resolve("Watch"), "*.app")) {
            put(watch, EmbeddedKind.WATCH_APP)
            for (plugin in bundles(watch.resolve("PlugIns"), "*.appex")) {
                put(plugin, EmbeddedKind.WATCH_EXTENSION)
            }
        }
    }

    private fun verifyProvisionedProducts(app: Path, build: Build, identity: SigningIdentity?) {
        val embedded = embeddedProducts(app)
        val declared = config.ios.embeddedTargets
        if (embedded.isEmpty() && declared.isEmpty())
            return verifyEntitlements(app, config.bundleId)
        require(embedded.size == declared.size) {
            "Expected ${declared.size} embedded products in ${app.name}, found ${embedded.size}"
        }
        val pending = config.provisioningTargets.associateBy { it.bundleId }.toMutableMap()
        val temp = createTempDirectory("signer-verification-")
        try {
            var expectedSigner = identity?.certificate
            for ((index, bundle) in (listOf(app) + embedded.keys).withIndex()) {
                val info =
                    parsePlist(
                        run(
                            "plutil",
                            "-convert",
                            "xml1",
                            "-o",
                            "-",
                            bundle.resolve("Info.plist").toString(),
                        )
                    )
                val id = info.string("CFBundleIdentifier")
                val target =
                    requireNotNull(pending.remove(id)) {
                        "Unexpected or duplicate provisioned bundle $id"
                    }
                require(bundle == app || embedded[bundle] == target.kind) {
                    "Unexpected bundle location for ${target.target} ($id)"
                }
                if (target.kind == EmbeddedKind.WATCH_APP) {
                    require(
                        info.values["WKCompanionAppBundleIdentifier"] ==
                            PlistString(config.bundleId)
                    ) {
                        "WKCompanionAppBundleIdentifier must identify ${config.bundleId} for $id"
                    }
                }
                require(
                    (index == 0) == (id == config.bundleId) &&
                        info.string("CFBundleShortVersionString") == build.version.value &&
                        info.string("CFBundleVersion") == build.number.value
                ) {
                    "Unexpected bundle identity or version/build for ${target.target} ($id)"
                }
                run("codesign", "--verify", "--strict", bundle.toString())
                verifyEntitlements(bundle, id)
                val prefix = temp.resolve("cert-$index-")
                run(
                    "codesign",
                    "-d",
                    "--extract-certificates=$prefix",
                    bundle.toString(),
                )
                val signer = digest(Path.of("${prefix}0").readBytes(), "SHA-1").uppercase()
                if (expectedSigner == null) expectedSigner = signer
                require(signer == expectedSigner) { "Unexpected signing certificate for $id" }
                val profile = bundle.resolve("embedded.mobileprovision")
                require(profile.isRegularFile()) { "Missing embedded provisioning profile for $id" }
                val decoded =
                    validateProfile(
                        parsePlist(run("security", "cms", "-D", "-i", profile.toString())),
                        config,
                        identityCertificates = setOf(signer),
                        target = target,
                    )
                require(
                    identity == null || decoded.uuid == identity.profiles(config).getValue(id)
                ) {
                    "Unexpected embedded provisioning profile for $id"
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
