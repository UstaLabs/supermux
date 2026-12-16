// Settings ▸ Channels (#182): the page's own logic, kept out of the composables so it is tested on its own — where a
// sub-page address leads, what a new room starts with, how a room or an account is described, where a stranger lands.
package dev.supermux.ui.settings.channels

import dev.supermux.proto.AccountHow
import dev.supermux.proto.AccountStatus
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelChatInfo
import dev.supermux.proto.ChannelRequest
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.ChannelService
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.RequestState
import dev.supermux.proto.RoomKind
import dev.supermux.proto.RoomLooks
import dev.supermux.proto.RoomMay
import dev.supermux.proto.RoomWho

/**
 * Where inside Settings ▸ Channels a page is: the list (no sub), one account, one room, the add flow, or the room
 * picker for an account already connected. As a Settings sub-page it is one path segment, so it never holds a `/`
 * (ids are `a_…` / `r_…`, Core's contract).
 */
sealed interface ChannelsPlace {
    data object Home : ChannelsPlace
    data object Add : ChannelsPlace
    data class Account(val accountId: String) : ChannelsPlace
    data class Room(val accountId: String, val roomId: String) : ChannelsPlace
    /** The list with a stranger's request open at its Agent picker (a notification's "Let them in"). */
    data class Request(val requestId: String) : ChannelsPlace
    /** "Add a room" on an account: the add flow at its last step. */
    data class PickMore(val accountId: String) : ChannelsPlace
    /** "Link again" on an account that was logged out: the add flow at its connect step, for that account. */
    data class Relink(val accountId: String) : ChannelsPlace

    /** The Settings sub-page string for this place, or null for the list itself. */
    fun sub(): String? = when (this) {
        Home -> null
        Add -> "add"
        is Account -> "account:$accountId"
        is Room -> "room:$accountId:$roomId"
        is PickMore -> "add:$accountId"
        is Relink -> "relink:$accountId"
        is Request -> "request:$requestId"
    }

    /** The place Back goes to: a room → its account, the picker → its account, an account or the add flow → the list. */
    fun parent(): ChannelsPlace? = when (this) {
        Home -> null
        Add, is Account -> Home
        is Room -> Account(accountId)
        is PickMore -> Account(accountId)
        is Relink -> Account(accountId)
        is Request -> Home
    }

    companion object {
        private val ID = Regex("[A-Za-z0-9_.-]+")

        /** [sub] read back; null for anything that is not a Channels page (an address bar is user input). */
        fun of(sub: String?): ChannelsPlace? {
            if (sub == null) return Home
            if (sub == "add") return Add
            val parts = sub.split(':')
            if (parts.drop(1).any { !ID.matches(it) }) return null
            return when {
                parts.size == 2 && parts[0] == "account" -> Account(parts[1])
                parts.size == 2 && parts[0] == "add" -> PickMore(parts[1])
                parts.size == 2 && parts[0] == "relink" -> Relink(parts[1])
                parts.size == 2 && parts[0] == "request" -> Request(parts[1])
                parts.size == 3 && parts[0] == "room" -> Room(parts[1], parts[2])
                else -> null
            }
        }
    }
}

/** The tile a service gets in the list and the add grid. WhatsApp's two ways share WhatsApp's tile. */
enum class ServiceMark { WhatsApp, Telegram, Email, Slack, Discord, Sms, Loopback }

fun ChannelAccount.mark(): ServiceMark = when (serviceKind) {
    ChannelService.WhatsApp, ChannelService.WhatsAppBusiness -> ServiceMark.WhatsApp
    ChannelService.Telegram -> ServiceMark.Telegram
    ChannelService.Email -> ServiceMark.Email
    ChannelService.Loopback, null -> ServiceMark.Loopback
}

/** A linked WhatsApp number that is the owner's own: the ban warning shows, and a trigger word stands in for mentions. */
fun ChannelAccount.isOwnLinkedNumber(): Boolean = howKind == AccountHow.LinkedNumber && own_identity

