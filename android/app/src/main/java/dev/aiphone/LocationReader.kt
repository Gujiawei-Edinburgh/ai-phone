package dev.aiphone

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.LocationManager
import android.location.LocationRequest
import android.os.CancellationSignal

internal class LocationReader(private val app: Context) {
    private val system = app.getSystemService(LocationManager::class.java)

    private fun permitted(permission: String) = app.checkSelfPermission(permission) == PERMISSION_GRANTED

    private fun unavailable(): Unavailable? = when {
        !preferences(app).getBoolean(PerceptionManager.LOCATION, false) -> Unavailable.DISABLED
        app.locked() -> Unavailable.LOCKED
        !permitted(ACCESS_COARSE_LOCATION) -> Unavailable.PERMISSION
        !system.isLocationEnabled -> Unavailable.NO_SOURCE
        else -> null
    }

    @SuppressLint("MissingPermission") // Both Android grants are checked above and again at delivery.
    fun request(receive: (Reading<Position>) -> Unit): AutoCloseable {
        unavailable()?.let { return missing(it, receive) }
        val precise = permitted(ACCESS_FINE_LOCATION)
        val providers = buildList {
            add(LocationManager.FUSED_PROVIDER)
            if (precise) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        val provider = providers.firstOrNull { system.hasProvider(it) && system.isProviderEnabled(it) }
            ?: return missing(Unavailable.NO_SOURCE, receive)
        val signal = CancellationSignal()
        val pending = Pending(15_000, signal::cancel, receive)
        val quality = if (precise) LocationRequest.QUALITY_HIGH_ACCURACY else LocationRequest.QUALITY_BALANCED_POWER_ACCURACY
        val request = LocationRequest.Builder(0).setQuality(quality).setDurationMillis(15_000).build()
        try {
            system.getCurrentLocation(provider, request, signal, app.mainExecutor) { fix ->
                val reason = unavailable()
                pending.complete(when {
                    reason != null -> Reading.Missing(reason)
                    precise && !permitted(ACCESS_FINE_LOCATION) -> Reading.Missing(Unavailable.PERMISSION)
                    fix == null -> Reading.Missing(Unavailable.NO_DATA)
                    else -> Reading.Value(Position(fix.latitude, fix.longitude, fix.accuracy, fix.time, precise))
                })
            }
        } catch (_: SecurityException) {
            pending.complete(Reading.Missing(Unavailable.PERMISSION))
        } catch (_: IllegalArgumentException) {
            pending.complete(Reading.Missing(Unavailable.NO_SOURCE))
        }
        return pending
    }
}
