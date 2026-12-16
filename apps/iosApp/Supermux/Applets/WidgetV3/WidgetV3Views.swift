//
//  WidgetV3Views.swift
//  Supermux
//
//  Widgets v3: a layout tree drawn as SwiftUI (docs/applets/widgets-v3.md, the reference is the web prototype's
//  render.js). col/row/stack are VStack/HStack/ZStack; text uses roles that follow Dynamic Type; list, bar, gauge,
//  chart, chip, button and toggle are native; draw and chart paint with Canvas. Fitting: the variants (variant k hides
//  the first k droppable nodes, section 5) go into ViewThatFits(in: .vertical), which shows the first that fits.
//  Buttons and toggles run the applet's action (RunWidgetActionIntent, exactly as v2's); taps with `href` open the
//  applet there, as v2 rows do.
//
//  Compiled into BOTH the app and the widget extension (see project.yml).
//

import AppIntents
import SwiftUI
import WidgetKit

/// Where a widget's taps go.
struct W3Target {
    var host: String
    var applet: String
    /// Actions that the applet confirms itself: the tap opens it instead of running them.
    var confirm: [String] = []
    var docHref: String?
    /// Rows and nodes may link to their own place (not in a small widget: it has one link).
    var links: Bool

    func open(_ at: String?) -> URL? { AppletSnapshot.url(host: host, name: applet, at: at) }
}

/// Everything a node needs from above it.
struct W3Ctx {
    var theme: W3Theme
    var target: W3Target
    var scale: CGFloat
    /// The content box (for `when`).
    var boxW: CGFloat
    var boxH: CGFloat
    /// The moment drawn (for `when.from` / `when.until`): the timeline entry's date.
    var now: Date
    /// The droppable ids hidden in this variant.
    var hidden: Set<Int> = []
    /// Inside a `tint: "accent"` subtree.
    var accent = false
    /// The parent's axis: nil in a stack or at the root.
    var axis: Axis? = nil
    /// An estimate of the width this node gets (lists use it for compact buttons, draws for their height).
    var availW: CGFloat

    func paint(_ p: String?, _ role: W3Theme.Role = .fg) -> Color { theme.paint(p, accent: accent, role: role) }
    func shows(_ n: W3Node) -> Bool { !hidden.contains(n.id) && (n.when?.ok(boxW, boxH, at: now) ?? true) }
    func with(_ f: (inout W3Ctx) -> Void) -> W3Ctx { var c = self; f(&c); return c }
}

extension View {
    @ViewBuilder func w3If<V: View>(_ c: Bool, @ViewBuilder _ f: (Self) -> V) -> some View {
        if c { f(self) } else { self }
    }
}

// MARK: - The widget

private struct W3NowKey: EnvironmentKey { static let defaultValue: Date? = nil }

extension EnvironmentValues {
    /// Section 9: the moment a v3 widget is drawn for. A widget sets its timeline entry's date; nil (the app's own
    /// previews) means the wall clock when the view is built.
    var w3Now: Date? {
        get { self[W3NowKey.self] }
        set { self[W3NowKey.self] = newValue }
    }
}

/// One v3 layout drawn into the space it is given, fitted by priority.
@available(iOS 18.0, *)
struct W3LayoutView: View {
    let root: W3Node
    let theme: W3Theme
    let target: W3Target
    /// nil: the widget rule (15, 16 when both sides exceed 300, 0 when the root bleeds).
    var padding: CGFloat? = nil
    var alignment: Alignment = .topLeading
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.w3Now) private var entryDate

    var body: some View {
        let now = entryDate ?? Date()
        GeometryReader { g in
            let pad = padding ?? (root.bleed ? 0 : (g.size.width > 300 && g.size.height > 300 ? 16 : 15))
            let bw = max(0, g.size.width - 2 * pad), bh = max(0, g.size.height - 2 * pad)
            let order = root.dropOrder(w: bw, h: bh, at: now)
            let base = W3Ctx(theme: theme, target: target, scale: w3TextScale(typeSize), boxW: bw, boxH: bh, now: now, availW: bw)
            let last = min(order.count, 15)
            ViewThatFits(in: .vertical) {
                ForEach(0...last, id: \.self) { k in
                    // Too wide counts as not fitting (the last variant is shown whatever it measures).
                    W3WidthGuard(width: bw, strict: k < last) {
                        W3NodeView(n: root, ctx: base.with { $0.hidden = Set(order.prefix(k)) })
                    }
                    .frame(maxHeight: .infinity, alignment: alignment)
                }
            }
            .frame(width: bw, height: bh, alignment: alignment)
            .padding(pad)
        }
    }
}

