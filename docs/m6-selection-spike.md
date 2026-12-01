# Milestone 6, P09: the path S2 spike (record)

This file is written first, before any prototype edit, and completed as the checks are observed. The decision line is
the last line of the finished record and follows from the verdict rules of the specification; it is not chosen.

## Frame (fixed before the first prototype edit)

- Base commit of the prototype and of its patch: `123df80b9a2a13c8da5efd03a674657d9664ebfb` (main, "Prove bare web links on the real chat screen (#98)").
- Compose BOM `2026.11.01` (`gradle/libs.versions.toml:11`); its pom maps `foundation` and `foundation-android` to `1.13.0`. The Gradle transform cache holds the classes of that foundation, and `META-INF/androidx.compose.foundation_foundation.version` in it reads `1.13.0`.
- Elapsed budget for the prototype and its ordered checks: **300 minutes**, set here, before any prototype edit. The clock starts at the commit date of the commit that first holds this line. Not counted against it: waits for a build slot (measured from starting the wrapper to its first output, an upper bound) and the final clean gates of the documents-only candidate. Reading the specification before this line is not counted.
- Fixture corrections allowed in total for the whole task: one. Used: none yet.
- The ordered checks (SPEC P09): Stage 1 C1a, C1b, C2 (K01), K23, K24, K22, K03, K07, K12, K13, K08, K09, K10, K11; Stage 2 K02, K04, K05, K06, K21 (a) and (b), K14, K15, K16, K17 (a) to (c), K18, K19, K20. The run stops at budget exhaustion or at the first valid failure; every later check is then NOT RUN.
- Governing clauses beyond SPEC (ruling of Astra, review 4): D1 and D2 (bind a claim to the revision of the surface that started it and read the current eligibility including the running flag), D3 (witness the undrained leave and return of K21 (b) at the placement callbacks), D4 (K05 and the handle drag after the initial hold is released). Missing evidence is UNOBSERVABLE under the single correction, never a BUILD from the direct holder tests alone.

## Observations

(none yet)
