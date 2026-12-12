package delivery

import java.nio.file.Path
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Test

class LocalArchiveTest {
    private val uuid = "11111111-2222-4333-8444-555555555555"
    private val certificate
        get() = digest(syntheticCertificate, "SHA-1").uppercase()

    private val project =
        """{"objects":{
        "app":{"isa":"PBXNativeTarget","name":"iosApp","productType":"com.apple.product-type.application","buildConfigurationList":"configs"},
        "configs":{"buildConfigurations":["release"]},
        "release":{"name":"Release","buildSettings":{"CODE_SIGN_STYLE":"Automatic"}}
    }}"""
    private val info =
        """<plist><dict>
        <key>CFBundleIdentifier</key><string>${config.bundleId}</string>
        <key>CFBundleShortVersionString</key><string>26.11.01</string>
        <key>CFBundleVersion</key><string>1.1</string>
        <key>CFBundleExecutable</key><string>App</string></dict></plist>"""
    private val entitlements =
        """<plist><dict>
        <key>application-identifier</key><string>${config.teamId}.${config.bundleId}</string>
        <key>com.apple.developer.team-identifier</key><string>${config.teamId}</string>
        <key>get-task-allow</key><false/></dict></plist>"""
    private val profile
        get() =
            """<plist><dict>
        <key>UUID</key><string>$uuid</string>
        <key>TeamIdentifier</key><array><string>${config.teamId}</string></array>
        <key>Entitlements</key>${entitlements.substringAfter("<plist>").substringBefore("</plist>")}
        <key>ExpirationDate</key><date>2099-01-01T00:00:00Z</date>
        <key>DeveloperCertificates</key><array><data>$profileCertificateData</data></array>
        </dict></plist>"""

