package de.seemoo.at_tracking_detection.detection

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import de.seemoo.at_tracking_detection.ATTrackingDetectionApplication
import de.seemoo.at_tracking_detection.BuildConfig
import de.seemoo.at_tracking_detection.database.models.Beacon
import de.seemoo.at_tracking_detection.database.models.Location
import de.seemoo.at_tracking_detection.database.models.Scan
import de.seemoo.at_tracking_detection.database.models.device.BaseDevice
import de.seemoo.at_tracking_detection.database.models.device.ConnectionState
import de.seemoo.at_tracking_detection.database.models.device.DeviceManager
import de.seemoo.at_tracking_detection.database.models.device.DeviceType
import de.seemoo.at_tracking_detection.database.models.device.types.GoogleFindMyNetwork
import de.seemoo.at_tracking_detection.database.models.device.types.GoogleFindMyNetworkType
import de.seemoo.at_tracking_detection.database.models.device.types.SamsungTracker
import de.seemoo.at_tracking_detection.database.models.device.types.SamsungTrackerType
import de.seemoo.at_tracking_detection.database.repository.ScanRepository
import de.seemoo.at_tracking_detection.notifications.NotificationService
import de.seemoo.at_tracking_detection.ui.scan.ScanResultWrapper
import de.seemoo.at_tracking_detection.util.SharedPrefs
import de.seemoo.at_tracking_detection.util.Utility
import de.seemoo.at_tracking_detection.util.Utility.LocationLogger
import de.seemoo.at_tracking_detection.util.ble.DeviceSubTypeDetector
import de.seemoo.at_tracking_detection.util.ble.ScanOrchestrator
import de.seemoo.at_tracking_detection.util.privacyPrint
import de.seemoo.at_tracking_detection.util.risk.RiskLevelEvaluator
import de.seemoo.at_tracking_detection.worker.BackgroundWorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds

object BackgroundBluetoothScanner {
    private var bluetoothAdapter: BluetoothAdapter? = null

    private var scanResultDictionary: ConcurrentHashMap<String, DiscoveredDevice> =
        ConcurrentHashMap()

    private var applicationContext: Context = ATTrackingDetectionApplication.getAppContext()

    // Mutexes for scheduling when adding to the database to avoid double entries
    private val insertScanResultMutex = Mutex()
    private val beaconMutex = Mutex()
    private val deviceMutex = Mutex()
    private val locationMutex = Mutex()

    var location: android.location.Location? = null
        set(value) {
            field = value
            if (value != null) {
                locationRetrievedCallback?.let { it() }
            }
        }

    private var locationRetrievedCallback: (() -> Unit)? = null

    private var locationFetchStarted: Long? = null

    val backgroundWorkScheduler: BackgroundWorkScheduler
        get() {
            return ATTrackingDetectionApplication.getCurrentApp()?.backgroundWorkScheduler
                ?: error("ATTrackingDetectionApplication not initialized")
        }

    val notificationService: NotificationService
        get() {
            return ATTrackingDetectionApplication.getCurrentApp()?.notificationService
                ?: error("ATTrackingDetectionApplication not initialized")
        }
    private val locationProvider: LocationProvider
        get() {
            return ATTrackingDetectionApplication.getCurrentApp()?.locationProvider
                ?: error("ATTrackingDetectionApplication not initialized")
        }

    private val scanRepository: ScanRepository
        get() {
            return ATTrackingDetectionApplication.getCurrentApp()?.scanRepository
                ?: error("ATTrackingDetectionApplication not initialized")
        }

    private var isScanning = false

    class BackgroundScanResults(
        var duration: Long,
        var scanMode: Int,
        var numberDevicesFound: Int,
        var failed: Boolean
    )

