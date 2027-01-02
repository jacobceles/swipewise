package com.appsoflife.swipewise

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/** Capture standard capabilities only; never requests permission or collects device model. */
internal object DiagnosticsEnvironment {
    /**
     * 2: high-accuracy first check and a 15 s indoor wait (was balanced power and 30 s).
     * 3 (1.0.33): one motion decision with a post-drive recheck, one location request for every
     * check, a 60 s + 30 s dense wait; reports may carry the policy 3 details (v2 README).
     * 4 (1.0.34): the 1.0.34 arrival fixes; reports may carry the policy 4 details (v2 README).
     * 5 (1.0.35): late coarse EXITs ordered by the entry fix; worker failures counted natively;
     * coverage limiter, fix speed and displacement buckets corrected. Same wire fields as 4.
     * 6 (1.0.36): mutes and picks apply to the stored fences at once, without re-registering;
     * an infinite fix speed reports missing. Same wire fields as 4.
     * 7 (1.0.38): fixAccuracyBucket splits over50 into m50_75, m75_150, over150. Same wire fields as 4.
     * 8 (1.0.39): fix speed splits mps0_5_2 into mps0_5_1 and mps1_2; entrySpeedBucket, fixPostEnterBucket,
     * supportSpeedBucket, supportPostEnterBucket and contextSource; displacement on unaccepted fixes.
     * Arrival rules unchanged.
     * 9 (1.0.44): lastCarSpeedBucket and storeApproach on decisions, departureBucket on posted
     * alerts, the unwanted_passing label. A recheck owed to displacement needs the motion
     * recheck's stop near the first check, like one owed to speed.
     * 10 (1.0.45): stayBucket and fenceRadiusBucket on attempts, runnerUpGapBucket on decisions;
     * fix speed over2 splits into mps2_5, mps5_8, over8, accuracy m0_25 into m0_10, m10_25,
     * nearest store m15_35 into m15_25, m25_35. Arrival rules unchanged.
     * 11 (1.0.46): a store list holds up to 8 stores (candidateCount five_to_eight), and only
     * physically big stores get the big-box footprint (place type, or a big-format brand's
     * main floor; no longer a reward category).
     * 12 (1.0.47): ordinary sparse stores alert on one slow in-reach fix (stopProof
     * slow_recheck, unalertedStayBucket, healed).
     * 13 (1.0.48): next door follows policy 12 at walking pace on a 15 s fix, paired with the
     * sample that named the store (no post_drive_recheck); sparse motion spends no candidate;
     * home-improvement place type alone is not big-box. No new fields.
     * 14 (1.0.54): the visit is judged at, near or away from a measured position (visitBreak), not
     * by time and spent candidates; late fixes count as departures; checks due together share one
     * look; uncertain advice is named from its support fix; no store past 60 m is named.
     * 15 (1.0.56): dense arrivals look 10, 20 and 35 s after ENTER (was 60 and 90 s) and need a
     * pair of samples 25 s apart, or STILL with a fix 25 s after ENTER; a look that timed out may
     * complete the pair with a fix up to 120 s old. A mall's pin no longer makes a cluster a big
     * store. No new fields.
     * 16: a verified alert at an ordinary store within 120 s of a car-speed fix is posted silently
     * and buzzes 25 s later unless the phone drove off; a later check corrects the visible list
     * (buzz: how the silent alert's sound ended).
     * 17: one arrival model (Arrival). A verified alert at an ordinary store is posted quietly
     * whenever the newest evidence is of wheels, not only for 120 s, and buzzes on proof of arrival:
     * 10 steps, walking or having left the vehicle, or 40-60 s of staying (buzz as before). The
     * stores ahead are registered from the saved list as soon as the phone slows down. An ordinary
     * arrival still moving at its recheck looks on every 10 s, 8 times at most, instead of ending;
     * a big store's second recheck is one of these. No new fields.
     * 18: a car speed ends the wait after a failed store search. Alerts at ordinary stores say what
     * showed the arrival (arrivalProof, stepsReadable, activitySilent, rolledIn).
     * 19: a dense arrival left without an answer is checked again 2 and 5 min after its ENTER
     * (returnRound); a store no search judged is dense beside a dense search; a list also holds every
     * store within 1.6 times the fix's accuracy; uncertain advice is refused to a phone seen moving
     * away; activity times of a clock that runs ahead are shifted. Capabilities say what Battery
     * Saver does to the location (locationPowerSave).
     */
    private const val ARRIVAL_POLICY_VERSION = 19

