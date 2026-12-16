// #189: applet notices on a Mac through the system's notification centre (UNUserNotificationCenter), over JNA like the
// Now Playing bridge (MacAudioNowPlaying): a click opens the applet and its buttons are a category's actions, which AWT's
// toast can't do. Blocks can't be made from JNA, so the one block the centre needs from us (authorization's answer) is
// a global block literal laid out by hand, and the blocks it hands us are called through their invoke pointer.
//
// Only in the packaged app: the centre needs a bundle (a plain `java` run has none, and the call would throw an
// Objective-C exception that ends the process), so a dev run, or a refused permission, keeps the tray toast.
package dev.supermux.desktop.notify

import com.sun.jna.Callback
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.util.UUID
import java.util.concurrent.Executors
import javax.swing.SwingUtilities

internal object MacNoticeCenter {
    /** True once the centre is set up and the person allowed notifications. */
    @Volatile var ready = false
        private set

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "mac-notices").apply { isDaemon = true } }
    private val handlers = java.util.concurrent.ConcurrentHashMap<String, (Int?) -> Unit>()

    private const val CATEGORY_PREFIX = "supermux.applet."
    private const val DEFAULT_ACTION = "com.apple.UNNotificationDefaultActionIdentifier"
    private const val AUTH_ALERT_SOUND = 4L or 2L
    private const val PRESENT_BANNER_LIST_SOUND = 16L or 8L or 2L
    private const val ACTION_FOREGROUND = 4L

    private val objc by lazy { NativeLibrary.getInstance("objc") }
    private val getClass by lazy { objc.getFunction("objc_getClass") }
    private val registerName by lazy { objc.getFunction("sel_registerName") }
    private val msgSend by lazy { objc.getFunction("objc_msgSend") }
    private val poolPush by lazy { objc.getFunction("objc_autoreleasePoolPush") }
    private val poolPop by lazy { objc.getFunction("objc_autoreleasePoolPop") }

    /** `- (void)…:(UNUserNotificationCenter *)c …:(id)x withCompletionHandler:(void (^)(…))handler`. */
    interface Imp : Callback {
        fun invoke(self: Pointer?, cmd: Pointer?, center: Pointer?, item: Pointer?, handler: Pointer?)
    }

    /** Authorization's answer: `void (^)(BOOL granted, NSError *error)`, as the block's invoke function. */
    interface AuthInvoke : Callback {
        fun invoke(block: Pointer?, granted: Byte, error: Pointer?)
    }

    // Held for the process: the runtime calls them as long as the class and the block live.
    private val didReceive = object : Imp {
        override fun invoke(self: Pointer?, cmd: Pointer?, center: Pointer?, item: Pointer?, handler: Pointer?) {
            runCatching {
                val response = item ?: return@runCatching
                val action = str(send(response, "actionIdentifier"))
                val request = send(send(response, "notification") ?: return@runCatching, "request") ?: return@runCatching
                val id = str(send(request, "identifier")) ?: return@runCatching
                val onAction = handlers[id] ?: return@runCatching
                val button = when {
                    action == DEFAULT_ACTION -> null
                    action?.startsWith("b") == true -> action.drop(1).toIntOrNull() ?: return@runCatching
                    else -> return@runCatching // dismissed
                }
                handlers.remove(id)
                SwingUtilities.invokeLater { runCatching { onAction(button) } }
            }
            handler?.let { callBlock(it) }
        }
    }

    // Shown while supermux is in front too, as on the phones.
    private val willPresent = object : Imp {
        override fun invoke(self: Pointer?, cmd: Pointer?, center: Pointer?, item: Pointer?, handler: Pointer?) {
            handler?.let { callBlock(it, PRESENT_BANNER_LIST_SOUND) }
        }
    }

    private val authAnswer = object : AuthInvoke {
        override fun invoke(block: Pointer?, granted: Byte, error: Pointer?) {
            ready = granted.toInt() != 0
            println("[notify] macOS notifications ${if (ready) "allowed" else "not allowed"}") // i18n-ok: a log line
        }
    }

    /** A global block literal for [authAnswer]: {isa, flags, reserved, invoke, descriptor} and its {reserved, size}. */
    private val authBlock: Memory by lazy {
        val descriptor = Memory(16).apply { setLong(0, 0); setLong(8, 32) }
        Memory(32).apply {
            setPointer(0, NativeLibrary.getInstance("System").getGlobalVariableAddress("_NSConcreteGlobalBlock"))
            setInt(8, 1 shl 28) // BLOCK_IS_GLOBAL
            setInt(12, 0)
            setPointer(16, com.sun.jna.CallbackReference.getFunctionPointer(authAnswer))
            setPointer(24, descriptor)
            keep += descriptor
        }
    }
    private val keep = mutableListOf<Any>()

    private val center: Pointer by lazy {
        NativeLibrary.getInstance("UserNotifications")
        send(cls("UNUserNotificationCenter"), "currentNotificationCenter") ?: error("no notification centre")
    }

    /**
     * Sets the centre up and asks for permission (once per install, by the system). Call early: a click on a notification
     * that launched the app is delivered to the delegate set here. False where it can't be used.
     */
    fun start(): Boolean = runCatching {
        if (!dev.supermux.desktop.platform.isMacOs()) return false
        pooled {
            val bundle = send(cls("NSBundle"), "mainBundle") ?: return@pooled false
            val bundleId = str(send(bundle, "bundleIdentifier"))
            val path = str(send(bundle, "bundlePath")).orEmpty()
            if (bundleId.isNullOrBlank() || !path.endsWith(".app")) return@pooled false
            val delegateClass = getClass.invokePointer(arrayOf("SupermuxNoticeDelegate")) ?: run {
                val made = objc.getFunction("objc_allocateClassPair").invokePointer(arrayOf(cls("NSObject"), "SupermuxNoticeDelegate", 0L))
                    ?: error("couldn't make the delegate class")
                val addMethod = objc.getFunction("class_addMethod")
                addMethod.invokeInt(arrayOf(made, sel("userNotificationCenter:didReceiveNotificationResponse:withCompletionHandler:"), didReceive, "v@:@@@?"))
                addMethod.invokeInt(arrayOf(made, sel("userNotificationCenter:willPresentNotification:withCompletionHandler:"), willPresent, "v@:@@@?"))
                objc.getFunction("objc_registerClassPair").invokeVoid(arrayOf(made))
                made
            }
            val delegate = send(send(delegateClass, "alloc") ?: error("alloc"), "init") ?: error("init")
            keep += delegate
            sendVoid(center, "setDelegate:", delegate)
            sendVoid(center, "requestAuthorizationWithOptions:completionHandler:", AUTH_ALERT_SOUND, authBlock)
            true
        }
    }.onFailure { println("[notify] macOS notification centre unavailable: ${it.message}") }.getOrDefault(false) // i18n-ok: a log line

    // Categories made so far, by id; every one is registered again with each new one (setNotificationCategories
    // replaces the whole set). A handful at most: one per set of button titles.
    private val categories = LinkedHashMap<String, Pointer>()

    fun show(title: String, text: String, buttons: List<NoticeButton>, onAction: (Int?) -> Unit) {
        worker.execute {
            runCatching {
                val id = UUID.randomUUID().toString()
                handlers[id] = onAction
                pooled {
                    val category = if (buttons.isEmpty()) null else category(buttons)
                    // A new category needs a moment before a notification can use it.
                    if (category?.second == true) Thread.sleep(300)
                    val content = send(send(cls("UNMutableNotificationContent"), "alloc") ?: error("alloc"), "init") ?: error("init")
                    sendVoid(content, "setTitle:", nsString(title))
                    sendVoid(content, "setBody:", nsString(text))
                    send(cls("UNNotificationSound"), "defaultSound")?.let { sendVoid(content, "setSound:", it) }
                    category?.let { sendVoid(content, "setCategoryIdentifier:", nsString(it.first)) }
                    val request = send(cls("UNNotificationRequest"), "requestWithIdentifier:content:trigger:", nsString(id), content, null)
                        ?: error("no request")
                    sendVoid(center, "addNotificationRequest:withCompletionHandler:", request, null)
                    sendVoid(content, "release")
                }
            }.onFailure { println("[notify] macOS notification failed: ${it.message}") } // i18n-ok: a log line
        }
    }

    /** The category for [buttons]'s titles and kinds, and whether it was just registered. */
    private fun category(buttons: List<NoticeButton>): Pair<String, Boolean> {
        val id = CATEGORY_PREFIX + buttons.joinToString("\u0001") { "${it.title}\u0002${it.opensApp}" }.hashCode().toUInt().toString(16)
        if (id in categories) return id to false
        val actions = send(cls("NSMutableArray"), "array") ?: error("array")
        buttons.forEachIndexed { i, b ->
            val a = send(cls("UNNotificationAction"), "actionWithIdentifier:title:options:", nsString("b$i"), nsString(b.title), if (b.opensApp) ACTION_FOREGROUND else 0L)
            sendVoid(actions, "addObject:", a)
        }
        val empty = send(cls("NSArray"), "array")
        val cat = send(cls("UNNotificationCategory"), "categoryWithIdentifier:actions:intentIdentifiers:options:", nsString(id), actions, empty, 0L)
            ?: error("no category")
        send(cat, "retain")
        if (categories.size >= 12) categories.remove(categories.keys.first())?.let { sendVoid(it, "release") }
        categories[id] = cat
        val all = send(cls("NSMutableSet"), "set") ?: error("set")
        for (c in categories.values) sendVoid(all, "addObject:", c)
        sendVoid(center, "setNotificationCategories:", all)
        return id to true
    }

    /** Calls an Objective-C block (a completion handler handed to us) with [args]. */
    private fun callBlock(block: Pointer, vararg args: Any?) {
        Function.getFunction(block.getPointer(16)).invokeVoid(arrayOf(block, *args))
    }

    private fun cls(name: String): Pointer = getClass.invokePointer(arrayOf(name)) ?: error("No class $name")
    private fun sel(name: String): Pointer = registerName.invokePointer(arrayOf(name))
    private fun send(receiver: Pointer, selector: String, vararg args: Any?): Pointer? = msgSend.invokePointer(arrayOf(receiver, sel(selector), *args))
    private fun sendVoid(receiver: Pointer, selector: String, vararg args: Any?) { msgSend.invokeVoid(arrayOf(receiver, sel(selector), *args)) }
    private fun str(ns: Pointer?): String? = ns?.let { send(it, "UTF8String") }?.getString(0, "UTF-8")

    private fun nsString(text: String): Pointer {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val c = Memory(bytes.size + 1L).apply { write(0, bytes, 0, bytes.size); setByte(bytes.size.toLong(), 0) }
        return send(cls("NSString"), "stringWithUTF8String:", c) ?: error("Couldn't make a string")
    }

    private fun <T> pooled(block: () -> T): T {
        val pool = poolPush.invokePointer(emptyArray<Any>())
        try { return block() } finally { poolPop.invokeVoid(arrayOf(pool)) }
    }
}

/** macOS: the notification centre once allowed, else the tray toast. */
internal class MacToaster(private val fallback: AppletToaster) : AppletToaster {
    override fun show(title: String, text: String, buttons: List<NoticeButton>, onAction: (Int?) -> Unit) {
        if (MacNoticeCenter.ready) MacNoticeCenter.show(title, text, buttons, onAction) else fallback.show(title, text, buttons, onAction)
    }
}
