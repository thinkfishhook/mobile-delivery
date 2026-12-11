package delivery

import kotlin.test.*
import kotlinx.serialization.encodeToString
import org.junit.Test

class SweepTest {
    @Test
    fun `stale red coverage does not hide an uncertain build attempt`() = temp { output ->
        val world = World(output)
        world.apple.uploadOutcome = "INVISIBLE"
        assertFails { world.deliver(sha) }
        val interrupted =
            world
                .sweep(redStreak = { "https://github.com/owner/repo/issues/7" })
                .run(sha)
                .findings
                .first()
        assertNotEquals("red (see streak)", interrupted.outcome)
        assertContains(interrupted.outcome, "uncertain")
    }

    @Test
    fun `red tip covered by a streak has no operator action`() = temp { output ->
        val world = World(output)
        val report = world.sweep(redStreak = { "https://github.com/owner/repo/issues/7" }).run(sha)
        val finding = report.findings.first()
        assertEquals("red (see streak)", finding.outcome)
        assertNull(finding.operatorAction)
        assertFalse(report.needsAction)
    }

    @Test
    fun `never attempted tip still asks to deliver using actual caller workflow`() =
        temp { output ->
            val world = World(output)
            val hints =
                WorkflowHints(
                    mapOf(
                        "GITHUB_WORKFLOW_REF" to
                            "owner/repo/.github/workflows/ship-custom.yaml@main"
                    )
                )
            val finding = world.sweep(hints = hints).run(sha).findings.first()
            assertEquals("not delivered", finding.outcome)
            assertEquals(
                "Deliver it: gh workflow run ship-custom.yaml -f operation=deliver -f sha=$sha",
                finding.operatorAction,
            )
        }

    @Test
    fun `finding serialization and summary keep the exact operation key strings`() =
        temp { output ->
            val world = World(output)
            for ((subject, key) in
                listOf(
                    IncidentSubject.BetaCommit("sha") to "internal/sha",
                    IncidentSubject.AppStoreVersion("26.09.01") to "appstore/26.09.01",
                    IncidentSubject.ReviewSubmission("id") to "appstore/review-submission-id",
                    IncidentSubject.Hold(7) to "hold/7",
                    IncidentSubject.Receipt("26.09.01", "234.1") to "receipt/26.09.01/234.1",
                    IncidentSubject.Audit to "audit",
                    IncidentSubject.AppStore to "appstore",
                    IncidentSubject.Incidents to "incidents",
                    IncidentSubject.Unknown("legacy/unknown") to "legacy/unknown",
                )) {
                val finding = SweepFinding(subject, "waiting")
                assertEquals(subject, IncidentSubject.fromKey(key))
                val encoded =
                    """
                {
                    "operationKey": "$key",
                    "outcome": "waiting"
                }
            """
                        .trimIndent()
                assertEquals(encoded, json.encodeToString(finding))
                assertEquals(finding, json.decodeFromString<SweepFinding>(encoded))
                assertEquals(
                    "$key: waiting",
                    world.sweep().summary(SweepReport(listOf(finding))).deliveries,
                )
            }
        }

    @Test
    fun `checked rules cover every incident kind and receipt settlement boundary`() {
        for (audit in listOf(false, true)) for (readable in listOf(false, true)) {
            for (receiptState in
                listOf("missing", "present", "expired", "invalid", "absent")) temp { output ->
                val world = World(output)
                world.source.shas = listOf(sha)
                world.deliver(sha)
                if (receiptState != "present") world.tags.tags.clear()
                world.tags.failWrites = true
                when (receiptState) {
                    "expired" -> world.apple.builds.replaceAll { it.copy(expired = true) }
                    "invalid" ->
                        world.apple.builds.replaceAll { it.copy(processingState = "PROCESSING") }
                    "absent" -> world.apple.builds.clear()
                }
                var capturedSettle: ((IncidentSubject) -> Settlement)? = null
                val incidents =
                    object : Incidents {
                        override fun reconcile(
                            findings: List<SweepFinding>,
                            tip: String,
                            settle: (IncidentSubject) -> Settlement,
                        ) {
                            capturedSettle = settle
                        }
                    }
                val store =
                    AppStoreRelease(
                        config,
                        world.apple,
                        world.tags,
                        world.source,
                        world.symbols(),
                        world.env("s"),
                        clock,
                        holdIssues =
                            HoldIssues {
                                if (!readable) throw CommandError("unreadable")
                                emptyList()
                            },
                    )
                Sweep(
                        config,
                        world.beta(),
                        store,
                        world.apple,
                        world.tags,
                        world.source,
                        incidents,
                        { false },
                    )
                    .run(sha, audit)
                val settle = assertNotNull(capturedSettle)
                val check = { key: IncidentSubject -> settle(key) is Settlement.Settled }
                assertEquals(audit, check(IncidentSubject.fromKey("audit")))
                for (key in
                    listOf(
                        "appstore/26.09.01",
                        "appstore/review-submission-id",
                        "hold/7",
                    )) assertEquals(readable, check(IncidentSubject.fromKey(key)), key)
                assertEquals(
                    receiptState != "missing",
                    check(IncidentSubject.fromKey("receipt/26.09.01/234.1")),
                    receiptState,
                )
                if (receiptState == "missing")
                    assertEquals(
                        Settlement.Waiting(
                            "No longer detected. This closes when build 26.09.01 (234.1) gets its receipt tag or TestFlight no longer has it."
                        ),
                        settle(IncidentSubject.fromKey("receipt/26.09.01/234.1")),
                    )
                assertEquals(
                    Settlement.Unread,
                    settle(IncidentSubject.fromKey("credential/IOS_PROFILE_BASE64")),
                )
                assertTrue(check(IncidentSubject.fromKey("receipt/26.09.01/999.1")))
                for (key in
                    listOf("internal/sha", "appstore", "incidents", "legacy/unknown")) assertTrue(
                    check(IncidentSubject.fromKey(key)),
                    key,
                )
            }
        }
    }

