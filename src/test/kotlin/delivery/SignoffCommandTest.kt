package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import kotlinx.serialization.json.*
import org.junit.Test

class SignoffCommandTest {
    private val sha = "c".repeat(40)

    // GitHub as gh api sees it, with the local stage fixture for everything else.
    private class Remote(
        statuses: List<Pair<String, String>> = emptyList(),
        val known: Boolean = true,
        failing: Map<String, String> = emptyMap(),
        val dirty: Boolean = false,
    ) {
        val app = StageApp(failing)
        val posted = mutableListOf<JsonObject>()
        val reads = mutableListOf<String>()

        init {
            val local = app.commands.respond!!
            app.commands.respond = { call ->
                val path = call.args.getOrNull(2).orEmpty()
                when {
                    call.args.take(2) == listOf("gh", "api") && "--input" in call.args -> {
                        posted += json.parseToJsonElement(call.input!!).jsonObject
                        CommandResult(0, "HTTP/2 201\n\n{}", "")
                    }
                    call.args.take(2) == listOf("gh", "api") -> {
                        reads += path
                        when {
                            "/git/commits/" in path && !known ->
                                CommandResult(1, "HTTP/2 404\n\n{\"message\":\"Not Found\"}", "")
                            "/git/commits/" in path -> CommandResult(0, "{\"sha\":\"$path\"}", "")
                            else ->
                                CommandResult(
                                    0,
                                    buildJsonObject {
                                        putJsonArray("statuses") {
                                            statuses.forEach { (context, state) ->
                                                addJsonObject {
                                                    put("context", context)
                                                    put("state", state)
                                                }
                                            }
                                        }
                                    }
                                        .toString(),
                                    "",
                                )
                        }
                    }
                    call.args.take(2) == listOf("gh", "repo") -> CommandResult(0, "owner/app\n", "")
                    call.args.take(3) == listOf("git", "status", "--porcelain") ->
                        CommandResult(0, if (dirty) " M App/View.swift\n" else "", "")
                    else -> local(call)
                }
            }
        }
    }

    private fun app(root: Path) {
        root
            .resolve(".github")
            .createDirectories()
            .resolve("delivery.json")
            .writeText(stagedConfiguration())
    }

    private fun check(root: Path, remote: Remote, env: Map<String, String> = emptyMap()): String {
        val output = root.resolve("output").apply { deleteIfExists() }
        runTask(
            arrayOf("signoff", "check", "--sha", sha),
            root,
            mapOf("GITHUB_REPOSITORY" to "owner/app", "GITHUB_OUTPUT" to output.toString()) + env,
            remote.app.commands,
        )
        return output.readText()
    }

    @Test
    fun `signoff check reports only a successful signoff status on the exact commit`() =
        temp { root ->
            app(root)
            val found = Remote(listOf("ci/other" to "failure", "signoff" to "success"))
            assertEquals("signed-off=true\n", check(root, found))
            assertContains(
                root.resolve("build/pipeline/commit/result.json").readText(),
                "\"result\": \"signed-off\"",
            )
            assertEquals(listOf("repos/owner/app/commits/$sha/status?per_page=100"), found.reads)
            for (statuses in
                listOf(
                    emptyList(),
                    listOf("signoff" to "failure"),
                    listOf("signoff" to "pending"),
                    listOf("signoff/other" to "success"),
                )) {
                assertEquals("signed-off=false\n", check(root, Remote(statuses)))
            }
            assertTrue(found.app.ran.isEmpty())
        }

    @Test
    fun `fork pull requests without signoff never reach the app runners`() = temp { root ->
        app(root)
        val event =
            root.resolve("event.json").apply {
                writeText(
                    """{"pull_request":{"head":{"sha":"$sha","repo":{"full_name":"fork/app"}}}}"""
                )
            }
        val env =
            mapOf("GITHUB_EVENT_NAME" to "pull_request", "GITHUB_EVENT_PATH" to event.toString())
        val failure = assertFails { check(root, Remote(), env) }
        assertContains(failure.message.orEmpty(), "same-repository")
        assertEquals("signed-off=true\n", check(root, Remote(listOf("signoff" to "success")), env))
    }

    @Test
    fun `signoff runs the commit stage on the exact pushed commit and then posts its status`() =
        temp { root ->
            app(root)
            val remote = Remote(dirty = true)
            val (stdout, error) =
                captured {
                    runTask(arrayOf("signoff", "--sha", sha), root, emptyMap(), remote.app.commands)
                }
            assertNull(error)
            assertEquals(listOf("unit-tests"), remote.app.ran.map { it.first })
            assertEquals(listOf(sha), remote.app.worktrees)
            assertContains(stdout, "Uncommitted changes are not part of this signoff")
            val status = remote.posted.single()
            assertEquals("success", status.getValue("state").jsonPrimitive.content)
            assertEquals("signoff", status.getValue("context").jsonPrimitive.content)
            assertContains(
                remote.app.commands.calls.last { it.args.first() == "gh" }.args,
                "repos/owner/app/statuses/$sha",
            )
        }

    @Test
    fun `signoff refuses commits GitHub does not have before running checks`() = temp { root ->
        app(root)
        val remote = Remote(known = false)
        val failure = assertFails {
            runTask(
                arrayOf("signoff", "--repo", "owner/app"),
                root,
                emptyMap(),
                remote.app.commands,
            )
        }
        assertContains(failure.message.orEmpty(), "Push $sha")
        assertTrue(remote.app.ran.isEmpty())
        assertTrue(remote.posted.isEmpty())
    }

    @Test
    fun `a failing commit stage posts no signoff`() = temp { root ->
        app(root)
        val remote = Remote(failing = mapOf("unit-tests" to "Expected a saved draft"))
        val (_, error) =
            captured {
                runTask(arrayOf("signoff", "--sha", sha), root, emptyMap(), remote.app.commands)
            }
        assertNotNull(error)
        assertTrue(remote.posted.isEmpty())
    }

    @Test
    fun `signoff records local CI and refuses to run inside Actions`() = temp { root ->
        app(root)
        val remote = Remote()
        val failure = assertFails {
            runTask(
                arrayOf("signoff", "--sha", sha),
                root,
                mapOf("GITHUB_ACTIONS" to "true", "GITHUB_REPOSITORY" to "owner/app"),
                remote.app.commands,
            )
        }
        assertContains(failure.message.orEmpty(), "signoff check")
        assertTrue(remote.app.ran.isEmpty())
        assertTrue(remote.posted.isEmpty())
    }
}
