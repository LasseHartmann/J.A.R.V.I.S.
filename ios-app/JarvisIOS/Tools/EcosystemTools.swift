import CoreLocation
import Foundation
import UserNotifications

/// One-shot CoreLocation GPS helper with clean timeout.
final class OneShotLocationHelper: NSObject, CLLocationManagerDelegate, @unchecked Sendable {
    private let manager = CLLocationManager()
    private var continuation: CheckedContinuation<CLLocation?, Never>?
    private var retained: OneShotLocationHelper?

    @MainActor
    static func fetchLocation() async -> CLLocation? {
        let helper = OneShotLocationHelper()
        return await helper.request()
    }

    @MainActor
    private func request() async -> CLLocation? {
        let status = manager.authorizationStatus
        if status == .denied || status == .restricted { return nil }
        return await withCheckedContinuation { (cont: CheckedContinuation<CLLocation?, Never>) in
            self.continuation = cont
            self.retained = self
            self.manager.delegate = self
            self.manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
            if status == .notDetermined {
                self.manager.requestWhenInUseAuthorization()
            } else {
                self.manager.requestLocation()
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 4.5) {
                self.finish(nil)
            }
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let s = manager.authorizationStatus
        if s == .authorizedWhenInUse || s == .authorizedAlways {
            manager.requestLocation()
        } else if s == .denied || s == .restricted {
            finish(nil)
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        finish(locations.last)
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        finish(nil)
    }

    private func finish(_ loc: CLLocation?) {
        let cont = continuation
        continuation = nil
        retained = nil
        cont?.resume(returning: loc)
    }
}

/// Schedules offline local iOS/iPadOS notifications for Jarvis reminders & Morning Briefings.
enum LocalReminderScheduler {
    static func syncAll(_ reminders: [JarvisReminder]) {
        let center = UNUserNotificationCenter.current()
        center.removeAllPendingNotificationRequests()
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        for rem in reminders where rem.active && !rem.deleted && rem.dismissedAtMs == 0 {
            let content = UNMutableNotificationContent()
            content.title = rem.isBriefing ? "J.A.R.V.I.S. Briefing · \(rem.title)" : "J.A.R.V.I.S. · \(rem.title)"
            content.body = rem.message.isEmpty ? rem.title : rem.message
            content.sound = .default

            let triggerDate = Date(timeIntervalSince1970: Double(rem.triggerAtMs) / 1000.0)
            let trigger: UNNotificationTrigger
            if rem.repeatDaily {
                let comps = Calendar.current.dateComponents([.hour, .minute], from: triggerDate)
                trigger = UNCalendarNotificationTrigger(dateMatching: comps, repeats: true)
            } else {
                guard rem.triggerAtMs > nowMs + 2_000 else { continue }
                let delay = max(2.0, Double(rem.triggerAtMs - nowMs) / 1000.0)
                trigger = UNTimeIntervalNotificationTrigger(timeInterval: delay, repeats: false)
            }
            let req = UNNotificationRequest(identifier: "jarvis_\(rem.syncUid)", content: content, trigger: trigger)
            center.add(req)
        }
    }

    static func removeDelivered(syncUids: [String]) {
        guard !syncUids.isEmpty else { return }
        let ids = syncUids.map { "jarvis_\($0)" }
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: ids)
        center.removeDeliveredNotifications(withIdentifiers: ids)
    }
}

// MARK: - Live Web, Weather, Location, Transit, Smart Home, Alexa & Memory/Reminder Tools

struct LiveWebAnswerTool: JarvisTool {
    let spec = ToolSpec(
        name: "live_web_answer",
        description: "Answers live real-time questions (news, sports, prices, opening hours, facts) via Gemini Google Search Grounding.",
        riskLevel: .safe,
        params: [ToolParamSpec("query", "string", "Search query to look up live.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let q = ((args["query"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return .fail("Missing search query.") }
        do {
            return .ok(try await ctx.geminiFactory().groundedWebSearch(query: q))
        } catch {
            return .fail("Live web search failed: \(error.localizedDescription)")
        }
    }
}

struct FetchWebpageTool: JarvisTool {
    let spec = ToolSpec(
        name: "fetch_webpage",
        description: "Fetches a webpage URL and returns readable plain text.",
        riskLevel: .safe,
        params: [ToolParamSpec("url", "string", "Webpage URL to read.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        var raw = ((args["url"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return .fail("Missing URL.") }
        if !raw.hasPrefix("http://") && !raw.hasPrefix("https://") { raw = "https://\(raw)" }
        guard let url = URL(string: raw) else { return .fail("Invalid URL.") }
        do {
            let (data, _) = try await URLSession.shared.data(from: url)
            let html = String(data: data, encoding: .utf8) ?? ""
            let stripped = html
                .replacingOccurrences(of: "(?is)<(script|style).*?>.*?</\\1>", with: " ", options: .regularExpression)
                .replacingOccurrences(of: "<[^>]+>", with: " ", options: .regularExpression)
                .replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            return .ok(String(stripped.prefix(2800)))
        } catch {
            return .fail("Could not read webpage: \(error.localizedDescription)")
        }
    }
}

struct GetCurrentLocationTool: JarvisTool {
    let spec = ToolSpec(
        name: "get_current_location",
        description: "Returns the device's current GPS city/address and coordinates.",
        riskLevel: .safe,
        params: []
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        if let loc = await OneShotLocationHelper.fetchLocation() {
            let geocoder = CLGeocoder()
            let place = (try? await geocoder.reverseGeocodeLocation(loc))?.first
            let desc = [place?.locality, place?.administrativeArea, place?.country]
                .compactMap { $0 }
                .joined(separator: ", ")
            return .ok("Current location: \(desc.isEmpty ? "Unknown" : desc) (\(String(format: "%.4f, %.4f", loc.coordinate.latitude, loc.coordinate.longitude)))")
        }
        return .fail("Location unavailable. Enable Location When In Use permission in Settings.")
    }
}

struct GetWeatherTool: JarvisTool {
    let spec = ToolSpec(
        name: "get_weather",
        description: "Gets live weather and 3-day forecast worldwide via Open-Meteo (uses device GPS or auto-detects city if omitted).",
        riskLevel: .safe,
        params: [ToolParamSpec("location", "string", "Optional city name (e.g. 'London', 'New York', 'Tokyo').")]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let locArg = ((args["location"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        var lat: Double? = nil
        var lon: Double? = nil
        var label = locArg

        if locArg.isEmpty {
            if let gps = await OneShotLocationHelper.fetchLocation() {
                lat = gps.coordinate.latitude
                lon = gps.coordinate.longitude
                let p = (try? await CLGeocoder().reverseGeocodeLocation(gps))?.first
                label = p?.locality ?? "Current Location"
            } else if let ipCity = await Self.detectIpCity() {
                label = ipCity
            }
        }

        if lat == nil {
            let q = label.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? label
            guard !q.isEmpty,
                  let geoUrl = URL(string: "https://geocoding-api.open-meteo.com/v1/search?name=\(q)&count=1&language=en&format=json"),
                  let (gData, _) = try? await URLSession.shared.data(from: geoUrl),
                  let gRoot = try? JSONSerialization.jsonObject(with: gData) as? [String: Any],
                  let results = gRoot["results"] as? [[String: Any]],
                  let first = results.first,
                  let rLat = first["latitude"] as? Double,
                  let rLon = first["longitude"] as? Double else {
                return .fail("Please specify a city name for weather.")
            }
            lat = rLat
            lon = rLon
            let n = (first["name"] as? String) ?? label
            let c = (first["country"] as? String) ?? ""
            label = c.isEmpty ? n : "\(n), \(c)"
        }

        guard let la = lat, let lo = lon,
              let wxUrl = URL(string: "https://api.open-meteo.com/v1/forecast?latitude=\(la)&longitude=\(lo)&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&forecast_days=3&timezone=auto") else {
            return .fail("Weather endpoint error.")
        }
        do {
            let (data, _) = try await URLSession.shared.data(from: wxUrl)
            guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let cur = root["current"] as? [String: Any] else {
                return .fail("Malformed weather response.")
            }
            let temp = cur["temperature_2m"] ?? "?"
            let feels = cur["apparent_temperature"] ?? "?"
            let wind = cur["wind_speed_10m"] ?? "?"
            let code = (cur["weather_code"] as? Int) ?? 0
            var lines = ["Weather in \(label): \(temp)°C (feels like \(feels)°C), \(Self.wmoCondition(code)), wind \(wind) km/h."]
            if let daily = root["daily"] as? [String: Any],
               let dates = daily["time"] as? [String],
               let tmax = daily["temperature_2m_max"] as? [Double],
               let tmin = daily["temperature_2m_min"] as? [Double],
               let pop = daily["precipitation_probability_max"] as? [Int] {
                for i in 0..<min(3, dates.count, tmax.count, tmin.count, pop.count) {
                    lines.append("- \(dates[i]): \(tmin[i])°C to \(tmax[i])°C, rain \(pop[i])%")
                }
            }
            return .ok(lines.joined(separator: "\n"))
        } catch {
            return .fail("Weather lookup error: \(error.localizedDescription)")
        }
    }

    static func detectIpCity() async -> String? {
        guard let url = URL(string: "https://get.geojs.io/v1/ip/geo.json"),
              let (data, _) = try? await URLSession.shared.data(from: url),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let city = json["city"] as? String, !city.isEmpty else {
            return nil
        }
        return city
    }

    static func wmoCondition(_ code: Int) -> String {
        switch code {
        case 0: return "Clear sky"
        case 1, 2, 3: return "Partly cloudy"
        case 45, 48: return "Fog"
        case 51...57: return "Drizzle"
        case 61...67: return "Rain"
        case 71...77: return "Snow"
        case 80...82: return "Rain showers"
        case 95...99: return "Thunderstorm"
        default: return "Mixed conditions"
        }
    }
}

struct GetPublicTransitTool: JarvisTool {
    let spec = ToolSpec(
        name: "get_public_transit",
        description: "Looks up live public transit routes and departure boards worldwide.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("destination", "string", "Destination station/stop or place.", required: true),
            ToolParamSpec("origin", "string", "Optional origin station/city (auto-uses GPS if omitted)."),
            ToolParamSpec("arrive_by", "string", "Optional arrival time HH:mm.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let dest = ((args["destination"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !dest.isEmpty else { return .fail("Missing destination.") }
        var origin = ((args["origin"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if origin.isEmpty, let gps = await OneShotLocationHelper.fetchLocation(),
           let p = (try? await CLGeocoder().reverseGeocodeLocation(gps))?.first {
            origin = p.locality ?? ""
        }
        let arrive = ((args["arrive_by"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let fromClause = origin.isEmpty ? "" : " from \(origin)"
        let arrClause = arrive.isEmpty ? " leaving now" : " arriving by \(arrive)"
        do {
            return .ok(try await ctx.geminiFactory().groundedWebSearch(query: "Live public transit\(fromClause) to \(dest)\(arrClause)"))
        } catch {
            return .fail("Transit lookup error: \(error.localizedDescription)")
        }
    }
}

struct SmartHomeControlTool: JarvisTool {
    let spec = ToolSpec(
        name: "smart_home_control",
        description: "Controls Home Assistant lights, switches, thermostats, scenes, or covers.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("domain", "string", "Domain (light, switch, climate, scene, cover, fan).", required: true),
            ToolParamSpec("service", "string", "Service (turn_on, turn_off, toggle, set_temperature).", required: true),
            ToolParamSpec("entity_id", "string", "Entity ID (e.g. light.living_room).", required: true),
            ToolParamSpec("brightness_pct", "integer", "Optional light brightness 0-100.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let base = ctx.settingsProvider().homeAssistantUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        let tok = ctx.keychain.getSecret(.homeAssistantToken)
        guard !base.isEmpty, !tok.isEmpty else {
            return .fail("Home Assistant is not configured yet. Set URL & Token in Settings -> Ecosystem.")
        }
        let domain = ((args["domain"] as? String) ?? "").lowercased()
        let service = ((args["service"] as? String) ?? "").lowercased()
        let entityId = (args["entity_id"] as? String) ?? ""
        guard let url = URL(string: "\(base)/api/services/\(domain)/\(service)") else { return .fail("Invalid HA URL.") }
        var body: [String: Any] = ["entity_id": entityId]
        if let br = args["brightness_pct"] as? Int { body["brightness_pct"] = max(0, min(100, br)) }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("Bearer \(tok)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: body)
        do {
            let (_, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 500
            return (200...299).contains(code) ? .ok("Executed Home Assistant \(domain).\(service) on \(entityId).") : .fail("Home Assistant HTTP \(code).")
        } catch {
            return .fail("Home Assistant error: \(error.localizedDescription)")
        }
    }
}

struct ListSmartHomeEntitiesTool: JarvisTool {
    let spec = ToolSpec(
        name: "list_smart_home_entities",
        description: "Lists Home Assistant smart home entities.",
        riskLevel: .safe,
        params: [ToolParamSpec("query", "string", "Optional filter by room or device name.")]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let base = ctx.settingsProvider().homeAssistantUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        let tok = ctx.keychain.getSecret(.homeAssistantToken)
        guard !base.isEmpty, !tok.isEmpty, let url = URL(string: "\(base)/api/states") else {
            return .fail("Home Assistant is not configured yet.")
        }
        var req = URLRequest(url: url)
        req.setValue("Bearer \(tok)", forHTTPHeaderField: "Authorization")
        do {
            let (data, _) = try await URLSession.shared.data(for: req)
            guard let arr = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return .fail("Invalid HA data.") }
            let q = ((args["query"] as? String) ?? "").lowercased()
            let lines = arr.compactMap { obj -> String? in
                let id = (obj["entity_id"] as? String) ?? ""
                let st = (obj["state"] as? String) ?? ""
                let fn = ((obj["attributes"] as? [String: Any])?["friendly_name"] as? String) ?? id
                if !q.isEmpty && !id.lowercased().contains(q) && !fn.lowercased().contains(q) { return nil }
                return "\(id) | \(fn) | state=\(st)"
            }
            return .ok(lines.isEmpty ? "No matching Home Assistant entities." : lines.prefix(30).joined(separator: "\n"))
        } catch {
            return .fail("Home Assistant unreachable: \(error.localizedDescription)")
        }
    }
}

struct AlexaTriggerRoutineTool: JarvisTool {
    let spec = ToolSpec(
        name: "alexa_trigger_routine",
        description: "Triggers an Amazon Alexa routine via Voice Monkey or custom webhook.",
        riskLevel: .safe,
        params: [ToolParamSpec("routine_or_device", "string", "Voice Monkey trigger ID or routine name.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let s = ctx.settingsProvider()
        let tok = ctx.keychain.getSecret(.alexaVoiceMonkeyToken)
        let target = ((args["routine_or_device"] as? String) ?? s.alexaDefaultDevice).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !target.isEmpty else { return .fail("Missing Alexa routine/device ID.") }
        let enc = target.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? target
        let urlStr: String
        if !tok.isEmpty {
            urlStr = "https://api-v2.voicemonkey.io/trigger?token=\(tok)&device=\(enc)"
        } else if !s.alexaWebhookUrl.isEmpty {
            urlStr = s.alexaWebhookUrl.replacingOccurrences(of: "{routine}", with: enc)
        } else {
            return .fail("Configure Voice Monkey token or webhook URL in Settings -> Ecosystem.")
        }
        guard let url = URL(string: urlStr) else { return .fail("Invalid Alexa URL.") }
        do {
            let (_, resp) = try await URLSession.shared.data(from: url)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 500
            return (200...299).contains(code) ? .ok("Triggered Alexa routine '\(target)'.") : .fail("Alexa HTTP \(code).")
        } catch {
            return .fail("Alexa error: \(error.localizedDescription)")
        }
    }
}

struct AlexaAnnounceTool: JarvisTool {
    let spec = ToolSpec(
        name: "alexa_announce",
        description: "Speaks a voice announcement on an Amazon Echo speaker via Voice Monkey.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("message", "string", "Announcement message.", required: true),
            ToolParamSpec("device", "string", "Optional Echo/Voice Monkey device ID.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let tok = ctx.keychain.getSecret(.alexaVoiceMonkeyToken)
        guard !tok.isEmpty else { return .fail("Configure Voice Monkey token in Settings -> Ecosystem.") }
        let msg = ((args["message"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let dev = ((args["device"] as? String) ?? ctx.settingsProvider().alexaDefaultDevice).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !msg.isEmpty, !dev.isEmpty, let url = URL(string: "https://api-v2.voicemonkey.io/announcement") else {
            return .fail("Missing message or default Alexa device.")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["token": tok, "device": dev, "text": msg])
        do {
            let (_, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 500
            return (200...299).contains(code) ? .ok("Announced on Alexa '\(dev)'.") : .fail("Alexa HTTP \(code).")
        } catch {
            return .fail("Alexa error: \(error.localizedDescription)")
        }
    }
}

struct RememberFactTool: JarvisTool {
    let spec = ToolSpec(
        name: "remember_fact",
        description: "Saves a persistent memory fact (automatically synced across linked devices).",
        riskLevel: .safe,
        params: [
            ToolParamSpec("key", "string", "Short snake_case memory key.", required: true),
            ToolParamSpec("content", "string", "Fact or preference to remember.", required: true),
            ToolParamSpec("category", "string", "Optional category (preference, person, general).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let key = (args["key"] as? String) ?? ""
        let content = (args["content"] as? String) ?? ""
        guard !key.isEmpty, !content.isEmpty else { return .fail("Both key and content are required.") }
        ctx.store.upsertMemory(key: key, content: content, category: (args["category"] as? String) ?? "general")
        return .ok("Remembered \(key): \(content)")
    }
}

struct RecallMemoriesTool: JarvisTool {
    let spec = ToolSpec(
        name: "recall_memories",
        description: "Recalls saved persistent memories.",
        riskLevel: .safe,
        params: [ToolParamSpec("query", "string", "Optional search filter.")]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let q = ((args["query"] as? String) ?? "").lowercased()
        let items = ctx.store.listMemories().filter {
            q.isEmpty || $0.key.lowercased().contains(q) || $0.content.lowercased().contains(q)
        }
        if items.isEmpty { return .ok("No matching memories stored.") }
        return .ok(items.map { "- [\($0.category)] \($0.key): \($0.content)" }.joined(separator: "\n"))
    }
}

struct ForgetMemoryTool: JarvisTool {
    let spec = ToolSpec(
        name: "forget_memory",
        description: "Deletes a stored memory by key.",
        riskLevel: .safe,
        params: [ToolParamSpec("key", "string", "Memory key to forget.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let key = (args["key"] as? String) ?? ""
        return ctx.store.deleteMemory(key: key) ? .ok("Forgot '\(key)'.") : .fail("No memory found for '\(key)'.")
    }
}

struct CreateProtocolTool: JarvisTool {
    let spec = ToolSpec(
        name: "create_protocol",
        description: "Creates or updates a custom voice-triggered Stark Protocol.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("name", "string", "Protocol name.", required: true),
            ToolParamSpec("trigger_phrase", "string", "Voice trigger phrase.", required: true),
            ToolParamSpec("command_prompt", "string", "Actions to run when triggered.", required: true)
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let name = (args["name"] as? String) ?? ""
        let trig = (args["trigger_phrase"] as? String) ?? ""
        let prompt = (args["command_prompt"] as? String) ?? ""
        guard !name.isEmpty, !trig.isEmpty, !prompt.isEmpty else { return .fail("Missing protocol details.") }
        ctx.store.upsertProtocol(name: name, triggerPhrase: trig, description: String(prompt.prefix(80)), commandPrompt: prompt)
        return .ok("Saved protocol '\(name)' (trigger: \"\(trig)\").")
    }
}

struct DeleteProtocolTool: JarvisTool {
    let spec = ToolSpec(
        name: "delete_protocol",
        description: "Deletes a custom protocol by name or trigger phrase.",
        riskLevel: .safe,
        params: [ToolParamSpec("name", "string", "Protocol name or trigger phrase.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let q = (args["name"] as? String) ?? ""
        return ctx.store.deleteProtocol(triggerOrName: q) ? .ok("Deleted protocol '\(q)'.") : .fail("Protocol not found.")
    }
}

struct ScheduleReminderTool: JarvisTool {
    let spec = ToolSpec(
        name: "schedule_reminder",
        description: "Schedules a local notification reminder or daily Morning Briefing.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("title", "string", "Reminder title.", required: true),
            ToolParamSpec("message", "string", "Reminder message."),
            ToolParamSpec("in_minutes", "integer", "Trigger N minutes from now."),
            ToolParamSpec("time_hhmm", "string", "Optional 24h clock time HH:mm."),
            ToolParamSpec("repeat_daily", "boolean", "Repeat every day."),
            ToolParamSpec("is_briefing", "boolean", "Mark as Morning Briefing.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let title = ((args["title"] as? String) ?? "Reminder").trimmingCharacters(in: .whitespacesAndNewlines)
        let msg = ((args["message"] as? String) ?? title).trimmingCharacters(in: .whitespacesAndNewlines)
        let repeatDaily = (args["repeat_daily"] as? Bool) ?? false
        let isBriefing = (args["is_briefing"] as? Bool) ?? false

        var triggerDate = Date().addingTimeInterval(600)
        if let mins = args["in_minutes"] as? Int, mins > 0 {
            triggerDate = Date().addingTimeInterval(Double(mins) * 60.0)
        } else if let hhmm = args["time_hhmm"] as? String {
            let parts = hhmm.split(separator: ":")
            if parts.count == 2, let h = Int(parts[0]), let m = Int(parts[1]) {
                var comps = Calendar.current.dateComponents([.year, .month, .day], from: Date())
                comps.hour = h
                comps.minute = m
                if let candidate = Calendar.current.date(from: comps) {
                    triggerDate = candidate > Date() ? candidate : (Calendar.current.date(byAdding: .day, value: 1, to: candidate) ?? candidate)
                }
            }
        }
        let triggerMs = Int64(triggerDate.timeIntervalSince1970 * 1000.0)
        ctx.store.addReminder(title: title, message: msg, triggerAtMs: triggerMs, repeatDaily: repeatDaily, isBriefing: isBriefing)
        ctx.onReminderChanged()
        let fmt = DateFormatter()
        fmt.dateFormat = "HH:mm"
        return .ok("Scheduled reminder '\(title)' for \(fmt.string(from: triggerDate)).")
    }
}

struct ListRemindersTool: JarvisTool {
    let spec = ToolSpec(
        name: "list_reminders",
        description: "Lists active Jarvis reminders and scheduled briefings.",
        riskLevel: .safe,
        params: []
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let items = ctx.store.listReminders(activeOnly: true)
        if items.isEmpty { return .ok("No active Jarvis reminders.") }
        let fmt = DateFormatter()
        fmt.dateFormat = "EEE HH:mm"
        let lines = items.map { r in
            let d = Date(timeIntervalSince1970: Double(r.triggerAtMs) / 1000.0)
            return "- \(r.title) at \(fmt.string(from: d))\(r.repeatDaily ? " (daily)" : "")"
        }
        return .ok(lines.joined(separator: "\n"))
    }
}

struct CancelReminderTool: JarvisTool {
    let spec = ToolSpec(
        name: "cancel_reminder",
        description: "Cancels an active reminder by title or ID.",
        riskLevel: .safe,
        params: [ToolParamSpec("query", "string", "Reminder title or ID to cancel.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let q = (args["query"] as? String) ?? ""
        let ok = ctx.store.cancelReminder(syncUidOrTitle: q)
        if ok { ctx.onReminderChanged() }
        return ok ? .ok("Cancelled reminder '\(q)'.") : .fail("No active reminder matched '\(q)'.")
    }
}

struct DismissReminderTool: JarvisTool {
    let spec = ToolSpec(
        name: "dismiss_reminder",
        description: "Dismisses an active or ringing reminder everywhere across all connected J.A.R.V.I.S. mesh devices.",
        riskLevel: .safe,
        params: [ToolParamSpec("query", "string", "Reminder title or sync_uid to dismiss everywhere.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let q = ((args["query"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return .fail("Missing reminder title or ID.") }
        guard let dismissed = ctx.store.dismissReminder(syncUidOrTitle: q) else {
            return .fail("No active reminder matched '\(q)'.")
        }
        LocalReminderScheduler.removeDelivered(syncUids: [dismissed.syncUid])
        ctx.onReminderChanged()
        return .ok("Dismissed reminder '\(dismissed.title)' across all mesh devices.")
    }
}

struct DeepThinkSpecialistTool: JarvisTool {
    let spec = ToolSpec(
        name: "deep_think_specialist",
        description: "READ-ONLY deep reasoning specialist: escalates complex coding, debugging, math, formal proofs, multi-step planning, or detailed camera/shared image visual analysis via automatic multi-tier routing to Gemini 4 Neon (DEEP) or Gemini 4 Carbon (FRONTIER). IMPORTANT: This tool is strictly READ-ONLY — it CANNOT tap, type, fill forms, or draw on screen. For worksheets or forms on screen, use it ONLY to read and solve the questions, then write the solved answers onto static images/worksheets via draw_on_screen or execute concrete actions via the appropriate tools.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("task", "string", "Detailed problem, code snippet, debugging question, proof, or analysis task.", required: true),
            ToolParamSpec(
                "complexity",
                "string",
                "Optional reasoning tier: 'auto' (default, automatically chooses Gemini 4 Neon vs Carbon), 'deep' (Gemini 4 Neon), or 'frontier' (Gemini 4 Carbon).",
                enumValues: ["auto", "deep", "frontier"]
            ),
            ToolParamSpec("include_camera", "boolean", "If true, captures a live camera frame for detailed Gemini 4 inspection."),
            ToolParamSpec("include_shared_image", "boolean", "If true, attaches the currently shared photo or screenshot for deep visual analysis."),
            ToolParamSpec("lens", "string", "Optional camera lens ('back' or 'front') when include_camera is true.", enumValues: ["back", "front"])
        ]
    )

    private static func boolArg(_ args: [String: Any], _ key: String) -> Bool {
        if let b = args[key] as? Bool { return b }
        if let n = args[key] as? NSNumber { return n.intValue != 0 }
        if let s = args[key] as? String {
            let low = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            return low == "true" || low == "1" || low == "yes"
        }
        return false
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let task = ((args["task"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !task.isEmpty else { return .fail("Missing 'task' for deep_think_specialist.") }

        let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !apiKey.isEmpty else {
            return .fail("Gemini API key is required for deep_think_specialist. Add it in Settings -> AI Engine.")
        }

        let complexity = ((args["complexity"] as? String) ?? "auto").trimmingCharacters(in: .whitespacesAndNewlines)
        let includeCamera = Self.boolArg(args, "include_camera")
        let includeShared = Self.boolArg(args, "include_shared_image") || Self.boolArg(args, "include_screen")
        let lens = ((args["lens"] as? String) ?? "back").lowercased()

        var imageData: Data? = nil
        if includeShared {
            imageData = ctx.sharedImageProvider()
        }
        if imageData == nil && includeCamera {
            imageData = await CameraCaptureHelper.captureJPEG(lens: lens)
            if imageData == nil {
                return .fail("Could not capture camera frame for deep_think_specialist. Check Camera permission.")
            }
        }

        let route = ModelRouter.route(
            text: task,
            settings: ctx.settingsProvider(),
            taskKind: .deepThink,
            requestedComplexity: complexity.isEmpty ? "auto" : complexity
        )
        let specialist = GeminiClient(
            provider: .gemini,
            apiKey: apiKey,
            model: route.model,
            thinkingLevel: route.thinkingLevel
        )
        let tierName = route.tier == .frontier ? "Gemini 4 Carbon" : "Gemini 4 Neon"

        do {
            let answer = try await specialist.generateDeepResponse(
                prompt: task,
                imageJpeg: imageData,
                systemInstruction: "You are J.A.R.V.I.S. Deep Think Specialist running on \(tierName). Reason thoroughly and provide a clear, accurate, concise plain-text answer in the exact language of the task."
            )
            let trimmedAnswer = answer.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmedAnswer.isEmpty else {
                return .fail("Deep Think Specialist returned an empty response.")
            }
            return .ok(trimmedAnswer)
        } catch {
            return .fail("Deep Think Specialist error: \(error.localizedDescription)")
        }
    }
}

struct EndConversationTool: JarvisTool {
    let spec = ToolSpec(
        name: "end_conversation",
        description: "Ends the current active voice conversation cleanly after your brief spoken sign-off so J.A.R.V.I.S. does not reopen the follow-up microphone. ALWAYS call this whenever the user indicates they are done, satisfied, thanking you to wrap up, or saying goodbye (e.g. 'that's it', 'that's all', 'thank you Jarvis', 'thanks, I'm good', 'danke', 'das war's', 'fertig', 'alles klar, danke', 'tschüss'). After calling it, deliver a brief polite sign-off and the session will close automatically.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("farewell_reason", "string", "Optional brief reason for ending the conversation (e.g. 'user_thanked', 'farewell', 'task_complete').", required: false)
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        ctx.onEndConversationRequested()
        return .ok("Conversation marked to end cleanly after your brief sign-off.")
    }
}
