package delivery

import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class SplitPublisherTest {
    @Test
    fun `an Apple upload record created by export still needs the sealed internal only IPA`() =
        temp { root ->
            val world = World(root)
            val preparation =
                Preparation(
                    preparationRequest(),
                    MarketingVersion("26.09.01"),
                    BuildNumber("234.1.1"),
                )
            val bytes = preparedIpa(preparation)
            val manifest = preparedManifest(preparation, bytes).copy(testFlightInternalOnly = true)
            val record = PreparationRecord(preparation, manifest)
            world.apple.uploads +=
                AppleUpload(manifest.version.value, manifest.number.value, "AWAITING_UPLOAD")
            world.apple.interrupt = { phase ->
                if (phase == "after-upload")
                    world.apple.builds.replaceAll { it.copy(audience = INTERNAL_ONLY_AUDIENCE) }
            }
            var downloads = 0
            fun publish() =
                world
                    .beta(config = config.copy(testFlightInternalOnly = true))
                    .publishPrepared(
                        record,
                        root,
                        { expected, directory ->
                            downloads++
                            assertEquals(record, expected)
                            val ipa = directory.resolve(manifest.ipa.name)
                            ipa.writeBytes(bytes)
                            directory
                                .resolve("manifest.json")
                                .writeText(
                                    json.encodeToString(ArtifactManifest.serializer(), manifest)
                                )
                            RetainedPackage(ipa, manifest)
                        },
                        {},
                    )
            assertEquals(manifest.ipa.sha256, publish().ipaSha256)
            assertEquals(manifest.ipa.sha256, publish().ipaSha256)
            assertEquals(listOf(manifest.number.value), world.apple.uploadedNumbers)
            assertEquals(1, downloads)
        }

    @Test
    fun `automatic handoff uploads prepared bytes once and recovers a failed receipt write`() =
        temp { root ->
            val world = World(root)
            val store = MemoryReservations()
            val request = preparationRequest()
            val service =
                SplitDelivery(
                    config,
                    world.apple,
                    world.source,
                    world.builds,
                    PreparationReservations(store) { emptySet() },
                    store,
                    { _, _ -> error("no recovery yet") },
                    clock,
                )
            service.verify(request, root)
            val result = service.prepare(request, root)
            val manifest = result.record.manifest!!
            var downloads = 0
            val download: (PreparationRecord, java.nio.file.Path) -> RetainedPackage =
                { record, directory ->
                    downloads++
                    assertEquals(result.record, record)
                    for (name in listOf(manifest.ipa.name, "manifest.json")) result.directory
                        .resolve(name)
                        .copyTo(directory.resolve(name), overwrite = true)
                    RetainedPackage(directory.resolve(manifest.ipa.name), manifest)
                }
            world.tags.failWrites = true
            val receipt = world.beta().publishPrepared(result.record, root, download, {})
            assertEquals(manifest.ipa.sha256, receipt.ipaSha256)
            assertEquals(listOf(manifest.number.value), world.apple.uploadedNumbers)
            world.tags.failWrites = false
            world
                .beta()
                .publishPrepared(
                    result.record,
                    root,
                    { _, _ -> error("Apple already has the bytes") },
                    { error("must reconcile") },
                )
            assertEquals(1, downloads)
            assertEquals(1, world.apple.uploadedNumbers.size)
            assertEquals(listOf(request.sha), world.builds.verified)
            assertEquals(listOf(request.sha), world.builds.archived)
            assertTrue(world.tags.names("deploy/testflight/").isNotEmpty())
        }

    @Test
    fun `branch advancement during download prevents a new upload`() = temp { root ->
        val world = World(root)
        val preparation =
            Preparation(preparationRequest(), MarketingVersion("26.09.01"), BuildNumber("234.1.1"))
        val manifest = preparedManifest(preparation)
        var admitted = 0
        var downloads = 0
        assertFailsWith<SplitSuperseded> {
            world.beta().publishPrepared(
                PreparationRecord(preparation, manifest),
                root,
                { _, _ ->
                    downloads++
                    RetainedPackage(root.resolve("App.ipa"), manifest)
                },
            ) {
                if (++admitted == 2) throw SplitSuperseded()
            }
        }
        assertEquals(1, downloads)
        assertEquals(2, admitted)
        assertTrue(world.apple.uploadedNumbers.isEmpty())
    }

    @Test
    fun `attempt provenance cannot switch repositories runs or precede its reservation`() {
        val request = preparationRequest().let { it.copy(producer = it.producer.copy(attempt = 2)) }
        val preparation = Preparation(request, MarketingVersion("26.09.01"), BuildNumber("234.1.1"))
        val manifest = preparedManifest(preparation)
        for (workflow in
            listOf(
                "2",
                "${preparation.workflow}/attempts/1",
                "${preparation.workflow}/attempts/02",
                "https://github.com/foreign/repo/actions/runs/123/attempts/2",
                "${preparation.workflow}4/attempts/2",
            )) {
            assertFails { manifest.copy(workflow = workflow) }
        }
        assertEquals(
            3,
            manifest.copy(workflow = "${preparation.workflow}/attempts/3").producingAttempt,
        )
    }

    @Test
    fun `recovery checks the sealed export and Apple audience before distribution`() =
        temp { root ->
            val world = World(root)
            val preparation =
                Preparation(
                    preparationRequest(),
                    MarketingVersion("26.09.01"),
                    BuildNumber("234.1.1"),
                )
            val record =
                PreparationRecord(
                    preparation,
                    preparedManifest(preparation).copy(testFlightInternalOnly = true),
                )
            fun recover(enabled: Boolean) =
                world
                    .beta(config = config.copy(testFlightInternalOnly = enabled))
                    .publishPrepared(
                        record,
                        root,
                        { _, _ -> error("unexpected download") },
                        { error("unexpected upload") },
                    )
            assertContains(
                assertFails { recover(false) }.message.orEmpty(),
                "testflight_internal_only=true",
            )
            assertTrue(world.apple.reads.isEmpty())
            val build =
                TestFlightBuild(
                    "existing",
                    preparation.version.value,
                    preparation.number.value,
                    "VALID",
                    false,
                    audience = APP_STORE_AUDIENCE,
                )
            world.apple.builds += build
            assertContains(
                assertFails { recover(true) }.message.orEmpty(),
                "Apple has not confirmed",
            )
            assertTrue(world.apple.calls.isEmpty())
            world.apple.builds[0] = build.copy(audience = INTERNAL_ONLY_AUDIENCE)
            assertEquals(record.manifest!!.ipa.sha256, recover(true).ipaSha256)
            assertTrue(world.apple.uploadedNumbers.isEmpty())
        }

    @Test
    fun `already uploaded package resumes processing without expired artifact or obsolete-source cancellation`() =
        temp { root ->
            val world = World(root)
            val preparation =
                Preparation(
                    preparationRequest(),
                    MarketingVersion("26.09.01"),
                    BuildNumber("234.1.1"),
                )
            val record = PreparationRecord(preparation, preparedManifest(preparation))
            world.apple.builds +=
                TestFlightBuild(
                    "existing",
                    preparation.version.value,
                    preparation.number.value,
                    "VALID",
                    false,
                )
            val receipt =
                world
                    .beta()
                    .publishPrepared(
                        record,
                        root,
                        { _, _ ->
                            error("expired package must not prevent existing Apple recovery")
                        },
                        { error("must not apply new-upload admission to existing Apple build") },
                    )
            assertEquals(preparation.number, receipt.number)
            assertEquals(preparation, receipt.preparation)
            assertTrue(world.apple.uploadedNumbers.isEmpty())
            assertTrue(world.builds.verified.isEmpty())
            assertTrue(world.builds.archived.isEmpty())
        }

    @Test
    fun `stale new upload is rejected immediately before Apple without rebuild or reverify`() =
        temp { root ->
            val world = World(root)
            val preparation =
                Preparation(
                    preparationRequest(),
                    MarketingVersion("26.09.01"),
                    BuildNumber("234.1.1"),
                )
            val manifest = preparedManifest(preparation)
            var downloads = 0
            assertFailsWith<SplitSuperseded> {
                world
                    .beta()
                    .publishPrepared(
                        PreparationRecord(preparation, manifest),
                        root,
                        { _, _ ->
                            downloads++
                            RetainedPackage(root.resolve("App.ipa"), manifest)
                        },
                        { throw SplitSuperseded() },
                    )
            }
            assertEquals(0, downloads)
            assertTrue(world.apple.uploadedNumbers.isEmpty())
            assertTrue(world.builds.verified.isEmpty())
            assertTrue(world.builds.archived.isEmpty())
        }
}
