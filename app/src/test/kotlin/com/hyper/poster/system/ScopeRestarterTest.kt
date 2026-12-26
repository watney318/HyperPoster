package com.hyper.poster.system

import com.hyper.poster.ipc.HyperPosterContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopeRestarterTest {

    @Test
    fun ordersSystemUiLastInBatchRestart() {
        val input = listOf(
            HyperPosterContract.PROCESS_SYSTEMUI,
            HyperPosterContract.PROCESS_MIWALLPAPER,
            HyperPosterContract.PROCESS_MIUI_AOD,
        )
        val ordered = ScopeRestarter.orderPackagesSystemUiLast(input)
        assertEquals(HyperPosterContract.PROCESS_SYSTEMUI, ordered.last())
        assertEquals(3, ordered.size)
    }

    @Test
    fun killTreeSnippetMatchesSubprocessesAndHasPidofFallback() {
        val snippet = ScopeRestarter.killTreeSnippet(HyperPosterContract.PROCESS_MIUI_AOD)
        assertTrue(snippet.contains("pkill -f '^com.miui.aod(\$|:)'"))
        assertTrue(snippet.contains("pidof com.miui.aod"))
    }

    @Test
    fun batchCommandEndsWithTrueAndSystemUiLast() {
        val cmd = ScopeRestarter.buildBatchKillTreeCommand(
            listOf(
                HyperPosterContract.PROCESS_SYSTEMUI,
                HyperPosterContract.PROCESS_MIWALLPAPER,
                HyperPosterContract.PROCESS_MIUI_AOD,
            ),
        )
        val aodIdx = cmd.indexOf("com.miui.aod")
        val wpIdx = cmd.indexOf("com.miui.miwallpaper")
        val sysUiIdx = cmd.indexOf("com.android.systemui")
        assertTrue(aodIdx >= 0 && wpIdx >= 0 && sysUiIdx > aodIdx && sysUiIdx > wpIdx)
        assertTrue(cmd.endsWith("; true"))
    }
}
