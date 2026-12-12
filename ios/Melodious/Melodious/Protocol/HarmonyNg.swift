import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Harmony-NG support: the replacement firmware's `hub_daemon` speaks REST and a WebSocket on
/// port 8089 (harmony-ng docs/API.md). `HubRestClient` and `HBusWebSocketClient` hand every call
/// for a hub whose `kind` is `.harmonyNg` to the functions here, so the rest of the app works
/// the same on both firmwares. docs/HARMONY_NG.md describes the mapping.
public enum HarmonyNg {
    public static let port = 8089

    // MARK: - Configuration

    /// Remote keys as Harmony-NG's key maps name them, to the keypad's own names.
    static let keyFromNg: [String: String] = [
        "Back": "PrevChannel",
        "NumberPlus": "Dash",
        "NumberEnter": "Enter",
        "Mute": "VolumeMute",
    ]

    static func appKey(_ ngKey: String) -> String? {
        if let mapped = keyFromNg[ngKey] { return mapped }
        if RemoteKeyMapping.deviceKeyAliases.contains(where: { $0.canonicalKey == ngKey }) { return ngKey }
        return RemoteKeyMapping.canonicalKey(for: ngKey)
    }

    static func label(for key: String) -> String {
        RemoteKeyMapping.keyLabels[key]
            ?? RemoteKeyMapping.deviceKeyAliases.first(where: { $0.canonicalKey == key })?.label
            ?? key
    }

    /// `name`, `id` and other text fields; numbers too, as text.
    static func text(_ any: Any?) -> String? {
        HubConfigParser.stringValue(any)
    }

    /// What a device most likely does in an activity, from its type and name.
    enum Role { case display, volume, channel, control, other }

    static func role(of device: [String: Any]) -> Role {
        let blob = "\(text(device["type"]) ?? "") \(text(device["name"]) ?? "") \(text(device["model"]) ?? "")".lowercased()
        func has(_ words: [String]) -> Bool { words.contains { blob.contains($0) } }
        let type = (text(device["type"]) ?? "").lowercased()
        if has(["television", "tv", "projector", "monitor", "display", "beamer"]) &&
            !has(["apple tv", "android tv", "google tv", "fire tv", "tv box", "set-top", "settop"]) { return .display }
        if has(["receiver", "amplifier", "amp", "soundbar", "sound bar", "audio", "speaker", "avr"]) { return .volume }
        if has(["cable", "satellite", "tuner", "set-top", "settop", "stb", "dvr", "pvr", "freeview", "sky"]) { return .channel }
        if has(["game", "console", "xbox", "playstation", "nintendo", "blu", "dvd", "stream", "media", "player",
                "apple tv", "roku", "shield", "fire tv", "chromecast", "kodi", "tv box", "music", "sonos"]) ||
            type == "bt" || type == "bthid" || type.contains("bluetooth") { return .control }
        return .other
    }

    static func transport(of device: [String: Any]) -> Int {
        let type = (text(device["type"]) ?? "").lowercased()
        // 32 is how the app marks Bluetooth; 64 would read as Home Assistant, so other kinds stay 1.
        return (type == "bt" || type == "bthid" || type.contains("bluetooth")) ? 32 : 1
    }

    /// The device ids of an activity: `deviceIds`, else the devices its sequences name (API.md 4.6).
    static func deviceIds(of activity: [String: Any]) -> [String] {
        if let list = activity["deviceIds"] as? [Any] {
            let ids = list.compactMap { text($0) }
            if !ids.isEmpty { return ids }
        }
        var ids: [String] = []
        for key in ["startSequence", "stopSequence"] {
            for step in activity[key] as? [[String: Any]] ?? [] {
                let type = (text(step["type"]) ?? "").lowercased()
                guard type == "command", let id = text(step["deviceId"]), !id.isEmpty, id != "0", !ids.contains(id) else { continue }
                ids.append(id)
            }
        }
        return ids
    }

