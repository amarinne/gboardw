# GboardW 0.2.0 verification

## Checked on the integrated source

- 60 JVM tests cover resolver cache, host contracts, event policy, composer
  lifecycle, guarded editor writes, and the ordered Gboard editor snapshot.
- 147 JNI assertions cover 44 real-engine typing vectors and lifecycle cases.
- Independent native Driver parity covers 54 sequences and all 516 intermediate
  states. All 94 tested word boundaries have empty editor preedit.
- APK inspection checks package identity, version, Xposed entrypoint and metadata,
  ARM64 and x86_64 libraries, and exclusion of compile-only Xposed and test APIs.
- Release signing verification compares the certificate with the installed
  GboardW APK. The new version code exceeds the installed version code.

## Evidence reused from the predecessor adapter

The engine and adapter were validated before their package and native JNI names
were migrated to GboardW. The engine algorithm and resolver predicates are
unchanged. The 0.2.0 package uses a new configuration and cache namespace, enables
Vietnamese Telex by default, and retains GboardW's application ID and release key.

The predecessor resolved and preflighted 38 roles on Gboard 18.1 and
18.4.1.985164140. Cold runs used one scan and one bridge. Warm runs used zero
scans and bridges with fresh preflight. These are resolver checks, not a claim
that every typing feature works on those versions.

## Remaining limits

Live typing with the newly packaged release and extended daily use are not yet
verified. A newer pending Gboard update is not verified. The owner will trial
this release.

Editor guards use Gboard's ordered context snapshot, which includes queued
Gboard writes and delivered selection changes. They cannot acknowledge every
asynchronous application write or prevent an application edit that Gboard has
not received yet. The adapter does not claim atomic compare-and-swap semantics.

Upstream language and spelling ambiguities are retained. Input is limited to the
supported Vietnamese Telex layout, text fields, and supported key events. Other
input follows Gboard's normal path.
