#!/bin/zsh
# 构建 → 组装 .app → ad-hoc 签名。不依赖 Xcode（纯 Command Line Tools 即可）。
#   ./build.sh            只构建
#   ./build.sh --install  构建并安装到 ~/Applications
#   ./build.sh --run      构建并直接打开
set -uo pipefail
cd "$(dirname "$0")"

NAME="CodeAgent"
BUNDLE_ID="com.codeagent.native"
VERSION="0.1.0"
APP="$NAME.app"

echo "==> swift build -c release"
if ! swift build -c release; then
  echo "构建失败"
  exit 1
fi

BIN=".build/release/$NAME"
[[ -x "$BIN" ]] || { echo "找不到产物 $BIN"; exit 1; }

echo "==> 组装 $APP"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$BIN" "$APP/Contents/MacOS/$NAME"

echo "==> App 图标（与浏览器 icon.svg 同源画法）"
rm -rf .build/AppIcon.iconset
mkdir -p .build/AppIcon.iconset
swift tools/mkicon.swift .build/AppIcon.iconset iconset >/dev/null || { echo "图标生成失败"; exit 1; }
iconutil -c icns .build/AppIcon.iconset -o "$APP/Contents/Resources/AppIcon.icns" || { echo "icns 打包失败"; exit 1; }
swift tools/mkicon.swift "$APP/Contents/Resources" template >/dev/null || { echo "菜单栏模板图失败"; exit 1; }

cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>$NAME</string>
  <key>CFBundleDisplayName</key><string>code-agent</string>
  <key>CFBundleIdentifier</key><string>$BUNDLE_ID</string>
  <key>CFBundleExecutable</key><string>$NAME</string>
  <key>CFBundleIconFile</key><string>AppIcon</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>LSMinimumSystemVersion</key><string>14.0</string>
  <key>LSApplicationCategoryType</key><string>public.app-category.developer-tools</string>
  <key>NSHumanReadableCopyright</key><string>local build</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSSupportsAutomaticTermination</key><false/>
  <key>NSSupportsSuddenTermination</key><false/>
  <!-- 后端是 127.0.0.1 明文 HTTP，ATS 必须显式放行本机 -->
  <key>NSAppTransportSecurity</key>
  <dict>
    <key>NSAllowsLocalNetworking</key><true/>
    <key>NSAllowsArbitraryLoads</key><false/>
  </dict>
  <!-- 通知分类要在 Info.plist 里声明，横幅动作按钮才会出现 -->
  <key>NSUserNotificationAlertStyle</key><string>alert</string>
</dict>
</plist>
PLIST

echo "==> ad-hoc 签名"
codesign --force --sign - "$APP" || { echo "签名失败"; exit 1; }
codesign --verify --verbose=1 "$APP" || true

if [[ "${1:-}" == "--install" ]]; then
  mkdir -p "$HOME/Applications"
  rm -rf "$HOME/Applications/$APP"
  cp -R "$APP" "$HOME/Applications/"
  xattr -dr com.apple.quarantine "$HOME/Applications/$APP" 2>/dev/null || true
  echo "==> 已安装到 ~/Applications/$APP"
fi

if [[ "${1:-}" == "--run" ]]; then
  open "$APP"
  echo "==> 已启动"
fi

echo "完成：$(pwd)/$APP"
