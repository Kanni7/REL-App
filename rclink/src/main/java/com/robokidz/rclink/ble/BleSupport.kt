package com.robokidz.rclink.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * What stops Bluetooth LE from being used right now, or [READY].
 * Checked in this order, so the UI can fix one thing at a time.
 */
enum class BleReadiness {
    /** The phone has no Bluetooth LE. */
    UNSUPPORTED,

    /** Runtime permissions missing: request [BleSupport.requiredPermissions]. */
    MISSING_PERMISSION,

    /** Bluetooth is switched off: launch [BleSupport.enableBluetoothIntent]. */
    BLUETOOTH_OFF,

    /** Android 9-11 only: scans find nothing while Location is switched off. Open [BleSupport.locationSettingsIntent]. */
    LOCATION_OFF,

    READY,
}

/**
 * Permission and availability checks for Bluetooth LE. No UI: the host app shows its own dialogs and
 * requests the permissions with its own launcher (works with XML Views and with Compose).
 */
object BleSupport {

    /**
     * Runtime permissions BleScanner and BleLink need on this Android version.
     * Android 12+: "Nearby devices" (scan + connect). Android 9-11: fine location (only for scanning).
     */
    @SuppressLint("InlinedApi") // the API 31 names are compile-time strings, only returned when sdkInt >= 31
    fun requiredPermissions(sdkInt: Int = Build.VERSION.SDK_INT): Array<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun missingPermissions(context: Context): List<String> =
        requiredPermissions().filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    fun hasScanPermission(context: Context): Boolean =
        granted(context, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION)

    /** Connecting needs no runtime permission before Android 12. */
    fun hasConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(context, Manifest.permission.BLUETOOTH_CONNECT)

    fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    fun readiness(context: Context): BleReadiness {
        val ctx = context.applicationContext
        if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return BleReadiness.UNSUPPORTED
        val adapter = adapter(ctx) ?: return BleReadiness.UNSUPPORTED
        if (missingPermissions(ctx).isNotEmpty()) return BleReadiness.MISSING_PERMISSION
        if (!adapter.isEnabled) return BleReadiness.BLUETOOTH_OFF
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !locationEnabled(ctx)) return BleReadiness.LOCATION_OFF
        return BleReadiness.READY
    }

    /**
     * [readiness] now and again whenever Bluetooth or Location is switched on/off.
     * Permission changes send no broadcast: collect this again (or call [readiness]) when the screen resumes.
     */
    fun readinessUpdates(context: Context): Flow<BleReadiness> = callbackFlow {
        val ctx = context.applicationContext
        trySend(readiness(ctx))
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                trySend(readiness(ctx))
            }
        }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        }
        // System broadcasts still arrive with RECEIVER_NOT_EXPORTED; it only keeps other apps out.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, filter)
        }
        awaitClose { ctx.unregisterReceiver(receiver) }
    }.distinctUntilChanged()

    /** Asks the user to switch Bluetooth on (system dialog). Needs BLUETOOTH_CONNECT on Android 12+. */
    fun enableBluetoothIntent(): Intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)

    fun locationSettingsIntent(): Intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)

    /** For permissions the user denied permanently ("Don't ask again"). */
    fun appSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun locationEnabled(context: Context): Boolean =
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled ?: false
}
