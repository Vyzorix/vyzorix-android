package com.vyzorix.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.vyzorix.permissions.PermissionRegistry

/**
 * The runtime permissions the agent needs, minus any already granted.
 *
 * Two sources, and the split is deliberate:
 *
 *  1. **The API-gated dangerous permissions**, derived from [PermissionRegistry].
 *     A dangerous permission declared in the manifest but never requested is granted
 *     to nobody, so every API gated on it returns `FORBIDDEN` forever. Deriving this
 *     half means adding a dangerous API cannot silently ship an unusable one.
 *     Settings-only permissions are excluded by the registry — `requestPermissions`
 *     cannot grant them; their handlers open Settings.
 *
 *  2. **App-level permissions that no bridge API gates.** The container's view of
 *     shared storage is the container's need, not a bridge API's, so it is not in the
 *     registry; the Bluetooth adapter check degrades to "unknown" without
 *     `BLUETOOTH_CONNECT`, so it is a nicety rather than a gate. These are listed
 *     here because there is nowhere else they belong.
 *
 * Kept here rather than in the launcher because the launcher is not the only caller:
 * a device started from the notification never opens it, so the start notification
 * offers a "Grant permissions" action that reaches the same list.
 */
object RuntimePermissions {
    fun missing(context: Context): List<String> {
        val needed = mutableListOf<String>()

        needed += PermissionRegistry.dialogGrantablePermissions(Build.VERSION.SDK_INT)

        // The container's view of /sdcard. Scoped storage gates the shared tree on
        // the grant even at targetSdk 28; WRITE is a no-op from API 30 but keeps the
        // API 26-29 range working.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            needed += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.M..Build.VERSION_CODES.Q) {
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        // `BluetoothAdapter.isEnabled` needs BLUETOOTH_CONNECT from API 31.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_CONNECT
        }

        return needed
            .distinct()
            .filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }
}