    private inner class Fixture(val directory: Path, val appConfig: DeliveryConfig = config) {
        val root = directory.resolve("repo").createDirectories()
        val home = directory.resolve("home").createDirectories()
        val output = directory.resolve("result")
        val profileFile =
            directory.resolve("app.mobileprovision").apply { writeText("CMS fixture") }
        val installed =
            home.resolve("Library/MobileDevice/Provisioning Profiles/$uuid.mobileprovision")
        val environment =
            buildEnvironment() - "GITHUB_ACTIONS" +
                mapOf(
                    "HOME" to home.toString(),
                    "ASC_PRIVATE_KEY" to "not-for-builds",
                    "GH_TOKEN" to "not-for-builds",
                )
        val native = RecordingCommands()
        var profileXml = profile
        var failAt: String? = null
        var identities = "1) $certificate \"Apple Distribution: fixture\""
        var ascVersion = config.asc
        var ciSigning = false
        val sha: String
        private val real = ProcessCommands()

        fun git(vararg args: String) = real.run(listOf("git", *args), cwd = root).trim()

        init {
            root.resolve(".github").createDirectories()
            root
                .resolve(DeliveryConfig.DEFAULT_PATH)
                .writeText(
                    json.encodeToString(appConfig.copy(appId = "", internalGroup = "")) + "\n"
                )
            root
                .resolve(config.ios.project)
                .createDirectories()
                .resolve("project.pbxproj")
                .writeText(project)
            git("init", "-b", "trunk")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.test")
            git("add", ".")
            git("commit", "-m", "fixture")
            sha = git("rev-parse", "HEAD")
            native.respond = { call -> respond(call) }
        }

        val args
            get() =
                arrayOf(
                    "archive-local",
                    "--sha",
                    sha,
                    "--profile",
                    profileFile.toString(),
                    "--identity",
                    certificate,
                    "--version",
                    "26.11.01",
                    "--build",
                    "1.1",
                    "--output",
                    output.toString(),
                )

        fun run(arguments: Array<String> = args, env: Map<String, String> = environment) =
            runTask(arguments, root, env, native)

        private fun respond(call: RecordingCommands.Call): CommandResult {
            val a = call.args
            if (a.first() == "git")
                return real.execute(
                    a,
                    call.cwd,
                    call.env,
                    call.input,
                    call.log,
                    call.timeoutSeconds,
                )
            assertFalse("ASC_PRIVATE_KEY" in call.env || "GH_TOKEN" in call.env)
            if (failAt != null && failAt in a) {
                call.log?.writeText("fixture failure")
                return CommandResult(1, "", "fixture failure")
            }
            val stdout =
                when {
                    a == listOf("uname", "-s") -> "Darwin"
                    a == listOf("asc", "--version") -> "$ascVersion (fixture)"
                    a == listOf("xcodebuild", "-version") ->
                        "Xcode ${config.xcode}\nBuild version fixture"
                    a.take(3) == listOf("security", "cms", "-D") -> profileXml
                    a == listOf("security", "find-identity", "-v", "-p", "codesigning") ->
                        identities
                    ciSigning && a.first() == "security" ->
                        when {
                            a.getOrNull(1) == "find-identity" -> identities
                            a.getOrNull(1) == "list-keychains" ->
                                "\"${home.resolve("login.keychain-db")}\""
                            else -> ""
                        }
                    a.take(3) == listOf("asc", "xcode", "archive") -> {
                        assertContentEquals(profileFile.readBytes(), installed.readBytes())
                        assertContains(
                            call.cwd!!
                                .resolve(config.ios.project)
                                .resolve("project.pbxproj")
                                .readText(),
                            certificate,
                        )
                        Path.of(a[a.indexOf("--archive-path") + 1])
                            .resolve("dSYMs")
                            .createDirectories()
                            .resolve("App.dSYM")
                            .writeText("symbols")
                        ""
                    }
                    a.take(3) == listOf("asc", "xcode", "export") -> {
                        ZipOutputStream(Path.of(a[a.indexOf("--ipa-path") + 1]).outputStream())
                            .use { zip ->
                                for ((name, bytes) in
                                    mapOf(
                                        "Info.plist" to info.toByteArray(),
                                        "App" to "release binary".toByteArray(),
                                    )) {
                                    zip.putNextEntry(ZipEntry("Payload/ExampleApp.app/$name"))
                                    zip.write(bytes)
                                    zip.closeEntry()
                                }
                            }
                        ""
                    }
                    a.take(3) == listOf("plutil", "-convert", "json") -> project
                    a.first() == "plutil" && a.last().endsWith("Info.plist") -> info
                    a.first() == "plutil" -> ""
                    a.take(3) == listOf("ditto", "-x", "-k") -> {
                        Path.of(a.last()).resolve("Payload/ExampleApp.app").createDirectories()
                        ""
                    }
                    a.take(3) == listOf("ditto", "-c", "-k") -> {
                        Path.of(a.last()).writeText("symbol archive")
                        ""
                    }
                    a.take(2) == listOf("codesign", "--verify") -> ""
                    a.take(2) == listOf("codesign", "-d") -> entitlements
                    else -> error("Unexpected side effect: $a")
                }
            return CommandResult(0, stdout, "")
        }
    }

    @Test
    fun `local archive uses existing identity and produces truthful non-delivery evidence without app ids`() =
        temp { directory ->
            val f = Fixture(directory)
            f.run()
            val evidence =
                json
                    .parseToJsonElement(f.output.resolve("local-archive.json").readText())
                    .jsonObject
            assertEquals("local-archive", evidence.string("kind"))
            assertEquals(f.sha, evidence.string("sha"))
            assertEquals(
                digest(f.root.resolve(DeliveryConfig.DEFAULT_PATH).readBytes()),
                evidence.string("configurationSha256"),
            )
            assertEquals(JsonPrimitive(false), evidence["deliveryEligible"])
            assertEquals("not-run", evidence.string("verification"))
            assertEquals(certificate, evidence.string("certificate"))
            assertTrue(evidence.getValue("ipa").jsonObject.string("sha256").length == 64)
            assertFails { json.decodeFromString<ArtifactManifest>(evidence.toString()) }
            assertFalse(f.output.resolve("manifest.json").exists())
            assertFalse(f.output.resolve("artifact.json").exists())
            assertFalse(f.installed.exists())
            assertEquals("", f.git("status", "--porcelain"))
            assertEquals(
                1,
                f.git("worktree", "list", "--porcelain").lineSequence().count {
                    it.startsWith("worktree ")
                },
            )
            assertEquals(
                listOf("cms", "find-identity"),
                f.native.calls.filter { it.args.first() == "security" }.map { it.args[1] },
            )
        }