/// Lays its content out at [width]; when the content is wider anyway (a chip or legend that can't shrink), it
/// reports an impossible height so that ViewThatFits moves on to the next variant.
@available(iOS 18.0, *)
struct W3WidthGuard: Layout {
    let width: CGFloat
    var strict = true

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let s = subviews.first?.sizeThatFits(ProposedViewSize(width: width, height: proposal.height)) else { return .zero }
        return CGSize(width: width, height: strict && s.width > width + 0.5 ? 100_000 : s.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(width: width, height: bounds.height))
    }
}

/// Text that may be cut (body, caption…): when a row measures its ideal width to decide what to drop, this text
/// asks for little, so only headings and fixed pieces make a row drop a node.
@available(iOS 18.0, *)
struct W3Cuttable: Layout {
    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let v = subviews.first else { return .zero }
        let s = v.sizeThatFits(proposal)
        return proposal.width == nil ? CGSize(width: min(s.width, 24), height: s.height) : s
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(width: bounds.width, height: bounds.height))
    }
}

/// The widget's background for a v3 document (the container background in a real widget).
@available(iOS 18.0, *)
struct W3BackgroundView: View {
    let doc: W3Doc
    @Environment(\.colorScheme) private var scheme

    var body: some View { W3Theme.make(doc, look: scheme == .dark ? .dark : .light).background }
}

// MARK: - Nodes

@available(iOS 18.0, *)
struct W3NodeView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        if ctx.shows(n) {
            let c = ctx.with {
                $0.accent = ctx.accent || n.tint
                $0.availW = max(0, (n.w ?? ctx.availW) - 2 * (n.pad?.h ?? 0))
            }
            W3Tap(n: n, ctx: c) {
                W3Content(n: n, ctx: c)
                    .w3If(n.pad != nil) { $0.padding(.vertical, n.pad!.v).padding(.horizontal, n.pad!.h) }
                    .w3If(n.w != nil || n.h != nil) { $0.frame(width: n.w, height: n.h) }
                    .w3If(n.grow) { v in
                        v.frame(maxWidth: ctx.axis == .horizontal ? .infinity : nil, maxHeight: ctx.axis == .vertical ? .infinity : nil,
                                alignment: ctx.axis == .horizontal ? .leading : .top)
                    }
                    .w3If(n.bg != nil) { $0.background(c.paint(n.bg, .fill)) }
                    .w3If(n.radius != nil) { $0.clipShape(RoundedRectangle(cornerRadius: n.radius!, style: .continuous)) }
                    .w3If(n.border != nil) { v in
                        v.overlay(RoundedRectangle(cornerRadius: n.radius ?? 0, style: .continuous).strokeBorder(c.paint(n.border!.color), lineWidth: n.border!.w))
                    }
                    .w3If(n.opacity != nil) { $0.opacity(n.opacity!) }
                    .w3If(n.selfAlign != nil) { v in
                        let a = n.selfAlign!
                        if ctx.axis == .horizontal {
                            v.frame(maxHeight: .infinity, alignment: a == "end" ? .bottom : a == "center" ? .center : .top)
                        } else {
                            v.frame(maxWidth: .infinity, alignment: a == "end" ? .trailing : a == "center" ? .center : .leading)
                        }
                    }
                    .w3If(n.tint && ctx.theme.tinted) { $0.widgetAccentable() }
                    .w3If(n.label != nil && n.kind != .draw) { $0.accessibilityLabel(Text(n.label!)) }
            }
        }
    }
}

/// A node's own tap: `action` runs the applet's action, `href` opens the applet there.
@available(iOS 18.0, *)
struct W3Tap<Content: View>: View {
    let n: W3Node
    let ctx: W3Ctx
    @ViewBuilder let content: () -> Content