    /// The device command bindings the hub's remote uses in an activity (API.md 7.6): the
    /// activity's own entry, then `"-1"`, then `"default"`.
    static func bindings(keyMap: [String: Any], activityId: String) -> [(key: String, deviceId: String, command: String)] {
        let activities = (keyMap["activities"] as? [String: Any])
            ?? keyMap.filter { $0.key != "devices" && $0.key != "layers" }
        var seen = Set<String>()
        var out: [(key: String, deviceId: String, command: String)] = []
        for entryId in [activityId, "-1", "default"] {
            guard let entry = activities[entryId] as? [String: Any] else { continue }
            for ngKey in entry.keys.sorted() {
                guard let binding = entry[ngKey] as? [String: Any],
                      (text(binding["action"]) ?? "device_cmd") == "device_cmd",
                      let deviceId = text(binding["deviceId"]),
                      let command = text(binding["command"]),
                      let key = appKey(ngKey), !seen.contains(key) else { continue }
                seen.insert(key)
                out.append((key, deviceId, command))
            }
        }
        return out
    }

    /// Builds the app's snapshot from `GET /api/inventory`, `/api/activities` and slot 1's key map.
    public static func parseConfig(inventory: Data, activities: Data, keyMap: Data?) throws -> HubConfigSnapshot {
        guard let inv = try? JSONSerialization.jsonObject(with: inventory) as? [String: Any],
              let acts = try? JSONSerialization.jsonObject(with: activities) as? [String: Any] else {
            throw HubApiError(message: "The Harmony-NG hub sent a configuration this app can't read")
        }
        let map = keyMap.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
        let rawDevices = inv["devices"] as? [[String: Any]] ?? []
        let rawActivities = (acts["activities"] as? [[String: Any]] ?? [])
            .sorted { (HubConfigParser.intValue($0["order"]) ?? 0) < (HubConfigParser.intValue($1["order"]) ?? 0) }

        let devices: [HubDevice] = rawDevices.compactMap { d in
            guard let id = text(d["id"]) else { return nil }
            let commands = (d["commands"] as? [[String: Any]] ?? []).compactMap { c -> DeviceCommand? in
                guard let name = text(c["name"]) else { return nil }
                return DeviceCommand(name: name, keyCode: text(c["keyCode"]) ?? "")
            }
            let inputs = commands.map(\.name)
                .filter { $0.count > 5 && $0.lowercased().hasPrefix("input") }
                .map { String($0.dropFirst(5)) }
            return HubDevice(
                id: id,
                name: text(d["name"]) ?? "Device \(id)",
                manufacturer: text(d["manufacturer"]) ?? "",
                model: text(d["model"]) ?? "",
                type: text(d["type"]) ?? "",
                transport: transport(of: d),
                btAddress: text(d["bdaddr"]) ?? "",
                commands: commands,
                inputs: inputs
            )
        }
        let devicesById = Dictionary(devices.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        let rawById = Dictionary(rawDevices.compactMap { d in text(d["id"]).map { ($0, d) } }, uniquingKeysWith: { a, _ in a })

        var activitiesOut: [HubActivity] = []
        var buttons: [String: [String: ResolvedButtonAction]] = [:]
        var softButtons: [String: [SoftButton]] = [:]
        for (index, a) in rawActivities.enumerated() {
            guard let id = text(a["id"]) else { continue }
            let ids = deviceIds(of: a).filter { devicesById[$0] != nil }
            let roles = ids.enumerated().map { order, deviceId -> HubRole in
                let roleType: String
                switch role(of: rawById[deviceId] ?? [:]) {
                case .display: roleType = "DisplayActivityRole"
                case .volume: roleType = "VolumeActivityRole"
                case .channel: roleType = "ChannelChangingActivityRole"
                case .control: roleType = "PlayMovieActivityRole"
                case .other: roleType = "PowerOnlyActivityRole"
                }
                return HubRole(deviceId: deviceId, roleType: roleType, powerOnOrder: order + 1, powerOffOrder: order + 1)
            }
            let name = text(a["name"]) ?? "Activity \(id)"
            activitiesOut.append(HubActivity(id: id, name: name, type: 1, activityOrder: index, roles: roles))

            var keys: [String: ResolvedButtonAction] = [:]
            for b in bindings(keyMap: map, activityId: id) {
                keys[b.key] = ResolvedButtonAction(
                    buttonKey: b.key,
                    buttonLabel: label(for: b.key),
                    pressDeviceId: b.deviceId,
                    pressDeviceName: devicesById[b.deviceId]?.name ?? "Device \(b.deviceId)",
                    pressCommand: b.command
                )
            }
            if keys.isEmpty {
                keys = defaultKeys(deviceIds: ids, devicesById: devicesById, rawById: rawById)
            }
            buttons[id] = keys

            let entry = ((map["activities"] as? [String: Any])?[id] as? [String: Any]) ?? [:]
            softButtons[id] = (entry["screen_buttons"] as? [[String: Any]] ?? []).enumerated().compactMap { order, b in
                guard let deviceId = text(b["deviceId"]), let command = text(b["command"]) else { return nil }
                return SoftButton(
                    label: text(b["label"]) ?? command,
                    deviceId: deviceId,
                    deviceName: devicesById[deviceId]?.name ?? "Device \(deviceId)",
                    command: command,
                    order: order,
                    functionGroupType: 0
                )
            }
        }
        return HubConfigSnapshot(
            revision: String(activitiesOut.count),
            activities: activitiesOut,
            devices: devices,
            activityButtons: buttons,
            activitySoftButtons: softButtons
        )
    }

    /// Keys for an activity the hub's key map has nothing for: volume to the receiver (else the
    /// TV), channels and numbers to the tuner, everything else to the player.
    static func defaultKeys(
        deviceIds: [String],
        devicesById: [String: HubDevice],
        rawById: [String: [String: Any]]
    ) -> [String: ResolvedButtonAction] {
        func first(_ wanted: [Role]) -> HubDevice? {
            for r in wanted {
                if let id = deviceIds.first(where: { role(of: rawById[$0] ?? [:]) == r }), let d = devicesById[id] { return d }
            }
            return nil
        }
        let volume = first([.volume, .display])
        let channel = first([.channel])
        let control = first([.control, .channel, .other, .display])
        var out: [String: ResolvedButtonAction] = [:]
        for spec in RemoteKeyMapping.deviceKeyAliases {
            let key = spec.canonicalKey
            if key == "Dash" || key == "Enter" { continue }
            let isVolume = key.hasPrefix("Volume")
            let isChannel = key.hasPrefix("Channel") || key.hasPrefix("Number")
            let candidates = (isVolume ? [volume] : isChannel ? [channel, control] : [control]).compactMap { $0 }
            for device in candidates {
                guard let cmd = RemoteKeyMapping.matchCommand(in: device.commands, aliases: spec.aliases) else { continue }
                out[key] = ResolvedButtonAction(
                    buttonKey: key,
                    buttonLabel: spec.label,
                    pressDeviceId: device.id,
                    pressDeviceName: device.name,
                    pressCommand: cmd.name
                )
                break
            }
        }
        return out
    }

    // MARK: - State

    /// `GET /api/activity` (and the WebSocket's `activity_state`): activity id and state 0..3.
    public static func parseActivityState(_ obj: [String: Any]) -> (activityId: String, state: Int)? {
        guard let id = text(obj["activity"]) ?? text(obj["currentId"]) else { return nil }
        return (id, HubConfigParser.intValue(obj["state"]) ?? 0)
    }

    public static func stateVersion(activityId: String, state: Int, queued: String?) -> String {
        "\(activityId)|\(state)|\(queued ?? "")"
    }

    // MARK: - WebSocket frames (API.md section 10)

    public static func wsURL(for endpoint: HubEndpoint) -> URL? {
        let host = endpoint.host.contains(":") && !endpoint.host.hasPrefix("[") ? "[\(endpoint.host)]" : endpoint.host
        return URL(string: "ws://\(host):\(endpoint.webUiPort)/ws")
    }

    /// The activity state in a pushed frame: `activity_state`, or the `snapshot` sent first.
    public static func stateEvent(from text: String) -> HBusStateDigestEvent? {
        guard let data = text.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        let state: [String: Any]?
        switch HubConfigParser.stringValue(root["type"]) {
        case "activity_state": state = root
        case "snapshot": state = root["activity_state"] as? [String: Any]
        default: state = nil
        }
        guard let s = state, let parsed = parseActivityState(s) else { return nil }
        return HBusStateDigestEvent(activityId: parsed.activityId, activityStatus: parsed.state, stateVersion: nil)
    }

    /// `send_command` for a held key: `press`, `hold` every 200 ms, `release` (API.md 10.3).
    public static func holdFrame(deviceId: String, command: String, status: String, msgId: Int) -> String {
        let obj: [String: Any] = [
            "action": "send_command",
            "deviceId": deviceId,
            "command": command,
            "cmdAction": status,
            "live": true,
            "msgId": msgId,
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys]),
              let text = String(data: data, encoding: .utf8) else { return "{}" }
        return text
    }

