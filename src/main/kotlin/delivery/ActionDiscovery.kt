package delivery

import java.util.Base64
import kotlinx.serialization.json.*

internal fun actionWorkflowRoles(text: String, repository: String): Set<String> {
    val compositeRoles =
        mapOf(
            "ci" to "ci",
            "testflight-deploy" to "testflight-deploy",
            "testflight" to "testflight",
            "reconcile" to "reconcile",
            "app-store-release" to "app-store-release",
            "app-store-rollout" to "app-store-release",
        )
    val composite = Regex("${Regex.escape(repository)}/([a-z-]+)@[^\\s@]+")
    // The Common Workflow's Package job produces CI-verified packages, as the ci action does.
    val pipeline =
        Regex("${Regex.escape(repository)}/\\.github/workflows/common-workflow\\.ya?ml@[^\\s@]+")
    val jobs = yamlMapping(workflowDocument(text)["jobs"])
    return jobs.values
        .flatMap { value ->
            val job = yamlMapping(value)
            val called =
                listOfNotNull("ci".takeIf { pipeline.matches(job["uses"]?.toString().orEmpty()) })
            called +
                workflowSteps(job).mapNotNull { step ->
                    val uses = step["uses"]?.toString().orEmpty()
                    composite.matchEntire(uses)?.groupValues?.get(1)?.let(compositeRoles::get)
                }
        }
        .toSet()
}

internal fun GitHub.runUsesWorkflow(run: JsonObject, workflow: String): Boolean {
    val repository = env["DELIVERY_WORKFLOW_REPOSITORY"] ?: return false
    val file = workflowFile(run["path"]?.jsonPrimitive?.content) ?: return false
    val sha = run["head_sha"]?.jsonPrimitive?.content ?: return false
    if (!Regex("[a-f0-9]{40}").matches(sha)) return false
    val key = "$file@$sha"
    val roles =
        actionRoleCache.getOrPut(key) {
            val doc = api("contents/.github/workflows/$file?ref=$sha", missing = true)?.jsonObject
            if (doc == null) emptySet()
            else {
                require(doc["encoding"]?.jsonPrimitive?.content == "base64") {
                    "Unsupported workflow content encoding"
                }
                val text = Base64.getMimeDecoder().decode(doc.string("content")).decodeToString()
                actionWorkflowRoles(text, repository)
            }
        }
    return workflow in roles
}
