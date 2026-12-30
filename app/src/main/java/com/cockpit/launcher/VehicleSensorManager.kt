package com.cockpit.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class VehicleSensorManager(private val context: Context) : SensorEventListener, LocationListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val linearAccelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val accelSensor = if (linearAccelSensor == null) {
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    } else {
        null
    }
    private val gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private var started = false
    private var gpsListening = false

    // GPS telemetry
    private var lastLocation: Location? = null
    private var gpsHasFix = false
    private var gpsSpeedKmh = 0.0
    private var gpsBearingDeg: Double? = null
    private var gpsAccuracyM: Double? = null
    private var tripDistanceKm = 0.0
    private var tripRunning = true
    private var tripAccumulatedMs = 0L
    private var tripLastStartMs = System.currentTimeMillis()
    private var prevSpeedKmh = 0.0

    // Motion sensors
    private val gravity = FloatArray(3)
    private var hasGravity = false
    private var accelLongitudinal = 0.0
    private var accelMagnitude = 0.0
    private var accelAvailable = linearAccelSensor != null || accelSensor != null
    private var gyroRateDegSec = 0.0
    private var gyroAvailable = gyroSensor != null
    private var rawPitchDeg = 0.0
    private var rawRollDeg = 0.0
    private var rawAzimuthDeg: Double? = null
    private var rotationAvailable = rotationSensor != null

    // Calibration offsets
    private var offsetPitch = prefs.getFloat(KEY_OFFSET_PITCH, 0f).toDouble()
    private var offsetRoll = prefs.getFloat(KEY_OFFSET_ROLL, 0f).toDouble()
    private var offsetAccel = prefs.getFloat(KEY_OFFSET_ACCEL, 0f).toDouble()

    fun start() {
        if (started) return
        started = true
        registerHardwareSensors()
        startGpsIfPermitted()
    }

    fun stop() {
        if (!started) return
        started = false
        try {
            sensorManager?.unregisterListener(this)
        } catch (_: Throwable) {
        }
        stopGps()
    }

    private fun registerHardwareSensors() {
        val mgr = sensorManager ?: return
        try {
            (linearAccelSensor ?: accelSensor)?.let {
                mgr.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
            gyroSensor?.let {
                mgr.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
            rotationSensor?.let {
                mgr.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    fun startGpsIfPermitted() {
        if (gpsListening) return
        val lm = locationManager ?: return
        val hasFine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return

        try {
            val provider = when {
                hasFine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                else -> return
            }
            lm.requestLocationUpdates(provider, 1000L, 1f, this, Looper.getMainLooper())
            gpsListening = true
            lm.getLastKnownLocation(provider)?.let { loc ->
                if (System.currentTimeMillis() - loc.time < 60_000L) {
                    onLocationChanged(loc)
                }
            }
        } catch (_: Throwable) {
            gpsListening = false
        }
    }

    private fun stopGps() {
        if (!gpsListening) return
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Throwable) {
        }
        gpsListening = false
    }

    fun setTripRunning(running: Boolean) {
        val now = System.currentTimeMillis()
        if (running && !tripRunning) {
            tripRunning = true
            tripLastStartMs = now
        } else if (!running && tripRunning) {
            tripAccumulatedMs += (now - tripLastStartMs).coerceAtLeast(0L)
            tripRunning = false
        }
    }

    fun resetTrip() {
        tripDistanceKm = 0.0
        tripAccumulatedMs = 0L
        tripLastStartMs = System.currentTimeMillis()
        lastLocation = null
    }

    fun calibrate() {
        offsetPitch = rawPitchDeg
        offsetRoll = rawRollDeg
        offsetAccel = accelLongitudinal
        prefs.edit()
            .putFloat(KEY_OFFSET_PITCH, offsetPitch.toFloat())
            .putFloat(KEY_OFFSET_ROLL, offsetRoll.toFloat())
            .putFloat(KEY_OFFSET_ACCEL, offsetAccel.toFloat())
            .apply()
    }

    override fun onLocationChanged(location: Location) {
        gpsHasFix = true
        gpsAccuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null
        prevSpeedKmh = gpsSpeedKmh
        gpsSpeedKmh = if (location.hasSpeed() && location.speed >= 0f) {
            location.speed.toDouble() * 3.6
        } else {
            0.0
        }
        if (location.hasBearing()) {
            gpsBearingDeg = location.bearing.toDouble()
        }

        val prev = lastLocation
        if (tripRunning && prev != null && (!location.hasAccuracy() || location.accuracy <= 35f)) {
            val distM = haversineMeters(
                prev.latitude, prev.longitude,
                location.latitude, location.longitude
            )
            // Filter tiny stationary GPS jitter
            if (distM >= 3.0 && distM <= 1000.0) {
                tripDistanceKm += distM / 1000.0
            }
        }
        lastLocation = location
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER) {
            gpsHasFix = false
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val ax = event.values[0].toDouble()
                val ay = event.values[1].toDouble()
                val az = event.values[2].toDouble()
                accelLongitudinal = az - offsetAccel
                accelMagnitude = sqrt(ax * ax + ay * ay + az * az)
            }

            Sensor.TYPE_ACCELEROMETER -> {
                val alpha = 0.8f
                if (!hasGravity) {
                    gravity[0] = event.values[0]
                    gravity[1] = event.values[1]
                    gravity[2] = event.values[2]
                    hasGravity = true
                } else {
                    gravity[0] = alpha * gravity[0] + (1 - alpha) * event.values[0]
                    gravity[1] = alpha * gravity[1] + (1 - alpha) * event.values[1]
                    gravity[2] = alpha * gravity[2] + (1 - alpha) * event.values[2]
                }
                val lx = (event.values[0] - gravity[0]).toDouble()
                val ly = (event.values[1] - gravity[1]).toDouble()
                val lz = (event.values[2] - gravity[2]).toDouble()
                accelLongitudinal = lz - offsetAccel
                accelMagnitude = sqrt(lx * lx + ly * ly + lz * lz)
            }

            Sensor.TYPE_GYROSCOPE -> {
                val gx = event.values[0].toDouble()
                val gy = event.values[1].toDouble()
                val gz = event.values[2].toDouble()
                gyroRateDegSec = Math.toDegrees(sqrt(gx * gx + gy * gy + gz * gz))
            }

            Sensor.TYPE_ROTATION_VECTOR -> {
                val rotMatrix = FloatArray(9)
                val orientation = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                SensorManager.getOrientation(rotMatrix, orientation)
                rawAzimuthDeg = (Math.toDegrees(orientation[0].toDouble()) + 360.0) % 360.0
                rawPitchDeg = Math.toDegrees(orientation[1].toDouble())
                rawRollDeg = Math.toDegrees(orientation[2].toDouble())
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return r * c
    }

    private fun resolveMotionStatus(): String {
        if (!gpsHasFix && !accelAvailable) return "Unavailable"
        val delta = gpsSpeedKmh - prevSpeedKmh
        return when {
            gpsHasFix && gpsSpeedKmh >= 2.0 && delta > 1.8 -> "Accelerating"
            gpsHasFix && gpsSpeedKmh >= 2.0 && delta < -1.8 -> "Decelerating"
            gpsHasFix && gpsSpeedKmh >= 2.0 -> "Cruising"
            accelAvailable && accelLongitudinal > 1.15 -> "Accelerating"
            accelAvailable && accelLongitudinal < -1.15 -> "Decelerating"
            accelAvailable && accelMagnitude > 1.25 -> "Moving"
            else -> "Stationary"
        }
    }

    fun getSnapshotJson(): String {
        val hasFine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val gpsEnabled = try {
            locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true
        } catch (_: Throwable) {
            false
        }
        val tripMs = tripAccumulatedMs + if (tripRunning) {
            (System.currentTimeMillis() - tripLastStartMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val effectiveAzimuth = gpsBearingDeg ?: rawAzimuthDeg

        return JSONObject().apply {
            put("gpsPermissionGranted", hasFine || hasCoarse)
            put("gpsEnabled", gpsEnabled)
            put("gpsHasFix", gpsHasFix)
            put("speedKmh", if (gpsHasFix) gpsSpeedKmh else JSONObject.NULL)
            put("accuracyM", gpsAccuracyM ?: JSONObject.NULL)
            put("bearingDeg", effectiveAzimuth ?: JSONObject.NULL)
            put("tripDistanceKm", tripDistanceKm)
            put("tripElapsedMs", tripMs)
            put("tripRunning", tripRunning)
            put("accelAvailable", accelAvailable)
            put("accelLongitudinal", if (accelAvailable) accelLongitudinal else JSONObject.NULL)
            put("accelMagnitude", if (accelAvailable) accelMagnitude else JSONObject.NULL)
            put("gyroAvailable", gyroAvailable)
            put("gyroRateDegSec", if (gyroAvailable) gyroRateDegSec else JSONObject.NULL)
            put("rotationAvailable", rotationAvailable)
            put("pitchDeg", if (rotationAvailable) rawPitchDeg - offsetPitch else JSONObject.NULL)
            put("rollDeg", if (rotationAvailable) rawRollDeg - offsetRoll else JSONObject.NULL)
            put("motionStatus", resolveMotionStatus())
            put("calibrated", abs(offsetPitch) > 0.001 || abs(offsetRoll) > 0.001 || abs(offsetAccel) > 0.001)
        }.toString()
    }

    companion object {
        private const val PREFS_NAME = "pricar_sensor_cal"
        private const val KEY_OFFSET_PITCH = "offset_pitch"
        private const val KEY_OFFSET_ROLL = "offset_roll"
        private const val KEY_OFFSET_ACCEL = "offset_accel"
    }
}
