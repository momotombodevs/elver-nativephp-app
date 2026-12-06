package dev.momotombo.elver.plugins.climatenotifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.nativephp.mobile.bridge.BridgeFunction
import com.nativephp.mobile.bridge.BridgeResponse
import com.nativephp.mobile.utils.NativeActionCoordinator
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.abs

object ClimateNotificationFunctions {
    private const val PERMISSION_EVENT = "App\\Events\\ClimateNotificationPermissionResult"

    class CheckPermission(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            activity.runOnUiThread {
                NotificationPermissionCoordinator.install(activity).check(
                    parameters["event"] as? String ?: PERMISSION_EVENT,
                    parameters["id"] as? String,
                )
            }

            return BridgeResponse.success(emptyMap())
        }
    }

    class RequestPermission(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            activity.runOnUiThread {
                NotificationPermissionCoordinator.install(activity).request(
                    event = parameters["event"] as? String ?: PERMISSION_EVENT,
                    id = parameters["id"] as? String,
                )
            }

            return BridgeResponse.success(emptyMap())
        }
    }

    class SyncSchedule(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            ClimateAlertSchedule.sync(context, JSONObject(parameters).toString())

            return BridgeResponse.success(emptyMap())
        }
    }
}

private data class PermissionRequest(val event: String, val id: String?)

