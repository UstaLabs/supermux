//
//  WidgetV3Model.swift
//  Supermux
//
//  Widgets v3 (docs/applets/widgets-v3.md): an applet's widget as a layout tree, as the broker normalizes it
//  (`widgetDoc3`, copied into the snapshot as `widget3`). Read leniently, node by node: an unknown node type or field
//  is skipped, never a crash. Paths arrive normalized (absolute M/L/C/Z only), so nothing here parses SVG.
//
//  Compiled into BOTH the app and the widget extension (see project.yml).
//

import Foundation
import SwiftUI

struct W3When {
    var minW, maxW, minH, maxH: Double?
    /// Section 9: the node exists while `from ≤ now < until`.
    var from, until: Date?

    /// [now] is the moment drawn: a widget's timeline entry date, never the wall clock while laying out.
    func ok(_ w: CGFloat, _ h: CGFloat, at now: Date) -> Bool {
        if let v = minW, Double(w) < v { return false }
        if let v = maxW, Double(w) > v { return false }
        if let v = minH, Double(h) < v { return false }
        if let v = maxH, Double(h) > v { return false }
        if let v = from, now < v { return false }
        if let v = until, now >= v { return false }
        return true
    }
}

struct W3Run {
    var text: String
    var role: String?
    var color: String?
    var weight: Double?
    var tint: Bool
}

struct W3Time {
    var to: Date
    var style: String
}

struct W3Segment {
    var value: Double
    var label: String
    var color: String
    var tint: Bool
}

struct W3ButtonRef {
    var title: String?
    var icon: String?
    var action: String
    var args: JSONValue?
    var style: String
}

struct W3Chip {
    var text: String
    var icon: String?
    var color: String?
}

enum W3LeadKind { case icon, avatar, time, dot }

struct W3Lead {
    var kind: W3LeadKind
    /// The icon name, the initials or the time; the paint for a dot.
    var value: String
    var color: String?
    var tint: Bool
}

struct W3Row {
    /// A droppable id (section 5).
    var id: Int
    var lead: W3Lead?
    var tag: String?
    var title: String
    var sub: String?
    var subColor: String?
    var value: String?
    var valueIcon: String?
    var valueColor: String?
    var chip: W3Chip?
    var button: W3ButtonRef?
    var href: String?
}

enum W3Kind: String {
    case col, row, stack, spacer, divider, text, icon, chip, bar, gauge, chart, list, button, toggle, draw, image
}

/// One node of a layout. A struct with every type's fields (most nil), which keeps the renderer a plain switch.
struct W3Node: Identifiable {
    var id: Int
    var kind: W3Kind

    // Common fields.
    var priority: Double?
    var when: W3When?
    var tint = false
    var pad: (v: CGFloat, h: CGFloat)?
    var bg: String?
    var radius: CGFloat?
    var border: (color: String, w: CGFloat)?
    var opacity: Double?
    var grow = false
    var w: CGFloat?
    var h: CGFloat?
    var selfAlign: String?
    var label: String?
    var href: String?
    var action: String?
    var args: JSONValue?
    var bleed = false

    // col / row / stack
    var children: [W3Node] = []
    var gap: CGFloat?
    var align: String?
    var justify: String?

    // spacer
    var size: CGFloat?

    // text
    var text: String?
    var runs: [W3Run]?
    var time: W3Time?
    var role: String?
    var color: String?
    var weight: Double?
    var lines: Int?
    var textAlign: String?

    // icon (name in `text`), chip (text, icon, color)
    var icon: String?
    var circle: String?

    // bar
    var segments: [W3Segment] = []
    var total: Double?
    var thick: CGFloat?
    /// nil, "row" or "stack".
    var legend: String?
    var legendId = -1
    var legendItemIds: [Int] = []

    // gauge
    var value: Double = 0
    var sub: String?
    var stroke: CGFloat?

    // chart
    var chartKind = "bars"
    var values: [Double] = []
    var labels: [String]?
    var highlight: Int?
    var goal: Double?

    // list
    var rows: [W3Row] = []
    var subs = true
    var dense = false
    var dividers = true
    var more: String?

    // button / toggle
    var button: W3ButtonRef?
    var on = false

    // draw
    var view: CGSize = CGSize(width: 1, height: 1)
    var origin: CGPoint = .zero
    var fit = "contain"
    var ops: [W3Op] = []
    var fill = false
}

// MARK: - Draw ops

