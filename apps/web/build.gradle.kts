import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.serialization)
}

// The browser host of the shared Compose app. Thin by design, like apps/ios: entry point,
// WebPlatform + browser actuals, and the packaging that puts the bundle where the broker serves it.
kotlin {
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            commonWebpackConfig {
                outputFileName = "app.js"
            }
            // Browser-only tests (URL sync, localStorage stores, the cookie bootstrap) run in
            // headless Chrome through Karma. CHROME_BIN must point at a WasmGC-capable Chrome;
            // this host has /usr/bin/google-chrome. `:shared`/`:ui` keep their wasm test task off.
            testTask {
                useKarma { useChromeHeadless() }
            }
            // Karma serves the engine `.wasm` as `application/wasm` — see
            // web/karma.config.d/terminal-wasm.js, which is why the streaming compile the broker
            // serves is the one the tests take too.
        }
        // No `applyBinaryen()` here on purpose: on KGP 2.3.x calling it is a hard ERROR
        // ("Binaryen is enabled by default. This call is redundant. Scheduled for removal in
        // Kotlin 2.3."). wasm-opt already runs over the production binary.
        binaries.executable()
    }

    sourceSets {
        wasmJsMain {
            // `js("…")`, external declarations and JsAny are all still behind this opt-in in 2.3.
            languageSettings.optIn("kotlin.js.ExperimentalWasmJsInterop")
            dependencies {
                implementation(project(":ui"))
                implementation(project(":shared"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.ui)
                implementation(libs.coroutines.core)
                implementation(libs.serialization.json)
                // kotlinx.browser / org.w3c — no longer in the wasm stdlib.
                implementation(libs.kotlinx.browser)
            }
        }
        wasmJsTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.coroutines.test)
                // MockEngine: the browser-side bootstrap tests drive BrokerApi without a broker.
                implementation(libs.ktor.client.mock)
            }
        }
    }
}

// ── wasm-opt: two size flags on top of KGP's own list (#142) ─────────────────────────────────
// `--generate-global-effects` lets binaryen learn which functions have no side effects BEFORE the
// -O3/--gufa passes, so more calls fold away; `--minimize-rec-groups` regroups the GC types at the
// end. Measured in CI on the shipped bundle (probe run 43531091146, sweep in tools/size-probe-142):
// app wasm gzip 5,529,689 -> 5,469,716 bytes (-59 KB). -Oz, --converge and --unsubtyping each gave
// <= 4 KB, an -Os pipeline was 40 KB WORSE. `binaryenArgs` is KGP's own single-module list (deprecated
// for removal in Kotlin 2.5, where this moves to `binaryenArguments`); the check stops the build if a
// KGP upgrade changes that list, because the flags' positions were measured against 2.4.10's.
fun withSizeFlags(kgp: List<String>): MutableList<String> {
    val i = kgp.indexOf("--type-ssa")
    check(i >= 0 && "--closed-world" in kgp && kgp.last() == "-Oz" && "--generate-global-effects" !in kgp) {
        "KGP's wasm-opt arguments changed ($kgp): re-measure #142's --generate-global-effects / --minimize-rec-groups"
    }
    return (kgp.take(i) + "--generate-global-effects" + kgp.drop(i) + "--minimize-rec-groups").toMutableList()
}
tasks.withType<org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenExec>().configureEach {
    @Suppress("DEPRECATION")
    binaryenArgs = withSizeFlags(binaryenArgs)
}

// ── The terminal engine's browser assets ────────────────────────────────────────────────────
//
// MEASURED (terminal-core/consumer-smoke, 2026-09-22) and hit here for real in Plan 4 Task 4: the
// Kotlin/Wasm toolchain does NOT copy a DEPENDENCY klib's resources next to the consumer's
// compiled module, so webpack fails the whole bundle with
//   Module not found: Error: Can't resolve './terminal-loader.mjs'
// — and it fails even though nothing in the app has run yet, because `@file:JsModule` is resolved
// at BUNDLE time. Every browser host of terminal-core therefore re-exports the two files the
// package ships inside its klib as its own wasmJs resources; `:terminal-sample` does the same, and
// this is the line that made `:web` a browser host of it.
//
// It is also what makes the DEFAULT wasm URL correct. Once `supermux-terminal.wasm` sits beside
// the loader, webpack recognises the loader's `new URL("./supermux-terminal.wasm",
// import.meta.url)` and emits the binary as an asset, `stageForBroker` content-hashes it into
// `assets/` with everything else and rewrites the reference — so no host has to pass
// `wasmAssetUrl`, and there is no second place for the hash to go stale.
//
// The bytes come from `:terminal-core:stageWasmResources`, the task that verifies
// `build/wasm/supermux-terminal.wasm` against its manifest (sha256 + size + ABI) before staging.
val terminalCoreWasmResources: File =
    project(":terminal-core").projectDir.resolve("build/gradle/generated/wasmResources")

val stageTerminalWasmAssets by tasks.registering(Copy::class) {
    description = "Re-export terminal-loader.mjs + supermux-terminal.wasm as this app's wasmJs resources."
    dependsOn(":terminal-core:stageWasmResources")
    from(terminalCoreWasmResources)
    into(layout.buildDirectory.dir("generated/terminalWasmAssets"))
}
kotlin.sourceSets.getByName("wasmJsMain").resources.srcDir(stageTerminalWasmAssets)
kotlin.sourceSets.getByName("wasmJsTest").resources.srcDir(stageTerminalWasmAssets)

