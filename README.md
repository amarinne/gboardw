# GboardW

GboardW swaps Gboard's Vietnamese Telex composition engine for
[Vikey](https://github.com/tonyminibot/Vikey) while keeping Gboard's keyboard
interface. The goal is accurate Vietnamese typing without selecting suggestions.

Starting with **0.2.0**, this replaces the earlier `w` rule patch with a native
Vikey engine and a Gboard composition adapter.

## Typing behavior

- Telex keys compose directly in the text field. For example, `bwosng `,
  `buwosng `, and `buowsng ` produce `bướng `.
- Spaces and punctuation commit the current word. Only the current word remains
  in preedit, the editor's active composing range.
- The engine retains limited context for bilingual spelling repairs and
  immediate backspace undo. Undo reopens only the last word.
- Field changes and external edits clear the adapter's retained context.

Vikey's spelling and language heuristics still have ambiguities, especially in
programming identifiers and mixed-language text. This release keeps the pinned
upstream behavior.

## Install or upgrade

Requires Android 12 or later, LSPosed, and Gboard's Vietnamese Telex layout.

1. Install the [release APK](https://github.com/amarinne/gboardw/releases).
   It updates package `com.ez.gboardw` with the existing GboardW signing key.
   Do not uninstall the existing module first.
2. Enable **GboardW** in LSPosed and select **Gboard** as its scope.
3. If you used **Private Gboard engine evaluation**, disable that module's
   Gboard scope. Run only one engine adapter.
4. Restart Gboard and open a text field with Vietnamese Telex selected.

The engine is enabled by default for Gboard's `ime_vietnamese` layout. Other
layouts and unsupported fields or input events use Gboard's normal handling.
To return to stock composition, disable GboardW's Gboard scope and restart Gboard.

## Gboard updates and current status

GboardW uses semantic DexKit discovery and persistent descriptor caching rather
than an exact version allowlist. Host APK or module changes invalidate the cache.
Every cache hit still receives live structural preflight. A valid warm launch
performs no DexKit scan.

Missing or ambiguous interfaces leave the engine inactive. Discovery helps with
renaming, but cannot guarantee compatibility after Gboard changes its behavior.

This is an experimental release for daily-use testing. The predecessor adapter
passed resolver and preflight checks on Gboard 18.1 and
18.4.1.985164140. Those checks do not establish typing compatibility with every
Gboard update. The newly packaged 0.2.0 APK and newer pending Gboard updates still
need live typing validation.

See [verification](docs/verification-0.2.0.md) and the
[release notes](docs/release-0.2.0.md) for the checks and limitations.

## Build and test

Use JDK 21, Python 3, a C++17 host compiler, Android SDK 36, and Android NDK
`27.0.12077973`. The pinned Vikey engine source is included in
[third_party/vikey](third_party/vikey); building does not fetch a moving revision.

Set `JAVA_HOME` and `ANDROID_HOME` to your JDK and SDK. Put disposable outputs in
an external directory:

```sh
export GBOARDW_BUILD_ROOT=/path/to/disposable/gboardw-build
export GBOARDW_JNI_DIR="$GBOARDW_BUILD_ROOT/checks/host-jni"
bash gaps/check.sh third_party/vikey "$GBOARDW_BUILD_ROOT/checks"
./gradlew --project-cache-dir "$GBOARDW_BUILD_ROOT/gradle-project" \
  :app:testDebugUnitTest :app:assembleDebug
```

Release builds use `:app:assembleRelease` and require the original GboardW signing
key through the ignored `keystore.properties` file. The release task does not
fall back to debug signing. Do not install a debug-signed APK over release GboardW.

Inspect an APK with:

```sh
python3 verify-package.py /path/to/gboardw-0.2.0.apk /path/to/package-check.json
```

## Diagnostics and rollback

The module exposes protected ADB broadcasts through its production hook boundary.
Replace `SERIAL` with the intended device's ADB serial.

```sh
adb -s SERIAL shell am broadcast -p com.google.android.inputmethod.latin \
  -a com.ez.gboardw.DIAGNOSTIC
```

Diagnostics report resolver state, cache counters, engine activation, and editor
status. They do not include typed text.

Disable the engine without clearing keyboard data:

```sh
adb -s SERIAL shell am broadcast -p com.google.android.inputmethod.latin \
  -a com.ez.gboardw.CONFIGURE --ez enabled false
```

To enable it again, first open the intended Vietnamese Telex layout, then run:

```sh
adb -s SERIAL shell am broadcast -p com.google.android.inputmethod.latin \
  -a com.ez.gboardw.CONFIGURE --ez enabled true --es ime_id ime_vietnamese
```

Close and reopen the field after changing configuration. These broadcasts require
Android's `DUMP` permission; ordinary applications cannot change the configuration.

## License and attribution

The integrated engine distribution is licensed under
[GPL-3.0](LICENSE). Earlier GboardW releases declared the MIT license.

Vikey is derived from [OpenKey](https://github.com/tuyenvm/OpenKey), by Tuyen Mai.
This release uses Vikey revision
[`a2df74f1c44a7f9c0aafbf8541cf473002780946`](https://github.com/tonyminibot/Vikey/tree/a2df74f1c44a7f9c0aafbf8541cf473002780946).
The bundled source, original copyright headers, license, upstream
[acknowledgements](third_party/vikey/ACKNOWLEDGEMENTS.md), and
[file hashes](third_party/vikey/UPSTREAM.json) preserve its provenance.

DexKit 2.2.0 supplies symbol discovery. Its Java/Kotlin bindings use Apache-2.0,
and its unmodified shared native library uses LGPL-3.0. See the
[DexKit notice](app/src/main/assets/dexkit-notices.txt) and accompanying license
texts. Gboard remains a separate application and is not included in this project.
