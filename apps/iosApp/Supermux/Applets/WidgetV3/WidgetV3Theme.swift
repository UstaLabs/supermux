//
//  WidgetV3Theme.swift
//  Supermux
//
//  Widgets v3, section 4: the theme an applet gets from one accent colour (light, dark, and the tinted / clear /
//  vibrant looks), paint strings (`accent`, `text2`, `#rrggbb`, each with an optional `/alpha`), and the text roles.
//  The colour maths is the reference renderer's (render.js), so contrast choices match the web and Android.
//
//  Compiled into BOTH the app and the widget extension (see project.yml).
//

import SwiftUI
import UIKit

/// sRGB in 0…255, as the reference renderer computes it.
struct W3Color: Equatable {
    var r, g, b: Double

    static func hex(_ s: String) -> W3Color? {
        var c = s.hasPrefix("#") ? String(s.dropFirst()) : s
        if c.count == 3 { c = c.map { "\($0)\($0)" }.joined() }
        guard c.count == 6, let v = UInt32(c, radix: 16) else { return nil }
        return W3Color(r: Double((v >> 16) & 0xff), g: Double((v >> 8) & 0xff), b: Double(v & 0xff))
    }

    static let white = W3Color(r: 255, g: 255, b: 255)
    static let black = W3Color(r: 0, g: 0, b: 0)

    /// Rounded per channel, like `toHex` in render.js (so repeated mixes land on the same values).
    func mix(_ o: W3Color, _ t: Double) -> W3Color {
        func ch(_ a: Double, _ b: Double) -> Double { (max(0, min(255, a + (b - a) * t))).rounded() }
        return W3Color(r: ch(r, o.r), g: ch(g, o.g), b: ch(b, o.b))
    }

    var luminance: Double {
        func lin(_ v: Double) -> Double { let x = v / 255; return x <= 0.03928 ? x / 12.92 : pow((x + 0.055) / 1.055, 2.4) }
        return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
    }

    func contrast(_ o: W3Color) -> Double {
        let x = luminance, y = o.luminance
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }

    /// Mixed toward white (dark background) or black (light) in 5 % steps until the contrast reaches [min].
    func readable(on bg: W3Color, _ minimum: Double = 3) -> W3Color {
        let to = bg.luminance < 0.4 ? W3Color.white : W3Color.black
        var out = self
        var t = 0.05
        while t <= 1.0001 && out.contrast(bg) < minimum {
            out = mix(to, t)
            t += 0.05
        }
        return out
    }

    func color(_ alpha: Double = 1) -> Color {
        Color(.sRGB, red: r / 255, green: g / 255, blue: b / 255, opacity: max(0, min(1, alpha)))
    }
}

/// The looks a v3 widget is drawn in.
enum W3Look {
    case light, dark
    /// iOS accented / clear / vibrant rendering, and the Lock Screen: light and opacity only.
    case tinted
}

struct W3Theme {
    var tinted: Bool
    /// What an accent subtree paints in a tinted look: white in a real widget (the system recolours what is
    /// `widgetAccentable`), a sample tint in previews.
    var tintColor: W3Color
    var base: W3Color
    var gradient: (W3Color, W3Color)?
    var text: W3Color
    var accent: W3Color
    var onAccent: W3Color
    var good: W3Color
    var bad: W3Color
    var warn: W3Color

    static func make(_ doc: W3Doc, look: W3Look, tintColor: W3Color = .white) -> W3Theme {
        let accent0 = W3Color.hex(doc.accent) ?? W3Color(r: 0x5b, g: 0x6e, b: 0xe1)
        if look == .tinted {
            return W3Theme(tinted: true, tintColor: tintColor, base: W3Color(r: 0x20, g: 0x22, b: 0x30), gradient: nil, text: .white,
                           accent: tintColor, onAccent: W3Color(r: 0x20, g: 0x22, b: 0x30), good: .white, bad: .white, warn: .white)
        }
        let dark = look == .dark
        let ink = W3Color(r: 0x1c, g: 0x1c, b: 0x1e)
        var base = dark ? ink : .white
        var gradient: (W3Color, W3Color)?
        switch doc.surface {
        case "tint": base = dark ? ink.mix(accent0, 0.18) : W3Color.white.mix(accent0, 0.1)
        case "accent": base = dark ? accent0.mix(.black, 0.45) : accent0
        case "gradient":
            var g0 = doc.gradient.flatMap { W3Color.hex($0[0]) } ?? accent0
            var g1 = doc.gradient.flatMap { W3Color.hex($0[1]) } ?? accent0.mix(.black, 0.5)
            if dark { g0 = g0.mix(.black, 0.3); g1 = g1.mix(.black, 0.3) }
            gradient = (g0, g1)
            base = g0.mix(g1, 0.5)
        default: break
        }
        let onDark = base.luminance < 0.33
        let text = onDark ? W3Color.white : W3Color(r: 0x14, g: 0x14, b: 0x18)
        let accent = doc.surface == "accent" ? W3Color.white : accent0.readable(on: base)
        func tone(_ l: String, _ d: String) -> W3Color { W3Color.hex(onDark ? d : l)!.readable(on: base) }
        return W3Theme(tinted: false, tintColor: tintColor, base: base, gradient: gradient, text: text, accent: accent,
                       onAccent: accent.luminance > 0.45 ? W3Color(r: 0x14, g: 0x14, b: 0x18) : .white,
                       good: tone("#1f9d4c", "#32d74b"), bad: tone("#d93b41", "#ff6961"), warn: tone("#d97a00", "#ffb340"))
    }

    enum Role { case fg, fill }

