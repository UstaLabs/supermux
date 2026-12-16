//
//  PushManager.swift
//  Supermux
//
//  Native push (APNs) registration + the broker orchestration that mirrors the
//  Android `SupermuxMessagingService`. The flow (relay sends `mutable-content`
//  alerts with the sealed blob under `data`; see `src/relay/apns.ts`):
//
//   1. App launch (paired): request notification authorization, then
//      `registerForRemoteNotifications()`.
//   2. `didRegisterForRemoteNotificationsWithDeviceToken` → hex-encode the APNs
//      token, then:
//        a. `relayUrl = BrokerApi(...).pushRelayUrl()`  (skip if null — relay not set)
//        b. `registerPushTokenWithRelay(relayUrl, "ios", hexToken)` — asks the relay
//           to push a *bootstrap* (silent) message back carrying a routingToken.
//   3. `didReceiveRemoteNotification` (background/content-available) with a BOOTSTRAP
//      payload (`{"kind":"bootstrap","routingToken":...}` in `data`) →
//        c. `registerPushDevice("ios", routingToken, PushKeypair.shared.publicKeyB64Url)`.
//   3b. A SEALED background push (`/push/silent`, content-available) is opened in
//      `didReceiveRemoteNotification` (`openBackground` → `route`): a "widget changed" refreshes that applet's widget.
//   4. SEALED alerts are opened + rendered by the Notification Service Extension
//      (`SupermuxPushNSE`), which loads the SAME keypair from the shared Keychain
//      group — see `SupermuxPushNSE/NotificationService.swift`.
//
//  NOTE: the bootstrap push is meant to be SILENT (content-available, no alert). The
//  relay does not yet send it silent (a separate relay change, out of scope here), so
//  step 3 only fires its live path once that lands AND a real APNs token exists
//  (Phase E). The handler is written correctly regardless.
//

import Combine
import Foundation
// The iOS app links ONE Kotlin framework, SupermuxKit, which re-exports :shared; linking Shared
// as well would embed the :shared klib twice.
import SupermuxKit
import UIKit
import UserNotifications

/// App-side push manager: drives APNs registration and the broker register→bootstrap
/// orchestration. A singleton (the `PushAppDelegate` forwards UIKit callbacks here).
final class PushManager: NSObject {
    static let shared = PushManager()
    private static let platform = "ios"

    private override init() { super.init() }

    /// Build the shared Ktor client (Darwin engine, ATS-relaxed for self-hosted brokers).
    /// One per `BrokerApi` call site.
    private func makeApi() -> BrokerApi? {
        guard let base = BrokerConfig.baseURL, let token = BrokerConfig.token,
              !base.isEmpty, !token.isEmpty else { return nil }
        return BrokerApi(baseUrl: base, token: token, http: IosClientKt.iosHttpClient())
    }

    // MARK: - #143: answer a prompt from its notification

    /// POST the answer to the paired broker (`BrokerApi.answerRequest`), then replace the notification with what
    /// happened. A prompt already answered elsewhere, or another host's, comes back as an error: say so and point to
    /// the app.
    func answerPrompt(sessionId: String, requestId: String, optionId: String, title: String) async {
        var text = String(localized: "Couldn't answer (already answered, or the host is unreachable). Open Supermux.")
        if let api = makeApi() {
            do {
                try await api.answerRequest(sessionId: sessionId, requestId: requestId, optionId: optionId)
                text = optionId.hasPrefix("allow") ? String(localized: "Allowed.") : String(localized: "Denied.")
            } catch {
                NSLog("[supermux push] answer failed: %@", error.localizedDescription)
            }
        }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = text
        content.threadIdentifier = sessionId
        let request = UNNotificationRequest(identifier: "prompt-answered-\(requestId)", content: content, trigger: nil)
        try? await UNUserNotificationCenter.current().add(request)
    }

    // MARK: - #190: seen on another device

    /// Takes off the delivered notifications with these keys (a connected host's `notifications_cleared`, or a clear
    /// push), forgetting their chats' unread, then re-badges.
    func clearDelivered(keys: [String]) {
        PushClear.remove(keys: keys) { removed in if removed > 0 { Task { await self.rebadge() } } }
    }

