package com.vyzorix.connector.update

import com.vyzorix.service.AssetInstallStage
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The runner is the device half of the assets page, so the behaviours pinned here are
 * the ones the user sees: a healthy copy is not downloaded twice, every stage is
 * reported, a failure keeps the bytes and is resumable, and a pause keeps its percent.
 */
class AssetInstallRunnerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun request(
        kind: String = "adb",
        name: String = "adb-arm64.tar.gz",
        sha256: String = "abc123",
        size: Long = 4,
    ) = AssetInstallRequest(
        kind = kind,
        name = name,
        url = "https://example/$name",
        sha256 = sha256,
        sizeBytes = size,
        arch = "arm64",
        version = "runtime-assets",
    )

    private class Recorder {
        val stages = mutableListOf<AssetInstallStage>()
        val details = mutableListOf<String>()
        val states = mutableListOf<AssetInstallState>()

        fun onState(state: AssetInstallState) {
            states += state
            stages += state.stage
            details += state.detail
        }
    }

    private fun runner(
        recorder: Recorder,
        downloader: AssetDownloader,
        applier: AssetApplier = AssetApplier { _, _ -> },
        installed: InstalledAssetLookup = InstalledAssetLookup { null },
        executor: Executor = Executor { it.run() },
    ) = AssetInstallRunner(
        downloader = downloader,
        applier = applier,
        installed = installed,
        stagingDir = temporary.newFolder("staging"),
        executor = executor,
        onState = recorder::onState,
    )

    private fun writesBytes(bytes: String = "data"): AssetDownloader =
        AssetDownloader { _, destination, onProgress, _ ->
            destination.writeBytes(bytes.toByteArray())
            onProgress(100)
            destination
        }

    @Test
    fun `a healthy copy of the same bytes is skipped without a download`() {
        val recorder = Recorder()
        var downloads = 0
        val lookup =
            InstalledAssetLookup {
                InstalledAsset(
                    "adb",
                    "adb-arm64.tar.gz",
                    "runtime-assets",
                    "abc123",
                    healthy = true,
                )
            }
        val runner =
            runner(
                recorder,
                AssetDownloader { _, _, _, _ ->
                    downloads++
                    throw AssertionError("a healthy asset must not be downloaded")
                },
                installed = lookup,
            )

        assertTrue(runner.start(request()))

        assertEquals(
            listOf(
                AssetInstallStage.QUEUED,
                AssetInstallStage.CHECKING,
                AssetInstallStage.SKIPPED,
            ),
            recorder.stages,
        )
        assertEquals(0, downloads)
        assertTrue(recorder.details.last().contains("already installed"))
    }

    @Test
    fun `a present but unhealthy asset is downloaded again`() {
        val recorder = Recorder()
        var downloads = 0
        val lookup =
            InstalledAssetLookup {
                InstalledAsset(
                    "adb",
                    "adb-arm64.tar.gz",
                    "runtime-assets",
                    "abc123",
                    healthy = false,
                )
            }
        val runner =
            runner(
                recorder,
                AssetDownloader { _, destination, _, _ ->
                    downloads++
                    destination.writeBytes(byteArrayOf(1))
                    destination
                },
                installed = lookup,
            )

        runner.start(request())

        assertEquals(1, downloads)
        assertEquals(AssetInstallStage.READY, recorder.stages.last())
    }

    @Test
    fun `a different sha is an update and is downloaded`() {
        val recorder = Recorder()
        val lookup =
            InstalledAssetLookup {
                InstalledAsset("adb", "old", "runtime-assets", "older-sha", healthy = true)
            }
        val runner = runner(recorder, writesBytes(), installed = lookup)

        runner.start(request(sha256 = "new-sha"))

        assertEquals(AssetInstallStage.READY, recorder.stages.last())
    }

    @Test
    fun `every stage is reported in order and the asset is applied`() {
        val recorder = Recorder()
        var applied: File? = null
        val runner =
            runner(
                recorder,
                writesBytes(),
                applier = AssetApplier { file, _ -> applied = file },
            )

        runner.start(request())

        assertEquals(
            listOf(
                AssetInstallStage.QUEUED,
                AssetInstallStage.CHECKING,
                AssetInstallStage.DOWNLOADING,
                AssetInstallStage.DOWNLOADING,
                AssetInstallStage.VERIFYING,
                AssetInstallStage.EXTRACTING,
                AssetInstallStage.READY,
            ),
            recorder.stages,
        )
        assertTrue("the verified file must reach the applier", applied?.exists() == true)
    }

    @Test
    fun `a failed download reports the reason and is resumable`() {
        val recorder = Recorder()
        val runner =
            runner(
                recorder,
                AssetDownloader { _, _, _, _ -> throw IOException("network went away") },
            )

        runner.start(request())

        assertEquals(AssetInstallStage.FAILED, recorder.stages.last())
        assertTrue(recorder.details.last().contains("network went away"))
        assertTrue(runner.state()?.resumable == true)
    }

    @Test
    fun `resume continues the last failed install`() {
        val recorder = Recorder()
        var attempts = 0
        val runner =
            runner(
                recorder,
                AssetDownloader { _, destination, _, _ ->
                    attempts++
                    if (attempts == 1) throw IOException("first attempt failed")
                    destination.writeBytes(byteArrayOf(1))
                    destination
                },
            )

        runner.start(request())
        assertEquals(AssetInstallStage.FAILED, recorder.stages.last())

        assertTrue("a failed install must be resumable", runner.resume())

        assertEquals(2, attempts)
        assertEquals(AssetInstallStage.READY, recorder.stages.last())
    }

    @Test
    fun `pause stops the download and keeps the percentage reached`() {
        val recorder = Recorder()
        lateinit var runner: AssetInstallRunner
        // Pause from the state callback, the way the notification's Pause button does.
        runner =
            AssetInstallRunner(
                downloader =
                    AssetDownloader { _, _, onProgress, cancelled ->
                        onProgress(42)
                        if (!cancelled()) throw AssertionError("pause was not observed")
                        throw IOException("install paused")
                    },
                applier = AssetApplier { _, _ -> },
                installed = InstalledAssetLookup { null },
                stagingDir = temporary.newFolder("staging2"),
                executor = Executor { it.run() },
                onState = { state ->
                    recorder.onState(state)
                    if (state.stage == AssetInstallStage.DOWNLOADING) runner.pause()
                },
            )

        runner.start(request())

        assertEquals(AssetInstallStage.PAUSED, recorder.stages.last())
        assertEquals(
            "the progress bar must keep the percent reached",
            42,
            recorder.states.last().percent,
        )
        assertTrue(runner.state()?.resumable == true)
    }

    @Test
    fun `a second start is refused while an install is queued`() {
        val recorder = Recorder()
        val queued = mutableListOf<Runnable>()
        val runner = runner(recorder, writesBytes(), executor = Executor { queued += it })

        assertTrue(runner.start(request()))
        assertFalse("only one install at a time", runner.start(request()))

        queued.forEach { it.run() }
        assertEquals(AssetInstallStage.READY, recorder.stages.last())
    }

    @Test
    fun `a rejected executor does not wedge the runner`() {
        val recorder = Recorder()
        var reject = true
        val executor =
            Executor {
                if (reject) throw RejectedExecutionException("busy")
                it.run()
            }
        val runner = runner(recorder, writesBytes(), executor = executor)

        runner.start(request())
        assertEquals(AssetInstallStage.FAILED, recorder.stages.last())

        reject = false
        assertTrue("a failed dispatch must release the runner", runner.start(request()))
        assertEquals(AssetInstallStage.READY, recorder.stages.last())
    }

    @Test
    fun `an asset name with a path is reduced to its basename`() {
        val recorder = Recorder()
        var staged: File? = null
        val runner =
            runner(
                recorder,
                AssetDownloader { _, destination, _, _ ->
                    staged = destination
                    destination.writeBytes(byteArrayOf(1))
                    destination
                },
            )

        runner.start(request(name = "../../files/evil.tar.gz"))

        assertEquals("evil.tar.gz", staged?.name)
        assertEquals(
            temporary.root.resolve("staging").canonicalFile,
            staged?.parentFile?.canonicalFile,
        )
    }

    @Test
    fun `a name of dot dot is refused rather than escaping staging`() {
        val recorder = Recorder()
        val runner = runner(recorder, writesBytes())

        runner.start(request(name = ".."))

        assertEquals(AssetInstallStage.FAILED, recorder.stages.last())
        assertTrue(recorder.details.last().contains("invalid asset name"))
    }
}