    var body: some View {
        if let a = n.action {
            W3ActionWrap(ref: W3ButtonRef(title: nil, icon: nil, action: a, args: n.args, style: "plain"), ctx: ctx, content: content)
        } else if let h = n.href, ctx.target.links, let url = ctx.target.open(h) {
            Link(destination: url) { content() }
        } else {
            content()
        }
    }
}

/// Runs an action (Button(intent:), as v2), or opens the applet when the applet confirms that action itself.
@available(iOS 18.0, *)
struct W3ActionWrap<Content: View>: View {
    let ref: W3ButtonRef
    let ctx: W3Ctx
    @ViewBuilder let content: () -> Content

    var body: some View {
        if ctx.target.confirm.contains(ref.action), let url = ctx.target.open(ctx.target.docHref) {
            Link(destination: url) { content() }
        } else {
            Button(intent: RunWidgetActionIntent(host: ctx.target.host, applet: ctx.target.applet, action: ref.action, args: ref.args?.json ?? "{}")) {
                content()
            }
            .buttonStyle(.plain)
        }
    }
}

@available(iOS 18.0, *)
struct W3Content: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        switch n.kind {
        case .col: W3Col(n: n, ctx: ctx)
        case .row: W3RowStack(n: n, ctx: ctx)
        case .stack: W3StackView(n: n, ctx: ctx)
        case .spacer:
            if let s = n.size {
                switch ctx.axis {
                case .horizontal: Color.clear.frame(width: s, height: 0)
                case .vertical: Color.clear.frame(width: 0, height: s)
                default: EmptyView()
                }
            } else {
                Spacer(minLength: 0)
            }
        case .divider:
            if ctx.axis == .horizontal {
                Rectangle().fill(ctx.paint("sep")).frame(width: 1)
            } else {
                Rectangle().fill(ctx.paint("sep")).frame(height: 1)
            }
        case .text: W3TextView(n: n, ctx: ctx)
        case .icon: W3IconView(name: n.text, size: n.size ?? 14, color: n.color ?? "text2", circle: n.circle, ctx: ctx).fixedSize()
        case .chip: W3ChipView(chip: W3Chip(text: n.text ?? "", icon: n.icon, color: n.color), ctx: ctx).fixedSize()
        case .bar: W3BarView(n: n, ctx: ctx)
        case .gauge: W3GaugeView(n: n, ctx: ctx).fixedSize()
        case .chart: W3ChartView(n: n, ctx: ctx)
        case .list: W3ListView(n: n, ctx: ctx)
        case .button:
            if let b = n.button {
                W3ActionWrap(ref: b, ctx: ctx) { W3ButtonLabel(ref: b, compact: false, iconOnly: false, ctx: ctx) }.fixedSize()
            }
        case .toggle:
            if let b = n.button {
                W3ActionWrap(ref: b, ctx: ctx) { W3ToggleLabel(title: n.text ?? "", on: n.on, ctx: ctx) }
            }
        case .draw: W3DrawView(n: n, ctx: ctx)
        case .image:
            // TODO(widgets v3): images need the app to fetch and cache `src` beside the snapshot, like icons.
            EmptyView()
        }
    }
}

// MARK: Layout

private func hAlign(_ s: String?) -> HorizontalAlignment {
    switch s { case "center": return .center; case "end": return .trailing; default: return .leading }
}

private func vAlign(_ s: String?) -> VerticalAlignment {
    switch s { case "start", "stretch": return .top; case "end": return .bottom; case "baseline": return .firstTextBaseline; default: return .center }
}

@available(iOS 18.0, *)
struct W3Col: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let items = n.children.filter(ctx.shows)
        let c = ctx.with { $0.axis = .vertical }
        VStack(alignment: hAlign(n.align), spacing: n.gap ?? 0) {
            if n.justify == "center" || n.justify == "end" { Spacer(minLength: 0) }
            ForEach(items) { ch in
                W3NodeView(n: ch, ctx: c)
                if n.justify == "between" && ch.id != items.last?.id { Spacer(minLength: 0) }
            }
            if n.justify == "center" { Spacer(minLength: 0) }
        }
    }
}