    /// Takes off every chat notification its chat was read past (launch, return to the foreground, the read map moving).
    func reconcile(lastRead: [String: String]) {
        PushClear.reconcile(lastRead: lastRead) { removed in if removed > 0 { Task { await self.rebadge() } } }
    }

    /// A notification tapped or dismissed here: the broker takes the same one off every other device.
    func reportSeen(key: String) async {
        guard let api = makeApi() else { return }
        do { try await api.notificationsSeen(keys: [key]) } catch {
            NSLog("[supermux push] seen not sent: %@", error.localizedDescription)
        }
    }

    /// The app-icon badge = the unread that is left (PushGroupState), else the chats still on screen.
    private func rebadge() async {
        let center = UNUserNotificationCenter.current()
        let badge: Int
        if PushGroupState.hasStore {
            badge = PushGroupState.totalUnread()
        } else {
            let notes = await center.deliveredNotifications()
            badge = Set(notes.map { $0.request.content.threadIdentifier }.filter { !$0.isEmpty }).count
        }
        if #available(iOS 16.0, *) {
            try? await center.setBadgeCount(badge)
        } else {
            await MainActor.run { UIApplication.shared.applicationIconBadgeNumber = badge }
        }
    }

    // MARK: - #189: an applet notification's button

    /// Runs the applet's declared action on the host that sent the notification (the widget buttons' call, with this
    /// device's key from the shared keychain), opening nothing. Done: the notification goes. Not done: a short
    /// notification says why.
    func runAppletAction(hostId: String?, applet: String, button: [String: Any], notification: UNNotification) async {
        guard let action = button["action"] as? String else { return }
        let title = (button["title"] as? String) ?? action
        let args = (button["args"] as? String) ?? ""
        let host = await MainActor.run { IosAppState.shared.pushAppletHost(hostId: hostId) }
        var why: String? = nil
        if let host {
            do { try await WidgetHostAccess.run(host: host, applet: applet, action: action, argsJSON: args) }
            catch { why = error.localizedDescription }
        } else {
            why = WidgetHostAccess.Failure.notPaired.localizedDescription
        }
        let center = UNUserNotificationCenter.current()
        guard let why else {
            NSLog("[supermux push] applet action %@/%@ done", applet, action)
            center.removeDeliveredNotifications(withIdentifiers: [notification.request.identifier])
            return
        }
        NSLog("[supermux push] applet action %@/%@ failed: %@", applet, action, why)
        let content = UNMutableNotificationContent()
        content.title = notification.request.content.title
        content.body = String(format: String(localized: "Couldn't do “%@”: %@"), title, why)
        // A tap on it opens the applet, like the notification it replaces.
        var info: [AnyHashable: Any] = [:]
        for key in ["sm_applet", "sm_applet_open", "sm_host_id"] { if let v = notification.request.content.userInfo[key] { info[key] = v } }
        content.userInfo = info
        let request = UNNotificationRequest(identifier: notification.request.identifier, content: content, trigger: nil)
        try? await center.add(request)
    }

    // MARK: - Step 1: authorization + registration

    /// Whether an authorization request is already awaiting the user's answer.
    ///
    /// This is called from more than one place on purpose — the app delegate at launch, and (under
    /// the Compose shell) the shared root when "paired" becomes true — and both can fire before
    /// the user has touched the prompt. `requestAuthorization` invoked a SECOND time while its
    /// prompt is still up returns `granted: false` immediately rather than waiting, which is not a
    /// refusal: it logged "notification authorization denied" on a launch where the user went on
    /// to tap Allow, and registration then succeeded anyway. Any future reader of that log would
    /// have been sent looking for a permissions bug that does not exist.
    private var authorizationInFlight = false

    /// Request notification authorization (if paired) and register for remote
    /// notifications on grant. Called on launch and after pairing; safe to call repeatedly.
    func registerIfPaired() {
        guard BrokerConfig.isPaired else { return }
        let center = UNUserNotificationCenter.current()
        // Ask what the user has already decided before asking THEM. iOS shows this prompt exactly
        // once per install, so every later call is either "already granted — just re-register"
        // (the cold-start path) or "already refused — say so once and stop".
        center.getNotificationSettings { [weak self] settings in
            switch settings.authorizationStatus {
            case .notDetermined:
                DispatchQueue.main.async {
                    guard let self, !self.authorizationInFlight else { return }
                    self.authorizationInFlight = true
                    center.requestAuthorization(options: [.alert, .sound, .badge]) { granted, error in
                        DispatchQueue.main.async { self.authorizationInFlight = false }
                        if let error {
                            NSLog("[supermux push] authorization error: %@", error.localizedDescription)
                        }
                        guard granted else {
                            NSLog("[supermux push] notification authorization refused by the user")
                            return
                        }
                        Self.registerForRemote()
                    }
                }
            case .denied:
                NSLog("[supermux push] notifications are turned off for this app in Settings")
            default:
                // Authorized (or provisional/ephemeral): no prompt to show, but the APNs token can
                // change between launches, so re-register every time.
                Self.registerForRemote()
            }
        }
    }

    /// `registerForRemoteNotifications` must run on the main thread.
    private static func registerForRemote() {
        DispatchQueue.main.async {
            UIApplication.shared.registerForRemoteNotifications()
        }
    }

    // MARK: - Step 2: APNs token → relay

    /// Handle a fresh APNs device token: hex-encode it and register with the relay.
    func didRegister(deviceToken: Data) {
        let hexToken = deviceToken.map { String(format: "%02x", $0) }.joined()
        NSLog("[supermux push] APNs token: %@", hexToken)
        Task { await registerWithRelay(hexToken: hexToken) }
    }

    func didFailToRegister(error: Error) {
        NSLog("[supermux push] APNs registration failed: %@", error.localizedDescription)
    }

    /// Steps 2a–2b and the HTTP half of 3, shared with Android: the broker's push relay takes our
    /// APNs token, its routing token goes to the broker, and the outcome also reaches the broker's
    /// log (card #86). Bootstrap APNs remains a backup for an old relay.
    private func registerWithRelay(hexToken: String) async {
        guard let api = makeApi() else {
            NSLog("[supermux push] not paired; skipping relay registration")
            return
        }
        do {
            let outcome = try await api.registerNativePush(
                platform: Self.platform,
                pushToken: hexToken,
                pubkey: PushKeypair.shared.publicKeyB64Url
            )
            NSLog("[supermux push] registration: %@", outcome.summary)
        } catch {
            NSLog("[supermux push] relay registration failed: %@", error.localizedDescription)
        }
    }

    // MARK: - Clear-on-open

    /// Called when the user opens a chat: forget that chat's unread state (the single card
    /// the NSE keeps under `threadIdentifier == sessionId`) and reset the app-icon badge to
    /// the total unread that remains. `PushGroupState` (the App Group store) is the source of
    /// truth; without a store it falls back to counting the chats still on screen.
    func clearDelivered(sessionId: String) {
        guard !sessionId.isEmpty else { return }
        let center = UNUserNotificationCenter.current()
        PushGroupState.reset(sessionId: sessionId)
        center.getDeliveredNotifications { notes in
            let ids = notes
                .filter { $0.request.content.threadIdentifier == sessionId }
                .map { $0.request.identifier }
            if !ids.isEmpty { center.removeDeliveredNotifications(withIdentifiers: ids) }
            let badge: Int
            if PushGroupState.hasStore {
                badge = PushGroupState.totalUnread()
            } else {
                let remainingChats = Set(notes
                    .map { $0.request.content.threadIdentifier }
                    .filter { !$0.isEmpty && $0 != sessionId })
                badge = remainingChats.count
            }
            Task { @MainActor in
                if #available(iOS 16.0, *) {
                    try? await center.setBadgeCount(badge)
                } else {
                    UIApplication.shared.applicationIconBadgeNumber = badge
                }
            }
        }
    }

    // MARK: - Step 3: bootstrap push → register device with broker

    /// Handle a background remote notification: the plaintext BOOTSTRAP registers this device with the broker; a
    /// SEALED background push (the broker's `/push/silent`, e.g. an applet's "widget changed") is opened here with the
    /// same keypair the NSE uses and routed by what it carries. Sealed ALERTS still go to the NSE.
    func didReceiveRemoteNotification(_ userInfo: [AnyHashable: Any]) async -> UIBackgroundFetchResult {
        if let blob = userInfo["data"] as? String, let routingToken = Self.parseBootstrapRoutingToken(blob) {
            return await registerDevice(routingToken: routingToken)
        }
        guard let plaintext = Self.openBackground(userInfo) else { return .noData }
        switch Self.route(plaintext) {
        case .widget(let applet, let hostId):
            // #165: an applet's widget changed: fetch it now so WidgetKit redraws without waiting for its own reload.
            let hosts = AppletSnapshot.hosts().map { (id: $0.hostId, applets: $0.applets.map(\.name)) }
            let targets = Self.widgetTargets(applet: applet, hostId: hostId, hosts: hosts, active: AppletSnapshot.active()?.hostId)
            if targets.isEmpty { return .noData }
            var any = false
            for host in targets where await WidgetHostAccess.refresh(host: host, applet: applet) { any = true }
            return any ? .newData : .failed
        case .clear(let keys):
            // #190: seen on another device. Best-effort: iOS rations these and never wakes a force-quit app; the open
            // app's frame and its foreground reconcile are what always work.
            let removed = await withCheckedContinuation { cont in PushClear.remove(keys: keys) { cont.resume(returning: $0) } }
            if removed > 0 { await rebadge() }
            return removed > 0 ? .newData : .noData
        case .none:
            return .noData
        }
    }

    private func registerDevice(routingToken: String) async -> UIBackgroundFetchResult {
        guard let api = makeApi() else {
            NSLog("[supermux push] bootstrap arrived but app is not paired; cannot register device")
            return .noData
        }
        do {
            try await api.registerPushDevice(
                platform: Self.platform,
                routingToken: routingToken,
                pubkey: PushKeypair.shared.publicKeyB64Url
            )
            NSLog("[supermux push] device registered with broker")
            return .newData
        } catch {
            NSLog("[supermux push] broker device registration failed: %@", error.localizedDescription)
            return .failed
        }
    }

    /// A sealed background push opened with this device's key (`data` = the sealed blob), or nil: no blob, the
    /// plaintext bootstrap, or a blob this key can't open. Shared by every background-push kind.
    static func openBackground(_ userInfo: [AnyHashable: Any]) -> String? {
        guard let blob = userInfo["data"] as? String, parseBootstrapRoutingToken(blob) == nil else { return nil }
        do { return try openSealedPush(blob, privateKey: PushKeypair.shared.privateKey) } catch {
            NSLog("[supermux push] background push could not be opened: %@", error.localizedDescription)
            return nil
        }
    }

    /// What an opened background push asks for.
    enum BackgroundPush: Equatable {
        /// `{widget, hostId?, ts}` (WidgetRefreshPayload): redraw that applet's widget.
        case widget(applet: String, hostId: String?)
        /// #190: `{clear: [keys], hostId?, ts}` (ClearPayload): these were seen on another device.
        case clear(keys: [String])
        case none
    }

    /// Which of this phone's hosts to refresh for a "widget changed". The broker names ITSELF in `hostId` (its host
    /// identity), while the app keys each paired host by its own record id, so that id only matches when they happen
    /// to agree. Otherwise every paired host whose snapshot has an applet of that name is refreshed, the active one
    /// first (a host that isn't the sender just answers with the same widget).
    static func widgetTargets(applet: String, hostId: String?, hosts: [(id: String, applets: [String])], active: String?) -> [String] {
        if let hostId, hosts.contains(where: { $0.id == hostId }) { return [hostId] }
        let having = hosts.filter { $0.applets.contains(applet) }.map(\.id)
        return having.filter { $0 == active } + having.filter { $0 != active }
    }

    /// Routes an opened background push by its JSON (pure, so it is tested without APNs).
    static func route(_ plaintext: String) -> BackgroundPush {
        guard let data = plaintext.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return .none }
        if obj["session"] == nil, let raw = obj["clear"] as? [Any] {
            let keys = raw.compactMap { ($0 as? String).flatMap { $0.isEmpty ? nil : $0 } }
            return keys.isEmpty ? .none : .clear(keys: keys)
        }
        if let applet = obj["widget"] as? String, !applet.isEmpty {
            let host = (obj["hostId"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            return .widget(applet: applet, hostId: host)
        }
        return .none
    }

    /// Parse a bootstrap payload → routingToken, else nil (a sealed blob is dot-joined
    /// base64url and never valid JSON, so it falls through to nil). Mirrors the Android
    /// `PushRouter.parseBootstrap`.
    static func parseBootstrapRoutingToken(_ blob: String) -> String? {
        let trimmed = blob.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("{"), let data = trimmed.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (obj["kind"] as? String) == "bootstrap",
              let token = obj["routingToken"] as? String, !token.isEmpty
        else { return nil }
        return token
    }
}

