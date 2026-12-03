import XCTest
@testable import Supermux

/// #165 / #190: the silent "widget changed" push (the broker's /push/silent, `data` = a sealed blob) is opened in the app
/// and routed. The vector below was sealed by the broker's own `sealForDevice` (src/core/push/encrypt.ts) for this key.
final class BackgroundPushTests: XCTestCase {
    private let pkcs8 = "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgMAGencIQYOWNwkzdHIfsQ5QWxRbrbVLspen1o8fU/jKhRANCAATkn9ioe4z6D2Th+A7PLPvYIrBMFV8Vwe16SBdxAuj3JdCIU3teQXLBn87AMHVh/t2KXkKS59fCi0TZcB3oN/xj"
    private let blob = "BFxqfTSgMIQ3qA0BNQuyIxRD9xznKcu1_RhTGbfV0TZfK_9ZFJPMu6SKlVDCBol1kP9A_CdwYI5TEOvkelRtMdY.NjaO1uyJ9s9r1WMxP7c3RQ.P_ZI1RhAbpXYfVk1.5fRpuvkyKhw6oNDTnvas1pAsGLEFip_TZQP-bJcxLl8CyssdihIG0ylynuZgFlm8GuKxqPTuneEJ2Rv5-41D07dv9QSBVgaViAUtGbkDzL2zAElvR5wJ"

    func testABrokerSealedWidgetPushOpensAndRoutesToThatApplet() throws {
        let plaintext = try openSealedPush(blob, privatePkcs8B64: pkcs8)
        XCTAssertEqual(PushManager.route(plaintext), .widget(applet: "calendar", hostId: "h-test"))
    }

    func testRouteReadsTheWidgetRefreshPayload() {
        XCTAssertEqual(PushManager.route(#"{"widget":"issues","ts":"x"}"#), .widget(applet: "issues", hostId: nil))
        XCTAssertEqual(PushManager.route(#"{"widget":"issues","hostId":""}"#), .widget(applet: "issues", hostId: nil))
        XCTAssertEqual(PushManager.route(#"{"session":"a","text":"hi"}"#), .none)
        XCTAssertEqual(PushManager.route(#"{"widget":""}"#), .none)
        XCTAssertEqual(PushManager.route("not json"), .none)
    }

    func testTheBootstrapAndAMissingBlobAreNotOpenedAsSealedPushes() {
        XCTAssertNil(PushManager.openBackground(["data": #"{"kind":"bootstrap","routingToken":"rt"}"#]))
        XCTAssertNil(PushManager.openBackground([:]))
        // A blob sealed for ANOTHER key: no plaintext, no crash.
        XCTAssertNil(PushManager.openBackground(["data": blob]))
    }

    func testAWidgetPushRefreshesThePairedHostsThatHaveTheApplet() {
        let hosts: [(id: String, applets: [String])] = [(id: "REC-1", applets: ["calendar", "issues"]), (id: "REC-2", applets: ["issues"])]
        // The broker sends its own host identity, which the phone doesn't key by: every host with the applet, active first.
        XCTAssertEqual(PushManager.widgetTargets(applet: "issues", hostId: "zfl7xyrau", hosts: hosts, active: "REC-2"), ["REC-2", "REC-1"])
        XCTAssertEqual(PushManager.widgetTargets(applet: "calendar", hostId: nil, hosts: hosts, active: "REC-2"), ["REC-1"])
        // An id the phone does know is used as it is.
        XCTAssertEqual(PushManager.widgetTargets(applet: "issues", hostId: "REC-1", hosts: hosts, active: "REC-2"), ["REC-1"])
        XCTAssertEqual(PushManager.widgetTargets(applet: "nope", hostId: nil, hosts: hosts, active: nil), [])
    }
}
