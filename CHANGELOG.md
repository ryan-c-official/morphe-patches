# Changelog

## 2.0.0

Add **Google Flow** (`com.google.android.apps.labs.whisk`) patch set — four patches targeting
the Java/smali layer of this Flutter AOT app:

- **Disable Firebase Analytics** — stubs the single dispatcher method (structurally located by
  ExecutorService field read + execute() call pattern) that all 28 Firebase Analytics event
  paths funnel through. Also kills Visual Elements interaction forwarding. No R8 names
  hard-coded.
- **Disable Primes telemetry** — stubs ClearcutMetricSnapshotTransmitter's upload method to
  return null, killing all Primes/Clearcut performance telemetry (network timing, memory,
  battery, jank, crash traces) under log source LABS_WHISK_ANDROID_PRIMES.
- **Disable CUI timers** — stubs the CUI (Critical User Journey) channel handler's
  onMethodCall to return success(null), preventing 51 user-flow timers from firing and
  blocking Google One intervention triggers. Located by the "startCui"/"endCui"/"cancelCui"
  string anchors.
- **Remove Google One upsells** — stubs GoogleOneFlowActivity.onCreate to immediately finish(),
  preventing the subscription/upgrade/storage-purchase UI from ever rendering. Every launch
  behaves as an instant user-cancel.

All patches are Java/smali only — no Dart AOT editing required. The Firebase and CUI patches
use structural anchoring (no R8 names); Primes and Google One reference non-obfuscated class
names from the Google SDK.

## 1.2.0

- **Raise uploaded image quality** is now build-independent. It no longer anchors on the R8 names
  `Lspe;` / `Lu79;`, which change every release; it finds the image request by constructor *shape*
  `(X, Uri, I, Y)` and derives the JPEG encoder from that same type. It also refuses to patch when
  no call site passes 512/1080 into the int slot, so a shape-alike constructor elsewhere in the app
  cannot be mangled.
- **Hide Computer mode chip** anchors on structure too: the one method that both calls a chip
  renderer and reads the chip flag. No obfuscated name is hard-coded in either patch.

## 1.1.0

- Add **Hide Computer mode chip** for Perplexity (`ai.perplexity.app.android`).
  Removes the Computer button from the search input bar; the remaining mode chips and the model
  picker reflow into its place, so the bar keeps its original height and spacing. Computer stays
  reachable from its own tab.

## 1.0.0

- Add **Raise uploaded image quality** for Perplexity (`ai.perplexity.app.android`).
  Uploads keep their full resolution - the client's 1080 px project cap, 512 px project-file cap
  and 1024 px voice cap all become 8192 px - and are compressed at JPEG quality 100 instead of
  80/85.