// ── The native editor's syntax module (M5) ───────────────────────────────────────────────────
//
// Same reason as the terminal's pair above (editor-syntax/native/README.md, "Serving it"): the
// Kotlin/Wasm toolchain does not copy `:editor-syntax`'s klib resources next to this module, so the
// loader and its verified wasm are re-exported as this app's own resources. webpack then emits the
// wasm from the loader's `new URL("./supermux-syntax.wasm", import.meta.url)` and `stageForBroker`
// hashes it into `assets/` like every other binary.
//
// The code-only grammars' tables (29 `.sesz` blobs, 5.4 MB) are fetched BY NAME, so they cannot be
// content-hashed one by one. They are NOT resources (the dist root would hold them under a stable
// path with a no-cache rule): `stageForBroker` copies them straight from `:editor-syntax:stageTables`
// into `assets/editor-syntax/tables/<digest>/`, where the directory changes with the grammar
// versions and the `/assets/` immutable rule is safe. `generateSyntaxAssetsKotlin` writes the same
// directory into the app ([SYNTAX_TABLES_DIR]) for `WasmBackend.load(tablesUrl = …)`.
val syntaxProject = project(":editor-syntax")
val syntaxWasmResources: File = syntaxProject.layout.buildDirectory.dir("generated/wasmResources").get().asFile
val syntaxTablesDir: File = syntaxProject.layout.buildDirectory.dir("generated/tables/editor-syntax/tables").get().asFile

val syntaxWasmAssetsDir = layout.buildDirectory.dir("generated/syntaxWasmAssets")
val stageSyntaxWasmAssets by tasks.registering(Copy::class) {
    description = "Re-export syntax-loader.mjs + supermux-syntax.wasm as this app's wasmJs resources."
    dependsOn(":editor-syntax:stageWasmResources")
    from(syntaxWasmResources)
    from(syntaxProject.file("src/wasmJsMain/resources/syntax-loader.mjs"))
    into(syntaxWasmAssetsDir)
    // A host without the Mac-built module (Linux dev, the CI lanes, the Docker build) still gets a
    // bundle: webpack only has to RESOLVE the loader's `new URL("./supermux-syntax.wasm", …)`, so an
    // empty placeholder stands in; `WasmBackend.load` then fails to compile it and every editor
    // opens files as plain text. `stageForBroker` refuses the placeholder for a release
    // (SUPERMUX_REQUIRE_EDITOR_SYNTAX=1 / -Peditor.requireSyntax=true).
    doLast {
        val wasm = syntaxWasmAssetsDir.get().asFile.resolve("supermux-syntax.wasm")
        if (!wasm.isFile) {
            logger.warn("web: no supermux-syntax.wasm (apps/editor-syntax/native/wasm/build.sh): staging an empty placeholder, the editor will show plain text")
            wasm.writeBytes(ByteArray(0))
        }
    }
}
kotlin.sourceSets.getByName("wasmJsMain").resources.srcDir(stageSyntaxWasmAssets)
kotlin.sourceSets.getByName("wasmJsTest").resources.srcDir(stageSyntaxWasmAssets)

/** The tables' digest: every blob's name and bytes, in name order (the directory changes with any of them). */
fun syntaxTablesDigest(dir: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    dir.listFiles().orEmpty().filter { it.isFile && it.extension == "sesz" }.sortedBy { it.name }.forEach { f ->
        md.update(f.name.toByteArray())
        md.update(0)
        md.update(f.readBytes())
    }
    return md.digest().joinToString("") { "%02x".format(it) }.take(16)
}

val syntaxAssetsKotlinDir = layout.buildDirectory.dir("generated/syntaxAssetsKotlin")
val generateSyntaxAssetsKotlin by tasks.registering {
    description = "Write the grammar tables' served directory (assets/editor-syntax/tables/<digest>/) into the app."
    dependsOn(":editor-syntax:stageTables")
    inputs.dir(syntaxTablesDir).optional()
    outputs.dir(syntaxAssetsKotlinDir)
    doLast {
        val out = syntaxAssetsKotlinDir.get().asFile.resolve("dev/supermux/web/editor").apply { deleteRecursively(); mkdirs() }
        val digest = syntaxTablesDigest(syntaxTablesDir)
        out.resolve("SyntaxAssets.kt").writeText(
            """
            |// Generated by :web:generateSyntaxAssetsKotlin from :editor-syntax:stageTables. Do not edit.
            |package dev.supermux.web.editor
            |
            |/** Where `stageForBroker` puts the code-only grammars' tables (relative to the page). */
            |internal const val SYNTAX_TABLES_DIR: String = "assets/editor-syntax/tables/$digest/"
            |""".trimMargin(),
        )
    }
}
kotlin.sourceSets.getByName("wasmJsMain").kotlin.srcDir(generateSyntaxAssetsKotlin)

// The web app's own version, for General ▸ App version (#97): the release passes the tag (-PsupermuxVersion), as it
// does for desktop; a local build is "dev".
val supermuxVersion = (findProperty("supermuxVersion") as String?)?.takeIf { it.isNotBlank() } ?: "dev"
val appVersionKotlinDir = layout.buildDirectory.dir("generated/appVersion")
val generateAppVersion by tasks.registering {
    val version = supermuxVersion
    inputs.property("version", version)
    outputs.dir(appVersionKotlinDir)
    doLast {
        val file = appVersionKotlinDir.get().asFile.resolve("dev/supermux/web/AppVersion.kt")
        file.parentFile.mkdirs()
        file.writeText(
            "package dev.supermux.web\n\n" +
                "/** Generated by :web:generateAppVersion from -PsupermuxVersion. */\n" +
                "internal const val WEB_APP_VERSION = \"$version\"\n",
        )
    }
}
kotlin.sourceSets.getByName("wasmJsMain").kotlin.srcDir(generateAppVersion)

