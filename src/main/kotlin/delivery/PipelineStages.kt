package delivery

// Pipeline vocabulary: a Change becomes a Candidate only after every stage passes on its exact
// commit. The Commit stage gates integration; the Acceptance stage gates promotion.
enum class PipelineStage(val key: String, val title: String, val blocks: String) {
    COMMIT(
        "commit",
        "Commit stage",
        "This commit is not integrated and has no signoff. Fix the failure and push a new commit.",
    ),
    ACCEPTANCE(
        "acceptance",
        "Acceptance stage",
        "This commit is not a Candidate; no TestFlight build from it.",
    ),
}
