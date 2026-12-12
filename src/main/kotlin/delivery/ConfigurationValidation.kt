package delivery

import java.time.ZoneId
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.json.*

// Walk the serialization schema so the validator and the model cannot disagree on keys.
internal fun configurationProblems(text: String, archiveOnly: Boolean = false): List<String> {
    val document =
        try {
            json.parseToJsonElement(text)
        } catch (_: Exception) {
            return listOf("invalid JSON")
        }
    val problems = mutableListOf<String>()
    validateShape(
        document,
        DeliveryConfig.serializer().descriptor,
        "",
        problems,
        if (archiveOnly) setOf("app_id", "internal_group") else emptySet(),
    )
    val root = document as? JsonObject ?: return problems
    fun value(path: String): JsonElement? =
        path.split('.').fold(root as JsonElement?) { node, key ->
            (node as? JsonObject)?.get(key)
        }
    fun string(path: String) = (value(path) as? JsonPrimitive)?.takeIf { it.isString }?.content
    string("timezone")?.let {
        if (runCatching { ZoneId.of(it) }.isFailure) problems += "timezone is invalid"
    }
    string("incident_marker")?.let {
        if (!Regex("[a-z0-9-]+").matches(it))
            problems += "incident_marker may use only lowercase letters, digits and dashes"
    }
    (value("verification") as? JsonObject)?.let { problems += verificationProblems(it) }
    problems += repositoryPathProblems(value("release_notes.directory"), "release_notes.directory")
    return problems
}

// Legacy flat verification is one commit stage; explicit stages replace it entirely.
private fun verificationProblems(verification: JsonObject): List<String> {
    val stages = verification["stages"]?.takeIf { it != JsonNull }
    if (stages == null)
        return listOf("commands", "test_reports")
            .filter { it !in verification }
            .map { "verification.$it is missing" } + stageProblems(verification, "verification")
    val problems = mutableListOf<String>()
    if (listOf("commands", "test_reports", "evidence").any { it in verification })
        problems += STAGES_REPLACE_LEGACY
    val reports = mutableMapOf<String, PipelineStage>()
    for (stage in PipelineStage.entries) {
        val checks = (stages as? JsonObject)?.get(stage.key) as? JsonObject ?: continue
        val path = "verification.stages.${stage.key}"
        problems += stageProblems(checks, path)
        (checks["test_reports"] as? JsonArray)?.forEachIndexed { index, entry ->
            val name = (entry as? JsonPrimitive)?.takeIf { it.isString }?.content
            val earlier = name?.let { reports.putIfAbsent(it, stage) }
            if (earlier != null)
                problems +=
                    "$path.test_reports[$index] is also a ${earlier.title.lowercase()} report; give each stage its own report path"
        }
    }
    return problems
}