    public static func getStateFrame(msgId: Int) -> String {
        "{\"action\":\"get_state\",\"msgId\":\(msgId)}"
    }
}

/// REST calls to a Harmony-NG hub, used by `HubRestClient` for endpoints whose kind is `.harmonyNg`.
/// Requests carry no `Origin` header: the hub refuses other web sites' origins, and a native
/// client sends none. A Basic credential works on every route (API.md 11.1).
struct HarmonyNgRestClient: Sendable {
    let session: URLSession
    let probeSession: URLSession

    /// `GET /health` answered by `hub_daemon`: the endpoint as a Harmony-NG hub, or nil.
    func probe(_ candidate: HubEndpoint, port: Int) async -> HubEndpoint? {
        var ep = candidate
        ep.webUiPort = port
        guard let data = try? await get(ep, "/health", session: probeSession),
              let health = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              HubConfigParser.stringValue(health["service"]) == "hub_daemon" else { return nil }
        let status = (try? await get(ep, "/api/status", session: probeSession))
            .flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
        let version = HubConfigParser.stringValue(status["version"]) ?? HubConfigParser.stringValue(health["version"]) ?? ""
        ep.kind = .harmonyNg
        ep.isSimulated = false
        ep.firmware = "Harmony-NG \(version)".trimmingCharacters(in: .whitespaces)
        ep.melodiousVersion = ""
        if ep.hubId.isEmpty, let id = HubConfigParser.stringValue(status["hub_id"]), id != "unknown" { ep.hubId = id }
        let hubName = HubConfigParser.stringValue(status["hub_name"]) ?? ""
        if !hubName.isEmpty && (ep.name.isEmpty || ep.name.hasPrefix("Harmony Hub (") || ep.name.hasPrefix("Hub (")) {
            ep.name = hubName
        }
        return ep
    }

