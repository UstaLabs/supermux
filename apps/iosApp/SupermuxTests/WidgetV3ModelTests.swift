import XCTest
@testable import Supermux

/// Widgets v3: the broker-normalized fixtures (apps/shared/src/commonTest/resources/widgets-v3) parse into layout
/// trees, the fitting order follows section 5, and the theme maths matches the reference renderer.
final class WidgetV3ModelTests: XCTestCase {
    private func fixture(_ name: String) throws -> W3Doc {
        let dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../shared/src/commonTest/resources/widgets-v3").standardized
        let data = try Data(contentsOf: dir.appendingPathComponent("\(name).json"))
        let json = try JSONDecoder().decode(JSONValue.self, from: data)
        return try XCTUnwrap(W3Doc.parse(json), name)
    }

    func testEveryFixtureHasAllSixLayoutsAndTheLockScreen() throws {
        for name in ["issues", "growth", "jobs", "ride"] {
            let doc = try fixture(name)
            XCTAssertEqual(Set(doc.layouts.keys), ["slim", "small", "medium", "tall", "large", "xlarge"], name)
            XCTAssertNotNil(doc.lockCircular, name)
            XCTAssertNotNil(doc.lockRectangular, name)
            XCTAssertFalse(doc.lockInline?.isEmpty ?? true, name)
        }
    }

    func testTheRideSceneArrivesAsDrawOps() throws {
        let small = try XCTUnwrap(try fixture("ride").layouts["small"])
        XCTAssertTrue(small.bleed)
        let scene = try XCTUnwrap(small.children.first { $0.kind == .draw })
        XCTAssertTrue(scene.fill)
        XCTAssertEqual(scene.fit, "cover")
        XCTAssertGreaterThan(scene.ops.count, 4)
        guard case .linear = scene.ops[0].fill else { return XCTFail("sky is a linear gradient") }
    }

    func testListRowsDropLastFirstAndNeverTheFirst() throws {
        let large = try XCTUnwrap(try fixture("issues").layouts["large"])
        let list = try XCTUnwrap(large.children.first { $0.kind == .list })
        let order = large.dropOrder(w: 332, h: 350, at: Date())
        let rowOrder = order.compactMap { id in list.rows.firstIndex { $0.id == id } }
        XCTAssertFalse(rowOrder.contains(0))
        XCTAssertEqual(rowOrder, rowOrder.sorted(by: >))
    }

    func testUnknownNodesAreSkipped() throws {
        let json = try JSONDecoder().decode(JSONValue.self, from: Data("""
        {"v":3,"title":"T","theme":{"accent":"#5b6ee1"},"layouts":{"small":{"type":"col","children":[
          {"type":"hologram","x":1},{"type":"text","text":"ok","wat":true}]}}}
        """.utf8))
        let doc = try XCTUnwrap(W3Doc.parse(json))
        XCTAssertEqual(doc.layout("large")?.children.map(\.kind), [.text])
    }

    func testPathDataParses() {
        let p = W3Parser.path("M0 2 L100 9 C1 2 3 4 5 6 L-1.5e1 .5Z")
        XCTAssertFalse(p.isEmpty)
        XCTAssertEqual(p.boundingRect.minX, -15, accuracy: 0.001)
    }

    // MARK: Section 9: time conditions

    private func at(_ s: String) throws -> Date { try XCTUnwrap(W3Parser.date(s), s) }

    /// The texts of a layout that exist at a size and moment, in document order.
    private func texts(_ n: W3Node, w: CGFloat = 300, h: CGFloat = 130, at now: Date) -> [String] {
        guard n.when?.ok(w, h, at: now) ?? true else { return [] }
        return (n.kind == .text ? [n.text].compactMap { $0 } : []) + n.children.flatMap { texts($0, w: w, h: h, at: now) }
    }

    func testTheCalendarChangesAtItsOwnTimes() throws {
        let doc = try fixture("calendar")
        XCTAssertEqual(doc.changes, [try at("2026-12-03T07:30:00Z"), try at("2026-12-03T08:00:00Z")])
        for cls in ["small", "medium"] {
            let root = try XCTUnwrap(doc.layouts[cls])
            let before = texts(root, at: try at("2026-12-03T07:29:59Z"))
            XCTAssertTrue(before.contains("Standup"), cls)
            XCTAssertFalse(before.contains("Design review"), cls)
            let during = texts(root, at: try at("2026-12-03T07:30:00Z"))
            XCTAssertFalse(during.contains("Standup"), cls)
            XCTAssertTrue(during.contains("Design review"), cls)
            XCTAssertFalse(during.contains("Nothing else today"), cls)
            let after = texts(root, at: try at("2026-12-03T08:00:00Z"))
            XCTAssertEqual(after.filter { ["Standup", "Design review", "Nothing else today"].contains($0) }, ["Nothing else today"], cls)
        }
    }

    func testAHiddenTimeNodeIsNotDroppableEither() throws {
        let root = try XCTUnwrap(try fixture("calendar").layouts["small"])
        let standup = try XCTUnwrap(root.children.first { $0.text == "Standup" })
        let order = root.dropOrder(w: 140, h: 140, at: try at("2026-12-03T07:45:00Z"))
        XCTAssertFalse(order.contains(standup.id))
    }

    func testTimelineEntriesFollowTheChanges() throws {
        let doc = try fixture("calendar")
        let c1 = try at("2026-12-03T07:30:00Z"), c2 = try at("2026-12-03T08:00:00Z")
        let early = try at("2026-12-03T06:00:00Z")
        XCTAssertEqual(doc.entryDates(now: early), [early, c1, c2])
        // A change exactly at now is now's own entry.
        XCTAssertEqual(doc.entryDates(now: c1), [c1, c2])
        XCTAssertEqual(doc.entryDates(now: try at("2026-12-03T09:00:00Z")).count, 1)
        // Further than 24 hours ahead waits for a later timeline.
        let dayBefore = try at("2026-12-02T07:45:00Z")
        XCTAssertEqual(doc.entryDates(now: dayBefore), [dayBefore, c1])
        XCTAssertEqual(W3Doc.entryDates(changes: [c1], now: c1.addingTimeInterval(-24 * 3600)), [c1.addingTimeInterval(-24 * 3600), c1])
        // Unsorted, duplicated and too many: in order, at most 48 after now.
        let now = try at("2026-12-03T00:00:00Z")
        let many = (1...60).map { now.addingTimeInterval(Double($0) * 60) }
        let dates = W3Doc.entryDates(changes: many.reversed() + [many[0]], now: now)
        XCTAssertEqual(dates.count, 49)
        XCTAssertEqual(dates.first, now)
        XCTAssertEqual(Array(dates.dropFirst()), Array(many.prefix(48)))
    }

    func testThemeKeepsTheAccentReadable() {
        let light = W3Color.hex("#ffb347")!.readable(on: .white)
        XCTAssertGreaterThanOrEqual(light.contrast(.white), 3)
        XCTAssertEqual(W3Color.hex("#fff")!, .white)
    }
}
