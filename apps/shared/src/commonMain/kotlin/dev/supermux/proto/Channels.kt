// #79 Channels, the app's side of Core's data model (src/core/channels/types.ts): accounts hold rooms, each room
// goes to one Agent. Field names are the broker's (snake_case), so these decode its JSON as it is.
//
// Every enum-like field is a String on the wire with a typed reader next to it: a broker newer than the app may send
// a value this build does not know, and that must show as "unknown", never fail the whole snapshot.
//
// Messages, drafts and edits (the Agent side, #183) live in ChannelMessages.kt; this file is accounts, rooms,
// requests, the room picker and the connect flow (Settings ▸ Channels, #182).
package dev.supermux.proto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** The services Channels connects. [Loopback] is Core's fake connector for tests and demos. */
enum class ChannelService(val wire: String) {
    Loopback("loopback"),
    WhatsApp("whatsapp"),
    WhatsAppBusiness("whatsapp_business"),
    Email("email"),
    Telegram("telegram"),
    ;

    companion object {
        fun of(wire: String): ChannelService? = entries.firstOrNull { it.wire == wire }
    }
}

/** How an account reaches its service. */
enum class AccountHow(val wire: String) {
    Loopback("loopback"),
    /** WhatsApp through our whatsmeow sidecar: a linked device of a real phone number. */
    LinkedNumber("linked_number"),
    /** WhatsApp Cloud API. */
    BusinessApi("business_api"),
    /** IMAP IDLE + SMTP with an app password (Gmail is IMAP with Google's servers filled in). */
    Imap("imap"),
    /** Telegram Bot API. */
    Bot("bot"),
    ;

    companion object {
        fun of(wire: String): AccountHow? = entries.firstOrNull { it.wire == wire }
    }
}

enum class AccountStatus(val wire: String) {
    /** Added; the login is not finished (a QR code or a pairing code is showing). */
    Connecting("connecting"),
    Connected("connected"),
    /** Transient: the connector retries on its own. */
    Reconnecting("reconnecting"),
    /** The owner must link it again (WhatsApp logged the device out, a token was revoked). */
    LoggedOut("logged_out"),
    /** A failure the connector cannot retry; [ChannelAccount.status_detail] says why. */
    Error("error"),
    /** Paused by the owner: nothing is read or sent. */
    Disabled("disabled"),
    ;

    companion object {
        fun of(wire: String): AccountStatus? = entries.firstOrNull { it.wire == wire }
    }
}

enum class RoomKind(val wire: String) {
    Direct("direct"),
    Group("group"),
    /** An email label or folder. */
    Label("label"),
    /** "Anyone who writes in": every allowed direct conversation on the account. */
    Anyone("anyone"),
    ;

    companion object {
        fun of(wire: String): RoomKind? = entries.firstOrNull { it.wire == wire }
    }
}

/** When the room's Agent looks. */
enum class RoomLooks(val wire: String) {
    Every("every"),
    Mention("mention"),
    Schedule("schedule"),
    ;

    companion object {
        fun of(wire: String): RoomLooks? = entries.firstOrNull { it.wire == wire }
    }
}

/** What the room's Agent may do. Binds the Agent only, never the owner. */
enum class RoomMay(val wire: String) {
    Ask("ask"),
    Send("send"),
    Never("never"),
    ;

    companion object {
        fun of(wire: String): RoomMay? = entries.firstOrNull { it.wire == wire }
    }
}

/** Who can wake the room's Agent. */
enum class RoomWho(val wire: String) {
    Me("me"),
    Everyone("everyone"),
    People("people"),
    ;

    companion object {
        fun of(wire: String): RoomWho? = entries.firstOrNull { it.wire == wire }
    }
}

/** An account's or room's audience: only its owner, or the whole team. */
enum class ChannelScope(val wire: String) {
    Private("private"),
    Team("team"),
    ;

    companion object {
        fun of(wire: String): ChannelScope? = entries.firstOrNull { it.wire == wire }
    }
}

/** Edit or delete of an account's own message: whether the service allows it, and for how long (null = no limit). */
@Serializable
data class ChannelWindowCap(val supported: Boolean = false, val window_sec: Long? = null)

/** What an account can do, as its connector reports it. The UI reads limits from here, never from a table. */
@Serializable
data class ChannelCaps(
    val edit: ChannelWindowCap = ChannelWindowCap(),
    val delete: ChannelWindowCap = ChannelWindowCap(),
    val react: Boolean = false,
    val reply: Boolean = false,
    val threads: Boolean = false,
    val groups: Boolean = false,
    val mentions: Boolean = false,
    /** A per-conversation reply window (WhatsApp Business: 24 h); null when there is none. */
    val reply_window_sec: Long? = null,
    val instant: Boolean = true,
)

/**
 * Who did something: the owner from an app or the CLI, an Agent session, the service itself, or the broker. Kept as
 * the raw object: the app only shows it ([actorName]) and never writes one (the broker records the actor of every
 * write from the request's own identity).
 */