    suspend fun scanInBackground(startedFrom: String, ignoreDeactivatedSetting: Boolean = false): BackgroundScanResults {
        if (SharedPrefs.deactivateBackgroundScanning && !ignoreDeactivatedSetting) {
            Timber.d("Background scanning is deactivated")
            return BackgroundScanResults(0, 0, 0, false)
        }

        if (isScanning) {
            Timber.w("BackgroundBluetoothScanner scan already running")
            return BackgroundScanResults(0, 0, 0, true)
        }

        Timber.d("Starting BackgroundBluetoothScanner from $startedFrom")
        val scanMode = getScanMode()
        val scanId = scanRepository.insert(
            Scan(
                startDate = LocalDateTime.now(),
                isManual = false,
                scanMode = scanMode
            )
        )

        if (!Utility.checkBluetoothPermission()) {
            Timber.d("Permission to perform bluetooth scan missing")
            return BackgroundScanResults(0, 0, 0, true)
        }
        try {
            val bluetoothManager =
                applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = bluetoothManager.adapter
            bluetoothAdapter = adapter
            if (adapter == null) {
                Timber.e("BluetoothAdapter is null, cannot perform scan.")
                return BackgroundScanResults(0, 0, 0, true)
            } else if (!adapter.isEnabled) {
                Timber.e("Bluetooth is disabled, cannot perform scan.")
                return BackgroundScanResults(0, 0, 0, true)
            } else {
                val scanner = try { adapter.bluetoothLeScanner } catch (_: Throwable) { null }
                if (scanner == null) {
                    Timber.e("BLE is not supported on this device.")
                    return BackgroundScanResults(0, 0, 0, true)
                }
            }
        } catch (t: Throwable) {
            Timber.e(t, "BluetoothAdapter not found or BLE not supported!")
            return BackgroundScanResults(0, 0, 0, true)
        }

        scanResultDictionary = ConcurrentHashMap()
        isScanning = true
        location = null

        // Set a wake lock to keep the CPU running while we complete the scanning
        val powerManager =
            applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock: PowerManager.WakeLock? = powerManager.run {
            try {
                newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyApp::MyWakelockTag").apply {
                    acquire(5 * 60 * 1000L /*5 minutes*/)
                }
            } catch (e: SecurityException) {
                Timber.w("Failed to acquire wake lock: ${e.message}")
                null
            }
        }

