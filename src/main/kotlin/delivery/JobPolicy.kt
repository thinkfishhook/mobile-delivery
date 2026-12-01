package delivery

import java.nio.file.Path
import kotlin.io.path.readText

private val callerPermissions =
    mapOf(
        "ci" to linkedMapOf("contents" to "write", "actions" to "write", "issues" to "write"),
        "deploy" to linkedMapOf("contents" to "write", "actions" to "read", "issues" to "write"),
        "delivery" to linkedMapOf("contents" to "read", "actions" to "write", "issues" to "write"),
        "maintenance" to
            linkedMapOf("contents" to "read", "actions" to "read", "issues" to "write"),
        "release" to linkedMapOf("contents" to "read", "actions" to "read", "issues" to "read"),
        "verify" to linkedMapOf("contents" to "read"),
        "select-xcode" to linkedMapOf("contents" to "read"),
        "rollout" to linkedMapOf("contents" to "read"),
    )

class JobPolicy(private val env: Map<String, String>) {
    fun validate(root: Path) {
        val file =
            requireNotNull(workflowFile(env["GITHUB_WORKFLOW_REF"])) {
                "jobPolicy requires GITHUB_WORKFLOW_REF naming the caller workflow file"
            }
        val jobName =
            requireNotNull(env["GITHUB_JOB"]?.takeIf { it.isNotBlank() }) {
                ".github/workflows/$file: jobPolicy requires GITHUB_JOB naming the caller job"
            }
        val caller = ".github/workflows/$file job $jobName"
        val mode = env["DELIVERY_VALIDATION_MODE"]
        val minimum =
            requireNotNull(callerPermissions[mode]) {
                "$caller: jobPolicy requires mode delivery, maintenance, release or rollout; found $mode"
            }
        val document = workflowDocument(root.resolve(".github/workflows/$file").readText())
        val job =
            requireNotNull((document["jobs"] as? Map<*, *>)?.get(jobName) as? Map<*, *>) {
                "$caller: caller job is missing; add jobs: { $jobName: { ... } }"
            }
        if (job["environment"] == null) {
            val repository = env["DELIVERY_ACTION_REPOSITORY"] ?: "thinkfishhook/mobile-delivery"
            for (step in workflowSteps(job)) {
                val uses = step["uses"]?.toString() ?: continue
                if (uses.startsWith("$repository/"))
                    validateRepositoryDelivery(
                        uses.removePrefix("$repository/").substringBefore('@'),
                        document,
                        job,
                        step,
                        env,
                    )
            }
        }
        if (mode in setOf("ci", "deploy")) validateSplitWorkflow(document, job, mode!!)
        val group = if (mode == "rollout") "ios-rollout" else "ios-delivery"
        val lock = "concurrency: { group: $group, queue: max, cancel-in-progress: false }"
        val concurrency = job["concurrency"] as? Map<*, *>
        require(
            mode in setOf("verify", "select-xcode") ||
                (concurrency?.get("group") == group &&
                    concurrency["queue"] == "max" &&
                    concurrency["cancel-in-progress"] == false)
        ) {
            "$caller: the delivery run lock is missing or unsafe. Add:\n    $lock"
        }
        val paste =
            "permissions: { ${minimum.entries.joinToString(", ") { "${it.key}: ${it.value}" }} }"
        val effective =
            if (job.containsKey("permissions")) job["permissions"] else document["permissions"]
        val levels = mapOf("none" to 0, "read" to 1, "write" to 2)
        val permissions =
            when (effective) {
                "read-all" -> minimum.keys.associateWith { "read" }
                "write-all" -> minimum.keys.associateWith { "write" }
                is Map<*, *> -> effective
                else -> emptyMap<Any?, Any?>()
            }
        require(
            minimum.all { (scope, level) ->
                (levels[permissions[scope]] ?: 0) >= levels.getValue(level)
            }
        ) {
            "$caller: required permissions are missing. Add:\n    $paste"
        }
        require(
            effective !in setOf("read-all", "write-all") &&
                permissions.none { (scope, level) ->
                    (levels[level] ?: 0) > (levels[minimum[scope]] ?: 0)
                }
        ) {
            "$caller: permissions are broader than this action needs. Use:\n    $paste"
        }
    }
}