typealias ChannelActor = JsonObject

/** A readable name for an [ChannelActor]: the person, an Agent's name, the service, or the broker's reason. */
fun ChannelActor.actorName(): String? {
    fun str(key: String) = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    return when (str("kind")) {
        "owner" -> str("user")
        "session" -> str("name") ?: str("session")
        "connector" -> str("service")
        "system" -> str("why")
        else -> null
    }
}

@Serializable
data class ChannelAccount(
    /** `a_…`. Never encodes a number or an address. */
    val id: String,
    val service: String,
    val how: String,
    /** "Personal", "Shop", "Dev bot". */
    val label: String = "",
    /** "+62 8·· ··· 08", "you@acme.dev", "@acme_helper_bot": never a full number. */
    val address_masked: String = "",
    val status: String = AccountStatus.Connected.wire,
    /** Why it is logged out or failed, in words. */
    val status_detail: String? = null,
    /**
     * The identity is the owner himself (his own linked number, his own mailbox): a native mention of it is his, and
     * the room's trigger word stands in for the Agent's. False for a spare number, a bot, a business number.
     */
    val own_identity: Boolean = false,
    val read_receipts: Boolean = false,
    /** Replies end with "— Miso (AI)". */
    val sign_replies: Boolean = true,
    val scope: String = ChannelScope.Private.wire,
    val owner: String = "",
    /** What the connector can do (absent from a broker that does not send it: everything off). */
    val caps: ChannelCaps? = null,
    val created_at: String? = null,
    val created_by: ChannelActor? = null,
    val updated_at: String? = null,
    val updated_by: ChannelActor? = null,
) {
    val serviceKind: ChannelService? get() = ChannelService.of(service)
    val howKind: AccountHow? get() = AccountHow.of(how)
    val statusKind: AccountStatus? get() = AccountStatus.of(status)
    val scopeKind: ChannelScope get() = ChannelScope.of(scope) ?: ChannelScope.Private
}

@Serializable
data class ChannelRoom(
    /** `r_…`. */
    val id: String,
    /** Short and unique per Agent ("ev", "clinic"): what the Agent CLI calls the room. */
    val handle: String = "",
    val account_id: String,
    /** "Ev 🏠". */
    val name: String,
    val kind: String = RoomKind.Direct.wire,
    /** The Agent's session id. */
    val agent: String,
    val looks: String = RoomLooks.Mention.wire,
    /** Local times on the broker's machine ("18:00") when [looks] is schedule; else empty. */
    val summary_at: List<String> = emptyList(),
    val may: String = RoomMay.Ask.wire,
    val who: String = RoomWho.Everyone.wire,
    /** Sender refs allowed to wake it when [who] is people. */
    val people: List<String> = emptyList(),
    /** Own-identity rooms: what wakes the Agent instead of a mention ("Miso,"); null = the default "<Agent>,". */
    val trigger_word: String? = null,
    val people_count: Int? = null,
    val retention_days: Int = 30,
    val joined_at: String? = null,
    val scope: String = ChannelScope.Private.wire,
    val owner: String = "",
    val created_at: String? = null,
    val created_by: ChannelActor? = null,
    val updated_at: String? = null,
    val updated_by: ChannelActor? = null,
) {
    val kindOf: RoomKind? get() = RoomKind.of(kind)
    val looksOf: RoomLooks? get() = RoomLooks.of(looks)
    val mayOf: RoomMay? get() = RoomMay.of(may)
    val whoOf: RoomWho? get() = RoomWho.of(who)
}

@Serializable
data class ChannelSenderRef(val ref: String = "", val name: String = "")

/**
 * Where a stranger lands once let in: an existing room of an Agent ([room_id] set), or a new direct room with
 * [agent] ([new_direct]). [agent] is null when no Agent has a room on the account yet.
 */
@Serializable
data class ChannelRequestLands(
    val room_id: String? = null,
    val agent: String? = null,
    val new_direct: Boolean = false,
)

enum class RequestState(val wire: String) {
    Waiting("waiting"), Approved("approved"), Ignored("ignored"), Expired("expired");

    companion object {
        fun of(wire: String): RequestState? = entries.firstOrNull { it.wire == wire }
    }
}

/** A stranger who wrote to a bot or business account. Only the owner sees their text; an Agent sees a count. */
@Serializable
data class ChannelRequest(
    /** `q_…`. */
    val id: String,
    val account_id: String,
    val sender: ChannelSenderRef = ChannelSenderRef(),
    /** The short pairing code the stranger was given. */
    val code: String = "",
    val first_text: String = "",
    val waiting_since: String? = null,
    val code_expires_at: String? = null,
    val state: String = RequestState.Waiting.wire,
    val lands: ChannelRequestLands? = null,
    val decided_at: String? = null,
    val decided_by: ChannelActor? = null,
) {
    val stateOf: RequestState? get() = RequestState.of(state)
}