    @Test
    fun `archive export and signature failures restore existing profiles and leave no success evidence`() {
        for (stage in listOf("archive", "export", "codesign")) for (previous in
            listOf(null, "existing profile bytes")) temp { directory ->
            val f = Fixture(directory)
            if (previous != null) {
                f.installed.parent.createDirectories()
                f.installed.writeText(previous)
            }
            f.failAt = stage
            assertFailsWith<CommandError> { f.run() }
            if (previous == null) assertFalse(f.installed.exists())
            else assertEquals(previous, f.installed.readText())
            assertFalse(f.output.resolve("local-archive.json").exists())
            assertEquals("", f.git("status", "--porcelain"))
            assertEquals(
                1,
                f.git("worktree", "list", "--porcelain").lineSequence().count {
                    it.startsWith("worktree ")
                },
            )
            assertFails { f.run() } // A retry cannot overwrite partial bytes from a failed run.
        }
    }

    @Test
    fun `invalid profile or unavailable selected identity stops before signing`() {
        for (failure in
            listOf(
                "team",
                "expiry",
                "development",
                "certificate",
                "uuid",
                "identity",
                "installed-link",
            )) temp { directory ->
            val f = Fixture(directory)
            when (failure) {
                "team" -> f.profileXml = profile.replace(config.teamId, "OTHERTEAM1")
                "expiry" -> f.profileXml = profile.replace("2099-01-01", "2000-01-01")
                "development" -> f.profileXml = profile.replace("<false/>", "<true/>")
                "certificate" -> f.profileXml = profile.replace(profileCertificateData, "AQID")
                "uuid" -> f.profileXml = profile.replace(uuid, "../../escape")
                "identity" -> f.identities = "0 valid identities found"
                "installed-link" -> {
                    f.installed.parent.createDirectories()
                    java.nio.file.Files.createSymbolicLink(f.installed, f.profileFile)
                }
            }
            val error = assertFails { f.run() }
            if (failure in setOf("team", "expiry", "development")) {
                assertContains(error.message!!, "--profile")
                assertFalse(error.message!!.contains("gh secret"))
                assertFalse(error.message!!.contains("IOS_PROFILE_BASE64"))
            }
            assertFalse(f.native.calls.any { it.args.take(2) == listOf("asc", "xcode") })
            assertFalse(f.output.resolve("local-archive.json").exists())
            assertEquals("CMS fixture", f.profileFile.readText())
        }
    }

    @Test
    fun `local exception for blank Apple targets cannot weaken delivery validation`() =
        temp { directory ->
            val f = Fixture(directory)
            val failure = assertFails { DeliveryConfig.load(f.root, emptyMap()) }
            assertContains(failure.message!!, "app_id must not be blank")
            assertContains(failure.message!!, "internal_group must not be blank")
            val text =
                f.root.resolve(DeliveryConfig.DEFAULT_PATH).readText().replace(config.teamId, "")
            f.root.resolve(DeliveryConfig.DEFAULT_PATH).writeText(text)
            f.git("add", ".")
            f.git("commit", "-m", "bad team")
            val args = f.args.toMutableList()
            args[2] = f.git("rev-parse", "HEAD")
            assertContains(
                assertFails { f.run(args.toTypedArray()) }.message!!,
                "team_id must not be blank",
            )
            assertFalse(f.native.calls.any { it.args.first() == "security" })
        }