    func config(_ endpoint: HubEndpoint) async throws -> HubConfigSnapshot {
        async let inventory = get(endpoint, "/api/inventory")
        async let activities = get(endpoint, "/api/activities")
        async let keyMap = try? get(endpoint, "/api/rf-mapping?slot=1")
        return try HarmonyNg.parseConfig(inventory: try await inventory, activities: try await activities, keyMap: await keyMap)
    }

    func activityState(_ endpoint: HubEndpoint) async throws -> (activityId: String, state: Int, queued: String?) {
        let data = try await get(endpoint, "/api/activity")
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let parsed = HarmonyNg.parseActivityState(obj) else {
            throw HubApiError(message: "Couldn't read the current activity from hub.")
        }
        return (parsed.activityId, parsed.state, HubConfigParser.stringValue(obj["queued"]))
    }

    func startActivity(_ endpoint: HubEndpoint, activityId: String) async throws {
        if activityId == "-1" {
            _ = try await post(endpoint, "/api/poweroff", [:])
        } else {
            _ = try await post(endpoint, "/api/activity", ["activity": activityId])
        }
    }

    /// `POST /api/ir-send`; `status` is the stock engine's press/hold/release, else a tap.
    func send(_ endpoint: HubEndpoint, deviceId: String, command: String, status: String?) async throws {
        var body: [String: Any] = ["deviceId": deviceId, "command": command, "live": true]
        if let status = status, ["press", "hold", "release"].contains(status) { body["action"] = status }
        _ = try await post(endpoint, "/api/ir-send", body)
    }

