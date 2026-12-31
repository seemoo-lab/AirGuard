package de.seemoo.at_tracking_detection.database.repository

import androidx.annotation.WorkerThread
import de.seemoo.at_tracking_detection.database.daos.DeviceDao
import de.seemoo.at_tracking_detection.database.models.device.BaseDevice
import de.seemoo.at_tracking_detection.database.models.device.ConnectionState
import de.seemoo.at_tracking_detection.database.models.device.DeviceType
import de.seemoo.at_tracking_detection.database.relations.DeviceBeaconNotification
import de.seemoo.at_tracking_detection.util.Utility
import de.seemoo.at_tracking_detection.util.risk.RiskLevelEvaluator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import java.time.LocalDateTime
import javax.inject.Inject

@WorkerThread
class DeviceRepository @Inject constructor(private val deviceDao: DeviceDao) {
    val devices: Flow<List<BaseDevice>> = deviceDao.getAll()

    suspend fun toggleHeart(address: String, hearted: Boolean) {
        val device = deviceDao.getByAddress(address) ?: return
        device.hearted = hearted
        deviceDao.update(device)
    }

    fun trackingDevicesSince(since: LocalDateTime) = deviceDao.getAllNotificationSince(since)

    fun trackingDevicesNotIgnoredSince(since: LocalDateTime) = deviceDao.getAllTrackingDevicesNotIgnoredSince(since)

    fun trackingDevicesNotIgnoredSinceCount(since: LocalDateTime) = deviceDao.getAllTrackingDevicesNotIgnoredSinceCount(since)

    fun getCachedRiskLevel(deviceAddress: String): Int = deviceDao.getCachedRiskLevel(deviceAddress)

    fun getLastCachedRiskLevelDate(deviceAddress: String): LocalDateTime? = deviceDao.getLastCachedRiskLevelDate(deviceAddress)

    fun updateRiskLevelCache(deviceAddress: String, riskLevel: Int, lastCalculatedRiskDate: LocalDateTime)
            = deviceDao.updateRiskLevelCache(deviceAddress, riskLevel, lastCalculatedRiskDate)

    // fun trackingDevicesSinceCount(since: LocalDateTime) = deviceDao.trackingDevicesCount(since)

    val totalCount: Flow<Int> = deviceDao.getTotalCount()

    fun totalDeviceCountChange(since: LocalDateTime): Flow<Int> =
        deviceDao.getTotalCountChange(since)

    fun devicesCurrentlyMonitored(since: LocalDateTime): Flow<Int> =
        deviceDao.getCurrentlyMonitored(since)

    // fun deviceCountSince(since: LocalDateTime): Flow<Int> = deviceDao.getCurrentlyMonitored(since)

    // val ignoredDevices: Flow<List<BaseDevice>> = deviceDao.getIgnored()

    val ignoredDevicesSync: List<BaseDevice> = deviceDao.getIgnoredSync()

    fun getDevicesForBeaconsInRange(from: LocalDateTime, to: LocalDateTime): List<BaseDevice> =
        deviceDao.getDevicesForBeaconsInRange(from, to)

    fun getDevice(deviceAddress: String): BaseDevice? = deviceDao.getByAddress(deviceAddress)

    fun observeDevice(deviceAddress: String): Flow<BaseDevice?> = deviceDao.observeByAddress(deviceAddress)

    fun observeScanDevices(idsByAddress: Map<String, Int?>): Flow<List<BaseDevice>> =
        observeScanRows(idsByAddress, deviceDao::observeByIds) { addresses ->
            if (addresses.size == 1) observeDevice(addresses.single()).map { listOfNotNull(it) }
            else deviceDao.observeScanDevices(addresses)
        }

    val countNotTracking = deviceDao.getCountNotTracking(RiskLevelEvaluator.relevantTrackingDateForRiskCalculation)

    val countIgnored = deviceDao.getCountIgnored()

    fun countForDeviceType(deviceType: DeviceType) = deviceDao.getCountForType(deviceType.name, RiskLevelEvaluator.relevantTrackingDateForRiskCalculation)

    fun getNumberOfLocationsForDeviceSince(deviceAddress: String, since: LocalDateTime): Int = deviceDao.getNumberOfLocationsForDevice(deviceAddress, since)

