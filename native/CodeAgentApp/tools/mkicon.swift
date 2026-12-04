import AppKit
import Foundation

// 与 static/icon.svg 同一套画法的位图版本。
// 用法：
//   swift mkicon.swift <目录>            → icon-32/180/192/512.png（浏览器 favicon / apple-touch / manifest）
//   swift mkicon.swift <目录> iconset    → AppIcon.iconset 全套尺寸（iconutil 打成 icns 给 .app 用）
//   swift mkicon.swift <目录> template   → status-template@2x.png（菜单栏单色模板图）

let args = CommandLine.arguments
let outDir = args.count > 1 ? args[1] : "."
let mode = args.count > 2 ? args[2] : "web"

let blue = NSColor(calibratedRed: 0.298, green: 0.624, blue: 0.996, alpha: 1)
let green = NSColor(calibratedRed: 0.208, green: 0.816, blue: 0.498, alpha: 1)

func glyph(_ s: CGFloat, color: NSColor, lineWidth: CGFloat) {
    color.setStroke()
    let chev = NSBezierPath()
    chev.move(to: NSPoint(x: s * 0.28, y: s * 0.66))
    chev.line(to: NSPoint(x: s * 0.44, y: s * 0.50))
    chev.line(to: NSPoint(x: s * 0.28, y: s * 0.34))
    chev.lineWidth = lineWidth
    chev.lineCapStyle = .round
    chev.lineJoinStyle = .round
    chev.stroke()

    color.setFill()
    NSBezierPath(roundedRect: NSRect(x: s * 0.50, y: s * 0.33, width: s * 0.235, height: s * 0.08),
                 xRadius: s * 0.04, yRadius: s * 0.04).fill()
    NSBezierPath(ovalIn: NSRect(x: s * 0.655, y: s * 0.64, width: s * 0.10, height: s * 0.10)).fill()
}

func draw(_ s: CGFloat) -> NSImage {
    let img = NSImage(size: NSSize(width: s, height: s))
    img.lockFocus()
    let r = NSRect(x: 0, y: 0, width: s, height: s)

    let bg = NSGradient(starting: NSColor(calibratedRed: 0.106, green: 0.133, blue: 0.188, alpha: 1),
                        ending: NSColor(calibratedRed: 0.043, green: 0.055, blue: 0.078, alpha: 1))!
    bg.draw(in: NSBezierPath(roundedRect: r.insetBy(dx: s * 0.015, dy: s * 0.015),
                             xRadius: s * 0.22, yRadius: s * 0.22), angle: 90)

    NSColor(calibratedRed: 0.298, green: 0.624, blue: 0.996, alpha: 0.28).setStroke()
    let ring = NSBezierPath(roundedRect: r.insetBy(dx: s * 0.023, dy: s * 0.023),
                            xRadius: s * 0.21, yRadius: s * 0.21)
    ring.lineWidth = s * 0.016
    ring.stroke()

    glyph(s, color: blue, lineWidth: s * 0.08)
    // 光标块用绿色覆盖一遍（glyph 里统一色，这里补色）
    green.setFill()
    NSBezierPath(roundedRect: NSRect(x: s * 0.50, y: s * 0.33, width: s * 0.235, height: s * 0.08),
                 xRadius: s * 0.04, yRadius: s * 0.04).fill()

    img.unlockFocus()
    return img
}

func drawTemplate(_ s: CGFloat) -> NSImage {
    let img = NSImage(size: NSSize(width: s, height: s))
    img.lockFocus()
    glyph(s, color: .black, lineWidth: s * 0.11)
    img.unlockFocus()
    return img
}

func write(_ img: NSImage, _ path: String) {
    guard let tiff = img.tiffRepresentation, let rep = NSBitmapImageRep(data: tiff),
          let png = rep.representation(using: .png, properties: [:]) else {
        print("mkicon: 渲染失败 \(path)")
        return
    }
    do {
        try png.write(to: URL(fileURLWithPath: path))
        print("mkicon: \(path)")
    } catch {
        print("mkicon: 写失败 \(path) \(error)")
    }
}

switch mode {
case "iconset":
    // iconutil 要求的命名：@2x 文件像素是名义尺寸的两倍
    let specs: [(String, Int)] = [
        ("icon_16x16.png", 16), ("icon_16x16@2x.png", 32),
        ("icon_32x32.png", 32), ("icon_32x32@2x.png", 64),
        ("icon_128x128.png", 128), ("icon_128x128@2x.png", 256),
        ("icon_256x256.png", 256), ("icon_256x256@2x.png", 512),
        ("icon_512x512.png", 512), ("icon_512x512@2x.png", 1024),
    ]
    for (name, px) in specs {
        write(draw(CGFloat(px)), "\(outDir)/\(name)")
    }
case "template":
    write(drawTemplate(36), "\(outDir)/status-template@2x.png")
default:
    for px in [32, 180, 192, 512] {
        write(draw(CGFloat(px)), "\(outDir)/icon-\(px).png")
    }
}
