package dev.animeshvarma.atropos

import dev.animeshvarma.atropos.util.ExportTimeoutReason
import dev.animeshvarma.atropos.util.exportTimeoutMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeoutException

class SaveAllErrorUiStateTest {

    @Test
    fun `save all failure reaches the ui state with chunks kept`() {
        val vm = AtroposViewModel()
        vm.saveAllFailed(IllegalStateException("muxer failed"))
        assertEquals("Save All failed: muxer failed. Raw chunks kept.", vm.uiState.value.saveAllError)
        vm.clearSaveAllError()
        assertNull(vm.uiState.value.saveAllError)
    }

    @Test
    fun `stall timeout message survives into the ui state`() {
        val vm = AtroposViewModel()
        val message = exportTimeoutMessage(ExportTimeoutReason.STALL, 30_000, 1_800_000)
        vm.saveAllFailed(TimeoutException(message))
        val state = vm.uiState.value.saveAllError
        assertTrue(state != null && state.contains("stalled", ignoreCase = true))
        assertTrue(state!!.contains("Raw chunks kept", ignoreCase = true))
    }

    @Test
    fun `ceiling timeout is distinguishable in the ui state`() {
        val vm = AtroposViewModel()
        val message = exportTimeoutMessage(ExportTimeoutReason.ABSOLUTE_CEILING, 0, 1_800_000)
        vm.saveAllFailed(TimeoutException(message))
        val state = vm.uiState.value.saveAllError
        assertTrue(state != null && state.contains("longer than", ignoreCase = true))
        assertTrue(state!!.contains("30-minute", ignoreCase = true))
    }
}
