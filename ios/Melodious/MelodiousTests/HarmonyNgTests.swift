import Foundation
#if canImport(XCTest)
import XCTest
#endif
@testable import Melodious

/// Harmony-NG's own test configuration (harmony-ng tests/fixtures/ha/sample_config), as
/// `GET /api/inventory`, `/api/activities` and `/api/rf-mapping?slot=1` return it.
final class HarmonyNgTests: XCTestCase {
    private let inventory = """
    {"devices":[
      {"id":"1","name":"Living Room TV","manufacturer":"LG","model":"OLED","type":"Television","controlPort":7,
       "commands":[{"name":"PowerOn"},{"name":"PowerOff"},{"name":"InputHdmi1"},{"name":"VolumeUp"},{"name":"VolumeDown"}]},
      {"id":"2","name":"Media Player","type":"MediaPlayer","controlPort":7,
       "commands":[{"name":"PowerToggle"},{"name":"Home"},{"name":"Select"}]}
    ]}
    """

    private let activities = """
    {"activities":[
      {"id":"10","name":"Watch TV","type":"WatchTV","order":1,
       "startSequence":[{"type":"Command","command":"PowerOn","deviceId":"1"},{"type":"Delay","command":"","deviceId":"0","delay":200},
                        {"type":"Command","command":"InputHdmi1","deviceId":"1"}],
       "stopSequence":[{"type":"Command","command":"PowerOff","deviceId":"1"}]},
      {"id":"11","name":"Media Player","type":"Custom","order":2,
       "startSequence":[{"type":"Command","command":"PowerOn","deviceId":"1"},{"type":"Command","command":"PowerToggle","deviceId":"2"}],
       "stopSequence":[{"type":"Command","command":"PowerToggle","deviceId":"2"}]}
    ],"currentId":"-1","state":0}
    """

    private let keyMap = """
    {"activities":{
      "11":{"VolumeUp":{"type":"command","action":"device_cmd","deviceId":"1","command":"VolumeUp"},
            "Back":{"type":"command","action":"device_cmd","deviceId":"2","command":"Home"},
            "PowerOffActivity":{"type":"command","action":"poweroff"},
            "screen_buttons":[{"label":"Home","deviceId":"2","command":"Home"},{"label":"Sleep","action":"sleep_timer"}]}},
     "devices":{}}
    """

    private func snapshot(keyMap: String? = nil) throws -> HubConfigSnapshot {
        try HarmonyNg.parseConfig(
            inventory: Data(inventory.utf8),
            activities: Data(activities.utf8),
            keyMap: Data((keyMap ?? self.keyMap).utf8)
        )
    }

    func testDevicesAndActivities() throws {
        let s = try snapshot()
        XCTAssertEqual(s.devices.map(\.id), ["1", "2"])
        XCTAssertEqual(s.devices[0].inputs, ["Hdmi1"])
        XCTAssertEqual(s.activities.map(\.id), ["10", "11"])
        // Without deviceIds the activity's devices come from its sequences.
        XCTAssertEqual(s.activities[1].roles.map(\.deviceId), ["1", "2"])
        XCTAssertEqual(s.activities[1].roles.map(\.roleType), ["DisplayActivityRole", "PlayMovieActivityRole"])
    }

    func testKeyMapBindingsDriveTheRemote() throws {
        let keys = try snapshot().activityButtons["11"] ?? [:]
        XCTAssertEqual(keys["VolumeUp"]?.pressDeviceId, "1")
        XCTAssertEqual(keys["PrevChannel"]?.pressCommand, "Home")
        XCTAssertNil(keys["PowerOffActivity"])
        XCTAssertEqual(try snapshot().activitySoftButtons["11"]?.map(\.label), ["Home"])
    }

    func testDefaultsWhenTheKeyMapHasNothing() throws {
        let keys = try snapshot(keyMap: "{}").activityButtons["10"] ?? [:]
        XCTAssertEqual(keys["VolumeUp"]?.pressDeviceId, "1")
        let media = try snapshot(keyMap: "{}").activityButtons["11"] ?? [:]
        XCTAssertEqual(media["Select"]?.pressDeviceId, "2")
    }

    func testStateAndFrames() throws {
        let event = HarmonyNg.stateEvent(from: #"{"type":"snapshot","activity_state":{"activity":"10","state":2}}"#)
        XCTAssertEqual(event?.activityId, "10")
        XCTAssertEqual(event?.activityStatus, 2)
        XCTAssertEqual(HarmonyNg.stateEvent(from: #"{"type":"activity_state","activity":"-1","state":3}"#)?.activityStatus, 3)
        XCTAssertNil(HarmonyNg.stateEvent(from: #"{"type":"config_changed","files":["devices"]}"#))
        let frame = HarmonyNg.holdFrame(deviceId: "1", command: "VolumeUp", status: "press", msgId: 5)
        XCTAssertTrue(frame.contains(#""cmdAction":"press""#))
        XCTAssertTrue(frame.contains(#""action":"send_command""#))
    }

    func testSavedHubsWithoutAKindAreMelodious() throws {
        let old = #"[{"name":"Hub","host":"192.168.1.5","webUiPort":8080,"hbusPort":8088,"hubId":"","firmware":"","melodiousVersion":"","features":[],"isSimulated":false}]"#
        let hubs = try JSONDecoder().decode([HubEndpoint].self, from: Data(old.utf8))
        XCTAssertFalse(hubs[0].isHarmonyNg)
        var ng = hubs[0]
        ng.kind = .harmonyNg
        let again = try JSONDecoder().decode(HubEndpoint.self, from: JSONEncoder().encode(ng))
        XCTAssertTrue(again.isHarmonyNg)
    }

    /// Against a real hub_daemon (harmony-ng tests/hub_harness.py): set HARMONY_NG_TEST_HOST.
    func testLiveHub() async throws {
        guard let target = ProcessInfo.processInfo.environment["HARMONY_NG_TEST_HOST"], !target.isEmpty else { return }
        let parts = target.split(separator: ":")
        let client = HubRestClient()
        let candidate = HubEndpoint(name: "", host: String(parts[0]), webUiPort: parts.count > 1 ? Int(parts[1])! : 8089)
        guard let ep = await client.detectHarmonyNg(candidate) else { return XCTFail("no Harmony-NG hub at \(target)") }
        XCTAssertTrue(ep.isHarmonyNg)
        let config = try await client.getActivityConfig(endpoint: ep)
        XCTAssertTrue(config.activities.contains { $0.id == "10" })
        try await client.runActivity(endpoint: ep, activityId: "10")
        var state = ""
        for _ in 0..<50 {
            state = try await client.getActivityState(endpoint: ep)
            if state == "10" { break }
            try await Task.sleep(nanoseconds: 200_000_000)
        }
        XCTAssertEqual(state, "10")
        let poll = try await client.pollStateDigest(endpoint: ep, lastVersion: nil)
        XCTAssertEqual(poll.activityId, "10")
        try await client.irSend(endpoint: ep, deviceId: "1", command: "VolumeUp", status: "press")
        try await client.irSend(endpoint: ep, deviceId: "1", command: "VolumeUp", status: "release")
        let sys = try await client.getSystemStatus(endpoint: ep)
        XCTAssertTrue(sys.firmware.hasPrefix("Harmony-NG"))
        try await client.powerOff(endpoint: ep)
    }
}
