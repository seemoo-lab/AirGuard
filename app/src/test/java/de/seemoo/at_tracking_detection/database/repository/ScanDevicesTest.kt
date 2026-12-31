package de.seemoo.at_tracking_detection.database.repository

import de.seemoo.at_tracking_detection.database.models.device.BaseDevice
import de.seemoo.at_tracking_detection.database.models.device.DeviceType
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class ScanDevicesTest {
    private val now = LocalDateTime.now()
    private val device = BaseDevice("AA", false, true, null, now, now, DeviceType.UNKNOWN).copy(deviceId = 1)

    @Test
    fun tracksEditsByIdAndFindsReplacementByAddress() = runTest {
        val renamed = device.copy(name = "Keys")
        val replacement = device.copy(deviceId = 2)
        val rows = observeScanRows(mapOf("aa" to 1), byId = { ids ->
            assertEquals(listOf(1), ids)
            flowOf(listOf(device), listOf(renamed), emptyList(), listOf(device))
        }, byAddress = { addresses ->
            assertEquals(listOf("aa"), addresses)
            flowOf(emptyList(), listOf(replacement))
        })
        assertEquals(listOf(listOf(device), listOf(renamed), emptyList(), listOf(replacement)), rows.toList())
    }

    @Test
    fun mismatchedAddressFallsBackBeforeEmitting() = runTest {
        val rows = observeScanRows(mapOf("aa" to 1),
            byId = { flowOf(listOf(device.copy(address = "BB"))) },
            byAddress = { flowOf(emptyList()) }
        )
        assertEquals(listOf(emptyList<BaseDevice>()), rows.toList())
    }

    @Test
    fun missingIdKeepsTheWholeBatchObservableByAddress() = runTest {
        val both = listOf(device, device.copy(deviceId = 2, address = "BB"))
        val rows = observeScanRows(mapOf("aa" to 1, "bb" to null), byId = {
            error("Cannot observe a partial set of IDs")
        }, byAddress = { addresses ->
            assertEquals(listOf("aa", "bb"), addresses)
            flowOf(listOf(device), both)
        })
        assertEquals(listOf(listOf(device), both), rows.toList())
    }
}
