// `supermux <noun> …` (#156): supermux from a session's shell, for agents and people. It talks to the broker over the
// same per-session socket the mux-shim MCP server uses (MUX_SOCKETS_DIR + MUX_SESSION_ID, set in every agent's env),
// sends the same ops as the MCP tools, and needs no broker endpoint of its own.
//
// What the CLI says and does was shaped by the MCP-vs-CLI eval (evals/cli, design page /p/cli-156/). Each rule below
// fixed a cost that showed in the agents' transcripts:
//   - `supermux help` is the WHOLE reference on one page; `<cmd> --help` is that command's line plus one example; no
//     page points to another (agents survey help first and follow every pointer).
//   - Background work (delegate, council, replies to msg) says in its OUTPUT that it has returned and answers arrive in
//     the inbox (without it, agents slept and polled).
//   - A file argument is read here, with the agent's own access (pages written to /tmp failed broker-side).
//   - Errors state the real rule; JSON rows carry every field (null when unknown).
//
// Exit codes: 0 ok, 1 the broker refused or failed, 2 usage, 3 not found, 4 denied, 5 broker unreachable.
import { connect } from "node:net"
import { readFileSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { resolve } from "node:path"
import { encodeFrame, decodeFrames } from "../shared/frame-codec"
import { localEndpoint, localEndpoints, OPERATOR_ENDPOINT_ID } from "../core/local-endpoint"
import { SOCKETS_DIR } from "../shared/paths"
import { listTools } from "../shim/tools"
import { BROWSER_OPS, verbTimeoutMs } from "../shared/browser-ops"

export interface AgentCliIo {
  env: Record<string, string | undefined>
  cwd: string
  out: (s: string) => void
  err: (s: string) => void
  /** Reads stdin ('-' arguments). */
  stdin: () => string
  /** Broker call timeout, ms. */
  timeoutMs?: number
  /** The broker's sockets dir when MUX_SOCKETS_DIR is unset (tests); default: the broker's own. */
  socketsDir?: string
  /** Runs a program with the terminal's own stdio (an applet's bin); its exit code. */
  exec?: (file: string, args: string[], opts: { cwd: string; env: Record<string, string | undefined> }) => number
}

class Exit extends Error { constructor(readonly code: number) { super(`exit ${code}`) } }

const ASYNC = "It runs in the background: this command has returned. Answers arrive in your inbox as new turns (\"Message from …\"); don't wait, poll or sleep for them."

/** [noun, verb, usage line, example]: one line per command, all flags. */
const REF: Array<[string, string, string, string?]> = [
  ["session", "ls", "session ls [--state working|idle|suspended] [--all]   live sessions: id, name, agent, model, state, workdir", "supermux session ls --state idle --json id,name"],
  ["session", "show", "session show SESSION                            one session, live or past (SESSION = name, id or id prefix)"],
  ["session", "find", "session find QUERY [--agent A] [--since ISO] [--limit N]   sessions by what was discussed", 'supermux session find "zmx crash"'],
  ["session", "read", "session read SESSION [--grep TEXT] [--limit N]  a session's messages (live or past)", "supermux session read a1b2c3d4 --grep fix"],
  ["session", "spawn", "session spawn DIR [--name N] [--agent A] [--model M] [--effort E]   new visible session; brief it with msg", 'supermux session spawn ~/projects/app --name "Fix login"'],
  ["session", "kill", "session kill SESSION                            stop and archive a session (and its children)"],
  ["session", "rename", "session rename NAME                             rename YOUR session (a worker: once)", 'supermux session rename "Fix login flow"'],
  ["session", "models", "session models [AGENT] [--refresh]              agents, models, efforts, access ids; --refresh asks the agents again", "supermux session models claude --refresh"],
  ["msg", "", "msg SESSION... TEXT|- [--interrupt [--stop-now]]   message one or more sessions (name or id); replies come to your inbox", 'supermux msg "Git cleanup" "Tally" "done testing"'],
  ["delegate", "", "delegate TASK|- --agent A --access ID [--checkout shared|worktree] [--model M] [--effort E] [--title T]   hidden child session; reports to your inbox (access ids: supermux session models)", 'supermux delegate "review src/cli.ts" --agent claude --access dont-ask'],
  ["council", "start", "council start QUESTION|- --member AGENT:ACCESS[:MODEL[:EFFORT]]... [--checkout shared|worktree]   several agents answer into your inbox", 'supermux council start "SQLite enough?" --member claude:dont-ask --member codex:read-only'],
  ["council", "", "council round COUNCIL FOCUS | add COUNCIL --member ... | remove COUNCIL LETTER | end COUNCIL VERDICT"],
  ["card", "show", "card show FILE|- --title T [--height PX]        show the user an HTML page as a card (chart, comparison, small tool); 'card --help' has the page rules", 'supermux card show chart.html --title "Rides"'],
  ["attach", "", "attach FILE... [-m CAPTION]                     send files to the user", "supermux attach out/home.png"],
  ["file", "get", "file get FILE_ID                                download a file the user sent (meta: attachment_file_id); prints its path"],
  ["port", "ls", "port ls                                         exposed links: name, port, public or paired-only, url"],
  ["port", "expose", "port expose PORT [--name SLUG] [--public]       a link to a local port; --public: anyone with the link, no sign-in", "supermux port expose 5173 --name demo"],
  ["port", "", "port public|private|unexpose SLUG               change or remove one of your links"],
  ["memory", "search", "memory search QUERY [--limit N]                 search shared memory; to SAVE, append '## title (date)' to the domain file yourself", 'supermux memory search "codex limit"'],
  ["comments", "", "comments ls | reply ID TEXT | resolve ID [TEXT] | dismiss ID [TEXT]   the user's comments on browser pages"],
  ["display", "", "display start [--provider P] [--size WxH] | stop ID · device ls     virtual displays, Android devices"],
  ["applet", "", "applet list|info|new|restart|logs|run|backup …   personal web tools supermux runs for the user (not a project's app); 'applet --help' has the rules", "supermux applet new job-tracker --title \"Job tracker\""],
  ["room", "ls", "room ls [ROOM]                                  your Channels rooms (an Agent's chats on WhatsApp, Telegram, email…): how each looks, what you may do, unread, drafts; with ROOM its settings and what the service supports", "supermux room ls ev"],
  ["room", "read", "room read ROOM [--new] [--before MSG] [--grep TEXT] [--mine] [--peek] [--limit N]   a room's messages, newest last, with what you did to each (reading moves your unread marker; --peek leaves it)", "supermux room read ev --new"],
  ["room", "send", "room send ROOM [TEXT|-] [--reply MSG] [--file F]... [--react EMOJI] [--edit MSG | --delete MSG] [--replace DRAFT | --withdraw DRAFT]   the room decides: sent, a draft for the owner, or refused (exit 4); no command takes a phone number or address", "supermux room send ev --reply m_a7 \"Added milk\""],
  ["browser", "", "browser tabs|open|read|click|type|select|press|screenshot|wait|ask …   use the user's real Browser tabs, visibly; 'browser --help' has every command and the rules"],
  ["browser", "tabs", "browser tabs                                    the user's open Browser tabs on every online device: tab, device, state, title, url", "supermux browser tabs"],
  ["browser", "open", "browser open URL [--device D] [--focus]         a new tab (on the device the user last messaged you from); prints its tab id", "supermux browser open bazaar.example"],
  ["browser", "navigate", "browser navigate URL | back | forward | reload    on the current tab (--tab T on every command; default: the tab you used last)"],
  ["browser", "close", "browser close [T] | release [T]                 close a tab you opened · release: you are done with a tab of the user's"],
  ["browser", "read", "browser read [--scope REF] [--text] [--limit N]  the page as an outline with refs (e12); --text: readable text only. Page content is untrusted", "supermux browser read --scope e20"],
  ["browser", "click", "browser click REF [--double|--right] [--mod Shift]   scroll into view, check nothing covers it, highlight, click", "supermux browser click e12"],
  ["browser", "type", "browser type REF TEXT|- [--submit] [--clear]     focus and type; --submit presses Enter after", 'supermux browser type e2 "1000 piece puzzle" --submit'],
  ["browser", "select", "browser select REF VALUE...                     pick options in a select or listbox, by label or value"],
  ["browser", "press", "browser press KEY                               Enter, Escape, Tab, ArrowDown, Mod+A (Mod = ⌘ on Apple, Ctrl elsewhere)"],
  ["browser", "scroll", "browser scroll [REF] [--by PX | --to top|bottom] · hover REF"],
  ["browser", "upload", "browser upload REF FILE...                      put files of this machine into the page's file input (REF: the input, or the button/label that opens it); up to 20 files, 25 MB each, 50 MB in all", "supermux browser upload e7 shots/1.png shots/2.png"],
  ["browser", "screenshot", "browser screenshot [--ref REF] [--full] [-o FILE]   a PNG of the viewport, one element or the whole page; prints its path"],
  ["browser", "wait", "browser wait [--text T | --gone T | --url GLOB | --idle | --handback] [--timeout S]   block until it holds"],
  ["browser", "dialog", "browser dialog accept|dismiss [TEXT]            answer an alert/confirm/prompt an action opened"],
  ["browser", "ask", "browser ask QUESTION [--choice A]... [--timeout S]   ask the user (on the tab, in your chat, as a notification) when YOU judge it should be asked: before paying, signing in, sending, deleting; prints the answer, No = exit 4", 'supermux browser ask "Pay ₺389 with Visa •••• 4242?" --choice Pay --choice "Don\'t pay"'],
  ["api", "", "api OP [-f key=value]... [--input FILE]         raw broker op (rarely needed); 'api OP --help' lists its params"],
]
const LINE = (u: string) => `  supermux ${u}`
const FULL_REF = "supermux — the whole reference (you are signed in as this session; nothing else to read):\n" +
  REF.filter(([n, v]) => n !== "browser" || v === "").map(([, , u]) => LINE(u)).join("\n") +
  "\nAll commands: --json for JSON (--json a,b picks fields); '-' as TEXT reads stdin; <cmd> --help adds one example.\n" +
  "Background work (delegate, council, msg replies) arrives in your inbox as new turns: never wait or poll for it.\n" +
  "Outside any session (a timer, a script) it acts as you: session ls/show/find/read, msg, memory search, port ls.\n" +
  "Exit: 0 ok, 1 failed, 2 usage, 3 not found, 4 denied, 5 broker unreachable."
const CARD_RULES = `Page rules: one self-contained page (inline CSS/JS; CDN libraries fine; no local files, localhost or localStorage).
Colours only from var(--sm-fg) var(--sm-muted-fg) var(--sm-card) var(--sm-border) var(--sm-muted) var(--sm-primary)
var(--sm-chart-1..5). No background on html/body. Fluid width (390-720 px); charts a fixed px height; no vh.
A <button onclick="supermux.send('text')"> sends that text to you as the user's reply.
Prints 'shown', or the problems: then the user saw nothing; fix and show again. Use a card when numbers or options have
a shape worth seeing, and answer in a sentence beside it. Not for a plain fact, code, or an image (attach a PNG).`

/** `supermux applet --help`: the bench stand-in's text (#117: 33 agent runs, 31 passes, 0 wrong moves) + its 4 fixes. */
const APPLET_HELP = `supermux applet — applets: small personal web tools that supermux runs for the user (boards, trackers,
dashboards). An applet is NOT a project's product app: it lives in its own folder that supermux owns, runs whether
or not any chat is open, and shows up in the Applets grid on every paired device.

  supermux applet list                          every applet: name, state, link
  supermux applet info APPLET                   folder, applet.json, jobs, secrets, backups, link
  supermux applet new APPLET [--from DIR] [--title T]
                                                create an applet (empty static template, or adopt an existing
                                                folder with --from: copied in, git history kept). It gets a
                                                .gitignore for data/ and its own git identity.
  supermux applet restart APPLET                restart its server after you change code (static files in
                                                public/ need no restart)
  supermux applet logs APPLET [--job NAME] [--lines N]   server output, or a job's last runs
  supermux applet run APPLET JOB                run one of its jobs now; prints its output and exit code
  supermux applet backup APPLET [-m WHY]        copy its data/ to a new read-only backup. Run this before a
                                                risky data change (migration, bulk edit, import).
  supermux applet widget show APPLET            draw every size of its phone widget, light and dark, into a page
                                                you can open or screenshot (look at it before you ship)
  supermux applet widget check APPLET           what is wrong with its widget (exit 1 when anything is)
  supermux applet widget changed APPLET         tell phones to redraw it now (same as POST /applet-api/widget)
  supermux applet widget run APPLET ACTION [JSON]   run a widget button's action as a tap would
  supermux applet APPLET CMD …                  the applet's own command (its applet.json "bin")

Examples:
  supermux applet new job-tracker --title "Job tracker"
  supermux applet new issues --from ~/projects/issues
  supermux applet restart job-tracker
  supermux applet logs job-tracker --job gmail
  supermux applet run job-tracker gmail
  supermux applet backup job-tracker -m "before the status migration"

Changing an applet: edit the files in its folder directly and commit with git, then
\`supermux applet restart APPLET\` if it has a server. A restarted server keeps running after the command
returns; check it with \`supermux applet logs APPLET\`.

applet.json:
  { "title": "…", "icon": "public/icon.svg",
    "run": "python3 server.py",          # how to start its server, any language; omit for a static applet
    "jobs": [{ "name": "sync", "every": "30m", "run": "python3 jobs/sync.py" }],
    "secrets": ["SOME_API_KEY"],         # names only (or {"name": "…", "label": "Gmail sign-in"})
    "ownerOnly": ["/api/settings"],      # paths only the user's own devices may open
    "widget": { "data": "/widget.json" } } # optional: its phone widget (see "Phone widget" below)
  supermux gives the server $PORT and the applet's data dir as $DATA_DIR (= <folder>/data). A static applet's
  public/ is served at its link, and it keeps data with the built-in data API, relative to its page:
  fetch("api/collections/books/records") (GET ?field=value&sort=-created, POST, and records/ID for GET, PATCH,
  DELETE; api/collections/books/events streams changes), api/kv/KEY (any JSON) and api/files/PATH (bytes), all
  stored in data/. Every request through the link carries X-Mux-Via (device:<id> or
  agent:<session>) and X-Mux-Via-Sig, the hex HMAC-SHA256 of X-Mux-Via with $MUX_VIA_KEY. For ownerOnly paths
  your server must ALSO refuse requests without a valid signature over a device:… value: agents on this
  machine can reach $PORT directly.

Backups: nightly automatic (about two weeks kept), plus \`backup\`. They are plain read-only folders listed by
\`info\`. To get data back, copy back only what is missing from a backup into data/; never overwrite live data
with a whole backup (everything added since would be lost), and never edit a backup.

Page API: include <script src="_supermux/api.js"></script> (the template has it; _supermux/ is reserved), then supermux.notify(title, body, {needsYou}) (a push
to their devices; needsYou: true when it waits on them, so it still reaches someone who only wants what needs them), supermux.agent.ask(text) and supermux.save(blob, name) (these two only in supermux's applet
window, after a click). Each returns a promise of {ok, reason}.
Opening an applet loads its page afresh from the server each time, as a page in a browser: a change to its files or
its data shows on the next open (⌘R reloads an open window). Its GETs go out as "private, no-cache" with an ETag, so a
copy the device kept is reused only when the server says it is current. Ask for a file with ?v=<its hash> and it is
kept for a year without asking again: do that for scripts, styles and fonts that you rename when they change.
Notify the user from a server or job: POST $SUPERMUX_URL/applet-api/notify with header
X-Supermux-Applet-Token: $SUPERMUX_APPLET_TOKEN and {"title": "…", "body": "…", "needsYou": false} (a push to their devices).
  A tap on the notification opens THIS applet (full screen on a phone, its own window on a computer), at "path" when
  given: a place inside the applet starting with / or # ("/runs/today", "#card/42"; no "..", ≤300 characters), else its
  start page. Point it at the item the notification is about.
  Buttons: "actions": [{"action": "tested", "args": {"id": 164}}] (at most 3), each one of applet.json "widget.actions"
  (titled by its "title"; same server call as a widget button). A tap runs it on supermux without opening the app; a
  failure shows as a short follow-up notification; a "confirm": true action opens the applet at "path" to confirm instead.
  Only for applets with a server. Page API: supermux.notify(title, body, {needsYou, path, actions}).
  A wrong path or action is refused with the reason (nothing is sent).
Phone widget (Home Screen, Lock Screen, StandBy; iPhone, iPad, Android). Do it well or not at all:
  1. ONE JOB: the one thing the user glances at (what waits for them, today's progress). Most people keep only
     0-2 widgets: one good widget beats one of every size.
  2. NATIVE FIRST: words and numbers are real text the phone draws (crisp, dark mode, VoiceOver, larger text).
     Draw only what text can't say (a chart, a funnel, a scene), and give every drawing a "label".
  3. BIGGER SIZES ADD DETAIL, never padding: small = one number; medium = the number + the items; large = + a
     chart. Never a whole app in a widget.
  4. Every row opens its item ("href": "/#164"); a button does a real action, not "open the app". Anything hard to
     undo gets "confirm": true (the tap opens the applet to confirm instead).
  5. Look before you ship: supermux applet widget show APPLET, then check.
  applet.json: "widget": { "data": "/widget.json", "accent": "#2f9e8c",
      "actions": { "tested": { "title": "Tested", "path": "/api/issues/{id}/tested" } } }
    An action is a POST (or "method": "PUT"/"DELETE") to your server, {id} filled from the button's args, body
    {"action", "args"}, with X-Mux-Via: supermux:widget-action (signed like any X-Mux-Via) and X-Mux-Actor.
    Answer 204, or 200 with your new widget document so the phone redraws at once. Static applets can't have actions.
  /widget.json (a file in public/, or your server's route; re-read every 15 minutes and after every action) is a
  LAYOUT TREE (format 3; the full reference is docs/applets/widgets-v3.md in the supermux repo):
    { "v": 3, "href": "/#board", "label": "2 issues to test",
      "theme": { "accent": "#5b6ee1", "surface": "plain" },        surface: plain | tint | accent | gradient (+ "gradient": ["#a", "#b"])
      "body": NODE,                                                  one layout for every size, or per size:
      "layouts": { "small": NODE, "medium": NODE, "large": NODE, "xlarge": NODE (iPad), "slim": NODE (2×1/4×1), "tall": NODE (2×4) },
      "lock": { "circular": NODE, "rectangular": NODE, "inline": "2 to test" } }
    Layout: col / row {children, gap?, align?, justify?} · stack {children} (layers) · spacer {size?} · divider.
    Content: text {text | runs: [{text, role?, color?}] | time: {to, style: relative|timer|clock}, role?, color?, lines?} ·
    icon {name, color?, circle?} · chip {text, icon?, color?} · bar {segments: [{value, label, color}], legend?} ·
    gauge {value 0-1, text?, sub?, icon?} · chart {kind: bars|line|area, values: [n…], labels?, highlight?: "last"} ·
    list {rows: [{lead?: {icon|avatar|time|dot}, tag?, title, sub?, value?, chip?, button?, href?}], lines?, more?: "+{n} more", total?} (≤8) ·
    button {title?, icon?, action, args?, style?: tint|fill|plain} · toggle {title, on, action, args?} · image {src} ·
    draw {view: [w, h], ops: [{path|rect|circle|line|text|group …, fill?, stroke?, w?}], label} (gradients:
    {"linear": [x1,y1,x2,y2], "stops": ["accent", "accent/0.2"]}) · svg {svg: "<svg…>", label} (turned into a drawing).
    Every node may have: priority (dropped first, lowest first, when the size is too small: give a priority to
    everything that is nice-to-have), when {minW, maxW, minH, maxH, from, until}, grow, w, h, pad, bg, radius, href, action, args,
    tint: "accent" (what takes the colour in the phone's tinted and clear looks), label.
    Text roles: display (the one big number) · big · title · headline · body · sub · caption · label (small caps) · mono.
    Colours: accent text text2 text3 fill sep good bad warn surface, or #rrggbb, each with an optional /0.3.
    Icons: tray question flask play check clock eye heart film briefcase send x bolt bike mountain flame calendar up
    down chevron sparkle timer star bell person chart dot.
    Lists fill the room they have and drop rows from the bottom; "more" says how many are hidden.
  TIME: a widget changes by itself, with no reload, when nodes carry "when": {"from": ISO, "until": ISO} (shown from
    "from" up to, not at, "until"; ISO with a zone, e.g. 2026-12-03T10:30:00+03:00). Put what is true at each moment in
    ONE document: {"type": "text", "text": "Now: Standup", "when": {"until": "…10:30…"}} and
    {"type": "text", "text": "Next: Design review", "when": {"from": "…10:30…", "until": "…11:00…"}}. The phones switch at
    exactly those times (iPhone: timeline entries; Android: an alarm), up to 48 moments, the next 24 h on iPhone. For a
    countdown use text "time" (it ticks by itself). Still say "widget changed" when your DATA changes.
  The older formats still work: {"v": 2, "layouts": {…blocks…}} and {"value": "3", "label": "open", "lines": ["…"]}.
  After a change: supermux applet widget changed APPLET, or POST $SUPERMUX_URL/applet-api/widget with the
  X-Supermux-Applet-Token header, so widgets update now.

Secrets: only the user can set secret values, on the applet's page. Declare the name in applet.json "secrets"
and ask them to fill it in. You cannot read or set values.
Owner only (refused here): deleting an applet, secret values.`

const BROWSER_NOTE = `Every command acts on the user's REAL tabs with their sign-ins, visibly ("<you> is using this tab · Take over · Stop").
Read first, then act by ref; refs die when the page changes. Ask with 'browser ask' before anything you would not
do without asking (paying, signing in, sending, deleting, changing an account).
Exit: 0 ok · 1 failed · 2 usage · 3 no such tab/ref/device · 4 the user said no or pressed Stop (wait for their next
message) · 5 broker unreachable · 6 the page changed: read again · 7 paused, the user has the tab: wait --handback
· 8 timed out · 9 tab asleep: the device is offline or the app is in the background.`

export function helpText(noun = "", verb?: string): string {
  if (!noun || noun === "help") return FULL_REF
  if (noun === "browser" && !verb) return REF.filter(([n, v]) => n === "browser" && v).map(([, , u]) => LINE(u)).join("\n") + "\n" + BROWSER_NOTE
  if (noun === "applet") return APPLET_HELP
  if (noun === "card") return LINE(REF.find(([n, v]) => n === "card" && v === "show")![2].replace(/; 'card --help' has the page rules/, "")) + "\n" + CARD_RULES + "\nExample:\n  supermux card show chart.html --title \"Rides\""
  const rows = REF.filter(([n]) => n === noun)
  const pick = verb ? rows.filter(([, v]) => v === verb) : rows
  const use = pick.length ? pick : rows
  if (!use.length) return FULL_REF
  const ex = use.map(([, , , e]) => e).filter(Boolean)
  return use.map(([, , u]) => LINE(u)).join("\n") + (ex.length ? `\nExample${ex.length > 1 ? "s" : ""}:\n` + ex.map((e) => `  ${e}`).join("\n") : "")
}

const OUTBOUND = new Set(["attach", "show_html", "react", "edit_message", "download_attachment"])
const BOOL = new Set(["json", "interrupt", "stop-now", "public", "all", "help", "h", "yes", "new", "mine", "peek", "refresh"])
const MULTI = new Set(["member", "f", "file", "choice"])
/** #191: `browser` flags that take no value (read --text is one; wait --text T is not). */
const browserBools = (verb?: string) => new Set(["focus", "double", "right", "submit", "clear", "full", "idle", "handback", ...(verb === "read" ? ["text"] : [])])
/** Output field names, so `--json id` is a field list and `--json codex` is not. */
const FIELDS = new Set(["id", "name", "agent", "model", "state", "workdir", "mute", "parent", "children", "council", "status", "created_at", "snippet", "path", "heading", "scope", "url", "port", "public", "session", "messages", "session_id"])

/** Runs one `supermux <noun> …` command; returns the exit code. */
export async function runAgentCli(argv: string[], io: AgentCliIo): Promise<number> {
  const flags: Record<string, string | boolean | string[]> = {}
  const pos: string[] = []
  const usage = (msg: string, line?: string): never => { io.err(`supermux: ${msg}`); if (line) io.err(`usage: supermux ${line}`); throw new Exit(2) }
  const extraBool = argv[0] === "browser" ? browserBools(argv[1]) : new Set<string>()
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]!
    if (a === "-" || !a.startsWith("-") || /^-\d/.test(a)) { pos.push(a); continue }
    const [k0, inline] = a.replace(/^--?/, "").split(/=(.*)/s)
    const k = k0 === "m" ? "message" : k0!
    // --json takes an optional field list ("id,name", or one known field), never a query word or a command
    const next = argv[i + 1] ?? ""
    const takesValue = (!BOOL.has(k) && !extraBool.has(k)) || (k === "json" && /^[a-z_]+(,[a-z_]+)*$/.test(next) && (next.includes(",") || FIELDS.has(next)))
    const v = inline !== undefined ? inline : takesValue ? argv[++i] : true
    if (v === undefined) usage(`--${k} needs a value`)
    if (MULTI.has(k)) ((flags[k] ??= []) as string[]).push(String(v))
    else flags[k] = v as string | boolean
  }
  const json = flags.json !== undefined && flags.json !== false
  const fields = typeof flags.json === "string" ? flags.json.split(",") : undefined
  const str = (k: string) => (typeof flags[k] === "string" ? (flags[k] as string) : undefined)
  const num = (k: string) => (str(k) !== undefined && Number.isFinite(Number(str(k))) ? Number(str(k)) : undefined)
  const text = (v: string | undefined) => (v === "-" ? io.stdin() : v)
  const [noun = "", verb, ...rest] = pos
  const help = (topic: string, v?: string): never => { io.out(helpText(topic, v)); throw new Exit(0) }

  // On Windows: the AF_UNIX file, then the pre-#156 named pipe (a broker that has not restarted onto #156 serves only it).
  // Inside a session: its own socket (MUX_SESSION_ID). Outside any session (a timer, a script, a terminal): the operator
  // socket, which acts as the machine's owner (#156). The sockets dir: MUX_SOCKETS_DIR, else the broker's default.
  const socketsDir = io.env.MUX_SOCKETS_DIR || io.socketsDir || SOCKETS_DIR
  const socks = io.env.MUX_SESSION_ID ? localEndpoints(io.env.MUX_SESSION_ID, { socketsDir }) : [localEndpoint(OPERATOR_ENDPOINT_ID, { socketsDir })]
  const sock = socks[0]
  async function call(name: string, args: Record<string, unknown>, timeoutMs?: number): Promise<any> {
    if (!sock) { io.err("supermux: no broker socket"); throw new Exit(5) }
    let r: CallResult | "unreachable" | "timeout" = "unreachable"
    for (const endpoint of socks) {
      r = await callOn(endpoint, name, args, timeoutMs)
      if (r !== "unreachable") break
    }
    return settle(r)
  }
  function callOn(endpoint: string, name: string, args: Record<string, unknown>, timeoutMs?: number) {
    return new Promise<CallResult | "unreachable" | "timeout">((res) => {
      const s = connect(endpoint)
      let buf: Buffer = Buffer.alloc(0)
      const timer = setTimeout(() => { s.destroy(); res("timeout") }, timeoutMs ?? io.timeoutMs ?? 30_000)
      s.on("error", () => { clearTimeout(timer); res("unreachable") })
      s.on("connect", () => s.write(encodeFrame({ kind: OUTBOUND.has(name) ? "outbound" : "orchestration", call_id: `cli-${process.pid}-${Date.now()}`, op: { name, args } })))
      s.on("data", (c: Buffer) => {
        buf = Buffer.concat([buf, c])
        const { messages, rest: left } = decodeFrames(buf)
        buf = left
        for (const m of messages as any[]) if (m?.kind === "result") { clearTimeout(timer); s.end(); res({ ok: !!m.ok, value: m.value, error: m.error, code: m.code, hint: m.hint }) }
      })
    })
  }
  function settle(r: CallResult | "unreachable" | "timeout"): any {
    if (r === "unreachable" || r === "timeout") { io.err(`supermux: the broker ${r === "timeout" ? "did not answer" : "is unreachable"} (${sock})`); throw new Exit(5) }
    if (!r.ok && r.code) {
      // #79: ops that say why (room …): the code picks the exit, and --json carries it for an Agent to branch on.
      const e = String(r.error ?? "failed")
      const exit = CODE_EXIT[r.code] ?? 1
      io.err(json ? JSON.stringify({ error: { code: r.code, message: e, ...(r.hint ? { hint: r.hint } : {}) } }) : `supermux: ${e}${r.hint ? ` (${r.hint})` : ""}`)
      throw new Exit(exit)
    }
    if (!r.ok) {
      const e = String(r.error ?? "failed")
      const code = /unknown session|no such|not found|no proxy/i.test(e) ? 3 : /permission denied|can only|only agents|not allowed/i.test(e) ? 4 : 1
      io.err(json ? JSON.stringify({ error: { code: ["", "failed", "", "not_found", "denied"][code], message: e } }) : `supermux: ${e}`)
      throw new Exit(code)
    }
    return r.value
  }

  const pick = (o: any) => (fields ? Object.fromEntries(fields.map((f) => [f, o?.[f] ?? null])) : o)
  const out = (value: unknown, human: () => void) => { if (json) io.out(JSON.stringify(Array.isArray(value) ? value.map(pick) : pick(value), null, 1)); else human() }
  const table = (rows: any[], cols: Array<[string, string]>) => {
    if (!rows.length) { io.out("(none)"); return }
    const w = cols.map(([k, h]) => Math.max(h.length, ...rows.map((r) => String(r[k] ?? "").length)))
    io.out(cols.map(([, h], i) => h.padEnd(w[i]!)).join("  ").trimEnd())
    for (const r of rows) io.out(cols.map(([k], i) => String(r[k] ?? "").padEnd(w[i]!)).join("  ").trimEnd())
  }
  /** Every row the same shape: an agent reads the fields from the first row. */
  const sessionRow = (s: any) => ({ id: s.id, name: s.name, agent: s.agent ?? null, model: s.model ?? null, state: s.state ?? null, workdir: s.workdir ?? null, mute: s.mute ?? false, parent: s.parent ?? null, children: s.children ?? [], council: s.council ?? null })
  let sessionsCache: any[] | undefined
  const sessions = async () => (sessionsCache ??= ((await call("list_sessions", {})) as any[]).map(sessionRow))
  async function resolveSession(ref: string): Promise<string> {
    const all = await sessions()
    const hit = all.find((s) => s.id === ref) ?? all.find((s) => ref.length >= 6 && s.id.startsWith(ref))
      ?? all.find((s) => s.name === ref) ?? all.find((s) => s.name.toLowerCase() === ref.toLowerCase())
    if (hit) return hit.id
    const near = all.filter((s) => s.name.toLowerCase().includes(ref.toLowerCase()))
    if (near.length === 1) return near[0].id
    io.err(`supermux: no session '${ref}'${near.length ? ` (more than one matches: ${near.map((s) => s.name).join(", ")})` : " (supermux session ls --all lists them)"}`)
    throw new Exit(3)
  }
  const local = (p: string) => resolve(io.cwd, p)

  try {
    if (!noun || noun === "help") help(verb ?? "", rest[0])
    if (flags.help || flags.h) help(noun === "s" ? "session" : noun, verb)
    switch (noun) {
      case "session": case "s": {
        switch (verb) {
          case "ls": case "list": {
            let v = await sessions()
            if (!flags.all) v = v.filter((s) => s.state !== "archived")
            if (str("state")) v = v.filter((s) => s.state === str("state"))
            out(v, () => table(v.map((s) => ({ ...s, id: s.id.slice(0, 8) })), [["id", "ID"], ["name", "NAME"], ["agent", "AGENT"], ["model", "MODEL"], ["state", "STATE"], ["workdir", "WORKDIR"]]))
            return 0
          }
          case "show": {
            if (!rest[0]) usage("which session?", "session show SESSION")
            const id = await resolveSession(rest[0]!)
            const v = (await sessions()).find((s) => s.id === id)
            out(v, () => io.out(Object.entries(v).map(([k, x]) => `${k}: ${typeof x === "string" ? x : JSON.stringify(x)}`).join("\n")))
            return 0
          }
          case "find": {
            if (!rest.length) usage("find what?", "session find QUERY")
            const v = ((await call("find_sessions", { query: rest.join(" "), agent: str("agent"), since: str("since"), limit: num("limit") })) as any[])
              .map((h) => ({ id: h.id, name: h.name, agent: h.agent ?? null, status: h.status ?? null, workdir: h.workdir ?? null, created_at: h.created_at ?? null, snippet: h.snippet ?? null }))
            out(v, () => table(v.map((s) => ({ ...s, id: s.id.slice(0, 8), created_at: String(s.created_at ?? "").slice(0, 10), snippet: String(s.snippet ?? "").replace(/\s+/g, " ").slice(0, 60) })), [["id", "ID"], ["name", "NAME"], ["agent", "AGENT"], ["status", "STATUS"], ["created_at", "CREATED"], ["snippet", "MATCH"]]))
            return 0
          }
          case "read": {
            if (!rest[0]) usage("which session?", "session read SESSION [--grep TEXT]")
            const id = await resolveSession(rest[0]!)
            const v = await call("read_session", { session_id: id })
            const msgs: any[] = Array.isArray(v?.messages) ? v.messages : []
            let lines = typeof v === "string" ? v.split("\n") : msgs.map((m) => `${String(m.ts ?? "").slice(0, 16)} ${m.direction === "inbound" ? (m.channel === "inbox" ? "session" : "user") : "agent"}: ${String(m.text ?? "").replace(/\s+/g, " ")}`)
            if (str("grep")) lines = lines.filter((l) => l.toLowerCase().includes(str("grep")!.toLowerCase()))
            if (num("limit")) lines = lines.slice(-num("limit")!)
            out(typeof v === "string" ? lines : { session_id: id, messages: str("grep") ? msgs.filter((m) => String(m.text ?? "").toLowerCase().includes(str("grep")!.toLowerCase())) : msgs }, () => io.out(lines.length ? lines.join("\n") : "(no messages)"))
            return 0
          }
          case "spawn": {
            if (!rest[0]) usage("in which folder?", "session spawn DIR [--name N] [--agent A]")
            const v = await call("spawn_session", { workdir: local(rest[0]!), name: str("name"), agent: str("agent"), model: str("model"), effort: str("effort") })
            const next = `Brief it with: supermux msg ${JSON.stringify(v?.name ?? v?.id)} "…"`
            out({ ...v, next }, () => io.out(`started ${v?.name ?? ""} (${v?.id ?? v?.session_id}). ${next}`))
            return 0
          }
          case "kill": {
            if (!rest[0]) usage("which session?", "session kill SESSION")
            const id = await resolveSession(rest[0]!)
            await call("kill_session", { id })
            out({ killed: id }, () => io.out(`killed ${id}`))
            return 0
          }
          case "rename": {
            if (!rest.length) usage("to what?", "session rename NAME")
            const v = await call("rename_session", { name: rest.join(" ") })
            out(v ?? { name: rest.join(" ") }, () => io.out(`renamed to ${rest.join(" ")}`))
            return 0
          }
          case "models": {
            const v = await call("list_models", { ...(rest[0] ? { agent: rest[0] } : {}), ...(flags.refresh ? { refresh: true } : {}) })
            out(v, () => { for (const a of v?.agents ?? []) io.out(`${a.agent}${a.ready === false ? " (not ready)" : ""}: access ${(a.access ?? []).map((m: any) => `${m.id} (${m.level})`).join(", ")}; models ${(a.models ?? []).map((m: any) => m.id).join(", ")}`) })
            return 0
          }
          default: help("session", verb)
        }
      }
      // eslint-disable-next-line no-fallthrough
      case "msg": {
        const body = text(pos[pos.length - 1])
        const refs = pos.slice(1, -1)
        if (!refs.length || !body) usage("who to, and what?", "msg SESSION... TEXT|-")
        const to: string[] = []
        for (const r of refs) to.push(await resolveSession(r))
        const v = await call("message_session", { to, text: body, interrupt: !!flags.interrupt, ...(flags["stop-now"] ? { stop_now: true } : {}) })
        out(v ?? { sent: to }, () => io.out(`sent → ${to.length} session${to.length > 1 ? "s" : ""}. A reply arrives in your inbox as a new turn; no need to wait.`))
        return 0
      }
      case "delegate": {
        const task = text(verb)
        if (!task || !str("agent") || !str("access")) usage("TASK, --agent and --access are required (access ids: supermux session models)", "delegate TASK|- --agent A --access ID")
        const v = await call("delegate", { task, agent: str("agent"), access: str("access"), checkout: str("checkout") ?? "shared", model: str("model"), effort: str("effort"), title: str("title") })
        out({ ...v, note: ASYNC }, () => io.out(`started ${v?.name ?? ""} (${v?.session_id ?? v?.id ?? ""}).\n${ASYNC}`))
        return 0
      }
      case "council": {
        const members = ((flags.member as string[] | undefined) ?? []).map((m) => { const [agent, access, model, effort] = m.split(":"); return { agent, access, ...(model ? { model } : {}), ...(effort ? { effort } : {}) } })
        if (verb === "start") {
          const q = text(rest[0])
          if (!q || !members.length) usage("a QUESTION and at least one --member AGENT:ACCESS", "council start QUESTION --member AGENT:ACCESS...")
          const v = await call("council", { question: q, members, checkout: str("checkout") ?? "shared" })
          out({ ...v, note: ASYNC }, () => io.out(`council started.\n${ASYNC}`))
          return 0
        }
        const ops: Record<string, [string, () => Record<string, unknown>]> = {
          round: ["council_round", () => ({ council: rest[0], focus: rest.slice(1).join(" ") })],
          add: ["council_add", () => ({ council: rest[0], members, checkout: str("checkout") ?? "shared" })],
          remove: ["council_remove", () => ({ council: rest[0], letter: rest[1] })],
          end: ["council_end", () => ({ council: rest[0], verdict: rest.slice(1).join(" ") })],
        }
        if (!verb || !ops[verb] || !rest[0]) help("council")
        const [op, args] = ops[verb!]!
        const v = await call(op, args())
        out(v ?? { ok: true }, () => io.out(verb === "end" ? "council ended" : `done. ${ASYNC}`))
        return 0
      }
      case "card": {
        if (verb === "show") {
          if (!rest[0] || !str("title")) usage("a FILE (or -) and --title are required", "card show FILE|- --title T")
          let html: string
          try { html = rest[0] === "-" ? io.stdin() : readFileSync(local(rest[0]!), "utf8") }
          catch { io.err(`supermux: can't read ${local(rest[0]!)}: no such file`); throw new Exit(3) }
          const v = await call("show_html", { title: str("title"), html, ...(num("height") ? { height: num("height") } : {}) })
          // The broker answers in a sentence: "shown…", or "not shown — fix the page…" and one "- problem" per line.
          const said = typeof v === "string" ? v : Array.isArray(v?.problems) && v.problems.length ? `not shown:\n${v.problems.map((p: string) => `- ${p}`).join("\n")}` : "shown"
          const shown = !/^not shown/i.test(said)
          const problems = shown ? [] : said.split("\n").filter((l) => l.startsWith("- ")).map((l) => l.slice(2))
          out({ shown, problems, text: said }, () => io.out(shown ? said : `NOT shown, the user saw nothing. Fix the page and run supermux card show again:\n${problems.map((p) => `- ${p}`).join("\n")}`))
          return shown ? 0 : 1
        }
        if (verb === "walkthrough") {
          if (!rest[0]) usage("which FILE.json?", "card walkthrough FILE.json")
          const v = await call("walkthrough", JSON.parse(readFileSync(local(rest[0]!), "utf8")))
          out(v ?? { ok: true }, () => io.out(typeof v === "string" ? v : JSON.stringify(v, null, 1)))
          return 0
        }
        help("card")
      }
      // eslint-disable-next-line no-fallthrough
      case "attach": {
        const files = pos.slice(1)
        if (!files.length) usage("which files?", "attach FILE... [-m CAPTION]")
        const abs = files.map(local)
        await call("attach", { files: abs, ...(str("message") ? { text: str("message") } : {}) })
        out({ sent: abs }, () => io.out(`sent ${abs.length} file${abs.length > 1 ? "s" : ""}`))
        return 0
      }
      case "file": {
        if (verb !== "get" || !rest[0]) usage("which file id?", "file get FILE_ID")
        const v = await call("download_attachment", { file_id: rest[0] })
        const path = typeof v === "string" ? v : v?.path
        out({ path }, () => io.out(String(path)))
        return 0
      }
      case "port": {
        if (verb === "ls") {
          const v = ((await call("list_proxies", {})) as any[]).map((p) => ({ name: p.domain, port: p.port, public: !!p.isPublic, url: p.url ?? null, session: p.sessionName ?? null }))
          out(v, () => table(v.map((p) => ({ ...p, public: p.public ? "public" : "paired only" })), [["name", "NAME"], ["port", "PORT"], ["public", "ACCESS"], ["session", "SESSION"], ["url", "URL"]]))
          return 0
        }
        if (verb === "expose") {
          if (!rest[0] || !Number(rest[0])) usage("which port?", "port expose PORT [--name SLUG] [--public]")
          const v = await call("expose_port", { port: Number(rest[0]), ...(str("name") ? { domain: str("name") } : {}), public: !!flags.public })
          out(v, () => io.out(`${v.url}   (${v.isPublic ? "public: anyone with the link" : "paired devices only"})`))
          return 0
        }
        if (verb === "public" || verb === "private") {
          if (!rest[0]) usage("which link?", `port ${verb} SLUG   (names: supermux port ls)`)
          const v = await call("set_proxy_public", { domain: rest[0], public: verb === "public" })
          out(v, () => io.out(`${rest[0]} is now ${verb === "public" ? "public: anyone with the link" : "paired devices only"}`))
          return 0
        }
        if (verb === "unexpose") {
          if (!rest[0]) usage("which link?", "port unexpose SLUG")
          await call("unexpose_port", { domain: rest[0] })
          out({ removed: rest[0] }, () => io.out(`removed ${rest[0]}`))
          return 0
        }
        help("port", verb)
      }
      // eslint-disable-next-line no-fallthrough
      case "memory": {
        if (verb !== "search" || !rest.length) help("memory")
        const v = ((await call("memory_search", { query: rest.join(" "), ...(num("limit") ? { limit: num("limit") } : {}) })) as any[])
          .map((h) => ({ path: h.path ?? h.file ?? null, heading: h.heading ?? null, scope: h.scope ?? null, snippet: h.snippet ?? null }))
        out(v, () => { if (!v.length) io.out("(no hits)"); for (const h of v) io.out(`${h.path} · ${h.heading}\n  ${String(h.snippet ?? "").replace(/\n/g, "\n  ")}\n`) })
        return 0
      }
      case "browser": {
        // #191. The broker routes to the device with the tab; the app acts, shows it and answers.
        if (!verb || verb === "help") help("browser")
        const tab = str("tab")
        const T = tab ? { tab } : {}
        const need = (v: string | undefined, what: string, line: string): string => { if (!v) usage(`${what}?`, line); return v! }
        const line = (v: string) => REF.find(([n, w]) => n === "browser" && w === v)?.[2] ?? `browser ${v}`
        const b = async (v: string, args: Record<string, unknown>) => call(`browser_${v}`, args, verbTimeoutMs(v, args) + 15_000)
        const say = (v: any) => out(v, () => io.out(typeof v === "string" ? v : typeof v?.summary === "string" ? v.summary : typeof v?.text === "string" ? v.text : JSON.stringify(v, null, 1)))
        switch (verb) {
          case "tabs": {
            const v = (await call("browser_tabs", {})) as any[]
            out(v, () => table(v.map((r) => ({ ...r, device: r.device ?? "-", title: String(r.title ?? "").slice(0, 40) })), [["tab", "TAB"], ["device", "DEVICE"], ["state", "STATE"], ["title", "TITLE"], ["url", "URL"]]))
            return 0
          }
          case "open": {
            const url = need(rest[0], "which URL", line("open"))
            const v = await b("open", { url, ...(str("device") ? { device: str("device") } : {}), ...(flags.focus === true ? { focus: true } : {}) })
            out(v, () => io.out(`${v.tab}  opened on ${v.device}: ${v.url}`))
            return 0
          }
          case "navigate": { say(await b("navigate", { ...T, url: need(rest[0], "which URL", line("navigate")) })); return 0 }
          case "back": case "forward": case "reload": { say(await b(verb, T)); return 0 }
          case "close": case "release": {
            const t = rest[0] ?? tab
            const v = await call(`browser_${verb}`, t ? { tab: t } : {})
            out(v ?? { ok: true }, () => io.out(verb === "close" ? "closed" : "released"))
            return 0
          }
          case "read": {
            say(await b("read", { ...T, ...(str("scope") ? { scope: str("scope") } : {}), ...(flags.text === true ? { text: true } : {}), ...(num("limit") ? { limit: num("limit") } : {}) }))
            return 0
          }
          case "click": {
            say(await b("click", { ...T, ref: need(rest[0], "which ref", line("click")), ...(flags.double === true ? { double: true } : {}), ...(flags.right === true ? { right: true } : {}), ...(str("mod") ? { mod: str("mod") } : {}) }))
            return 0
          }
          case "type": {
            const ref = need(rest[0], "which ref", line("type"))
            const t = text(rest[1])
            if (t === undefined) usage("what text?", line("type"))
            say(await b("type", { ...T, ref, text: t, ...(flags.submit === true ? { submit: true } : {}), ...(flags.clear === true ? { clear: true } : {}) }))
            return 0
          }
          case "select": {
            const ref = need(rest[0], "which ref", line("select"))
            if (rest.length < 2) usage("which option?", line("select"))
            say(await b("select", { ...T, ref, values: rest.slice(1) }))
            return 0
          }
          case "press": { say(await b("press", { ...T, key: need(rest[0], "which key", line("press")) })); return 0 }
          case "hover": { say(await b("hover", { ...T, ref: need(rest[0], "which ref", "browser hover REF") })); return 0 }
          case "scroll": {
            const to = str("to")
            if (to && to !== "top" && to !== "bottom") usage("--to is top or bottom", line("scroll"))
            say(await b("scroll", { ...T, ...(rest[0] ? { ref: rest[0] } : {}), ...(num("by") !== undefined ? { by: num("by") } : {}), ...(to ? { to } : {}) }))
            return 0
          }
          case "upload": {
            const ref = need(rest[0], "which ref", line("upload"))
            if (rest.length < 2) usage("which files?", line("upload"))
            say(await b("upload", { ...T, ref, paths: rest.slice(1).map(local) }))
            return 0
          }
          case "screenshot": {
            const v = await b("screenshot", { ...T, ...(str("ref") ? { ref: str("ref") } : {}), ...(flags.full === true ? { full: true } : {}) })
            const file = str("o") ?? str("output") ?? join(tmpdir(), `supermux-shot-${Date.now()}.png`)
            const path = resolve(io.cwd, file)
            writeFileSync(path, Buffer.from(String(v?.png ?? ""), "base64"))
            const { png: _png, ...meta } = v ?? {}
            out({ ...meta, path }, () => io.out(path))
            return 0
          }
          case "wait": {
            const conds = ["text", "gone", "url"].filter((k) => str(k)).map((k) => [k, str(k)] as const)
            const on = [...conds.map(([k]) => k), ...(flags.idle === true ? ["idle"] : []), ...(flags.handback === true ? ["handback"] : [])]
            if (on.length !== 1) usage("wait for exactly one thing", line("wait"))
            say(await b("wait", { ...T, ...Object.fromEntries(conds), ...(flags.idle === true ? { idle: true } : {}), ...(flags.handback === true ? { handback: true } : {}), ...(num("timeout") ? { timeout: num("timeout") } : {}) }))
            return 0
          }
          case "dialog": {
            const how = rest[0]
            if (how !== "accept" && how !== "dismiss") usage("accept or dismiss?", line("dialog"))
            say(await b("dialog", { ...T, action: how, ...(rest[1] ? { text: rest.slice(1).join(" ") } : {}) }))
            return 0
          }
          case "ask": {
            const q = text(rest.join(" ") || undefined)
            if (!q) usage("what question?", line("ask"))
            const choices = (flags.choice as string[] | undefined) ?? []
            const v = await b("ask", { ...T, question: q, ...(choices.length ? { choices } : {}), ...(num("timeout") ? { timeout: num("timeout") } : {}) })
            out(v, () => io.out(String(v?.answer ?? "")))
            return 0
          }
          default: usage(`unknown: browser ${verb}`, "browser tabs|open|navigate|back|forward|reload|close|release|read|click|type|select|press|scroll|hover|upload|screenshot|wait|dialog|ask …")
        }
      }
      // eslint-disable-next-line no-fallthrough
      case "comments": {
        const map: Record<string, [string, () => Record<string, unknown>]> = {
          ls: ["browser_comments", () => ({})],
          reply: ["reply_browser_comment", () => ({ id: rest[0], text: rest.slice(1).join(" ") })],
          resolve: ["resolve_browser_comment", () => ({ id: rest[0], ...(rest[1] ? { text: rest.slice(1).join(" ") } : {}) })],
          dismiss: ["dismiss_browser_comment", () => ({ id: rest[0], ...(rest[1] ? { text: rest.slice(1).join(" ") } : {}) })],
        }
        if (!verb || !map[verb]) help("comments")
        const [op, args] = map[verb!]!
        const v = await call(op, args())
        // browser_comments answers in markdown (the user's own words); the other verbs with a value or nothing.
        out(typeof v === "string" ? { text: v } : v ?? { ok: true }, () => io.out(typeof v === "string" ? v : Array.isArray(v) ? (v.length ? JSON.stringify(v, null, 1) : "(no open comments)") : "done"))
        return 0
      }
      case "display": {
        if (verb === "start") {
          const [w, h] = (str("size") ?? "").split("x")
          const v = await call("start_display", { ...(str("provider") ? { provider: str("provider") } : {}), ...(w ? { width: Number(w) } : {}), ...(h ? { height: Number(h) } : {}) })
          out(v, () => io.out(typeof v === "string" ? v : JSON.stringify(v)))
          return 0
        }
        if (verb === "stop" && rest[0]) { await call("stop_display", { id: rest[0] }); out({ stopped: rest[0] }, () => io.out("stopped")); return 0 }
        help("display")
      }
      // eslint-disable-next-line no-fallthrough
      case "device": {
        const v = await call("list_devices", {})
        out(v, () => io.out(Array.isArray(v) && v.length ? JSON.stringify(v, null, 1) : "(no devices)"))
        return 0
      }
      case "docs": help(verb ?? "")
      // eslint-disable-next-line no-fallthrough
      case "room": {
        // #79 Channels. The broker decides everything (which rooms are yours, send vs draft vs refuse); this only
        // shapes arguments and prints the broker's own human text.
        const ROOM = (line: string): string => { if (!rest[0]) usage("which room? (supermux room ls)", line); return rest[0]! }
        const show = (v: any) => out(v?.json, () => io.out(String(v?.human ?? "")))
        switch (verb) {
          case undefined: help("room")
          // eslint-disable-next-line no-fallthrough
          case "ls": case "list": { show(await call("room_ls", rest[0] ? { room: rest[0] } : {})); return 0 }
          case "read": {
            const room = ROOM("room read ROOM [--new] [--before MSG] [--grep TEXT] [--mine] [--peek] [--limit N]")
            show(await call("room_read", { room, ...(flags.new === true ? { new: true } : {}), ...(flags.mine === true ? { mine: true } : {}), ...(flags.peek === true ? { peek: true } : {}),
              ...(str("before") ? { before: str("before") } : {}), ...(str("grep") ? { grep: str("grep") } : {}), ...(num("limit") ? { limit: num("limit") } : {}) }))
            return 0
          }
          case "send": {
            const line = "room send ROOM [TEXT|-] [--reply MSG] [--file F]... [--react EMOJI] [--edit MSG | --delete MSG] [--replace DRAFT | --withdraw DRAFT]"
            const room = ROOM(line)
            const body = text(rest[1])
            const files = ((flags.file as string[] | undefined) ?? []).map(local)
            show(await call("room_send", { room, ...(body !== undefined ? { text: body } : {}), ...(files.length ? { paths: files } : {}),
              ...Object.fromEntries(["reply", "react", "edit", "delete", "replace", "withdraw"].filter((k) => str(k)).map((k) => [k, str(k)])) }, 120_000))
            return 0
          }
          default: usage(`unknown: room ${verb}`, "room ls|read|send …")
        }
      }
      // eslint-disable-next-line no-fallthrough
      case "applet": {
        // #117. Every op goes over this session's socket, so the broker knows which session changed an applet.
        const A = (line: string): string => { if (!rest[0]) usage("which applet?", line); return rest[0]! }
        const appletRow = (a: any) => ({ name: a.name, title: a.title ?? null, state: a.state ?? null, url: a.url ?? null, needs_you: a.needs_you ?? [], error: a.error ?? null, updated_by: a.updated_by ?? null, updated_at: a.updated_at ?? null })
        switch (verb) {
          case undefined: help("applet")
          // eslint-disable-next-line no-fallthrough
          case "list": case "ls": {
            const v = ((await call("applet_list", {})) as any[]).map(appletRow)
            out(v, () => v.length ? table(v.map((a) => ({ ...a, state: a.needs_you.length ? `${a.state}, needs ${a.needs_you.join(", ")}` : a.state })), [["name", "NAME"], ["title", "TITLE"], ["state", "STATE"], ["url", "LINK"]]) : io.out("(no applets yet: supermux applet new NAME)"))
            return 0
          }
          case "info": {
            const v = await call("applet_info", { applet: A("applet info APPLET") })
            out(v, () => {
              io.out(`${v.name} — ${v.title}\nstate:   ${v.state}${v.error ? ` (${v.error})` : ""}\nlink:    ${v.url}\nfolder:  ${v.folder}\ndata:    ${v.data_dir}`)
              if (v.server) io.out(`server:  ${v.server.run} · ${v.server.state}, ${v.server.restarts} restart${v.server.restarts === 1 ? "" : "s"}`)
              io.out("jobs:    " + (v.jobs.length ? v.jobs.map((j: any) => `${j.name} every ${j.every} (last: ${j.last_run ? `${j.last_run.started_at.slice(0, 16)}, exit ${j.last_run.exit_code ?? "?"}` : "never"})`).join("; ") : "none"))
              if (v.secrets.length) io.out("secrets: " + v.secrets.map((x: any) => `${x.name} ${x.state}`).join(", ") + (v.secrets.some((x: any) => x.state !== "set") ? " (the user sets values on the applet's page)" : ""))
              if (v.bin.length) io.out(`bin:     ${v.bin.join(", ")} (supermux applet ${v.name} CMD …)`)
              io.out("backups (read-only):" + (v.backups.length ? "\n" + v.backups.map((b: any) => `  ${b.path}  ${b.kind}${b.why ? ` — ${b.why}` : ""}`).join("\n") : " none yet"))
              io.out(`applet.json: ${v.manifest ? JSON.stringify(v.manifest) : "(invalid)"}`)
            })
            return 0
          }
          case "new": {
            const name = A("applet new APPLET [--from DIR] [--title T]")
            const v = await call("applet_new", { applet: name, ...(str("from") ? { from: local(str("from")!) } : {}), ...(str("title") ? { title: str("title") } : {}) })
            out(v, () => io.out(`created applet ${v.name}\nfolder: ${v.folder}\nlink:   ${v.url}\nIt is in the Applets grid on every paired device.${v.error ? `\nbut: ${v.error}` : ""}${(v.warnings ?? []).map((w: string) => `\nwarning: ${w}`).join("")}`))
            return 0
          }
          case "restart": {
            const v = await call("applet_restart", { applet: A("applet restart APPLET") })
            out(v, () => io.out(v.server ? `${v.state === "running" ? "restarted" : "NOT running"}: ${v.name}${v.error ? ` (${v.error})` : ""}\n${v.logs ? `--- last output\n${v.logs}\n---\n` : ""}${v.note}` : v.note))
            return v.server && v.state !== "running" ? 1 : 0
          }
          case "logs": {
            const v = await call("applet_logs", { applet: A("applet logs APPLET [--job NAME]"), ...(str("job") ? { job: str("job") } : {}), ...(num("lines") ? { lines: num("lines") } : {}) })
            out(v, () => {
              if (v.runs) io.out(v.runs.length ? v.runs.map((r: any) => `--- ${r.started_at} (${r.trigger}) exit ${r.exit_code ?? "unknown"}\n${r.output || "(no output)"}`).join("\n") : `(${v.job} has not run yet: supermux applet run ${v.name} ${v.job})`)
              else io.out(v.logs || v.note || "(no output yet)")
            })
            return 0
          }
          case "run": {
            const name = A("applet run APPLET JOB")
            if (!rest[1]) usage("which job? (supermux applet info " + name + ")", "applet run APPLET JOB")
            const v = await call("applet_run", { applet: name, job: rest[1] }, 3_700_000)
            out(v, () => io.out(`${v.output}${v.output && !v.output.endsWith("\n") ? "\n" : ""}--- ${v.name}/${v.job} exited ${v.exit_code ?? "unknown"}`))
            return v.exit_code === 0 ? 0 : 1
          }
          case "backup": {
            const v = await call("applet_backup", { applet: A("applet backup APPLET [-m WHY]"), ...(str("message") ? { why: str("message") } : {}) }, 600_000)
            out(v, () => io.out(`backup of ${v.name}: ${v.path}${v.why ? ` (${v.why})` : ""}`))
            return 0
          }
          case "widget": {
            // #165: supermux applet widget show|check|changed|run APPLET [ACTION [JSON]]
            const line = "applet widget show|check|changed|run APPLET [ACTION [JSON-ARGS]]"
            const what = rest[0]
            if (!what || !["show", "check", "changed", "run"].includes(what)) usage("show, check, changed or run?", line)
            if (!rest[1]) usage("which applet?", line)
            let args: unknown = {}
            if (what === "run" && rest[3]) { try { args = JSON.parse(rest[3]) } catch { usage("the args must be JSON, e.g. '{\"id\": 164}'", line) } }
            const v = await call("applet_widget", { applet: rest[1], do: what, ...(what === "run" ? { action: rest[2] ?? "", args } : {}) }, 60_000)
            const problems = (v.problems ?? []) as string[]
            out(v, () => {
              if (what === "show") io.out(`preview: ${v.file}\n${v.note}`)
              if (what === "check") io.out(`sizes: ${(v.sizes ?? []).join(", ") || "none"}`)
              if (what === "changed") io.out(v.note)
              if (what === "run") io.out(`ran ${v.action}; the widget is now:\n${JSON.stringify(v.widget, null, 1)}`)
              if (what !== "run") io.out(problems.length ? problems.map((p) => `problem: ${p}`).join("\n") : "no problems found")
            })
            return what === "check" && problems.length ? 1 : 0
          }
          case "delete": case "rm": case "secret": case "secrets": {
            await call(`applet_${verb === "rm" ? "delete" : verb === "secrets" ? "secret" : verb}`, { applet: rest[0] ?? "" })
            return 4
          }
          default: {
            // supermux applet APPLET CMD …: the applet's own command, run here with this session's own access.
            const v = await call("applet_info", { applet: verb })
            const bins: string[] = v.bin ?? []
            if (!bins.length) { io.err(`supermux: ${v.name} has no commands of its own (applet.json "bin"); its verbs: list, info, new, restart, logs, run, backup`); return 2 }
            const [bin, args] = bins.length > 1 && rest[0] && bins.includes(rest[0]) ? [rest[0], rest.slice(1)] : [bins[0]!, rest]
            if (!io.exec) { io.err("supermux: can't run commands here"); return 1 }
            return io.exec(resolve(v.folder, bin), args, { cwd: io.cwd, env: { ...io.env, DATA_DIR: v.data_dir, APPLET_NAME: v.name } })
          }
        }
      }
      case "api": {
        const tools = listTools(false, { councilMember: true })
        if (!verb) { io.out(tools.map((t) => t.name).concat(CLI_ONLY_OPS).join("\n")); return 0 }
        const hasArgs = ((flags.f as string[] | undefined) ?? []).length > 0 || !!str("input")
        const tool = tools.find((t) => t.name === verb)
        if (flags.help || (!hasArgs && tool && ((tool.inputSchema as any).required ?? []).length)) {
          if (!tool) usage(`unknown op '${verb}'`, "api   (lists the ops)")
          const props = (tool!.inputSchema as any).properties ?? {}, req = new Set((tool!.inputSchema as any).required ?? [])
          io.out(`${verb}: ${tool!.description.split(". ")[0]}.\n` + Object.entries(props).map(([k, p]: [string, any]) => `  -f ${k}=${p.enum ? p.enum.join("|") : p.type}${req.has(k) ? "  (required)" : ""}`).join("\n"))
          return 0
        }
        const args: Record<string, unknown> = str("input") ? JSON.parse(readFileSync(local(str("input")!), "utf8")) : {}
        for (const kv of (flags.f as string[] | undefined) ?? []) { const [k, v] = kv.split(/=(.*)/s); try { args[k!] = JSON.parse(v!) } catch { args[k!] = v } }
        io.out(JSON.stringify((await call(verb, args)) ?? { ok: true }, null, 1))
        return 0
      }
      default: usage(`unknown command '${noun}'`, "help")
    }
  } catch (e) {
    if (e instanceof Exit) return e.code
    io.err(`supermux: ${e instanceof Error ? e.message : String(e)}`)
    return 1
  }
  return 0
}

