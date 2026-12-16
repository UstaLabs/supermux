//
//  PushClear.swift
//  Supermux
//
//  #190: a notification seen on one device comes off the others. The NSE stamps each delivered notification's
//  userInfo with its key (`sm_key`: `chat:<sessionId>`, `request:<id>`, `applet:…`, `channels:…`), the moment it is
//  about (`sm_at`, the push's `ts`) and its host (`sm_host_id`). A clear then removes by key:
//    - the app, the moment a connected host sends `notifications_cleared` (Kotlin → SwiftBridge → here);
//    - the app, on launch / return to the foreground, every chat notification its chat was read past (`reconcile`);
//    - a background clear push (best-effort: iOS rations them and drops them for a force-quit app);
//    - the NSE, before it shows the next notification, the `clear` list that push carries.
//  A removed chat also forgets its unread state (PushGroupState), as opening it does.
//
//  Compiled into BOTH the app target and the push extension (see project.yml).
//

import Foundation
import UserNotifications

enum PushClear {
    static let keyInfo = "sm_key"
    static let atInfo = "sm_at"
    static let hostInfo = "sm_host_id"
    /// A notice that is not a chat or a prompt (no category of its own): registered with `.customDismissAction` so its
    /// swipe-away is reported seen too.
    static let noticeCategory = "supermux.notice"
    private static let chatPrefix = "chat:"

    /// The session a `chat:` key is about, else nil.
    static func session(of key: String) -> String? {
        guard key.hasPrefix(chatPrefix) else { return nil }
        let sid = String(key.dropFirst(chatPrefix.count))
        return sid.isEmpty ? nil : sid
    }

    /// A delivered notification's key: the one the NSE stamped, else (delivered before keys existed) its chat's.
    static func key(of content: UNNotificationContent) -> String? {
        if let key = content.userInfo[keyInfo] as? String, !key.isEmpty { return key }
        if content.categoryIdentifier == PushGroupState.chatCategory, !content.threadIdentifier.isEmpty {
            return chatPrefix + content.threadIdentifier
        }
        return nil
    }

    /// Mirrors the shared `NotificationKeys.isStale`: a chat notification is stale once its chat is read up to the
    /// moment it is about. ISO `…Z` timestamps compare as strings.
    static func isStale(key: String?, at: String?, lastRead: [String: String]) -> Bool {
        guard let key, let sid = session(of: key), let at, !at.isEmpty, let read = lastRead[sid] else { return false }
        return at <= read
    }

    /// Removes the delivered notifications with these keys. [completion] gets how many went, on any queue.
    static func remove(keys: [String], completion: ((Int) -> Void)? = nil) {
        let wanted = Set(keys)
        guard !wanted.isEmpty else { completion?(0); return }
        removeWhere({ key, _ in wanted.contains(key) }, completion: completion)
    }

    /// Removes every chat notification its chat has been read past.
    static func reconcile(lastRead: [String: String], completion: ((Int) -> Void)? = nil) {
        guard !lastRead.isEmpty else { completion?(0); return }
        removeWhere({ key, at in isStale(key: key, at: at, lastRead: lastRead) }, completion: completion)
    }

    private static func removeWhere(_ stale: @escaping (String, String?) -> Bool, completion: ((Int) -> Void)?) {
        let center = UNUserNotificationCenter.current()
        center.getDeliveredNotifications { notes in
            var ids: [String] = []
            var chats = Set<String>()
            for note in notes {
                let content = note.request.content
                guard let key = key(of: content), stale(key, content.userInfo[atInfo] as? String) else { continue }
                ids.append(note.request.identifier)
                if let sid = session(of: key) { chats.insert(sid) }
            }
            if !ids.isEmpty { center.removeDeliveredNotifications(withIdentifiers: ids) }
            for sid in chats { PushGroupState.reset(sessionId: sid) }
            completion?(ids.count)
        }
    }
}
