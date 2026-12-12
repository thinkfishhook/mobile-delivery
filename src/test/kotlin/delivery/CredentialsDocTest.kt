package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

class CredentialsDocTest {
    private val root = Path.of(System.getProperty("delivery.root"))
    private val doc = root.resolve("docs/credentials.md").readText()

    // The names the shared Pipeline declares, which the caller passes by name.
    private val declared =
        workflowDocument(root.resolve(".github/workflows/common-workflow.yml").readText()).let {
            yamlMapping(yamlMapping(yamlMapping(it["on"] ?: it[true])["workflow_call"])["secrets"])
                .keys
                .map(Any?::toString)
        }

    // The environment secrets a Pipeline app binds, including the commented examples of
    // per-file and per-extension secrets.
    private val bound =
        root
            .resolve("examples/common-workflow/.github/workflows")
            .listDirectoryEntries("*.yml")
            .flatMap { secretReferences(it.readText()) }
            .toSet()

    private val composed = setOf("IOS_BUILD_FILES", "IOS_EMBEDDED_PROFILES")

    @Test
    fun `every secret the Pipeline declares has its own entry`() {
        assertTrue(declared.containsAll(composed + "ASC_KEY_ID" + "IOS_RECEIPT_TOKEN"))
        declared.forEach { name ->
            assertContains(doc, "\n### `$name`\n", message = name)
        }
    }

    @Test
    fun `every environment secret an app binds is set from a file or a prompt`() {
        assertTrue(bound.containsAll(declared - composed))
        assertTrue("IOS_WIDGET_PROFILE_BASE64" in bound && "SDK_PLIST_BASE64" in bound)
        bound.forEach { name ->
            assertContains(doc, "gh secret set $name --env ios-delivery", message = name)
        }
        val commands = doc.lines().filter { "gh secret set" in it }
        assertTrue(commands.isNotEmpty())
        commands.forEach { line ->
            assertContains(line, "--env ios-delivery", message = line)
            assertFalse(Regex("""\s(--body|-b)(\s|=|$)""").containsMatchIn(line), line)
            assertFalse("--repo" in line, line)
        }
    }

    @Test
    fun `the Credentials section links to every key`() {
        val section =
            root
                .resolve("docs/common-workflow.md")
                .readText()
                .substringAfter("\n## Credentials\n")
                .substringBefore("\n## ")
        assertContains(section, "(credentials.md)")
    }
}