    /// A paint string as a colour. [accent]: inside a `tint: "accent"` subtree. A tinted look keeps only light and
    /// opacity: white (the tint in an accent subtree), and a colour FILL outside one is softened to 22 %.
    func paint(_ p: String?, accent inAccent: Bool, role: Role = .fg) -> Color {
        guard let p else { return .clear }
        let parts = p.split(separator: "/")
        var name = parts.first.map(String.init) ?? "text"
        var alpha = parts.dropFirst().reduce(1.0) { $0 * (Double($1) ?? 1) }
        let alias: [String: (String, Double)] = ["text2": ("text", 0.62), "text3": ("text", 0.38), "fill": ("text", 0.08), "sep": ("text", 0.10), "info": ("accent", 1), "base": ("surface", 1)]
        if let a = alias[name] { name = a.0; alpha *= a.1 }
        if tinted {
            if name == "surface" { return .clear }
            let soft = name != "text" && role == .fill && !inAccent ? 0.22 : 1
            return (inAccent ? tintColor : .white).color(min(1, alpha * soft))
        }
        return rgb(name).color(alpha)
    }

    func rgb(_ name: String) -> W3Color {
        if name.hasPrefix("#") { return W3Color.hex(String(name.prefix(7))) ?? text }
        switch name {
        case "accent": return accent
        case "good": return good
        case "bad": return bad
        case "warn": return warn
        case "surface", "base": return base
        case "onAccent": return onAccent
        default: return text
        }
    }

    /// The widget's background (a real widget's container background; previews paint it themselves).
    @ViewBuilder var background: some View {
        if let g = gradient {
            // CSS 160°: from the top, a little left, to the bottom, a little right.
            LinearGradient(colors: [g.0.color(), g.1.color()], startPoint: UnitPoint(x: 0.329, y: 0.03), endPoint: UnitPoint(x: 0.671, y: 0.97))
        } else {
            base.color()
        }
    }
}

// MARK: - Text roles

struct W3Role {
    var size: CGFloat
    var weight: Double
    var rounded = false
    var mono = false
    var tracking: CGFloat = 0
    var tabular = false
    var upper = false
    var color: String = "text"

    static func of(_ name: String?) -> W3Role {
        switch name {
        case "display": return W3Role(size: 40, weight: 700, rounded: true, tracking: -1, tabular: true)
        case "big": return W3Role(size: 26, weight: 700, rounded: true, tracking: -0.5, tabular: true)
        case "title": return W3Role(size: 15, weight: 600)
        case "headline": return W3Role(size: 13, weight: 600)
        case "sub": return W3Role(size: 12, weight: 400, color: "text2")
        case "caption": return W3Role(size: 11, weight: 500, color: "text2")
        case "label": return W3Role(size: 10.5, weight: 650, tracking: 0.4, upper: true, color: "text2")
        case "mono": return W3Role(size: 11.5, weight: 600, mono: true, tabular: true)
        default: return W3Role(size: 13, weight: 400)
        }
    }

    /// Roles that count as overflow when cut with an ellipsis (section 5).
    static func uncuttable(_ name: String?) -> Bool { ["display", "big", "title", "headline", "label"].contains(name ?? "body") }
}

/// A system font at a CSS weight (650 sits between semibold and bold) and a size already scaled for Dynamic Type.
func w3Font(size: CGFloat, weight: Double, rounded: Bool = false, mono: Bool = false) -> Font {
    // CSS weight → UIFont.Weight (regular 0, medium .23, semibold .3, bold .4, heavy .56, black .62).
    let table: [(Double, CGFloat)] = [(100, -0.8), (200, -0.6), (300, -0.4), (400, 0), (500, 0.23), (600, 0.3), (700, 0.4), (800, 0.56), (900, 0.62)]
    let w = min(900, max(100, weight))
    var uw: CGFloat = 0
    for i in 0..<(table.count - 1) where w >= table[i].0 && w <= table[i + 1].0 {
        let t = CGFloat((w - table[i].0) / (table[i + 1].0 - table[i].0))
        uw = table[i].1 + (table[i + 1].1 - table[i].1) * t
    }
    var f: UIFont = mono ? .monospacedSystemFont(ofSize: size, weight: UIFont.Weight(uw)) : .systemFont(ofSize: size, weight: UIFont.Weight(uw))
    if rounded, let d = f.fontDescriptor.withDesign(.rounded) { f = UIFont(descriptor: d, size: size) }
    return Font(f)
}

/// How much the text-size setting scales a role (1 at the default size).
func w3TextScale(_ size: DynamicTypeSize) -> CGFloat {
    let traits = UITraitCollection(preferredContentSizeCategory: UIContentSizeCategory(size))
    return UIFontMetrics(forTextStyle: .body).scaledValue(for: 100, compatibleWith: traits) / 100
}

// MARK: - Icons (section 7)

enum W3Icons {
    static let sf: [String: String] = [
        "tray": "tray", "question": "questionmark.circle", "flask": "flask", "play": "play.fill", "check": "checkmark",
        "clock": "clock", "eye": "eye", "heart": "heart.fill", "film": "film", "briefcase": "briefcase", "send": "paperplane",
        "x": "xmark", "bolt": "bolt.fill", "bike": "bicycle", "mountain": "mountain.2", "flame": "flame.fill",
        "calendar": "calendar", "up": "arrow.up", "down": "arrow.down", "chevron": "chevron.right", "sparkle": "sparkle",
        "timer": "timer", "star": "star.fill", "bell": "bell", "person": "person.fill", "chart": "chart.bar", "dot": "circle.fill",
    ]

    static func symbol(_ name: String?) -> String { sf[name ?? ""] ?? "sparkle" }
}
