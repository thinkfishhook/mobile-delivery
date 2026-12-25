package delivery

import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

class ProfileDiscoveryTest {
    private val sources =
        mapOf("ASC_KEY_ID" to "id", "ASC_ISSUER_ID" to "issuer", "ASC_PRIVATE_KEY" to "sensitive")
    private val credentials =
        sources +
            mapOf(
                "IOS_DISTRIBUTION_P12_BASE64" to Base64.getEncoder().encodeToString(syntheticP12),
                "IOS_DISTRIBUTION_P12_PASSWORD" to p12Password,
            )

    private fun profile(text: String, type: String = "IOS_APP_STORE", state: String = "ACTIVE") =
        buildJsonObject {
            putJsonObject("attributes") {
                put("profileType", type)
                put("profileState", state)
                put("profileContent", Base64.getEncoder().encodeToString(text.toByteArray()))
            }
        }

    private fun commandsFor(app: DeliveryConfig = config, rows: (Int) -> List<JsonObject>) =
        RecordingCommands().apply {
            respond = { call ->
                val args = call.args
                val result =
                    when (args.take(3)) {
                        listOf("asc", "bundle-ids", "list") -> {
                            buildJsonObject {
                                putJsonArray("data") {
                                    app.provisioningTargets.forEachIndexed { index, target ->
                                        addJsonObject {
                                            put("id", "B$index")
                                            putJsonObject("attributes") {
                                                put("identifier", target.bundleId)
                                            }
                                        }
                                    }
                                    addJsonObject {
                                        put("id", "unrelated")
                                        putJsonObject("attributes") {
                                            put("identifier", app.bundleId + ".extra")
                                        }
                                    }
                                }
                            }
                                .toString()
                        }
                        listOf("asc", "bundle-ids", "profiles") -> {
                            assertEquals("list", args[3])
                            val index = args[args.indexOf("--id") + 1].removePrefix("B").toInt()
                            buildJsonObject { put("data", JsonArray(rows(index))) }.toString()
                        }
                        listOf("security", "cms", "-D") -> Path.of(args.last()).readText()
                        else -> error("Unexpected command")
                    }
                CommandResult(0, result, "")
            }
        }

    @Test
    fun `package and signing discover each product by exact ID using only the team key`() =
        temp { home ->
            val app =
                DeliveryConfig.parse(
                    resource("delivery.json")
                        .replace(
                            "\"ios\": {",
                            """ "ios": {"embedded_targets":[
            {"target":"Widget","bundle_id":"com.example.app.widget"},
            {"target":"Watch","bundle_id":"com.example.app.watch","kind":"watch_app"},
            {"target":"Face","bundle_id":"com.example.app.watch.face","kind":"watch_extension"}],""",
                        )
                )
            val env = credentials + mapOf("HOME" to home.toString(), "GH_TOKEN" to "job")
            assertTrue(missingCredentials(DeliveryJob.PACKAGE, app, env).isEmpty())
            val commands =
                commandsFor(app) { i ->
                    val text =
                        neutralProfileXml
                            .replace(config.bundleId, app.provisioningTargets[i].bundleId)
                            .replace("fixture-profile", "uuid-$i")
                    listOf(
                        profile(text, state = "INVALID"),
                        profile(text, type = "IOS_APP_DEVELOPMENT"),
                        profile(text),
                    )
                }
            val inputs = SigningInputs.read(app, commands, env, home)
            assertEquals("uuid-0", inputs.provisioningProfile.uuid)
            assertEquals(
                listOf("uuid-1", "uuid-2", "uuid-3"),
                inputs.embedded.values.map { it.decoded.uuid },
            )
            assertEquals(5, commands.calls.count { it.args.first() == "asc" })
            assertEquals(4, commands.calls.count { it.args.first() == "security" })
            for (call in commands.calls) {
                assertNull(call.log)
                assertNull(call.env["GH_TOKEN"])
                assertTrue(call.env.keys.none { it.startsWith("IOS_") })
                if (call.args.first() == "asc") {
                    assertTrue("--paginate" in call.args)
                    assertEquals("true", call.env["ASC_STRICT_AUTH"])
                    assertEquals("sensitive", call.env["ASC_PRIVATE_KEY"])
                } else assertNull(call.env["ASC_PRIVATE_KEY"])
            }
        }

    @Test
    fun `discovery confirms the team key and identity without clearing explicit profile incidents`() =
        temp { home ->
            val app =
                DeliveryConfig.parse(
                    resource("delivery.json")
                        .replace(
                            "\"ios\": {",
                            """ "ios": {"embedded_targets":[{"target":"Widget","bundle_id":"com.example.app.widget"}],""",
                        )
                )
            val commands =
                commandsFor(app) { i ->
                    listOf(
                        profile(
                            neutralProfileXml
                                .replace(config.bundleId, app.provisioningTargets[i].bundleId)
                                .replace("fixture-profile", "uuid-$i")
                        )
                    )
                }
            val resolve = commands.respond!!
            commands.respond = { call ->
                when {
                    call.args.first() != "security" || call.args[1] == "cms" -> resolve(call)
                    call.args[1] == "find-identity" ->
                        CommandResult(
                            0,
                            "1) ${digest(syntheticCertificate, "SHA-1").uppercase()} \"Apple Distribution: fixture\"",
                            "",
                        )
                    else -> CommandResult(0, "", "")
                }
            }
            val (output, failure) =
                captured {
                    Signing(app, commands, credentials + ("HOME" to home.toString()))
                        .withIdentity {}
                }
            assertNull(failure)
            val prefix = "::notice title=mobile-delivery-credential-used::"
            val reported =
                output
                    .lineSequence()
                    .filter { it.startsWith(prefix) }
                    .map { it.removePrefix(prefix) }
                    .toSet()
            assertEquals(identitySecrets + "ASC_PRIVATE_KEY", reported)
        }

