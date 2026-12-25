package delivery

import java.nio.file.Path
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

class EmbeddedSigningTest {
    private fun configuration(entries: String) =
        DeliveryConfig.parse(
            resource("delivery.json")
                .replace("\"ios\": {", "\"ios\": {\"embedded_targets\": [$entries],")
        )

    private val widget = """{"target":"Widget","bundle_id":"com.example.app.Widget"}"""
    private val watch =
        """{"target":"Watch","bundle_id":"com.example.app.watch","kind":"watch_app"}"""
    private val complication =
        """{"target":"Face","bundle_id":"com.example.app.watch.face","kind":"watch_extension"}"""

    @Test
    fun `watch extensions require a unique companion and keep their own bundle prefix`() {
        configuration(watch)
        configuration("$widget,$complication,$watch")
        for (invalid in
            listOf(
                complication,
                "$watch," + watch.replace("Watch", "Other").replace("app.watch", "app.other"),
                "$watch," + complication.replace("watch.face", "other.face"),
                watch.replace("app.watch", "other.watch"),
            )) {
            assertFailsWith<IllegalArgumentException> { configuration(invalid) }
        }
    }

    @Test
    fun `widget declaration accepts distinct targets and rejects duplicate names or bundle IDs`() {
        configuration(widget)
        for (duplicate in
            listOf(
                widget.replace("app.Widget", "app.Other"),
                widget.replace("\"Widget\"", "\"Other\""),
                widget.replace("\"Widget\"", "\"iosApp\""),
                widget.replace("app.Widget", "app"),
            )) {
            assertFailsWith<IllegalArgumentException> { configuration("$widget,$duplicate") }
        }
    }

    private val host = configuration(widget)
    private val extension = host.ios.embeddedTargets.single()
    private val signer = digest(syntheticCertificate, "SHA-1").uppercase()
    private val widgetXml =
        neutralProfileXml
            .replace(config.bundleId, extension.bundleId)
            .replace("fixture-profile", "widget-profile")
    private val identity =
        SigningIdentity("fixture-profile", signer, mapOf(extension.bundleId to "widget-profile"))

    private val companionHost by lazy { configuration("$widget,$watch,$complication") }
    private val companionIdentity =
        identity.copy(
            embeddedProfiles =
                identity.embeddedProfiles +
                    mapOf(
                        "com.example.app.watch" to "watch-profile",
                        "com.example.app.watch.face" to "face-profile",
                    )
        )

    private fun products(scenario: String) =
        if (scenario.startsWith("watch")) companionHost else host

    private fun signingIdentity(scenario: String) =
        if (scenario.startsWith("watch")) companionIdentity else identity

    private val build
        get() = Build("source", MarketingVersion("26.11.01"), BuildNumber("9.1"), "workflow")

    private fun environment(home: Path) =
        mapOf(
            "HOME" to home.toString(),
            "IOS_DISTRIBUTION_P12_BASE64" to Base64.getEncoder().encodeToString(syntheticP12),
            "IOS_DISTRIBUTION_P12_PASSWORD" to p12Password,
            "IOS_PROFILE_BASE64" to "AQID",
            EMBEDDED_PROFILES to """{"${extension.bundleId}":"BAUG"}""",
        )

    @Test
    fun `invalid extension inputs identify the target before touching the keychain`() =
        temp { home ->
            val env = environment(home)
            val cases =
                invalidProfileFixtures().map { (xml, _) ->
                    env to xml.replace(config.bundleId, extension.bundleId)
                } +
                    listOf(
                        (env - EMBEDDED_PROFILES) to widgetXml,
                        (env + (EMBEDDED_PROFILES to "invalid-secret")) to widgetXml,
                    )
            for ((inputs, widgetProfile) in cases) {
                val commands =
                    RecordingCommands().apply {
                        response(neutralProfileXml)
                        response(widgetProfile)
                    }
                val error =
                    assertFailsWith<CredentialProblem> {
                        Signing(host, commands, inputs).withIdentity { fail() }
                    }
                assertEquals(EMBEDDED_PROFILES, error.secret)
                assertContains(error.message!!, extension.target)
                assertContains(error.message!!, extension.bundleId)
                assertFalse("BAUG" in error.message!! || "invalid-secret" in error.message!!)
                assertTrue(commands.calls.all { it.args.take(2) == listOf("security", "cms") })
                assertTrue(commands.calls.none { Path.of(it.args.last()).exists() })
            }
        }

