package delivery

import java.nio.file.Path

// Messages contain only secret names and owner repair commands, never decoder/provider output.
internal class CredentialProblem(val secret: String, description: String, fix: String) :
    IllegalArgumentException("$description\n${credentialRepair(fix)}")

// Actions exposes resolved values without telling the engine where each secret was stored.
private fun credentialRepair(fix: String): String {
    val environment = "--env $DELIVERY_ENVIRONMENT"
    val repositoryCommands =
        fix.lineSequence()
            .filter { environment in it }
            .map {
                it.replace(environment, "--repo OWNER/REPO")
            }
            .toList()
    if (repositoryCommands.isEmpty()) return fix
    return "$fix\nFor repository-scoped secrets, use:\n" + repositoryCommands.joinToString("\n")
}

internal fun missingSecret(name: String) =
    "GitHub secret $name is missing. Bind the named action input and set the secret with " +
        "gh secret set $name --repo OWNER/REPO (add --env $DELIVERY_ENVIRONMENT for environment secrets)."

internal fun reportCredentialProblem(
    problem: CredentialProblem,
    root: Path,
    config: DeliveryConfig,
    commands: Commands,
    env: Map<String, String>,
) {
    val repairErrors = publishCredentialProblem(problem, config, commands, env)
    writeRunSummary(
        root,
        env,
        RunSummary(
            "failed",
            "Delivery credential rejected",
            listOf(problem.message!!),
            repairErrors,
        ),
    )
}

// Shared annotation and owner-incident path, also used when Apple delivery already succeeded.
internal fun publishCredentialProblem(
    problem: CredentialProblem,
    config: DeliveryConfig,
    commands: Commands,
    env: Map<String, String>,
): List<String> {
    val message = problem.message!!
    annotate(Annotation("error", problem.secret, "mobile-delivery-owner"))
    annotate(Annotation("error", message))
    val repairErrors = mutableListOf<String>()
    try {
        val github = GitHub(env.getValue("GITHUB_REPOSITORY"), commands, env)
        github.ensureDeliveryLabels()
        GitHubIncidents(github, config.incidentMarker, workflowInputs(env)?.branch ?: "delivery")
            .sync(
                listOf(
                    SweepFinding(IncidentSubject.Credential(problem.secret), "blocked", message)
                ),
                env["GITHUB_SHA"].orEmpty(),
            ) {
                false
            }
    } catch (_: Exception) {
        repairErrors +=
            "Could not update the credential incident; repair the named secret and rerun."
    }
    return repairErrors
}

// Only successful use of these exact credentials is proof of recovery. An unrelated sweep
// must not close owner alerts for secrets it never exercised.
internal fun resolveCredentialIncidents(
    secrets: Set<String>,
    config: DeliveryConfig,
    commands: Commands,
    env: Map<String, String>,
) {
    secrets.forEach { annotate(Annotation("notice", it, "mobile-delivery-credential-used")) }
    if (env["GH_TOKEN"].isNullOrBlank() || env["GITHUB_REPOSITORY"].isNullOrBlank()) return
    try {
        val github = GitHub(env.getValue("GITHUB_REPOSITORY"), commands, env)
        GitHubIncidents(github, config.incidentMarker, workflowInputs(env)?.branch ?: "delivery")
            .sync(emptyList(), env["GITHUB_SHA"].orEmpty()) {
                it is IncidentSubject.Credential && it.secret in secrets
            }
    } catch (_: Exception) {
        annotate(
            Annotation(
                "warning",
                "Credential use succeeded, but its incident could not be closed; retry after restoring GitHub issue access.",
            )
        )
    }
}

internal fun safeTokenExpiration(value: String): String? = value.takeIf {
    Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}(?:[ T][0-9:]+(?:Z| UTC|[+-][0-9:]+)?)?").matches(it)
}

internal fun receiptCredentialProblem(
    error: GitHubApiError,
    expiration: String?,
): CredentialProblem? {
    val description =
        when {
            error.status == 401 ->
                "IOS_RECEIPT_TOKEN was rejected (expired or revoked)" +
                    (error.headers["github-authentication-token-expiration"]?.let(
                            ::safeTokenExpiration
                        ) ?: expiration)
                        ?.let { "; expired on $it" }
                        .orEmpty()
            error.status == 403 &&
                Regex(
                        "(?i)without.*workflows?.*(permission|scope)|without.*(permission|scope).*workflows?"
                    )
                    .containsMatchIn(error.apiMessage) ->
                "IOS_RECEIPT_TOKEN is missing the Workflows permission; it is needed to create tags on commits that change .github/workflows/"
            else -> return null
        }
    return CredentialProblem(
        "IOS_RECEIPT_TOKEN",
        "Receipts weren't written: $description",
        "Grant Contents and Workflows read/write on this repository, then run:\ngh secret set IOS_RECEIPT_TOKEN --env ios-delivery",
    )
}
