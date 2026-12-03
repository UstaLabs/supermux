//
//  WidgetV3Draw.swift
//  Supermux
//
//  Widgets v3: the drawing surface (`draw`) and the data charts (`chart`), painted with Canvas + GraphicsContext.
//  Draw ops arrive normalized (absolute M/L/C/Z paths, matrices, inline gradients), so this only paints.
//
//  Compiled into BOTH the app and the widget extension (see project.yml).
//

import SwiftUI

@available(iOS 18.0, *)
enum W3Draw {
    /// The ops of a draw node into [size], scaled from its viewBox like SVG preserveAspectRatio.
    static func render(_ n: W3Node, theme: W3Theme, accent: Bool, scale: CGFloat, in gc: inout GraphicsContext, size: CGSize) {
        guard size.width > 0, size.height > 0 else { return }
        var sx = size.width / n.view.width, sy = size.height / n.view.height
        switch n.fit {
        case "cover": let s = max(sx, sy); sx = s; sy = s
        case "stretch": break
        default: let s = min(sx, sy); sx = s; sy = s
        }
        let tx = (size.width - n.view.width * sx) / 2 - n.origin.x * sx
        let ty = (size.height - n.view.height * sy) / 2 - n.origin.y * sy
        gc.clip(to: Path(CGRect(origin: .zero, size: size)))
        gc.concatenate(CGAffineTransform(a: sx, b: 0, c: 0, d: sy, tx: tx, ty: ty))
        ops(n.ops, theme: theme, accent: accent, in: gc)
    }