    @Test
    fun `valid profiles share an identity and both installations roll back after action failure`() =
        temp { home ->
            val directory =
                home.resolve("Library/MobileDevice/Provisioning Profiles").createDirectories()
            val widgetFile =
                directory.resolve("widget-profile.mobileprovision").apply { writeText("previous") }
            val hostFile = directory.resolve("fixture-profile.mobileprovision")
            val commands =
                RecordingCommands().apply {
                    respond = { call ->
                        val output =
                            when (call.args.getOrNull(1)) {
                                "cms" ->
                                    if (call.args.last().endsWith("app.mobileprovision"))
                                        neutralProfileXml
                                    else widgetXml
                                "find-identity" -> "1) $signer \"Apple Distribution: fixture\""
                                else -> ""
                            }
                        CommandResult(0, output, "")
                    }
                }
            for (failArchive in listOf(false, true)) {
                val action = { actual: SigningIdentity ->
                    assertEquals(identity, actual)
                    assertContentEquals(byteArrayOf(1, 2, 3), hostFile.readBytes())
                    assertContentEquals(byteArrayOf(4, 5, 6), widgetFile.readBytes())
                    if (failArchive) error("archive failed")
                }
                val signing = Signing(host, commands, environment(home))
                if (failArchive)
                    assertFailsWith<IllegalStateException> { signing.withIdentity(action = action) }
                else signing.withIdentity(action = action)
                assertFalse(hostFile.exists())
                assertEquals("previous", widgetFile.readText())
            }
        }

    private val legacyProject =
        """{"objects":{
        "app":{"isa":"PBXNativeTarget","name":"iosApp","productType":"com.apple.product-type.application","buildConfigurationList":"appConfigs"},
        "widget":{"isa":"PBXNativeTarget","name":"Widget","productType":"com.apple.product-type.app-extension","buildConfigurationList":"widgetConfigs"},
        "appConfigs":{"buildConfigurations":["appRelease"]},"widgetConfigs":{"buildConfigurations":["widgetRelease"]},
        "appRelease":{"name":"Release","buildSettings":{}},"widgetRelease":{"name":"Release","buildSettings":{"CURRENT_PROJECT_VERSION":"7"}}
    }}"""

    @Test
    fun `ordinary extensions keep their receipt format and a companion gets an application overlay in pbxproj`() {
        assertEquals(
            json.parseToJsonElement(widget),
            json.encodeToJsonElement(ProvisionedTarget.serializer(), extension),
        )
        val doc =
            json
                .parseToJsonElement(
                    legacyProject.replace("Widget", "Watch").replace("app-extension", "application")
                )
                .jsonObject
        val settings =
            appSigningProject(doc, configuration(watch), build, companionIdentity)
                .getValue("objects")
                .jsonObject
                .getValue("widgetRelease")
                .jsonObject
                .getValue("buildSettings")
                .jsonObject
        assertEquals("watch-profile", settings.string("PROVISIONING_PROFILE_SPECIFIER"))
    }

