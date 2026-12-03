// Debug-only: hosts real "Applet" widgets (the same RemoteViews a launcher shows) at exact sizes, side by side on a
// wallpaper, so widget layouts can be screenshot at every shape without dragging launcher resize handles. Needs
// `adb shell appwidget grantbind --package <this app>` once. Extras: "host" (default: the snapshot's active host),
// "applet" (an applet name), "sizes" ("172x84,172x172,…" in dp; default: the six phone shapes).
package dev.supermux.android.debug

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.widget.FrameLayout
import android.widget.TextView
import dev.supermux.android.applets.AppletWidgetReceiver
import dev.supermux.android.applets.setAppletWidget
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class WidgetPreviewActivity : Activity() {
    private lateinit var host: AppWidgetHost
    private val ids = ArrayList<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        host = NoPaddingHost(this, 4711)
        host.deleteHost()
        host.startListening()
        val mgr = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, AppletWidgetReceiver::class.java)
        val hostId = intent.getStringExtra("host") ?: runCatching { File(filesDir, "applet-widgets/active").readText().trim() }.getOrNull() ?: return
        val applet = intent.getStringExtra("applet") ?: "issues"
        val sizes = (intent.getStringExtra("sizes") ?: "172x84,172x172,356x84,356x172,172x356,356x356")
            .split(',').mapNotNull { s -> s.split('x').takeIf { it.size == 2 }?.let { (w, h) -> w.toFloat() to h.toFloat() } }
        val d = resources.displayMetrics.density
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val root = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                if (dark) intArrayOf(0xFF22302A.toInt(), 0xFF131C17.toInt(), 0xFF0A0F0C.toInt()) else intArrayOf(0xFFA7C4A0.toInt(), 0xFF4D6B55.toInt(), 0xFF263B30.toInt()),
            )
        }
        setContentView(root)
        // Shelf packing in dp, 12 apart.
        val screenW = resources.displayMetrics.widthPixels / d
        var x = 12f; var y = 40f; var shelf = 0f
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        for ((w, h) in sizes) {
            if (x + w > screenW - 4) { x = 12f; y += shelf + 22f; shelf = 0f }
            val id = host.allocateAppWidgetId()
            ids += id
            val opts = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w.toInt()); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w.toInt())
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h.toInt()); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h.toInt())
                if (Build.VERSION.SDK_INT >= 31) putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(SizeF(w, h)))
            }
            if (!mgr.bindAppWidgetIdIfAllowed(id, provider, opts)) {
                // i18n-ok: a debug-only hint for whoever drives the emulator
                root.addView(TextView(this).apply { text = "Run: adb shell appwidget grantbind --package $packageName" })
                return
            }
            mgr.updateAppWidgetOptions(id, opts)
            val view = host.createView(this, id, mgr.getAppWidgetInfo(id))
            // The host view takes the provider's default padding (8 dp a side) off the sizes it reports; a launcher
            // reports the widget's own size, so hand it 16 dp more.
            if (Build.VERSION.SDK_INT >= 31) view.updateAppWidgetSize(Bundle(), listOf(SizeF(w + 16, h + 16)))
            root.addView(view, FrameLayout.LayoutParams((w * d).toInt(), (h * d).toInt()).apply { leftMargin = (x * d).toInt(); topMargin = (y * d).toInt() })
            root.addView(
                TextView(this).apply { text = "${w.toInt()}×${h.toInt()}"; textSize = 10f; setTextColor(0xCCFFFFFF.toInt()) },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = (x * d).toInt(); topMargin = ((y + h + 2) * d).toInt() },
            )
            scope.launch { setAppletWidget(applicationContext, id, hostId, applet) }
            x += w + 12f
            shelf = maxOf(shelf, h)
        }
    }

    /**
     * The host view as Launcher3 makes it (NavigableAppWidgetHostView): no default padding, so the view is exactly the
     * size the widget is told. AppWidgetHostView puts its 8 dp a side back every time setAppWidget runs (also on a
     * provider update, after createView), so a setPadding(0) once wasn't enough: the preview drew the widget 16 dp
     * smaller than the size it laid out for, and cut its bottom line. A real launcher never did.
     */
    private class NoPaddingHost(context: android.content.Context, id: Int) : AppWidgetHost(context, id) {
        override fun onCreateView(context: android.content.Context, appWidgetId: Int, appWidget: android.appwidget.AppWidgetProviderInfo?): AppWidgetHostView =
            object : AppWidgetHostView(context) {
                override fun setAppWidget(appWidgetId: Int, info: android.appwidget.AppWidgetProviderInfo?) {
                    super.setAppWidget(appWidgetId, info)
                    setPadding(0, 0, 0, 0)
                }
            }
    }

    override fun onDestroy() {
        runCatching { host.stopListening(); host.deleteHost() }
        super.onDestroy()
    }
}