        try {
            val useLocation = SharedPrefs.useLocationInTrackingDetection
            if (useLocation) {
                // Returns the last known location if this matches our requirements or starts new location updates
                locationFetchStarted = System.currentTimeMillis()
                location = locationProvider.lastKnownOrRequestLocationUpdates(
                    locationRequester = locationRequester,
                    timeoutMillis = LOCATION_UPDATE_MAX_TIME_MS - 2000L
                )
                if (location == null) {
                    Timber.e("Failed to retrieve location")
                }
            }

            // Starting BLE Scan
            Timber.d("Start Scanning for bluetooth le devices...")
            val scanSettings = ScanSettings.Builder().setScanMode(scanMode).build()

            SharedPrefs.isScanningInBackground = true
            try {
                // Use a process-wide static callback for background
                val callback = leScanCallback
                val filters = DeviceManager.scanFilter
                ScanOrchestrator.startScan(
                    callerTag = "BackgroundBluetoothScanner",
                    filters = filters,
                    settings = scanSettings,
                    callback = callback,
                    allowReplaceExisting = true,
                    priority = ScanOrchestrator.Priority.MEDIUM
                )
            } catch (t: Throwable) {
                Timber.e(t, "Failed to request scan start")
                return BackgroundScanResults(0, 0, 0, true)
            }

            val scanDuration: Long = getScanDuration()
            delay(scanDuration.milliseconds)

            // Stop scan via orchestrator
            ScanOrchestrator.stopScan("BackgroundBluetoothScanner", leScanCallback)

            Timber.d("Scanning for bluetooth le devices stopped!. Discovered ${scanResultDictionary.size} devices")

            //Waiting for updated location to come in
            Timber.d("Waiting for location update")
            LocationLogger.log("BackgroundBluetoothScanner: Request fetched Location")
            val fetchedLocation = waitForRequestedLocation()
            Timber.d("Fetched location? $fetchedLocation")
            LocationLogger.log("BackgroundBluetoothScanner: Could location be Fetched?: $fetchedLocation")
            if (location == null) {
                LocationLogger.log("BackgroundBluetoothScanner: Failed to fetch location, get last known location and ignore requirements")
                // Get the last location no matter if the requirements match or not
                location = locationProvider.getLastLocation(checkRequirements = false)
                if (location == null) {
                    LocationLogger.log("BackgroundBluetoothScanner: Failed to retrieve location again, location is null")
                } else {
                    LocationLogger.log("BackgroundBluetoothScanner: Got Location: ${location?.privacyPrint()}, Altitude: ${location!!.altitude}, Accuracy: ${location!!.accuracy}")
                }
            } else {
                LocationLogger.log("BackgroundBluetoothScanner: Fetched Location: ${location?.privacyPrint()}, Altitude: ${location!!.altitude}, Accuracy: ${location!!.accuracy}")
            }

            val validDeviceTypes = DeviceType.getAllowedDeviceTypesFromSettings()

            // Capture strings before insertion
            // they are still needed after the dictionary is cleared to free memory
            val deviceCount = scanResultDictionary.size
            val debugAddresses = if (BuildConfig.DEBUG) {
                scanResultDictionary.keys.joinToString(separator = ",")
            } else {
                ""
            }
            val debugTypes = if (BuildConfig.DEBUG) {
                scanResultDictionary.values.map { it.wrappedScanResult.deviceType }.toSet().joinToString(separator = ",")
            } else {
                ""
            }

            //Adding all scan results to the database after the scan has finished
            scanResultDictionary.forEach { (_, discoveredDevice) ->
                val deviceType = discoveredDevice.wrappedScanResult.deviceType
                val skipDevice = Utility.getSkipDevice(deviceType)

                if (deviceType in validDeviceTypes && !skipDevice) {
                    insertScanResult(
                        wrappedScanResult = discoveredDevice.wrappedScanResult,
                        latitude = location?.latitude,
                        longitude = location?.longitude,
                        altitude = location?.altitude,
                        accuracy = location?.accuracy,
                        discoveryDate = discoveredDevice.discoveryDate,
                    )
                }
            }

            // Identify if a GATT connection should happen
            // A GATT connection ONLY happens in the background if afterwards the tracker would immediately trigger a notification
            if (SharedPrefs.autoDetectDeviceTypes) {
                val deviceRepository = ATTrackingDetectionApplication.getCurrentApp()?.deviceRepository
                val beaconRepository = ATTrackingDetectionApplication.getCurrentApp()?.beaconRepository
                if (deviceRepository != null && beaconRepository != null) {
                    // Determine which devices would trigger a notification
                    scanResultDictionary.values
                        .map { it.wrappedScanResult }
                        .filter { wrapper ->
                            val device = deviceRepository.getDevice(wrapper.uniqueIdentifier)
                            val triggersNotification = device != null && TrackingDetectorWorker.shouldThrowNotification(device, beaconRepository)
                            triggersNotification || ImmediateNotificationEvaluator.shouldConnectInBackground(wrapper)
                        }
                        .sortedByDescending { it.rssiValue }
                        .forEach { wrapper ->
                            if (DeviceSubTypeDetector.needsDetection(wrapper)) {
                                Timber.d("BackgroundBluetoothScanner: Device ${wrapper.uniqueIdentifier} would trigger notification. Attempting GATT detection...")
                                try {
                                    // Wait max. 10 seconds for each Bluetooth device to process
                                    withTimeoutOrNull(10_000L.milliseconds) {
                                        DeviceSubTypeDetector.processDetection(wrapper, deviceRepository, location)
                                    }
                                } catch (e: Exception) {
                                    Timber.e(e, "BackgroundBluetoothScanner: GATT detection failed for ${wrapper.uniqueIdentifier}")
                                }
                            }
                        }
                }
            }

            // Optimization: Release all ScanResultWrapper objects after insertion to free memory
            scanResultDictionary.clear()

            SharedPrefs.lastScanDate = LocalDateTime.now()
            SharedPrefs.isScanningInBackground = false
            val scan = scanRepository.scanWithId(scanId.toInt())
            if (scan != null) {
                scan.endDate = LocalDateTime.now()
                scan.duration = scanDuration.toInt() / 1000
                scan.noDevicesFound = deviceCount

                if (BuildConfig.DEBUG) {
                    val (dbLocation, dbLocationWasNew) = saveLocation(latitude = location?.latitude, longitude = location?.longitude, accuracy = location?.accuracy, altitude = location?.altitude, discoveryDate = LocalDateTime.now())
                    // Only attach an existing location to the scan record.
                    if (!dbLocationWasNew) {
                        scan.locationId = dbLocation?.locationId
                    }
                    scan.locationDeg = "${location?.longitude},${location?.latitude}"
                    scan.devicesAddressesFound = debugAddresses
                    scan.devicesTypesFound = debugTypes
                }
                scanRepository.update(scan)
            }

            Timber.d("Scheduling tracking detector worker")
            backgroundWorkScheduler.scheduleTrackingDetector()
            BackgroundWorkScheduler.scheduleAlarmWakeupIfScansFail()

            Timber.d("Finished Background Scan")
            return BackgroundScanResults(
                duration = scanDuration,
                scanMode = scanMode,
                numberDevicesFound = deviceCount,
                failed = false
            )
        } finally {
            // Release the wake lock when we are done
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
            isScanning = false
        }
    }

    private val leScanCallback: ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, scanResult: ScanResult) {
            super.onScanResult(callbackType, scanResult)
            // ScanResultWrapper pre-computes all fields (delete raw ScanResult to free memory asap)
            val wrappedScanResult = ScanResultWrapper(scanResult)
            SharedPrefs.showSamsungAndroid15BugNotification = false
            SharedPrefs.showGenericBluetoothBugNotification = false

            //Checks if the device has been found already
            if (!scanResultDictionary.containsKey(wrappedScanResult.uniqueIdentifier)) {
                Timber.d("Found ${wrappedScanResult.uniqueIdentifier} at ${LocalDateTime.now()}")
                scanResultDictionary[wrappedScanResult.uniqueIdentifier] =
                    DiscoveredDevice(wrappedScanResult, LocalDateTime.now())
            }
        }

        override fun onScanFailed(errorCode: Int) {
            super.onScanFailed(errorCode)

            if (errorCode == 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                SharedPrefs.showSamsungAndroid15BugNotification = true
            } else {
                SharedPrefs.showGenericBluetoothBugNotification = true
            }

            Timber.e("Bluetooth scan failed $errorCode")
            if (BuildConfig.DEBUG && SharedPrefs.sendBLEErrorMessages) {
                notificationService.sendBLEErrorNotification()
            }
        }
    }

    private val locationRequester: LocationRequester = object : LocationRequester() {
        override fun receivedAccurateLocationUpdate(location: android.location.Location) {
            val started = locationFetchStarted ?: System.currentTimeMillis()
            Timber.d("Got location in ${(System.currentTimeMillis() - started) / 1000}s")
            this@BackgroundBluetoothScanner.location = location
            this@BackgroundBluetoothScanner.locationRetrievedCallback?.let { it() }
        }
    }

    fun getScanMode(): Int {
        val useLowPower = SharedPrefs.useLowPowerBLEScan
        return if (useLowPower) {
            ScanSettings.SCAN_MODE_LOW_POWER
        } else {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        }
    }

    private fun getScanDuration(): Long {
        val useLowPower = SharedPrefs.useLowPowerBLEScan
        return if (useLowPower) {
            30_000L
        } else {
            20_000L
        }
    }

    private suspend fun waitForRequestedLocation(): Boolean {
        if (location != null || !SharedPrefs.useLocationInTrackingDetection) {
            //Location already there. Just return
            return true
        }

        return suspendCancellableCoroutine { cont ->
            var coroutineFinished = false

            val handler = Handler(Looper.getMainLooper())
            val runnable = Runnable {
                if (!coroutineFinished) {
                    coroutineFinished = true
                    locationRetrievedCallback = null
                    Timber.d("Could not get location update in time.")
                    cont.resume(false)
                }
            }

            locationRetrievedCallback = {
                if (!coroutineFinished) {
                    handler.removeCallbacks(runnable)
                    coroutineFinished = true
                    cont.resume(true)
                }
            }

            // Fallback if no location is fetched in time
            val maximumLocationDurationMillis = LOCATION_UPDATE_MAX_TIME_MS
            handler.postDelayed(runnable, maximumLocationDurationMillis)
        }
    }

    class DiscoveredDevice(
        var wrappedScanResult: ScanResultWrapper,
        var discoveryDate: LocalDateTime
    )

    const val MAX_DISTANCE_UNTIL_NEW_LOCATION: Float = 150f // in meters
    const val TIME_BETWEEN_BEACONS: Long =
        15 // 15 minutes until the same beacon gets saved again in the db
    private const val LOCATION_UPDATE_MAX_TIME_MS: Long =
        122_000L // Wait maximum 122s to get a location update

    suspend fun insertScanResult(
        wrappedScanResult: ScanResultWrapper,
        latitude: Double?,
        longitude: Double?,
        altitude: Double?,
        accuracy: Float?,
        discoveryDate: LocalDateTime,
    ): Pair<BaseDevice?, Beacon?> {
        return withContext(Dispatchers.IO) {
            insertScanResultMutex.withLock {
                if (altitude != null && altitude > TrackingDetectorConstants.IGNORE_DEVICE_ABOVE_ALTITUDE) {
                    Timber.d("Ignoring device for locations above ${TrackingDetectorConstants.IGNORE_DEVICE_ABOVE_ALTITUDE}m, we assume the User is on a plane!")
                    // Do not save device at all in case we assume it is on a plane
                    return@withLock Pair(null, null)
                }

                val deviceSaved = saveDevice(wrappedScanResult, discoveryDate) ?: return@withLock Pair(
                    null,
                    null
                ) // return when device does not qualify to be saved

                // set locationId to null if gps location could not be retrieved
                val (savedLocation, locationWasNewlyCreated) = saveLocation(
                    latitude = latitude,
                    longitude = longitude,
                    altitude = altitude,
                    discoveryDate = discoveryDate,
                    accuracy = accuracy
                )
                val locId: Int? = savedLocation?.locationId

                // For 15 minute algorithm
                var overrideIdentifier: String? = null
                if (
                    wrappedScanResult.connectionState !in DeviceManager.unsafeConnectionState &&
                    wrappedScanResult.deviceType in DeviceManager.savedDeviceTypesWith15MinuteAlgorithm &&
                    wrappedScanResult.connectionState in DeviceManager.savedConnectionStatesWith15MinuteAlgorithm)
                {
                    Timber.d("Device ${wrappedScanResult.uniqueIdentifier} ${wrappedScanResult.deviceType} ${wrappedScanResult.connectionState} is in a saved connection state for the 15 Minute Algorithm!")
                    overrideIdentifier = deviceSaved.address
                }

                // Fix for Google Find My Network devices
                if (overrideIdentifier == null && deviceSaved.address != wrappedScanResult.uniqueIdentifier) {
                    Timber.d("saveDevice() resolved to a different address (${deviceSaved.address}) than the scanned identifier (${wrappedScanResult.uniqueIdentifier}). Using saved address for beacon.")
                    overrideIdentifier = deviceSaved.address
                }

                val beaconSaved = saveBeacon(wrappedScanResult, discoveryDate, locId, overrideIdentifier)

                if (beaconSaved == null) {
                    // Fallback case: If location is created but failure during Beacon saving, delete Location again so it does not become an orphan
                    // This is necessary as it would become visible on the map but with no content for the info popup
                    if (locationWasNewlyCreated && savedLocation != null) {
                        val locationRepository = ATTrackingDetectionApplication.getCurrentApp()?.locationRepository
                            ?: error("ATTrackingDetectionApplication not initialized")
                        val beaconCountAtLocation = locationRepository.getNumberOfBeaconsForLocation(savedLocation.locationId)
                        if (beaconCountAtLocation == 0) {
                            Timber.d("Beacon saving failed for a newly created location (id=${savedLocation.locationId}), deleting orphan location.")
                            locationRepository.delete(savedLocation)
                        } else {
                            Timber.d("Beacon saving failed but location (id=${savedLocation.locationId}) is still referenced by $beaconCountAtLocation beacon(s), keeping it.")
                        }
                    }
                    return@withLock Pair(null, null)
                }

                return@withLock Pair(deviceSaved, beaconSaved)
            }
        }
    }

    suspend fun saveBeaconForDevice(
        wrappedScanResult: ScanResultWrapper,
        deviceAddress: String,
        location: android.location.Location?,
        discoveryDate: LocalDateTime = LocalDateTime.now(),
    ): Beacon? {
        val (savedLocation, locationWasNewlyCreated) = saveLocation(
            latitude = location?.latitude,
            longitude = location?.longitude,
            altitude = location?.altitude,
            discoveryDate = discoveryDate,
            accuracy = location?.accuracy
        )
        val beaconSaved = saveBeacon(
            wrappedScanResult = wrappedScanResult,
            discoveryDate = discoveryDate,
            locId = savedLocation?.locationId,
            overrideIdentifier = deviceAddress
        )
        if (beaconSaved == null && locationWasNewlyCreated && savedLocation != null) {
            val locationRepository = ATTrackingDetectionApplication.getCurrentApp()?.locationRepository
            if (locationRepository != null && locationRepository.getNumberOfBeaconsForLocation(savedLocation.locationId) == 0) {
                locationRepository.delete(savedLocation)
            }
        }
        return beaconSaved
    }

    private suspend fun saveBeacon(
        wrappedScanResult: ScanResultWrapper,
        discoveryDate: LocalDateTime,
        locId: Int?,
        overrideIdentifier: String? = null
    ): Beacon? {
        return withContext(Dispatchers.IO) {
            beaconMutex.withLock {
                val beaconRepository =
                    ATTrackingDetectionApplication.getCurrentApp()?.beaconRepository
                        ?: error("ATTrackingDetectionApplication not initialized")
                val uuids = wrappedScanResult.serviceUuids
                val uniqueIdentifier = overrideIdentifier ?: wrappedScanResult.uniqueIdentifier

                val connectionState: ConnectionState = wrappedScanResult.connectionState
                val connectionStateString = Utility.connectionStateToString(connectionState)

                // Get the beacons of the last 15 min
                // Only add one every 15min
                var beacon: Beacon?
                val beacons = beaconRepository.getDeviceBeaconsSince(
                    deviceAddress = uniqueIdentifier,
                    since = discoveryDate.minusMinutes(TIME_BETWEEN_BEACONS)
                ) // sorted by newest first

                if (beacons.isEmpty() || beacons[0].locationId != locId) {
                    Timber.d("Add new Beacon to the database!")

                    beacon = if (wrappedScanResult.deviceType == DeviceType.SAMSUNG_TRACKER && wrappedScanResult.connectionState in DeviceManager.savedConnectionStatesWith15MinuteAlgorithm) {
                        // Samsung Tracker have Aging Counter, we use this for the 15-Minute Algorithm
                        Beacon(
                            discoveryDate,
                            wrappedScanResult.rssiValue,
                            uniqueIdentifier,
                            locId,
                            wrappedScanResult.agingCounter,
                            uuids,
                            connectionStateString
                        )
                    } else if (BuildConfig.DEBUG) {
                        // Save the manufacturer data to the beacon
                        Beacon(
                            discoveryDate,
                            wrappedScanResult.rssiValue,
                            uniqueIdentifier,
                            locId,
                            wrappedScanResult.mfg,
                            uuids,
                            connectionStateString
                        )
                    } else {
                        Beacon(
                            discoveryDate,
                            wrappedScanResult.rssiValue,
                            uniqueIdentifier,
                            locId,
                            null,
                            uuids,
                            connectionStateString
                        )
                    }
                    beaconRepository.insert(beacon)
                } else if (beacons[0].locationId == null && locId != null && locId != 0) {
                    Timber.d("Beacon already in the database... Adding Location")
                    beacon = beacons[0]
                    beacon.locationId = locId
                    if (beacon.connectionState == "UNKNOWN" && connectionState != ConnectionState.UNKNOWN) {
                        beacon.connectionState = connectionStateString
                    }
                    beaconRepository.update(beacon)
                } else {
                    Timber.d("Beacon already added to DB in last 15 min")
                    beacon = beacons.firstOrNull()
                }

                Timber.d("Beacon: $beacon")
                return@withLock beacon
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    suspend fun saveDevice(
        wrappedScanResult: ScanResultWrapper,
        discoveryDate: LocalDateTime
    ): BaseDevice? {
        return withContext(Dispatchers.IO) {
            deviceMutex.withLock {
                val deviceRepository = ATTrackingDetectionApplication.getCurrentApp()?.deviceRepository
                    ?: error("ATTrackingDetectionApplication not initialized")
                val deviceAddress = wrappedScanResult.uniqueIdentifier

                // Checks if Device already exists in device database
                var device = deviceRepository.getDevice(deviceAddress)
                if (device == null) {
                    device = BaseDevice(
                        deviceId = 0,
                        uniqueId = UUID.randomUUID().toString(),
                        address = wrappedScanResult.uniqueIdentifier,
                        name = wrappedScanResult.deviceName,
                        ignore = false,
                        hearted = false,
                        connectable = wrappedScanResult.isConnectable,
                        payloadData = wrappedScanResult.payloadData,
                        firstDiscovery = discoveryDate,
                        lastSeen = discoveryDate,
                        notificationSent = false,
                        lastNotificationSent = null,
                        deviceType = wrappedScanResult.deviceType,
                        subDeviceType = "UNKNOWN",
                        riskLevel = 0,
                        lastCalculatedRiskDate = discoveryDate,
                        nextObservationNotification = null,
                        currentObservationDuration = null,
                        additionalData = if (wrappedScanResult.deviceType == DeviceType.GOOGLE_FIND_MY_NETWORK)
                            Utility.connectionStateToString(wrappedScanResult.connectionState) else null,
                        alternativeIdentifier = wrappedScanResult.alternativeIdentifier,
                    )

                    // Check if ConnectionState qualifies device to be saved
                    // Only save when device is in Overmature Offline Mode or qualifies for the 15-Minute Algorithm
                    if (wrappedScanResult.connectionState in DeviceManager.savedConnectionStates || Pair(wrappedScanResult.deviceType, wrappedScanResult.connectionState) in DeviceManager.additionalSavedConnectionStates) {
                        if (wrappedScanResult.connectionState !in DeviceManager.unsafeConnectionState && Pair(wrappedScanResult.deviceType, wrappedScanResult.connectionState) !in DeviceManager.additionalSavedConnectionStates) {
                            // Timber.d("Device is safe and will be hidden to the user!")
                            device.safeTracker = true
                        }

                        if (wrappedScanResult.deviceType == DeviceType.GOOGLE_FIND_MY_NETWORK) {
                            val alternativeIdentifier = wrappedScanResult.alternativeIdentifier
                            if (alternativeIdentifier != null) {
                                deviceRepository.getDeviceWithAlternativeIdentifier(alternativeIdentifier)?.let {
                                    Timber.d("Google Device already in the database with alternative identifier... Updating the last seen date!")
                                    device = it
                                    device.lastSeen = discoveryDate
                                    deviceRepository.update(device)
                                    return@withLock device
                                }
                            }

                            if (!wrappedScanResult.isConnectable) {
                                // Note:
                                // Google Find My Network Devices which can be bought are connectable
                                // If a Device is not connectable, it means that is has been designed by someone else (Malicious actor)
                                // This means there is a likelihood that it is targeting the user
                                // Therefore this serves as yet another identifier (additionally to the normal and alternative identifier)
                                Timber.d("Google Find My Network Device is not connectable... Device is most likely that it is a custom tracker!")
                                deviceRepository.getDeviceWithConnectableStateSince(
                                    deviceType = DeviceType.GOOGLE_FIND_MY_NETWORK,
                                    since = RiskLevelEvaluator.matchNotConnectableGoogleTrackersBeforeDate,
                                    connectableState = false
                                )?.let {
                                    Timber.d("Found a Google Find My Network Device which is not connectable... Updating the last seen date!")
                                    device = it
                                    device.lastSeen = discoveryDate
                                    deviceRepository.update(device)
                                    return@withLock device
                                }
                            }
                        }

                        Timber.d("Add new Device to the database!")
                        deviceRepository.insert(device)
                    } else if (wrappedScanResult.deviceType in DeviceManager.savedDeviceTypesWith15MinuteAlgorithm && wrappedScanResult.connectionState in DeviceManager.savedConnectionStatesWith15MinuteAlgorithm) {
                        Timber.d("Called 15 minute algorithm for device ${wrappedScanResult.uniqueIdentifier} ${wrappedScanResult.deviceType} ${wrappedScanResult.connectionState}")
                        var timeTolerance: Long = 5 // in minutes
                        val deviceType = wrappedScanResult.deviceType
                        val connectionState = wrappedScanResult.connectionState
                        val trackerProperties: Byte? = wrappedScanResult.trackerProperties

                        if (trackerProperties == null) {
                            Timber.d("Device does not have Hardware Properties Byte in Advertisement... Skipping!")
                            return@withLock null
                        }

                        val baseInterval = 15 // in minutes

                        val correspondingDevice: BaseDevice? = if (deviceType in DeviceManager.strict15MinuteAlgorithm) {
                            Timber.d("Device is in strict 15 Minute Algorithm! Checking aging Counter")
                            // Additional Check: Aging Counter for Samsung Tracker (e.g. SmartTags) has to be exactly 1 smaller in the previous Beacon
                            val currentAgingCounter: ByteArray? = wrappedScanResult.agingCounter
                            Timber.d("Current Aging Counter: ${currentAgingCounter?.toHexString(format = HexFormat.UpperCase)}")
                            if (currentAgingCounter == null) {
                                Timber.d("Current Aging Counter is null... Skipping!")
                                return@withLock null
                            }

                            timeTolerance += 15

                            val since = discoveryDate.minusMinutes(baseInterval + 15 + timeTolerance)
                            val until = discoveryDate.minusMinutes(baseInterval - timeTolerance)

                            val previousAgingCounter = SamsungTracker.decrementAgingCounter(
                                currentAgingCounter,
                                1 // decrementAmount
                            )

                            val additionalDataString = SamsungTracker.calculateAdditionalDataString(
                                connectionState = connectionState,
                                agingCounter = previousAgingCounter,
                                flags = trackerProperties
                            )

                            val deviceBefore: BaseDevice? = deviceRepository.getDeviceWithRecentBeacon(
                                deviceType = deviceType,
                                additionalData = additionalDataString,
                                since = since,
                                until = until,
                            )
                            Timber.d("Device Before: $deviceBefore")

                            if (deviceBefore == null) {
                                Timber.d("Previous Device with the aging Counter could not be found... Skipping!")
                                null
                            } else {
                                Timber.d("Previous Device with the aging Counter found! Aging Counter check passed!")
                                deviceBefore
                            }
                        } else {
                            Timber.d("Device is not in strict 15 Minute Algorithm! Checking for any Device in the last 15 Minutes")
                            val since = discoveryDate.minusMinutes(baseInterval + 15 + timeTolerance)
                            val until = discoveryDate.minusMinutes(baseInterval - timeTolerance)

                            val additionalDataString = SamsungTracker.calculateAdditionalDataString(
                                connectionState = connectionState,
                                agingCounter = byteArrayOf(0x00, 0x00, 0x00),
                                flags = trackerProperties
                            )

                            deviceRepository.getDeviceWithRecentBeacon(
                                deviceType = deviceType,
                                additionalData = additionalDataString,
                                since = since,
                                until = until
                            )
                        }

                        // Calculate new additionalDataString
                        val additionalDataString = SamsungTracker.calculateAdditionalDataString(
                            connectionState = connectionState,
                            agingCounter = if (deviceType in DeviceManager.strict15MinuteAlgorithm) {
                                wrappedScanResult.agingCounter!!
                            } else {
                                byteArrayOf(0x00, 0x00, 0x00)
                            },
                            flags = trackerProperties
                        )

                        if (correspondingDevice == null) {
                            Timber.d("Add new Device to the database!")
                            device.additionalData = additionalDataString
                            deviceRepository.insert(device)
                        } else {
                            Timber.d("Update Device to the database using the 15 Minute Algorithm!")
                            device = correspondingDevice
                            device.lastSeen = discoveryDate
                            device.additionalData = additionalDataString
                            device.matchedUsing15MinAlgo = true
                            deviceRepository.update(device)
                        }
                    } else {
                        Timber.d("Device not in a saved connection state... Skipping!")
                        return@withLock null
                    }
                } else {
                    Timber.d("Device already in the database... Updating the last seen date!")
                    device.lastSeen = discoveryDate
                    deviceRepository.update(device)

                    // Upgrade identified Find My / Apple Device to AirTag if already determined in the past
                    if (device.deviceType == DeviceType.AIRTAG &&
                        (wrappedScanResult.deviceType == DeviceType.FIND_MY || wrappedScanResult.deviceType == DeviceType.APPLE)
                    ) {
                        DeviceManager.overrideDeviceType(deviceAddress, DeviceType.AIRTAG)
                        Timber.d(
                            "saveDevice: device $deviceAddress is an AirTag " +
                            "(DB=AIRTAG, advertisement=${wrappedScanResult.deviceType}) – DeviceManager cache updated"
                        )
                    }

                    // Upgrade identified Find My / Apple Device to AirPods if already determined in the past
                    if (device.deviceType == DeviceType.AIRPODS &&
                        (wrappedScanResult.deviceType == DeviceType.FIND_MY || wrappedScanResult.deviceType == DeviceType.APPLE)
                    ) {
                        DeviceManager.overrideDeviceType(deviceAddress, DeviceType.AIRPODS)
                        Timber.d(
                            "saveDevice: device $deviceAddress is an AirPods " +
                            "(DB=AIRPODS, advertisement=${wrappedScanResult.deviceType}) – DeviceManager cache updated"
                        )
                    }
                }

                if (device.deviceType == DeviceType.GOOGLE_FIND_MY_NETWORK) {
                    Timber.d("Google Find My Network Device found! Detecting Subtype...")
                    val subtype = GoogleFindMyNetwork.getSubType(wrappedScanResult.advertisementFlags)
                    device.subDeviceType = GoogleFindMyNetworkType.subTypeToString(subtype)
                    deviceRepository.update(device)
                }

                if (device.deviceType == DeviceType.SAMSUNG_TRACKER) {
                    try {
                        if (wrappedScanResult.advertisedName == "Smart Tag2") {
                            device.subDeviceType = SamsungTrackerType.subTypeToString(SamsungTrackerType.SMART_TAG_2)
                            deviceRepository.update(device)
                        }
                    } catch (e: Exception) {
                        Timber.e(e, "Error while detecting Samsung Tracker subtype")
                    }
                }

                Timber.d("Device: $device")
                return@withLock device
            }
        }
    }

    private suspend fun saveLocation(
        latitude: Double?,
        longitude: Double?,
        altitude: Double?,
        discoveryDate: LocalDateTime,
        accuracy: Float?
    ): Pair<Location?, Boolean> {
        return withContext(Dispatchers.IO) {
            locationMutex.withLock {
                if (altitude != null && altitude > TrackingDetectorConstants.IGNORE_LOCATION_ABOVE_ALTITUDE) {
                    Timber.d("Ignoring location above ${TrackingDetectorConstants.IGNORE_LOCATION_ABOVE_ALTITUDE}m, we assume the User might be on a plane!")
                    // Do not save location object
                    return@withLock Pair(null, false)
                }

                val locationRepository = ATTrackingDetectionApplication.getCurrentApp()?.locationRepository
                    ?: error("ATTrackingDetectionApplication not initialized")

                // set location to null if gps location could not be retrieved
                var location: Location? = null

                if (latitude != null && longitude != null) {
                    // Get closest location from database
                    location = locationRepository.closestLocation(latitude, longitude)

                    var distanceBetweenLocations: Float = Float.MAX_VALUE

                    if (location != null) {
                        val locationA = TrackingDetectorWorker.getLocation(latitude, longitude)
                        val locationB = TrackingDetectorWorker.getLocation(location.latitude, location.longitude)
                        distanceBetweenLocations = locationA.distanceTo(locationB)
                    }

                    if (location == null || distanceBetweenLocations > MAX_DISTANCE_UNTIL_NEW_LOCATION) {
                        // Create new location entry
                        Timber.d("Add new Location to the database!")
                        val newLocation = Location(
                            firstDiscovery = discoveryDate,
                            longitude = longitude,
                            latitude = latitude,
                            altitude = altitude,
                            accuracy = accuracy,
                        )
                        val newRowId = locationRepository.insert(newLocation)
                        location = locationRepository.getLocationWithId(newRowId.toInt())
                        Timber.d("Inserted new Location with rowId=$newRowId, fetched: $location")
                        return@withLock Pair(location, true)
                    } else {
                        // If location is within the set limit, just use that location and update lastSeen
                        Timber.d("Location already in the database... Updating the last seen date!")
                        location.lastSeen = discoveryDate
                        if (altitude != null) {
                            location.altitude = altitude
                        }
                        if (accuracy != null && (location.accuracy == null || location.accuracy!! > accuracy)) {
                            location.accuracy = accuracy
                            location.longitude = longitude
                            location.latitude = latitude
                        }
                        locationRepository.update(location)
                    }

                    Timber.d("Location: $location")
                }
                return@withLock Pair(location, false)
            }
        }
    }
}