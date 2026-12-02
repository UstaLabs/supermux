// #183 Channels, the Agent side: every line the cards, the details and the room view say, in the app's language
// (apps/ui/i18n/values*/channels_agent.xml). Pure functions over the DTOs, so a test can pin the words.
package dev.supermux.ui.channels

import dev.supermux.channels.Annotation
import dev.supermux.chat.localUtcOffsetMs
import dev.supermux.chat.parseChatTs
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.RoomLooks
import dev.supermux.proto.RoomMay
import dev.supermux.proto.WakeVia
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedPlural

/** A service's name as people say it. Brand names stay as they are; "Email" is a word. */
fun serviceName(service: String?): String = when (service) {
    "whatsapp" -> "WhatsApp" // i18n-ok: a brand name
    "whatsapp_business" -> "WhatsApp Business" // i18n-ok: a brand name
    "telegram" -> "Telegram" // i18n-ok: a brand name
    "slack" -> "Slack" // i18n-ok: a brand name
    "discord" -> "Discord" // i18n-ok: a brand name
    "email" -> localized(Str.chagent_svc_email)
    else -> localized(Str.chagent_svc_loopback)
}

/** "WhatsApp · Personal". */
fun accountTitle(a: ChannelAccount?): String =
    if (a == null) "" else "${serviceName(a.service)} · ${a.label}" // i18n-ok: a separator

/** "Mentions · Ask first", "18:00 summary · Read only". */
fun shortMode(r: ChannelRoom): String {
    val looks = when (r.looksOf) {
        RoomLooks.Schedule -> localized(Str.chagent_mode_summary, r.summary_at.joinToString(", "))
        RoomLooks.Mention -> localized(Str.chagent_mode_mention)
        else -> localized(Str.chagent_mode_every)
    }
    val may = when (r.mayOf) {
        RoomMay.Send -> localized(Str.chagent_may_send)
        RoomMay.Never -> localized(Str.chagent_may_never)
        else -> localized(Str.chagent_may_ask)
    }
    return "$looks · $may" // i18n-ok: a separator
}

/** "3 rooms · 1 draft". */
fun roomsSummary(rooms: Int, drafts: Int): String {
    val r = localizedPlural(Plurals.chagent_rooms_n, rooms, rooms)
    return if (drafts > 0) "$r · ${localizedPlural(Plurals.chagent_drafts_n, drafts, drafts)}" else r // i18n-ok: a separator
}