@available(iOS 18.0, *)
struct W3RowStack: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let items = n.children.filter(ctx.shows)
        let gap = n.gap ?? 0
        // Widths for the children: fixed ones take theirs, growing ones share what is left.
        let fixed = items.compactMap(\.w).reduce(0, +) + gap * CGFloat(max(0, items.count - 1))
        let growers = max(1, items.filter { $0.grow && $0.w == nil }.count)
        let rest = max(0, ctx.availW - fixed) / CGFloat(growers)
        // Children with a priority also drop here when the row is too wide for them (a heading would be cut, a chip
        // wouldn't fit), least important first; cuttable text doesn't count (W3Cuttable).
        let local = items.enumerated()
            .filter { $0.element.priority != nil }
            .sorted { $0.element.priority! != $1.element.priority! ? $0.element.priority! < $1.element.priority! : $0.offset > $1.offset }
            .map(\.element.id)
        if local.isEmpty || nested {
            content(items: items, rest: rest)
        } else {
            ViewThatFits(in: .horizontal) {
                ForEach(0...local.count, id: \.self) { k in
                    let hide = Set(local.prefix(k))
                    W3RowStack(n: n, ctx: ctx.with { $0.hidden.formUnion(hide) }, nested: true)
                }
            }
        }
    }

    var nested = false

    @ViewBuilder private func content(items: [W3Node], rest: CGFloat) -> some View {
        let gap = n.gap ?? 0
        let stretch = n.align == "stretch"
        HStack(alignment: vAlign(n.align), spacing: gap) {
            if n.justify == "center" || n.justify == "end" { Spacer(minLength: 0) }
            ForEach(items) { ch in
                W3NodeView(n: ch, ctx: ctx.with { $0.axis = .horizontal; $0.availW = ch.w ?? rest })
                    .w3If(stretch) { $0.frame(maxHeight: .infinity, alignment: .top) }
                if n.justify == "between" && ch.id != items.last?.id { Spacer(minLength: 0) }
            }
            if n.justify == "center" { Spacer(minLength: 0) }
        }
    }
}

@available(iOS 18.0, *)
struct W3StackView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let items = n.children.filter(ctx.shows)
        let center = n.align == "center"
        let c = ctx.with { $0.axis = nil }
        ZStack(alignment: center ? .center : .topLeading) {
            ForEach(items.filter { !($0.kind == .draw && $0.fill) }) { ch in
                W3NodeView(n: ch, ctx: c)
                    .w3If(!center) { $0.frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading) }
            }
        }
        .background {
            // A draw with `fill` covers the stack, whatever size the rest gives it.
            ForEach(items.filter { $0.kind == .draw && $0.fill }) { ch in W3NodeView(n: ch, ctx: c) }
        }
    }
}

// MARK: Text

@available(iOS 18.0, *)
struct W3TextView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let role = W3Role.of(n.role)
        let lines = n.lines ?? 1
        let align: TextAlignment = n.textAlign == "center" ? .center : n.textAlign == "end" ? .trailing : .leading
        // A text with its own priority is dropped rather than cut (its row hides it when it doesn't fit whole).
        let cuttable = !(lines == 1 && W3Role.uncuttable(n.role)) && n.priority == nil
        text(role)
            .lineLimit(lines)
            .truncationMode(.tail)
            .multilineTextAlignment(align)
            // A heading or number that would be cut shrinks a little first (fitting drops nodes for real overflow).
            .w3If(!cuttable) { $0.minimumScaleFactor(0.7) }
            .w3If(cuttable) { v in W3Cuttable { v } }
            .w3If(n.textAlign != nil) { $0.frame(maxWidth: .infinity, alignment: align == .center ? .center : align == .trailing ? .trailing : .leading) }
    }

    private func text(_ role: W3Role) -> Text {
        let color = n.color ?? role.color
        if let runs = n.runs {
            return runs.reduce(Text(verbatim: "")) { acc, r in
                let rr = r.role.map(W3Role.of) ?? role
                var c = ctx
                c.accent = ctx.accent || r.tint
                let col = r.color ?? (r.role != nil ? rr.color : color)
                return acc + w3Styled(r.text, role: rr, size: r.role != nil ? nil : n.size, weight: r.weight ?? (r.role != nil ? nil : n.weight), color: c.paint(col), scale: ctx.scale)
            }
        }
        if let t = n.time {
            let style: Text.DateStyle = t.style == "timer" ? .timer : t.style == "clock" ? .time : .relative
            return w3Style(Text(t.to, style: style), role: role, size: n.size, weight: n.weight, color: ctx.paint(color), scale: ctx.scale)
        }
        return w3Styled(n.text ?? "", role: role, size: n.size, weight: n.weight, color: ctx.paint(color), scale: ctx.scale)
    }
}

