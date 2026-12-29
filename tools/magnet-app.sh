#!/usr/bin/env bash
# A tiny app without code that says it opens magnet links: a torrent client for the emulator test.
#   magnet-app.sh <apk to write>
set -euo pipefail
OUT="$(realpath "$1")"; W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
BT="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
cat > "$W/AndroidManifest.xml" <<'X'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="app.wm.magnet">
    <uses-permission android:name="android.permission.INTERNET" />
    <application android:label="Magnet test" android:hasCode="false">
        <activity android:name="android.app.Activity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="magnet" />
            </intent-filter>
        </activity>
    </application>
</manifest>
X
"$BT/aapt2" link -o "$W/a.apk" -I "$ANDROID_HOME/platforms/android-36/android.jar" --manifest "$W/AndroidManifest.xml" --min-sdk-version 24 --target-sdk-version 35 --version-code 1 --version-name 1
"$BT/zipalign" -f 4 "$W/a.apk" "$W/b.apk"
keytool -genkeypair -keystore "$W/k" -storepass testtest -keypass testtest -alias t -keyalg RSA -keysize 2048 -validity 30 -dname CN=test 2>/dev/null
"$BT/apksigner" sign --ks "$W/k" --ks-pass pass:testtest --out "$OUT" "$W/b.apk"