// `supermux-terminal.wasm` reaches the distribution TWICE, and that is the design working, not a
// mistake: once as the wasmJs resource above (which is what lets webpack RESOLVE the loader's
// `new URL(...)` at bundle time) and once as the asset webpack EMITS from that same URL. Same
// file, same bytes, two producers — so the distribution copy has to be told that a duplicate is
// expected instead of failing the build with "no duplicate handling strategy has been set".
// EXCLUDE rather than INCLUDE: with identical bytes either is correct, and keeping the first
// makes the outcome independent of the order the copy happens to visit its sources in.
tasks.named<Sync>("wasmJsBrowserDistribution") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// The same two environment facts `:terminal-core` and `:terminal-sample` need, now that `:web`'s
// bundle carries the engine and its browser tests load a `.wasm` too. Without CHROME_BIN the task
// fails on a host that has Chrome under a name Karma does not guess; with a D-Bus session bus,
// headless Chrome can stall every http(s) navigation on a headless host (file: URLs still load),
// which hangs Karma's capture.
tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>().configureEach {
    if (System.getenv("CHROME_BIN") == null && File("/usr/bin/google-chrome").canExecute()) {
        environment("CHROME_BIN", "/usr/bin/google-chrome")
    }
    environment("DBUS_SESSION_BUS_ADDRESS", "disabled:")
}

// ── Staging for the broker ──────────────────────────────────────────────────────────────────
//
// The broker serves src/channels/web/static disk-first with `/assets/*` immutable and everything
// else no-cache (src/channels/web/static-serve.ts). So: every .js/.wasm goes under assets/ with a
// content hash in its name and every reference to it is rewritten; index.html stays at the root.

val brokerStaticDir: File = rootProject.projectDir.resolve("../src/channels/web/static")
val distDir = layout.buildDirectory.dir("dist/wasmJs/productionExecutable")