/// UIKit application delegate, adapted into the SwiftUI lifecycle via
/// `@UIApplicationDelegateAdaptor`. Forwards push callbacks to `PushManager`.
final class PushAppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        // Register the chat category so a long-press / pull-down on a collapsed chat
        // notification routes to the custom expanded content extension (SupermuxNotifContent).
        // No actions yet — the expanded view is read-only (quick-reply is a future add).
        // #190: .customDismissAction on each, so a swipe-away reaches the delegate and is reported seen.
        let own: Set<UNNotificationCategory> = [
            UNNotificationCategory(identifier: PushGroupState.chatCategory, actions: [],
                                   intentIdentifiers: [], options: [.customDismissAction]),
            UNNotificationCategory(identifier: PushClear.noticeCategory, actions: [],
                                   intentIdentifiers: [], options: [.customDismissAction]),
            // #143: a permission prompt. Allow only after the device unlock; Deny at once.
            UNNotificationCategory(identifier: PushGroupState.promptCategory, actions: [
                UNNotificationAction(identifier: PushGroupState.rejectAction, title: String(localized: "Deny"), options: [.destructive]),
                UNNotificationAction(identifier: PushGroupState.allowAction, title: String(localized: "Allow"), options: [.authenticationRequired]),
            ], intentIdentifiers: [], options: [.customDismissAction]),
        ]
        // #189: the applet buttons' categories the push extension registered stay, or notifications already delivered
        // would lose their buttons.
        PushGroupState.appletCategories { applets in
            UNUserNotificationCenter.current().setNotificationCategories(own.union(applets))
            #if DEBUG
            // #189, simulator only: the simulator doesn't run the push extension on `simctl push`, so a debug launch can
            // register an applet category itself ("Tested|Drop!", "!" = confirm) to show its buttons. Prints its id.
            if let spec = ProcessInfo.processInfo.environment["SM_DEBUG_APPLET_BUTTONS"] {
                let buttons = spec.split(separator: "|").enumerated().map { i, t in
                    PushGroupState.AppletButton(action: "a\(i)", title: t.hasSuffix("!") ? String(t.dropLast()) : String(t), args: nil, confirm: t.hasSuffix("!"))
                }
                PushGroupState.registerAppletCategory(buttons) { id in NSLog("[supermux push] debug applet category %@", id) }
                // An unpaired simulator never asks for notifications: ask here, so a pushed one shows.
                UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
            }
            #endif
        }
        // Warm the push keypair on launch so its public key is generated + persisted in
        // the shared Keychain group up front (the NSE reads the same key to decrypt, and
        // the bootstrap handler registers this pubkey with the broker). Idempotent.
        PushKeypair.shared.loadOrCreate()
        // Register on launch if already paired (post-pairing registration is kicked
        // off from the pairing flow / `registerIfPaired()`).
        PushManager.shared.registerIfPaired()
        return true
    }

    func application(_ application: UIApplication,
                     didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        PushManager.shared.didRegister(deviceToken: deviceToken)
    }

    func application(_ application: UIApplication,
                     didFailToRegisterForRemoteNotificationsWithError error: Error) {
        PushManager.shared.didFailToRegister(error: error)
    }

    func application(_ application: UIApplication,
                     didReceiveRemoteNotification userInfo: [AnyHashable: Any]) async -> UIBackgroundFetchResult {
        await PushManager.shared.didReceiveRemoteNotification(userInfo)
    }
}