    @Test
    fun `an incident for a build below the baseline closes once the baseline moves past it`() =
        temp { output ->
            // Drippy's #17: build 198.1 stayed valid in TestFlight after `baseline` moved past
            // count 198, so the sweep stopped reporting it but never closed its incident.
            val world = World(output)
            world.source.shas = listOf(sha)
            world.deliver(sha)
            world.tags.tags.clear()
            world.tags.failWrites = true
            world.source.shas = listOf(sha, config.baseline)
            var capturedSettle: ((IncidentSubject) -> Settlement)? = null
            val incidents =
                object : Incidents {
                    override fun reconcile(
                        findings: List<SweepFinding>,
                        tip: String,
                        settle: (IncidentSubject) -> Settlement,
                    ) {
                        capturedSettle = settle
                    }
                }
            val report = world.sweep(incidents).run(sha, audit = true)
            assertTrue(report.findings.none { it.operationKey is IncidentSubject.Receipt })
            assertEquals(
                Settlement.Settled(
                    "Build 26.09.01 (234.1) is below `baseline` in `.github/delivery.json`, so it is no longer tracked."
                ),
                assertNotNull(capturedSettle)(IncidentSubject.fromKey("receipt/26.09.01/234.1")),
            )
        }

    private val sha = "source-sha"

    @Test
    fun `a sweep reports a delivered tip and never changes Apple`() = temp { output ->
        val world = World(output)
        world.deliver(sha)
        val effects = world.apple.calls.toList()
        val report = world.sweep().run(sha)
        assertEquals(
            SweepFinding(IncidentSubject.BetaCommit(sha), "delivered"),
            report.findings.first(),
        )
        assertFalse(report.needsAction)
        assertEquals(effects, world.apple.calls)
    }

    @Test
    fun `a queued push is healthy and an undelivered tip asks for a delivery`() = temp { output ->
        val world = World(output)
        world.queued += sha
        assertEquals("queued", world.sweep().run(sha).findings.first().outcome)
        world.queued.clear()
        val finding = world.sweep().run(sha).findings.first()
        assertEquals(
            "Deliver it: https://github.com/owner/repo/actions",
            finding.operatorAction,
        )
        assertTrue(world.apple.calls.isEmpty())
    }

    @Test
    fun `a failed delivery asks for an explicit retry with the latest build number`() =
        temp { output ->
            val world = World(output)
            world.apple.rejection = AppleUpload("", "", "FAILED", "90001", "Bad binary")
            assertFails { world.deliver(sha) }
            val finding = world.sweep().run(sha).findings.first()
            assertContains(finding.operatorAction!!, "Apple error 90001")
            assertContains(
                finding.operatorAction!!,
                WorkflowHints(mapOf("GITHUB_REPOSITORY" to "owner/repo")).retry(sha, "234.1"),
            )
            assertEquals(
                listOf(finding),
                world.incidents.synced.single().filter { it.operatorAction != null },
            )
        }

    @Test
    fun `an upload Apple is still processing is reported without asking anyone`() = temp { output ->
        val world = World(output)
        world.apple.uploadOutcome = "INVISIBLE"
        assertFails { world.deliver(sha) }
        val report = world.sweep().run(sha)
        assertEquals("26.09.01/234.1 uncertain", report.findings.first().outcome)
        assertFalse(report.needsAction)
    }

