import AppKit
import Foundation

// 与 static/icon.svg 同一套画法的位图版本：浏览器 apple-touch-icon / manifest 需要 PNG。
// 用法：swift mkicon.swift <输出目录>

let outDir = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "."

func draw(_ s: CGFloat) -> NSImage {
    let img = NSImage(size: NSSize(width: s, height: s))
    img.lockFocus()
    let r = NSRect(x: 0, y: 0, width: s, height: s)

    let bg = NSGradient(starting: NSColor(calibratedRed: 0.106, green: 0.133, blue: 0.188, alpha: 1),
                        ending: NSColor(calibratedRed: 0.043, green: 0.055, blue: 0.078, alpha: 1))!
    let squircle = NSBezierPath(roundedRect: r.insetBy(dx: s * 0.015, dy: s * 0.015),
                                xRadius: s * 0.22, yRadius: s * 0.22)
    bg.draw(in: squircle, angle: 90)

    NSColor(calibratedRed: 0.298, green: 0.624, blue: 0.996, alpha: 0.28).setStroke()
    let ring = NSBezierPath(roundedRect: r.insetBy(dx: s * 0.023, dy: s * 0.023),
                            xRadius: s * 0.21, yRadius: s * 0.21)
    ring.lineWidth = s * 0.016
    ring.stroke()

    // 提示符折线
    let blue = NSColor(calibratedRed: 0.298, green: 0.624, blue: 0.996, alpha: 1)
    blue.setStroke()
    let chev = NSBezierPath()
    chev.move(to: NSPoint(x: s * 0.28, y: s * 0.66))
    chev.line(to: NSPoint(x: s * 0.44, y: s * 0.50))
    chev.line(to: NSPoint(x: s * 0.28, y: s * 0.34))
    chev.lineWidth = s * 0.08
    chev.lineCapStyle = .round
    chev.lineJoinStyle = .round
    chev.stroke()

    // 光标块
    NSColor(calibratedRed: 0.208, green: 0.816, blue: 0.498, alpha: 1).setFill()
    let cursor = NSBezierPath(roundedRect: NSRect(x: s * 0.50, y: s * 0.33, width: s * 0.235, height: s * 0.08),
                              xRadius: s * 0.04, yRadius: s * 0.04)
    cursor.fill()

    // 右上角状态点
    blue.setFill()
    let dot = NSBezierPath(ovalIn: NSRect(x: s * 0.655, y: s * 0.64, width: s * 0.10, height: s * 0.10))
    dot.fill()

    img.unlockFocus()
    return img
}

for px in [32, 180, 192, 512] {
    let img = draw(CGFloat(px))
    guard let tiff = img.tiffRepresentation, let rep = NSBitmapImageRep(data: tiff),
          let png = rep.representation(using: .png, properties: [:]) else {
        print("mkicon: 渲染失败 \(px)")
        continue
    }
    let path = "\(outDir)/icon-\(px).png"
    do {
        try png.write(to: URL(fileURLWithPath: path))
        print("mkicon: \(path)")
    } catch {
        print("mkicon: 写失败 \(path) \(error)")
    }
}
