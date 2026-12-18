#!/bin/bash
# Builds DropRelay.app into mac/build. Needs only the Xcode Command Line Tools.
set -euo pipefail
cd "$(dirname "$0")"

# One build for each kind of Mac, in separate folders so they don't trip over each other, then joined.
# Swift says where it puts them, since that has moved between versions. Any earlier program is deleted first, so a build
# that lands somewhere else stops here instead of packaging an old one.
ARM=(-c release --arch arm64)
X86=(-c release --triple x86_64-apple-macosx14.0 --scratch-path .build-x86)
ARM_BIN="$(swift build "${ARM[@]}" --show-bin-path)/DropRelay"
X86_BIN="$(swift build "${X86[@]}" --show-bin-path)/DropRelay"
rm -f "$ARM_BIN" "$X86_BIN"
swift build "${ARM[@]}"
swift build "${X86[@]}"

APP=build/DropRelay.app
rm -rf "$APP" build/AppIcon.iconset
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
lipo -create "$ARM_BIN" "$X86_BIN" -output "$APP/Contents/MacOS/DropRelay"
# Swift leaves debug records in the program that name the folder it was built in. It runs the same without them.
strip -S "$APP/Contents/MacOS/DropRelay"
cp Resources/Info.plist "$APP/Contents/"

# The small helper that puts files on the clipboard (Tools/dropclip.swift), one build for each kind of Mac.
mkdir -p "$APP/Contents/Helpers" build/clip
swiftc -O -target arm64-apple-macos14.0 Tools/dropclip.swift -o build/clip/dropclip-arm64
swiftc -O -target x86_64-apple-macos14.0 Tools/dropclip.swift -o build/clip/dropclip-x86
lipo -create build/clip/dropclip-arm64 build/clip/dropclip-x86 -output "$APP/Contents/Helpers/dropclip"

swift Tools/make-icon.swift build/AppIcon.iconset
iconutil -c icns build/AppIcon.iconset -o "$APP/Contents/Resources/AppIcon.icns"

# Nothing that gets published may name this Mac's home folder.
if LC_ALL=C grep -rqaF "$HOME" "$APP"; then
  echo "The app still contains $HOME, so it wasn't packaged." >&2
  exit 1
fi

# Signing. With a Developer ID certificate, set DROPRELAY_SIGN_ID to its name ("Developer ID Application: …") and
# DROPRELAY_NOTARY_PROFILE to a profile saved with `xcrun notarytool store-credentials`: the app is then signed,
# notarized by Apple and stapled, so it opens without any warning. Without them it's signed for this Mac only.
SIGN_ID="${DROPRELAY_SIGN_ID:--}"
if [ "$SIGN_ID" = "-" ]; then
  # No hardened runtime on the helper: with it, files on the mount never show up on the clipboard for other apps.
  codesign --force --sign - "$APP/Contents/Helpers/dropclip"
  codesign --force --sign - --options runtime "$APP"
else
  codesign --force --sign "$SIGN_ID" --options runtime --timestamp "$APP/Contents/Helpers/dropclip"
  codesign --force --sign "$SIGN_ID" --options runtime --timestamp "$APP"
fi
codesign --verify --strict "$APP"

# Zipped with ditto, which keeps the bundle intact for download, leaving out Finder's extra attributes.
zipit() { rm -f build/DropRelay-mac.zip; ditto -c -k --norsrc --noextattr --keepParent "$APP" build/DropRelay-mac.zip; }
zipit
if [ "$SIGN_ID" != "-" ] && [ -n "${DROPRELAY_NOTARY_PROFILE:-}" ]; then
  xcrun notarytool submit build/DropRelay-mac.zip --keychain-profile "$DROPRELAY_NOTARY_PROFILE" --wait
  xcrun stapler staple "$APP"
  zipit
fi

# Signed for the app's updater, which only installs zips signed with this key (see Tools/sign-update.swift).
if [ -f "$HOME/.config/droprelay/update.key" ]; then
  swift Tools/sign-update.swift build/DropRelay-mac.zip
else
  echo "No update key: the zip isn't signed for the updater." >&2
fi
echo "Built $(pwd)/$APP and build/DropRelay-mac.zip"
