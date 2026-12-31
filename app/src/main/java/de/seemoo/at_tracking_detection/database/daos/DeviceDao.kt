package de.seemoo.at_tracking_detection.database.daos

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RewriteQueriesToDropUnusedColumns
import androidx.room.Transaction
import androidx.room.Update
import de.seemoo.at_tracking_detection.database.models.device.BaseDevice
import de.seemoo.at_tracking_detection.database.models.device.DeviceType
import de.seemoo.at_tracking_detection.database.relations.DeviceBeaconNotification
import kotlinx.coroutines.flow.Flow
import java.time.LocalDateTime

@Dao
interface DeviceDao {
    @Query("SELECT * FROM device ORDER BY hearted DESC, lastSeen DESC")
    fun getAll(): Flow<List<BaseDevice>>

    @Query("SELECT * FROM device WHERE lastSeen >= :since ORDER BY hearted DESC, lastSeen DESC")
    fun getAllSince(since: LocalDateTime): Flow<List<BaseDevice>>

    @Query("SELECT * FROM device WHERE lastSeen >= :since AND notificationSent == 1 ORDER BY hearted DESC, lastSeen DESC")
    fun getAllNotificationSinceFlow(since: LocalDateTime): Flow<List<BaseDevice>>

    @Query("SELECT * FROM device WHERE lastSeen >= :since AND notificationSent == 1 ORDER BY hearted DESC, lastSeen DESC")
    fun getAllNotificationSince(since: LocalDateTime): List<BaseDevice>

    @Query("SELECT * FROM device WHERE lastSeen >= :since AND notificationSent == 1 AND `ignore` == 0 ORDER BY hearted DESC, lastSeen DESC")
    fun getAllTrackingDevicesNotIgnoredSince(since: LocalDateTime): List<BaseDevice>

    @Query("SELECT COUNT(*) FROM device WHERE lastSeen >= :since AND notificationSent == 1 AND `ignore` == 0 AND safeTracker == 0")
    fun getAllTrackingDevicesNotIgnoredSinceCount(since: LocalDateTime): Flow<Int>

    @Query("SELECT COUNT(*) FROM device WHERE lastSeen >= :since AND notificationSent == 1")
    fun trackingDevicesCount(since: LocalDateTime): Flow<Int>

    @Query("SELECT * FROM device WHERE `ignore` == 1 ORDER BY hearted DESC, lastSeen DESC")
    fun getIgnored(): Flow<List<BaseDevice>>

    @Query("SELECT * FROM device WHERE `ignore` == 1 ORDER BY hearted DESC, lastSeen DESC")
    fun getIgnoredSync(): List<BaseDevice>

    @Query("SELECT * FROM device ORDER BY hearted DESC, lastSeen DESC")
    fun getAllSync(): List<BaseDevice>

    @Query("SELECT DISTINCT d.* FROM device d INNER JOIN beacon b ON d.address = b.deviceAddress WHERE b.receivedAt >= :from AND b.receivedAt <= :to ORDER BY d.lastSeen DESC")
    fun getDevicesForBeaconsInRange(from: LocalDateTime, to: LocalDateTime): List<BaseDevice>

    @Query("SELECT MIN(firstDiscovery) FROM device")
    fun getEarliestDeviceDate(): String?

    @Query("SELECT * FROM device WHERE address LIKE :address ORDER BY deviceId LIMIT 1")
    fun getByAddress(address: String): BaseDevice?

    @Query("DELETE FROM device WHERE address LIKE :address")
    suspend fun remove(address: String)

    @Query("UPDATE device SET `ignore` = :state WHERE address = :address")
    suspend fun setIgnoreFlag(address: String, state: Boolean)

    @Query("""
        UPDATE device SET name = COALESCE(:name, name),
            subDeviceType = COALESCE(:subDeviceType, subDeviceType),
            deviceType = COALESCE(:deviceType, deviceType)
        WHERE deviceId = (
            SELECT deviceId FROM device WHERE address COLLATE NOCASE = :address
            ORDER BY deviceId LIMIT 1
        )
    """)
    suspend fun updateDetection(address: String, name: String?, subDeviceType: String?, deviceType: DeviceType?): Int

    @Query("SELECT COUNT(*) FROM device WHERE safeTracker == 0")
    fun getTotalCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM device WHERE lastSeen >= :since AND safeTracker == 0")
    fun getCountNotTracking(since: LocalDateTime): Flow<Int>

    @Query("SELECT COUNT(*) FROM device WHERE `ignore` == 1 AND safeTracker == 0")
    fun getCountIgnored(): Flow<Int>

    @Query("SELECT COUNT(*) FROM device WHERE firstDiscovery >= :since AND safeTracker == 0")
    fun getTotalCountChange(since: LocalDateTime): Flow<Int>

    @Query("SELECT COUNT(*) FROM device WHERE lastSeen >= :since AND safeTracker == 0")
    fun getCurrentlyMonitored(since: LocalDateTime): Flow<Int>

    @Query("SELECT COUNT(*) FROM device WHERE lastSeen >= :since AND deviceType = :deviceType AND safeTracker == 0")
    fun getCountForType(deviceType: String, since: LocalDateTime): Flow<Int>

    @Query("SELECT COUNT(*) FROM device WHERE lastSeen >= :since AND (deviceType = :deviceType1 OR deviceType = :deviceType2) AND safeTracker == 0")
    fun getCountForTypes(deviceType1: String, deviceType2: String, since: LocalDateTime): Flow<Int>