enum W3Fill {
    case none
    case paint(String)
    case linear(CGPoint, CGPoint, [(Double, String)])
    case radial(CGPoint, CGFloat, [(Double, String)])
}

indirect enum W3Shape {
    case path(Path)
    case rect(CGRect, CGFloat)
    case circle(CGPoint, CGFloat)
    case line(CGPoint, CGPoint)
    case text(String, CGPoint, CGFloat, Double, String)
    case group([W3Op], CGAffineTransform?, Path?)
}

struct W3Op {
    var shape: W3Shape
    var fill: W3Fill
    var stroke: W3Fill?
    var w: CGFloat
    var cap: CGLineCap
    var join: CGLineJoin
    var dash: [CGFloat]
    var opacity: Double?
    var tint: Bool
}

// MARK: - The document

struct W3Doc {
    var title: String
    var href: String?
    var label: String?
    var accent: String
    var surface: String
    var gradient: [String]?
    var layouts: [String: W3Node]
    var lockCircular: W3Node?
    var lockRectangular: W3Node?
    var lockInline: String?
    /// Section 9: every `from`/`until` in the document, sorted (the broker keeps at most 48).
    var changes: [Date] = []

    /// Section 9, iPhone: the timeline's entry dates. One for [now], then one for each change after it within the
    /// next 24 hours, in order (at most 48). WidgetKit switches at exactly those times, with no reload.
    static func entryDates(changes: [Date], now: Date) -> [Date] {
        let end = now.addingTimeInterval(24 * 3600)
        return [now] + Array(Set(changes.filter { $0 > now && $0 <= end }).sorted().prefix(48))
    }

    func entryDates(now: Date) -> [Date] { W3Doc.entryDates(changes: changes, now: now) }

    /// The layout of a size class; the broker fills all six, the chain is only for a doc from an older broker.
    func layout(_ cls: String) -> W3Node? {
        let chain: [String: [String]] = [
            "slim": ["slim", "small", "medium"], "small": ["small", "medium"], "medium": ["medium", "small"],
            "tall": ["tall", "large", "small"], "large": ["large", "medium"], "xlarge": ["xlarge", "large", "medium"],
        ]
        for k in chain[cls] ?? [cls] { if let n = layouts[k] { return n } }
        return layouts.values.first
    }

    static func parse(_ v: JSONValue?) -> W3Doc? {
        guard let v, v["v"]?.num == 3, let ls = v["layouts"] else { return nil }
        let p = W3Parser()
        var layouts: [String: W3Node] = [:]
        for k in ["slim", "small", "medium", "tall", "large", "xlarge"] {
            if let n = ls[k].flatMap(p.node) { layouts[k] = n }
        }
        if layouts.isEmpty { return nil }
        let th = v["theme"]
        let accent = th?["accent"]?.str.flatMap { W3Color.hex($0) != nil ? $0 : nil } ?? "#5b6ee1"
        let lock = v["lock"]
        return W3Doc(
            title: v["title"]?.str ?? "",
            href: v["href"]?.str,
            label: v["label"]?.str,
            accent: accent,
            surface: th?["surface"]?.str ?? "plain",
            gradient: th?["gradient"].map { $0.arr.compactMap(\.str) }.flatMap { $0.count >= 2 && $0.allSatisfy { W3Color.hex($0) != nil } ? $0 : nil },
            layouts: layouts,
            lockCircular: lock?["circular"].flatMap(p.node),
            lockRectangular: lock?["rectangular"].flatMap(p.node),
            lockInline: lock?["inline"]?.str ?? v["label"]?.str ?? v["title"]?.str,
            changes: (v["changes"]?.arr ?? []).compactMap { W3Parser.date($0.str) }.sorted()
        )
    }
}

// MARK: - Fitting (section 5)