/** What a new room starts with (Core's `defaultRoomRules`): "New rooms start safe". */
fun defaultRoomRules(kind: RoomKind): Triple<RoomLooks, RoomMay, RoomWho> = when (kind) {
    RoomKind.Group -> Triple(RoomLooks.Mention, RoomMay.Ask, RoomWho.Everyone)
    RoomKind.Label -> Triple(RoomLooks.Schedule, RoomMay.Never, RoomWho.Everyone)
    RoomKind.Direct, RoomKind.Anyone -> Triple(RoomLooks.Every, RoomMay.Ask, RoomWho.Everyone)
}

/** The trigger word a room uses: its own, else "<Agent>,". */
fun ChannelRoom.triggerWordOr(agentName: String): String = trigger_word?.takeIf { it.isNotBlank() } ?: "$agentName,"

/** The summary times the room page offers (the prototype's four), plus any other time a room already has. */
val SUMMARY_TIMES = listOf("09:00", "13:00", "18:00", "21:00")

fun summaryChoices(room: ChannelRoom): List<String> = (SUMMARY_TIMES + room.summary_at).distinct().sorted()

/** One summary time switched on or off; never leaves a schedule room with none (the last one stays). */
fun toggleSummaryTime(current: List<String>, time: String): List<String> =
    if (time in current) (current - time).ifEmpty { current } else (current + time).sorted()

/** Rooms of [accountId] in the order the broker sent them. */
fun ChannelsSnapshot.roomsOf(accountId: String): List<ChannelRoom> = rooms.filter { it.account_id == accountId }

/** Requests the owner still has to decide, newest last. */
fun ChannelsSnapshot.waitingRequests(): List<ChannelRequest> = requests.filter { it.stateOf == RequestState.Waiting }

/** An account that needs the owner: logged out or failed. */
fun ChannelAccount.needsYou(): Boolean = statusKind == AccountStatus.LoggedOut || statusKind == AccountStatus.Error

/** Where a stranger lands once let in: an existing room, a new direct room with an Agent, or nowhere yet. */
sealed interface RequestLanding {
    data class InRoom(val room: ChannelRoom) : RequestLanding
    data class NewDirect(val agent: String) : RequestLanding
    data object Nowhere : RequestLanding
}

fun ChannelsSnapshot.landingOf(q: ChannelRequest): RequestLanding {
    val lands = q.lands
    lands?.room_id?.let { id -> rooms.firstOrNull { it.id == id }?.let { return RequestLanding.InRoom(it) } }
    lands?.agent?.takeIf { it.isNotBlank() }?.let { return RequestLanding.NewDirect(it) }
    // No Agent named: the request is no Agent's until the owner picks one as he lets them in (never a guess from the
    // account's other rooms). Only an older broker that says nothing at all still lands in the "anyone" room.
    if (lands == null) roomsOf(q.account_id).firstOrNull { it.kindOf == RoomKind.Anyone }?.let { return RequestLanding.InRoom(it) }
    return RequestLanding.Nowhere
}

/** The Agent a request goes to (for "Let them in → Sage"), or null. */
fun RequestLanding.agent(): String? = when (this) {
    is RequestLanding.InRoom -> room.agent
    is RequestLanding.NewDirect -> agent
    RequestLanding.Nowhere -> null
}

/** Minutes left on a request's code, from [nowMs]; null when the broker gave no expiry, 0 when it has run out. */
fun minutesLeft(expiresAtIso: String?, nowMs: Long): Int? {
    val at = expiresAtIso?.let { parseIsoMillis(it) } ?: return null
    return ((at - nowMs) / 60_000L).coerceAtLeast(0L).toInt()
}

/** `2026-12-02T08:00:00.000Z` (or with an offset) as epoch milliseconds; null when it is not one. */
fun parseIsoMillis(iso: String): Long? = dev.supermux.chat.parseChatTs(iso)

/** The way an existing account was connected, for "Link again". */
fun ChannelAccount.connectWay(): ConnectWay? = when (howKind) {
    AccountHow.LinkedNumber -> ConnectWay.WhatsAppLinked
    AccountHow.BusinessApi -> ConnectWay.WhatsAppBusiness
    AccountHow.Bot -> ConnectWay.TelegramBot
    AccountHow.Loopback -> ConnectWay.Loopback
    AccountHow.Imap -> if (address_masked.endsWith("@gmail.com") || address_masked.endsWith("@googlemail.com")) ConnectWay.Gmail else ConnectWay.Imap
    else -> null
}