    @Test
    fun `ambiguous missing malformed and mismatched profiles fail closed before keychain changes`() =
        temp { home ->
            val good = profile(neutralProfileXml)
            val bad =
                invalidProfileFixtures().map { profile(it.first) } +
                    profile(
                        neutralProfileXml.replace(
                            "</dict></plist>",
                            "<key>IsXcodeManaged</key><true/></dict></plist>",
                        )
                    )
            val candidates =
                listOf(
                    emptyList(),
                    bad,
                    listOf(
                        good,
                        profile(neutralProfileXml.replace("fixture-profile", "other-profile")),
                    ),
                    listOf(
                        buildJsonObject {
                            put(
                                "attributes",
                                buildJsonObject {
                                    put("profileType", "IOS_APP_STORE")
                                    put("profileState", "ACTIVE")
                                    put("profileContent", "invalid-sensitive!")
                                },
                            )
                        }
                    ),
                )
            for (rows in candidates) {
                val commands = commandsFor { rows }
                val failure =
                    assertFailsWith<OwnerAction> {
                        SigningInputs.read(config, commands, credentials, home)
                    }
                assertContains(failure.message.orEmpty(), config.bundleId)
                assertFalse("sensitive" in failure.message.orEmpty())
                assertTrue(
                    commands.calls.none { it.args.first() == "security" && it.args[1] != "cms" }
                )
            }
            val selected = SigningInputs.read(config, commandsFor { bad + good }, credentials, home)
            assertEquals("fixture-profile", selected.provisioningProfile.uuid)
        }

    @Test
    fun `pinned discovery refuses ambiguous input sources and a denied team key has a safe repair`() =
        temp { home ->
            val app =
                DeliveryConfig.parse(
                    resource("delivery.json")
                        .replace("\"ios\": {", """ "ios":{"profile_source":"discover",""")
                )
            val commands = RecordingCommands()
            assertFailsWith<OwnerAction> {
                SigningInputs.read(
                    app,
                    commands,
                    credentials + ("IOS_PROFILE_BASE64" to "AQID"),
                    home,
                )
            }
            assertTrue(commands.calls.isEmpty())
            commands.responses.add(CommandResult(1, "sensitive profile", "HTTP 403"))
            val failure =
                assertFailsWith<OwnerAction> {
                    SigningInputs.read(app, commands, credentials, home)
                }
            assertContains(failure.message.orEmpty(), "read access")
            assertFalse("sensitive" in failure.message.orEmpty())
            assertEquals(1, commands.calls.size)
        }

    @Test
    fun `the check signing diagnostic enables apple credentials only for discovery`() =
        temp { root ->
            root
                .resolve(".github")
                .createDirectories()
                .resolve("delivery.json")
                .writeText(resource("delivery.json"))
            val output = root.resolve("output")
            for (explicit in listOf(true, false)) {
                val names = if (explicit) signingSecrets else identitySecrets + appleSecrets
                val env =
                    mapOf(
                        "GITHUB_OUTPUT" to output.toString(),
                        "DELIVERY_OPERATION" to "verify-signing",
                        "DELIVERY_VALIDATION_MODE" to "reconcile",
                        "DELIVERY_INPUTS" to """{"branch":"main","operation":"verify-signing"}""",
                        "DELIVERY_SECRET_PRESENCE" to
                            JsonObject(names.associateWith { JsonPrimitive(true) }).toString(),
                    )
                output.writeText("")
                runTask(arrayOf("validate"), root, env, RecordingCommands())
                assertEquals("discover=${!explicit}", output.readText().trim())
            }
        }

    @Test
    fun `explicit profiles still work offline and partial inputs never fall through to Apple`() =
        temp { home ->
            val explicit = credentials - sources.keys + ("IOS_PROFILE_BASE64" to "AQID")
            val commands = RecordingCommands().apply { response(neutralProfileXml) }
            SigningInputs.read(config, commands, explicit, home)
            assertEquals("security", commands.calls.single().args.first())
            assertFails {
                SigningInputs.read(
                    config,
                    commands,
                    credentials + (EMBEDDED_PROFILES to "{}"),
                    home,
                )
            }
            val pinned =
                DeliveryConfig.parse(
                    resource("delivery.json")
                        .replace("\"ios\": {", """ "ios":{"profile_source":"explicit",""")
                )
            assertContains(
                missingCredentials(DeliveryJob.PACKAGE, pinned, credentials),
                "`IOS_PROFILE_BASE64`",
            )
            assertFails { SigningInputs.read(pinned, commands, credentials, home) }
            assertEquals(1, commands.calls.size)
        }
}