    @Test
    fun `sweeps repair missing receipts of any age and audits check every receipt`() =
        temp { output ->
            val world = World(output)
            world.source.shas = listOf(sha, "second")
            world.tags.failWrites = true
            world.deliver(sha)
            world.deliver("second")
            world.tags.failWrites = false
            // Weeks without a working receipt token still end with every receipt written.
            world.apple.builds.replaceAll {
                if (it.number == "234.1")
                    it.copy(uploadedAt = now.minusDays(30).toOffsetDateTime().toString())
                else it
            }
            world.sweep().run("second")
            assertEquals("second", world.tags.commit("deploy/testflight/26.09.01/235.1"))
            assertEquals(sha, world.tags.commit("deploy/testflight/26.09.01/234.1"))
            // A receipt on the wrong commit is a repair error, reported only by an audit.
            world.tags.tags["deploy/testflight/26.09.01/234.1"] =
                "second" to world.tags.tags.getValue("deploy/testflight/26.09.01/234.1").second
            assertFalse(world.sweep().run("second").broken)
            assertTrue(world.sweep().run("second", audit = true).broken)
            assertEquals(listOf("upload", "distribute", "upload", "distribute"), world.apple.calls)
        }

    @Test
    fun `manual and foreign builds are never given receipts`() = temp { output ->
        val world = World(output)
        world.apple.builds +=
            TestFlightBuild(
                "manual",
                "1.0",
                "300.1",
                "VALID",
                false,
                now.toOffsetDateTime().toString(),
            )
        world.apple.builds +=
            TestFlightBuild(
                "old",
                "26.09.01",
                "12.1",
                "VALID",
                false,
                now.toOffsetDateTime().toString(),
            )
        world.apple.testers += setOf("manual", "old")
        world.sweep().run(sha, audit = true)
        assertTrue(world.tags.tags.isEmpty())
    }

    @Test
    fun `a two-part build no delivery-branch commit counts to explains itself and the fix`() =
        temp { output ->
            // Drippy's 198.1 came from another history: count 198 is off main's first parent.
            val world = World(output)
            world.apple.builds +=
                TestFlightBuild(
                    "foreign",
                    "26.09.01",
                    "300.1",
                    "VALID",
                    false,
                    now.toOffsetDateTime().toString(),
                )
            world.apple.testers += "foreign"
            val report = world.sweep().run(sha, audit = true)
            val finding = report.findings.single { it.repairError != null }
            assertEquals(
                "TestFlight has build 26.09.01 (300.1), but no commit on the delivery branch is number 300, so the pipeline can't record which code it came from. It was most likely uploaded before this pipeline.",
                finding.repairError,
            )
            assertEquals(
                "If it was, set `baseline` in `.github/delivery.json` to a commit numbered above 300. `git rev-list --count <sha>` gives a commit's number.",
                finding.operatorAction,
            )
            assertEquals(
                "**What's wrong:** ${finding.repairError}\n\n**Does it matter?** Testers aren't affected. Without the record, nothing can tell which code this build came from, so it can't be promoted to the App Store.\n\n**What to do:** ${finding.operatorAction}\n\n**How this closes:** When the build gets its receipt tag, TestFlight no longer has it, or `baseline` moves past it.",
                explain(finding.operationKey, listOf(finding)),
            )
            assertTrue(world.tags.tags.isEmpty())
        }

    @Test
    fun `incident sync failures are repair errors but do not hide findings`() = temp { output ->
        val world = World(output)
        world.incidents.failure = true
        val report = world.sweep().run(sha)
        assertTrue(report.broken)
        assertNotNull(report.findings.first().operatorAction)
    }

    @Test
    fun `a build in a terminal TestFlight state is skipped, not a repair error`() = temp { output ->
        val world = World(output)
        world.apple.builds +=
            TestFlightBuild(
                "expired",
                "26.09.01",
                "234.1",
                "VALID",
                false,
                now.toOffsetDateTime().toString(),
            )
        val apple =
            object : Apple by world.apple {
                override fun testable(buildId: String): Boolean =
                    throw TerminalTestFlightState("EXPIRED")
            }
        val sweep =
            Sweep(
                config,
                world.beta(),
                AppStoreRelease(
                    config,
                    apple,
                    world.tags,
                    world.source,
                    world.symbols(),
                    world.env("s"),
                    clock,
                ),
                apple,
                world.tags,
                world.source,
                world.incidents,
                { false },
            )
        assertFalse(sweep.run(sha).broken)
    }

    @Test
    fun `a failed testability read is a repair error, never a silent skip`() = temp { output ->
        val world = World(output)
        world.source.shas = listOf(sha)
        world.tags.failWrites = true
        world.deliver(sha)
        world.tags.failWrites = false
        val apple =
            object : Apple by world.apple {
                override fun testable(buildId: String): Boolean =
                    throw CommandError("asc build-beta-detail view failed: HTTP 500")
            }
        val sweep =
            Sweep(
                config,
                world.beta(),
                AppStoreRelease(
                    config,
                    apple,
                    world.tags,
                    world.source,
                    world.symbols(),
                    world.env("s"),
                    clock,
                ),
                apple,
                world.tags,
                world.source,
                world.incidents,
                { false },
            )
        val report = sweep.run(sha)
        assertTrue(report.broken)
        assertEquals(
            IncidentSubject.Receipt("26.09.01", "234.1"),
            report.findings.first { it.repairError != null }.operationKey,
        )
    }
}
