# Applet widgets v3: a layout tree that can draw almost anything

Ahmet, 2026-12-03: today's widgets (v2 blocks) all look alike, leave space empty or clip, and make agents lay out
ten sizes blind. v3 replaces the block list with a **layout tree** drawn natively on each phone, **text roles**
instead of sizes, **fitting by priority**, **charts from data**, and a **drawing surface** that accepts SVG.

The reference renderer is the web prototype `~/.mux/prototypes/widgets-v3/render.js` (link `/p/widgets-v3/`).
The phone renderers follow it; where this document and the prototype disagree, this document wins.

## 1. Transport

- An applet answers its widget path (`applet.json` `"widget"`) with a document whose `"v"` is `3`.
- The broker validates and **normalizes** it (section 6) and sends it as **`widgetDoc3`** in `GET /applets` and
  `GET /applets/<name>`. It also derives a v2 `widgetDoc` and a v1 `summary` from it, so older apps still draw
  something.
- The app copies `widgetDoc3` into the widget snapshot as `widget3` (`WidgetApplet.widget3`). A widget that finds
  `widget3` draws it and ignores `widget`; when `widget3` is absent it draws v2 as before.
- Buttons and toggles use the existing actions route (`POST /applets/<name>/widget/actions/<action> {args}`), and taps
  use the existing open-applet-at-path deep link. Nothing about actions, pushes or refresh changes.

## 2. The document (as phones receive it, after normalization)

```jsonc
{
  "v": 3,
  "title": "Issues",
  "href": "/",                    // optional: where a tap on empty space opens
  "label": "15 issues need you",  // optional: what VoiceOver/TalkBack says for the whole widget
  "theme": { "accent": "#5b6ee1", "surface": "plain" },   // surface: plain | tint | accent | gradient
                                                         // gradient adds "gradient": ["#211a45", "#4a2463"]
  "layouts": {                    // the broker fills ALL six, so a phone only indexes
    "slim": Node, "small": Node, "medium": Node, "tall": Node, "large": Node, "xlarge": Node
  },
  "lock": { "circular": Node, "rectangular": Node, "inline": "15 issues need you" },  // all three filled
  "changes": ["2026-12-03T07:30:00.000Z", …]   // present only when some "when" has from/until (section 9)
}
```

**Size class of a widget.** `w`×`h` is the widget's whole size in points (iOS) or dp (Android):

| Condition (checked in order) | Class |
|---|---|
| `h < 120` | `slim` |
| `h <= 200` and `w < 250` | `small` |
| `h <= 200` | `medium` |
| `w < 250` | `tall` |
| `w > 600` | `xlarge` |
| otherwise | `large` |

iOS families map directly: `systemSmall` to small, `systemMedium` to medium, `systemLarge` to large,
`systemExtraLarge` to xlarge.

**Content box.** Padding is 15 on iOS (16 when both sides exceed 300) and 14 on Android. A layout whose root node
has `"bleed": true` gets padding 0. In `when` conditions, `ctx.w`/`ctx.h` are the content box size.

## 3. Nodes

Every node is an object with `"type"`. These fields are common to all types, and all are optional:

| Field | Meaning |
|---|---|
| `priority` | A number. Lower is dropped first when the widget doesn't fit (section 5). No priority means the node is never dropped. |
| `when` | `{minW, maxW, minH, maxH}` against the content box, and/or `{from, until}` (ISO times): the node exists from `from` up to, but not at, `until`. When it fails, the node doesn't exist at this size or moment (section 9). |
| `tint` | `"accent"`: this node and its children take the tint colour in tinted/clear/vibrant looks (`widgetAccentable`). |
| `pad` | A number, or `[vertical, horizontal]`. |
| `bg` | A paint (section 4) behind the node. |
| `radius` | Corner radius; it also clips the children. |
| `border` | `{color: paint, w: number}`. |
| `opacity` | 0…1. |
| `grow` | `true` takes the remaining space along its parent's axis (Spacer-like weight 1). |
| `w`, `h` | A fixed width or height, in pt/dp. |
| `self` | `start`, `center`, `end` or `stretch`: its alignment across its parent's axis. |
| `label` | The accessibility label (required for `draw`). |
| `href` | A tap opens the applet at this path. |
| `action`, `args` | A tap runs the applet's widget action. |

