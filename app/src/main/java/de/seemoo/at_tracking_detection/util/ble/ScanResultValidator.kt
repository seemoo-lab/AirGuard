package de.seemoo.at_tracking_detection.util.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import timber.log.Timber

/**
 * Validates BLE [ScanResult] measurements and discards invalid Bluetooth states,
 * such as unavailable RSSI (127 / 0x7F per Bluetooth Core Spec) or out-of-range RSSI,
 * match-lost callbacks, invalid/missing device addresses, missing scan records, or
 * truncated advertisement data.
 */
object ScanResultValidator {
    /** Bluetooth Core Spec sentinel value indicating RSSI is not available (0x7F). */
    const val RSSI_NOT_AVAILABLE = 127

    /** Valid BLE RSSI range in dBm according to the Bluetooth Core Specification (Vol 4, Part E). */
    const val MIN_VALID_RSSI = -127
    const val MAX_VALID_RSSI = 20

    private const val INVALID_MAC_ADDRESS = "00:00:00:00:00:00"

    /**
     * Returns true if [rssi] is a valid BLE RSSI measurement in dBm.
     * Rejects [RSSI_NOT_AVAILABLE] (127) and any value outside [[MIN_VALID_RSSI], [MAX_VALID_RSSI]].
     */
    fun isValidRssi(rssi: Int): Boolean {
        return rssi != RSSI_NOT_AVAILABLE && rssi in MIN_VALID_RSSI..MAX_VALID_RSSI
    }

    /**
     * Returns true if [address] is a valid, non-zero Bluetooth MAC address.
     */
    fun isValidMacAddress(address: String?): Boolean {
        if (address.isNullOrBlank() || address == INVALID_MAC_ADDRESS) return false
        return BluetoothAdapter.checkBluetoothAddress(address)
    }

    /**
     * Validates a [ScanResult] (and optional [callbackType]) received from a BLE scan.
     * Returns true if the measurement is valid and safe to process; false if it should be discarded.
     */
    fun isValid(
        scanResult: ScanResult?,
        callbackType: Int = ScanSettings.CALLBACK_TYPE_ALL_MATCHES
    ): Boolean {
        if (scanResult == null) {
            Timber.d("Discarding null BLE ScanResult")
            return false
        }

        if (callbackType == ScanSettings.CALLBACK_TYPE_MATCH_LOST) {
            Timber.d("Discarding BLE ScanResult with CALLBACK_TYPE_MATCH_LOST")
            return false
        }

        val device: BluetoothDevice? = scanResult.device
        val address = device?.address
        if (!isValidMacAddress(address)) {
            Timber.d("Discarding BLE ScanResult with invalid device address: %s", address)
            return false
        }

        val rssi = scanResult.rssi
        if (!isValidRssi(rssi)) {
            Timber.d(
                "Discarding BLE ScanResult with invalid RSSI: %d (address=%s)",
                rssi,
                address
            )
            return false
        }

        val scanRecord = scanResult.scanRecord
        val recordBytes = scanRecord?.bytes
        if (scanRecord == null || recordBytes == null || recordBytes.isEmpty()) {
            Timber.d("Discarding BLE ScanResult with missing/empty scanRecord (address=%s)", address)
            return false
        }

        if (scanResult.dataStatus == ScanResult.DATA_TRUNCATED) {
            Timber.d("Discarding BLE ScanResult with DATA_TRUNCATED (address=%s)", address)
            return false
        }

        return true
    }
}
