# ADR 0007: Single-Module Layered Conditional Static RRO Architecture (`:rro-settings`)

## Status
**Accepted**

## Context
Automotive settings applications must adapt resources (strings, drawables, layouts) and feature flags (`bool`) across multiple orthogonal hardware/market dimensions:
- **Steering (`persist.vendor.car.steering`)**: `LHD` (default), `RHD`
- **Region (`persist.vendor.car.region`)**: `KOR` (default), `USA`, `EUR`
- **Fuel / Powertrain (`persist.vendor.car.fuel`)**: `GASOLINE` (default), `EV`, `HEV`

Conventional RRO setups suffer from three major friction points:
1. **Combinatorial APK Explosion**: Generating a full Cartesian product (`2 × 3 × 3 = 18` APKs, exploding multiplicatively when a 4th dimension such as trim is added) causes massive XML duplication and build overhead.
2. **Multi-Module Maintenance Burden**: Creating a separate Gradle module per RRO APK duplicates `build.gradle.kts`, `AndroidManifest.xml`, and signing boilerplate across dozens of modules.
3. **AOSP Native `OR` Limitation**: Android's `FrameworkParsingPackageUtils.checkRequiredSystemProperties()` natively supports comma-separated logical **`AND`** only (`propA,propB == valA,valB`), not **`OR`** (`USA || EUR` or `USA || EV`), causing developers to copy-paste shared resources across multiple overlays.

---

## Decisions

### 1. Layered Sparse Conditional Static RRO
Because Android's `OverlayManagerService` simultaneously activates all matching overlays and stacks them in priority order:
- **Layer 0 (Base Contract Library: `:rro-settings:base`, Priority `0`)**: A lightweight `com.android.library` (`namespace = "com.example.rro"`) nested under `rro-settings/base/` that holds all default values for `LHD + KOR + GASOLINE` (`rro_flags.xml`, `rro_strings.xml`). Exposed via `api(project(":rro-settings:base"))` from `:common-ui-settings` so `:app` and every feature module (`:feature-door`, `:feature-seat`, `:feature-home`) reference `com.example.rro.R` directly, while `:app` merges them into the `com.example.lifecycleapp` APK resource table at build time. `:rro-settings` reads `base/src/main/res` only as its build-time verification/reporting baseline (never packaged into RRO APKs, preventing base-value bleed across orthogonal overlays).
- **Layer 1 (1D Single Dimension, Priority `1010`–`1030`)**: Only non-default values produce concrete RRO APKs (`steering_rhd`, `region_usa`, `region_eur`, `fuel_ev`, `fuel_hev` — 5 APKs instead of 18).
- **Layer 2 / 3 (2D / 3D Sparse Combinations, Priority `2000` / `3000` bands)**: Concrete APKs are generated **only** for multi-dimensional combinations that actually require cross-cutting overrides (e.g., `region_usa__fuel_ev` using `requiredSystemPropertyName="persist.vendor.car.region,persist.vendor.car.fuel"` and `requiredSystemPropertyValue="USA,EV"`).
- **Static & Shared Platform Key**: All RROs declare `android:hasCode="false"` and `android:isStatic="true"`. Because the target app (`com.example.lifecycleapp`) and all RRO APKs share the same platform signing key, `overlayable.xml` / `android:targetName` is omitted.
- **Testable System Properties**: Uses `persist.vendor.car.*` instead of `ro.*` so engineers can switch vehicle configurations dynamically during testing.

### 2. Deterministic Priority Formula
Default priority is computed automatically by layer and canonical dimension order (`steering=0`, `region=1`, `fuel=2`) using a 1000-wide band per layer so schemas with many dimensions never overflow into the next layer:
```text
priority = layer * 1000 + sum((dim.order + 1) * 10)
```
- **Layer 1**: `steering` = `1010`, `region` = `1020`, `fuel` = `1030`
- **Layer 2**: `steering+region` = `2030`, `steering+fuel` = `2040`, `region+fuel` = `2050`
- **Layer 3**: `steering+region+fuel` = `3060`

Mutually exclusive values within the same dimension (e.g., `region_usa` and `region_eur`) share the same priority (`1020`). Orthogonal dimensions receive distinct priorities (`1010 < 1020 < 1030`) to guarantee a deterministic tie-break order and stable Android 11+ `OverlayConfig` (`config.xml`) sorting.