/** The connect flow's steps, in order: Service, How, Connect, Rooms. */
enum class AddStep { Service, How, Connect, Rooms }

/** A way to connect, as the add flow offers it: which service tile it sits under and what the broker calls it. */
enum class ConnectWay(
    val mark: ServiceMark,
    val service: ChannelService?,
    val how: AccountHow?,
    /** Offered in the flow but not built yet: shown greyed with "Later". */
    val later: Boolean = false,
) {
    WhatsAppLinked(ServiceMark.WhatsApp, ChannelService.WhatsApp, AccountHow.LinkedNumber),
    WhatsAppBusiness(ServiceMark.WhatsApp, ChannelService.WhatsAppBusiness, AccountHow.BusinessApi),
    TelegramBot(ServiceMark.Telegram, ChannelService.Telegram, AccountHow.Bot),
    TelegramBusiness(ServiceMark.Telegram, ChannelService.Telegram, null, later = true),
    Gmail(ServiceMark.Email, ChannelService.Email, AccountHow.Imap),
    Imap(ServiceMark.Email, ChannelService.Email, AccountHow.Imap),
    /** Core's fake service: offered only by a broker that runs it (a test broker, a demo). */
    Loopback(ServiceMark.Loopback, ChannelService.Loopback, AccountHow.Loopback),
    ;

    companion object {
        fun of(mark: ServiceMark): List<ConnectWay> = entries.filter { it.mark == mark }
    }
}

/** The add grid's tiles, in the prototype's order; [ServiceMark.Slack], [ServiceMark.Discord] and SMS come later. */
val ADD_GRID = listOf(ServiceMark.WhatsApp, ServiceMark.Telegram, ServiceMark.Email, ServiceMark.Slack, ServiceMark.Discord, ServiceMark.Sms)

fun ServiceMark.connectable(snapshot: ChannelsSnapshot? = null): Boolean = ConnectWay.of(this).any { snapshot.offers(it) }

/**
 * Whether this broker can connect [way] now: built in this app, and (when the broker lists its services) its
 * connector is running there. A broker that lists none is taken at its word later, when the account is made.
 */
fun ChannelsSnapshot?.offers(way: ConnectWay): Boolean {
    if (way.later) return false
    val services = this?.services.orEmpty()
    if (services.isEmpty()) return way != ConnectWay.Loopback
    return services.any { it.service == way.service?.wire && it.how == way.how?.wire && it.available }
}

/** Why the broker cannot connect [way] here ("not available on this computer yet"), if it says. */
fun ChannelsSnapshot?.whyNot(way: ConnectWay): String? =
    this?.services?.firstOrNull { it.service == way.service?.wire && it.how == way.how?.wire && !it.available }?.why_not

/** How many accounts of this tile are connected ("1 connected · add another"). */
fun ChannelsSnapshot.countOf(mark: ServiceMark): Int = accounts.count { it.mark() == mark }

/** A new account's name, before the owner renames it: the prototype's "Personal" / "Spare" / "Mail" / "Main". */
fun defaultAccountLabel(way: ConnectWay, ownNumber: Boolean, sameKind: Int): String = when {
    way == ConnectWay.WhatsAppLinked -> if (ownNumber && sameKind == 0) "Personal" else "Spare" // i18n-ok: a name the owner edits, kept in the broker
    way == ConnectWay.WhatsAppBusiness -> "Business" // i18n-ok: as above
    way.mark == ServiceMark.Email -> if (sameKind == 0) "Mail" else "Mail ${sameKind + 1}" // i18n-ok: as above
    way == ConnectWay.TelegramBot -> if (sameKind == 0) "Bot" else "Bot ${sameKind + 1}" // i18n-ok: as above
    else -> "Main" // i18n-ok: as above
}

/** The connect form's fields: the broker's names (Core's ServiceInfo.fields), which a failure can point back at. */
object ConnectField {
    /** A Telegram bot token, or the WhatsApp Cloud API's access token. */
    const val TOKEN = "token"
    const val BOT_TOKEN = TOKEN
    const val ACCESS_TOKEN = TOKEN
    const val ADDRESS = "address"
    const val APP_PASSWORD = "password"
    const val IMAP_HOST = "imap_host"
    const val SMTP_HOST = "smtp_host"
    const val PHONE_NUMBER_ID = "phone_number_id"
    const val WABA_ID = "waba_id"
    const val APP_SECRET = "app_secret"
}

