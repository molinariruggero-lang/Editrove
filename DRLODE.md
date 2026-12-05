# Dr.Lode News — 1.0 alpha 01

Independent AGPL-3.0 fork of Editrove (mgmourad/Editrove), originally based on OpenWire. See LICENSE and upstream credits.

This first development build adds the application identity, Italy edition, initial Italian interface strings, Italian topic names and a candidate newsroom list. The original feed and reader still exist; this is **not yet the free-only release**. Candidate newsrooms may publish paid content. Before release, implement a conservative publisher allowlist and per-article paywall detection, disable archive/reader-service bypass routes across all surfaces, filter unresolved links and cached articles, test Italian feeds and complete translations. Keep self-update disabled until independent release signing and verified update artifacts are configured. The original snapshot endpoint remains a dependency pending replacement.

Build: `./gradlew test lintDebug assembleDebug` (JDK 21, Android SDK 37). Existing Android CI uploads the debug APK.