### 3. Single Self-Contained Gradle Module (`:rro-settings`) + Module-Local `build-logic`
- Instead of polluting root `buildSrc/` (which invalidates every module's Gradle cache on edits) or using untyped `apply(from = ...)` scripts, all RRO plugin logic is isolated inside **`rro-settings/build-logic/`** (registered via `pluginManagement { includeBuild("rro-settings/build-logic") }` in `settings.gradle.kts`):
  - `RroSchema.kt` — dimension/condition/target models and priority formula
  - `RroParser.kt` — unified `_or_` / `__` DNF parser & schema validation
  - `RroResourceScanner.kt` — XML/resource scanner, broad-to-narrow merger, and pure `verifyOverlays` engine
  - `MergeRroResTask.kt` — AGP `addGeneratedSourceDirectory` XML merger task
  - `RroReportTasks.kt` — 18-config matrix report & Android 11+ `config.xml` generator
  - `RroOverlayPlugin.kt` — domain-neutral `rro.conditional-overlay` plugin & declarative `rroOverlays.configure { ... }` DSL (`apkNamePrefix`, dimensions, baseResDir)
  - `RroBuildLogicTest.kt` — JUnit unit tests covering DNF parsing, schema checks, priority calculation, and collision detection
- As a result, `rro-settings/build.gradle.kts` stays declarative (~14 lines, with zero manual `targetResourceDirs` listing because `base/src/main/res` is discovered automatically), applying only `com.android.application` + `rro.conditional-overlay` (zero Kotlin/Hilt/AndroidX dependencies), `buildFeatures { buildConfig = false; resValues = false }`, and AAPT2 flags `--no-resource-deduping`, `--no-resource-removal`.
- A single `rro-settings/src/main/AndroidManifest.xml` template uses `manifestPlaceholders` (`rroTargetPackage`, `rroPriority`, `rroPropName`, `rroPropValue`).
- **Convention Over Configuration**: Adding a new overlay requires **zero edits to `build.gradle.kts`** — simply add a folder under `rro-settings/overlays/<spec>/res/`.

### 4. Unified POSIX-Safe Naming Grammar (`__` = AND, `_or_` = OR)
To ensure 100% compatibility across Windows (NTFS), Linux, macOS, Git, URLs, CI artifacts, and Android package identifiers, folder names strictly use `[a-z0-9_]` with only **two operators**: `__` (AND) and `_or_` (OR).

Because dimension keys (`steering`, `region`, `fuel`) and allowed values (`lhd`, `rhd`, `kor`, `usa`, `eur`, `gasoline`, `ev`, `hev`) are strictly disjoint (enforced at Gradle configuration time), `splitTopLevelOrClauses()` unambiguously distinguishes same-dimension OR from cross-dimension OR by checking whether `_or_` is immediately followed by `<knownDim>_`:

| Directory Name | Lookahead After `_or_` | Boolean Semantics | Expanded Concrete APKs |
| :--- | :--- | :--- | :--- |
| `region_usa` | — | `region == USA` | `region_usa` |
| `region_usa_or_eur` | `eur` (value) → same-dim OR | `region ∈ {USA, EUR}` | `region_usa`, `region_eur` |
| `fuel_ev_or_hev` | `hev` (value) → same-dim OR | `fuel ∈ {EV, HEV}` | `fuel_ev`, `fuel_hev` |
| `region_usa_or_eur__fuel_ev` | `eur` (value) → same-dim OR | `(region ∈ {USA, EUR}) && (fuel == EV)` | `region_usa__fuel_ev`, `region_eur__fuel_ev` |
| `region_usa_or_fuel_ev` | `fuel_` (dim key) → cross-dim OR | `(region == USA) \|\| (fuel == EV)` | `region_usa`, `fuel_ev` |
| `region_usa__fuel_ev_or_region_eur__fuel_hev` | `region_` (dim key) → cross-dim OR | `(USA && EV) \|\| (EUR && HEV)` | `region_usa__fuel_ev`, `region_eur__fuel_hev` |

- **Operator Precedence**: Same-dim `_or_<val>` (tightest) > `__` (AND) > Cross-dim `_or_<dim>_` (DNF clause separator).
- **Zero-Bloat Resource Merging (`MergeRroResTask`)**: Shared `_or_` folders do not create extra APKs. Instead, contributing sources for each concrete target APK are merged in specificity order (**broader `_or_` source → specific single-target source**) via `MergeRroResTask` and registered with AGP's `variant.sources.res.addGeneratedSourceDirectory(...)`, preventing AGP `Duplicate resources` errors while allowing specific folders to override shared defaults.

```mermaid
flowchart TD
    subgraph Sources["1. Authoring Layer (rro-settings/overlays/)"]
        S_OR1["region_usa_or_eur<br/>(Shared OR: USA || EUR)"]
        S_USA["region_usa<br/>(Specific: USA)"]
        S_EUR["region_eur<br/>(Specific: EUR)"]
        S_OR2["fuel_ev_or_hev<br/>(Shared OR: EV || HEV)"]
        S_EV["fuel_ev<br/>(Specific: EV)"]
        S_HEV["fuel_hev<br/>(Specific: HEV)"]
        S_2D["region_usa__fuel_ev<br/>(Layer 2 AND: USA && EV)"]
    end

    subgraph Build["2. Single-Module Gradle Engine (:rro-settings)"]
        Parser["DNF Parser & Schema Validator<br/>(_or_ lookahead + canonical order)"]
        Merger["MergeRroResTask<br/>(broad _or_ -> specific XML merge)"]
        Verify["verifyRroOverlays<br/>(Base parity + collision detection)"]
        Report["generateRroMatrixReport &<br/>generateOverlayConfig"]
    end

    subgraph Outputs["3. Packaged Conditional Static RRO APKs"]
        A_USA["SettingsRro_region_usa.apk<br/>L1 | p=1020 | region=USA"]
        A_EUR["SettingsRro_region_eur.apk<br/>L1 | p=1020 | region=EUR"]
        A_EV["SettingsRro_fuel_ev.apk<br/>L1 | p=1030 | fuel=EV"]
        A_HEV["SettingsRro_fuel_hev.apk<br/>L1 | p=1030 | fuel=HEV"]
        A_2D["SettingsRro_region_usa__fuel_ev.apk<br/>L2 | p=2050 | region,fuel=USA,EV"]
    end

    S_OR1 --> Parser
    S_USA --> Parser
    S_EUR --> Parser
    S_OR2 --> Parser
    S_EV --> Parser
    S_HEV --> Parser
    S_2D --> Parser

    Parser --> Merger
    Parser --> Verify
    Verify --> Report

    Merger --> A_USA
    Merger --> A_EUR
    Merger --> A_EV
    Merger --> A_HEV
    Merger --> A_2D
```

### 5. Automated Verification & Management Gradle Tasks
1. **`verifyRroOverlays`** (wired into `check`):
   - Validates naming schema, canonical dimension/value ordering, and forbids default-only overlays.
   - Verifies every resource in every overlay exists in target app base resources (prevents silent runtime typos).
   - Detects intra-target conflicts (equally specific `_or_` folders providing conflicting values).
   - Simulates all `18` vehicle configurations and fails the build if two independent same-layer APKs override the same resource without a higher-layer resolution overlay (while allowing idempotent overlaps originating from the exact same cross-dimension `_or_` folder).
2. **`generateRroMatrixReport`** (on-demand): Outputs full 18-configuration effective resolution table to `rro-settings/build/reports/rro/rro-matrix.md` with source attribution.
3. **`generateOverlayConfig`** (on-demand): Outputs priority-sorted Android 11+ `config.xml` to `rro-settings/build/outputs/rro/aosp/config.xml`.
4. **`packageAllRrosDebug` / `packageAllRrosRelease`**: Runs `verifyRroOverlays` and builds all concrete RRO APKs into `rro-settings/build/outputs/rro/{debug|release}/SettingsRro_<target>.apk`.

---

## Operational Rules & Consequences
- **Capability-Based Feature Flags**: App code must check capability flags (e.g., `R.bool.rro_feature_usa_ev_nacs_adapter_menu`), never hardcode dimension checks (`isUsa && isEv`). Policy belongs strictly in RRO overlays.
- **Default Property Boot Contract**: If a Layer 2/3 composite overlay matches a default value on one axis (e.g., `region_kor__fuel_ev`), the device boot environment must explicitly populate default properties (`persist.vendor.car.region=KOR`) because AOSP treats unset (`""`) as non-matching.
- **Future Scaling**: If overlay count ever grows beyond ~50 concrete APKs and AGP variant configuration slows down, the packaging backend can be swapped to direct `aapt2` tasks while preserving 100% of the `overlays/<spec>/res/` directory convention and verification logic.
