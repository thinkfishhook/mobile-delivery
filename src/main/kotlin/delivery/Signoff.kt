package delivery

import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import kotlin.io.path.*
import kotlinx.serialization.json.*

// The commit status context basecamp/gh-signoff also uses, so either tool's signoff counts.
internal const val SIGNOFF_CONTEXT = "signoff"

// Signoff is local CI: a developer runs the commit stage on the exact pushed commit and records
// the result as a commit status. A rebase makes new commits, which correctly have no signoff.
class Signoff(
    private val root: Path,
    private val commands: Commands,
    private val env: Map<String, String>,
    private val repository: String,
) {
    private val github = GitHub(repository, commands, env)

    fun exists(sha: String): Boolean =
        github
            .api("commits/$sha/status?per_page=100")
            ?.jsonObject
            ?.get("statuses")
            ?.jsonArray
            .orEmpty()
            .any {
                val status = it.jsonObject
                status["context"]?.jsonPrimitive?.content == SIGNOFF_CONTEXT &&
                    status["state"]?.jsonPrimitive?.content == "success"
            }

    // In Actions: pass when the commit is signed off, else the Commit stage must run for real.
    fun check(sha: String, output: Path?): Boolean {
        val found = exists(sha)
        val head = pullRequest(env)?.get("head")?.jsonObject
        val source = head?.get("repo")?.jsonObject?.get("full_name")?.jsonPrimitive?.contentOrNull
        require(found || head == null || source == repository) {
            "Pull request commit $sha comes from ${source ?: "a deleted repository"}; the Commit stage runs on app runners only for same-repository sources. A maintainer can review it and sign off locally."
        }
        output?.writeText("signed-off=$found\n", options = arrayOf(CREATE, APPEND))
        println(
            if (found)
                "$sha has a successful `$SIGNOFF_CONTEXT` status; the Commit stage passed locally."
            else "$sha has no successful `$SIGNOFF_CONTEXT` status; run the Commit stage."
        )
        env["GITHUB_STEP_SUMMARY"]?.let {
            Path.of(it)
                .writeText(
                    if (found)
                        "\n## Signoff: found\n\nCommit `${sha.take(12)}` has a successful `$SIGNOFF_CONTEXT` status, so the Commit stage passed locally on this exact commit.\n"
                    else
                        "\n## Signoff: none\n\nCommit `${sha.take(12)}` has no successful `$SIGNOFF_CONTEXT` status, so the Commit stage runs in Actions.\n",
                    options = arrayOf(CREATE, APPEND),
                )
        }
        return found
    }

    // Locally: run the commit stage on a clean snapshot of the pushed commit, then record it.
    fun signOff(sha: String, config: DeliveryConfig) {
        require(env["GITHUB_ACTIONS"] != "true") {
            "signoff records local CI on a developer's machine; Actions runs `mobile-delivery signoff check` and falls back to the Commit stage"
        }
        require(published(sha)) {
            "Push $sha to $repository before signing off; GitHub records statuses only for commits it has"
        }
        val changes =
            commands
                .run(
                    listOf("git", "status", "--porcelain"),
                    cwd = root,
                    env = buildEnvironment(env),
                )
                .trim()
        if (changes.isNotEmpty())
            println(
                "Uncommitted changes are not part of this signoff; the Commit stage runs on a clean snapshot of $sha."
            )
        StageRun(root, config, commands, env).run(PipelineStage.COMMIT, sha)
        github.api(
            "statuses/$sha",
            buildJsonObject {
                put("state", "success")
                put("context", SIGNOFF_CONTEXT)
                put("description", "Commit stage passed locally on this exact commit")
            },
        )
        println("Signed off $sha in $repository with a successful `$SIGNOFF_CONTEXT` status.")
    }

    private fun published(sha: String): Boolean =
        try {
            github.api("git/commits/$sha", missing = true) != null
        } catch (error: GitHubApiError) {
            if (error.status == 422) false else throw error
        }
}

// The repository to sign off in: explicit, the Actions repository, or the checkout's GitHub remote.
internal fun signoffRepository(
    requested: String?,
    root: Path,
    commands: Commands,
    env: Map<String, String>,
): String {
    val repository =
        requested?.takeIf { it.isNotBlank() }
            ?: commands
                .run(
                    listOf(
                        "gh",
                        "repo",
                        "view",
                        "--json",
                        "nameWithOwner",
                        "--jq",
                        ".nameWithOwner",
                    ),
                    cwd = root,
                    env = toolEnvironment(env, "GH_TOKEN", "GITHUB_TOKEN"),
                )
                .trim()
    require(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+").matches(repository)) {
        "Expected an owner/repository name; found '$repository'"
    }
    return repository
}