private fun stageProblems(checks: JsonObject, path: String): List<String> = buildList {
    (checks["commands"] as? JsonArray)?.let { commands ->
        if (commands.isEmpty() || commands.any { (it as? JsonArray)?.isEmpty() == true })
            add("$path.commands needs at least one non-empty command")
    }
    (checks["test_reports"] as? JsonArray)?.let {
        if (it.isEmpty())
            add("$path.test_reports needs at least one report: delivery requires passing tests")
    }
    addAll(repositoryPathProblems(checks["test_reports"], "$path.test_reports"))
    addAll(repositoryPathProblems(checks["evidence"], "$path.evidence"))
    addAll(repositoryPathProblems(checks["xcodebuild_wrappers"], "$path.xcodebuild_wrappers"))
    val commands =
        (checks["commands"] as? JsonArray).orEmpty().map { command ->
            (command as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.takeIf { it.isString }?.content
            }
        }
    val wrappers =
        (checks["xcodebuild_wrappers"] as? JsonArray).orEmpty().map {
            (it as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
    wrappers.forEachIndexed { index, wrapper ->
        if (
            wrapper != null &&
                commands.none { command -> command.any { it.removePrefix("./") == wrapper } }
        )
            add(
                "$path.xcodebuild_wrappers[$index] $wrapper is not run by any of the stage's commands"
            )
    }
    if (
        (checks["quarantine"] as? JsonArray).orEmpty().isNotEmpty() &&
            commands.none { passesToXcodebuild(it, wrappers.filterNotNull()) }
    )
        add(
            "$path.quarantine skips tests only in xcodebuild commands; list each script that passes its arguments on to xcodebuild in $path.xcodebuild_wrappers"
        )
    val seen = mutableSetOf<String>()
    (checks["quarantine"] as? JsonArray)?.forEachIndexed { index, entry ->
        val item = entry as? JsonObject ?: return@forEachIndexed
        val test = (item["test"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val reason = (item["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (test != null && !Regex("[^/\\s]+/[^/\\s]+(/[^/\\s]+)?").matches(test))
            add("$path.quarantine[$index].test must name Target/Class or Target/Class/method")
        else if (test != null && !seen.add(test)) add("$path.quarantine[$index] repeats $test")
        if (reason != null && reason.isBlank())
            add("$path.quarantine[$index].reason must say why the test is quarantined")
    }
}

private fun repositoryPathProblems(node: JsonElement?, path: String): List<String> {
    val paths = if (node is JsonArray) node.toList() else listOfNotNull(node)
    return paths.mapIndexedNotNull { index, entry ->
        val name = (entry as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (name != null && (name.isBlank() || name.startsWith('/') || ".." in name.split('/')))
            "$path${if (node is JsonArray) "[$index]" else ""} must be a path inside the repository"
        else null
    }
}

private fun validateShape(
    value: JsonElement,
    schema: SerialDescriptor,
    path: String,
    problems: MutableList<String>,
    allowedBlank: Set<String> = emptySet(),
) {
    if (value == JsonNull && schema.isNullable) return
    when (schema.kind) {
        StructureKind.CLASS -> {
            if (value !is JsonObject) {
                problems += "${path.ifEmpty { "configuration" }} must be an object"
                return
            }
            val names = (0 until schema.elementsCount).map(schema::getElementName)
            (value.keys - names.toSet()).forEach {
                problems +=
                    if (path.isEmpty() && it == "branch")
                        "branch is no longer supported; delete it and set branch in the caller's with: inputs"
                    else "${joinKey(path, it)} is unknown"
            }
            names.forEachIndexed { index, name ->
                val key = joinKey(path, name)
                val child = value[name]
                if (child == null) {
                    if (!schema.isElementOptional(index)) {
                        val childSchema = schema.getElementDescriptor(index)
                        if (childSchema.kind == StructureKind.CLASS)
                            validateShape(
                                JsonObject(emptyMap()),
                                childSchema,
                                key,
                                problems,
                                allowedBlank,
                            )
                        else problems += "$key is missing"
                    }
                } else
                    validateShape(
                        child,
                        schema.getElementDescriptor(index),
                        key,
                        problems,
                        allowedBlank,
                    )
            }
        }
        StructureKind.LIST -> {
            if (value !is JsonArray) problems += "$path must be an array"
            else
                value.forEachIndexed { index, child ->
                    validateShape(
                        child,
                        schema.getElementDescriptor(0),
                        "$path[$index]",
                        problems,
                        allowedBlank,
                    )
                }
        }
        SerialKind.ENUM -> {
            val options = (0 until schema.elementsCount).map(schema::getElementName)
            if (value !is JsonPrimitive || !value.isString || value.content !in options)
                problems += "$path must be one of ${options.joinToString(", ")}"
        }
        PrimitiveKind.BOOLEAN -> {
            if (value !is JsonPrimitive || value.isString || value.booleanOrNull == null)
                problems += "$path must be a boolean"
        }
        PrimitiveKind.STRING -> {
            if (value !is JsonPrimitive || !value.isString) problems += "$path must be a string"
            else if (value.content.isBlank() && path !in allowedBlank)
                problems += "$path must not be blank"
        }
        else -> Unit
    }
}

private fun joinKey(parent: String, key: String) = if (parent.isEmpty()) key else "$parent.$key"

internal fun requireConfiguration(problems: List<String>, location: String) {
    require(problems.isEmpty()) {
        problems.joinToString("\n", "Configuration problems:\n") { "$location: $it" }
    }
}
