//
//  NotificationService.swift
//  SupermuxPushNSE
//
//  Notification Service Extension: decrypts supermux push alerts ON-DEVICE before
//  the system shows them. The relay's APNs payload (see `src/relay/apns.ts`) is:
//
//      { aps: { alert: { title, body }, "mutable-content": 1 }, data: "<sealed blob>" }
//
//  `mutable-content:1` lets this extension intercept the alert; the sealed blob lives
//  under `userInfo["data"]`. We:
//    1. Load the device's static P-256 keypair from the SHARED Keychain access group
//       (`PushKeypair.shared` — the same item the app generated).
//    2. `openSealedPush(blob, privateKey:)` → plaintext JSON `{session, sessionId?, text?, kind?}`.
//    3. Set the notification title = `session`, body = `text`, and deliver it.
//
//  On ANY failure (no blob / locked Keychain / decrypt error / bad JSON) we deliver
//  `bestAttemptContent` unchanged — the generic "supermux" fallback the relay set —
//  so the user always sees *something*. `PushCrypto.swift` + `PushKeypair.swift` are
//  shared sources compiled into BOTH the app and this extension.
//

import Foundation
import UserNotifications

class NotificationService: UNNotificationServiceExtension {
    private var contentHandler: ((UNNotificationContent) -> Void)?
    private var bestAttemptContent: UNMutableNotificationContent?

    override func didReceive(_ request: UNNotificationRequest,
                             withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void) {
        self.contentHandler = contentHandler
        let best = (request.content.mutableCopy() as? UNMutableNotificationContent)
        self.bestAttemptContent = best

        guard let best else { contentHandler(request.content); return }

        // The relay puts the sealed blob under `data` (apns.ts). Anything else → fallback.
        guard let blob = request.content.userInfo["data"] as? String else {
            deliver(best)
            return
        }

        do {
            let key = PushKeypair.shared.privateKey
            let plaintext = try openSealedPush(blob, privateKey: key)
            guard let note = Self.parseNotification(plaintext) else { deliver(best); return }
            // #190: its key, moment and host ride on it (every path below starts from `best.userInfo`), so a clear or
            // the read map can take it off later and a dismiss or tap can report it seen.
            var stamped = best.userInfo
            if let key = note.key { stamped[PushClear.keyInfo] = key }
            if let at = note.at { stamped[PushClear.atInfo] = at }
            if let host = note.hostId { stamped[PushClear.hostInfo] = host }
            best.userInfo = stamped
            // #190: what was seen on another device since the last push goes first, then this one shows.
            if note.clear.isEmpty {
                present(note, best)
            } else {
                PushClear.remove(keys: note.clear) { _ in self.present(note, best) }
            }
        } catch {
            NSLog("[supermux NSE] decrypt failed: %@", error.localizedDescription)
            // the generic fallback, unchanged
            deliver(best)
        }
    }

