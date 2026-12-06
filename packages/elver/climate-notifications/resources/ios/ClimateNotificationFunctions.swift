import BackgroundTasks
import Foundation
import UIKit
import UserNotifications

enum ClimateNotificationFunctions {
    private static let permissionEvent = "App\\Events\\ClimateNotificationPermissionResult"

    final class CheckPermission: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            let event = parameters["event"] as? String ?? permissionEvent
            let id = parameters["id"] as? String

            ClimateNotificationPermission.currentStatus { granted in
                ClimateNotificationPermission.dispatch(event: event, id: id, granted: granted)
            }

            return BridgeResponse.success(data: [:])
        }
    }

    final class RequestPermission: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            let event = parameters["event"] as? String ?? permissionEvent
            let id = parameters["id"] as? String

            UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { granted, _ in
                ClimateNotificationPermission.dispatch(event: event, id: id, granted: granted)
            }

            return BridgeResponse.success(data: [:])
        }
    }

    final class SyncSchedule: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            guard JSONSerialization.isValidJSONObject(parameters),
                  let data = try? JSONSerialization.data(withJSONObject: parameters),
                  let schedule = String(data: data, encoding: .utf8) else {
                return BridgeResponse.error(code: "INVALID_SCHEDULE", message: "Invalid climate alert schedule")
            }

            ClimateAlertBackground.sync(schedule: schedule)

            return BridgeResponse.success(data: [:])
        }
    }

    static func initialize() {
        UNUserNotificationCenter.current().delegate = ClimateNotificationDelegate.shared
        ClimateAlertBackground.initialize()
    }
}

private final class ClimateNotificationDelegate: NSObject, UNUserNotificationCenterDelegate {
    static let shared = ClimateNotificationDelegate()

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .sound])
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        if let route = response.notification.request.content.userInfo["notification_url"] as? String {
            let payload: [String: String] = ["uri": route]
            if let data = try? JSONSerialization.data(withJSONObject: payload),
               let json = String(data: data, encoding: .utf8) {
                NativeElementBridge.sendNativeEvent(eventName: "__deeplink", payloadJson: json)
            }
        }

        completionHandler()
    }
}

private enum ClimateNotificationPermission {
    static func currentStatus(completion: @escaping (Bool) -> Void) {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            let allowed = settings.authorizationStatus == .authorized
                || settings.authorizationStatus == .provisional
                || settings.authorizationStatus == .ephemeral
            completion(allowed)
        }
    }

    static func dispatch(event: String, id: String?, granted: Bool) {
        var payload: [String: Any] = ["granted": granted]
        if let id {
            payload["id"] = id
        }

        DispatchQueue.main.async {
            LaravelBridge.shared.send?(event, payload)
        }
    }
}

private struct ClimateForecast {
    let current: [String: Double]
    let hourly: [String: [Double]]
}

private enum ClimateAlertBackground {
    private static let taskIdentifier = "dev.momotombo.elver.climate-alert-refresh"
    private static let scheduleKey = "elver.climate-alerts.schedule"
    private static let alertStatesKey = "elver.climate-alerts.states"
    private static let legacyScheduleKey = "agroclima.climate-alerts.schedule"
    private static let legacyAlertStatesKey = "agroclima.climate-alerts.states"
    private static let defaultForecastUrl = "https://api.open-meteo.com/v1/forecast"
    private static let refreshInterval: TimeInterval = 60 * 60
    private static let currentMetrics = [
        "temperature_2m",
        "relative_humidity_2m",
        "precipitation",
        "wind_speed_10m",
        "apparent_temperature",
        "uv_index",
    ]
    private static let hourlyMetrics = ["temperature_2m", "precipitation"]
    private static let registered = BGTaskScheduler.shared.register(
        forTaskWithIdentifier: taskIdentifier,
        using: nil
    ) { task in
        guard let refreshTask = task as? BGAppRefreshTask else {
            task.setTaskCompleted(success: false)
            return
        }

        perform(refreshTask)
    }

    static func initialize() {
        guard registered else {
            return
        }

        migrateLegacyStorage()
        scheduleStoredTask()
    }