// Ceiling on the gzipped download (spec §8): the wasm/js/mjs files directly under assets/ — which
// is what the guard below actually sums, top level only, so fonts and composeResources are outside
// it.
//
// RE-MEASURED 2026-09-23, after the Ghostty terminal replaced xterm.js (numbers from this task's
// own `stageForBroker` run, which prints the same total it checks):
//
//     skiko.wasm                3.18 MiB   the immovable floor
//     supermux-apps-web.wasm    3.00 MiB   all of `:ui` + `:shared` (was 2.58)
//     supermux-terminal.wasm    0.27 MiB   the engine, in place of ~0.10 MiB of xterm.js
//     app.js                    0.12 MiB   the webpack loader (was 0.20)
//     terminal-loader.mjs      ~0.00 MiB
//     ------------------------------------
//     total                     6.57 MiB   (6724 KiB)
//
// So the headroom under the 8 MiB ceiling is 1.43 MiB, not the ~2 MiB the previous note claimed:
// the cutover cost ~0.6 MiB net, most of it in the app wasm rather than in the engine module. It
// remains a bloat catch, NOT a target to grow into — one more feature the size of this one would
// put the ceiling in reach.
//
// AND IT DID. RE-MEASURED 2026-09-28 for v0.12.0-alpha.3, after the native editor cutover
// (CodeMirror and its web views out, `:editor-*` in), `gzip -9` of webpack's own output:
//
//     skiko.wasm                3.18 MiB   unchanged
//     supermux-apps-web.wasm    4.44 MiB   was 3.00: the native editor's Kotlin, all of it here
//     supermux-terminal.wasm    0.27 MiB   unchanged
//     app.js                    0.12 MiB   unchanged (pako included)
//     ------------------------------------
//     total                     8.02 MiB   (8210 KiB; stageForBroker counted 8204 KiB)
//
// 12 KiB over 8 MiB, every lane that stages the web client red. The ceiling moved to 8.5 MiB,
// ~0.48 MiB of headroom. The next thing to win back is the app wasm, not this number again:
// the cutover added ~1.4 MiB gzipped to it.
//
// NEITHER ARE THE FONTS, and that is now worth a number rather than a clause. `assets.listFiles()`
// below is top level only, so everything under `assets/composeResources/` is outside this ceiling
// by construction:
//
//     geist * 6 (`:ui`, the app's type scale)        810 KB raw   369 KiB gzip
//     jetbrains_mono * 3 (`:terminal-compose`)       829 KB raw   382 KiB gzip   ← added 2026-09-24
//     -------------------------------------------------------------------------
//     fonts, first load                            1 638 KB raw   751 KiB gzip
//
// The terminal's three faces are NEW (the surface used to ask the platform for
// `FontFamily.Monospace`, which resolves to nothing in the browser — see
// `terminal-compose/TerminalFont.kt`). They are fetched when a terminal first mounts, not with the
// shell, and then served `immutable` like every other hashed asset. They add NOTHING to the sum
// this guard checks; the figures above are measured on the files themselves (`gzip -9`), so the
// headroom under the 8 MiB ceiling is still the 1.43 MiB measured on 2026-09-23 plus whatever the
// Kotlin of that change costs in the app wasm — re-read the `stageForBroker:` line of the next
// staged build for the exact total.
//
// AND AGAIN, 2026-11-01, for v0.17.0: CI's `stageForBroker` counted 8739 KiB, 35 KiB over 8.5 MiB,
// after the Agents / inbox / council / streaming-voice work (~535 KiB gzipped since 2026-09-28,
// nearly all of it app wasm). The ceiling moved to 9 MiB so the release could ship; winning back
// the app wasm is still the real fix and is now owed, not optional.
// AND 2026-11-10 (#105, Tally): 9229 KiB, 13 KiB over 9 MiB. The Browser tab: webview-compose's iframe engine, which
// the web client needs because its Browser tabs are synced and shown. Raised to 9344 KiB.
// 2026-11-12 (#90, Tally): What's new Kotlin; dev was 10 KiB under; app wasm shrink owed. CI counted 9354 KiB for
// #90 car 1. Raised by the minimum, to 9376 KiB: the edition pages themselves are composeResources, outside this sum.
// 2026-11-13 (v0.18.0, Tally): the seven release cars together crossed by <1 KiB; #123's numbered-key catalog (the next
// car after the release) wins back the per-key accessor cost and must bring the bundle to 9376 KiB or less.
// 2026-11-13 (#135, Tally/Ahmet): Recently closed ~7–8 KiB of code; web shrink is card #142.
// 2026-11-14 (#142/#123/#144, Tally/Ahmet): LOWERED. #142's cuts (Compose source info + trace markers off, wasm-opt
// --generate-global-effects --minimize-rec-groups) took dev 9389 → 9052 KiB; #123 cars 4–6 → 9030; #144 + #146 → 9064
// (train4 43624150506). Ceiling = 9064 + 8 KiB. From here a feature that grows the bundle raises it by its measured size.
// 2026-11-15 (#151 instant open, Tally): +2 KiB, the optimistic open tipped it over by <1 KiB (dev 9071); web shrink is card #142.
// 2026-11-15 (#143 sidebar "Needs you", Tally/Ahmet): +2 KiB, measured 9075 KiB on dev ad0a2b707 (train10 43684753882).
// 2026-11-15 (#152 launcher C1–C3, Tally): +50 KiB, measured 9125 KiB on train6 43741960086: the Local / Worktree row,
// the three-tab branch picker with its Pull request tab, the line under it and the inline cards (session/LauncherWork*.kt),
// and their strings in both catalogs. The prefix setting and C4 get their own measured raises.
// 2026-11-15 (#152 prefix setting + C4, Tally): +4 KiB, measured 9129 KiB on train6 43750478449: Settings › Chat
// worktrees' branch prefix, the chat header's PR chip, the launcher opened on a PR, the sidebar's live branch (~260 lines,
// 3 DTOs, 14 strings × 2).
// 2026-11-15 (#152 spacing, Tally/Ahmet): +1 KiB, measured 9130 KiB on train6 43753321986: the launcher row's spacing
// as the prototype's (the row's own layout under the composer, the summary's 16 dp icon column).
// 2026-11-16 (#146 account-wide advice, Tally): +1 KiB, measured 9131 KiB (over by <1 KiB) on train9 43774096668: the
// sidebar row's amber compact-advice dot (WorkspaceStatusMark) and its string in both catalogs.
// 2026-11-16 (#117 applets, Tally): +5 KiB, measured 9135 KiB on run 43789955301: the applet DTOs and broker calls
// (list, info, jobs, secrets, settings, data, pins, installs, widget summary, applets_changed) and ~140 strings × 2.
// The applet SCREENS are not in it: web hides applets until #114, and they're reached only through LocalAppletScreens,
// which only the native hosts provide, so dead-code elimination drops them (that took 9191 → 9135 KiB).
// 2026-11-16 (#72 Source Control, Tally/Ahmet): +94 KiB over #146's 9132, measured on car A 0fbbd5b84, run
// 43794726113 (9225 KiB against dev's 9131): VS Code's Source Control pane (~2,000 lines of Compose: groups, commit
// box, conflicts, Graph, publish picks, the pull request section), ~300 strings in each catalog, its API. No new
// library or icon set. The waste check before raising it removed #72's dead code (the include box, the composer git
// sign, DiffView's stage plumbing). CI re-measures it on dev a204a08de.
// 2026-11-16 (train13, Muxie): #146 + #117 + #72 car A together measured 9235 KiB on train13 43811939722 (9236: 9235.x rounds over 9235).
// 2026-11-16 (#117 applets fixes, Muxie): +1 KiB for 2 strings × 2 (measured 9136 on its own base, +1 over 9135).
// 2026-11-16 (#157 downloads, pickers and permissions, Tally): +5 KiB on top, measured +5 over dev on 43790522735
// (9136 against 9131): a page's downloads in the downloads list, its permission strip, Settings' site permissions,
// the load-failure page (~520 lines of code, 1 DTO, ~40 strings × 2). Muxie re-measures it on the landing train.
// 2026-11-16 (#157 landing, Muxie): +5 KiB for #157 on top of 9237 (measured 9240 KiB on train12 43830596937).
// 2026-11-16 (#117 iOS model + offline cache, Muxie): +1 KiB ("Open in new window" × 2, cached applets), measured 9241 KiB on train14 43836099208.
// 2026-11-17 (#117 preload + visible, Muxie): +1 KiB, measured 9242.x KiB on train13 43978603632 after the preload moved behind the native-only slot (it was 9247).
// 2026-11-22 (#163 notification settings, Muxie): +17 KiB, measured 9259 KiB on train14 45044995001 after its waste check (the applet icon pipeline moved off web): the Settings › Notifications page, its menus, en+tr strings, the prefs model.
// 2026-11-26 (#165 applet deep links, Muxie): +2 KiB, measured 9260.x KiB on train13 45850952628: AppletPage open-at-an-item helpers (appletAt, AppletDeepLinks, percent encode/decode) in ui commonMain.
// 2026-11-28 (#169 import sessions, Import Existing Sessions): +12 KiB, measured 9273 KiB on CI-only run 46180111393 (all UI
// journeys pass): Settings › Providers › Import sessions (the page, its agent switch, folder groups and checkboxes), the
// importable/import DTOs and their serializers, the wizard's and the launcher's entry links, ~25 strings × 2. Waste check:
// all of it is UI the web shows; nothing native-only.
// 2026-12-02 (#182 + #183 Channels, Channels App Agent Side; Tally approved): +176 KiB, measured 9449 KiB on CI-only run
// 46790724268 (mux/channels-app-agent-side on mux/channels): #182 alone measured 9362 KiB on mux/channels (run
// 46785055500), #183 adds 87 KiB. Settings ▸ Channels (accounts, rooms, the add flow, webhooks, requests) and the Agent
// side (room cards in an Agent's chat, Agent details, the room view in four service skins, the owner's composer with
// templates), their DTOs and broker calls, ~400 strings × 2. Waste check: the fake repositories and the prototype's seed
// data are test-only and dropped; everything else is UI the web shows.
// 2026-12-02 (#183 e2e fixes, Channels App Agent Side): +1 KiB, measured 9450.x KiB on mux/channels c2b9b07d3 (run
// 46801898686): the room draws a waiting draft in place, an approved draft's label, a nameless account's sender line.
// Waste check: all three are UI the web shows.
// 2026-12-02 (#182 real service marks, used by #183 too): +3 KiB, measured 9453 KiB on run 46859118675: the shared
// BrandMarks.kt (WhatsApp, Telegram, Gmail and Discord logos as filled paths, Simple Icons CC0). Waste check: the
// Agent side's own hand-drawn marks (ServiceMarks) were deleted in the same change; one icon set remains.
// 2026-12-02 train18 (Channels batch = dev + #182/#183 + the WhatsApp sidecar branches): +1 KiB, measured 9455 KiB on
// run 46864200099 once merged with dev (the branch alone measured 9453). No new feature weight; the merge sums both.
// 2026-12-02 (decision A, Channels App Agent Side): +1 KiB, measured 9456.x KiB on run 46878681904: a request with no
// Agent opens Settings ▸ Channels at its picker (ChannelsUi.openRequest). Waste check: web-visible UI, a few lines.
// 2026-12-02 (decision A, Channels Settings UI #182): +2 KiB, measured 9458 KiB on run 46885508166 with both halves in:
// Settings' Agent picker for a request no Agent has (AgentPickSheet, the request:<id> place) and the push "open" route
// (pushOpenPlace + the web tab's navigate hook). Waste check: all of it runs on the web (the web picks Agents and takes
// notification taps); no native-only code reaches the bundle.
// 2026-12-03 (#190 Notification Sync): +2 KiB, measured 9459.x KiB on run 47125103603 (mux/notification-sync-190):
// an open tab closes notifications seen on another device and the ones its chats were read past (NotificationSyncEffect,
// WebPushRegistrar.clearKeys/reconcile with one getNotifications() pass in JS, the notifications_cleared frame). Waste
// check: all of it runs on the web; nothing native-only reaches the bundle. Measured + 1 from the rounded-up figure.
// 2026-12-04 (#191 Agents use the Browser): +12 KiB, measured 9473 KiB on run 47336064643 (mux/agent-browser-control-19):
// the browser_cmd/result/live/stop frames and their serializers, a session's `supermux browser` calls as Browser rows in
// chat (BrowserToolRows, ~45 strings × 2), and webview-compose's new navigator calls. Waste check: the agent UI that
// only runs where a device drives tabs (the strip, page layers, live card, tab host, the executor) is installed by the
// native apps through BrowserAgentHooks and never reaches this bundle (moving it out saved 4 KiB); what remains the web
// shows or parses. Measured + 1.
// 2026-12-04 (#191, run 47344891221 on 74897cf1c): 9474.x KiB, a fraction over 9474: measured + 1 from the rounded-up
// figure, as the #190 line did. No new weight (the outline fix is in the agent script, a file the web never loads).
// 2026-12-04 (#192 Expand Tab): +17 KiB, measured 9477.x KiB on runs 47355837043 and 47364386194 (mux/expand-tab-192): a pane
// laid over the whole pane area and back (PaneExpandState, the lifted layout, the strip's ⤢, the "Behind" pills with
// their pulse, the Collapse pill and hint, a double-click on a tab, ⌘⇧↩ / Esc) and the phone's full screen (its grabber,
// swipe-down and hints), ~16 strings × 2. Waste check: all of it runs on the web (wide web expands panes, compact web is
// the phone layout); nothing native-only. Measured + 1.
// 2026-12-04 train24 (#191 on dev + #192): the two lines above, each waste-checked by its author, add up: 9475 KiB
// (#191 measured + 1) + 17 KiB (#192's own +17 over 9461) = 9492, + 1 for rounding. No other weight in the merge.
// 2026-12-04 train25 (#191 outline rules 632627da2 + 25975bc79 on dev b22c89f14): measured 9493.x KiB on run 47399549299,
// a fraction over 9493: measured + 1 from the rounded-up figure. Waste check: no web weight of its own. The outline and
// card/link rules are in the agent script (files/browser-agent/agent.js, under composeResources, outside this ceiling,
// and the web never loads it); the Kotlin changes are in the executor, which only the native apps start
// (BrowserAgents.start), so the web's dead-code pass drops them. The fraction is train24's rounded sum.
// 2026-12-08 (#195 Files drag to move): +15 KiB, measured 9509.x KiB on run 47913912460 (mux/files-drag-to-move-195):
// the tree's drag gesture (pointer press+slop, touch long-press), the drag chip, drop highlight, hover-open and edge
// scroll, ⌘/Ctrl- and Shift-click multi-selection, the "already exists" dialog, the Undo bar and ⌘Z, the move/undo
// runner, ~24 strings × 2. Waste check: all of it runs on the web (mouse and touch drag both work there); nothing
// native-only. Measured + 1 from the rounded-up figure.
// 2026-12-08 (#191 browser upload, run 47909072533 on 067d3bcfe): +1 KiB, measured 9495.x KiB: the web shows a session's
// `supermux browser upload` as a Browser row in chat (BrowserToolRows' upload phrase, 2 strings × 2). Waste check: the
// upload itself (fetching the files, staging them in the page, setting the input) is in the executor, which only the
// native apps start, and in agent.js, outside this ceiling; neither reaches the bundle. Measured + 1, rounded up.
// 2026-12-08 train29 (#195 on dev + #191 upload): the two lines above add up: #195 measured 9509.x KiB, #191 adds
// under 2 KiB (9493.x → 9495.x on its own base), so at most 9511.x; rounded up + 1. No other weight in the merge.
// 2026-12-12 (#196 Browser search + default search engine, run 48902340440 on 9ceea914e): +4 KiB, measured 9517 KiB:
// Settings › Privacy's Search engine row and its picker sheet (8 rows, the custom-address field and its check), the
// URL-vs-search parser and its file-ending list, the search-engine presets, 11 strings × 2. Waste check: all of it runs
// on the web (the setting is the user's on every device, and the web edits it); nothing native-only. Measured + 1.
// 2026-12-13 (#197 browser comments: picture when done, an open comment blocks picking, run 49045698305 on the branch):
// +1 KiB, measured 9519 KiB (rounded up): the pick layer's open-comment branch, the done-hook that pictures a comment
// and WebNavigator.withElementInView's reveal/restore scripts. Waste check: all of it is shared Browser-tab code the
// web compiles anyway (the web has no page pictures, so it never calls the capture; the dead-code pass keeps the
// lambda as it can't prove that). Measured + 1 from the rounded-up figure.
// 2026-12-14 (#198 the wheel scrolls the chat over a card and in the margins, run 49178540749 on the branch): under
// 1 KiB, measured 9520.x KiB (dev 9519.x): the transcript list fills the chat and takes the reading width as its side
// padding (a BoxWithConstraints around it, ChromeFollowingPadding's two sides), plus three lines of the card shim.
// Waste check: all of it runs on the web, where both bugs were reported. Measured + 1 from the rounded-up figure (9521),
// which leaves release.yml's slightly higher figure room.
// 2026-12-15 (#175 the v0.18.6 What's new edition, run 49631556799 on the branch): under 1 KiB, measured 9522.x KiB:
// the page is told the app's language (shownLanguageTag → data-lang) and a Channels Try-it action. Waste check: the
// web shows editions too (Channels and Expand are web chapters). Measured + 1 from the rounded-up figure (9523).
// 2026-12-21 (#200 a paired device that can't connect says why, run 50742988181 on b8b909fc6): about 1 KiB, measured
// 9525 KiB: the "no longer recognises this device · Pair again" notice and its 3 strings × 2, GET /me read as a
// TokenCheck, the relay-learning and token-check paths in FleetStore, and PairedHostStore's re-pair adoption. Waste
// check: all of it is shared fleet code the web runs too (a browser's host can refuse its token the same way). Measured + 1.
val maxGzipBytes = 9526L * 1024