@available(iOS 18.0, *)
func w3Styled(_ s: String, role: W3Role, size: CGFloat? = nil, weight: Double? = nil, color: Color, scale: CGFloat) -> Text {
    w3Style(Text(verbatim: role.upper ? s.uppercased() : s), role: role, size: size, weight: weight, color: color, scale: scale)
}

@available(iOS 18.0, *)
func w3Style(_ t: Text, role: W3Role, size: CGFloat? = nil, weight: Double? = nil, color: Color, scale: CGFloat) -> Text {
    var out = t.font(w3Font(size: (size ?? role.size) * scale, weight: weight ?? role.weight, rounded: role.rounded, mono: role.mono))
        .foregroundStyle(color)
    if role.tracking != 0 { out = out.tracking(role.tracking) }
    if role.tabular { out = out.monospacedDigit() }
    return out
}

// MARK: Small pieces

@available(iOS 18.0, *)
struct W3IconView: View {
    let name: String?
    let size: CGFloat
    let color: String
    var circle: String? = nil
    let ctx: W3Ctx

    var body: some View {
        let s = size * ctx.scale
        let img = Image(systemName: W3Icons.symbol(name))
            .font(.system(size: s * 0.8, weight: .semibold))
            .foregroundStyle(ctx.paint(color))
            .frame(width: s, height: s)
        if let circle {
            img.frame(width: s + 12 * ctx.scale, height: s + 12 * ctx.scale)
                .background(Circle().fill(ctx.paint(circle + "/0.16", .fill)))
        } else {
            img
        }
    }
}

@available(iOS 18.0, *)
struct W3ChipView: View {
    let chip: W3Chip
    let ctx: W3Ctx

    var body: some View {
        let col = chip.color ?? "accent"
        HStack(spacing: 3) {
            if let i = chip.icon {
                Image(systemName: W3Icons.symbol(i)).font(.system(size: 8.5 * ctx.scale, weight: .bold)).foregroundStyle(ctx.paint(col))
            }
            w3Styled(chip.text, role: W3Role.of("caption"), weight: 650, color: ctx.paint(col), scale: ctx.scale).lineLimit(1)
        }
        .padding(.vertical, 2).padding(.horizontal, 7)
        .background(Capsule().fill(ctx.paint(col + "/0.14", .fill)))
    }
}

@available(iOS 18.0, *)
struct W3BarView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let sum = n.segments.reduce(0) { $0 + $1.value }
        let total = max(n.total ?? sum, sum, 0.0001)
        let thick = n.thick ?? 6
        let segs = Array(n.segments.enumerated()).filter { $0.element.value > 0 }
        VStack(alignment: .leading, spacing: 7) {
            GeometryReader { g in
                let gaps = 2 * CGFloat(max(0, segs.count - 1 + (sum < total ? 1 : 0)))
                let room = max(0, g.size.width - gaps)
                HStack(spacing: 2) {
                    ForEach(segs, id: \.offset) { pair in
                        let i = pair.offset, s = pair.element
                        Rectangle()
                            .fill(segColor(s))
                            .opacity(ctx.theme.tinted ? ([1, 0.55, 0.3, 0.2] as [Double])[min(i, 3)] : 1)
                            .frame(width: max(3, room * CGFloat(s.value / total)))
                            .w3If(s.tint && ctx.theme.tinted) { $0.widgetAccentable() }
                    }
                }
            }
            .frame(height: thick)
            .background(ctx.paint("fill", .fill))
            .clipShape(Capsule())
            if n.legend != nil && !ctx.hidden.contains(n.legendId) { legend }
        }
    }

    private func segColor(_ s: W3Segment) -> Color {
        var c = ctx
        c.accent = ctx.accent || s.tint
        return c.paint(s.color, .fill)
    }

    @ViewBuilder private var legend: some View {
        let items = Array(n.segments.enumerated()).filter { i, _ in i < n.legendItemIds.count && !ctx.hidden.contains(n.legendItemIds[i]) }
        if n.legend == "stack" {
            VStack(alignment: .leading, spacing: 3) { ForEach(items, id: \.offset) { item($0.element) } }
        } else {
            // One line: the items that fit, the last ones dropped first.
            ViewThatFits(in: .horizontal) {
                ForEach((1...max(1, items.count)).reversed(), id: \.self) { k in
                    HStack(spacing: 10) { ForEach(items.prefix(k), id: \.offset) { item($0.element) } }
                }
            }
        }
    }

    private func item(_ s: W3Segment) -> some View {
        HStack(spacing: 4) {
            Circle().fill(ctx.paint(s.color, .fill)).frame(width: 7, height: 7)
            (w3Styled(fmt(s.value), role: W3Role.of("caption"), weight: 700, color: ctx.paint("text"), scale: ctx.scale)
                + Text(verbatim: " ") + w3Styled(s.label, role: W3Role.of("caption"), color: ctx.paint("text2"), scale: ctx.scale))
                .lineLimit(1)
        }
        .fixedSize()
    }

    private func fmt(_ v: Double) -> String { v == v.rounded() && abs(v) < 1e15 ? String(Int64(v)) : String(v) }
}