    static func sync(schedule: String) {
        migrateLegacyStorage()
        UserDefaults.standard.set(schedule, forKey: scheduleKey)

        guard let object = try? JSONSerialization.jsonObject(with: Data(schedule.utf8)) as? [String: Any] else {
            cancel()
            return
        }

        reconcileStates(with: object)
        guard hasScheduledNotifications(in: object) else {
            cancel()
            return
        }

        ClimateNotificationPermission.currentStatus { granted in
            if granted {
                scheduleNext()
            } else {
                cancel()
            }
        }
    }

    private static func perform(_ task: BGAppRefreshTask) {
        migrateLegacyStorage()
        guard let schedule = storedSchedule(), hasScheduledNotifications(in: schedule) else {
            cancel()
            task.setTaskCompleted(success: true)
            return
        }

        scheduleNext()

        var operation: Task<Void, Never>?
        task.expirationHandler = {
            operation?.cancel()
        }

        operation = Task {
            let granted = await notificationsAllowed()
            let success = granted ? await refresh(schedule: schedule) : true

            if !granted {
                cancel()
            }

            task.setTaskCompleted(success: success)
        }
    }

    private static func refresh(schedule: [String: Any]) async -> Bool {
        let preferences = schedule["notifications"] as? [String: Any] ?? [:]
        guard let locations = schedule["locations"] as? [[String: Any]],
              preferences["enabled"] as? Bool ?? true else {
            return false
        }

        let forecastUrl = secureForecastUrl(schedule["forecastUrl"] as? String)
        let customAlertsEnabled = preferences["critical"] as? Bool ?? true
        let recommendationRules = schedule["recommendationRules"] as? [[String: Any]] ?? []
        var states = UserDefaults.standard.dictionary(forKey: alertStatesKey) as? [String: [String: Any]] ?? [:]
        var succeeded = true
        var recommendationNotificationSent = false

        for location in locations {
            if Task.isCancelled {
                return false
            }

            guard let latitude = location["latitude"] as? Double,
                  let longitude = location["longitude"] as? Double,
                  let forecast = await fetchForecast(
                    endpoint: forecastUrl,
                    latitude: latitude,
                    longitude: longitude
                  ) else {
                succeeded = false
                continue
            }

            let evaluatedAt = Date().timeIntervalSince1970 * 1_000
            let alerts = location["alerts"] as? [[String: Any]] ?? []

            if customAlertsEnabled {
                for alert in alerts {
                    guard let id = stringValue(alert["id"]),
                          let signature = alert["signature"] as? String,
                          let metric = alert["metric"] as? String,
                          let operatorValue = alert["operator"] as? String,
                          let threshold = numberValue(alert["threshold"]) else {
                        continue
                    }

                    guard isActive(id: id, signature: signature) else {
                        continue
                    }

                    let state = alertState(
                        forecast.current[metric],
                        comparison: operatorValue,
                        threshold: threshold
                    )
                    let saved = states[id]
                    let previousState = saved?["signature"] as? String == signature
                        ? saved?["state"] as? String
                        : alert["lastState"] as? String

                    if state == "exceeded", previousState != "exceeded",
                       isActive(id: id, signature: signature) {
                        await showNotification(location: location, alert: alert)
                    }

                    states[id] = [
                        "signature": signature,
                        "state": state,
                        "evaluatedAt": evaluatedAt,
                    ]
                }
            }

            if !recommendationRules.isEmpty {
                if let recommendation = evaluateRecommendations(
                    forecast: forecast,
                    location: location,
                    rules: recommendationRules,
                    states: &states,
                    evaluatedAt: evaluatedAt
                ), !recommendationNotificationSent,
                   let code = recommendation["code"] as? String,
                   let locationId = stringValue(location["id"]),
                   isActiveRecommendation(
                    locationId: locationId,
                    code: code,
                    signature: recommendationSignature(recommendation)
                   ) {
                    await showRecommendationNotification(
                        location: location,
                        rule: recommendation,
                        locationId: locationId,
                        code: code
                    )
                    recommendationNotificationSent = true
                }
            }
        }

        let activeAlerts = activeAlertSignatures()
        UserDefaults.standard.set(states.filter { key, state in
            key.hasPrefix("recommendation:") || activeAlerts[key] == state["signature"] as? String
        }, forKey: alertStatesKey)
        return succeeded
    }

