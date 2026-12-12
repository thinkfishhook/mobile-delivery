package delivery

import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.*
import kotlinx.serialization.Serializable

@Serializable
private data class VerifiedSource(val request: PreparationRequest, val configuration: String)

data class PreparedResult(val record: PreparationRecord, val directory: Path, val retain: Boolean)

// The shared verification/archive implementations remain the only build engine. Split phases
// exchange an exact-source local verification receipt and the durable sealed reservation.
class SplitDelivery(
    private val config: DeliveryConfig,
    private val apple: Apple,
    private val source: Source,
    private val builds: BuildOperations,
    private val reservations: PreparationReservations,
    private val store: PreparationStore,
    private val recover: (PreparationRecord, Path) -> RetainedPackage,
    private val clock: Clock = Clock.systemUTC(),
) {
    private fun proof(root: Path) = root.resolve("build/delivery/verified-source.json")

    private fun configuration() = configurationDigest(config)

    fun verify(request: PreparationRequest, root: Path) {
        require(request.origin == PackageOrigin.CI_VERIFIED) {
            "Manual deployment does not invoke CI verification"
        }
        val proof = proof(root)
        proof.parent.createDirectories()
        proof.deleteIfExists()
        source.snapshot(request.sha) { checkout ->
            builds.verify(checkout, root.resolve("build/ci-verification"))
        }
        proof.writeText(
            json.encodeToString(
                VerifiedSource.serializer(),
                VerifiedSource(request, configuration()),
            )
        )
    }

    // Legacy CI proves verification with the receipt its own verify phase wrote. The Common
    // Workflow's
    // Package job passes `verified`, which checks this run's stage jobs; both run before any
    // number is reserved.
    fun prepare(
        request: PreparationRequest,
        root: Path,
        verified: (() -> Unit)? = null,
    ): PreparedResult {
        require(request.bundleId == config.bundleId) {
            "Preparation app differs from configuration"
        }
        if (request.origin == PackageOrigin.CI_VERIFIED && verified != null) verified()
        else if (request.origin == PackageOrigin.CI_VERIFIED) {
            val file = proof(root)
            require(file.isRegularFile()) {
                "This CI source has no successful verification receipt"
            }
            val receipt = json.decodeFromString<VerifiedSource>(file.readText())
            require(receipt.request == request && receipt.configuration == configuration()) {
                "Verification receipt differs from this source/run/attempt/configuration"
            }
        }
        val version =
            Policy.marketingVersion(
                config.now(clock),
                apple
                    .storeVersions()
                    .filter { it.state !in StoreStates.editable }
                    .map { it.version }
                    .toSet(),
            )
        // The Common Workflow proves its Candidate in-run (`verified`) and always numbers it
        // `<commit count>.<attempt>`; the legacy split flow keeps its configured numbering.
        val pipeline = verified != null
        val useCommitCount =
            request.origin == PackageOrigin.CI_VERIFIED &&
                (pipeline || config.buildNumbering == BuildNumbering.COMMIT_COUNT)
        val commitCount: (() -> Int)? =
            if (useCommitCount) ({ source.count(request.sha) }) else null
        val preparation = reservations.reserve(request, version, commitCount)
        val directory =
            root.resolve("build/retained-package").resolve(preparation.id).createDirectories()
        val existing = store.read().records.single { it.preparation.id == preparation.id }
        if (existing.manifest != null) {
            existing.manifest.requireExportMode(config)
            recover(existing, directory)
            return PreparedResult(existing, directory, false)
        }
        val output = root.resolve("build/delivery/${preparation.id}").createDirectories()
        try {
            return source.snapshot(request.sha) { checkout ->
                val build =
                    preparation
                        .build()
                        .copy(
                            workflow =
                                "${preparation.workflow}/attempts/${request.producer.attempt}",
                            xcode = config.xcode,
                            asc = config.asc,
                        )
                builds.archive(checkout, output, build)
                val manifest =
                    requireNotNull(build.artifact) { "Archive produced no package manifest" }
                val files = localPackage(build, output)
                val record = reservations.seal(preparation, manifest)
                files.forEach { (name, bytes) -> directory.resolve(name).writeBytes(bytes) }
                PreparedResult(record, directory, true)
            }
        } finally {
            output.resolve("DerivedData").toFile().deleteRecursively()
            output.resolve("${config.ios.name}.xcarchive").toFile().deleteRecursively()
        }
    }
}
