package ai.learnharness.core.platform

import ai.learnharness.core.agent.prompts.PromptAssets
import ai.learnharness.core.net.HttpGet
import ai.learnharness.core.net.Net
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The platform bootstrap is load-bearing: it installs the prompt assets, the
 * filesystem seam, the SSE client and the catalog GET. Nothing called it on
 * Android, so the app ran instruction-less and reported "HttpJsonGet not
 * installed" the first time it tried to fetch models. This test pins the JVM
 * half of that contract (the Android half is the same `install()` shape), so a
 * future refactor that drops a seam fails here instead of on a device.
 */
class CorePlatformInstallTest {

    @Test
    fun installWiresEverySeam() {
        CorePlatform.install()

        assertTrue(PromptAssets.segments.isNotEmpty(), "prompt assets must load, or every agent runs instruction-less")
        assertTrue(Net.isInstalled, "the SSE client is how turns stream")
        assertTrue(HttpGet.isInstalled, "the catalog GET is how the model picker is populated")
    }
}