    /// Renders a decrypted notification and delivers it (folded into its chat's single card when it is about a chat).
    private func present(_ note: ParsedNotification, _ best: UNMutableNotificationContent) {
        do {
            // #79: a notification about a place, not a chat (a stranger's request no Agent has yet), carries the app
            // route its tap opens; every path below starts from `best.userInfo`, so it rides along.
            // #189: an applet's notification (`open` = `/a/<applet>/<place>`) opens that applet on the host that sent it;
            // its buttons run the applet's actions. The app reads these keys (PushManager).
            if let applet = note.applet, !applet.isEmpty, let open = note.open, open.hasPrefix("/a/") {
                var info = best.userInfo
                info["sm_applet"] = applet
                info["sm_applet_open"] = open
                if let host = note.hostId { info["sm_host_id"] = host }
                best.userInfo = info
                best.title = note.title
                best.body = note.body
                Self.recordLastDelivered(title: note.title, body: note.body)
                guard !note.buttons.isEmpty else { deliver(best); return }
                info["sm_actions"] = note.buttons.map { b -> [String: Any] in
                    var d: [String: Any] = ["action": b.action, "title": b.title, "confirm": b.confirm]
                    if let a = b.args { d["args"] = a }
                    return d
                }
                best.userInfo = info
                PushGroupState.registerAppletCategory(note.buttons) { category in
                    best.categoryIdentifier = category
                    self.deliver(best)
                }
                return
            }
            if let open = note.open, !open.isEmpty {
                var info = best.userInfo
                info["sm_open"] = open
                best.userInfo = info
            }

            // #143: a permission prompt stands alone (not folded into the chat's card) and carries its answers, so
            // its Allow / Deny actions (PushGroupState.promptCategory) can answer it.
            if let sid = note.sessionId, !sid.isEmpty, let prompt = note.prompt {
                var info = best.userInfo
                info["sm_session_id"] = sid
                info["sm_request_id"] = prompt.requestId
                if let allow = prompt.allow { info["sm_allow_option"] = allow }
                if let reject = prompt.reject { info["sm_reject_option"] = reject }
                best.userInfo = info
                best.title = note.title
                best.body = note.body
                best.threadIdentifier = sid
                best.categoryIdentifier = PushGroupState.promptCategory
                deliver(best)
                return
            }

            // Carry the session id through to the TAP handler so the app opens the right
            // chat — the original userInfo only holds the encrypted blob.
            if let sid = note.sessionId, !sid.isEmpty {
                var info = best.userInfo
                info["sm_session_id"] = sid

                // iMessage-style SINGLE card per chat: fold this message into the chat's
                // running summary (unread count + recent messages), then remove the chat's
                // previously-delivered alert and deliver this updated one in its place — so
                // the chat shows ONE self-updating notification instead of a growing stack.
                // `threadIdentifier` keys the removal here and in `PushManager.clearDelivered`
                // when the chat is opened.
                best.threadIdentifier = sid
                let group = PushGroupState.recordIncoming(sessionId: sid, title: note.title, body: note.body)
                best.title = group.rendered.title
                best.subtitle = group.rendered.subtitle
                best.body = group.rendered.body

                // Route a long-press / pull-down to the custom expanded content extension
                // (SupermuxNotifContent) and carry the transcript it renders — the recent
                // messages (text + time) + unread count — inside the notification itself.
                best.categoryIdentifier = PushGroupState.chatCategory
                info["sm_title"] = note.title
                info["sm_count"] = group.count
                info["sm_items"] = group.items
                best.userInfo = info

                NSLog("[supermux NSE] decrypted ok — %{public}@ / %{public}@", group.rendered.title,
                      group.rendered.subtitle.isEmpty ? group.rendered.body : group.rendered.subtitle)
                // Record for the simulator's deterministic-decrypt verification (iOS only).
                Self.recordLastDelivered(title: group.rendered.title, body: group.rendered.body)
                collapseAndDeliver(sessionId: sid, content: best)
                return
            }

            // No session id (defensive — real pushes always carry one): a single ungrouped
            // alert, no badge/grouping bookkeeping.
            best.title = note.title
            best.body = note.body
            // #190: a category with .customDismissAction, so a swipe-away is reported seen (an applet's keeps its own).
            if best.categoryIdentifier.isEmpty { best.categoryIdentifier = PushClear.noticeCategory }
            NSLog("[supermux NSE] decrypted ok (ungrouped) — title=%{public}@", note.title)
            Self.recordLastDelivered(title: note.title, body: note.body)
        }
        deliver(best)
    }

    override func serviceExtensionTimeWillExpire() {
        // System is about to kill us — deliver whatever we have.
        if let bestAttemptContent { deliver(bestAttemptContent) }
    }

    // MARK: - Delivery + collapse

    /// Deliver exactly once — guards against the timeout path (`serviceExtensionTimeWillExpire`)
    /// and the async `getDeliveredNotifications` completion both firing.
    private func deliver(_ content: UNNotificationContent) {
        guard let handler = contentHandler else { return }
        contentHandler = nil
        handler(content)
    }

    /// Remove the chat's previously-delivered alert, set the badge to the total unread, then
    /// deliver `content` in its place — leaving a single notification per chat.
    private func collapseAndDeliver(sessionId: String, content: UNMutableNotificationContent) {
        let center = UNUserNotificationCenter.current()
        center.getDeliveredNotifications { delivered in
            let stale = delivered
                .filter { $0.request.content.threadIdentifier == sessionId }
                .map { $0.request.identifier }
            if !stale.isEmpty { center.removeDeliveredNotifications(withIdentifiers: stale) }
            content.badge = NSNumber(value: Self.badgeCount(sessionId: sessionId, delivered: delivered))
            self.deliver(content)
        }
    }

    /// Total-unread badge. iOS reads the App Group message count; the mac extension (no App
    /// Group) falls back to the number of distinct chats currently on screen (this one
    /// included), since it can't keep a cross-process counter.
    private static func badgeCount(sessionId: String, delivered: [UNNotification]) -> Int {
        if PushGroupState.hasStore { return PushGroupState.totalUnread() }
        let otherChats = Set(delivered
            .map { $0.request.content.threadIdentifier }
            .filter { !$0.isEmpty && $0 != sessionId })
        return otherChats.count + 1
    }

    // MARK: - Shared App Group record (host app can read the last delivered push)