    private fun availability(block: () -> Boolean): DiagnosticsReport.Availability = try {
        if (block()) DiagnosticsReport.Availability.ENABLED else DiagnosticsReport.Availability.DISABLED
    } catch (_: Exception) {
        DiagnosticsReport.Availability.UNKNOWN
    }

    fun capture(context: Context): DiagnosticsController.ReportHeader {
        val app = context.applicationContext
        val api = Build.VERSION.SDK_INT
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        @Suppress("DEPRECATION")
        val build = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode else packageInfo.versionCode.toLong()
        require(build in 1..Int.MAX_VALUE.toLong() && api in 23..99)
        val manufacturer = try {
            val raw = Build.MANUFACTURER?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (raw.isEmpty()) DiagnosticsReport.Manufacturer.UNKNOWN
            else DiagnosticsReport.Manufacturer.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == raw }
                ?: DiagnosticsReport.Manufacturer.OTHER
        } catch (_: Exception) {
            DiagnosticsReport.Manufacturer.UNKNOWN
        }
        val notifications = availability { NotificationManagerCompat.from(app).areNotificationsEnabled() }
        val channel = if (Build.VERSION.SDK_INT < 26) DiagnosticsReport.Availability.UNKNOWN else try {
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val current = manager?.getNotificationChannel(NotificationHelper.CHANNEL_ID)
            if (current == null) DiagnosticsReport.Availability.UNKNOWN
            else if (current.importance == NotificationManager.IMPORTANCE_NONE) DiagnosticsReport.Availability.DISABLED
            else DiagnosticsReport.Availability.ENABLED
        } catch (_: Exception) {
            DiagnosticsReport.Availability.UNKNOWN
        }
        val location = try {
            val precise = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val background = api < 29 || ContextCompat.checkSelfPermission(
                app, Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            when {
                precise && background -> DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE
                precise -> DiagnosticsReport.LocationPermission.FOREGROUND_PRECISE
                coarse && background -> DiagnosticsReport.LocationPermission.BACKGROUND_COARSE
                coarse -> DiagnosticsReport.LocationPermission.FOREGROUND_COARSE
                else -> DiagnosticsReport.LocationPermission.NONE
            }
        } catch (_: Exception) {
            DiagnosticsReport.LocationPermission.UNKNOWN
        }
        val activity = availability {
            api < 29 || ContextCompat.checkSelfPermission(app, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        }
        val exact = if (Build.VERSION.SDK_INT < 31) DiagnosticsReport.Availability.ENABLED else availability {
            (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        }
        val battery = availability { (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode }
        val restricted = if (Build.VERSION.SDK_INT < 28) DiagnosticsReport.Availability.UNKNOWN else availability {
            (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isBackgroundRestricted
        }
        val ignored = availability {
            (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(app.packageName)
        }
        // A mode a later Android adds is left out, like one that can't be read.
        val locationPowerSave = if (Build.VERSION.SDK_INT < 28) null else try {
            DiagnosticsReport.LocationPowerSave.entries.getOrNull(
                (app.getSystemService(Context.POWER_SERVICE) as PowerManager).locationPowerSaveMode)
        } catch (_: Exception) {
            null
        }
        return DiagnosticsController.ReportHeader(
            build.toInt(), ARRIVAL_POLICY_VERSION, manufacturer, api,
            DiagnosticsReport.Capabilities(notifications, channel, location, activity, exact, battery, restricted, ignored, locationPowerSave),
        )
    }

    /** The daily health check: the header's setup state plus whether store areas are registered. */
    fun healthCheck(context: Context): DiagnosticsReport.HealthCheck {
        val header = capture(context)
        val storeAreas = try {
            if (GeofenceMetadataStore(context.applicationContext).count() > 0) DiagnosticsReport.StoreAreas.REGISTERED
            else DiagnosticsReport.StoreAreas.NOT_REGISTERED
        } catch (_: Exception) {
            DiagnosticsReport.StoreAreas.UNKNOWN
        }
        return DiagnosticsReport.HealthCheck(header.appBuild, header.manufacturer, header.androidApi,
            header.capabilities, storeAreas)
    }
}
