# GboardW 0.2.0 — Vikey engine swap

This release replaces the previous Vietnamese `w` rule patch with a
[Vikey](https://github.com/tonyminibot/Vikey)-based composition engine, while
keeping Gboard's keyboard interface. The goal is accurate Vietnamese typing
without selecting suggestions.

- Handles Vietnamese Telex directly, including `bwosng ` → `bướng `.
- Commits each word at spaces and punctuation while retaining limited context
  for bilingual spelling repairs and immediate backspace undo.
- Uses semantic DexKit discovery and cached descriptors across Gboard updates.
  Missing or ambiguous interfaces leave the engine inactive.

## Upgrade

Install `gboardw-0.2.0.apk` over GboardW. It retains package `com.ez.gboardw`, uses
the original release signing key, and raises the version code to 10. No uninstall
is required.

Enable **GboardW** with **Gboard** as its LSPosed scope. If you used the separate
**Private Gboard engine evaluation** module, disable its Gboard scope to prevent
overlapping engines. Restart Gboard and reopen the text field. The engine starts
enabled for the Vietnamese Telex layout.

## Validation and limits

The integrated code passes 60 JVM tests and 147 JNI assertions. Adapter parity
covers 54 typing sequences, 516 intermediate states, and 94 word boundaries with
empty preedit. Predecessor resolver checks passed on Gboard 18.1 and
18.4.1.985164140, including warm launches with zero scans.

This is a prerelease for daily-use testing. The new 0.2.0 package build still
needs live typing validation, and newer Gboard updates remain unverified.
Known Vikey spelling and mixed-language ambiguities remain.

To roll back the behavior, disable GboardW's Gboard scope and restart Gboard.
Do not clear Gboard data.

## Source and attribution

The release includes Vikey engine source pinned to
`a2df74f1c44a7f9c0aafbf8541cf473002780946`, derived from OpenKey. The integrated
distribution uses GPL-3.0, with upstream attribution and DexKit license notices.
The repository at this release tag contains the engine, adapter, and build scripts.