@available(iOS 18.0, *)
struct W3GaugeView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        // Never bigger than the box (a Lock Screen circle is smaller on some phones).
        let size = min((n.size ?? 54) * ctx.scale, ctx.boxW, ctx.boxH > 0 ? ctx.boxH : .infinity)
        let sw = (n.stroke ?? 6) * ctx.scale * size / ((n.size ?? 54) * ctx.scale)
        // The ring is accent-coloured unless a tinted look has it outside an accent subtree.
        let ac = ctx.with { $0.accent = ctx.accent || !ctx.theme.tinted }
        let color = n.color ?? "accent"
        ZStack {
            Circle().stroke(ctx.theme.paint("text", accent: false).opacity(ctx.theme.tinted ? 0.25 : 0.1), lineWidth: sw)
            Circle().trim(from: 0, to: n.value)
                .stroke(ac.paint(color), style: StrokeStyle(lineWidth: sw, lineCap: .round))
                .rotationEffect(.degrees(-90))
                .w3If(ctx.theme.tinted && ctx.accent) { $0.widgetAccentable() }
            VStack(spacing: 0) {
                if let i = n.icon {
                    Image(systemName: W3Icons.symbol(i)).font(.system(size: size * 0.22, weight: .semibold)).foregroundStyle(ac.paint(color))
                }
                if let t = n.text {
                    Text(verbatim: t).font(w3Font(size: size * 0.27, weight: 700)).monospacedDigit().foregroundStyle(ctx.paint("text"))
                        .lineLimit(1).minimumScaleFactor(0.6)
                }
                if let s = n.sub {
                    Text(verbatim: s).font(w3Font(size: max(8, size * 0.15), weight: 500)).foregroundStyle(ctx.paint("text2")).lineLimit(1)
                }
            }
            .padding(.horizontal, sw + 1)
        }
        .padding(sw / 2)
        .frame(width: size, height: size)
    }
}

@available(iOS 18.0, *)
struct W3ChartView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let theme = ctx.theme, scale = ctx.scale, node = n
        VStack(spacing: 0) {
            Canvas { gc, size in W3Draw.chart(node, theme: theme, scale: scale, in: &gc, size: size) }
                .w3If(theme.tinted) { $0.widgetAccentable() }
            if n.labels != nil {
                Canvas { gc, size in W3Draw.chartLabels(node, theme: theme, scale: scale, in: &gc, size: size) }
                    .frame(height: 13 * scale)
            }
        }
        .w3If(!n.grow) { $0.frame(height: (n.h ?? 44) * scale) }
        .w3If(n.grow) { $0.frame(minHeight: 0, idealHeight: 30 * scale, maxHeight: .infinity) }
        .accessibilityElement()
        .accessibilityLabel(Text(n.label ?? n.values.map { String(Int($0)) }.joined(separator: ", ")))
    }
}