    @Test
    fun `both formats archive with separate profiles and export mapping and reject invalid products before sealing`() =
        temp { directory ->
            for ((index, scenario) in
                listOf(
                        "legacy",
                        "hierarchical",
                        "watch",
                        "watch-parent",
                        "watch-misplaced",
                        "watch-missing",
                        "watch-build",
                        "watch-profile",
                        "watch-wrong-type",
                        "undeclared-watch",
                        "archive-build",
                        "export-build",
                        "entitlements",
                        "signer",
                        "profile",
                        "missing",
                    )
                    .withIndex()) {
                val root = directory.resolve("case-$index").createDirectory()
                val output = root.resolve("output").createDirectory()
                val hierarchical = scenario == "hierarchical" || scenario.startsWith("watch")
                val host = products(scenario)
                val identity = signingIdentity(scenario)
                val project =
                    root
                        .resolve(host.ios.project)
                        .createDirectories()
                        .resolve(if (hierarchical) "project.xcproj" else "project.pbxproj")
                val original =
                    if (scenario.startsWith("watch")) {
                        val type =
                            if (scenario == "watch-wrong-type") "app-extension" else "application"
                        resource("signing/Example.xcodeproj/project.xcproj")
                            .replace(
                                """"targets": [""",
                                """"targets": [
                              {"name":"Watch","product-type":"$type"},
                              {"name":"Face","product-type":"app-extension"},""",
                            )
                    } else if (hierarchical) resource("signing/Example.xcodeproj/project.xcproj")
                    else legacyProject
                project.writeText(original)
                val commands =
                    RecordingCommands().apply {
                        respond = {
                            CommandResult(
                                0,
                                archiveCommand(it.args, project, output, hierarchical, scenario),
                                "",
                            )
                        }
                    }
                val signing =
                    Signing(
                        host.copy(testFlightInternalOnly = scenario == "hierarchical"),
                        commands,
                        emptyMap(),
                    )
                val delivery = build
                if (scenario in setOf("legacy", "hierarchical", "watch")) {
                    signing.archiveWithIdentity(root, output, delivery, identity)
                    assertNotNull(delivery.ipaSha256)
                    signing.verifyIpa(output.resolve("ExampleApp.ipa"), build)
                } else {
                    val failure = assertFails {
                        signing.archiveWithIdentity(root, output, delivery, identity)
                    }
                    assertContains(
                        failure.message.orEmpty(),
                        when (scenario) {
                            "archive-build",
                            "watch-build",
                            "export-build" -> "version/build"
                            "watch-wrong-type" -> "Watch application target"
                            "watch-parent" -> "WKCompanionAppBundleIdentifier"
                            "watch-misplaced" -> "location"
                            "entitlements" -> "signing entitlements"
                            "signer" -> "signing certificate"
                            "profile",
                            "watch-profile" -> "embedded provisioning profile"
                            else -> "embedded products"
                        },
                    )
                    assertNull(delivery.ipaSha256)
                    if (
                        scenario in
                            setOf(
                                "archive-build",
                                "watch-build",
                                "watch-parent",
                                "watch-wrong-type",
                            )
                    )
                        assertFalse(output.resolve("ExportOptions.plist").exists())
                }
                assertEquals(original, project.readText())
            }
        }

    private fun assertOverlay(project: Path, hierarchical: Boolean, scenario: String) {
        val host = products(scenario)
        val identity = signingIdentity(scenario)
        val doc = json.parseToJsonElement(project.readText()).jsonObject
        for ((i, target) in host.provisioningTargets.withIndex()) {
            val settings =
                if (hierarchical) {
                    val node =
                        doc.getValue("targets").jsonArray.single {
                            it.jsonObject.string("name") == target.target
                        }
                    node.jsonObject.getValue("build-settings").jsonObject
                } else {
                    val key = listOf("appRelease", "widgetRelease")[i]
                    doc.getValue("objects")
                        .jsonObject
                        .getValue(key)
                        .jsonObject
                        .getValue("buildSettings")
                        .jsonObject
                }
            val suffix = if (hierarchical) "[config=Release]" else ""
            assertEquals(
                identity.profiles(host).getValue(target.bundleId),
                settings.string("PROVISIONING_PROFILE_SPECIFIER$suffix"),
            )
            assertEquals("9.1", settings.string("CURRENT_PROJECT_VERSION$suffix"))
            assertEquals("26.11.01", settings.string("MARKETING_VERSION$suffix"))
        }
    }

    private fun writeBundle(bundle: Path, id: String, number: String, profile: String) {
        bundle.createDirectories()
        bundle.resolve("embedded.mobileprovision").writeText(profile)
        bundle
            .resolve("Info.plist")
            .writeText(
                """<plist><dict><key>CFBundleIdentifier</key><string>$id</string><key>CFBundleVersion</key><string>$number</string><key>CFBundleShortVersionString</key><string>26.11.01</string><key>CFBundleExecutable</key><string>App</string></dict></plist>"""
            )
        bundle.resolve("App").writeText("fixture executable")
    }