class NotificationPermissionCoordinator : Fragment() {
    private val pendingRequests = mutableListOf<PermissionRequest>()
    private var permissionRequestInFlight = false

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            permissionRequestInFlight = false
            val allowed = notificationsAllowed(requireContext())
            pendingRequests.toList().forEach { request ->
                dispatch(request.event, request.id, allowed)
            }
            pendingRequests.clear()
        }

    companion object {
        private const val FRAGMENT_TAG = "elver.notification-permission"

        fun install(activity: FragmentActivity): NotificationPermissionCoordinator {
            val manager = activity.supportFragmentManager
            val existing = manager.findFragmentByTag(FRAGMENT_TAG)

            if (existing is NotificationPermissionCoordinator) {
                return existing
            }

            return NotificationPermissionCoordinator().also { fragment ->
                manager.beginTransaction()
                    .add(fragment, FRAGMENT_TAG)
                    // A tab switch can arrive after Android saved the
                    // activity state. This coordinator is headless, so
                    // allowing state loss avoids killing the app while the
                    // next screen is being mounted; it will be found or
                    // installed again on the next request.
                    .commitNowAllowingStateLoss()
            }
        }
    }

    fun check(event: String, id: String?) {
        dispatch(event, id, notificationsAllowed(requireContext()))
    }

    fun request(event: String, id: String?) {
        val request = PermissionRequest(event, id)
        val context = requireContext()

        if (notificationsAllowed(context) || Build.VERSION.SDK_INT < 33) {
            dispatch(request.event, request.id, notificationsAllowed(context))
            return
        }

        pendingRequests.add(request)
        if (permissionRequestInFlight) {
            return
        }

        permissionRequestInFlight = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun dispatch(event: String, id: String?, allowed: Boolean) {
        val payload = JSONObject().put("granted", allowed)
        id?.let { payload.put("id", it) }
        NativeActionCoordinator.dispatchEvent(requireActivity(), event, payload.toString())
    }

    private fun notificationsAllowed(context: Context): Boolean {
        val runtimePermissionGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelEnabled = Build.VERSION.SDK_INT < 26 || manager
            .getNotificationChannel("climate_alerts_critical")
            ?.importance != NotificationManager.IMPORTANCE_NONE

        return runtimePermissionGranted && channelEnabled && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
}

private const val CRITICAL_CHANNEL_ID = "climate_alerts_critical"
private const val RECOMMENDATION_CHANNEL_ID = "climate_recommendations"

private object ClimateAlertSchedule {
    private const val PREFERENCES = "elver_climate_notifications"
    private const val LEGACY_PREFERENCES = "agroclima_climate_notifications"
    private const val SCHEDULE_KEY = "schedule"
    private const val ALERT_STATES_KEY = "alert_states"
    private const val WORK_NAME = "elver-climate-alert-refresh"
    private const val LEGACY_WORK_NAME = "agroclima-climate-alert-refresh"
    private const val CRITICAL_CHANNEL_NAME = "Alertas importantes"
    private const val RECOMMENDATION_CHANNEL_NAME = "Recomendaciones del clima"
    private const val REFRESH_INTERVAL_HOURS = 1L

    fun sync(context: Context, scheduleJson: String) {
        val preferences = preferences(context)
        val schedule = JSONObject(scheduleJson)
        val locations = schedule.optJSONArray("locations") ?: JSONArray()
        val alerts = flattenAlerts(locations)
        val states = reconcileStates(preferences.getString(ALERT_STATES_KEY, "{}"), alerts)
        val notificationPreferences = schedule.optJSONObject("notifications") ?: JSONObject()
        val notificationsEnabled = notificationPreferences.optBoolean("enabled", true)
        val customAlertsEnabled = notificationPreferences.optBoolean("critical", true)
        val recommendationRules = schedule.optJSONArray("recommendationRules") ?: JSONArray()
        val hasCustomAlerts = customAlertsEnabled && hasAlerts(locations)
        val hasRecommendations = recommendationRules.length() > 0

        preferences.edit()
            .putString(SCHEDULE_KEY, schedule.toString())
            .putString(ALERT_STATES_KEY, states.toString())
            .apply()

        if (locations.length() == 0 || !notificationsEnabled ||
            (!hasCustomAlerts && !hasRecommendations) || !notificationsAllowed(context)) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(LEGACY_WORK_NAME)
            return
        }

        createNotificationChannel(context)
        val request = PeriodicWorkRequestBuilder<ClimateAlertWorker>(
            REFRESH_INTERVAL_HOURS,
            TimeUnit.HOURS,
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        WorkManager.getInstance(context).cancelUniqueWork(LEGACY_WORK_NAME)
    }

    fun notificationAllowed(context: Context): Boolean = notificationsAllowed(context)

    fun schedule(context: Context): JSONObject? = preferences(context)
        .getString(SCHEDULE_KEY, null)
        ?.let(::JSONObject)

    fun alertStates(context: Context): JSONObject = JSONObject(
        preferences(context)
            .getString(ALERT_STATES_KEY, "{}").orEmpty(),
    )

    fun saveAlertStates(context: Context, states: JSONObject) {
        preferences(context)
            .edit()
            .putString(ALERT_STATES_KEY, filterStates(context, states).toString())
            .apply()
    }

    fun isActive(context: Context, alertId: String, signature: String): Boolean {
        val schedule = schedule(context) ?: return false
        val notifications = schedule.optJSONObject("notifications") ?: return false
        if (!notifications.optBoolean("enabled", false) || !notifications.optBoolean("critical", false)) {
            return false
        }

        val locations = schedule.optJSONArray("locations") ?: return false

        for (locationIndex in 0 until locations.length()) {
            val alerts = locations.optJSONObject(locationIndex)?.optJSONArray("alerts") ?: continue
            for (alertIndex in 0 until alerts.length()) {
                val alert = alerts.optJSONObject(alertIndex) ?: continue
                if (alert.optString("id") == alertId && alert.optString("signature") == signature) {
                    return true
                }
            }
        }

        return false
    }

    fun isRecommendationActive(context: Context, locationId: String, rule: JSONObject): Boolean {
        val schedule = schedule(context) ?: return false
        val notifications = schedule.optJSONObject("notifications") ?: return false
        if (!notifications.optBoolean("enabled", false)) {
            return false
        }

        val locations = schedule.optJSONArray("locations") ?: return false
        var locationIsScheduled = false
        for (index in 0 until locations.length()) {
            if (locations.optJSONObject(index)?.optString("id") == locationId) {
                locationIsScheduled = true
                break
            }
        }
        if (!locationIsScheduled) {
            return false
        }

        val code = rule.optString("code")
        val currentRules = schedule.optJSONArray("recommendationRules") ?: return false
        for (index in 0 until currentRules.length()) {
            val currentRule = currentRules.optJSONObject(index) ?: continue
            if (currentRule.optString("code") == code && currentRule.toString() == rule.toString()) {
                return true
            }
        }

        return false
    }

    private fun filterStates(context: Context, states: JSONObject): JSONObject {
        val alerts = flattenAlerts(schedule(context)?.optJSONArray("locations") ?: JSONArray())
        val activeStates = JSONObject()

        val keys = states.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.startsWith("recommendation:")) {
                activeStates.put(key, states.optJSONObject(key))
            }
        }

        for (index in 0 until alerts.length()) {
            val alert = alerts.optJSONObject(index) ?: continue
            val id = alert.optString("id")
            val state = states.optJSONObject(id) ?: continue
            if (state.optString("signature") == alert.optString("signature")) {
                activeStates.put(id, state)
            }
        }

        return activeStates
    }

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).also { current ->
        val legacy = context.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE)
        val editor = current.edit()
        var migrated = false

        if (!current.contains(SCHEDULE_KEY) && legacy.contains(SCHEDULE_KEY)) {
            editor.putString(SCHEDULE_KEY, legacy.getString(SCHEDULE_KEY, null))
            migrated = true
        }
        if (!current.contains(ALERT_STATES_KEY) && legacy.contains(ALERT_STATES_KEY)) {
            editor.putString(ALERT_STATES_KEY, legacy.getString(ALERT_STATES_KEY, null))
            migrated = true
        }
        if (migrated) {
            editor.apply()
        }
    }

    private fun flattenAlerts(locations: JSONArray): JSONArray {
        val alerts = JSONArray()

        for (index in 0 until locations.length()) {
            val location = locations.optJSONObject(index) ?: continue
            val locationAlerts = location.optJSONArray("alerts") ?: continue

            for (alertIndex in 0 until locationAlerts.length()) {
                val alert = locationAlerts.optJSONObject(alertIndex) ?: continue
                alerts.put(alert.put("locationId", location.optString("id")))
            }
        }

        return alerts
    }

    private fun hasAlerts(locations: JSONArray): Boolean {
        for (index in 0 until locations.length()) {
            val alerts = locations.optJSONObject(index)?.optJSONArray("alerts") ?: continue
            if (alerts.length() > 0) {
                return true
            }
        }

        return false
    }

    private fun reconcileStates(previousJson: String?, alerts: JSONArray): JSONObject {
        val previous = runCatching { JSONObject(previousJson ?: "{}") }.getOrDefault(JSONObject())
        val next = JSONObject()

        val previousKeys = previous.keys()
        while (previousKeys.hasNext()) {
            val key = previousKeys.next()
            if (key.startsWith("recommendation:")) {
                next.put(key, previous.optJSONObject(key))
            }
        }

        for (index in 0 until alerts.length()) {
            val alert = alerts.optJSONObject(index) ?: continue
            val id = alert.optString("id")
            val signature = alert.optString("signature")
            val initialState = alert.optString("lastState").takeUnless { it == "null" }
            val initialTimestamp = alert.optLong("lastEvaluatedAt", 0L)
            val saved = previous.optJSONObject(id)

            val state = if (saved == null || saved.optString("signature") != signature) {
                statePayload(signature, initialState, initialTimestamp)
            } else if (initialTimestamp > saved.optLong("evaluatedAt", 0L)) {
                statePayload(signature, initialState, initialTimestamp)
            } else {
                saved
            }

            next.put(id, state)
        }

        return next
    }

    private fun statePayload(signature: String, state: String?, timestamp: Long): JSONObject = JSONObject()
        .put("signature", signature)
        .put("state", state)
        .put("evaluatedAt", timestamp)

    private fun notificationsAllowed(context: Context): Boolean {
        val permissionGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelEnabled = Build.VERSION.SDK_INT < 26 || manager
            .getNotificationChannel(CRITICAL_CHANNEL_ID)
            ?.importance != NotificationManager.IMPORTANCE_NONE

        return permissionGranted && channelEnabled && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) {
            return
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CRITICAL_CHANNEL_ID, CRITICAL_CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH),
        )
        manager.createNotificationChannel(
            NotificationChannel(RECOMMENDATION_CHANNEL_ID, RECOMMENDATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT),
        )
    }
}