/** The fields that go to the broker's secret store, never into a row. */
val SECRET_FIELDS = setOf(ConnectField.TOKEN, ConnectField.APP_PASSWORD, ConnectField.APP_SECRET)

/** What a way's form must have before Continue: every one filled (trimmed). */
fun requiredOf(way: ConnectWay): List<String> = when (way) {
    ConnectWay.TelegramBot -> listOf(ConnectField.BOT_TOKEN)
    ConnectWay.WhatsAppBusiness -> listOf(ConnectField.PHONE_NUMBER_ID, ConnectField.ACCESS_TOKEN)
    ConnectWay.Gmail -> listOf(ConnectField.ADDRESS, ConnectField.APP_PASSWORD)
    ConnectWay.Imap -> listOf(ConnectField.IMAP_HOST, ConnectField.ADDRESS, ConnectField.APP_PASSWORD)
    else -> emptyList()
}

/** The fields sent for [way]: trimmed, blanks dropped; Gmail fills Google's servers in. */
fun connectFields(way: ConnectWay, form: Map<String, String>): Map<String, String> {
    val f = form.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }.toMutableMap()
    if (way.mark == ServiceMark.Email) f[ConnectField.APP_PASSWORD]?.let { f[ConnectField.APP_PASSWORD] = it.replace(" ", "") }
    if (way == ConnectWay.Gmail) {
        f[ConnectField.IMAP_HOST] = "imap.gmail.com"
        f[ConnectField.SMTP_HOST] = "smtp.gmail.com"
    }
    return f
}

/**
 * The Agent a picked chat goes to first: the Agent that already has the most rooms on this account (the room's
 * likely owner), else the first Agent.
 */
fun suggestedAgent(snapshot: ChannelsSnapshot, accountId: String, agents: kotlin.collections.List<String>): String? {
    val counts = snapshot.roomsOf(accountId).groupingBy { it.agent }.eachCount()
    return agents.maxByOrNull { counts[it] ?: 0 }?.takeIf { (counts[it] ?: 0) > 0 } ?: agents.firstOrNull()
}

/**
 * The account's own chat with itself (WhatsApp's "Message yourself"): flagged by the broker, or, from a sidecar that
 * does not flag it yet, the one-person direct chat it names so.
 */
fun ChannelChatInfo.isSelfChat(): Boolean = is_self || (kindOf == RoomKind.Direct && name == "Message yourself") // i18n-ok: the sidecar's wire name

/**
 * The picker's order: the self chat first (talk 1:1 with the Agent there), then one-to-one chats, newest first, then
 * everything else (groups, labels) newest first; chats with no activity keep the broker's order at the end of each.
 */
fun List<ChannelChatInfo>.orderedForPicker(): List<ChannelChatInfo> {
    val newest = compareByDescending<ChannelChatInfo> { it.last_activity?.let(::parseIsoMillis) ?: Long.MIN_VALUE }
    val (self, rest) = partition { it.isSelfChat() }
    val (direct, others) = rest.partition { it.kindOf == RoomKind.Direct }
    return self + direct.sortedWith(newest) + others.sortedWith(newest)
}

/**
 * A room's name from a picked chat: a chat named only by its phone number ("+62 812 3456 7808", the sidecar's name
 * for someone with no push name) gets the masked form the broker uses ("+628 ··· 08"), because a room's name is shown
 * to its Agent and so goes to the model provider; any other name is kept. The picker itself, the owner's alone, shows
 * the number whole, as WhatsApp does.
 */
fun roomNameFor(chatName: String): String {
    val digits = chatName.filter { it.isDigit() }
    val numberOnly = digits.length >= 7 && chatName.all { it.isDigit() || it in "+ -()." }
    if (!numberOnly) return chatName
    return (if (chatName.trimStart().startsWith("+")) "+" else "") + digits.take(3) + " ··· " + digits.takeLast(2)
}