    private fun stage(app: Path, scenario: String, archive: Boolean) {
        writeBundle(app, host.bundleId, "9.1", neutralProfileXml)
        if (scenario == "missing" && !archive) return
        val wrongBuild = scenario == if (archive) "archive-build" else "export-build"
        val profile =
            if (!archive && scenario == "profile")
                widgetXml.replace("widget-profile", "other-profile")
            else widgetXml
        writeBundle(
            app.resolve("PlugIns/Widget.appex"),
            extension.bundleId,
            if (wrongBuild) "7" else "9.1",
            profile,
        )
        if (scenario.startsWith("watch") || scenario == "undeclared-watch") {
            val companion = app.resolve("Watch/Companion.app")
            val id = "com.example.app.watch"
            fun xml(bundle: String, uuid: String) =
                neutralProfileXml.replace(config.bundleId, bundle).replace("fixture-profile", uuid)
            writeBundle(companion, id, "9.1", xml(id, "watch-profile"))
            val plist = companion.resolve("Info.plist")
            val phone = if (scenario == "watch-parent") "wrong" else host.bundleId
            plist.writeText(
                plist
                    .readText()
                    .replace(
                        "</dict>",
                        "<key>WKCompanionAppBundleIdentifier</key><string>$phone</string></dict>",
                    )
            )
            if (!archive && scenario == "watch-missing") return
            val parent = if (!archive && scenario == "watch-misplaced") app else companion
            val number = if (archive && scenario == "watch-build") "7" else "9.1"
            val uuid =
                if (!archive && scenario == "watch-profile") "other-profile" else "face-profile"
            writeBundle(
                parent.resolve("PlugIns/Face.appex"),
                "$id.face",
                number,
                xml("$id.face", uuid),
            )
        }
    }

    private fun export(output: Path, scenario: String) {
        val options =
            json.parseToJsonElement(output.resolve("ExportOptions.plist").readText()).jsonObject
        assertEquals(
            if (scenario == "hierarchical") JsonPrimitive(true) else null,
            options["testFlightInternalTestingOnly"],
        )
        assertEquals(
            signingIdentity(scenario).profiles(products(scenario)),
            options.getValue("provisioningProfiles").jsonObject.mapValues {
                it.value.jsonPrimitive.content
            },
        )
        val staging = output.resolve("export")
        stage(staging.resolve("Payload/Host.app"), scenario, false)
        ZipOutputStream(output.resolve("ExampleApp.ipa").outputStream()).use { zip ->
            for (file in staging.walk().filter { it.isRegularFile() }) {
                zip.putNextEntry(ZipEntry(file.relativeTo(staging).invariantSeparatorsPathString))
                zip.write(file.readBytes())
                zip.closeEntry()
            }
        }
    }

    private fun archiveCommand(
        args: List<String>,
        project: Path,
        output: Path,
        hierarchical: Boolean,
        scenario: String,
    ): String {
        val bundle = Path.of(args.last())
        val isWidget = bundle.name.endsWith(".appex")
        val exported = ".xcarchive/" !in bundle.toString()
        when {
            args.take(3) == listOf("asc", "xcode", "archive") -> {
                assertOverlay(project, hierarchical, scenario)
                stage(
                    output.resolve("ExampleApp.xcarchive/Products/Applications/Host.app"),
                    scenario,
                    true,
                )
            }
            args.take(3) == listOf("asc", "xcode", "export") -> export(output, scenario)
            args.take(3) == listOf("ditto", "-x", "-k") ->
                ZipFile(output.resolve("ExampleApp.ipa").toFile()).use { zip ->
                    for (entry in zip.entries()) {
                        val file = bundle.resolve(entry.name)
                        file.parent.createDirectories()
                        file.writeBytes(zip.getInputStream(entry).readBytes())
                    }
                }
            args.take(3) == listOf("plutil", "-convert", "json") -> return project.readText()
            args.first() == "plutil" && bundle.name == "Info.plist" -> return bundle.readText()
            "--entitlements" in args -> {
                val id =
                    if (exported && isWidget && scenario == "entitlements") "wrong"
                    else
                        parsePlist(bundle.resolve("Info.plist").readText())
                            .string("CFBundleIdentifier")
                return """<plist><dict><key>application-identifier</key><string>${host.teamId}.$id</string><key>com.apple.developer.team-identifier</key><string>${host.teamId}</string></dict></plist>"""
            }
            args.any { it.startsWith("--extract-certificates=") } -> {
                val bytes =
                    if (exported && isWidget && scenario == "signer") byteArrayOf(0)
                    else syntheticCertificate
                Path.of(args[2].substringAfter('=') + "0").writeBytes(bytes)
            }
            "cms" in args -> return bundle.readText()
        }
        return ""
    }
}