    @Test
    fun `local archive refuses dirty source wrong revision reused output and incompatible tools`() {
        for (failure in
            listOf(
                "dirty",
                "sha",
                "output",
                "asc",
                "actions",
                "identity",
                "inside",
                "reasonless-option",
            )) temp { directory ->
            val f = Fixture(directory)
            var args = f.args
            var env = f.environment
            when (failure) {
                "dirty" -> f.root.resolve("untracked.swift").writeText("changed")
                "sha" -> args[2] = "a".repeat(40)
                "output" -> f.output.createDirectory()
                "asc" -> f.ascVersion = "0.0.0"
                "actions" -> env = env + ("GITHUB_ACTIONS" to "true")
                "identity" -> args[6] = "ambiguous name"
                "inside" -> args[12] = f.root.resolve("output").toString()
                "reasonless-option" -> args += arrayOf("--upload", "true")
            }
            assertFails { f.run(args, env) }
            assertFalse(
                f.native.calls.any {
                    it.args.first() == "security" || it.args.take(2) == listOf("asc", "xcode")
                }
            )
        }
    }

    @Test
    fun `archive-local resolves named extension profile paths before running any archive`() =
        temp { directory ->
            val widget = ProvisionedTarget("Widget", "${config.bundleId}.Widget")
            val f =
                Fixture(
                    directory,
                    config.copy(ios = config.ios.copy(embeddedTargets = listOf(widget))),
                )
            val error = assertFails { f.run() }
            assertContains(error.message.orEmpty(), "Missing --extension-profile for Widget")
            val second = Fixture(directory.resolve("second"), f.appConfig)
            val widgetFile =
                directory.resolve("Widget.mobileprovision").apply {
                    writeText("Widget CMS fixture")
                }
            val widgetUuid = "22222222-2222-4333-8444-555555555555"
            val original = second.native.respond!!
            second.native.respond = { call ->
                if (
                    "cms" in call.args &&
                        Path.of(call.args.last()).readText() == widgetFile.readText()
                ) {
                    CommandResult(
                        0,
                        profile.replace(config.bundleId, widget.bundleId).replace(uuid, widgetUuid),
                        "",
                    )
                } else original(call)
            }
            // This fixture's project has no Widget target. Both valid inputs should reach the
            // overlay.
            val failure =
                assertFailsWith<ArtifactError> {
                    second.run(
                        second.args +
                            arrayOf("--extension-profile", "${widget.bundleId}=$widgetFile")
                    )
                }
            assertContains(failure.message.orEmpty(), "Widget app-extension target")
            assertFalse(second.installed.exists())
            assertFalse(second.installed.resolveSibling("$widgetUuid.mobileprovision").exists())
        }