**Layout**

- `col`: `{children: Node[], gap?: number, align?: start|center|end|stretch (default stretch), justify?: start|center|end|between}`.
  A vertical stack: VStack / Column.
- `row`: the same fields, but `align` defaults to `center`. A horizontal stack: HStack / Row. A row's children may
  shrink horizontally, and text in them truncates.
- `stack`: `{children, align?: center|stretch}`. Layers back to front: ZStack / Box. A `draw` with `fill: true`
  inside it covers the stack.
- `spacer`: `{size?}`. Flexible by default; with `size` it is a fixed gap.
- `divider`: a 1-unit line in `sep` colour.

**Content**

- `text`: `{text | runs | time, role?, color?, weight?, size?, lines? (default 1), align?: start|center|end}`.
  - `runs`: an array of `{text, role?, color?, weight?}` styled spans on one line.
  - `time`: `{to: ISO, style: relative|timer|clock}`. iOS draws it live with `Text(date, style:)`. Android uses
    `Chronometer`, or a static string recomputed on each redraw.
  - Default line limit: 1, cut with an ellipsis.
- `icon`: `{name, size? (default 14), color? (default text2), circle?: true | paint}`.
  - `circle` puts a soft circle of that colour at 16% behind the icon.
  - Names come from the fixed set in section 7.
- `chip`: `{text, icon?, color? (default accent)}`. A pill with a 14% tinted background, caption text at weight 650.
- `bar`: `{segments: [{value, label, color}], total?, thick? (default 6), legend?: true|"stack", priority?}`.
  - The track is the `fill` colour, with segments proportional to `value/total` and a 2-unit gap between them.
  - The legend is a dot, the value in bold caption, then the label in caption. It is one row (`true`) or one item
    per line (`"stack"`). In tinted looks the segments use opacities 1, 0.55, 0.3 and 0.2.
- `gauge`: `{value 0…1, text?, sub?, icon?, size? (default 54), stroke? (default 6), color? (default accent)}`.
  - A ring starts at 12 o'clock, has round caps, and its track is `text` at 10% (25% when tinted).
  - Text in the middle uses font size 0.27·size, weight 700; sub uses font size max(8, 0.15·size).
- `chart`: `{kind: bars|line|area, values: number[], labels?: string[], highlight?: "last"|index, goal?, color?, h? (default 44)}` (or `grow`).
  - The renderer owns all geometry: the y scale is 0…max(values, goal).
  - Bars: the gap is max(2, slotWidth·0.28) and the top radius is min(barWidth/2, 3). When something is
    highlighted, other bars use colour/0.35.
  - Line and area: a 2-unit round-joined stroke and a dot of radius 3 on the last point. Area adds a gradient fill
    from colour/0.45 at the top to colour/0.02.
  - Labels are 9-unit caption text in text3 under the plot, 13 units tall.
- `list`: `{rows: Row[], lines? (title line limit, default 1), subs? (default true), dense?, dividers? (default true), gap?, more?: "+{n} more", total?}`.
  - A Row is `{lead?, tag?, title, sub?, subColor?, value?, valueIcon?, valueColor?, chip?, button?, href?}`.
  - `lead` is one of `{icon, color}` (an icon in a soft circle), `{avatar: "Ab", color}` (26-unit initials circle),
    `{time: "13:00", color}` (mono text, 40 wide) or `{dot: paint}`.
  - `tag` is a prefix such as "#183", drawn in text3 before the title.
  - `button` is a ButtonRef (below), drawn compact. A list under 200 wide shows only the button's icon.
  - Each row is padded 6 vertically (4 when `dense`), with a `sep` line between rows when `dividers` is on.
  - `more`: shown under the list when rows were dropped, with `{n}` replaced by `total` minus the rows shown.
