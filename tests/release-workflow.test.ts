import { expect, test } from "bun:test"
import { readFileSync } from "node:fs"
import { resolve } from "node:path"

// A Windows checkout (autocrlf) hands back CRLF, and the Windows release job runs this file —
// normalize so the multi-line assertions below mean the same thing on every runner.
const workflow = readFileSync(
  resolve(import.meta.dir, "..", ".github", "workflows", "release.yml"),
  "utf8",
).replaceAll("\r\n", "\n")
const windowsStart = workflow.indexOf("  build-desktop-windows:")
// The NEXT job, not the far-away `release:` job: anchoring on `release:` swept the macOS and
// iOS lanes into "the Windows job", so any assertion that something is ABSENT from Windows
// was really asking whether it was absent from three jobs at once.
const windowsEnd = workflow.indexOf("\n  build-compose-desktop-macos:", windowsStart)
const windowsJob = workflow.slice(windowsStart, windowsEnd)

const androidStart = workflow.indexOf("  build-android:")
const androidEnd = workflow.indexOf("\n  build-desktop-linux:", androidStart)
const androidJob = workflow.slice(androidStart, androidEnd)

const publishStart = workflow.indexOf("  publish-website:")
const publishJob = workflow.slice(publishStart)

const ci = readFileSync(resolve(import.meta.dir, "..", ".github", "workflows", "ci.yml"), "utf8")

/** One job's text, by the two anchors that bound it in the file. */
function jobBetween(source: string, start: string, end: string): string {
  const from = source.indexOf(start)
  expect(from, `missing job: ${start.trim()}`).toBeGreaterThanOrEqual(0)
  const to = end ? source.indexOf(end, from) : -1
  return source.slice(from, to > from ? to : undefined)
}

const binariesJob = jobBetween(workflow, "  build-binaries:", "\n  update-flow:")
const linuxDesktopJob = jobBetween(workflow, "  build-desktop-linux:", "\n  build-terminal-jni-windows:")
const releaseTerminalPackagesJob = jobBetween(workflow, "  terminal-packages:", "\n  build-android:")
const ciTerminalPackagesJob = jobBetween(ci, "  terminal-packages:", "\n  ui:")

function position(needle: string): number {
  const index = windowsJob.indexOf(needle)
  expect(index, `missing Windows release step: ${needle}`).toBeGreaterThanOrEqual(0)
  return index
}

function androidPosition(needle: string): number {
  const index = androidJob.indexOf(needle)
  expect(index, `missing Android release step: ${needle}`).toBeGreaterThanOrEqual(0)
  return index
}

test("Windows release validates the broker and desktop before packaging", () => {
  expect(windowsStart).toBeGreaterThanOrEqual(0)
  expect(windowsEnd).toBeGreaterThan(windowsStart)

  const setupBun = position("oven-sh/setup-bun@v2")
  position('bun-version: "1.4.4"')
  const bunInstall = position("bun install")
  const bunTests = position("bun test")
  const typecheck = position("bun run typecheck")
  const hostTests = position(":desktop:test --tests 'dev.supermux.desktop.host.*'")
  const packageMsi = position(":desktop:packageMsi")

  expect(setupBun).toBeLessThan(bunInstall)
  expect(bunInstall).toBeLessThan(bunTests)
  expect(bunTests).toBeLessThan(typecheck)
  expect(typecheck).toBeLessThan(packageMsi)
  expect(hostTests).toBeLessThan(packageMsi)
})

test("Windows release stages and inspects the complete native host image", () => {
  position("../scripts/stage-desktop-binaries.sh windows-x64")
  position("Get-Item desktop/resources/windows-x64/supermux-broker.exe")
  position("Get-Item desktop/resources/windows-x64/mux-sessiond.exe")
  position(":desktop:createDistributable")
  position("desktop/build/compose/binaries/main/app")
  position("supermux-broker.exe")
  position("mux-sessiond.exe")
  // The relay tunnel runs inside the broker; no frpc is fetched, staged or packaged.
  expect(workflow).not.toContain("frpc")
})

test("Windows release preserves stable MSI and checksum names", () => {
  position("dist/supermux-windows.msi")
  position("supermux-windows.msi.sha256")
})

