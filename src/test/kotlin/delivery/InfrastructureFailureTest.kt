package delivery

import kotlin.test.*
import org.junit.Test

class InfrastructureFailureTest {
    private val launch =
        TestFailure(
            "AppTests/App encountered an error",
            "Failed to install or launch the test runner. (Underlying Error: Simulator device failed to launch com.example.app. The request was denied by service delegate (SBMainWorkspace) for reason: Busy (\"Application failed preflight checks\").)",
        )
    private val assertion = TestFailure("AppTests/LoginTests/testSignIn()", "XCTAssertTrue failed")

    private fun failure(tests: List<TestFailure>, tail: String = "") =
        VerificationFailure(
            "application-checks",
            classifyVerificationFailure(tail, tests),
            "xcodebuild failed",
            tests,
            FailingCommand("xcodebuild test", 65, tail),
        )

    @Test
    fun `a test runner that never launched is the runner's problem, not a failing test`() {
        assertEquals(FailureKind.INFRASTRUCTURE, classifyVerificationFailure("", listOf(launch)))
        assertEquals(
            "Runner Mac-1 needs attention: the simulator could not launch the test runner, so no tests ran (12 GB free)",
            stageHeadline(failure(listOf(launch)), runner = "Mac-1", freeBytes = 12L shl 30),
        )
    }

    @Test
    fun `a launch error beside real failures still reports the failing tests`() {
        assertEquals(
            FailureKind.VALIDATION,
            classifyVerificationFailure("", listOf(launch, assertion)),
        )
        assertTrue(stageHeadline(failure(listOf(launch, assertion))).startsWith("2 failing tests"))
    }

    @Test
    fun `a full disk is the runner's problem whatever else failed`() {
        val tail = "error: couldn't write build/App.o: No space left on device"
        assertEquals(
            FailureKind.INFRASTRUCTURE,
            classifyVerificationFailure(tail, listOf(assertion)),
        )
        assertEquals(
            "Runner needs attention: the Mac ran out of disk space (0 GB free)",
            stageHeadline(failure(listOf(assertion), tail), freeBytes = 100L shl 20),
        )
    }

    @Test
    fun `low disk space is a warning before it is a failure`() {
        assertNull(diskSpaceWarning("Mac-1", 40L shl 30))
        assertEquals(
            "Runner Mac-1 has 9 GB free; builds and simulators fail below a few GB. Clear DerivedData, old simulators and archives.",
            diskSpaceWarning("Mac-1", 9L shl 30),
        )
    }
}