    fun getNumberOfLocationsForDeviceWithAccuracyLimitSince(deviceAddress: String, maxAccuracy: Float, since: LocalDateTime): Int = deviceDao.getNumberOfLocationsForWithAccuracyLimitDevice(deviceAddress, maxAccuracy, since)

    fun getDevicesOlderThan(since: LocalDateTime): List<BaseDevice> = deviceDao.getDevicesOlderThan(since)

    fun getDevicesOlderThanWithoutNotifications(since: LocalDateTime): List<BaseDevice> = deviceDao.getDevicesOlderThanWithoutNotifications(since)

    fun getDeviceWithRecentBeacon(deviceType: DeviceType, additionalData: String, since: LocalDateTime, until: LocalDateTime): BaseDevice? = deviceDao.getDeviceWithRecentBeacon(deviceType.name, additionalData, since, until)

    fun getDevicesWithDeviceTypeAndConnectionStateOlderThan(deviceType: DeviceType, connectionState: ConnectionState, olderThan: LocalDateTime): List<BaseDevice> = deviceDao.getDevicesWithDeviceTypeAndConnectionState(deviceType.name, Utility.connectionStateToString(connectionState), olderThan)

    fun getDeviceWithAlternativeIdentifier(alternativeIdentifier: String): BaseDevice? = deviceDao.getDeviceWithAlternativeIdentifier(alternativeIdentifier)

    fun getDeviceWithConnectableStateSince(deviceType: DeviceType, since: LocalDateTime, connectableState: Boolean): BaseDevice? = deviceDao.getDeviceWithConnectableStateSince(deviceType.name, since, connectableState)

    fun getDeviceCountAtLocation(locationId: Int, since: LocalDateTime): Int = deviceDao.getDeviceCountAtLocation(locationId, since)

    fun getDevicesAtLocation(locationId: Int, since: LocalDateTime): List<BaseDevice> = deviceDao.getDevicesAtLocation(locationId, since)

//    @WorkerThread
//    suspend fun getDeviceBeaconsSince(dateTime: String?): List<DeviceBeaconNotification> {
//        return if (dateTime != null) {
//            deviceDao.getDeviceBeaconsSince(LocalDateTime.parse(dateTime))
//        } else {
//            deviceDao.getDeviceBeacons()
//        }
//    }

    suspend fun getDeviceBeaconsSinceDate(dateTime: LocalDateTime?): List<DeviceBeaconNotification> {
        return if (dateTime != null) {
            deviceDao.getDeviceBeaconsSince(dateTime)
        } else {
            deviceDao.getDeviceBeacons()
        }
    }

    @WorkerThread
    suspend fun insert(baseDevice: BaseDevice) {
        deviceDao.insert(baseDevice)
    }

    @WorkerThread
    suspend fun updateDetection(address: String, name: String?, subDeviceType: String?, deviceType: DeviceType?): Boolean =
        deviceDao.updateDetection(address, name, subDeviceType, deviceType) > 0

    @WorkerThread
    suspend fun update(baseDevice: BaseDevice) {
        deviceDao.update(baseDevice)
    }

    @WorkerThread
    suspend fun setIgnoreFlag(deviceAddress: String, state: Boolean) {
        deviceDao.setIgnoreFlag(deviceAddress, state)
    }

    @WorkerThread
    suspend fun delete(baseDevice: BaseDevice) {
        deviceDao.deleteDevice(baseDevice)
    }

    @WorkerThread
    suspend fun deleteDevices(baseDevices: List<BaseDevice>) {
        deviceDao.deleteDevices(baseDevices)
    }
}

internal fun observeScanRows(
    idsByAddress: Map<String, Int?>,
    byId: (List<Int>) -> Flow<List<BaseDevice>>,
    byAddress: (List<String>) -> Flow<List<BaseDevice>>
): Flow<List<BaseDevice>> = flow {
    // Reuse the risk check's IDs only while they cover every visible address.
    val ids = idsByAddress.values.filterNotNull()
    if (ids.size == idsByAddress.size) {
        emitAll(byId(ids).takeWhile { devices ->
            devices.size == ids.size && devices.all { idsByAddress[it.address.lowercase()] == it.deviceId }
        })
    }

    // A missing or deleted device can appear under a different ID.
    emitAll(byAddress(idsByAddress.keys.toList()))
}