    private static func fetchForecast(
        endpoint: URL,
        latitude: Double,
        longitude: Double
    ) async -> ClimateForecast? {
        guard (-90...90).contains(latitude), (-180...180).contains(longitude),
              var components = URLComponents(url: endpoint, resolvingAgainstBaseURL: false) else {
            return nil
        }

        components.queryItems = [
            URLQueryItem(name: "latitude", value: String(latitude)),
            URLQueryItem(name: "longitude", value: String(longitude)),
            URLQueryItem(name: "current", value: currentMetrics.joined(separator: ",")),
            URLQueryItem(name: "hourly", value: hourlyMetrics.joined(separator: ",")),
            URLQueryItem(name: "forecast_hours", value: "8"),
            URLQueryItem(name: "timezone", value: "auto"),
            URLQueryItem(name: "timeformat", value: "unixtime"),
        ]

        guard let url = components.url else {
            return nil
        }

        var request = URLRequest(url: url)
        request.timeoutInterval = 10

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let response = response as? HTTPURLResponse,
                  (200...299).contains(response.statusCode),
                  let payload = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let current = payload["current"] as? [String: Any] else {
                return nil
            }

            var values: [String: Double] = [:]

            for metric in currentMetrics {
                if let value = numberValue(current[metric]) {
                    values[metric] = value
                }
            }

            var hourlyValues: [String: [Double]] = [:]
            let hourly = payload["hourly"] as? [String: Any] ?? [:]
            for metric in hourlyMetrics {
                guard let values = hourly[metric] as? [Any] else {
                    continue
                }
                hourlyValues[metric] = values.compactMap(numberValue)
            }

            return ClimateForecast(current: values, hourly: hourlyValues)
        } catch {
            return nil
        }
    }

    private static func alertState(_ value: Double?, comparison: String, threshold: Double) -> String {
        guard let value, value.isFinite, threshold.isFinite else {
            return "no_data"
        }

        let exceeded = comparison == "above" ? value > threshold : comparison == "below" ? value < threshold : false
        return exceeded ? "exceeded" : "normal"
    }

    private static func showNotification(location: [String: Any], alert: [String: Any]) async {
        let name = location["name"] as? String ?? "your location"
        let label = alert["label"] as? String ?? "A climate metric"
        let unit = alert["unit"] as? String ?? ""
        let operatorPhrase = alert["operator"] as? String == "above" ? "exceeded" : "fell below"
        let threshold = alert["displayThreshold"] as? String
            ?? String(format: "%.1f", locale: Locale.current, numberValue(alert["threshold"]) ?? 0)
        let displayUnit = alert["displayUnit"] as? String ?? unit
        let title = nonEmptyString(alert["notificationTitle"]) ?? "Climate alert"
        let message = nonEmptyString(alert["notificationMessage"])
            ?? "\(label) \(operatorPhrase) \(threshold) \(displayUnit) in \(name)."
        let alertId = stringValue(alert["id"]) ?? UUID().uuidString
        let locationId = stringValue(location["id"])
        let route = locationId.map { "/alerts/location/\($0)/alert/\(alertId)" }

        await postNotification(
            title: title,
            message: message,
            identifier: "climate-alert-\(alertId)",
            route: route
        )
    }

    private static func showRecommendationNotification(
        location: [String: Any],
        rule: [String: Any],
        locationId: String,
        code: String
    ) async {
        let locationName = location["name"] as? String ?? "your location"
        let title = nonEmptyString(rule["title"]) ?? "Weather recommendation"
        let message = (nonEmptyString(rule["message"]) ?? "A weather recommendation is available for {location}.")
            .replacingOccurrences(of: "{location}", with: locationName)

        await postNotification(
            title: title,
            message: message,
            identifier: "climate-recommendation-\(locationId)-\(code)",
            route: "/alerts"
        )
    }

    private static func postNotification(title: String, message: String, identifier: String, route: String?) async {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = message
        content.sound = .default

        if let route {
            content.userInfo = ["notification_url": route]
        }

        let request = UNNotificationRequest(
            identifier: identifier,
            content: content,
            trigger: nil
        )
        do {
            try await UNUserNotificationCenter.current().add(request)
        } catch {
            NSLog("Unable to post climate alert notification: %@", error.localizedDescription)
        }
    }

    private static func evaluateRecommendations(
        forecast: ClimateForecast,
        location: [String: Any],
        rules: [[String: Any]],
        states: inout [String: [String: Any]],
        evaluatedAt: Double
    ) -> [String: Any]? {
        let locationId = stringValue(location["id"]) ?? ""
        var candidate: [String: Any]?

        for rule in rules {
            guard let code = rule["code"] as? String else {
                continue
            }

            let active = recommendationIsActive(code: code, rule: rule, forecast: forecast)
            let stateKey = "recommendation:\(locationId):\(code)"
            let signature = recommendationSignature(rule)
            let saved = states[stateKey]
            let previousState = saved?["signature"] as? String == signature
                ? saved?["state"] as? String
                : nil

            if active, previousState != "active",
               candidate == nil || priorityRank(rule["priority"] as? String) > priorityRank(candidate?["priority"] as? String) {
                candidate = rule
            }

            states[stateKey] = [
                "signature": signature,
                "state": active ? "active" : "normal",
                "evaluatedAt": evaluatedAt,
            ]
        }

        return candidate
    }

    private static func recommendationIsActive(
        code: String,
        rule: [String: Any],
        forecast: ClimateForecast
    ) -> Bool {
        let current = forecast.current
        let hourly = forecast.hourly

        switch code {
        case "heat_humidity":
            let hotAndHumid = (current["temperature_2m"] ?? -.infinity) >= (numberValue(rule["temperature"]) ?? 32)
                && (current["relative_humidity_2m"] ?? -.infinity) >= (numberValue(rule["humidity"]) ?? 70)
            let apparentTemperature = (current["apparent_temperature"] ?? -.infinity)
                >= (numberValue(rule["apparent_temperature"]) ?? 36)
            return hotAndHumid || apparentTemperature
        case "uv_high":
            return (current["uv_index"] ?? 0) >= (numberValue(rule["uv"]) ?? 6)
        case "strong_wind":
            return (current["wind_speed_10m"] ?? 0) >= (numberValue(rule["wind"]) ?? 35)
        case "rain_soon":
            let precipitation = hourly["precipitation"] ?? []
            let threshold = numberValue(rule["precipitation"]) ?? 0.5
            return precipitation.prefix(3).contains { $0 >= threshold }
        case "rapid_temperature_change":
            let temperatures = hourly["temperature_2m"] ?? []
            guard temperatures.count >= 2 else {
                return false
            }
            return abs((temperatures.last ?? 0) - (temperatures.first ?? 0)) >= (numberValue(rule["change"]) ?? 6)
        default:
            return false
        }
    }

    private static func priorityRank(_ priority: String?) -> Int {
        switch priority {
        case "critical": return 3
        case "action": return 2
        case "info": return 1
        default: return 0
        }
    }

    private static func recommendationSignature(_ rule: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: rule, options: [.sortedKeys]),
              let signature = String(data: data, encoding: .utf8) else {
            return String(describing: rule)
        }
        return signature
    }

    private static func numberValue(_ value: Any?) -> Double? {
        guard let number = value as? NSNumber else {
            return value as? Double
        }
        let result = number.doubleValue
        return result.isFinite ? result : nil
    }

    private static func stringValue(_ value: Any?) -> String? {
        if let string = value as? String {
            return string
        }
        if let number = value as? NSNumber {
            return number.stringValue
        }
        return nil
    }

    private static func nonEmptyString(_ value: Any?) -> String? {
        guard let string = value as? String, !string.isEmpty else {
            return nil
        }
        return string
    }

    private static func reconcileStates(with schedule: [String: Any]) {
        guard let locations = schedule["locations"] as? [[String: Any]] else {
            return
        }

        let previous = UserDefaults.standard.dictionary(forKey: alertStatesKey) as? [String: [String: Any]] ?? [:]
        var next: [String: [String: Any]] = [:]

        for (key, state) in previous where key.hasPrefix("recommendation:") {
            next[key] = state
        }

        for location in locations {
            guard let alerts = location["alerts"] as? [[String: Any]] else {
                continue
            }

            for alert in alerts {
                guard let id = stringValue(alert["id"]),
                      let signature = alert["signature"] as? String else {
                    continue
                }

                let timestamp = (alert["lastEvaluatedAt"] as? NSNumber)?.doubleValue ?? 0
                let saved = previous[id]
                if saved?["signature"] as? String != signature
                    || timestamp > (saved?["evaluatedAt"] as? Double ?? 0) {
                    next[id] = [
                        "signature": signature,
                        "state": alert["lastState"] as? String ?? "",
                        "evaluatedAt": timestamp,
                    ]
                } else if let saved {
                    next[id] = saved
                }
            }
        }

        UserDefaults.standard.set(next, forKey: alertStatesKey)
    }

    private static func hasCustomAlerts(in schedule: [String: Any]) -> Bool {
        (schedule["locations"] as? [[String: Any]])?.contains {
            !($0["alerts"] as? [[String: Any]] ?? []).isEmpty
        } ?? false
    }

    private static func hasScheduledNotifications(in schedule: [String: Any]) -> Bool {
        guard let locations = schedule["locations"] as? [[String: Any]], !locations.isEmpty else {
            return false
        }

        let preferences = schedule["notifications"] as? [String: Any] ?? [:]
        guard preferences["enabled"] as? Bool ?? true else {
            return false
        }

        let hasEnabledCustomAlerts = (preferences["critical"] as? Bool ?? true) && hasCustomAlerts(in: schedule)
        let hasRecommendations = !(schedule["recommendationRules"] as? [[String: Any]] ?? []).isEmpty
        return hasEnabledCustomAlerts || hasRecommendations
    }

    private static func isActive(id: String, signature: String) -> Bool {
        guard let schedule = storedSchedule(),
              let preferences = schedule["notifications"] as? [String: Any],
              preferences["enabled"] as? Bool ?? true,
              preferences["critical"] as? Bool ?? true else {
            return false
        }

        return activeAlertSignatures()[id] == signature
    }

    private static func isActiveRecommendation(locationId: String, code: String, signature: String) -> Bool {
        guard let schedule = storedSchedule(),
              let preferences = schedule["notifications"] as? [String: Any],
              preferences["enabled"] as? Bool ?? true,
              let locations = schedule["locations"] as? [[String: Any]],
              let rules = schedule["recommendationRules"] as? [[String: Any]] else {
            return false
        }

        return locations.contains { location in
            guard stringValue(location["id"]) == locationId else {
                return false
            }
            return rules.contains { rule in
                rule["code"] as? String == code && recommendationSignature(rule) == signature
            }
        }
    }

    private static func activeAlertSignatures() -> [String: String] {
        guard let schedule = storedSchedule(),
              let locations = schedule["locations"] as? [[String: Any]] else {
            return [:]
        }

        var signatures: [String: String] = [:]
        for location in locations {
            for alert in (location["alerts"] as? [[String: Any]] ?? []) {
                guard let id = stringValue(alert["id"]),
                      let signature = alert["signature"] as? String else {
                    continue
                }
                signatures[id] = signature
            }
        }

        return signatures
    }

    private static func storedSchedule() -> [String: Any]? {
        guard let raw = UserDefaults.standard.string(forKey: scheduleKey),
              let data = raw.data(using: .utf8) else {
            return nil
        }

        return try? JSONSerialization.jsonObject(with: data) as? [String: Any]
    }

    private static func migrateLegacyStorage() {
        let defaults = UserDefaults.standard
        if defaults.string(forKey: scheduleKey) == nil,
           let legacySchedule = defaults.string(forKey: legacyScheduleKey) {
            defaults.set(legacySchedule, forKey: scheduleKey)
        }
        if defaults.object(forKey: alertStatesKey) == nil,
           let legacyStates = defaults.object(forKey: legacyAlertStatesKey) {
            defaults.set(legacyStates, forKey: alertStatesKey)
        }
    }

    private static func scheduleStoredTask() {
        guard let schedule = storedSchedule(), hasScheduledNotifications(in: schedule) else {
            cancel()
            return
        }

        ClimateNotificationPermission.currentStatus { granted in
            if granted {
                scheduleNext()
            }
        }
    }

    private static func scheduleNext() {
        let request = BGAppRefreshTaskRequest(identifier: taskIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: refreshInterval)

        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            NSLog("Unable to schedule climate alert refresh: %@", error.localizedDescription)
        }
    }

    private static func cancel() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskIdentifier)
    }

    private static func notificationsAllowed() async -> Bool {
        await withCheckedContinuation { continuation in
            ClimateNotificationPermission.currentStatus { granted in
                continuation.resume(returning: granted)
            }
        }
    }

    private static func secureForecastUrl(_ value: String?) -> URL {
        let candidate = URL(string: value ?? defaultForecastUrl)
        if let candidate, candidate.scheme == "https", candidate.host != nil {
            return candidate
        }

        return URL(string: defaultForecastUrl)!
    }
}