    func systemStatus(_ endpoint: HubEndpoint, useProbe: Bool) async throws -> HubSystemStatus {
        let data = try await get(endpoint, "/api/status", session: useProbe ? probeSession : session)
        let obj = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
        let info = (try? await get(endpoint, "/api/system-info", session: useProbe ? probeSession : session))
            .flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
        let version = HubConfigParser.stringValue(obj["version"]) ?? ""
        let auth = HubConfigParser.boolValue(obj["auth_enabled"]) ?? false
        return HubSystemStatus(
            ok: true,
            firmware: "Harmony-NG \(version)".trimmingCharacters(in: .whitespaces),
            uptime: HubConfigParser.stringValue(info["uptime"]) ?? HubConfigParser.stringValue(obj["uptime_sec"]).map { "\($0)s" } ?? "",
            uname: HubConfigParser.stringValue(info["kernel"]) ?? "",
            authMode: auth ? "sign-in required" : "open on local network"
        )
    }

    // MARK: HTTP

    func get(_ endpoint: HubEndpoint, _ path: String, session override: URLSession? = nil) async throws -> Data {
        guard let url = URL(string: "\(endpoint.baseUrlString)\(path)") else {
            throw HubApiError(message: "Invalid hub URL: \(endpoint.baseUrlString)\(path)")
        }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        return try await execute(request, endpoint: endpoint, session: override ?? session)
    }

    func post(_ endpoint: HubEndpoint, _ path: String, _ body: [String: Any]) async throws -> Data {
        guard let url = URL(string: "\(endpoint.baseUrlString)\(path)") else {
            throw HubApiError(message: "Invalid hub URL: \(endpoint.baseUrlString)\(path)")
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        return try await execute(request, endpoint: endpoint, session: session)
    }

    private func execute(_ original: URLRequest, endpoint: HubEndpoint, session: URLSession) async throws -> Data {
        var request = original
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        if let auth = endpoint.basicAuthHeader, !auth.isEmpty {
            request.setValue(auth, forHTTPHeaderField: "Authorization")
        }
        let (data, response): (Data, URLResponse)
        do {
            (data, response) = try await session.data(for: request)
        } catch {
            throw HubApiError(message: "Can't reach hub at \(endpoint.displayAddress): \(error.localizedDescription)", statusCode: 0)
        }
        guard let http = response as? HTTPURLResponse else {
            throw HubApiError(message: "Invalid response from \(endpoint.displayAddress)")
        }
        let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        let message = obj.flatMap { HubConfigParser.stringValue($0["error"]) ?? HubConfigParser.stringValue($0["message"]) }
        if !(200...299).contains(http.statusCode) {
            if http.statusCode == 401 {
                throw HubApiError(message: "Authentication required (HTTP 401). Check your username and password in Settings.", statusCode: 401)
            }
            throw HubApiError(message: message ?? "HTTP \(http.statusCode)", statusCode: http.statusCode)
        }
        // Some routes answer 200 with {"ok": false} (an unknown device or a missing field).
        if let obj = obj, HubConfigParser.boolValue(obj["ok"]) == false {
            throw HubApiError(message: message ?? "The hub refused the request", statusCode: http.statusCode)
        }
        return data
    }
}