    /// Persist the last decrypted notification to the shared App Group container as JSON.
    /// The host app shares this group; on the simulator the file is readable via
    /// `simctl get_app_container <app> group.dev.supermux.app`. This hook only serves the
    /// iOS Simulator `simctl` verification story.
    private static func recordLastDelivered(title: String, body: String) {
        guard let dir = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: PushGroupState.appGroup) else { return }
        let payload: [String: Any] = ["title": title, "body": body, "ts": ISO8601DateFormatter().string(from: Date())]
        if let data = try? JSONSerialization.data(withJSONObject: payload) {
            try? data.write(to: dir.appendingPathComponent("last_push.json"))
        }
    }

    // MARK: - Payload parsing (mirrors Android `PushRouter.parseNotification`)

    /// #143: a permission prompt's request id, and the option ids its Allow / Deny send (the one-off Allow only).
    struct ParsedPrompt { let requestId: String; let allow: String?; let reject: String? }

    private struct ParsedNotification {
        let title: String; let body: String; let sessionId: String?; var prompt: ParsedPrompt? = nil; var open: String? = nil
        /// #190: what it is about (the push's `key`, else its chat's), the moment it is about (`ts`), its host, and
        /// the notifications seen elsewhere since the last push.
        var key: String? = nil; var at: String? = nil; var clear: [String] = []
        /// #189: the applet that sent it, the host it came from and its buttons.
        var applet: String? = nil; var hostId: String? = nil; var buttons: [PushGroupState.AppletButton] = []
    }

    /// Parse the decrypted broker `PushPayload` JSON `{session, sessionId?, text?, kind?}`
    /// into a renderable (title, body). `session` is the title; `text` the body, falling
    /// back to a media label from `kind` (parity with the Android client).
    private static func parseNotification(_ plaintext: String) -> ParsedNotification? {
        guard let data = plaintext.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let session = obj["session"] as? String else { return nil }
        let body = (obj["text"] as? String) ?? mediaLabel(obj["kind"] as? String)
        let sessionId = obj["sessionId"] as? String
        let key = (obj["key"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            ?? sessionId.flatMap { $0.isEmpty ? nil : "chat:" + $0 }
        return ParsedNotification(title: session, body: body, sessionId: sessionId,
                                  prompt: parsePrompt(obj["request"] as? [String: Any]),
                                  open: obj["open"] as? String,
                                  key: key, at: obj["ts"] as? String,
                                  clear: ((obj["clear"] as? [Any]) ?? []).compactMap { ($0 as? String).flatMap { $0.isEmpty ? nil : $0 } },
                                  applet: obj["applet"] as? String, hostId: obj["hostId"] as? String,
                                  buttons: parseButtons(obj["actions"] as? [[String: Any]]))
    }

    /// #189: an applet notification's buttons, at most 3 (mirrors Android `PushRouter.parseActions`).
    private static func parseButtons(_ list: [[String: Any]]?) -> [PushGroupState.AppletButton] {
        (list ?? []).compactMap { a -> PushGroupState.AppletButton? in
            guard let action = a["action"] as? String, !action.isEmpty else { return nil }
            let title = (a["title"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? action
            var args: String? = nil
            if let o = a["args"] as? [String: Any], let d = try? JSONSerialization.data(withJSONObject: o) { args = String(data: d, encoding: .utf8) }
            return PushGroupState.AppletButton(action: action, title: title, args: args, confirm: (a["confirm"] as? Bool) == true)
        }.prefix(3).map { $0 }
    }

    /// Mirrors Android `PushRouter.parsePrompt`: permission prompts only; Allow is the one-off grant, never "always".
    static func parsePrompt(_ request: [String: Any]?) -> ParsedPrompt? {
        guard let request, request["kind"] as? String == "permission",
              let requestId = request["requestId"] as? String, !requestId.isEmpty else { return nil }
        let ids = ((request["options"] as? [[String: Any]]) ?? []).compactMap { $0["id"] as? String }
        let allow = ids.first { $0 == "allow_once" } ?? ids.first { $0.hasPrefix("allow") && $0 != "allow_always" }
        let reject = ids.first { $0 == "reject_once" } ?? ids.first { $0.hasPrefix("reject") }
        if allow == nil && reject == nil { return nil }
        return ParsedPrompt(requestId: requestId, allow: allow, reject: reject)
    }

    private static func mediaLabel(_ kind: String?) -> String {
        switch kind {
        case "photo": return String(localized: "Sent a photo")
        case "voice": return String(localized: "Sent a voice message")
        case "audio": return String(localized: "Sent audio")
        case "video_note": return String(localized: "Sent a video note")
        case "document": return String(localized: "Sent a document")
        default: return String(localized: "New message")
        }
    }
}