extension PushAppDelegate: UNUserNotificationCenterDelegate {
    /// Show banners/sounds even while the app is in the foreground (parity with the
    /// Android high-importance channel).
    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .sound, .badge]
    }

    /// User TAPPED a notification → open the session it was about. The NSE stashed the
    /// session id under `sm_session_id` in the decrypted notification's userInfo.
    ///
    /// `IosAppState` is the sink: the Compose shell's shared root resolves the id to a workspace
    /// view. It is set on the main actor, and it is STATE rather than an event: a tap can be what
    /// launches the app, and the observer that appears a moment later must still see it.
    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                didReceive response: UNNotificationResponse) async {
        let info = response.notification.request.content.userInfo
        // #190: a swipe-away or a tap is "seen": the broker takes the same notification off his other devices.
        if let key = PushClear.key(of: response.notification.request.content) {
            if response.actionIdentifier == UNNotificationDismissActionIdentifier {
                await PushManager.shared.reportSeen(key: key)
                return
            }
            if response.actionIdentifier == UNNotificationDefaultActionIdentifier {
                Task { await PushManager.shared.reportSeen(key: key) }
            }
        }
        // #189: an applet's notification: a button runs its action (or, for one the applet confirms, opens it); a tap
        // opens the applet itself, at the notification's place, on the host that sent it.
        if let applet = info["sm_applet"] as? String, let open = info["sm_applet_open"] as? String {
            // A swipe-away is not a tap: it opens nothing.
            if response.actionIdentifier == UNNotificationDismissActionIdentifier { return }
            let hostId = info["sm_host_id"] as? String
            if response.actionIdentifier.hasPrefix(PushGroupState.appletActionPrefix),
               let i = Int(response.actionIdentifier.dropFirst(PushGroupState.appletActionPrefix.count)),
               let buttons = info["sm_actions"] as? [[String: Any]], i < buttons.count,
               (buttons[i]["confirm"] as? Bool) != true {
                await PushManager.shared.runAppletAction(hostId: hostId, applet: applet, button: buttons[i],
                                                         notification: response.notification)
                return
            }
            let opened = await MainActor.run { IosAppState.shared.openPushApplet(hostId: hostId, applet: applet, open: open) }
            NSLog("[supermux push] tap → applet %@ (%@)", applet, opened ? "opened" : "no such host here")
            return
        }
        // #79: a notification about a place rather than a chat opens that place (Settings ▸ Channels at a request).
        if let open = info["sm_open"] as? String, !open.isEmpty {
            await MainActor.run { IosAppState.shared.setPendingPushOpen(route: open) }
            NSLog("[supermux push] tap → %@", open)
            return
        }
        guard let id = info["sm_session_id"] as? String, !id.isEmpty else { return }
        // #143: Allow / Deny on a permission prompt answers it without opening the app.
        if response.actionIdentifier == PushGroupState.allowAction || response.actionIdentifier == PushGroupState.rejectAction {
            let allow = response.actionIdentifier == PushGroupState.allowAction
            let option = info[allow ? "sm_allow_option" : "sm_reject_option"] as? String
            if let requestId = info["sm_request_id"] as? String, let option {
                await PushManager.shared.answerPrompt(sessionId: id, requestId: requestId, optionId: option,
                                                      title: response.notification.request.content.title)
            }
            return
        }
        await MainActor.run {
            IosAppState.shared.setPendingPushSessionId(id: id)
        }
        NSLog("[supermux push] tap → session %@", id)
    }
}
