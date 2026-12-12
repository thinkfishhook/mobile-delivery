package delivery

// A job of the Common Workflow as the owner reads it: its name, and what its failure blocks.
interface PipelineJob {
    val key: String
    val title: String
    val blocks: String
    val stopped: String
        get() = "$title stopped before its checks reported a result; see the failed step"
}

// Common Workflow vocabulary: a Change becomes a Candidate only after every stage passes on its
// exact
// commit. The Commit stage gates integration; the Acceptance stage gates promotion.
enum class PipelineStage(
    override val key: String,
    override val title: String,
    override val blocks: String,
) : PipelineJob {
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

// The jobs after the stages. Only a Candidate reaches them, and only they hold delivery secrets.
enum class DeliveryJob(
    override val key: String,
    override val title: String,
    override val blocks: String,
    val flag: String,
) : PipelineJob {
    PACKAGE(
        "package",
        "Package",
        "This Candidate has no signed package, so it cannot reach TestFlight. Builds already delivered are unaffected. Rerun Package after the fix; the stages do not run again.",
        "packaged",
    ),
    DEPLOY_INTERNAL(
        "deploy-internal",
        "Deploy internal",
        "This Candidate's sealed package is not on TestFlight internal. Rerun Deploy internal after the fix; it uploads the same package and never rebuilds.",
        "published",
    );

    override val stopped: String
        get() = "$title stopped before it reported a result; see the failed step"
}
