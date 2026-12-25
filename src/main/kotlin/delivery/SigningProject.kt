package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*

@OptIn(ExperimentalSerializationApi::class)
private val xcodeProjectJson = Json {
    allowTrailingComma = true
    allowComments = true
}

private fun signingSettings(
    config: DeliveryConfig,
    build: Build,
    identity: SigningIdentity,
    product: ProvisionedTarget,
) =
    mapOf(
        "CODE_SIGN_STYLE" to JsonPrimitive("Manual"),
        "CODE_SIGN_IDENTITY" to JsonPrimitive(identity.certificate),
        "DEVELOPMENT_TEAM" to JsonPrimitive(config.teamId),
        "PROVISIONING_PROFILE_SPECIFIER" to
            JsonPrimitive(identity.profiles(config).getValue(product.bundleId)),
        "MARKETING_VERSION" to JsonPrimitive(build.version.value),
        "CURRENT_PROJECT_VERSION" to JsonPrimitive(build.number.value),
    )

fun appSigningProject(
    document: JsonObject,
    config: DeliveryConfig,
    build: Build,
    identity: SigningIdentity,
): JsonObject {
    val objects = document.getValue("objects").jsonObject.toMutableMap()
    for (product in config.provisioningTargets) {
        val type = productType(config, product)
        val target =
            objects.values
                .map { it.jsonObject }
                .singleOrNull {
                    it["isa"] == JsonPrimitive("PBXNativeTarget") &&
                        it["name"] == JsonPrimitive(product.target) &&
                        it["productType"] == JsonPrimitive("com.apple.product-type.$type")
                } ?: throw ArtifactError("Expected one ${product.target} $type target")
        val configs =
            objects
                .getValue(target.string("buildConfigurationList"))
                .jsonObject
                .getValue("buildConfigurations")
                .jsonArray
        val key =
            configs
                .map { it.jsonPrimitive.content }
                .singleOrNull { objects.getValue(it).jsonObject.string("name") == "Release" }
                ?: throw ArtifactError("Expected one ${product.target} Release configuration")
        val release = objects.getValue(key).jsonObject
        val settings = release.getValue("buildSettings").jsonObject
        val overlay = signingSettings(config, build, identity, product)
        // A pre-existing SDK-qualified signing setting takes precedence on device.
        val updated =
            settings.mapValues { (key, value) -> overlay[key.substringBefore('[')] ?: value } +
                overlay
        objects[key] = JsonObject(release + ("buildSettings" to JsonObject(updated)))
    }
    return JsonObject(document + ("objects" to JsonObject(objects)))
}

private fun productType(config: DeliveryConfig, product: ProvisionedTarget) =
    if (product.bundleId == config.bundleId || product.kind == EmbeddedKind.WATCH_APP) "application"
    else "app-extension"

private fun hierarchicalSigningProject(
    text: String,
    config: DeliveryConfig,
    build: Build,
    identity: SigningIdentity,
): JsonObject {
    // Validate the structure we edit; preserve all unrelated project fields verbatim in the tree.
    val document =
        try {
            xcodeProjectJson.parseToJsonElement(text).jsonObject
        } catch (_: IllegalArgumentException) {
            throw ArtifactError("Unsupported project.xcproj: expected hierarchical Xcode JSON")
        }
    if (
        "objects" in document ||
            (document["required-capabilities"] ?: JsonArray(emptyList())) != JsonArray(emptyList())
    )
        throw ArtifactError("Unsupported project.xcproj structure or required capabilities")
    val configurations =
        document["configurations"] as? JsonArray
            ?: throw ArtifactError("Expected project.xcproj configurations")
    val names = configurations.map {
        val name = if (it is JsonObject) it["name"] else it
        (name as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
            ?: throw ArtifactError("Unsupported project.xcproj configuration")
    }
    if (
        names.count { it == "Release" } != 1 ||
            names.distinct().size != names.size ||
            names.any { it.isBlank() || it.any { char -> char in "[]*?=" } }
    )
        throw ArtifactError("Expected one app Release configuration without duplicate names")
    val targets =
        (document["targets"] as? JsonArray)?.map {
            it as? JsonObject ?: throw ArtifactError("Unsupported project.xcproj target")
        } ?: throw ArtifactError("Expected project.xcproj targets")
    val updated = targets.toMutableList()
    for (product in config.provisioningTargets) {
        val type = productType(config, product)
        val index =
            targets.indices.singleOrNull { targets[it]["name"] == JsonPrimitive(product.target) }
                ?: throw ArtifactError("Expected one ${product.target} $type target")
        val target = targets[index]
        val correctType =
            target["product-type"]?.let { it == JsonPrimitive(type) }
                ?: (target["full-product-type"] == JsonPrimitive("com.apple.product-type.$type"))
        if (!correctType) throw ArtifactError("Expected one ${product.target} $type target")
        updated[index] =
            overlayTarget(target, names, signingSettings(config, build, identity, product))
    }
    return JsonObject(document + ("targets" to JsonArray(updated)))
}

private fun overlayTarget(
    target: JsonObject,
    names: List<String>,
    overlay: Map<String, JsonPrimitive>,
): JsonObject {
    val settings =
        (target["build-settings"] ?: JsonObject(emptyMap())) as? JsonObject
            ?: throw ArtifactError("Expected project.xcproj target build-settings object")
    for (key in settings.keys) {
        val base = key.substringBefore('[')
        if (base !in overlay || key == base) continue
        // A more specific SDK/architecture/wildcard condition could defeat the overlay.
        if (names.none { key == "$base[config=$it]" })
            throw ArtifactError("Unsupported conditional signing/version setting: $key")
        if (base in settings && key != "$base[config=Release]")
            throw ArtifactError(
                "Ambiguous common and configuration-specific signing/version setting: $key"
            )
    }
    // Xcode 27.2 can let an unconditional value shadow its config-qualified counterpart.
    // Expand only the six managed keys across the declared configurations before replacing Release.
    val updatedSettings = settings.toMutableMap()
    for ((key, value) in overlay) {
        updatedSettings.remove(key)?.let { common ->
            names
                .filter { it != "Release" }
                .forEach { name ->
                    updatedSettings.putIfAbsent("$key[config=$name]", common)
                }
        }
        updatedSettings["$key[config=Release]"] = value
    }
    return JsonObject(target + ("build-settings" to JsonObject(updatedSettings)))
}

internal fun <T> withSigningProject(
    directory: Path,
    config: DeliveryConfig,
    build: Build,
    identity: SigningIdentity,
    run: (List<String>) -> String,
    action: () -> T,
): T {
    val files =
        listOf("project.pbxproj", "project.xcproj").map(directory::resolve).filter { it.exists() }
    if (files.size != 1 || !files.single().isRegularFile())
        throw ArtifactError("Expected exactly one project.pbxproj or project.xcproj in $directory")
    val project = files.single()
    val hierarchical = project.name == "project.xcproj"
    val original = project.readBytes()
    val overlay =
        if (hierarchical) {
            hierarchicalSigningProject(original.decodeToString(), config, build, identity)
        } else {
            val document =
                json
                    .parseToJsonElement(
                        run(listOf("plutil", "-convert", "json", "-o", "-", project.toString()))
                    )
                    .jsonObject
            appSigningProject(document, config, build, identity)
        }
    try {
        project.writeText(overlay.toString())
        if (!hierarchical) run(listOf("plutil", "-convert", "xml1", project.toString()))
        return action()
    } finally {
        project.writeBytes(original)
    }
}