/** Settings that are the owner's across every account. */
@Serializable
data class ChannelsSettings(
    /** Replies from an Agent end with "— Miso (AI)" on every account (an account may still say otherwise). */
    val sign_replies: Boolean = true,
    /** What happens when a stranger writes to a bot or business number: "ask" (a request) is the only one today. */
    val strangers: String = "ask",
)

/** GET /channels: everything Settings ▸ Channels shows, as one snapshot (also the `channels_changed` frame's body). */
@Serializable
data class ChannelsSnapshot(
    val accounts: List<ChannelAccount> = emptyList(),
    val rooms: List<ChannelRoom> = emptyList(),
    val requests: List<ChannelRequest> = emptyList(),
    val settings: ChannelsSettings = ChannelsSettings(),
)

/** A chat the connector can see, for the room picker. Nothing in it is stored until it is picked. */
@Serializable
data class ChannelChatInfo(
    /** The connector's chat id, opaque to the app; sent back as is when the chat is picked. */
    val chat_ref: String,
    val name: String,
    val kind: String = RoomKind.Direct.wire,
    val people_count: Int? = null,
    val last_activity: String? = null,
    /** The last message's first line, when the connector gives one. */
    val last_text: String? = null,
) {
    val kindOf: RoomKind? get() = RoomKind.of(kind)
}

/** POST /channels/accounts/<id>/rooms: the picked chats, each with its Agent. New rooms get Core's safe defaults. */
@Serializable
data class NewRoom(val chat_ref: String, val agent: String, val name: String? = null, val kind: String? = null)

@Serializable
data class NewRoomsBody(val rooms: List<NewRoom>)

/** PATCH /channels/rooms/<id>: only what changes (a null field is left out). */
@Serializable
data class RoomPatch(
    val agent: String? = null,
    val looks: String? = null,
    val summary_at: List<String>? = null,
    val may: String? = null,
    val who: String? = null,
    val people: List<String>? = null,
    val trigger_word: String? = null,
)

/** PATCH /channels/accounts/<id>: only what changes. */
@Serializable
data class AccountPatch(
    val label: String? = null,
    val scope: String? = null,
    val sign_replies: Boolean? = null,
    val read_receipts: Boolean? = null,
    /** Whether the number or mailbox is the owner's own (set once while connecting: "Whose number is it?"). */
    val own_identity: Boolean? = null,
    /** "disabled" pauses it, "connected" resumes it. */
    val status: String? = null,
)

/** PATCH /channels/settings. */
@Serializable
data class ChannelsSettingsPatch(val sign_replies: Boolean? = null)

/**
 * POST /channels/connect: start connecting a new account (or re-linking [account_id]). [method] is "qr", "phone"
 * (WhatsApp's phone-number code, [phone] set) or "secrets" (a token or an app password, in [fields]).
 * [fields] carries the service's own form: `bot_token`; `address`, `app_password`, `imap_host`, `smtp_host`;
 * `phone_number_id`, `access_token`, `waba_id`. Secrets go to the broker's secret store, never into a row.
 */
@Serializable
data class ConnectBody(
    val service: String,
    val how: String,
    val method: String,
    val label: String? = null,
    val phone: String? = null,
    val fields: Map<String, String> = emptyMap(),
    val account_id: String? = null,
)

enum class ConnectStepKind(val wire: String) {
    /** Show [ConnectAttempt.qr] as a QR code; a new one replaces it before [ConnectAttempt.expires_at]. */
    Qr("qr"),
    /** Show [ConnectAttempt.code] for the person to type on their phone. */
    PairCode("pair_code"),
    /** Still checking (a token or a password being tried). */
    Working("working"),
    Done("done"),
    Failed("failed"),
    ;

    companion object {
        fun of(wire: String): ConnectStepKind? = entries.firstOrNull { it.wire == wire }
    }
}

/** One connect attempt as the broker reports it (POST /channels/connect, GET /channels/connect/<id>). */
@Serializable
data class ConnectAttempt(
    val id: String,
    /** The account being connected (made at the start, `connecting` until done). */
    val account_id: String? = null,
    val step: String = ConnectStepKind.Working.wire,
    val qr: String? = null,
    val code: String? = null,
    val expires_at: String? = null,
    /** On done: who it is connected as ("+62 8·· ··· 08"). */
    val address_masked: String? = null,
    /** On failed: why, in words. */
    val error: String? = null,
    /** On failed: which field was wrong ("bot_token", "app_password"), so the form can mark it. */
    val field: String? = null,
) {
    val stepOf: ConnectStepKind? get() = ConnectStepKind.of(step)
}

/** POST /channels/connect/<id>/phone: switch a WhatsApp link to a phone-number code. */
@Serializable
data class ConnectPhoneBody(val phone: String)