    @Test
    fun `signed CI and manual preparations copy an ignored build file only from the frozen archive worktree`() =
        temp { directory ->
            val resourceName = "GoogleService-Info.plist"
            val destination = "App/Resources/$resourceName"
            val declaration =
                """[{"input":"SDK_PLIST","path":"$destination","encoding":"base64"}]"""
            val appConfig =
                DeliveryConfig.parse(
                    resource("delivery.json")
                        .replaceFirst(
                            "{",
                            """{"testflight_internal_only":true,"build_files":$declaration,""",
                        )
                )
            val f = Fixture(directory, appConfig)
            f.ciSigning = true
            f.root.resolve(".gitignore").writeText("$resourceName\n")
            f.git("add", ".gitignore")
            f.git("commit", "-m", "Ignore configured plist")
            val sha = f.git("rev-parse", "HEAD")
            val outer = f.root.resolve(destination)
            outer.parent.createDirectories()
            outer.writeText("outer checkout only")
            val plist =
                """<plist version="1.0"><dict><key>PROJECT_ID</key><string>synthetic-project</string></dict></plist>"""
            val encoded = Base64.getEncoder().encodeToString(plist.toByteArray())
            val env =
                buildEnvironment(f.environment) +
                    mapOf(
                        "IOS_DISTRIBUTION_P12_BASE64" to
                            Base64.getEncoder().encodeToString(syntheticP12),
                        "IOS_DISTRIBUTION_P12_PASSWORD" to p12Password,
                        "IOS_PROFILE_BASE64" to
                            Base64.getEncoder().encodeToString(f.profileFile.readBytes()),
                        "DELIVERY_BUILD_FILES" to """{"SDK_PLIST":"$encoded"}""",
                    )
            val original = f.native.respond!!
            var versionedInfo = info
            var verifications = 0
            var copies = 0
            val archiveLogs = mutableListOf<Path>()
            f.native.respond = { call ->
                val args = call.args
                val archiveIndex = args.indexOf("--archive-path")
                val archivedFile =
                    if (archiveIndex < 0) null
                    else
                        Path.of(args[archiveIndex + 1])
                            .resolve("Products/Applications/ExampleApp.app/$resourceName")
                when {
                    args.take(3) == listOf("asc", "xcode", "archive") -> {
                        val source = call.cwd!!
                        // A runner has nobody to approve a changed SwiftLint plugin or macro.
                        assertTrue("--xcodebuild-flag=-skipPackagePluginValidation" in args)
                        assertTrue("--xcodebuild-flag=-skipMacroValidation" in args)
                        assertNotEquals(f.root, source)
                        assertEquals(
                            sha,
                            ProcessCommands()
                                .run(listOf("git", "rev-parse", "HEAD"), cwd = source)
                                .trim(),
                        )
                        val staged = source.resolve(destination)
                        assertEquals(plist, staged.readText())
                        assertEquals(
                            "rw-------",
                            java.nio.file.attribute.PosixFilePermissions.toString(
                                staged.getPosixFilePermissions()
                            ),
                        )
                        assertFalse(
                            call.env.keys.any {
                                it == "DELIVERY_BUILD_FILES" || it.startsWith("IOS_")
                            }
                        )
                        // A private temporary log, outside every retained directory.
                        val log = call.log!!
                        assertFalse(log.startsWith(f.root) || log.startsWith(source))
                        assertEquals(
                            "rw-------",
                            java.nio.file.attribute.PosixFilePermissions.toString(
                                log.getPosixFilePermissions()
                            ),
                        )
                        archiveLogs.add(log)
                        // Model Xcode's Copy Bundle Resources phase.
                        archivedFile!!.parent.createDirectories()
                        staged.copyTo(archivedFile)
                        copies++
                        original(call)
                    }
                    args.take(3) == listOf("asc", "xcode", "export") -> {
                        val options =
                            json
                                .parseToJsonElement(
                                    Path.of(args[args.indexOf("--export-options") + 1]).readText()
                                )
                                .jsonObject
                        assertEquals(JsonPrimitive(true), options["testFlightInternalTestingOnly"])
                        assertEquals(JsonPrimitive("app-store-connect"), options["method"])
                        assertEquals(
                            JsonPrimitive(uuid),
                            options.getValue("provisioningProfiles").jsonObject[appConfig.bundleId],
                        )
                        val ipa = Path.of(args[args.indexOf("--ipa-path") + 1])
                        ZipOutputStream(ipa.outputStream()).use { zip ->
                            for ((name, bytes) in
                                mapOf(
                                    "Info.plist" to versionedInfo.toByteArray(),
                                    "App" to byteArrayOf(1),
                                    resourceName to archivedFile!!.readBytes(),
                                )) {
                                zip.putNextEntry(ZipEntry("Payload/ExampleApp.app/$name"))
                                zip.write(bytes)
                                zip.closeEntry()
                            }
                        }
                        CommandResult(0, "", "")
                    }
                    args.first() == "plutil" && args.last().endsWith("Info.plist") ->
                        CommandResult(0, versionedInfo, "")
                    else -> original(call)
                }
            }
            val builds =
                object : BuildOperations {
                    override fun checkEnvironment() = Unit

                    override fun verify(source: Path, output: Path) {
                        verifications++
                        assertFalse(source.resolve(destination).exists())
                    }

                    override fun archive(source: Path, output: Path, build: Build): Path {
                        versionedInfo =
                            info
                                .replace("26.11.01", build.version.value)
                                .replace(">1.1<", ">${build.number.value}<")
                        return Signing(appConfig, f.native, env)
                            .archive(source, output, build)
                            .also { assertFalse(source.resolve(destination).exists()) }
                    }
                }
            val store = MemoryReservations()
            val service =
                SplitDelivery(
                    appConfig,
                    FakeApple(),
                    GitSource(f.root, appConfig, f.native, "trunk"),
                    builds,
                    PreparationReservations(store) { emptySet() },
                    store,
                    { _, _ -> error("unexpected recovery") },
                    clock,
                )
            for ((index, origin) in
                listOf(PackageOrigin.CI_VERIFIED, PackageOrigin.MANUAL).withIndex()) {
                val request =
                    preparationRequest(sha = sha, origin = origin, run = (100 + index).toString())
                if (origin == PackageOrigin.CI_VERIFIED) service.verify(request, f.root)
                val result = service.prepare(request, f.root)
                val manifest = result.record.manifest!!
                assertTrue(manifest.testFlightInternalOnly)
                assertEquals(
                    manifest,
                    json.decodeFromString<ArtifactManifest>(
                        result.directory.resolve("manifest.json").readText()
                    ),
                )
                assertEquals(sha, manifest.sha)
                ZipFile(result.directory.resolve(manifest.ipa.name).toFile()).use { zip ->
                    assertEquals(
                        plist,
                        zip.getInputStream(zip.getEntry("Payload/ExampleApp.app/$resourceName"))
                            .reader()
                            .readText(),
                    )
                }
            }
            assertEquals(1, verifications)
            assertEquals(2, copies)
            assertEquals(2, archiveLogs.size)
            assertTrue(archiveLogs.none { it.exists() }, "archive logs removed")
            assertEquals("outer checkout only", outer.readText())
        }

