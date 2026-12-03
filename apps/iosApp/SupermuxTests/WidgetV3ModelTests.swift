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
        let order = large.dropOrder(w: 332, h: 350)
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

    func testThemeKeepsTheAccentReadable() {
        let light = W3Color.hex("#ffb347")!.readable(on: .white)
        XCTAssertGreaterThanOrEqual(light.contrast(.white), 3)
        XCTAssertEqual(W3Color.hex("#fff")!, .white)
    }
}
