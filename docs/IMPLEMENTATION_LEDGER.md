# Asterion Games implementation ledger

Work only on `work/games-native-implementation-20261213`. Fetch this ref before resuming and compare it with the local checkout. Preserve subsequent work. Starting revision `791c38b4`, application `com.gamepilot` 0.5.0-native (12). The latest pushed commit carrying this ledger identifies the checkpoint.

## Authority

- [Canonical purpose](CANONICAL_PURPOSE_AND_ARCHITECTURE_LOCKED.md) and [master decisions](MASTER_DECISIONS_FROZEN_20261030.md), including December 12 amendments A–C at `4e90224`. The CI guard still compares against the October blobs. Leave the guard and documents unchanged. Verify with `git diff --exit-code 4e90224 -- docs/CANONICAL_PURPOSE_AND_ARCHITECTURE_LOCKED.md docs/MASTER_DECISIONS_FROZEN_20261030.md`.
- [Historical evidence](PROGRESS_VS_MASTER.md), [training decisions](training/), [signing](APK_SIGNING.md) and Game-Central-Database `94cdd3d` product, adapter and analysis contracts. Source opinions are excluded from computation. Preserve account, game and region boundaries.
- Owner's permanent implementation assignment, sections 1–25. One local Android app, all six implementation lanes, no subagents, no main merge or phone deployment. Exhaustive individual game content is excluded. Device acceptance remains separate.

## Progress and evidence

- Server calendars drive routine alarms and both completion ledgers. Added selectable zone, routine weekdays, weekly boundary and minute-resolution resets, same-game-day missed alarm recovery and next occurrence display. Existing saved session budgets survive. New profiles have no default time limit.
- Player identity now rejects conflicting IDs before learning or input, separates evidence by package and edition, and requires two fresh observations to release a hold. Accessibility traversal excludes foreign packages and password subtrees.
- Targeted JVM run with Kotlin 2.1.10 and JUnit 4.13.2 passed all 13 calendar and identity tests, including 127 weekday masks, DST gaps/overlaps, travel, delayed delivery and conflicting IDs. Android alarm delivery, UI, account changes and gameplay remain unverified.

- Farm routes now accept attempt, stamina and capacity limits. Journaled attempts consume budget before terminal dispatch. Repeated post-action inventory and exact stamina evidence, including zero drops, update empirical route efficiency. Projected plans search alternative yields with co-products and remaining allowances. Incomplete evidence suspends credit. Variable energy costs, regeneration during a run and unobserved balances require reconciliation.
- Verified 58 JVM tests using the Kotlin compiler and JUnit, including 150 generated economic searches compared with an exhaustive oracle. Two outdated tests expected marginal or sub-threshold paid refreshes. They now enforce the frozen 51-gold rejection, the existing provisional 250-gold guard and the two-refresh limit. Negative prior-spend counts are denied.

- Codex imports stage a revision-bound review and one native author transaction with activity pin recovery. Added export of portable page records, filtered alias search, versioned edition cache and paged details. The JVM suite passed 63 tests. Four warm metadata scans over 30,000 synthetic records took 155 ms on this cloud host. Native transaction durability, cold indexing and device responsiveness still require validation.

- Guided semantic routes now resolve multi-touch, scroll, Android back and non-sensitive text input alongside existing gestures. Text entry requires a uniquely matched empty, enabled, non-password field in the current package. Gesture and accessibility acceptance still require fresh postconditions for credit. JVM checks passed 66 tests including timing, contact count, invalid coordinates and text bounds. Android interaction remains unverified.

- Scheduled attempts retain package and edition identity, trigger scope and cooldown through recovery. Mismatched and legacy jobs require review in Gameplay. Rejected queue writes block launch. All 70 JVM tests passed, including persistence round trips, interrupted recovery and corrupt queue rejection. Device restart behavior still needs instrumentation.

- Team studies now enumerate small position assignments and adaptively sample bigger spaces using non-dominated team substitutions, swaps and seeded exploration. Exact totals determine fronts. Coverage, rejected candidates and standard errors are visible. All 75 JVM tests passed, including 100 generated Pareto comparisons, a 50,000-member roster with interrupted search replay, and near-Long-limit statistics. Physical-device simulation performance remains unmeasured.