    @Query("SELECT COUNT(DISTINCT(location.locationId)) FROM device, location, beacon WHERE beacon.locationId = location.locationId AND beacon.deviceAddress = device.address AND beacon.locationId != 0 AND device.address = :deviceAddress AND device.lastSeen >= :since")
    fun getNumberOfLocationsForDevice(deviceAddress: String, since: LocalDateTime): Int

    @Query("SELECT COUNT(DISTINCT(location.locationId)) FROM device, location, beacon WHERE beacon.locationId = location.locationId AND beacon.deviceAddress = device.address AND beacon.locationId != 0 AND device.address = :deviceAddress AND accuracy is not NULL AND accuracy <= :maxAccuracy AND device.lastSeen >= :since")
    fun getNumberOfLocationsForWithAccuracyLimitDevice(deviceAddress: String, maxAccuracy: Float, since: LocalDateTime): Int

    @Query("SELECT riskLevel FROM device WHERE address = :deviceAddress")
    fun getCachedRiskLevel(deviceAddress: String): Int

    @Query("SELECT lastCalculatedRiskDate FROM device WHERE address = :deviceAddress")
    fun getLastCachedRiskLevelDate(deviceAddress: String): LocalDateTime?

    @Query("UPDATE device SET riskLevel = :riskLevel, lastCalculatedRiskDate = :lastCalculatedRiskDate WHERE address == :deviceAddress")
    fun updateRiskLevelCache(deviceAddress: String, riskLevel: Int, lastCalculatedRiskDate: LocalDateTime)

    @Query("""
    SELECT * FROM device
    WHERE device.deviceType = :deviceType
    AND additionalData = :additionalData
    AND device.lastSeen BETWEEN :since AND :until
    ORDER BY lastSeen DESC
    LIMIT 1 
    """)
    fun getDeviceWithRecentBeacon(deviceType: String, additionalData: String, since: LocalDateTime, until: LocalDateTime): BaseDevice?

    @Transaction
    @RewriteQueriesToDropUnusedColumns
    @Query("SELECT * FROM device WHERE lastSeen >= :dateTime")
    suspend fun getDeviceBeaconsSince(dateTime: LocalDateTime): List<DeviceBeaconNotification>

    @Transaction
    @RewriteQueriesToDropUnusedColumns
    @Query("SELECT * FROM device")
    suspend fun getDeviceBeacons(): List<DeviceBeaconNotification>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(vararg baseDevices: BaseDevice)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(baseDevice: BaseDevice): Long

    @Update
    suspend fun update(baseDevice: BaseDevice)

    @Delete
    suspend fun deleteDevice(baseDevice: BaseDevice)

    @Delete
    suspend fun deleteDevices(baseDevices: List<BaseDevice>)

    @Query("SELECT * FROM device WHERE lastSeen < :since")
    fun getDevicesOlderThan(since: LocalDateTime): List<BaseDevice>

    @Query("SELECT * FROM device WHERE lastSeen < :since AND notificationSent == 0")
    fun getDevicesOlderThanWithoutNotifications(since: LocalDateTime): List<BaseDevice>

    @Query("SELECT * FROM device WHERE deviceType = :deviceType AND additionalData = :connectionState AND lastSeen < :olderThan AND riskLevel = 0 AND notificationSent = 0")
    fun getDevicesWithDeviceTypeAndConnectionState(
        deviceType: String,
        connectionState: String,
        olderThan: LocalDateTime
    ): List<BaseDevice>

    @Query("SELECT * FROM device WHERE alternativeIdentifier = :alternativeIdentifier LIMIT 1")
    fun getDeviceWithAlternativeIdentifier(alternativeIdentifier: String): BaseDevice?

    @Query("SELECT * FROM device WHERE deviceType = :deviceType AND lastSeen >= :since AND connectable = :connectableState ORDER BY lastSeen DESC LIMIT 1")
    fun getDeviceWithConnectableStateSince(deviceType: String, since: LocalDateTime, connectableState: Boolean): BaseDevice?

    @Query("SELECT * FROM device WHERE address LIKE :address ORDER BY deviceId LIMIT 1")
    fun observeByAddress(address: String): Flow<BaseDevice?>

    @Query("SELECT * FROM device WHERE deviceId IN (:ids)")
    fun observeByIds(ids: List<Int>): Flow<List<BaseDevice>>

    // Scan identifiers are ASCII MAC addresses or hex strings. Match LIKE's case folding.
    @Query("SELECT * FROM device WHERE address COLLATE NOCASE IN (:addresses) ORDER BY deviceId DESC")
    fun observeScanDevices(addresses: List<String>): Flow<List<BaseDevice>>

    @Query("SELECT COUNT(DISTINCT device.address) FROM device INNER JOIN beacon ON device.address = beacon.deviceAddress WHERE beacon.locationId = :locationId AND beacon.receivedAt >= :since")
    fun getDeviceCountAtLocation(locationId: Int, since: LocalDateTime): Int

    @RewriteQueriesToDropUnusedColumns
    @Query("SELECT * FROM device INNER JOIN beacon ON device.address = beacon.deviceAddress WHERE beacon.locationId = :locationId AND beacon.receivedAt >= :since GROUP BY device.address ORDER BY MAX(beacon.receivedAt) DESC")
    fun getDevicesAtLocation(locationId: Int, since: LocalDateTime): List<BaseDevice>
}