- `button`: `{title?, icon?, action, args?, style?: tint|fill|plain}`. A pill: tint is accent/0.14 with accent
  text, fill is accent with onAccent text. It runs the action.
- `toggle`: `{title, on, action, args?}`. A round check (accent fill when on) and the title, struck through when
  on. It runs the action.
- `draw`: `{view: [w, h], origin?: [x, y], fit?: contain|cover|stretch, ops: Op[], h?, grow?, fill?, label}`.
  - A vector drawing in its own coordinates (viewBox), scaled into the node's box like SVG `preserveAspectRatio`
    (`contain` = meet, `cover` = slice, `stretch` = none).
  - Without `h`, `grow` or `fill`, it keeps the aspect ratio `w/h` at full width.
- `image`: `{src (applet path), fit?, radius?, h?}`. It is fetched and cached by the app, like icons.

A ButtonRef is `{title?, icon?, action, args?, style?}`. The `action` must be declared in applet.json
`widget.actions`.

**Draw ops** (normalized by the broker):

| Op | Fields |
|---|---|
| `{path}` | `d` holds ONLY absolute `M x y`, `L x y`, `C x1 y1 x2 y2 x y` and `Z`. |
| `{rect: [x, y, w, h], r?}` | |
| `{circle: [cx, cy, r]}` | |
| `{line: [x1, y1, x2, y2]}` | |
| `{text, at: [x, y], size?, weight?, anchor?: start\|middle\|end}` | |
| `{group: Op[], matrix?: [a, b, c, d, e, f], clip?: d}` | `clip` is normalized path data like `path`. |

- **Paint on an op:** `fill` (paint, gradient or "none"; the default is `text`, or none when only `stroke` is set),
  plus `stroke`, `w` (stroke width), `cap` (round/butt/square), `join`, `dash: number[]`, `opacity` and `tint`.
- **Gradients:** `{linear: [x1, y1, x2, y2], stops: [[offset, paint], …]}` or
  `{radial: [cx, cy, r], stops: [[offset, paint], …]}`, in the drawing's own coordinates.
- **SVG input:** the agent may send `{type: "svg", svg: "<svg…>"}`. The broker converts it to `draw` (section 6),
  so phones never see `svg`.

## 4. Theme and paint

**Paint strings** are either:
- a token: `accent`, `text`, `text2`, `text3`, `fill`, `sep`, `good`, `bad`, `warn`, `info` or `surface`;
- or `#rrggbb`;
- either one optionally followed by `/alpha` (0…1), e.g. `accent/0.14`.

Aliases: `text2` = text/0.62, `text3` = text/0.38, `fill` = text/0.08, `sep` = text/0.10, `info` = accent,
`surface` = the background base colour.

**The theme.** Given `accent0` and `surface`:

1. **Base colour:**
   - iOS plain: light `#ffffff`, dark `#1c1c1e`.
   - Android plain: light `mix(#f6f7fb, accent0, .07)`, dark `mix(#1a1b21, accent0, .10)`.
   - `tint`: light `mix(#ffffff, accent0, .10)`, dark `mix(#1c1c1e, accent0, .18)`.
   - `accent`: light `accent0`, dark `mix(accent0, #000000, .45)`.
   - `gradient`: a 160° linear gradient from g0 to g1 (dark: each mixed 30% toward black); the base is the
     midpoint mix.
2. **Text colours:** `onDark = luminance(base) < 0.33`. Then `text` is `#ffffff` when onDark, otherwise `#141418`.
3. **Accent:** `readable(accent0, base, 3)`, which mixes accent0 toward white (dark base) or black (light base) in
   5% steps until the WCAG contrast is at least 3. The exception is the `accent` surface, where accent is `#ffffff`.
4. **On-accent:** `onAccent` is `#141418` when luminance(accent) > 0.45, otherwise `#ffffff`.
5. **Tones:** `good`, `bad` and `warn` are `readable(x, base, 3)` of light `#1f9d4c` / `#d93b41` / `#d97a00`, or
   dark `#32d74b` / `#ff6961` / `#ffb340`, chosen by onDark.

