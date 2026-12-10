package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.container.ContainerLauncher
import com.vyzorix.container.ProotLauncher
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The file manager reads the container through the proot supervisor. The shell may run
 * on proot or runsc. This is the guard that both runtimes present one filesystem: the
 * same rootfs for the runtime in effect, and the same bind set, so a path resolves to
 * the same host backing store either way.
 */
@RunWith(RobolectricTestRunner::class)
class RuntimeTreeConformanceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private data class Bind(
        val source: String,
        val destination: String,
    )

    private fun parse(entry: String): Bind {
        val separator = entry.indexOf(':')

        return if (separator >= 0) {
            Bind(entry.substring(0, separator), entry.substring(separator + 1))
        } else {
            Bind(entry, entry)
        }
    }

    /** The host file a container path resolves to under a bind set. */
    private fun resolve(
        containerPath: String,
        binds: List<Bind>,
        root: File,
    ): File {
        val match =
            binds
                .filter {
                    containerPath == it.destination ||
                        containerPath.startsWith(it.destination.trimEnd('/') + "/")
                }.maxByOrNull { it.destination.length }

        return if (match == null) {
            File(root, containerPath.trimStart('/'))
        } else {
            File(match.source + containerPath.removePrefix(match.destination))
        }
    }

    private val corpus =
        listOf(
            "/",
            "/bin/bash",
            "/etc/passwd",
            "/etc/resolv.conf",
            "/home/apps",
            "/home/apps/audio-router/app.json",
            "/usr/local/bin/supervisor",
            "/opt/vyzorix-tools",
            "/etc/vyzorix/container.conf",
            "/tmp/android.sock",
            "/sdcard/Download/capture.pcm",
            "/android/system/build.prop",
        )

    @Test
    fun `every corpus path maps to the same host path under both runtimes`() {
        val root = ProotLauncher.rootfs(context)
        val proot = ProotLauncher.binds(context).map(::parse)
        val runsc =
            RunscLauncher.bindMounts(ProotLauncher.binds(context)).map {
                Bind(it.source, it.destination)
            }

        for (path in corpus) {
            assertEquals(path, resolve(path, proot, root), resolve(path, runsc, root))
        }
    }

    @Test
    fun `the runsc sandbox mounts every proot bind except the runtime's own pseudo mounts`() {
        val binds = ProotLauncher.binds(context)
        val mounts = RunscLauncher.bindMounts(binds)
        val expected =
            binds
                .map(
                    ::parse,
                ).filter { it.destination !in setOf("/dev", "/proc", "/sys") }

        assertEquals(expected.size, mounts.size)
        for (bind in expected) {
            assertTrue(
                "missing ${bind.destination}",
                mounts.any { it.source == bind.source && it.destination == bind.destination },
            )
        }
        assertTrue(mounts.none { it.destination in setOf("/dev", "/proc", "/sys") })
    }

    @Test
    fun `the data and configuration binds are present`() {
        val destinations =
            RunscLauncher
                .bindMounts(ProotLauncher.binds(context))
                .map {
                    it.destination
                }.toSet()
        val required =
            listOf(
                "/home/apps",
                "/usr/local",
                "/opt",
                "/etc/vyzorix",
                "/etc/resolv.conf",
                "/tmp/android.sock",
            )

        for (path in required) {
            assertTrue("missing $path", path in destinations)
        }
    }

    @Test
    fun `a directory bind is recursive and a file bind is not`() {
        val directory = File(context.filesDir, "conformance-dir").apply { mkdirs() }
        val file = File(context.filesDir, "conformance-file").apply { writeText("x") }

        val mounts =
            RunscLauncher.bindMounts(
                listOf("${directory.absolutePath}:/dir", "${file.absolutePath}:/file"),
            )

        assertTrue(mounts.first { it.destination == "/dir" }.recursive)
        assertFalse(mounts.first { it.destination == "/file" }.recursive)
    }

    @Test
    fun `the device's read-only trees are mounted read-only`() {
        val mount = RunscLauncher.bindMounts(listOf("/system:/android/system")).single()

        assertTrue(mount.readOnly)
    }

    @Test
    fun `the supervisor and the shell use one rootfs for the effective runtime`() {
        assertEquals(
            ProotLauncher.rootfs(context),
            ContainerLauncher.rootfsFor(context, ContainerRuntime.PROOT, tierInstalled = false),
        )
        assertEquals(
            ContainerTier.root(context),
            ContainerLauncher.rootfsFor(context, ContainerRuntime.RUNSC, tierInstalled = true),
        )
        assertEquals(
            ProotLauncher.rootfs(context),
            ContainerLauncher.rootfsFor(context, ContainerRuntime.RUNSC, tierInstalled = false),
        )
    }

    @Test
    fun `the runsc bundle is rooted at the tree the supervisor uses`() {
        RunscLauncher.writeBundle(context, listOf("/bin/bash"), emptyList(), "/")
        val spec = JSONObject(File(RunscLauncher.bundleDir(context), "config.json").readText())

        assertEquals(
            ContainerTier.root(context).absolutePath,
            spec.getJSONObject("root").getString("path"),
        )
        assertEquals(
            ContainerTier.root(context).absolutePath,
            ContainerLauncher
                .rootfsFor(
                    context,
                    ContainerRuntime.RUNSC,
                    tierInstalled = true,
                ).absolutePath,
        )
    }
}
