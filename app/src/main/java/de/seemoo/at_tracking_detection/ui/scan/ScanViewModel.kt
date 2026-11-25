package de.seemoo.at_tracking_detection.ui.scan

import android.bluetooth.le.ScanResult
import androidx.lifecycle.LiveData
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.seemoo.at_tracking_detection.database.models.device.BaseDevice
import de.seemoo.at_tracking_detection.database.models.device.DeviceManager
import de.seemoo.at_tracking_detection.database.models.device.DeviceType
import de.seemoo.at_tracking_detection.database.models.device.DeviceType.Companion.getAllowedDeviceTypesFromSettings
import de.seemoo.at_tracking_detection.database.models.device.types.AppleDeviceType
import de.seemoo.at_tracking_detection.database.models.device.types.GoogleFindMyNetwork
import de.seemoo.at_tracking_detection.database.models.device.types.SamsungTrackerType
import de.seemoo.at_tracking_detection.database.repository.BeaconRepository
import de.seemoo.at_tracking_detection.database.repository.DeviceRepository
import de.seemoo.at_tracking_detection.detection.BackgroundBluetoothScanner
import de.seemoo.at_tracking_detection.detection.BackgroundBluetoothScanner.TIME_BETWEEN_BEACONS
import de.seemoo.at_tracking_detection.detection.ImmediateNotificationEvaluator
import de.seemoo.at_tracking_detection.detection.LocationProvider
import de.seemoo.at_tracking_detection.util.SharedPrefs
import de.seemoo.at_tracking_detection.util.Utility
import de.seemoo.at_tracking_detection.util.Utility.LocationLogger
import de.seemoo.at_tracking_detection.util.ble.BLEScanner
import de.seemoo.at_tracking_detection.util.ble.DeviceSubTypeDetector
import de.seemoo.at_tracking_detection.util.privacyPrint
import de.seemoo.at_tracking_detection.util.risk.RiskLevelEvaluator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.time.LocalDateTime
import javax.inject.Inject