@available(iOS 18.0, *)
struct W3DrawView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let theme = ctx.theme, accent = ctx.accent, scale = ctx.scale, node = n
        Canvas { gc, size in W3Draw.render(node, theme: theme, accent: accent, scale: scale, in: &gc, size: size) }
            .w3If(n.fill) { $0.frame(maxWidth: .infinity, maxHeight: .infinity) }
            .w3If(!n.fill && n.h == nil && n.grow) { $0.frame(minHeight: 0, idealHeight: 30 * scale, maxHeight: .infinity) }
            .w3If(!n.fill && n.h == nil && !n.grow) { $0.frame(height: ctx.availW * n.view.height / n.view.width) }
            .w3If(!n.fill && n.h != nil) { $0.frame(maxWidth: .infinity) }
            .accessibilityElement()
            .accessibilityLabel(Text(n.label ?? ""))
            .accessibilityAddTraits(.isImage)
    }
}

// MARK: Buttons

@available(iOS 18.0, *)
struct W3ButtonLabel: View {
    let ref: W3ButtonRef
    let compact: Bool
    let iconOnly: Bool
    let ctx: W3Ctx

    var body: some View {
        let ac = ctx.with { $0.accent = true }
        // A filled pill can't stay filled in a tinted look (it would be a solid block): it draws as a tinted one.
        let fill = ref.style == "fill" && !ctx.theme.tinted
        let fg: Color = fill ? ctx.theme.onAccent.color() : ac.paint("accent")
        let bg: Color = fill ? ac.paint("accent", .fill) : ref.style == "plain" ? .clear : ac.paint("accent/0.14", .fill)
        HStack(spacing: 4) {
            if let i = ref.icon {
                Image(systemName: W3Icons.symbol(i)).font(.system(size: 9 * ctx.scale, weight: .bold)).foregroundStyle(fg)
            }
            if let t = ref.title, !(iconOnly && ref.icon != nil) {
                w3Styled(t, role: W3Role.of("caption"), weight: 650, color: fg, scale: ctx.scale).lineLimit(1)
            }
        }
        .padding(.vertical, 5).padding(.horizontal, iconOnly ? 8 : 10)
        .frame(minWidth: compact ? 30 : nil, minHeight: compact ? 26 : nil)
        .background(Capsule().fill(bg))
        .contentShape(Capsule())
        .w3If(ctx.theme.tinted) { $0.widgetAccentable() }
    }
}

@available(iOS 18.0, *)
struct W3ToggleLabel: View {
    let title: String
    let on: Bool
    let ctx: W3Ctx

    var body: some View {
        let ac = ctx.with { $0.accent = true }
        let solid = on && !ctx.theme.tinted
        HStack(spacing: 8) {
            ZStack {
                Circle().strokeBorder(ac.paint(on ? "accent" : "text3"), lineWidth: 1.5)
                if solid { Circle().fill(ac.paint("accent")) }
                if on {
                    Image(systemName: "checkmark").font(.system(size: 9 * ctx.scale, weight: .bold))
                        .foregroundStyle(solid ? ctx.theme.onAccent.color() : ac.paint("accent"))
                }
            }
            .frame(width: 18 * ctx.scale, height: 18 * ctx.scale)
            .w3If(ctx.theme.tinted) { $0.widgetAccentable() }
            w3Styled(title, role: W3Role.of("body"), color: ctx.paint(on ? "text2" : "text"), scale: ctx.scale)
                .strikethrough(on)
                .lineLimit(1)
        }
        .contentShape(Rectangle())
    }
}

// MARK: List

@available(iOS 18.0, *)
struct W3ListView: View {
    let n: W3Node
    let ctx: W3Ctx

    var body: some View {
        let shown = Array(n.rows.enumerated()).filter { $0.offset == 0 || !ctx.hidden.contains($0.element.id) }
        let hiddenCount = Int(n.total ?? Double(n.rows.count)) - shown.count
        VStack(alignment: .leading, spacing: n.gap ?? 0) {
            ForEach(shown, id: \.element.id) { pair in
                let i = pair.offset, r = pair.element
                VStack(spacing: 0) {
                    if n.dividers && i != shown.first?.offset { Rectangle().fill(ctx.paint("sep")).frame(height: 1) }
                    W3RowView(r: r, list: n, ctx: ctx)
                }
            }
            if let more = n.more, hiddenCount > 0 {
                w3Styled(more.replacingOccurrences(of: "{n}", with: String(hiddenCount)), role: W3Role.of("caption"), color: ctx.paint("text3"), scale: ctx.scale)
                    .lineLimit(1)
                    .padding(.top, 3)
            }
        }
    }
}

