package delivery

import kotlinx.serialization.json.*

// The configuration a stage verified. Package compares it with the configuration it builds from.
internal fun configurationDigest(config: DeliveryConfig) =
    digest(json.encodeToString(DeliveryConfig.serializer(), config).toByteArray())

// A Candidate passed the Commit stage and the Acceptance stage in this Common Workflow run.
// GitHub's own
// record of this run's jobs is the proof, not a file a job could write: `needs:` only orders the
// jobs. A rerun of failed jobs keeps the stage results of an earlier attempt, so the newest
// attempt that ran a stage decides it.
internal class CandidateProof(
    private val run: JsonObject,
    private val jobs: (attempt: Int) -> List<JsonObject>,
) {
    fun require(
        request: PreparationRequest,
        branch: String,
        configuration: String,
        verified: Map<PipelineStage, String?>,
    ) {
        require(request.origin == PackageOrigin.CI_VERIFIED) { "Only a Candidate is packaged" }
        require(run["id"]?.jsonPrimitive?.content == request.producer.runId) {
            "Run record names another run"
        }
        require(run["head_sha"]?.jsonPrimitive?.content == request.sha) {
            "This run verified another commit than ${request.sha}"
        }
        require(
            run["event"]?.jsonPrimitive?.content == "push" &&
                run["head_branch"]?.jsonPrimitive?.content == branch &&
                request.ref == "refs/heads/$branch"
        ) {
            "Only an integration push to $branch is a Candidate"
        }
        require(
            run["head_repository"]?.jsonObject?.get("full_name")?.jsonPrimitive?.content ==
                request.repository
        ) {
            "The run's repository differs from ${request.repository}"
        }
        require(run["path"]?.jsonPrimitive?.content == request.producer.workflow) {
            "The run is not the ${request.producer.workflow} workflow"
        }
        require(run["run_attempt"]?.jsonPrimitive?.intOrNull == request.producer.attempt) {
            "The run record is from another attempt than ${request.producer.attempt}"
        }
        for (stage in PipelineStage.entries) {
            val job =
                requireNotNull(newest(stage, request.producer.attempt)) {
                    "${stage.title} has no job in this run; only a commit that passed every stage is packaged"
                }
            require(
                job["conclusion"]?.jsonPrimitive?.contentOrNull == "success" &&
                    job["head_sha"]?.jsonPrimitive?.contentOrNull == request.sha
            ) {
                "${stage.title} did not pass on ${request.sha} in this run (${job["conclusion"]?.jsonPrimitive?.contentOrNull ?: "unfinished"}); only a Candidate is packaged"
            }
            require(verified[stage] == configuration) {
                "${stage.title} verified another configuration (${verified[stage] ?: "none reported"}) than Package builds from ($configuration)"
            }
        }
    }

    private fun newest(stage: PipelineStage, attempt: Int): JsonObject? {
        for (number in attempt downTo 1) {
            val matching =
                jobs(number).filter {
                    val name = it["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    name == stage.title || name.endsWith(" / ${stage.title}")
                }
            require(matching.size <= 1) {
                "${stage.title} is ambiguous in attempt $number; name exactly one job ${stage.title}"
            }
            matching.singleOrNull()?.let {
                return it
            }
        }
        return null
    }
}