@HiltViewModel
class ScanViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    private val beaconRepository: BeaconRepository,
    private val locationProvider: LocationProvider,
) : ViewModel() {
    val bluetoothDeviceListHighRisk = MutableLiveData<MutableList<ScanResultWrapper>>()
    val bluetoothDeviceListLowRisk = MutableLiveData<MutableList<ScanResultWrapper>>()

    val advancedMode = MutableLiveData<Boolean>(SharedPrefs.advancedMode)

    // Unsorted list, visible list gets calculated from this
    private val _highRiskBase = mutableListOf<ScanResultWrapper>()
    private val _lowRiskBase = mutableListOf<ScanResultWrapper>()

    val sortOrder = MutableLiveData(ScanSortOrder.BY_APPEARANCE)

    val scanFinished = MutableLiveData(false)

    val bluetoothEnabled = MutableLiveData(true)
    val locationEnabled = MutableLiveData(true)
    val canScan: LiveData<Boolean> = MediatorLiveData<Boolean>().apply {
        fun update() {
            val bt = bluetoothEnabled.value == true
            val loc = locationEnabled.value == true
            this.value = bt && loc
        }
        addSource(bluetoothEnabled) { update() }
        addSource(locationEnabled) { update() }
    }

    private val btListener = object : de.seemoo.at_tracking_detection.util.ble.BluetoothStateMonitor.Listener {
        override fun onBluetoothStateChanged(enabled: Boolean) {
            bluetoothEnabled.postValue(enabled)
            if (!enabled) {
                // Stop any running scan immediately if Bluetooth turns off
                stopForegroundScanIfAny()
            }
        }
    }

    init {
        // Initial values: query system state synchronously
        bluetoothDeviceListHighRisk.value = mutableListOf()
        bluetoothDeviceListLowRisk.value = mutableListOf()

        val btOn = de.seemoo.at_tracking_detection.util.ble.BluetoothStateMonitor.isBluetoothEnabled()
        bluetoothEnabled.value = btOn

        val locOn = de.seemoo.at_tracking_detection.util.ble.LocationStateMonitor.isLocationEnabled()
        locationEnabled.value = locOn
    }

    fun startMonitoringSystemToggles() {
        de.seemoo.at_tracking_detection.util.ble.BluetoothStateMonitor.addListener(btListener)
        refreshBluetoothState()
        // Refresh location state whenever the view becomes visible
        locationEnabled.postValue(
            de.seemoo.at_tracking_detection.util.ble.LocationStateMonitor.isLocationEnabled()
        )
    }

    fun stopMonitoringSystemToggles() {
        de.seemoo.at_tracking_detection.util.ble.BluetoothStateMonitor.removeListener(btListener)
    }

    fun refreshLocationState() {
        val locOn = de.seemoo.at_tracking_detection.util.ble.LocationStateMonitor.isLocationEnabled()
        val previous = locationEnabled.value
        locationEnabled.postValue(locOn)
        if (previous == true && !locOn) {
            // Stop any running scan immediately if Location becomes off and your feature requires it
            stopForegroundScanIfAny()
        }
    }

    fun refreshBluetoothState() {
        val btOn = de.seemoo.at_tracking_detection.util.ble.BluetoothStateMonitor.isBluetoothEnabled()
        val previous = bluetoothEnabled.value
        bluetoothEnabled.postValue(btOn)
        if (previous == true && !btOn) {
            stopForegroundScanIfAny()
        }
    }

    private fun stopForegroundScanIfAny() {
        // Foreground BLEScanner is your UI-time scanner; stop via orchestrator safely
        try {
            BLEScanner.unregisterAllForViewModelStop()
        } catch (_: Throwable) { /* ignore */ }
        try {
            de.seemoo.at_tracking_detection.util.ble.ScanOrchestrator.stopScan("ScanViewModel", null)
        } catch (_: Throwable) { /* ignore */ }
    }


    // Return sorted list
    private fun applySort(list: List<ScanResultWrapper>): MutableList<ScanResultWrapper> {
        return when (sortOrder.value ?: ScanSortOrder.BY_APPEARANCE) {
            ScanSortOrder.BY_APPEARANCE -> list.toMutableList()
            ScanSortOrder.BY_NAME -> list.sortedBy {
                it.advertisedName ?: it.deviceName ?: DeviceType.userReadableNameDefault(it.deviceType)
            }.toMutableList()
            ScanSortOrder.BY_SIGNAL_STRENGTH -> list.sortedByDescending { it.rssiValue }.toMutableList()
        }
    }

    fun setSortOrder(order: ScanSortOrder) {
        sortOrder.value = order
        bluetoothDeviceListHighRisk.value = applySort(_highRiskBase)
        bluetoothDeviceListLowRisk.value = applySort(_lowRiskBase)
    }

    fun addScanResult(scanResult: ScanResult): ScanResultWrapper {
        val wrappedScanResult = ScanResultWrapper(scanResult)

        viewModelScope.launch(Dispatchers.IO) {
            val validDeviceTypes = getAllowedDeviceTypesFromSettings()

            if (wrappedScanResult.deviceType !in validDeviceTypes) {
                // If device not selected in settings then do not add ScanResult to list or database
                return@launch
            } else if (wrappedScanResult.deviceType == DeviceType.GOOGLE_FIND_MY_NETWORK) {
                // If a Google Tracker is a phone or a tracker can be determined while the scan is happening without the need to connect to said tracker
                val googleSubType = GoogleFindMyNetwork.getSubType(wrappedScanResult)
                DeviceSubTypeDetector.googleSubDeviceTypeMap[wrappedScanResult.uniqueIdentifier] = googleSubType
            } else if (wrappedScanResult.deviceType == DeviceType.SAMSUNG_TRACKER && wrappedScanResult.advertisedName == "Smart Tag2") {
                // The SmartTag 2 sometimes advertises its Name, so we can set the subtype directly here
                DeviceSubTypeDetector.samsungSubDeviceTypeMap[wrappedScanResult.uniqueIdentifier] = SamsungTrackerType.SMART_TAG_2
            }

            val isAppleType = wrappedScanResult.deviceType == DeviceType.APPLE
            val existingDeviceBeforeInsert = deviceRepository.getDevice(wrappedScanResult.uniqueIdentifier)
            val isElementHighRiskBeforeInsert = isElementHighRisk(existingDeviceBeforeInsert, wrappedScanResult)

            // Do not store non-High-Risk Apple Devices in the database
            val shouldSaveToDb = !isAppleType || isElementHighRiskBeforeInsert

            val currentDate = LocalDateTime.now()
            if (shouldSaveToDb) {
                val beaconCountBefore = beaconRepository.getNumberOfBeaconsAddress(
                    deviceAddress = wrappedScanResult.uniqueIdentifier,
                    since = currentDate.minusMinutes(TIME_BETWEEN_BEACONS)
                )

                if (beaconCountBefore == 0) {
                    val skipDevice = Utility.getSkipDevice(wrappedScanResult.deviceType)
                    if (!skipDevice) {
                        // There was no beacon with the address saved in the last TIME_BETWEEN_BEACONS minutes
                        LocationLogger.log("ScanViewModel: Request Location from Manual Scan")
                        val location = locationProvider.getLastLocation()

                        if (location == null) {
                            LocationLogger.log("ScanViewModel: Location could not be retrieved, Location is null")
                        } else {
                            LocationLogger.log("ScanViewModel: Got Location: ${location.privacyPrint()}, Altitude: ${location.altitude}, Accuracy: ${location.accuracy}")
                        }

                        BackgroundBluetoothScanner.insertScanResult(
                            wrappedScanResult = wrappedScanResult,
                            latitude = location?.latitude,
                            longitude = location?.longitude,
                            altitude = location?.altitude,
                            accuracy = location?.accuracy,
                            discoveryDate = currentDate,
                        )
                    }
                }
            }

            val device: BaseDevice? = deviceRepository.getDevice(wrappedScanResult.uniqueIdentifier)
            wrappedScanResult.cachedDbDevice = device
            if (!shouldShowDeviceInUi(device, wrappedScanResult)) {
                return@launch
            }
            val isElementHighRisk = isElementHighRisk(device, wrappedScanResult)

            withContext(Dispatchers.Main) {
                if (scanFinished.value == true) return@withContext

                if (isElementHighRisk) {
                    val existing = _highRiskBase.find { it.uniqueIdentifier == wrappedScanResult.uniqueIdentifier }
                    if (existing != null) {
                        existing.rssi.set(wrappedScanResult.rssi.get())
                        existing.rssiValue = wrappedScanResult.rssiValue
                        existing.txPower = wrappedScanResult.txPower
                        existing.isConnectable = wrappedScanResult.isConnectable
                        existing.cachedDbDevice = device
                        // If the new wrapper had its status set (e.g. by ScanFragment), update the existing one
                        if (wrappedScanResult.detectionStatus != ScanResultWrapper.DetectionStatus.IDLE) {
                            existing.detectionStatus = wrappedScanResult.detectionStatus
                        }
                    } else {
                        _highRiskBase.add(wrappedScanResult)
                    }
                } else {
                    val existing = _lowRiskBase.find { it.uniqueIdentifier == wrappedScanResult.uniqueIdentifier }
                    if (existing != null) {
                        existing.rssi.set(wrappedScanResult.rssi.get())
                        existing.rssiValue = wrappedScanResult.rssiValue
                        existing.txPower = wrappedScanResult.txPower
                        existing.isConnectable = wrappedScanResult.isConnectable
                        existing.cachedDbDevice = device
                        if (wrappedScanResult.detectionStatus != ScanResultWrapper.DetectionStatus.IDLE) {
                            existing.detectionStatus = wrappedScanResult.detectionStatus
                        }
                    } else {
                        _lowRiskBase.add(wrappedScanResult)
                    }
                }

                bluetoothDeviceListHighRisk.value = applySort(_highRiskBase)
                bluetoothDeviceListLowRisk.value = applySort(_lowRiskBase)
            }
        }

        val mfgHex = scanResult.scanRecord?.getManufacturerSpecificData(76)?.joinToString(" ") { "%02X".format(it) }
        Timber.d("Adding scan result ${scanResult.device.address} with unique identifier ${wrappedScanResult.uniqueIdentifier} (type=${wrappedScanResult.deviceType}, connectable=${scanResult.isConnectable}, rssi=${scanResult.rssi}, mfg4c=$mfgHex)")
        Timber.d(
            "status bytes: ${
                scanResult.scanRecord?.manufacturerSpecificData?.get(76)?.getOrNull(2)?.toString(2)
            }"
        )
        return wrappedScanResult
    }

    val isListEmpty: LiveData<Boolean> = MediatorLiveData<Boolean>().apply {
        // Function to update the isListEmpty LiveData
        fun update() {
            val highRiskEmpty = bluetoothDeviceListHighRisk.value?.isEmpty() != false
            val lowRiskEmpty = bluetoothDeviceListLowRisk.value?.isEmpty() != false
            this.value = highRiskEmpty && lowRiskEmpty
        }

        addSource(bluetoothDeviceListHighRisk) { update() }
        addSource(bluetoothDeviceListLowRisk) { update() }
    }

    val lowRiskIsEmpty: LiveData<Boolean> = MediatorLiveData<Boolean>().apply {
        // Function to update the isListEmpty LiveData
        fun update() {
            val lowRiskEmpty = bluetoothDeviceListLowRisk.value?.isEmpty() != false
            this.value = lowRiskEmpty
        }

        addSource(bluetoothDeviceListLowRisk) { update() }
    }

    private fun isResolvedAppleWatch(device: BaseDevice?, wrapper: ScanResultWrapper): Boolean {
        val uid = wrapper.uniqueIdentifier
        val modelId = DeviceSubTypeDetector.appleModelIdentifierMap[uid]
            ?: device?.additionalData
            ?: device?.alternativeIdentifier
        return DeviceSubTypeDetector.appleSubDeviceTypeMap[uid] == AppleDeviceType.APPLE_WATCH ||
            AppleDeviceType.stringToSubType(device?.subDeviceType) == AppleDeviceType.APPLE_WATCH ||
            AppleDeviceType.fromModelIdentifier(modelId) == AppleDeviceType.APPLE_WATCH
    }

    private fun shouldShowDeviceInUi(device: BaseDevice?, wrapper: ScanResultWrapper): Boolean =
        when (device?.deviceType ?: DeviceManager.getDeviceType(wrapper.scanResult)) {
            DeviceType.AIRPODS -> SharedPrefs.devicesFilter.contains("airpods")
            DeviceType.AIRTAG -> SharedPrefs.devicesFilter.contains("airtags")
            DeviceType.APPLE -> {
                if (SharedPrefs.isAppleWatchDetectionEnabled && isResolvedAppleWatch(device, wrapper)) {
                    true
                } else {
                    val isUserAllowedApple = SharedPrefs.devicesFilter.contains("apple_devices") &&
                        !Utility.getSkipDevice(DeviceType.APPLE)
                    isUserAllowedApple && !wrapper.isConnectable
                }
            }
            else -> true
        }

    fun updateDetectionStatus(uid: String, status: ScanResultWrapper.DetectionStatus) {
        viewModelScope.launch(Dispatchers.Main) {
            _highRiskBase.find { it.uniqueIdentifier == uid }?.detectionStatus = status
            _lowRiskBase.find { it.uniqueIdentifier == uid }?.detectionStatus = status
            bluetoothDeviceListHighRisk.value = applySort(_highRiskBase)
            bluetoothDeviceListLowRisk.value = applySort(_lowRiskBase)
        }
    }

    fun reevaluateDevice(wrapper: ScanResultWrapper, onComplete: (() -> Unit)? = null) {
        val uid = wrapper.uniqueIdentifier
        viewModelScope.launch(Dispatchers.IO) {
            val device = deviceRepository.getDevice(uid)
            wrapper.cachedDbDevice = device
            val shouldShow = shouldShowDeviceInUi(device, wrapper)
            val highRisk = shouldShow && isElementHighRisk(device, wrapper)

            withContext(Dispatchers.Main) {
                if (!shouldShow) {
                    _highRiskBase.removeAll { it.uniqueIdentifier == uid }
                    _lowRiskBase.removeAll { it.uniqueIdentifier == uid }
                } else {
                    val (target, other) = if (highRisk) _highRiskBase to _lowRiskBase else _lowRiskBase to _highRiskBase
                    other.removeAll { it.uniqueIdentifier == uid }
                    val existing = target.find { it.uniqueIdentifier == uid }
                    if (existing != null) {
                        existing.cachedDbDevice = device
                    } else {
                        target.add(wrapper)
                    }
                }

                bluetoothDeviceListHighRisk.value = applySort(_highRiskBase)
                bluetoothDeviceListLowRisk.value = applySort(_lowRiskBase)
                onComplete?.invoke()
            }
        }
    }

    fun isElementHighRisk(device: BaseDevice?, wrappedScanResult: ScanResultWrapper): Boolean {
        val isUnsafeConnectionState = wrappedScanResult.connectionState in DeviceManager.unsafeConnectionState
        val deviceIsIgnored = device?.ignore == true
        val deviceIsSafeTracker = device?.safeTracker == true
        val notificationSent = device?.notificationSent == true
        val notificationRecent = device?.lastNotificationSent?.isAfter(LocalDateTime.now().minusDays(RiskLevelEvaluator.RELEVANT_DAYS_RISK_LEVEL)) == true
        val riskLevelExistent = (device?.riskLevel ?: 0) > 0

        if (deviceIsIgnored || deviceIsSafeTracker) return false

        if (ImmediateNotificationEvaluator.isHighRiskImmediateThreat(device, wrappedScanResult)) {
            return true
        }

        return if (isUnsafeConnectionState) {
            // Every unsafeConnectionState is potentially high risk
            true
        } else if (notificationSent && notificationRecent) {
            // This case is relevant for the 15 minute algorithm
            true
        } else if (riskLevelExistent) {
            // This case is relevant for the 15 minute algorithm
            true
        } else {
            false
        }
    }
}