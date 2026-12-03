import XCTest
import UserNotifications
@testable import Supermux

/// #190: notifications seen on another device come off this one.
final class PushClearTests: XCTestCase {
    func testAClearPushRoutesToItsKeys() {
        XCTAssertEqual(PushManager.route(#"{"clear":["chat:s1","request:r1"],"hostId":"h","ts":"x"}"#),
                       .clear(keys: ["chat:s1", "request:r1"]))
        XCTAssertEqual(PushManager.route(#"{"clear":[]}"#), .none)
        // A notification that carries a `clear` list is still a notification (the NSE's), never a background clear.
        XCTAssertEqual(PushManager.route(#"{"session":"a","clear":["chat:s1"]}"#), .none)
        XCTAssertEqual(PushManager.route(#"{"widget":"todo","ts":"x"}"#), .widget(applet: "todo", hostId: nil))
    }

    func testOnlyChatKeysNameASession() {
        XCTAssertEqual(PushClear.session(of: "chat:s1"), "s1")
        XCTAssertNil(PushClear.session(of: "chat:"))
        XCTAssertNil(PushClear.session(of: "request:r1"))
    }

    func testStaleOnceTheChatIsReadUpToIt() {
        let reads = ["s1": "2026-12-03T10:00:00.000Z"]
        XCTAssertTrue(PushClear.isStale(key: "chat:s1", at: "2026-12-03T10:00:00.000Z", lastRead: reads))
        XCTAssertTrue(PushClear.isStale(key: "chat:s1", at: "2026-12-03T09:00:00.000Z", lastRead: reads))
        XCTAssertFalse(PushClear.isStale(key: "chat:s1", at: "2026-12-03T10:00:01.000Z", lastRead: reads))
        XCTAssertFalse(PushClear.isStale(key: "chat:s2", at: "2026-12-03T09:00:00.000Z", lastRead: reads))
        XCTAssertFalse(PushClear.isStale(key: "request:r1", at: "2026-12-03T09:00:00.000Z", lastRead: reads))
        XCTAssertFalse(PushClear.isStale(key: "chat:s1", at: nil, lastRead: reads))
    }

    func testADeliveredNotificationsKey() {
        let stamped = UNMutableNotificationContent()
        stamped.userInfo = [PushClear.keyInfo: "applet:todo"]
        XCTAssertEqual(PushClear.key(of: stamped), "applet:todo")
        // Delivered before keys existed: a chat card's own chat.
        let old = UNMutableNotificationContent()
        old.categoryIdentifier = PushGroupState.chatCategory
        old.threadIdentifier = "s9"
        XCTAssertEqual(PushClear.key(of: old), "chat:s9")
        XCTAssertNil(PushClear.key(of: UNMutableNotificationContent()))
    }
}
