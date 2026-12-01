package delivery

internal fun jobCondition(job: Map<*, *>) =
    job["if"].toString().trim().removePrefix("\${{").removeSuffix("}}").trim()

internal fun repositoryDeployGuard(branch: String) =
    "(github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/$branch') || " +
        "(github.event.workflow_run.event == 'push' && github.event.workflow_run.conclusion == 'success')"

// Check the documented repository-secret caller before installing it. Workflow authors and
// everyone able to modify privileged refs are part of the repository's trust boundary.
internal fun validateRepositoryDelivery(
    action: String,
    document: Map<*, *>,
    job: Map<*, *>,
    step: Map<*, *>,
    env: Map<String, String>,
) {
    val allowed =
        when (action) {
            "ci" -> setOf("push")
            "testflight-deploy" -> setOf("workflow_dispatch", "workflow_run")
            "maintenance",
            "app-store-release" -> setOf("workflow_dispatch", "schedule")
            "app-store-rollout" -> setOf("workflow_dispatch")
            "testflight" -> setOf("workflow_dispatch", "push")
            else -> return
        }
    val triggers = yamlMapping(document["on"] ?: document[true])
    require(triggers.isNotEmpty() && triggers.keys.all { it in allowed }) {
        "Repository-scoped $action caller requires trusted delivery events: $allowed"
    }
    val branch = (step["with"] as? Map<*, *>)?.get("branch") as? String
    require(branch != null && Regex("[a-zA-Z0-9_./-]+").matches(branch)) {
        "Repository-scoped $action caller requires a literal trusted branch"
    }
    if (env["GITHUB_EVENT_NAME"] in setOf("workflow_dispatch", "schedule", "push")) {
        require(env["GITHUB_REF"] == "refs/heads/$branch") {
            "Repository-scoped $action requires the trusted branch $branch"
        }
    }
    for (event in listOf("push", "workflow_run").filter { it in triggers }) {
        val filter = yamlMapping(triggers[event])
        require(
            filter["branches"] == listOf(branch) &&
                "branches-ignore" !in filter &&
                "tags" !in filter &&
                "tags-ignore" !in filter
        ) {
            "Repository-scoped $action caller must filter $event to branches: [$branch]"
        }
        if (event == "workflow_run")
            require(
                filter["workflows"] == listOf("Continuous Integration") &&
                    filter["types"] == listOf("completed")
            ) {
                "Repository-scoped deployment requires the completed Continuous Integration workflow"
            }
    }
    if ("workflow_dispatch" in triggers || "schedule" in triggers) {
        val guard =
            if (action == "testflight-deploy") repositoryDeployGuard(branch)
            else "github.ref == 'refs/heads/$branch'"
        require(jobCondition(job) == guard) {
            "Repository-scoped $action job needs this trusted-ref guard: $guard"
        }
    }
    secretReferences(step["with"].toString())
}