// THE NATIVE EDITOR'S SYNTAX MODULE IS OUTSIDE THAT CEILING, with a ceiling of its own (M5).
// `supermux-syntax.wasm` is 7.45 MB raw / 2.69 MB gzipped (editor-syntax/native/README.md): counted
// with the shell it would leave -1.2 MiB of the 1.43 MiB headroom above. It is also not part of the
// shell's download: `WasmBackend.load` fetches it the first time an editor opens a file, never at
// page load. So it is measured on
// its own against [maxSyntaxGzipBytes] (today's 2.56 MiB plus room for a few grammars), and the
// guard fails if it is missing rather than silently counting nothing. The file reaches the dist
// twice (the resource copy that lets webpack resolve the loader's URL, and webpack's emitted
// asset): both copies are identified by CONTENT, only one is fetched, one is counted.
//
// The grammar tables (`assets/editor-syntax/tables/<digest>/`, 29 blobs, 5.4 MB, already
// zlib-compressed) are fetched one by one when a file of that language first opens; they sit in a
// sub-directory, so the top-level sum never saw them, and they get their own raw ceiling.
val maxSyntaxGzipBytes = 3L * 1024 * 1024 + 512 * 1024
/** A release refuses a web client without the syntax module (release.yml sets the variable). */
val requireEditorSyntax: Boolean =
    System.getenv("SUPERMUX_REQUIRE_EDITOR_SYNTAX") == "1" ||
        providers.gradleProperty("editor.requireSyntax").orNull?.toBoolean() == true
