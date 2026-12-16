package dev.supermux.push

/**
 * #190: a notification's key names what it is about, the same on every device, so one seen anywhere comes off all of
 * them. The broker sets it on every push (`src/core/push/clear.ts` `notificationKey`): `chat:<sessionId>`,
 * `request:<requestId>`, `applet:<name>[:<route>]`, `channels:<key>`, `open:<route>`. A push from a broker that
 * predates it has none; [of] falls back to the chat it is about.
 */
object NotificationKeys {
    const val CHAT_PREFIX = "chat:"

    fun chat(sessionId: String): String = CHAT_PREFIX + sessionId

    /** The push's own key, else its chat's (an older broker), else null (a notice about nothing). */
    fun of(key: String?, sessionId: String?): String? =
        key?.takeIf { it.isNotEmpty() } ?: sessionId?.takeIf { it.isNotEmpty() }?.let(::chat)

    /** The session a `chat:` key is about, else null. */
    fun sessionOf(key: String?): String? =
        key?.takeIf { it.startsWith(CHAT_PREFIX) }?.removePrefix(CHAT_PREFIX)?.takeIf { it.isNotEmpty() }

    /**
     * A chat notification is stale once its chat is read up to the moment it is about ([at], the push's `ts`: for a
     * reply, the reply's own timestamp). ISO timestamps compare as strings (the broker always writes UTC `…Z`, as
     * [dev.supermux.session.isSessionUnread] relies on). A read map that is older than the notification (a phone that
     * has not had its snapshot yet) never makes it stale, so a fresh notification is never taken off by mistake.
     */
    fun isStale(key: String?, at: String?, lastRead: Map<String, String>): Boolean {
        val session = sessionOf(key) ?: return false
        if (at.isNullOrEmpty()) return false
        val read = lastRead[session] ?: return false
        return at <= read
    }
}
