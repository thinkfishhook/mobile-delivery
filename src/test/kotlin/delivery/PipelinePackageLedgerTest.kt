package delivery

import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

// The Pipeline's Package job uses the legacy preparation ledger unchanged: its producer is the
// app's caller workflow, and the in-run stage proof replaces the same-job verification receipt.
class PipelinePackageLedgerTest {
    private fun candidate(attempt: Int = 1, run: String = "123") =
        preparationRequest(run = run)
            .copy(producer = PackageProducer(".github/workflows/common-workflow.yml", run, attempt))

    private class Harness(root: java.nio.file.Path, numbering: BuildNumbering? = null) {
        val world = World(root)
        val store = MemoryReservations()
        var recovered = 0
        val service =
            SplitDelivery(
                if (numbering == null) config else config.copy(buildNumbering = numbering),
                world.apple,
                world.source,
                world.builds,
                PreparationReservations(store) { emptySet() },
                store,
                { record, directory ->
                    recovered++
                    val manifest = record.manifest!!
                    RetainedPackage(directory.resolve(manifest.ipa.name), manifest)
                },
                clock,
            )
    }

    @Test
    fun `a failed stage proof reserves nothing and builds nothing`() = temp { root ->
        val harness = Harness(root)
        assertFails {
            harness.service.prepare(candidate(), root) { error("Acceptance stage did not pass") }
        }
        assertTrue(harness.store.read().records.isEmpty())
        assertTrue(harness.world.builds.archived.isEmpty())
        assertTrue(harness.world.apple.calls.isEmpty())
    }

    @Test
    fun `the stage proof replaces the same-job verification receipt for the pipeline only`() =
        temp { root ->
            val harness = Harness(root)
            var proved = 0
            val result = harness.service.prepare(candidate(), root) { proved++ }
            assertEquals(1, proved)
            assertTrue(harness.world.builds.verified.isEmpty())
            assertEquals(listOf(candidate().sha), harness.world.builds.archived)
            assertEquals(
                ".github/workflows/common-workflow.yml",
                result.record.preparation.request.producer.workflow,
            )
            // Legacy CI without its verification receipt still cannot prepare.
            assertFails { harness.service.prepare(preparationRequest(run = "124"), root) }
        }

    @Test
    fun `a package rerun reuses the sealed package and never reserves a second number`() =
        temp { root ->
            val harness = Harness(root)
            val first = harness.service.prepare(candidate(attempt = 1), root) {}
            assertTrue(first.retain)
            val rerun = harness.service.prepare(candidate(attempt = 2), root) {}
            assertFalse(rerun.retain)
            assertEquals(first.record, rerun.record)
            assertEquals(1, harness.store.read().records.size)
            assertEquals(1, harness.world.builds.archived.size)
            assertEquals(1, harness.recovered)
        }

    @Test
    fun `pipeline and legacy CI records share one ledger without colliding`() = temp { root ->
        val harness = Harness(root)
        val legacy = preparationRequest(run = "123")
        // Legacy CI proves verification with its own receipt; same run number, other workflow.
        harness.service.verify(legacy, root)
        val ci = harness.service.prepare(legacy, root).record
        val pipeline = harness.service.prepare(candidate(run = "123"), root) {}.record
        assertNotEquals(ci.preparation.id, pipeline.preparation.id)
        assertNotEquals(ci.preparation.number, pipeline.preparation.number)
        val records = harness.store.read().records
        assertEquals(setOf(ci, pipeline), records.toSet())
        // Same schema: only the producer's workflow path differs.
        fun shape(record: PreparationRecord): Any =
            json.encodeToJsonElement(PreparationRecord.serializer(), record).let(::keys)
        assertEquals(shape(ci), shape(pipeline))
        val restored =
            json.decodeFromString(
                PreparationRecord.serializer(),
                json.encodeToString(PreparationRecord.serializer(), pipeline),
            )
        assertEquals(pipeline, restored)
    }

    @Test
    fun `pipeline candidates are numbered count dot attempt without a numbering option`() =
        temp { root ->
            val harness = Harness(root)
            assertEquals(BuildNumbering.RESERVATION_SEQUENCE, config.buildNumbering)
            val request = candidate()
            harness.world.source.shas = listOf("f".repeat(40), request.sha, "b".repeat(40))
            val count = harness.world.source.count(request.sha)
            val pipeline = harness.service.prepare(request, root) {}.record
            assertEquals(BuildNumber("$count.1"), pipeline.manifest!!.number)
            // A new Pipeline run of the same commit is a new submission attempt.
            val again = harness.service.prepare(candidate(run = "124"), root) {}.record
            assertEquals(BuildNumber("$count.2"), again.manifest!!.number)
            // The legacy split flow keeps its configured sequence.
            val legacy = preparationRequest(run = "125")
            harness.service.verify(legacy, root)
            assertEquals(
                3,
                harness.service
                    .prepare(legacy, root)
                    .record
                    .manifest!!
                    .number
                    .value
                    .split('.')
                    .size,
            )
        }

    @Test
    fun `commit-count numbering gives pipeline candidates count dot attempt numbers`() =
        temp { root ->
            val harness = Harness(root, BuildNumbering.COMMIT_COUNT)
            val request = candidate()
            harness.world.source.shas = listOf("f".repeat(40), request.sha, "b".repeat(40))
            val count = harness.world.source.count(request.sha)
            val pipeline = harness.service.prepare(request, root) {}.record
            assertEquals(BuildNumber("$count.1"), pipeline.manifest!!.number)
            // A legacy CI run of the same commit during migration takes the next attempt.
            val legacy = preparationRequest(run = "124")
            harness.service.verify(legacy, root)
            assertEquals(
                BuildNumber("$count.2"),
                harness.service.prepare(legacy, root).record.manifest!!.number,
            )
        }

    private fun keys(element: JsonElement): Any =
        when (element) {
            is JsonObject -> element.mapValues { keys(it.value) }
            is JsonArray -> element.map(::keys)
            else -> "value"
        }
}