@available(iOS 18.0, *)
struct W3RowView: View {
    let r: W3Row
    let list: W3Node
    let ctx: W3Ctx

    var body: some View {
        HStack(spacing: 9) {
            if let h = r.href, ctx.target.links, let url = ctx.target.open(h) {
                Link(destination: url) { main }
            } else {
                main
            }
            if let b = r.button {
                W3ActionWrap(ref: b, ctx: ctx) { W3ButtonLabel(ref: b, compact: true, iconOnly: ctx.availW <= 200, ctx: ctx) }.fixedSize()
            }
        }
        .padding(.vertical, (list.dense ? 4 : 6) * ctx.scale)
    }

    private var main: some View {
        HStack(spacing: 9) {
            if let l = r.lead { lead(l) }
            VStack(alignment: .leading, spacing: 1) {
                title.lineLimit(list.lines ?? 1).truncationMode(.tail).multilineTextAlignment(.leading)
                if list.subs, let s = r.sub {
                    w3Styled(s, role: W3Role.of("caption"), color: ctx.paint(r.subColor ?? "text2"), scale: ctx.scale).lineLimit(1)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if let v = r.value {
                HStack(spacing: 3) {
                    if let i = r.valueIcon {
                        Image(systemName: W3Icons.symbol(i)).font(.system(size: 9 * ctx.scale, weight: .semibold)).foregroundStyle(ctx.paint("text3"))
                    }
                    w3Styled(v, role: W3Role.of("headline"), weight: 600, color: ctx.paint(r.valueColor ?? "text"), scale: ctx.scale).monospacedDigit()
                }
                .fixedSize()
            }
            if let c = r.chip { W3ChipView(chip: c, ctx: ctx).fixedSize() }
        }
        .contentShape(Rectangle())
    }

    private var title: Text {
        let body = W3Role.of("body")
        let t = w3Styled(r.title, role: body, weight: 500, color: ctx.paint("text"), scale: ctx.scale)
        guard let tag = r.tag else { return t }
        return w3Styled(tag + " ", role: body, weight: 500, color: ctx.paint("text3"), scale: ctx.scale).monospacedDigit() + t
    }

    @ViewBuilder private func lead(_ l: W3Lead) -> some View {
        let c = ctx.with { $0.accent = ctx.accent || l.tint }
        switch l.kind {
        case .icon:
            W3IconView(name: l.value, size: 13, color: l.color ?? "accent", circle: l.color ?? "accent", ctx: c)
                .w3If(l.tint && ctx.theme.tinted) { $0.widgetAccentable() }
        case .time:
            w3Styled(l.value, role: W3Role.of("mono"), color: c.paint(l.color ?? "text"), scale: ctx.scale)
                .lineLimit(1)
                .frame(width: 40 * ctx.scale, alignment: .leading)
        case .avatar:
            let col = l.color ?? "accent"
            w3Styled(l.value, role: W3Role.of("caption"), weight: 700, color: c.paint(col), scale: ctx.scale)
                .lineLimit(1)
                .frame(width: 26 * ctx.scale, height: 26 * ctx.scale)
                .background(Circle().fill(c.paint(col + "/0.18", .fill)))
        case .dot:
            Circle().fill(c.paint(l.value, .fill)).frame(width: 8, height: 8)
        }
    }
}

// MARK: - Lock Screen

/// The Lock Screen families: `lock.circular` / `lock.rectangular` in the vibrant look, `lock.inline` as text.
@available(iOS 18.0, *)
struct W3AccessoryView: View {
    let doc: W3Doc
    let family: WidgetFamily
    let target: W3Target
    var tintColor: W3Color = .white

    var body: some View {
        let theme = W3Theme.make(doc, look: .tinted, tintColor: tintColor)
        switch family {
        case .accessoryCircular:
            ZStack {
                AccessoryWidgetBackground()
                if let n = doc.lockCircular {
                    W3LayoutView(root: n, theme: theme, target: target, padding: 0, alignment: .center)
                }
            }
        case .accessoryRectangular:
            if let n = doc.lockRectangular {
                W3LayoutView(root: n, theme: theme, target: target, padding: 0, alignment: .leading)
            }
        default:
            Text(verbatim: doc.lockInline ?? doc.title)
        }
    }
}
