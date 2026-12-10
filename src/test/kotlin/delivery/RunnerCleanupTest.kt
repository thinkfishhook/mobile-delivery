package delivery

import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*
import org.junit.Test

// A self-hosted runner keeps its disk between jobs. After Acceptance and Package the job's build
// output goes: the workspace's build directory and the Xcode DerivedData of this workspace only.
class RunnerCleanupTest {
    private fun derived(home: Path, name: String, workspace: String): Path =
        home.resolve("Library/Developer/Xcode/DerivedData/$name").createDirectories().also {
            it.resolve("info.plist")
                .writeText(
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <plist version="1.0">
                    <dict>
                    	<key>LastAccessedDate</key>
                    	<date>2026-12-10T01:57:31Z</date>
                    	<key>WorkspacePath</key>
                    	<string>$workspace</string>
                    </dict>
                    </plist>
                    """
                        .trimIndent()
                )
            it.resolve("Build/Products")
                .createDirectories()
                .resolve("App.app")
                .writeText("x".repeat(1000))
        }

    @Test
    fun `cleanup removes this workspace's build output and DerivedData only`() = temp { dir ->
        val home = dir.resolve("home").createDirectories()
        val root = dir.resolve("_work/Drippy/Drippy").createDirectories()
        root.resolve("build/delivery").createDirectories().resolve("App.ipa").writeText("ipa")
        root.resolve("Drippy.xcodeproj").createDirectories()
        val mine = derived(home, "Drippy-aaa", "$root/Drippy.xcodeproj")
        val sibling = derived(home, "Drippy-bbb", "${root}2/Drippy.xcodeproj")
        val other = derived(home, "Other-ccc", "/Users/someone/Other/Other.xcodeproj")
        val cache = home.resolve("Library/Developer/Xcode/DerivedData/CompilationCache.noindex")
        cache.createDirectories()

        val (output, error) =
            captured {
                runTask(
                    arrayOf("runnerCleanup"),
                    root,
                    mapOf("HOME" to home.toString(), "RUNNER_ENVIRONMENT" to "self-hosted"),
                    RecordingCommands(),
                )
            }

        assertNull(error, output)
        assertFalse(root.resolve("build").exists())
        assertTrue(root.resolve("Drippy.xcodeproj").exists())
        assertFalse(mine.exists())
        assertTrue(sibling.exists())
        assertTrue(other.exists())
        assertTrue(cache.exists())
        assertContains(
            output,
            "Removed `build` and 1 of 3 Xcode DerivedData folders in ${home.resolve("Library/Developer/Xcode/DerivedData")}, the ones this workspace or a finished source snapshot built;",
        )
        assertContains(output, "GB free on the runner volume")
    }

    // Drippy's runner removed 0 DerivedData folders: Xcode can keep them elsewhere, and a
    // workspace path can reach the checkout through a symbolic link.
    @Test
    fun `cleanup follows Xcode's custom DerivedData location and linked workspace paths`() =
        temp { dir ->
            val home = dir.resolve("home").createDirectories()
            val root = dir.resolve("real/_work/App/App").createDirectories()
            val link =
                dir.resolve("linked").also { it.createSymbolicLinkPointingTo(dir.resolve("real")) }
            val custom = dir.resolve("Volumes/Builds/DerivedData")
            val mine =
                custom.resolve("App-aaa").createDirectories().also {
                    it.resolve("info.plist")
                        .writeText(
                            "<plist><dict><key>WorkspacePath</key><string>$link/_work/App/App/App.xcodeproj</string></dict></plist>"
                        )
                }
            val commands =
                RecordingCommands().apply {
                    respond = { call ->
                        assertEquals(
                            listOf(
                                "defaults",
                                "read",
                                "com.apple.dt.Xcode",
                                "IDECustomDerivedDataLocation",
                            ),
                            call.args,
                        )
                        CommandResult(0, "$custom\n", "")
                    }
                }
            val (output, error) =
                captured {
                    runTask(
                        arrayOf("runnerCleanup"),
                        root,
                        mapOf("HOME" to home.toString(), "RUNNER_ENVIRONMENT" to "self-hosted"),
                        commands,
                    )
                }
            assertNull(error, output)
            assertFalse(mine.exists())
            assertContains(output, "1 of 1 Xcode DerivedData folders in $custom")
        }

    // The stages build in a fresh `delivery-source-*` snapshot, so each run left a new
    // DerivedData folder behind: Drippy's runner lost about 3 GB per Acceptance.
    @Test
    fun `cleanup removes DerivedData of finished source snapshots but not of running ones`() =
        temp { dir ->
            val home = dir.resolve("home").createDirectories()
            val root = dir.resolve("work").createDirectories()
            val running = dir.resolve("tmp/delivery-source-222/source").createDirectories()
            val finished =
                derived(home, "App-old", "$dir/tmp/delivery-source-111/source/App.xcodeproj")
            val active = derived(home, "App-new", "$running/App.xcodeproj")
            val other = derived(home, "Other-ccc", "$dir/tmp/elsewhere-111/source/App.xcodeproj")
            val (output, error) =
                captured {
                    runTask(
                        arrayOf("runnerCleanup"),
                        root,
                        mapOf("HOME" to home.toString(), "RUNNER_ENVIRONMENT" to "self-hosted"),
                        RecordingCommands(),
                    )
                }
            assertNull(error, output)
            assertFalse(finished.exists())
            assertTrue(active.exists())
            assertTrue(other.exists())
            assertContains(output, "Removed `build` and 1 of 3 Xcode DerivedData folders")
            assertContains(output, "the ones this workspace or a finished source snapshot built")
        }

    @Test
    fun `cleanup warns when the runner volume is nearly full`() {
        assertEquals(
            "::warning title=Runner disk::Only 12.0 GB free on the runner volume after cleanup. Free space on the runner host before the next build fills it.",
            diskWarning(12L * 1024 * 1024 * 1024),
        )
        assertNull(diskWarning(40L * 1024 * 1024 * 1024))
    }

    @Test
    fun `cleanup never touches a GitHub-hosted runner`() = temp { dir ->
        val root = dir.resolve("work").createDirectories()
        root.resolve("build").createDirectories()
        val (output, _) =
            captured {
                runTask(
                    arrayOf("runnerCleanup"),
                    root,
                    mapOf("HOME" to dir.toString(), "RUNNER_ENVIRONMENT" to "github-hosted"),
                    RecordingCommands(),
                )
            }
        assertTrue(root.resolve("build").exists())
        assertContains(output, "only on self-hosted runners")
    }
}