**Tinted, clear and vibrant looks** (iOS accented and vibrant rendering modes, and the Lock Screen):
- The background is the system's.
- Every paint becomes white at the paint's own alpha. In a `tint: "accent"` subtree it becomes the tint colour
  instead: mark those views `widgetAccentable()`.
- A colour *fill* outside an accent subtree is softened to alpha × 0.22, so filled shapes never become solid white
  blocks. Text is never softened.
- Gradients collapse to their first stop.
- Images and draws default to `widgetAccentedRenderingMode(.accentedDesaturated)`.

**Text roles** (in pt/sp; all scale with Dynamic Type / font scale):

| Role | Size | Weight | Notes |
|---|---|---|---|
| display | 40 | 700 | Rounded design, tracking -1, tabular digits, line height 1.02 |
| big | 26 | 700 | Rounded, tracking -0.5, tabular digits |
| title | 15 | 600 | |
| headline | 13 | 600 | |
| body | 13 | 400 | |
| sub | 12 | 400 | text2 |
| caption | 11 | 500 | text2 |
| label | 10.5 | 650 | Uppercase, tracking 0.4, text2 |
| mono | 11.5 | 600 | Monospaced, tabular digits |

The default colour is `text` unless the role names one; a node's `color`, `weight` and `size` override the role.
List row titles use body at weight 500, row subs use caption, and row values use headline at weight 600 with
tabular digits.

## 5. Fitting (one layout, many sizes)

**Droppable nodes:**
- every node with `priority`;
- list rows, with implicit priority `(list.priority ?? 5) + (rowCount - i) * 0.001`, except that row 0 is never
  dropped;
- bar legend items at `(bar.priority ?? 2) - i * 0.01`;
- the whole legend at `(bar.priority ?? 2) + 0.5`.

**Overflow** means the content is taller or wider than the content box, OR a single-line `text` whose role is
display, big, title, headline or label is cut with an ellipsis. Body and caption text may be cut freely.

**The algorithm** is the reference. It is greedy and repeats while the widget overflows:
1. Take the visible droppable nodes in ascending priority order. Ties go to the later node in document order.
2. Hide the first one whose removal actually reduces the overflow, and restore the others.
3. Stop when nothing helps.

**Phones may implement it as variants.**
- Variant k is the layout with the first k nodes of that order hidden.
- iOS wraps the variants in `ViewThatFits(in: .vertical)`, cap 16.
- Android picks the first variant whose measured height fits; it measures text with `StaticLayout` at the real
  font scale.
- A list's `more` line counts the rows hidden in the variant actually shown.

## 6. What the broker guarantees (normalization)

- `v: 3`, a title, and a theme accent that is a valid `#rrggbb` (default `#5b6ee1`). Unknown node types and fields
  are dropped, with a problem reported.
- **All six layouts filled.** Each class takes its own layout, else `body`, else the nearest given one, in this
  order:

  | Class | Fallback order |
  |---|---|
  | slim | small, medium |
  | small | medium |
  | medium | small |
  | tall | large, small |
  | large | medium |
  | xlarge | large, medium |

- **The Lock Screen filled:**
  - `circular`: the first gauge in `small`, else the first display/big text.
  - `rectangular`: the title plus the first two texts.
  - `inline`: the doc's `label`, or `title`.
