package delivery

import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

class CandidateProofTest {
    private val sha = "a".repeat(40)
    private val configuration = configurationDigest(config)
    private val request =
        preparationRequest(sha = sha, run = "777")
            .copy(producer = PackageProducer(".github/workflows/common-workflow.yml", "777", 2))

    private fun run(
        sha: String = this.sha,
        attempt: Int = 2,
        event: String = "push",
        branch: String = "trunk",
        path: String = ".github/workflows/common-workflow.yml",
        repository: String = "owner/repo",
    ) = buildJsonObject {
        put("id", 777)
        put("run_attempt", attempt)
        put("head_sha", sha)
        put("event", event)
        put("head_branch", branch)
        put("path", path)
        putJsonObject("head_repository") { put("full_name", repository) }
    }

    private fun job(name: String, conclusion: String = "success", sha: String = this.sha) =
        buildJsonObject {
            put("name", name)
            put("conclusion", conclusion)
            put("head_sha", sha)
        }

    private val passed =
        listOf(
            job("Common Workflow / Signoff"),
            job("Common Workflow / Commit stage"),
            job("Common Workflow / Acceptance stage"),
        )

    private fun proof(run: JsonObject = run(), attempts: Map<Int, List<JsonObject>>) =
        CandidateProof(run) { attempts[it].orEmpty() }

    private fun digests(
        commit: String? = configuration,
        acceptance: String? = configuration,
    ) = mapOf(PipelineStage.COMMIT to commit, PipelineStage.ACCEPTANCE to acceptance)

    private fun refuses(message: String, check: () -> Unit) {
        val error = assertFailsWith<IllegalArgumentException> { check() }
        assertContains(error.message.orEmpty(), message)
    }

    // Runs recorded from the Drippy trial on 2026-12-09, trimmed to the fields the proof reads.
    private fun recorded(name: String): Pair<CandidateProof, PreparationRequest> {
        val recording = json.parseToJsonElement(resource("pipeline-runs/$name.json")).jsonObject
        val run = recording.getValue("run").jsonObject
        val attempts =
            recording
                .getValue("attempts")
                .jsonObject
                .mapKeys { it.key.toInt() }
                .mapValues {
                    it.value.jsonArray.map(JsonElement::jsonObject)
                }
        val request =
            preparationRequest(
                    sha = run.getValue("head_sha").jsonPrimitive.content,
                    ref = "refs/heads/main",
                )
                .copy(
                    repository = "thinkfishhook/Drippy",
                    producer =
                        PackageProducer(
                            run.getValue("path").jsonPrimitive.content,
                            run.getValue("id").jsonPrimitive.content,
                            run.getValue("run_attempt").jsonPrimitive.int,
                        ),
                )
        return CandidateProof(run) { attempts[it].orEmpty() } to request
    }

    // GitHub lists the stage jobs a rerun of failed jobs carried over under the new attempt.
    @Test
    fun `a recorded rerun of failed jobs proves its stages`() {
        val (proof, request) = recorded("drippy-package-rerun")
        assertEquals(2, request.producer.attempt)
        proof.require(request, "main", configuration, digests())
    }

    @Test
    fun `recorded runs whose Acceptance stage failed or was replaced are not proof`() {
        for ((name, conclusion) in
            listOf(
                "drippy-acceptance-failed" to "failure",
                "drippy-acceptance-replaced" to "cancelled",
            )) {
            val (proof, request) = recorded(name)
            refuses("Acceptance stage did not pass on ${request.sha} in this run ($conclusion)") {
                proof.require(request, "main", configuration, digests())
            }
        }
    }

    @Test
    fun `both stages passed on this exact commit in this run`() {
        proof(attempts = mapOf(2 to passed)).require(request, "trunk", configuration, digests())
    }

    @Test
    fun `a rerun of only the package job finds the stages in an earlier attempt`() {
        proof(
                attempts =
                    mapOf(1 to passed, 2 to listOf(job("Common Workflow / Package", "failure")))
            )
            .require(request, "trunk", configuration, digests())
    }

    @Test
    fun `the newest result of each stage decides`() {
        val attempts =
            mapOf(
                1 to passed,
                2 to listOf(job("Common Workflow / Acceptance stage", "failure")),
            )
        refuses("Acceptance stage") {
            proof(attempts = attempts).require(request, "trunk", configuration, digests())
        }
    }

    @Test
    fun `missing failed or foreign stage jobs are not proof`() {
        refuses("Acceptance stage") {
            proof(attempts = mapOf(2 to passed.take(2)))
                .require(request, "trunk", configuration, digests())
        }
        refuses("Commit stage") {
            proof(
                    attempts =
                        mapOf(
                            2 to listOf(job("Common Workflow / Commit stage", "cancelled")) + passed
                        )
                )
                .require(request, "trunk", configuration, digests())
        }
        refuses("Commit stage") {
            proof(
                    attempts =
                        mapOf(
                            2 to
                                listOf(
                                    job("Common Workflow / Commit stage", sha = "b".repeat(40)),
                                    job("Common Workflow / Acceptance stage"),
                                )
                        )
                )
                .require(request, "trunk", configuration, digests())
        }
        refuses("ambiguous") {
            proof(attempts = mapOf(2 to passed + job("Other / Commit stage")))
                .require(request, "trunk", configuration, digests())
        }
    }

    @Test
    fun `the run itself must be this integration push of this caller`() {
        for ((changed, message) in
            listOf(
                run(sha = "b".repeat(40)) to "commit",
                run(event = "pull_request") to "integration push",
                run(branch = "feature") to "integration push",
                run(path = ".github/workflows/ci.yml") to "workflow",
                run(repository = "fork/repo") to "repository",
                run(attempt = 3) to "attempt",
            )) {
            refuses(message) {
                proof(changed, mapOf(2 to passed))
                    .require(request, "trunk", configuration, digests())
            }
        }
    }

    @Test
    fun `stages must have verified the configuration this job packages`() {
        refuses("configuration") {
            proof(attempts = mapOf(2 to passed))
                .require(request, "trunk", configuration, digests(acceptance = "other"))
        }
        refuses("configuration") {
            proof(attempts = mapOf(2 to passed))
                .require(request, "trunk", configuration, digests(commit = null))
        }
    }
}