extension W3Node {
    /// The droppable ids at a content box size, in the order the fitting hides them: ascending priority, ties to the
    /// later node in document order. A node that can't make the layout shorter (a row's or a stack's child that is
    /// not its tallest, an item of a one-line legend) is left out: it matches the reference's "hide the first one
    /// whose removal actually helps". Such nodes drop for width instead, inside their row (W3RowStack, the legend).
    func dropOrder(w: CGFloat, h: CGFloat, at now: Date) -> [Int] {
        var out: [(pri: Double, order: Int, id: Int)] = []
        var order = 0
        func add(_ pri: Double, _ id: Int, _ shadowed: Bool) {
            if !shadowed { out.append((pri, order, id)) }
            order += 1
        }
        func walk(_ n: W3Node, _ shadowed: Bool) {
            if let wh = n.when, !wh.ok(w, h, at: now) { return }
            if let p = n.priority { add(p, n.id, shadowed) } else { order += 1 }
            switch n.kind {
            case .list:
                for (i, r) in n.rows.enumerated() where i > 0 { add((n.priority ?? 5) + Double(n.rows.count - i) * 0.001, r.id, shadowed) }
            case .bar where n.legend != nil:
                add((n.priority ?? 2) + 0.5, n.legendId, shadowed)
                for (i, id) in n.legendItemIds.enumerated() { add((n.priority ?? 2) - Double(i) * 0.01, id, shadowed || n.legend != "stack") }
            default: break
            }
            let kids = n.children.filter { $0.when?.ok(w, h, at: now) ?? true }
            if n.kind == .row || n.kind == .stack {
                let tallest = kids.map(\.estimatedHeight).max() ?? 0
                for c in kids { walk(c, shadowed || c.estimatedHeight < tallest - 0.5) }
            } else {
                for c in kids { walk(c, shadowed) }
            }
        }
        walk(self, false)
        return out.sorted { $0.pri != $1.pri ? $0.pri < $1.pri : $0.order > $1.order }.map(\.id)
    }

    /// A rough height at the default text size, only to tell which child of a row sets its height.
    var estimatedHeight: CGFloat {
        var est: CGFloat
        switch kind {
        case .col:
            est = children.reduce(0) { $0 + $1.estimatedHeight } + (gap ?? 0) * CGFloat(max(0, children.count - 1))
        case .row, .stack:
            est = children.filter { !($0.kind == .draw && $0.fill) }.map(\.estimatedHeight).max() ?? 0
        case .spacer: est = size ?? 0
        case .divider: est = 1
        case .text:
            let base = W3Role.of(role)
            let sz = runs?.map { r in r.role.map { W3Role.of($0).size } ?? (size ?? base.size) }.max() ?? (size ?? base.size)
            est = sz * (sz >= 24 ? 1.2 : 1.25) * CGFloat(lines ?? 1)
        case .icon: est = (size ?? 14) + (circle != nil ? 12 : 0)
        case .chip: est = 18
        case .bar:
            let t = thick ?? 6
            switch legend {
            case "stack": est = t + 7 + CGFloat(segments.count) * 14 + CGFloat(max(0, segments.count - 1)) * 3
            case "row": est = t + 7 + 14
            default: est = t
            }
        case .gauge: est = size ?? 54
        case .chart: est = grow ? 30 : (h ?? 44)
        case .list:
            let row = (dense ? 8 : 12) + 16 * CGFloat(lines ?? 1)
            est = rows.reduce(0) { $0 + row + (subs && $1.sub != nil ? 14 : 0) } + (dividers ? CGFloat(rows.count - 1) : 0)
        case .button: est = 26
        case .toggle: est = 20
        case .draw, .image: est = h ?? 40
        }
        if let fixed = h { est = fixed }
        if let p = pad { est += 2 * p.v }
        return est
    }
}

// MARK: - Parsing

final class W3Parser {
    private var next = 0
    private func id() -> Int { next += 1; return next }

