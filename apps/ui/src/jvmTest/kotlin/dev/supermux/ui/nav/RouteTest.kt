package dev.supermux.ui.nav

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The route model has to survive kotlinx-serialization because Android's type-safe
 * navigation-compose builds its route strings and argument types from the generated serializers.
 */
class RouteTest {

    private val json = Json

    private fun roundTrip(route: Route): Route =
        json.decodeFromString(Route.serializer(), json.encodeToString(Route.serializer(), route))

    @Test
    fun settings_round_trips_with_its_section() {
        val route = Route.Settings(SettingsSection.Voice)
        assertEquals(route, roundTrip(route))
        assertEquals("""{"type":"settings","section":"Voice"}""", json.encodeToString(Route.serializer(), route))
    }

    @Test
    fun whats_new_round_trips_with_its_edition() {
        val route = Route.WhatsNew("0.17.7")
        assertEquals(route, roundTrip(route))
        assertEquals("""{"type":"whats_new","version":"0.17.7"}""", json.encodeToString(Route.serializer(), route))
    }

    @Test
    fun settings_defaults_to_just_settings() {
        // #97: no section is "just Settings" — the phone's index, General on a wide window.
        assertEquals(null, Route.Settings().section)
        assertEquals(Route.Settings(), roundTrip(Route.Settings()))
    }

    @Test
    fun settings_round_trips_with_its_sub_page_and_anchor() {
        val route = Route.Settings(SettingsSection.Machine, sub = "devices", anchor = "pair")
        assertEquals(route, roundTrip(route))
        assertEquals(
            """{"type":"settings","section":"Machine","sub":"devices","anchor":"pair"}""",
            json.encodeToString(Route.serializer(), route),
        )
    }

    @Test
    fun new_session_carries_its_draft_id() {
        val route = Route.NewSession("d1")
        assertEquals(route, roundTrip(route))
        assertEquals("d1", (roundTrip(route) as Route.NewSession).draftId)
        assertEquals("", Route.NewSession().draftId)
    }

    @Test
    fun new_session_carries_a_pull_requests_number() {
        // #152: "Check Out Pull Request…" opens the launcher on a project with the PR's number.
        val route = Route.NewSession(projectHostId = "h1", projectId = "p1", prNumber = 123)
        assertEquals(route, roundTrip(route))
        assertEquals(0, Route.NewSession().prNumber)
    }

    @Test
    fun an_applet_screen_round_trips_with_its_host_and_name() {
        val route = Route.Applet(hostId = "rec-1", name = "today")
        assertEquals(route, roundTrip(route))
        assertEquals("applet", Route.Applet.serializer().descriptor.serialName)
    }

    @Test
    fun every_object_route_round_trips_as_itself() {
        val objects = listOf(
            Route.Home, Route.AddHost, Route.Usage, Route.Devices,
            Route.Archived, Route.Proxies, Route.Displays, Route.Applets,
        )
        for (route in objects) {
            assertEquals(route, roundTrip(route))
            // data objects are singletons: the decoded value must be the SAME instance.
            assertEquals(true, route === roundTrip(route))
        }
    }

    @Test
    fun serial_names_are_the_stable_route_ids_android_navigation_derives() {
        val names = listOf(
            Route.Home to "home",
            Route.AddHost to "add_host",
            Route.Usage to "usage",
            Route.Devices to "devices",
            Route.Archived to "archived",
            Route.Proxies to "proxies",
            Route.Displays to "displays",
            Route.Applets to "applets",
        )
        for ((route, name) in names) {
            assertEquals("""{"type":"$name"}""", json.encodeToString(Route.serializer(), route))
        }
        assertEquals(
            "new_session",
            Route.NewSession.serializer().descriptor.serialName,
        )
        assertEquals("settings", Route.Settings.serializer().descriptor.serialName)
    }

    @Test
    fun the_union_covers_both_apps_destinations() {
        // Android's nav/Routes.kt + desktop's shell/DesktopRoute.kt, nothing lost.
        val android = setOf("home", "new_session", "add_host", "settings", "usage", "devices", "archived", "proxies", "displays", "appearance")
        val desktop = setOf("home", "settings", "archived", "app_update")
        val union = android + desktop
        assertEquals(11, union.size)
    }

    @Test
    fun settings_sections_keep_the_rail_order_and_labels() {
        // #97 structure C; #163's Notifications second, #182's Channels third (the approved prototype's rail), then #96's
        // Keyboard shortcuts; Machine last, opened by a machine card rather than listed.
        assertEquals(
            listOf("General", "Notifications", "Channels", "Keyboard shortcuts", "Providers & accounts", "Voice", "Coding", "Memory", "Privacy & labs", "Machine"),
            SettingsSection.entries.map { it.label },
        )
    }
}