- **SVG converted:**
  - `svg` becomes `draw`, with a `label` required.
  - Every path, clip and SVG shape is normalized to absolute M/L/C/Z. H and V become L, Q/T/S become C, and A is
    split into ≤90° cubic arcs.
  - Transforms become `matrix`.
  - `url(#id)` paints become inline gradients (units: userSpaceOnUse; objectBoundingBox is converted to the
    shape's bounding box).
  - Unsupported elements (filters, patterns, masks, `foreignObject`, `use`, `image`) are dropped with a problem.
- **Limits:** the document is ≤ 64 KB after normalization, ≤ 400 nodes per layout, ≤ 2,000 path commands per
  draw, and ≤ 8 list rows (row titles ≤ 100 characters).
- **Problems** come back through `supermux applet widget check`, e.g. "draw needs a label", "action X isn't
  declared", "accent fails contrast in dark, using #…".

## 7. Icons

| Name | SF Symbol | Material |
|---|---|---|
| tray | tray | inbox |
| question | questionmark.circle | help |
| flask | flask | science |
| play | play.fill | play_arrow |
| check | checkmark | check |
| clock | clock | schedule |
| eye | eye | visibility |
| heart | heart.fill | favorite |
| film | film | movie |
| briefcase | briefcase | work |
| send | paperplane | send |
| x | xmark | close |
| bolt | bolt.fill | bolt |
| bike | bicycle | pedal_bike |
| mountain | mountain.2 | landscape |
| flame | flame.fill | local_fire_department |
| calendar | calendar | calendar_today |
| up | arrow.up | arrow_upward |
| down | arrow.down | arrow_downward |
| chevron | chevron.right | chevron_right |
| sparkle | sparkle | auto_awesome |
| timer | timer | timer |
| star | star.fill | star |
| bell | bell | notifications |
| person | person.fill | person |
| chart | chart.bar | bar_chart |
| dot | circle.fill | circle |

An unknown name draws `sparkle`. On Android the icons are vector drawables in the app (`res/drawable/wi_<name>.xml`).

## 8. Per-platform mapping

| Piece | iOS (SwiftUI in WidgetKit) | Android (Glance) |
|---|---|---|
| col / row / stack | VStack / HStack / ZStack (spacing, alignment) | Column / Row / Box |
| text | `Text` with `.font(.system(size:weight:design:))` scaled by `@ScaledMetric` / dynamicTypeSize | Glance `Text` with `TextStyle(fontSize in sp)` |
| icon | `Image(systemName:)` | `Image(ImageProvider(R.drawable.wi_x))` with ColorFilter |
| chip, button, toggle, list | Native views; buttons and toggles are `Button(intent:)` | Native; `actionRunCallback` |
| bar, gauge, chart | `Shape` / `Path` / `Canvas` | A bitmap drawn with `Canvas` at the measured px size; text stays native |
| draw | `Canvas` with `GraphicsContext` (`Path`, `.linearGradient`, `.radialGradient`, clip, transform) | A bitmap via `android.graphics.Canvas` (`Path`, `LinearGradient`, `RadialGradient`) |
| fitting | `ViewThatFits` over the variants | Measure the variants, pick the first that fits |

**The Android bitmap budget.** All bitmaps in one update together must stay under 6 bytes × screen pixels
(1.5 full screens of ARGB) divided by the number of sizes sent. Draw at the device's density, capped to 2×, and use RGB_565 only when opaque.

## 9. Time: a widget that changes by itself

A node's `when` may hold `from` and/or `until` (ISO 8601 times, normalized to UTC by the broker). The node exists
while `from ≤ now < until`. This is how a calendar shows "Now: Standup" until 10:30 and "Next: Design review" from
10:30 in ONE document, with no reload.

- **The broker** collects every `from`/`until` into the document's sorted `changes` list, keeping at most the first
  48. It reports a bad time, or a `from` that isn't before `until`.
- **iPhone:** the timeline provider makes one entry for now and one for each change ahead within the next 24 hours,
  in order. Each entry is drawn with that entry's date as "now". Entries cost nothing from the refresh budget, and
  WidgetKit switches at exactly those times. The timeline's reload policy stays as before.
- **Android:** after each redraw it sets ONE inexact alarm (`AlarmManager.setWindow`, RTC, a window of about
  1 minute; no exact-alarm permission) at the first change after now. When the alarm fires, it redraws the applet's
  widgets, which sets the next alarm. A redraw with no change ahead cancels the alarm.
- **Pushes stay a backup.** An applet still says "widget changed" when its data changes. Time conditions only cover
  what the applet already knows ahead of time.
- **Live text:** `text.time` (relative/timer/clock) keeps counting between changes, as before.