/** The tag beside the Agent's name: "1 draft · 1 request", or null when nothing waits. */
fun waitingTag(drafts: Int, requests: Int): String? {
    val parts = buildList {
        if (drafts > 0) add(localizedPlural(Plurals.chagent_drafts_n, drafts, drafts))
        if (requests > 0) add(localizedPlural(Plurals.chagent_requests_n, requests, requests))
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ") // i18n-ok: a separator
}

fun viaText(via: WakeVia?): String = when (via) {
    WakeVia.Mention -> localized(Str.chagent_via_mention)
    WakeVia.Reply -> localized(Str.chagent_via_reply)
    WakeVia.Word -> localized(Str.chagent_via_word)
    WakeVia.Every -> localized(Str.chagent_via_every)
    WakeVia.Dm -> localized(Str.chagent_via_dm)
    null -> localized(Str.chagent_via_mention)
}

/** HH:mm of an ISO instant, in the viewer's time. */
fun clockOf(iso: String?): String {
    val ms = parseChatTs(iso) ?: return ""
    val local = ms + localUtcOffsetMs(ms)
    val min = (local.mod(86_400_000L)) / 60_000L
    fun two(n: Long) = if (n < 10) "0$n" else "$n"
    return "${two(min / 60)}:${two(min % 60)}" // i18n-ok: a clock
}

/** The viewer's local epoch day of an ISO instant. */
fun localDayOf(iso: String?): Long? {
    val ms = parseChatTs(iso) ?: return null
    return (ms + localUtcOffsetMs(ms)).floorDiv(86_400_000L)
}

/** "Today", "Yesterday", "28 Nov". */
fun dayText(epochDay: Long, today: Long): String = when (epochDay) {
    today -> localized(Str.chagent_today)
    today - 1 -> localized(Str.chagent_yesterday)
    else -> dateText(epochDay)
}

/** "28 Nov" (the year only when it isn't this one is not needed: rooms keep 30 days). */
fun dateText(epochDay: Long): String {
    val (_, m, d) = civil(epochDay)
    val months = localized(Str.chagent_months).split(',')
    return "$d ${months.getOrElse(m - 1) { "$m" }}" // i18n-ok: day and month
}

private fun civil(days: Long): Triple<Int, Int, Int> {
    val z = days + 719468
    val era = (if (z >= 0) z else z - 146096) / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    return Triple((if (m <= 2) y + 1 else y).toInt(), m.toInt(), d.toInt())
}

/**
 * The quiet line under a message. [agent] is the room's Agent's name; [nextSummary] words a queued message
 * ("For the 18:00 summary").
 */
fun annotationText(a: Annotation, agent: String, nextSummary: String?): String = when (a) {
    is Annotation.Deleted -> if (a.byAgent) localized(Str.chagent_ann_deleted_by, agent) else localized(Str.chagent_ann_deleted_by_you)
    Annotation.MentionsOwner -> localized(Str.chagent_ann_mentions_you, agent)
    Annotation.OwnerContext -> localized(Str.chagent_ann_owner_context, agent)
    is Annotation.OwnerWoke -> when (a.via) {
        WakeVia.Word -> localized(Str.chagent_ann_owner_word, agent)
        WakeVia.Reply -> localized(Str.chagent_ann_owner_reply, agent)
        else -> localized(Str.chagent_ann_owner_mention, agent)
    }
    Annotation.OwnerSent -> localized(Str.chagent_ann_owner_context, agent)
    Annotation.Context -> localized(Str.chagent_ann_context)
    Annotation.NotMentioned -> localized(Str.chagent_ann_not_mentioned)
    Annotation.NotAllowed -> localized(Str.chagent_ann_not_allowed, agent)
    is Annotation.Woke -> localized(Str.chagent_ann_woke, agent) + " · " + viaText(a.via) // i18n-ok: a separator
    Annotation.InSummary -> localized(Str.chagent_ann_in_summary)
    Annotation.Queued -> nextSummary?.let { localized(Str.chagent_ann_queued_at, clockOf(it)) } ?: localized(Str.chagent_ann_queued)
    is Annotation.Sent -> localized(Str.chagent_ann_sent, agent, if (a.approved) localized(Str.chagent_how_approved) else localized(Str.chagent_how_own))
    Annotation.Sending -> localized(Str.chagent_ann_sending)
    is Annotation.Failed -> localized(Str.chagent_ann_failed, a.error.orEmpty())
    Annotation.Draft -> localized(Str.chagent_ann_draft, agent)
    Annotation.Dropped -> localized(Str.chagent_ann_dropped)
    Annotation.Withdrawn -> localized(Str.chagent_ann_withdrawn, agent)
    Annotation.Expired -> localized(Str.chagent_ann_expired)
}

/** What the owner's composer sends as, and how the room's Agent hears it. */
fun sendAsText(a0: ChannelAccount?, agent: String, triggerWord: String?): String {
    // An account with no address (a test connector) is named by its label.
    val a = a0?.let { if (it.address_masked.isBlank()) it.copy(address_masked = it.label) else it }
    val who = when {
        a == null -> localized(Str.chagent_cmp_as_you)
        a.how == "linked_number" && a.own_identity -> localized(Str.chagent_cmp_as_you_number, a.address_masked)
        a.how == "linked_number" -> localized(Str.chagent_cmp_as_account, a.label, a.address_masked)
        a.service == "email" -> localized(Str.chagent_cmp_as_mail, a.address_masked)
        a.how == "business_api" -> localized(Str.chagent_cmp_as_business, a.label)
        a.service == "slack" -> localized(Str.chagent_cmp_as_slack, a.label)
        else -> localized(Str.chagent_cmp_as_bot, a.address_masked)
    }
    return "$who. ${localized(Str.chagent_cmp_context, agent)} ${mentionHow(a, agent, triggerWord)}" // i18n-ok: sentences joined
}

/** How the room's Agent wakes, on this account. */
fun mentionHow(a: ChannelAccount?, agent: String, triggerWord: String?): String = when {
    a == null -> localized(Str.chagent_wakes_default)
    a.own_identity && a.service != "email" -> localized(Str.chagent_wakes_own, agent, triggerWord ?: "$agent,")
    a.how == "business_api" -> localized(Str.chagent_wakes_business)
    a.service == "whatsapp" -> localized(Str.chagent_wakes_whatsapp, a.label, agent)
    a.service == "telegram" -> localized(Str.chagent_wakes_telegram, a.address_masked)
    a.service == "slack" -> localized(Str.chagent_wakes_slack, agent)
    a.service == "email" -> localized(Str.chagent_wakes_email)
    else -> localized(Str.chagent_wakes_default)
}
