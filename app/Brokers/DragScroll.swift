import AppKit
import SwiftUI

/// Click-and-drag to scroll, like on a phone: grab the page with the mouse, pull it up or down, let go and it
/// keeps gliding and slows to a stop. Only in scroll views marked with `.dragToScroll()`. A drag that is
/// mostly sideways is left alone, so chart hovering, buttons and text fields work as before.
enum DragScroll {
    private static let marked = NSHashTable<NSScrollView>.weakObjects()
    private static var monitor: Any?

    // Current gesture.
    private static var scroll: NSScrollView?
    private static var start: NSPoint = .zero
    private static var last: NSPoint = .zero
    private static var active = false
    private static var samples: [(t: TimeInterval, y: CGFloat)] = []

    // Glide after release.
    private static var glide: Timer?
    private static var velocity: CGFloat = 0  // window points per second, + = content moves up

    static func mark(_ sv: NSScrollView) {
        marked.add(sv)
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(
            matching: [.leftMouseDown, .leftMouseDragged, .leftMouseUp, .scrollWheel]
        ) { handle($0) }
    }

    private static func handle(_ e: NSEvent) -> NSEvent? {
        switch e.type {
        case .scrollWheel:
            stopGlide()  // trackpad / wheel takes over
            return e
        case .leftMouseDown:
            stopGlide()
            scroll = nil
            active = false
            guard e.modifierFlags.intersection([.command, .shift, .option, .control]).isEmpty,
                  let w = e.window, w.attachedSheet == nil,
                  let sv = target(in: w, at: e.locationInWindow) else { return e }
            scroll = sv
            start = e.locationInWindow
            last = start
            samples = [(e.timestamp, start.y)]
            return e
        case .leftMouseDragged:
            guard let sv = scroll else { return e }
            let p = e.locationInWindow
            if !active {
                let dx = abs(p.x - start.x), dy = abs(p.y - start.y)
                if dx > 8 && dx > dy { scroll = nil; return e }   // sideways: leave it to the view
                guard dy > 6 && dy > dx else { return e }
                active = true
                last = p
                NSCursor.closedHand.push()
            }
            move(sv, by: p.y - last.y)
            last = p
            samples.append((e.timestamp, p.y))
            samples.removeAll { e.timestamp - $0.t > 0.1 }
            return nil
        case .leftMouseUp:
            guard let sv = scroll else { return e }
            scroll = nil
            guard active else { return e }
            active = false
            NSCursor.pop()
            if let a = samples.first, let b = samples.last, b.t - a.t > 0.01, e.timestamp - b.t < 0.06 {
                startGlide(sv, velocity: (b.y - a.y) / CGFloat(b.t - a.t))
            }
            // Finish whatever the press started without clicking it (the content moved under the pointer).
            return NSEvent.mouseEvent(with: .leftMouseUp, location: NSPoint(x: -10_000, y: -10_000),
                                      modifierFlags: e.modifierFlags, timestamp: e.timestamp,
                                      windowNumber: e.windowNumber, context: nil, eventNumber: e.eventNumber,
                                      clickCount: e.clickCount, pressure: 0) ?? e
        default:
            return e
        }
    }

    /// Innermost scroll view under the pointer that can scroll vertically, inside a marked one.
    private static func target(in w: NSWindow, at p: NSPoint) -> NSScrollView? {
        guard let root = w.contentView, let hit = root.hitTest(root.convert(p, from: nil)) else { return nil }
        if hit is NSText || hit is NSTextField || hit is NSScroller || hit is NSControl && !(hit is NSTableView) {
            return nil
        }
        var v: NSView? = hit
        var candidate: NSScrollView?
        while let cur = v {
            if let sv = cur as? NSScrollView {
                if candidate == nil && canScroll(sv) { candidate = sv }
                if marked.contains(sv) { return candidate }
            }
            v = cur.superview
        }
        return nil
    }

    private static func canScroll(_ sv: NSScrollView) -> Bool {
        guard let doc = sv.documentView else { return false }
        return doc.frame.height > sv.contentView.bounds.height + 1
    }

    /// dy: pointer movement in window points (+ = up). The content follows the pointer.
    @discardableResult
    private static func move(_ sv: NSScrollView, by dy: CGFloat) -> Bool {
        guard let doc = sv.documentView else { return false }
        let clip = sv.contentView
        var o = clip.bounds.origin
        o.y += doc.isFlipped ? dy : -dy
        let lo = doc.frame.minY, hi = max(lo, doc.frame.maxY - clip.bounds.height)
        let clamped = min(max(o.y, lo), hi)
        let moved = clamped != clip.bounds.origin.y
        o.y = clamped
        clip.scroll(to: o)
        sv.reflectScrolledClipView(clip)
        return moved && clamped == o.y
    }

    private static func startGlide(_ sv: NSScrollView, velocity v: CGFloat) {
        guard abs(v) > 60 else { return }
        velocity = max(-6000, min(6000, v))
        var prev = ProcessInfo.processInfo.systemUptime
        let t = Timer(timeInterval: 1.0 / 120, repeats: true) { [weak sv] _ in
            MainActor.assumeIsolated {
                guard let sv else { stopGlide(); return }
                let now = ProcessInfo.processInfo.systemUptime
                let dt = now - prev
                prev = now
                let before = sv.contentView.bounds.origin.y
                move(sv, by: velocity * CGFloat(dt))
                velocity *= CGFloat(pow(0.997, dt * 1000))  // eases out over ~1 s
                if abs(velocity) < 15 || sv.contentView.bounds.origin.y == before { stopGlide() }
            }
        }
        RunLoop.main.add(t, forMode: .common)
        glide = t
    }

    private static func stopGlide() {
        glide?.invalidate()
        glide = nil
        velocity = 0
    }
}

private struct DragScrollMarker: NSViewRepresentable {
    final class Marker: NSView {
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let sv = enclosingScrollView { DragScroll.mark(sv) }
        }
        override func hitTest(_ point: NSPoint) -> NSView? { nil }
    }
    func makeNSView(context: Context) -> Marker { Marker() }
    func updateNSView(_ nsView: Marker, context: Context) {}
}

extension View {
    /// Put on the content of a ScrollView: lets the mouse grab and drag it (see `DragScroll`).
    func dragToScroll() -> some View {
        background(DragScrollMarker())
    }
}