    private static func ops(_ list: [W3Op], theme: W3Theme, accent: Bool, in gc: GraphicsContext) {
        for op in list {
            var g = gc
            let acc = accent || op.tint
            if let o = op.opacity { g.opacity *= o }
            let path: Path
            switch op.shape {
            case .group(let children, let m, let clip):
                if let m { g.concatenate(m) }
                if let clip { g.clip(to: clip) }
                ops(children, theme: theme, accent: acc, in: g)
                continue
            case .text(let s, let at, let size, let weight, let anchor):
                let color: Color = { if case .paint(let p) = op.fill { return theme.paint(p, accent: acc) }; return theme.paint("text", accent: acc) }()
                let x: CGFloat = anchor == "middle" ? 0.5 : anchor == "end" ? 1 : 0
                g.draw(Text(verbatim: s).font(w3Font(size: size, weight: weight)).foregroundStyle(color), at: at, anchor: UnitPoint(x: x, y: 0.78))
                continue
            case .path(let p): path = p
            case .rect(let r, let rr): path = rr > 0 ? Path(roundedRect: r, cornerRadius: rr) : Path(r)
            case .circle(let c, let r): path = Path(ellipseIn: CGRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r))
            case .line(let a, let b): path = Path { $0.move(to: a); $0.addLine(to: b) }
            }
            if let s = shading(op.fill, theme: theme, accent: acc, role: .fill) { g.fill(path, with: s) }
            if let st = op.stroke, let s = shading(st, theme: theme, accent: acc, role: .fg) {
                g.stroke(path, with: s, style: StrokeStyle(lineWidth: op.w, lineCap: op.cap, lineJoin: op.join, dash: op.dash))
            }
        }
    }

    private static func shading(_ f: W3Fill, theme: W3Theme, accent: Bool, role: W3Theme.Role) -> GraphicsContext.Shading? {
        func gradient(_ stops: [(Double, String)]) -> Gradient {
            Gradient(stops: stops.map { Gradient.Stop(color: theme.paint($0.1, accent: accent, role: role), location: CGFloat($0.0)) })
        }
        switch f {
        case .none: return nil
        case .paint(let p): return .color(theme.paint(p, accent: accent, role: role))
        case .linear(let a, let b, let stops):
            // Tinted looks: a gradient collapses to its first stop.
            if theme.tinted { return .color(theme.paint(stops[0].1, accent: accent, role: role)) }
            return .linearGradient(gradient(stops), startPoint: a, endPoint: b)
        case .radial(let c, let r, let stops):
            if theme.tinted { return .color(theme.paint(stops[0].1, accent: accent, role: role)) }
            return .radialGradient(gradient(stops), center: c, startRadius: 0, endRadius: r)
        }
    }

    // MARK: chart

    /// The plot of a chart (bars, line or area): the renderer owns every coordinate.
    static func chart(_ n: W3Node, theme: W3Theme, scale: CGFloat, in gc: inout GraphicsContext, size: CGSize) {
        let W = size.width, H = size.height
        guard W > 0, H > 0, !n.values.isEmpty else { return }
        let vals = n.values
        let mx = max(vals.max() ?? 0, n.goal ?? 0)
        let top = mx > 0 ? mx : 1
        let color = n.color ?? "accent"
        if n.chartKind == "bars" {
            let count = CGFloat(vals.count)
            let gap = max(2, W / count * 0.28)
            let bw = max(1, (W - gap * (count - 1)) / count)
            for (i, v) in vals.enumerated() {
                let h = max(2, CGFloat(v / top) * H)
                let x = CGFloat(i) * (bw + gap)
                let r = min(bw / 2, 3)
                let rect = CGRect(x: x, y: H - h, width: bw, height: h)
                let p = Path(roundedRect: rect, cornerRadii: RectangleCornerRadii(topLeading: r, bottomLeading: 0, bottomTrailing: 0, topTrailing: r))
                let dim = n.highlight != nil && n.highlight != i
                gc.fill(p, with: .color(theme.paint(dim ? color + "/0.35" : color, accent: true, role: .fill)))
            }
        } else {
            let pts: [CGPoint] = vals.enumerated().map { i, v in
                CGPoint(x: vals.count > 1 ? CGFloat(i) / CGFloat(vals.count - 1) * W : W / 2, y: H - CGFloat(v / top) * (H - 3) - 1.5)
            }
            var line = Path()
            line.move(to: pts[0])
            pts.dropFirst().forEach { line.addLine(to: $0) }
            if n.chartKind == "area" {
                var area = line
                area.addLine(to: CGPoint(x: W, y: H))
                area.addLine(to: CGPoint(x: 0, y: H))
                area.closeSubpath()
                let shade: GraphicsContext.Shading = theme.tinted
                    ? .color(theme.paint(color + "/0.45", accent: true, role: .fill))
                    : .linearGradient(Gradient(colors: [theme.paint(color + "/0.45", accent: true), theme.paint(color + "/0.02", accent: true)]),
                                      startPoint: .zero, endPoint: CGPoint(x: 0, y: H))
                gc.fill(area, with: shade)
            }
            gc.stroke(line, with: .color(theme.paint(color, accent: true)), style: StrokeStyle(lineWidth: 2 * scale, lineCap: .round, lineJoin: .round))
            let last = pts[pts.count - 1]
            let r = 3 * scale
            gc.fill(Path(ellipseIn: CGRect(x: last.x - 1 - r, y: last.y - r, width: 2 * r, height: 2 * r)), with: .color(theme.paint(color, accent: true)))
        }
        if let goal = n.goal {
            let y = H - CGFloat(goal / top) * H
            gc.stroke(Path { $0.move(to: CGPoint(x: 0, y: y)); $0.addLine(to: CGPoint(x: W, y: y)) },
                      with: .color(theme.paint("text3", accent: false)), style: StrokeStyle(lineWidth: 1, dash: [3, 3]))
        }
    }

    /// A chart's labels: under each bar, or spread along a line (first at the start, last at the end).
    static func chartLabels(_ n: W3Node, theme: W3Theme, scale: CGFloat, in gc: inout GraphicsContext, size: CGSize) {
        guard let labels = n.labels, !labels.isEmpty else { return }
        let W = size.width
        let color = theme.paint("text3", accent: false)
        for (i, l) in labels.enumerated() {
            let x: CGFloat, ax: CGFloat
            if n.chartKind == "bars" {
                x = (CGFloat(i) + 0.5) * (W / CGFloat(labels.count)); ax = 0.5
            } else {
                x = labels.count > 1 ? CGFloat(i) / CGFloat(labels.count - 1) * W : W / 2
                ax = i == 0 ? 0 : i == labels.count - 1 ? 1 : 0.5
            }
            gc.draw(Text(verbatim: l).font(w3Font(size: 9 * scale, weight: 600)).foregroundStyle(color),
                    at: CGPoint(x: x, y: size.height - 1), anchor: UnitPoint(x: ax, y: 1))
        }
    }
}