val maxSyntaxTablesBytes = 7L * 1024 * 1024

fun sha8(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(8)

fun gzipSize(bytes: ByteArray): Long {
    val bos = ByteArrayOutputStream()
    GZIPOutputStream(bos).use { it.write(bytes) }
    return bos.size().toLong()
}

// The PWA shell: `sw.js`, `manifest.webmanifest`, `favicon.ico` and `icons/`. Committed (no build
// step) and staged to the ROOT of the served tree, outside `assets/` — and emphatically NOT `src/wasmJsMain/resources/`: the hashing pass above renames every
// .js in the dist root, and a service worker that moves to `assets/sw-<hash>.js` has neither its
// registered URL nor its `/` scope any more.
val pwaDir = layout.projectDirectory.dir("pwa")

val stageForBroker by tasks.registering {
    group = "distribution"
    description = "Build the wasm bundle and stage it (content-hashed) into src/channels/web/static"
    dependsOn(tasks.named("wasmJsBrowserDistribution"))
    inputs.dir(distDir)
    // `.optional()`: a missing `pwa/` must fail in the task action with the explanatory check
    // below, not as an opaque Gradle snapshotting error.
    inputs.dir(pwaDir).withPropertyName("pwa").optional()
    inputs.property("maxGzipBytes", maxGzipBytes)
    inputs.property("maxSyntaxGzipBytes", maxSyntaxGzipBytes)
    inputs.property("requireEditorSyntax", requireEditorSyntax)
    inputs.dir(syntaxTablesDir).withPropertyName("syntaxTables").optional()
    inputs.dir(syntaxWasmResources).withPropertyName("syntaxWasm").optional()
    dependsOn(":editor-syntax:stageTables")
    outputs.dir(brokerStaticDir)

    doLast {
        val src = distDir.get().asFile
        val out = brokerStaticDir
        // The publish below deletes `out` wholesale, and `out` is a relative hop out of the Gradle
        // root into the Bun repo. Prove it still points at the broker's web channel before anyone
        // reorganises either tree and this quietly wipes the wrong directory.
        check(out.parentFile.resolve("static-serve.ts").isFile) {
            "brokerStaticDir resolved to $out, which is not the broker's web channel dir"
        }

        // Stage into build/ first and publish at the end: the size guard must be able to FAIL
        // without having already replaced what the broker is serving.
        val staging = layout.buildDirectory.dir("brokerStage").get().asFile
        staging.deleteRecursively()
        staging.mkdirs()
        val assets = staging.resolve("assets").apply { mkdirs() }

        // Pass 1: hash every binary/script asset, remember old→new names.
        val renames = linkedMapOf<String, String>()
        val hashable = src.walkTopDown()
            .filter { it.isFile && (it.extension == "wasm" || it.extension == "js" || it.extension == "mjs") }
            .toList()
        // wasm first: js files reference wasm names, and the rewrite below changes js content (and thus its hash).
        val wasmFiles = hashable.filter { it.extension == "wasm" }
        val jsFiles = hashable.filter { it.extension != "wasm" }

        fun stage(file: File, content: ByteArray): String {
            val hashed = "${file.nameWithoutExtension}-${sha8(content)}.${file.extension}"
            assets.resolve(hashed).writeBytes(content)
            // `renames` is keyed by BASE name because that is how the bundle references these files.
            // Two dist files sharing one base name would collide here, and the rewrite would silently
            // point every reference at whichever won — fail instead.
            check(renames.put(file.name, "assets/$hashed") == null) { "duplicate asset basename: ${file.name}" }
            return hashed
        }
        wasmFiles.forEach { stage(it, it.readBytes()) }

        fun rewrite(text: String, relativeTo: String): String {
            var t = text
            for ((old, new) in renames) {
                // References are bare file names ("app.wasm", "./skiko.wasm") relative to the script.
                val target = if (relativeTo == "assets") new.removePrefix("assets/") else new
                // Word-boundary-ish guard: never match inside a longer identifier or path segment
                // (so "my-app.wasm" or "vendor/app.wasm" are left alone), and never a name that is
                // already the hashed one. "./" prefixes are consumed so the result stays relative.
                t = t.replace(Regex("(?<![\\w.\\-/])(?:\\./)?" + Regex.escape(old) + "(?![\\w.\\-])")) { target }
            }
            return t
        }
        jsFiles.forEach { f -> stage(f, rewrite(f.readText(), "assets").toByteArray()) }

        // Pass 2: everything else. index.html gets its references rewritten and stays at the root
        // (no-cache, so a redeploy is picked up immediately). Compose's resource tree moves UNDER
        // assets/ to inherit the immutable cache rule — Main.kt's `configureWebResources
        // { resourcePathMapping { "assets/$it" } }` is the other half of that and MUST agree.
        src.walkTopDown().filter { it.isFile && it !in hashable }.forEach { f ->
            val rel = f.relativeTo(src).invariantSeparatorsPath
            val dst = if (rel.startsWith("composeResources/")) staging.resolve("assets/$rel") else staging.resolve(rel)
            dst.parentFile.mkdirs()
            if (f.name == "index.html") dst.writeText(rewrite(f.readText(), "")) else f.copyTo(dst, overwrite = true)
        }

        // JetBrains Mono ships once (#142): the app fetches the editor's faces from the terminal's copy
        // (SharedResourcePath.kt, whose SHARED_MONO_FACES must name these same files), so the editor's
        // copy is dropped here, but only while the two are still byte-identical.
        val sharedMonoFaces = listOf("jetbrains_mono_regular.ttf", "jetbrains_mono_bold.ttf", "jetbrains_mono_italic.ttf")
        for (face in sharedMonoFaces) {
            val editorCopy = staging.resolve("assets/composeResources/dev.supermux.editor.compose.resources/font/$face")
            val terminalCopy = staging.resolve("assets/composeResources/dev.supermux.terminal.compose.resources/font/$face")
            check(terminalCopy.isFile && editorCopy.isFile && editorCopy.readBytes().contentEquals(terminalCopy.readBytes())) {
                "$face: the editor's and the terminal's JetBrains Mono differ or are missing; " +
                    "SharedResourcePath.kt would serve the editor the terminal's bytes — update both copies together"
            }
            check(editorCopy.delete()) { "could not drop the editor's copy of $face" }
        }

        // The PWA shell, copied verbatim into the staged root: `sw.js` must be served from `/`
        // (its registration scope), the manifest and favicon are linked by bare name from
        // index.html, and `icons/` is referenced absolutely (`/icons/icon-192.png`) by both the
        // manifest and the push notifications the worker shows. Outside `assets/`, so nothing here
        // is hashed and none of it counts against the gzip ceiling.
        check(pwaDir.asFile.resolve("sw.js").isFile && pwaDir.asFile.resolve("manifest.webmanifest").isFile) {
            "PWA shell missing from ${pwaDir.asFile} (expected sw.js + manifest.webmanifest)"
        }
        // The webpack dist's own index.html is the app shell; a stray one here would silently
        // overwrite it in the copy below and serve a page with no bundle.
        check(!pwaDir.asFile.resolve("index.html").exists()) {
            "${pwaDir.asFile}/index.html would overwrite the staged app shell — remove it"
        }
        pwaDir.asFile.copyRecursively(staging, overwrite = true)

        // The native editor's syntax module and grammar tables. Required for a release; elsewhere a
        // host without the Mac-built natives ships the placeholder (plain-text editors), said loudly.
        val requireSyntax = requireEditorSyntax
        val syntaxWasm = syntaxWasmResources.resolve("supermux-syntax.wasm")
        val tables = syntaxTablesDir.listFiles().orEmpty().filter { it.isFile && it.extension == "sesz" }
        val haveSyntax = syntaxWasm.isFile && syntaxWasm.length() > 0 && tables.isNotEmpty()
        if (!haveSyntax) {
            val why = "no verified supermux-syntax.wasm and grammar tables (apps/editor-syntax/native/build.sh all, " +
                "then :editor-syntax:stageWasmResources :editor-syntax:stageTables)"
            check(!requireSyntax) { "$why: a release web client must carry them (SUPERMUX_REQUIRE_EDITOR_SYNTAX)" }
            logger.warn("stageForBroker: $why — the web editor will open every file as plain text")
        }
        // The tables, under a directory named by their digest (the digest `generateSyntaxAssetsKotlin`
        // compiled into the app).
        if (tables.isNotEmpty()) {
            val tablesOut = assets.resolve("editor-syntax/tables/${syntaxTablesDigest(syntaxTablesDir)}").apply { mkdirs() }
            tables.forEach { it.copyTo(tablesOut.resolve(it.name), overwrite = true) }
        }
        val tablesBytes = tables.sumOf { it.length() }
        check(tablesBytes <= maxSyntaxTablesBytes) {
            "grammar tables total ${tablesBytes / 1024} KB exceed their ${maxSyntaxTablesBytes / 1024} KB ceiling"
        }

        // Guards, BEFORE anything is published. The syntax module's copies are recognised by
        // CONTENT (webpack renames its own), the placeholder by being empty.
        val syntaxSha = if (haveSyntax) MessageDigest.getInstance("SHA-256").digest(syntaxWasm.readBytes()) else null
        fun isSyntaxWasm(f: File) = f.extension == "wasm" && (
            f.length() == 0L ||
                (syntaxSha != null && f.length() == syntaxWasm.length() && MessageDigest.getInstance("SHA-256").digest(f.readBytes()).contentEquals(syntaxSha))
            )
        val topLevel = assets.listFiles()!!.filter { it.isFile && (it.extension == "wasm" || it.extension == "js" || it.extension == "mjs") }
        val (syntaxCopies, shell) = topLevel.partition(::isSyntaxWasm)
        check(!haveSyntax || syntaxCopies.any { it.length() > 0 }) {
            "supermux-syntax.wasm is not in the staged assets: the editor would have no syntax module"
        }
        val gz = shell.sumOf { gzipSize(it.readBytes()) }
        check(gz <= maxGzipBytes) { "web bundle gzip total ${gz / 1024} KB exceeds the ${maxGzipBytes / 1024} KB ceiling" }
        val syntaxGz = syntaxCopies.maxOfOrNull { if (it.length() > 0) gzipSize(it.readBytes()) else 0L } ?: 0L
        check(syntaxGz <= maxSyntaxGzipBytes) {
            "supermux-syntax.wasm gzip ${syntaxGz / 1024} KB exceeds its ${maxSyntaxGzipBytes / 1024} KB ceiling"
        }
        check(staging.resolve("index.html").exists()) { "index.html missing from the staged bundle" }
        check(staging.resolve("sw.js").exists() && staging.resolve("icons/icon-192.png").exists()) {
            "PWA shell missing from the staged tree"
        }

        // Publish: wipe whatever the previous build (Vite or ours) left — the broker reads disk-first.
        out.deleteRecursively()
        out.mkdirs()
        staging.copyRecursively(out, overwrite = true)
        println(
            "stageForBroker: ${renames.size} hashed assets, gzip total ${gz / 1024} KB → $out " +
                "(outside it, loaded when an editor opens: syntax module ${syntaxGz / 1024} KB gzip, " +
                "${tables.size} grammar tables ${tablesBytes / 1024} KB)",
        )
    }
}