// #116: every shipped Windows binary is Authenticode-signed with the Certum (SimplySign) certificate and an RFC 3161
// timestamp, through our own cloud client (scripts/certum-sign) and signtool's digest mode. The host helpers and the
// launcher are signed inside the app image, which the MSI then wraps; then the MSI. Two logins, one per signing step.
test("Windows release signs the app image's binaries, then the MSI built from that image, then verifies", () => {
  const stage = position("../scripts/stage-desktop-binaries.sh windows-x64")
  const image = position(":desktop:createDistributable")
  const signImage = position("Sign the host helpers and the launcher in the app image")
  const msi = position(":desktop:packageMsi")
  const signMsi = position("Sign the .msi")
  const verify = position("Verify the Windows signatures")
  const checksum = position("supermux-windows.msi.sha256")
  expect(stage).toBeLessThan(image)
  expect(image).toBeLessThan(signImage)
  expect(signImage).toBeLessThan(msi)
  expect(msi).toBeLessThan(signMsi)
  expect(signMsi).toBeLessThan(verify)
  // The checksum is of the signed MSI.
  expect(verify).toBeLessThan(checksum)
  for (const file of ["supermux-broker.exe", "mux-sessiond.exe", "supermux-update.exe", "supermux.exe"]) {
    expect(windowsJob.slice(signImage, msi)).toContain(file)
    expect(windowsJob.slice(verify)).toContain(file)
  }
})

// #172: the in-app update's elevated half is our signed exe, so Windows' prompt names "supermux updater" and our
// publisher. It is built into the staged resources before the image, then signed and verified with the rest.
test("the update helper is built before the image and signed with the other binaries", () => {
  const build = position("Build the update helper (#172)")
  expect(build).toBeGreaterThan(position("Assert staged host helpers"))
  expect(build).toBeLessThan(position(":desktop:createDistributable"))
  const line = windowsJob.split("\n").find((l) => l.includes("windows-update-helper/build.ps1"))!
  expect(line).toContain("-Out desktop/resources/windows-x64/supermux-update.exe")
})

// jpackage leaves its launcher read-only in the app image: signtool /dg then fails with "Access is denied" (rc.18/rc.19).
test("the app image's binaries are made writable before they are signed", () => {
  const step = windowsJob.slice(position("Sign the host helpers and the launcher in the app image"), position("Build the .msi from the signed image"))
  expect(step).toContain(".IsReadOnly = $false")
  expect(step.indexOf(".IsReadOnly = $false")).toBeLessThan(step.indexOf("bun ../scripts/certum-sign/sign.ts"))
})