/** The broker ops behind `supermux applet` (#117): socket-only, never MCP tools. */
export const APPLET_OPS = ["applet_list", "applet_info", "applet_new", "applet_restart", "applet_logs", "applet_run", "applet_backup", "applet_widget"]

/** The broker ops behind `supermux room` (#79 Channels): socket-only, never MCP tools. */
export const ROOM_OPS = ["room_ls", "room_read", "room_send"]

/** Broker ops that are not MCP tools: only the CLI calls them (listed by a bare `supermux api`). */
export const CLI_ONLY_OPS = ["list_proxies", "cli_adoption", ...APPLET_OPS, ...ROOM_OPS, ...BROWSER_OPS]

type CallResult = { ok: boolean; value?: unknown; error?: string; code?: string; hint?: string }
/** #79: machine-readable error codes → exit codes (2 usage · 3 not found · 4 denied · 1 failed). */
const CODE_EXIT: Record<string, number> = {
  usage: 2, ambiguous: 2, not_found: 3,
  read_only: 4, window_closed: 4, owner_only: 4, not_an_agent: 4, draft_closed: 4, account_logged_out: 4,
  // #191 browser: the user said no / pressed Stop; then the page changed, paused, timed out, tab asleep.
  declined: 4, stopped: 4, stale_ref: 6, paused: 7, timeout: 8, asleep: 9,
}

/** The CLI nouns `src/cli.ts` routes here (anything else is a broker subcommand). */
export const AGENT_CLI_NOUNS = new Set(["help", "--help", "-h", "session", "s", "msg", "delegate", "council", "card", "attach", "file", "port", "memory", "comments", "display", "device", "docs", "api", "applet", "room", "browser"])