    @Test
    fun `CI archive still produces its original delivery manifest through shared native path`() =
        temp { directory ->
            val f = Fixture(directory)
            f.ciSigning = true
            f.output.createDirectory()
            val env =
                buildEnvironment(f.environment) +
                    mapOf(
                        "IOS_DISTRIBUTION_P12_BASE64" to
                            java.util.Base64.getEncoder().encodeToString(syntheticP12),
                        "IOS_DISTRIBUTION_P12_PASSWORD" to p12Password,
                        "IOS_PROFILE_BASE64" to
                            java.util.Base64.getEncoder().encodeToString(f.profileFile.readBytes()),
                    )
            val build =
                Build(
                    f.sha,
                    MarketingVersion("26.11.01"),
                    BuildNumber("1.1"),
                    "https://github.com/example/app/actions/runs/123",
                )
            val ipa = Signing(config, f.native, env).archive(f.root, f.output, build)
            assertTrue(ipa.exists())
            val manifest =
                json.decodeFromString<ArtifactManifest>(
                    f.output.resolve("manifest.json").readText()
                )
            assertFalse(manifest.testFlightInternalOnly)
            assertFalse(
                "testFlightInternalTestingOnly" in
                    json
                        .parseToJsonElement(f.output.resolve("ExportOptions.plist").readText())
                        .jsonObject
            )
            assertEquals(build.workflow, manifest.workflow)
            assertEquals(build.sha, manifest.sha)
            assertEquals(build.ipaSha256, manifest.ipa.sha256)
            assertNotNull(manifest.symbols)
            assertFalse(f.output.resolve("local-archive.json").exists())
            assertFalse(f.installed.exists())
            assertEquals(
                project,
                f.root.resolve(config.ios.project).resolve("project.pbxproj").readText(),
            )
        }
}