test("the MSI wraps the signed app image: packaging does not rebuild it", () => {
  const msiLine = windowsJob.split("\n").find((l) => l.includes(":desktop:packageMsi"))!
  expect(msiLine).toContain("-x :desktop:createDistributable")
  const gradle = readFileSync(resolve(import.meta.dir, "..", "apps", "desktop", "build.gradle.kts"), "utf8")
  // Looked up lazily: packageMsi only exists where Compose registers it (not on a macOS host, whose iOS build
  // configures :desktop too). An eager tasks.named("packageMsi") broke that configuration (train2, #116).
  expect(gradle).toMatch(/matching \{ it\.name == "packageMsi" \}\.configureEach \{[\s\S]*?appImage\.set\(/)
  expect(gradle).not.toContain('named<AbstractJPackageTask>("packageMsi")')
})

test("signing runs our own client with the secrets, serialized and gated, and is verified with signtool", () => {
  position("bun ../scripts/certum-sign/sign.ts")
  position("secrets.SIMPLYSIGN_EMAIL")
  position("secrets.SIMPLYSIGN_OTP_URI")
  position("signtool verify /pa")
  position("Open Source Developer Ahmet")
  expect(windowsJob).toContain("'certum-simplysign'")
  expect(windowsJob).toContain("cancel-in-progress: false")
  expect(windowsJob).toContain("&& 'windows-signing' || ''")
  // No third-party action or tool in the signing path.
  expect(windowsJob).not.toMatch(/uses: .*(simply|certum|ssign)/i)
  // Never in CI: every PR and push would spend signatures (5000 a month) and expose the secrets.
  expect(ci).not.toContain("SIMPLYSIGN")
})

// The signing secrets live only in the windows-signing environment, which deploys from v* tags and rc-* branches: a dry
// run from any other branch still builds, unsigned, instead of failing at the environment check.
test("only a v* tag or an rc-* branch signs; any other ref builds an unsigned MSI", () => {
  const signs = "startsWith(github.ref, 'refs/tags/v') || startsWith(github.ref, 'refs/heads/rc-')"
  expect(windowsJob).toContain(signs)
  for (const step of ["Sign the host helpers and the launcher in the app image", "Sign the .msi", "Verify the Windows signatures"]) {
    const at = position(`- name: ${step}`)
    const next = windowsJob.indexOf("\n      - ", at + 1)
    expect(windowsJob.slice(at, next), step).toContain("if: env.SIGN_WINDOWS == 'true'")
  }
})

test("Android release auto-injects monotonic versionCode and tag versionName", () => {
  expect(androidStart).toBeGreaterThanOrEqual(0)
  expect(androidEnd).toBeGreaterThan(androidStart)

  androidPosition("ANDROID_VERSION_CODE_FLOOR")
  androidPosition("Resolve Android client version")
  androidPosition("-PsupermuxVersionCode=")
  androidPosition("-PsupermuxVersionName=")
  androidPosition("android-client.env")

  // versionCode must be derived from the floor + run number (not a fixed source default).
  expect(androidJob).toContain("ANDROID_VERSION_CODE_FLOOR + GITHUB_RUN_NUMBER")
  // Tag builds map versionName to the release tag (strip leading v).
  expect(androidJob).toContain('NAME="${GITHUB_REF_NAME#v}"')
  // Assemble must receive the resolved CI version props.
  expect(androidJob).toContain("steps.ver.outputs.versionCode")
  expect(androidJob).toContain("steps.ver.outputs.versionName")
})

test("publish-website prefers CI-baked Android client version over gradle defaults", () => {
  expect(publishStart).toBeGreaterThanOrEqual(0)
  expect(publishJob).toContain("dist/android-client.env")
  expect(publishJob).toContain("CLIENT_ANDROID_VERSION")
  expect(publishJob).toContain("CLIENT_ANDROID_CODE")
  // Must not be the only source: old sed-from-versionName line is gone.
  expect(publishJob).not.toContain('sed -n \'s/.*versionName = "\\([^"]*\\)".*/\\1/p\' apps/android/build.gradle.kts')
})

const composeMacStart = workflow.indexOf("  build-compose-desktop-macos:")
const composeMacEnd = workflow.indexOf("\n  build-ios-testflight:", composeMacStart)
const composeMacJob = workflow.slice(composeMacStart, composeMacEnd)

function composeMacPosition(needle: string): number {
  const index = composeMacJob.indexOf(needle)
  expect(index, `missing Compose macOS release step: ${needle}`).toBeGreaterThanOrEqual(0)
  return index
}

test("Compose macOS desktop is the only macOS lane", () => {
  expect(composeMacStart).toBeGreaterThanOrEqual(0)
  expect(composeMacEnd).toBeGreaterThan(composeMacStart)

  // The native SwiftUI Supermux.app lane is retired: no job, no xcodebuild of a Mac scheme,
  // no supermux-macos.dmg asset anywhere in the workflow.
  expect(workflow).not.toContain("build-desktop-macos:")
  expect(workflow).not.toContain("supermux-macos.dmg")
  expect(workflow).not.toContain("SupermuxMac")
  // The Compose Multiplatform lane keeps its stable asset name.
  composeMacPosition(":desktop:packageDmg")
  composeMacPosition("stage-desktop-binaries.sh macos-arm64")
  composeMacPosition("dist/supermux-desktop-macos.dmg")
  composeMacPosition("-PsmMacSignIdentity=")
  composeMacPosition("notarytool submit")
})

test("release job publishes the Compose macOS DMG", () => {
  const releaseStart = workflow.indexOf("  release:")
  const releaseJob = workflow.slice(releaseStart, workflow.indexOf("  publish-website:", releaseStart))
  expect(releaseJob).toContain("build-compose-desktop-macos")
  expect(releaseJob).toContain("dist/supermux-desktop-macos.dmg")
  expect(releaseJob).toContain("dist/supermux-desktop-macos.dmg.sha256")
})

test("publish-website includes compose-desktop-macos sha for versions.json", () => {
  expect(publishJob).toContain("supermux-desktop-macos.dmg.sha256")
  expect(publishJob).toContain("SHA_COMPOSE_DESKTOP_MACOS")
  // The retired SwiftUI DMG's positional arg is gone from the generate-versions-json call.
  expect(publishJob).not.toContain("SHA_DESKTOP_MACOS=")
  expect(publishJob).not.toContain('"$SHA_DESKTOP_MACOS"')
  // generate-versions-json.ts takes POSITIONAL shas: a reorder here would silently label one
  // installer with another's checksum, so pin the exact tail of the call (across the `\`
  // line continuation).
  expect(publishJob).toMatch(
    /"\$SHA_ANDROID" "\$SHA_DESKTOP_LINUX" "\$SHA_DESKTOP_WINDOWS" \\\n\s*"\$SHA_COMPOSE_DESKTOP_MACOS" > versions\.new\.json/,
  )
})

// ── Plan 4 Task 6: what a release artifact must now CONTAIN ─────────────────
//
// Every assertion below stands for one way a release used to be able to ship
// something that installs, boots, and cannot open a terminal.

test("the compiled binary's lane builds the pinned zmx and proves it materializes", () => {
  // The pin is checked BEFORE anything is compiled from it…
  const checkPatches = binariesJob.indexOf("scripts/build-zmx.sh --check-patches")
  const build = binariesJob.indexOf("scripts/build-binary.sh")
  expect(checkPatches).toBeGreaterThanOrEqual(0)
  expect(checkPatches).toBeLessThan(build)
  // …and the asset probe runs AFTER the build, which is what proves the embedded
  // bundle can be copied out of $bunfs and exec'd (Plan 3 shipped a binary where
  // nothing did, and every other check in this lane passed).
  expect(binariesJob.indexOf("scripts/asset-probe.ts")).toBeGreaterThan(build)
  // The bundle is restored from (or, on a miss, built into) the pinned-output cache.
  expect(binariesJob).toMatch(/native-output-cache\n\s+with:\n\s+kind: zmx/)
})

test("the smoke test gates the workspace-terminal backend, not just the PWA", () => {
  const smoke = readFileSync(resolve(import.meta.dir, "..", "scripts", "smoke-binary.sh"), "utf8")
  // Reads the broker's OWN boot-time readiness line rather than re-deciding it.
  expect(smoke).toContain('"workspaceTerminals"')
  expect(smoke).toContain("SUPERMUX_SMOKE_ALLOW_NO_ZMX")
})

test("each desktop distribution carries its client terminal engine", () => {
  // The JNI library the APP draws with — nothing to do with which host backend it
  // talks to. :terminal-core only warns when it is missing, so the packaging job
  // has to build it and then read it back out of the packaged jar.
  expect(linuxDesktopJob).toContain("native/build.sh linux-x64")
  expect(linuxDesktopJob).toContain("dev/supermux/terminal/native/linux-x64/libsupermux_terminal_jni.so")
  expect(composeMacJob).toContain("native/build.sh macos-arm64")
  expect(composeMacJob).toContain("dev/supermux/terminal/native/macos-arm64/libsupermux_terminal_jni.dylib")
  // Windows has no pinned Zig host, so its engine is cross-built on Linux and handed over.
  expect(workflow).toContain("build-terminal-jni-windows:")
  // (Inline or list form: the job also waits on the editor grammars since M5.)
  expect(windowsJob).toMatch(/needs: \[?[^\n]*\bbuild-terminal-jni-windows\b/)
  expect(windowsJob).toContain("dev/supermux/terminal/native/windows-x64/supermux_terminal_jni.dll")
  // And the licence files travel with it, on all three.
  for (const job of [linuxDesktopJob, composeMacJob, windowsJob]) {
    expect(job).toContain("META-INF/dev.supermux.terminal/LICENSE")
  }
})

// #137: no Windows release had the web view's glue, so every Browser tab and HTML card said it can't show pages. The
// glue is built on the runner, required by Gradle's staging, loaded once, and read back out of the packaged jar.
test("the Windows desktop carries the web view's glue: built, required, loaded, and read back from the package", () => {
  expect(windowsJob).toContain('WEBVIEW_REQUIRE_WINDOWS_GLUE: "1"')
  const build = windowsJob.indexOf("webview-compose/native/windows/ci-build.ps1 -Arch x64")
  const load = windowsJob.indexOf("--tests 'dev.supermux.webview.engine.windows.WinGlueLoadTest'")
  const image = windowsJob.indexOf(":desktop:createDistributable")
  const check = windowsJob.indexOf("scripts/check-packaged-webview-glue.py")
  expect(build).toBeGreaterThan(-1)
  expect(load).toBeGreaterThan(build)
  expect(image).toBeGreaterThan(load)
  expect(check).toBeGreaterThan(image)
  expect(windowsJob.slice(check)).toContain("x64 apps/webview-compose/native/windows/wv2.h")
  // The load test skips where the variable isn't set: the step reads its report back and fails on a skip.
  expect(windowsJob.slice(load, image)).toContain("TEST-dev.supermux.webview.engine.windows.WinGlueLoadTest.xml")
  expect(windowsJob.slice(load, image)).toContain("[int]$suite.skipped -ne 0")
})

test("POSIX desktop packages carry the verified zmx bundle; Windows keeps sessiond", () => {
  for (const job of [linuxDesktopJob, composeMacJob]) {
    expect(job).toContain("check-zmx-bundle.sh")
    expect(job).toContain("zmx-manifest.json")
  }
  // The Windows lane must NOT stage a second workspace-terminal backend.
  expect(windowsJob).not.toContain("check-zmx-bundle.sh")
  expect(windowsJob).toContain("mux-sessiond.exe")
})

test("the packages are consumed as a stranger would, and never published publicly", () => {
  for (const job of [releaseTerminalPackagesJob, ciTerminalPackagesJob]) {
    // SHA/ABI of every native artifact, against the manifest its own build wrote.
    expect(job).toContain(":terminal-core:verifyNativeArtifactsForHost")
    // The wasm engine is BUILT here, not assumed present.
    expect(job).toContain("apps/terminal-core/wasm/build.sh")
    // Published to a directory on the runner. Nothing else.
    expect(job).toContain("publishAllPublicationsToLocalTestRepository")
    expect(job).not.toContain("publishAllPublicationsToMavenCentral")
    expect(job).not.toContain("sonatype")
    // The separate builds that share no project or classpath with supermux.
    expect(job).toContain("-p terminal-core/consumer-smoke jvmTest")
    expect(job).toContain("-p terminal-core/consumer-smoke wasmJsBrowserTest")
    expect(job).toContain("-p terminal-compose/consumer-smoke jvmTest")
    // Licences inside the artifacts, not merely in the repo.
    expect(job).toContain("META-INF/dev.supermux.terminal/THIRD-PARTY-NOTICES.md")
  }
})

test("CI verifies the zmx pin automatically", () => {
  // scripts/build-zmx.sh --check-patches existed from Plan 3 and nothing ran it.
  expect(ci).toContain("scripts/build-zmx.sh --check-patches")
})

test("every verification lane GATES the release instead of running beside it", () => {
  // `terminal-packages` — the lane built to verify the packages a stranger
  // consumes — ran on every tag, went red on a mismatch, and the GitHub Release
  // was created and its assets uploaded anyway, because it was not in `needs`.
  // A check that cannot stop a release is a check nobody is obliged to read.
  //
  // This asserts the RULE rather than a copy of the list: every job in the
  // workflow gates the release except the ones named below, each with the
  // reason it is exempt. A new lane is therefore gating by default, and making
  // it an exception means saying so here.
  // From `jobs:` onward only — above it, `on:` has two-space keys of its own
  // (`push:`, `workflow_dispatch:`) that are not jobs.
  const jobsSection = workflow.slice(workflow.indexOf("\njobs:\n"))
  expect(jobsSection.length, "the workflow has no jobs: block").toBeGreaterThan(0)
  const jobs = [...jobsSection.matchAll(/^ {2}([a-z][a-z0-9-]*):$/gm)].map(match => match[1]!)
  expect(jobs).toContain("terminal-packages")
  expect(jobs).not.toContain("push")

  const exempt = new Map([
    ["release", "is the job being gated"],
    ["publish-website", "runs AFTER the release, and needs it"],
    ["publish-core", "runs AFTER the release, and needs it: npm never takes a version back"],
    ["build-terminal-jni-windows", "gates transitively, through build-desktop-windows"],
    ["editor-syntax-natives", "gates transitively, through every packaging job that needs its grammars"],
    ["web-client", "gates transitively, through every job that embeds it"],
    // Deliberate: this lane WARNS rather than fails when the signing secrets are
    // absent, so that binary and docker releases keep shipping without them.
    // Requiring it would invert that decision.
    ["build-ios-testflight", "a separate channel that is allowed to be unconfigured"],
    ["assign-testflight", "same channel, and it is conditional on an upload happening"],
  ])

  const needs = jobBetween(workflow, "  release:", "\n  publish-website:")
  for (const job of jobs) {
    if (exempt.has(job)) continue
    expect(needs, `${job} does not gate the release`).toContain(`\n      - ${job}\n`)
  }

  // A SKIPPED prerequisite skips its dependents, so a gate that can be skipped
  // is a gate that can quietly cancel the release. None of these carry an `if:`.
  for (const job of ["terminal-packages", "update-flow"]) {
    const text = jobBetween(workflow, `  ${job}:`, "\n  ")
    expect(text, `${job} is conditional and cannot be a prerequisite`).not.toMatch(/^ {4}if:/m)
  }
})

// ── release channels: an alpha tag must never reach what a stable install reads ──────────────

const releaseStart = workflow.indexOf("\n  release:")
const releaseJob = workflow.slice(releaseStart, publishStart)
const dockerStart = workflow.indexOf("\n  docker:")
const dockerJob = workflow.slice(dockerStart, androidStart)

test("everything that publishes waits on the tag's channel + branch guard", () => {
  expect(workflow).toContain('v*-*) CHANNEL=alpha; BRANCH=dev ;;')
  expect(workflow).toContain('*) CHANNEL=stable; BRANCH=main ;;')
  expect(workflow).toContain('git merge-base --is-ancestor "$GITHUB_SHA" "origin/$BRANCH"')
  // (Inline list since M5: the image's web client also waits on the editor grammars.)
  expect(dockerJob).toMatch(/needs: \[?classify\b/)
  // The needs list moved from the inline form to a block list when the verification
  // lanes were added; what matters is that the release still waits on classify.
  expect(releaseJob).toMatch(/needs:(\s*\[classify,|\s*\n\s+- classify\b)/)
  expect(publishJob).toContain("needs: [classify, release]")
})

test("an alpha tag is a GitHub pre-release, so releases/latest keeps pointing at stable", () => {
  expect(releaseJob).toContain('if [ "$CHANNEL" = "alpha" ]; then prerelease=(--prerelease); fi')
  expect(releaseJob).toContain('gh release create "${GITHUB_REF_NAME}" --generate-notes "${notes[@]}" "${prerelease[@]}"')
  // The rerun path uploads into an existing release and must not leave it promoted.
  expect(releaseJob).toContain('gh release edit "${GITHUB_REF_NAME}" --prerelease --latest=false')
})

test("docker :latest is stable-only; an alpha tag moves :alpha", () => {
  // metadata-action adds `latest` to every git tag on its own unless told not to — that is how
  // v0.12.0-alpha.1 landed on :latest.
  expect(dockerJob).toMatch(/flavor: \|\n\s+latest=false/)
  expect(dockerJob).toContain(
    "type=raw,value=latest,enable=${{ github.ref_type == 'tag' && needs.classify.outputs.channel == 'stable' }}",
  )
  expect(dockerJob).toContain(
    "type=raw,value=alpha,enable=${{ github.ref_type == 'tag' && needs.classify.outputs.channel == 'alpha' }}",
  )
})

test("publish-website builds on the published manifest and leaves the pinned compose to stable", () => {
  expect(publishJob).toContain("VERSIONS_PREVIOUS=site/versions.json")
  // Never redirect straight into the live manifest: a generator failure would truncate it.
  expect(publishJob).not.toContain("> site/versions.json")
  expect(publishJob).toContain("mv versions.new.json site/versions.json")
  const gate = publishJob.indexOf('if [ "$CHANNEL" = "stable" ]; then')
  const compose = publishJob.indexOf("> site/docker-compose.yml")
  expect(gate).toBeGreaterThanOrEqual(0)
  expect(compose).toBeGreaterThan(gate)
})

test("every desktop installer is built with the tag as the app's version", () => {
  const packaging = workflow.split("\n").filter((l) => /gradlew(\.bat)? :desktop:(package|createDistributable)/.test(l))
  // Windows builds its image and its MSI in two invocations (#116: the image is signed in between); both carry it.
  expect(packaging.length).toBe(5)
  // The five desktop packaging steps carry the tag, and so does the web client's build (#97: Settings shows its version).
  expect(workflow.match(/-PsupermuxVersion="\$\{\{ steps\.ver\.outputs\.version \}\}"/g)?.length).toBe(6)
  expect(publishJob).toContain('CLIENT_DESKTOP_VERSION="$V"')
})

// ci.yml's windows lane runs the suite, the ConPTY smoke and the standard-user smoke on the Bun the Windows release
// builds with: if the two drift, the lane stops testing what ships.
test("the Windows CI lane pins the same Bun as the Windows release", () => {
  const ci = readFileSync(resolve(import.meta.dir, "..", ".github", "workflows", "ci.yml"), "utf8")
  const lane = ci.slice(ci.indexOf("\n  windows:"))
  const laneBun = lane.match(/bun-version:\s*"([^"]+)"/)?.[1]
  expect(laneBun, "the windows lane in ci.yml pins no bun-version").toBeDefined()
  position(`bun-version: "${laneBun}"`)
})

test("a release attaches its iOS build to the internal TestFlight group only; external review is opt-in", () => {
  const job = workflow.slice(workflow.indexOf("  assign-testflight:"))
  expect(job).toContain("TESTFLIGHT_GROUP: ${{ vars.TESTFLIGHT_GROUPS || 'Smoke Test' }}")
  expect(job).not.toMatch(/TESTFLIGHT_GROUP: "[^"]*Developer Beta/)
})

test("every CI run tests the Windows desktop host and broker seams, with the release job's own commands", () => {
  const job = ci.slice(ci.indexOf("  windows-desktop:"), ci.indexOf("  kotlin:\n"))
  expect(job).toContain("runs-on: windows-latest")
  const hostTests = "./gradlew.bat :desktop:test --tests 'dev.supermux.desktop.host.*' --tests 'dev.supermux.desktop.platform.DesktopOsTest' --tests 'dev.supermux.desktop.platform.ScreenWatchTest'"
  expect(job).toContain(hostTests)
  expect(workflow).toContain(hostTests)
  for (const f of ["tests/windows-staging.test.ts", "src/core/sessiond/session-store.test.ts", "src/core/process/launcher.test.ts"]) expect(job).toContain(f)
})

test("a release with a What's new edition takes its notes from it: GitHub's list and TestFlight's iPhone text (#90)", () => {
  const release = jobBetween(workflow, "  release:", "\n  publish-website:")
  // The edition first; the release PR's bullets only for a release without one.
  expect(release).toContain('highlights=$(bun scripts/whatsnew-notes.ts "${GITHUB_REF_NAME}")')
  expect(release).toMatch(/if \[ -z "\$highlights" \]; then\s+highlights=\$\(gh api/)
  expect(release).toContain("uses: oven-sh/setup-bun@v2")
  const testflight = jobBetween(workflow, "  assign-testflight:", "\n  release:")
  expect(testflight).toContain('bun scripts/whatsnew-notes.ts "$GITHUB_REF_NAME" --store iphone')
})

test("a tag stays off TestFlight when the repo variable TESTFLIGHT_ON_TAG is off", () => {
  expect(workflow).toContain('if [ "${{ vars.TESTFLIGHT_ON_TAG }}" = "off" ]; then')
  expect(workflow).toContain('{ [ "$tag_upload" = 1 ] || [ "${{ inputs.ios_testflight_upload }}" = "true" ]; }')
})

// #138: a fresh Windows install showed every file as plain text. The packaged image's own runtime must highlight.
test("Windows release highlights a file with the packaged editor before signing and packaging", () => {
  const image = position(":desktop:createDistributable")
  const selfCheck = position("dev.supermux.editor.syntax.SyntaxSelfCheck")
  const sign = position("bun ../scripts/certum-sign/sign.ts @files")
  const msi = position(":desktop:packageMsi -x :desktop:createDistributable")
  expect(image).toBeLessThan(selfCheck)
  expect(selfCheck).toBeLessThan(sign)
  expect(selfCheck).toBeLessThan(msi)
  expect(windowsJob).toContain('if ($LASTEXITCODE -ne 0) { throw "the packaged editor cannot highlight on Windows')
})