    private static let iso: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f
    }()

    static func date(_ s: String?) -> Date? {
        guard let s else { return nil }
        return iso.date(from: s) ?? ISO8601DateFormatter().date(from: s)
    }

    private func cg(_ v: JSONValue?) -> CGFloat? { v?.num.map { CGFloat($0) } }
    private func flag(_ v: JSONValue?) -> Bool? { if case .bool(let b)? = v { return b }; return nil }
    private func nums(_ v: JSONValue?) -> [Double] { (v?.arr ?? []).compactMap(\.num) }

    private func buttonRef(_ v: JSONValue?) -> W3ButtonRef? {
        guard let v, let action = v["action"]?.str else { return nil }
        return W3ButtonRef(title: v["title"]?.str, icon: v["icon"]?.str, action: action, args: v["args"], style: v["style"]?.str ?? "tint")
    }

    private func chip(_ v: JSONValue?) -> W3Chip? {
        guard let v, let t = v["text"]?.str else { return nil }
        return W3Chip(text: t, icon: v["icon"]?.str, color: v["color"]?.str)
    }

    func node(_ v: JSONValue) -> W3Node? {
        // A bare string is a text node (as the reference renderer reads it).
        if case .string(let s) = v { return W3Node(id: id(), kind: .text, text: s) }
        guard let t = v["type"]?.str, let kind = W3Kind(rawValue: t) else { return nil }
        var n = W3Node(id: id(), kind: kind)
        n.priority = v["priority"]?.num
        if let w = v["when"], case .object = w {
            n.when = W3When(minW: w["minW"]?.num, maxW: w["maxW"]?.num, minH: w["minH"]?.num, maxH: w["maxH"]?.num,
                           from: W3Parser.date(w["from"]?.str), until: W3Parser.date(w["until"]?.str))
        }
        n.tint = v["tint"]?.str == "accent"
        if let p = v["pad"] {
            if let x = p.num { n.pad = (CGFloat(x), CGFloat(x)) }
            else if case .array(let a) = p, let a0 = a.first?.num { n.pad = (CGFloat(a0), CGFloat(a.count > 1 ? a[1].num ?? a0 : a0)) }
        }
        n.bg = v["bg"]?.str
        n.radius = cg(v["radius"])
        if let b = v["border"], case .object = b { n.border = (b["color"]?.str ?? "sep", cg(b["w"]) ?? 1) }
        n.opacity = v["opacity"]?.num
        n.grow = flag(v["grow"]) ?? false
        n.w = cg(v["w"])
        n.h = cg(v["h"])
        n.selfAlign = v["self"]?.str
        n.label = v["label"]?.str
        n.href = v["href"]?.str
        n.action = v["action"]?.str
        n.args = v["args"]
        n.bleed = flag(v["bleed"]) ?? false
        n.color = v["color"]?.str
        switch kind {
        case .col, .row, .stack:
            n.children = (v["children"]?.arr ?? []).compactMap(node)
            n.gap = cg(v["gap"])
            n.align = v["align"]?.str
            n.justify = v["justify"]?.str
        case .spacer:
            n.size = cg(v["size"])
        case .divider, .image:
            break
        case .text:
            n.text = v["text"]?.str
            if case .array(let rs)? = v["runs"] {
                n.runs = rs.compactMap { r in
                    r["text"]?.str.map { W3Run(text: $0, role: r["role"]?.str, color: r["color"]?.str, weight: r["weight"]?.num, tint: r["tint"]?.str == "accent") }
                }
            }
            if let t = v["time"], let to = W3Parser.date(t["to"]?.str) { n.time = W3Time(to: to, style: t["style"]?.str ?? "relative") }
            if n.text == nil && n.runs == nil && n.time == nil { return nil }
            n.role = v["role"]?.str
            n.weight = v["weight"]?.num
            n.size = cg(v["size"])
            n.lines = v["lines"]?.num.map { max(1, Int($0)) }
            n.textAlign = v["align"]?.str
        case .icon:
            n.text = v["name"]?.str ?? "sparkle"
            n.size = cg(v["size"])
            if let c = v["circle"] {
                if case .bool(true) = c { n.circle = v["color"]?.str ?? "accent" } else if let s = c.str { n.circle = s }
            }
        case .chip:
            guard let t = v["text"]?.str else { return nil }
            n.text = t
            n.icon = v["icon"]?.str
        case .bar:
            n.segments = (v["segments"]?.arr ?? []).compactMap { s in
                s["value"]?.num.map { W3Segment(value: max(0, $0), label: s["label"]?.str ?? "", color: s["color"]?.str ?? "accent", tint: s["tint"]?.str == "accent") }
            }
            if n.segments.isEmpty { return nil }
            n.total = v["total"]?.num
            n.thick = cg(v["thick"])
            if let l = v["legend"] {
                if case .bool(true) = l { n.legend = "row" } else if l.str == "stack" { n.legend = "stack" }
            }
            if n.legend != nil {
                n.legendId = id()
                n.legendItemIds = n.segments.map { _ in id() }
            }
        case .gauge:
            n.value = min(1, max(0, v["value"]?.num ?? 0))
            n.text = v["text"]?.str
            n.sub = v["sub"]?.str
            n.icon = v["icon"]?.str
            n.size = cg(v["size"])
            n.stroke = cg(v["stroke"])
        case .chart:
            n.chartKind = v["kind"]?.str ?? "bars"
            n.values = nums(v["values"])
            if n.values.isEmpty { return nil }
            n.labels = v["labels"].map { $0.arr.map { $0.str ?? "" } }
            if v["highlight"]?.str == "last" && v["highlight"]?.num == nil { n.highlight = n.values.count - 1 }
            else if let i = v["highlight"]?.num { n.highlight = Int(i) }
            n.goal = v["goal"]?.num
        case .list:
            n.rows = (v["rows"]?.arr ?? []).compactMap(row)
            if n.rows.isEmpty { return nil }
            n.lines = v["lines"]?.num.map { max(1, Int($0)) }
            n.subs = flag(v["subs"]) ?? true
            n.dense = flag(v["dense"]) ?? false
            n.dividers = flag(v["dividers"]) ?? true
            n.gap = cg(v["gap"])
            n.more = v["more"]?.str
            n.total = v["total"]?.num
        case .button:
            guard let b = buttonRef(v) else { return nil }
            n.button = b
            n.action = nil
        case .toggle:
            guard let a = v["action"]?.str else { return nil }
            n.text = v["title"]?.str ?? ""
            n.on = flag(v["on"]) ?? false
            n.button = W3ButtonRef(title: n.text, icon: nil, action: a, args: v["args"], style: "tint")
            n.action = nil
        case .draw:
            let vw = nums(v["view"])
            guard vw.count == 2, vw[0] > 0, vw[1] > 0 else { return nil }
            n.view = CGSize(width: vw[0], height: vw[1])
            let o = nums(v["origin"])
            if o.count == 2 { n.origin = CGPoint(x: o[0], y: o[1]) }
            n.fit = v["fit"]?.str ?? "contain"
            n.fill = flag(v["fill"]) ?? false
            n.ops = (v["ops"]?.arr ?? []).compactMap(op)
        }
        return n
    }

    private func row(_ r: JSONValue) -> W3Row? {
        guard let title = r["title"]?.str else { return nil }
        var lead: W3Lead?
        if let l = r["lead"], case .object = l {
            let c = l["color"]?.str, t = l["tint"]?.str == "accent"
            if let s = l["icon"]?.str { lead = W3Lead(kind: .icon, value: s, color: c, tint: t) }
            else if let s = l["avatar"]?.str { lead = W3Lead(kind: .avatar, value: s, color: c, tint: t) }
            else if let s = l["time"]?.str { lead = W3Lead(kind: .time, value: s, color: c, tint: t) }
            else if let s = l["dot"]?.str { lead = W3Lead(kind: .dot, value: s, color: c, tint: t) }
        }
        return W3Row(id: id(), lead: lead, tag: r["tag"]?.str, title: title, sub: r["sub"]?.str, subColor: r["subColor"]?.str,
                     value: r["value"]?.str, valueIcon: r["valueIcon"]?.str, valueColor: r["valueColor"]?.str,
                     chip: chip(r["chip"]), button: buttonRef(r["button"]), href: r["href"]?.str)
    }

    // MARK: draw ops

    private func paintFill(_ v: JSONValue?) -> W3Fill? {
        guard let v else { return nil }
        if let s = v.str { return s == "none" ? W3Fill.none : .paint(s) }
        let rawStops = v["stops"]?.arr ?? []
        let stops: [(Double, String)] = rawStops.enumerated().compactMap { i, s in
            if case .array(let a) = s, a.count == 2, let o = a[0].num, let c = a[1].str { return (o, c) }
            if let c = s.str { return (rawStops.count > 1 ? Double(i) / Double(rawStops.count - 1) : 0, c) }
            return nil
        }
        if stops.isEmpty { return nil }
        let l = nums(v["linear"]), r = nums(v["radial"])
        if l.count == 4 { return .linear(CGPoint(x: l[0], y: l[1]), CGPoint(x: l[2], y: l[3]), stops) }
        if r.count == 3 { return .radial(CGPoint(x: r[0], y: r[1]), CGFloat(r[2]), stops) }
        return nil
    }

    func op(_ v: JSONValue) -> W3Op? {
        let shape: W3Shape
        if let d = v["path"]?.str {
            shape = .path(W3Parser.path(d))
        } else if case let r = nums(v["rect"]), r.count == 4 {
            shape = .rect(CGRect(x: r[0], y: r[1], width: r[2], height: r[3]), cg(v["r"]) ?? 0)
        } else if case let c = nums(v["circle"]), c.count == 3 {
            shape = .circle(CGPoint(x: c[0], y: c[1]), CGFloat(c[2]))
        } else if case let l = nums(v["line"]), l.count == 4 {
            shape = .line(CGPoint(x: l[0], y: l[1]), CGPoint(x: l[2], y: l[3]))
        } else if let t = v["text"]?.str {
            let at = nums(v["at"])
            shape = .text(t, at.count == 2 ? CGPoint(x: at[0], y: at[1]) : .zero, cg(v["size"]) ?? 10, v["weight"]?.num ?? 600, v["anchor"]?.str ?? "start")
        } else if case .array(let g)? = v["group"] {
            let m = nums(v["matrix"])
            shape = .group(g.compactMap(op),
                           m.count == 6 ? CGAffineTransform(a: m[0], b: m[1], c: m[2], d: m[3], tx: m[4], ty: m[5]) : nil,
                           v["clip"]?.str.map(W3Parser.path))
        } else {
            return nil
        }
        let stroke = paintFill(v["stroke"])
        let hasStroke: Bool = { if case .none? = stroke { return false }; return stroke != nil }()
        let fill = paintFill(v["fill"]) ?? (hasStroke ? W3Fill.none : .paint("text"))
        let cap: CGLineCap = ["butt": .butt, "square": .square][v["cap"]?.str ?? ""] ?? .round
        let join: CGLineJoin = ["miter": .miter, "bevel": .bevel][v["join"]?.str ?? ""] ?? .round
        return W3Op(shape: shape, fill: fill, stroke: hasStroke ? stroke : nil, w: cg(v["w"]) ?? 1, cap: cap, join: join,
                    dash: nums(v["dash"]).map { CGFloat($0) }, opacity: v["opacity"]?.num, tint: v["tint"]?.str == "accent")
    }

    /// Normalized path data: absolute M, L, C and Z only (the broker converts everything else). Unknown commands
    /// are skipped with their numbers.
    static func path(_ d: String) -> Path {
        var p = Path()
        var cmd: UInt8 = 0
        var ns: [CGFloat] = []
        func flush() {
            switch cmd {
            case UInt8(ascii: "M"):
                var i = 0
                while i + 1 < ns.count {
                    let pt = CGPoint(x: ns[i], y: ns[i + 1])
                    if i == 0 { p.move(to: pt) } else { p.addLine(to: pt) }
                    i += 2
                }
            case UInt8(ascii: "L"):
                var i = 0
                while i + 1 < ns.count {
                    let pt = CGPoint(x: ns[i], y: ns[i + 1])
                    if p.isEmpty { p.move(to: pt) } else { p.addLine(to: pt) }
                    i += 2
                }
            case UInt8(ascii: "C"):
                var i = 0
                while i + 5 < ns.count, !p.isEmpty {
                    p.addCurve(to: CGPoint(x: ns[i + 4], y: ns[i + 5]), control1: CGPoint(x: ns[i], y: ns[i + 1]), control2: CGPoint(x: ns[i + 2], y: ns[i + 3]))
                    i += 6
                }
            case UInt8(ascii: "Z"), UInt8(ascii: "z"):
                if !p.isEmpty { p.closeSubpath() }
            default: break
            }
            ns.removeAll(keepingCapacity: true)
        }
        let bytes = Array(d.utf8)
        var i = 0
        while i < bytes.count {
            let b = bytes[i]
            let isLetter = (b >= 65 && b <= 90) || (b >= 97 && b <= 122)
            if isLetter && b != UInt8(ascii: "e") && b != UInt8(ascii: "E") {
                flush()
                cmd = b
                i += 1
            } else if (b >= 48 && b <= 57) || b == UInt8(ascii: "-") || b == UInt8(ascii: "+") || b == UInt8(ascii: ".") {
                var j = i + 1
                var seenDot = b == UInt8(ascii: ".")
                while j < bytes.count {
                    let c = bytes[j]
                    if c >= 48 && c <= 57 { j += 1; continue }
                    if c == UInt8(ascii: ".") && !seenDot { seenDot = true; j += 1; continue }
                    if (c == UInt8(ascii: "e") || c == UInt8(ascii: "E")) && j + 1 < bytes.count {
                        j += 1
                        if bytes[j] == UInt8(ascii: "-") || bytes[j] == UInt8(ascii: "+") { j += 1 }
                        continue
                    }
                    break
                }
                if let s = String(bytes: bytes[i..<j], encoding: .ascii), let x = Double(s) { ns.append(CGFloat(x)) }
                i = j
            } else {
                i += 1
            }
        }
        flush()
        return p
    }
}