- Linux ARM64 debug build verified with `GAMES_NATIVE_PROFILE=vulkan`, NDK 29, Rust 1.101.0, glslang 15.1, Gradle 8.11.1 and JDK 17. Pinned Control and WP09 source verification, JNI exports, CPU/Vulkan libraries and 49 NoWorld definitions passed. Use `python3 native/verify_apk.py app/build/outputs/apk/debug/app-debug.apk` after assembly. QAIRT remains a separate licensed build path. APK v2 signature verified with a local debug key, unconfirmed against any installed app.

- Multilingual OCR and accessibility evidence are aligned spatially. Ambiguous targets are withheld, conflicting numeric readings suspend adaptation and generation checks discard delayed OCR after a foreground change or resize. 79 tests passed across 15 Gradle JVM suites, including repeated inventory grids and clipped controls. No device input or deployment performed.

- Learning backup flows now validate all records before writing, encrypt portable files with PBKDF2/AES-GCM, accept legacy imports and quarantine restored jobs. A Keystore-encrypted undo log recovers both SQLite stores and preferences. Android work runs off the UI thread. The 84-test JVM run includes wrong-key and damage detection and faults after each logical store write, including a second interruption during recovery. The Android instrumentation APK compiled. On-device journal and native execution still need verification. The learning archive does not yet include all Codex or personal data.

- A game can have named profiles for distinct player IDs on one installation. Schedules, account stores, route history and pending jobs use separate profile IDs. Edition books and title safety checks follow the original game. Additional profiles start without macros, schedules or legacy personal rosters. Shared input requires two repeated live ID observations and fails closed on missing, conflicting or duplicate selectors. New links use Android Keystore. 88 JVM tests passed including generated and conflicting profile cases. Same-UID accounts on different servers and automatic sign-in changes are not supported. Migration of older unscoped learning across installation changes remains open.

- Migration v2 preserves the original rows in both SQLite databases. Goals, failures, policy weights and route queries now distinguish subsequent package and edition assignments, with original records available on return. The offline Gradle build passed 90 JVM tests and compiled five additional Android instrumentation cases. The software emulator restarted its Android system process during first boot, so no Android test pass is claimed.

- Decimal combat rules can use conditional formulas, curves and explicit rounding alongside native integer calculations. A dependency graph updates only affected values and rolls back failed edits. The discrete-event engine supports paired seeded sensitivity studies, traces, conditional updates and comparison with observations. Ten targeted JVM tests passed including 900 randomized graph updates and 2,048 paired stochastic trials. Editor, Codex integration and device checks follow.

- The MECHANISM domain validates definitions at import and publication. Source-bound simulation receipts preserve the exact definition, parameters, seed and outcome distribution for checked replay. On Linux run `python3 native/build_host.py` then `gradle -PgamesHostTests=true :app:testDebugUnitTest` with the normal Android dependencies configured. Six Android 15 Robolectric tests passed with native SQLite and pinned host Control JNI. They covered v1 migrations, workspace navigation, spatial conflicts, transactional Codex batches, compilation, combat and replay including stale edits and tampered results. This does not verify Android ABI, Keystore or a real device.

- Models now open from Codex or Laboratory, with structured editing, recoverable drafts, dependency inspection, result plots and trace replay. Combined host verification passed 106 tests in 21 suites. A further Android 15 host workflow passed creation, recreation, editing, paired evaluation and replay through the controls after fixing number display. The Android 11 software emulator accepted both APKs. Instrumentation has not run yet.

## Open work and continuation

1. Verify native invocation, sensors, power management and authorized gestures on Android. Compare signer fingerprints before any future upgrade.
2. Finish multi-account isolation, queue recovery and safe action reconciliation. Expand perception, action types, novel-objective learning, policy enforcement, farming and event planning.
3. Extend autonomous sourced research and Codex schema, dynamic mechanics, experimental calibration, independent optimization and native workflows. Verify provenance and account isolation.
4. Complete UI, transactional backup/recovery, performance and lifecycle work. Exercise all 17 acceptance scenarios and record separate device results. No general intelligence, signing continuity or unattended play qualification is claimed.