class ClimateAlertWorker(
    context: Context,
    parameters: WorkerParameters,
) : Worker(context, parameters) {
    override fun doWork(): Result {
        val schedule = ClimateAlertSchedule.schedule(applicationContext) ?: return Result.success()
        val preferences = schedule.optJSONObject("notifications") ?: JSONObject()

        if (!ClimateAlertSchedule.notificationAllowed(applicationContext)
            || !preferences.optBoolean("enabled", true)) {
            ClimateAlertSchedule.cancel(applicationContext)
            return Result.success()
        }

        val locations = schedule.optJSONArray("locations") ?: return Result.success()
        val forecastUrl = secureForecastUrl(schedule.optString("forecastUrl")) ?: return Result.failure()
        val states = ClimateAlertSchedule.alertStates(applicationContext)
        val recommendationRules = schedule.optJSONArray("recommendationRules") ?: JSONArray()
        var hadRequestFailure = false
        var recommendationNotificationSent = false

        for (index in 0 until locations.length()) {
            if (isStopped) {
                return Result.success()
            }

            val location = locations.optJSONObject(index) ?: continue
            val forecast = fetchForecast(
                forecastUrl,
                location.optDouble("latitude", Double.NaN),
                location.optDouble("longitude", Double.NaN),
            )

            if (forecast == null) {
                hadRequestFailure = true
                continue
            }

            val current = currentValues(forecast)

            val alerts = location.optJSONArray("alerts") ?: JSONArray()
            val now = System.currentTimeMillis()

            if (preferences.optBoolean("critical", true)) {
                for (alertIndex in 0 until alerts.length()) {
                    if (isStopped) {
                        return Result.success()
                    }

                    val alert = alerts.optJSONObject(alertIndex) ?: continue
                    val id = alert.optString("id")
                    val signature = alert.optString("signature")
                    val metric = alert.optString("metric")
                    val value = current[metric]
                    val state = alertState(value, alert.optString("operator"), alert.optDouble("threshold", Double.NaN))
                    val saved = states.optJSONObject(id)
                    val previousState = if (saved == null || saved.optString("signature") != signature) {
                        alert.optString("lastState").takeUnless { it == "null" }
                    } else {
                        saved.optString("state").takeUnless { it == "null" }
                    }

                    if (state == "exceeded" && previousState != "exceeded" &&
                        ClimateAlertSchedule.isActive(applicationContext, id, signature)) {
                        showNotification(
                            context = applicationContext,
                            locationId = location.optString("id"),
                            locationName = location.optString("name"),
                            alert = alert,
                            channelId = CRITICAL_CHANNEL_ID,
                            title = alert.optString("notificationTitle").ifBlank { "Elver alert" },
                            message = alert.optString("notificationMessage").ifBlank { "A configured climate threshold was exceeded." },
                            notificationId = id.hashCode(),
                        )
                    }

                    states.put(
                        id,
                        JSONObject()
                            .put("signature", signature)
                            .put("state", state)
                            .put("evaluatedAt", now),
                    )
                }
            }

            if (recommendationRules.length() > 0) {
                recommendationNotificationSent = evaluateRecommendations(
                    forecast = forecast,
                    location = location,
                    rules = recommendationRules,
                    states = states,
                    notificationAlreadySent = recommendationNotificationSent,
                )
            }
        }

        ClimateAlertSchedule.saveAlertStates(applicationContext, states)

        return if (hadRequestFailure) Result.retry() else Result.success()
    }

    private fun fetchForecast(endpoint: String, latitude: Double, longitude: Double): JSONObject? {
        if (!latitude.isFinite() || !longitude.isFinite() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) {
            return null
        }

        val uri = Uri.parse(endpoint).buildUpon()
            .appendQueryParameter("latitude", latitude.toString())
            .appendQueryParameter("longitude", longitude.toString())
            .appendQueryParameter("current", METRICS.joinToString(","))
            .appendQueryParameter("hourly", "temperature_2m,precipitation")
            .appendQueryParameter("forecast_hours", "8")
            .appendQueryParameter("timezone", "auto")
            .appendQueryParameter("timeformat", "unixtime")
            .build()
        val connection = URL(uri.toString()).openConnection() as HttpURLConnection

        return try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 8_000
            connection.requestMethod = "GET"

            if (connection.responseCode !in 200..299) {
                return null
            }

            connection.inputStream.bufferedReader().use { reader -> JSONObject(reader.readText()) }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun currentValues(forecast: JSONObject): Map<String, Double?> {
        val current = forecast.optJSONObject("current") ?: return emptyMap()

        return METRICS.associateWith { metric ->
            val value = current.optDouble(metric, Double.NaN)
            value.takeIf { it.isFinite() }
        }
    }

    private fun evaluateRecommendations(
        forecast: JSONObject,
        location: JSONObject,
        rules: JSONArray,
        states: JSONObject,
        notificationAlreadySent: Boolean,
    ): Boolean {
        val current = currentValues(forecast)
        val hourly = forecast.optJSONObject("hourly")
        val locationId = location.optString("id")
        val locationName = location.optString("name")
        var candidate: JSONObject? = null

        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            val code = rule.optString("code")
            val active = recommendationActive(code, rule, current, hourly)
            val stateKey = "recommendation:$locationId:$code"
            val signature = rule.toString()
            val saved = states.optJSONObject(stateKey)
            val previousState = saved
                ?.takeIf { it.optString("signature") == signature }
                ?.optString("state")
                .takeUnless { it == "null" }

            if (active && previousState != "active" && (candidate == null ||
                    priorityRank(rule.optString("priority")) > priorityRank(candidate?.optString("priority").orEmpty()))) {
                candidate = rule
            }

            states.put(
                stateKey,
                JSONObject()
                    .put("signature", signature)
                    .put("state", if (active) "active" else "normal")
                    .put("evaluatedAt", System.currentTimeMillis()),
            )
        }

        if (notificationAlreadySent || candidate == null) {
            return notificationAlreadySent
        }

        val rule = candidate ?: return notificationAlreadySent
        if (!ClimateAlertSchedule.isRecommendationActive(applicationContext, locationId, rule)) {
            return notificationAlreadySent
        }

        val code = rule.optString("code")
        val stateKey = "recommendation:$locationId:$code"
        showNotification(
            context = applicationContext,
            locationId = locationId,
            locationName = locationName,
            alert = rule,
            channelId = RECOMMENDATION_CHANNEL_ID,
            title = rule.optString("title"),
            message = rule.optString("message").replace("{location}", locationName),
            notificationId = stateKey.hashCode(),
        )

        return true
    }

    private fun priorityRank(priority: String): Int = when (priority) {
        "critical" -> 3
        "action" -> 2
        "info" -> 1
        else -> 0
    }

    private fun recommendationActive(
        code: String,
        rule: JSONObject,
        current: Map<String, Double?>,
        hourly: JSONObject?,
    ): Boolean {
        return when (code) {
            "heat_humidity" -> {
                val temperature = current["temperature_2m"]
                val humidity = current["relative_humidity_2m"]
                val apparent = current["apparent_temperature"]
                (temperature != null && humidity != null
                    && temperature >= rule.optDouble("temperature", 32.0)
                    && humidity >= rule.optDouble("humidity", 70.0))
                    || (apparent != null && apparent >= rule.optDouble("apparent_temperature", 36.0))
            }
            "uv_high" -> (current["uv_index"] ?: 0.0) >= rule.optDouble("uv", 6.0)
            "strong_wind" -> (current["wind_speed_10m"] ?: 0.0) >= rule.optDouble("wind", 35.0)
            "rain_soon" -> hourlyHasRain(hourly, rule.optDouble("precipitation", 0.5))
            "rapid_temperature_change" -> rapidTemperatureChange(hourly, rule.optDouble("change", 6.0))
            else -> false
        }
    }

    private fun hourlyHasRain(hourly: JSONObject?, threshold: Double): Boolean {
        val values = hourly?.optJSONArray("precipitation") ?: return false

        for (index in 0 until minOf(values.length(), 3)) {
            if (values.optDouble(index, 0.0) >= threshold) {
                return true
            }
        }

        return false
    }

    private fun rapidTemperatureChange(hourly: JSONObject?, threshold: Double): Boolean {
        val values = hourly?.optJSONArray("temperature_2m") ?: return false
        if (values.length() < 2) {
            return false
        }

        return abs(values.optDouble(values.length() - 1) - values.optDouble(0)) >= threshold
    }

    private fun alertState(value: Double?, operator: String, threshold: Double): String {
        if (value == null || !threshold.isFinite()) {
            return "no_data"
        }

        val exceeded = when (operator) {
            "above" -> value > threshold
            "below" -> value < threshold
            else -> false
        }

        return if (exceeded) "exceeded" else "normal"
    }

    private fun showNotification(
        context: Context,
        locationId: String,
        locationName: String,
        alert: JSONObject,
        channelId: String,
        title: String,
        message: String,
        notificationId: Int,
    ) {
        if (!ClimateAlertSchedule.notificationAllowed(context)) {
            return
        }

        val isRecommendation = channelId == RECOMMENDATION_CHANNEL_ID
        val route = if (isRecommendation) {
            "/alerts"
        } else {
            notificationRoute(locationId, alert)
        }
        val locationIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ?.takeIf {
                isRecommendation || (locationId.isNotBlank() && alert.optString("id").isNotBlank())
            }
            ?.putExtra("notification_url", route)
        val contentIntent = locationIntent?.let {
            PendingIntent.getActivity(
                context,
                notificationId,
                it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val notificationIcon = context.resources.getIdentifier(
            "ic_climate_alert",
            "drawable",
            context.packageName,
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(notificationIcon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setPriority(if (channelId == CRITICAL_CHANNEL_ID) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)

        contentIntent?.let(notification::setContentIntent)
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification.build())
        } catch (_: SecurityException) {
            // The user can revoke permission between the check and notification delivery.
        }
    }

    private fun secureForecastUrl(value: String): String? {
        val candidate = value.ifBlank { "https://api.open-meteo.com/v1/forecast" }
        val uri = runCatching { Uri.parse(candidate) }.getOrNull() ?: return null

        return candidate.takeIf { uri.scheme == "https" && !uri.host.isNullOrBlank() }
    }

    private fun notificationRoute(locationId: String, alert: JSONObject): String =
        "/alerts/location/$locationId/alert/${alert.optString("id")}"

    companion object {
        private val METRICS = listOf(
            "temperature_2m",
            "relative_humidity_2m",
            "precipitation",
            "wind_speed_10m",
            "apparent_temperature",
            "uv_index",
        )
    }
}
