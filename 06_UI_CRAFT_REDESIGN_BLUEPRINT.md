# AKUN — UI Craft Redesign Blueprint (Apple HIG + Emil Kowalski + Hallmark Floor)

**Document ID:** `06_UI_CRAFT_REDESIGN_BLUEPRINT.md`  
**Status:** Locked Contract for Parallel Implementation (`ui-components` + `ui-screens`)  
**Target Codebase:** `d:\Pribadi\Project\AKUN\android`  
**Design Authorities Reconciled:**
1. **Emil Kowalski Design Engineering Skills** (installed under `C:\Users\Administrator\.gemini\config\skills\`: `emil-design-eng`, `emil-apple-design`, `animate`, `animate-expo`, `gestures`, `choreograph`, `interrupt-ui`, `fix-layout-shift`, `break-ui`, `animation-performance`, `review-animations`, `mobile-native`).
2. **Apple Human Interface Guidelines** (`C:\Users\Administrator\.gemini\config\skills\apple-design\`: `SKILL.md`, `references/tokens.md`, `assets/apple-style.css`, `buttons.md`, `toggles.md`, `segmented-controls.md`, `sheets.md`, `lists-and-tables.md`, `text-fields.md`, `color.md`, `dark-mode.md`, `motion.md`, `typography.md`, `tab-bars.md`, `search-fields.md`).
3. **Hallmark v2.0.0 Floor & Footprint Budget** (`C:\Users\Administrator\.gemini\config\skills\hallmark\SKILL.md`, `02_UI_DESIGN_HALLMARK.md`, `android/app/build.gradle.kts` `verifyHallmarkTokens`, `HallmarkAppleHigAuditTest.kt`).

---

## 1. Before-State Visual & Craft Diagnosis (Why the Current UI Looks Amateur)

Auditing every XML file in `android/app/src/main/res/`, every Kotlin controller in `kotlin/id/pribadi/akun/ui/`, AND cross-referencing `visual-auditor`'s 16 rendered Before-state PNGs (`before_visual_audit.md`) surfaces **15 concrete visual, accessibility, and interaction flaws** that compound into the flat, boxy look the user rejected:

| # | Severity | Location (`file:line` & Before PNG) | Concrete Flaw | Root Cause & Design Impact |
| :--- | :--- | :--- | :--- | :--- |
| 1 | **Critical** | `fragment_vault_home.xml:75`, `before_02_vault_home_light.png` | **Search placeholder fails WCAG AA (`4.01:1 < 4.5:1`)** | `editVaultSearch` hint uses `#6D7277` (`akun_muted`) on `#E5EAEF` (`akun_paper_3`) = `4.01:1` at `15sp`, failing `accessibility.md › Vision`. Fix: introduce `akun_placeholder` (`#525962` Light -> `5.80:1`; `#9DA6B2` Dark -> `6.18:1`). |
| 2 | **Critical** | `sheet_record_editor.xml`, `before_07_sheet_editor_dark.png`, `before_06_sheet_detail_dark.png` | **Invisible Dark sheet chips (`1.00:1`) & inverted Dark sheet card depth** | Unselected chips use `akun_paper_3` (`#15191D`) on `akun_sheet_surface` (`#15191D`) = `1.00:1` (invisible floating text!), while Detail sheet cards use `akun_paper_2` (`#0D1115`, darker than the sheet!). Plus opaque `item_ledger_row` wipes out `detailLinkedContainer`'s rounded corners. |
| 3 | **Critical** | `VaultHomeFragment.kt:57-58`, `MainActivity.kt:93-97`, `before_02_vault_home_light.png` | **Full-bleed hollow `RecyclerView` slab + bottom inset stripe under tab bar** | `recyclerVault` paints `bg_group_container` edge-to-edge (`0dp` margin) across the full height (giant empty box), and `rootContainer` bottom inset creates an ugly `20dp` gray stripe *below* `bottomTabBar`. |
| 4 | **Critical** | `fragment_settings.xml:92,122,229`, `fragment_bridge.xml:63,102`, `before_04_bridge_light.png`, `before_05_settings_light.png` | **Legacy OEM `<Switch>` widgets** | Unstyled `android.widget.Switch` under `Theme.DeviceDefault` renders washed-out pale blue in Light and muddy navy in Dark (`toggles.md › Best practices`). |
| 5 | **Critical** | `SettingsFragment.kt:56,110,190,218` | **Raw Android `AlertDialog.Builder` popups** | Tapping Auto-lock, Clipboard clear, Change passphrase, or Wipe vault launches unstyled OEM dialogs with cramped raw `EditText` underlines (`oldInput`/`newInput` stacked with zero gap). |
| 6 | **High** | `bg_group_container.xml`, `bg_input_field.xml`, `bg_search_well.xml`, `bg_button_secondary.xml` | **Heavy wireframe borders everywhere** | Every container, search bar, button, and text field is wrapped in harsh opaque `1dp` strokes (`#CDD2D6` / `#6D7277`). Emil Kowalski (`emil-design-eng`, `learn-taste`) & Apple HIG (`apple-style.css`): grouped surfaces separate via crisp tonal elevation + whisper-light hairlines, and search wells are borderless recessed pills. |
| 7 | **High** | `values-night/tokens.xml:4-6`, `before_02_vault_home_dark.png` | **Muddy Dark Mode ladder & black text on blue/red buttons & badges** | Dark `akun_paper` (`#060A0D`) to `akun_paper_2` (`#0D1115`) is only `+7` RGB steps; Dark primary CTAs (`Unlock`, `Add`, `Pair PC`, `VPN`) and tab badges (`2`, `1`) render black `#04080C` text on blue/coral instead of Apple's `--accent-fill` crisp off-white text on rich blue/red (`apple-design/references/tokens.md`). |
| 8 | **High** | `view_lock_screen.xml:1-147`, `before_01_lock_light.png` | **Bare floating Lock screen + detached eye box + 42dp dead gap** | Plain `AKUN` floats in ~60% empty void, detached `48dp` square eye button hangs `8dp` outside the dark-bordered input (`text-fields.md`), and a `42dp` dead void sits above `Unlock`. |
| 9 | **High** | `item_ledger_row.xml`, `fragment_settings.xml`, `fragment_bridge.xml`, `sheet_record_detail.xml` | **Zero squircle category/setting icons — wall of plain text** | No leading visual landmarks on Vault rows, Settings rows, Bridge controls, or Detail headers; regular-weight row titles match `17sp` section headers (`typography.md › Conveying hierarchy`). |
| 10 | **High** | `VaultHomeFragment.kt:98-145`, `MainActivity.kt:891-941`, `before_02_vault_home_light.png`, `before_07_sheet_editor_dark.png` | **Bloated `48dp` visual chip balloons + mid-letter `Note:` clip + oversized header bricks** | Visual height is forced to `48dp` (`All` looks like a blue egg; `Notes` clips mid-letter as `Note:`). `Add` and `Pair PC` are massive `48dp` solid slabs towering over titles. Editor lacks sliding `IosSegmentedControl` and Duration chips never highlight when selected. |
| 11 | **High** | `MainActivity.kt:476-530`, `AkunHaptics.kt:42-58`, `before_06_sheet_detail_dark.png` | **Broken sheet physics, `40dp` top-title slice, equal Cancel/Save weight & teleport dismiss** | Sheet slices across `Vault` title behind scrim; only drags on thin grabber with distance-only `> 140f` (no velocity flick, no rubber-banding, no synced scrim/background scale, non-interruptible, instant `GONE` teleport); sheet `Cancel` and `Save`/`Edit` have identical weight. |
| 12 | **Medium** | `styles.xml:91-132`, `activity_main.xml:77-252`, `before_02_vault_home_light.png` | **Zero press-scale feedback, mismatched tab icon weights & oversized tab badges** | `stateListAnimator="@null"` with flat color swaps feels dead (`emil-design-eng`: `scale 0.97` on press-down). Tab icons mix heavy solid padlock with thin arrows; badges sit high/oversized (`13sp`). |
| 13 | **Medium** | `ExpiringFragment.kt`, `BridgeFragment.kt`, `sheet_record_editor.xml`, `before_03_expiring_light.png`, `before_04_bridge_light.png` | **Missing urgency sections, colliding Bridge conflict buttons & ungrouped Editor inputs** | Expiring omits section headers (`Expired`, `Within 7 days`, `Within 30 days`) and pairs hollow `Renew` with floating text. Bridge conflict `Keep local` has `0dp` top margin, colliding with descenders; ADB command lacks a copyable code well. Editor stacks 8 bordered boxes instead of grouped form cards. |
| 14 | **Medium** | `MainActivity.kt:693-769`, `UndoBarView.kt`, `SettingsFragment.kt` | **Copy-button layout shift, static Undo card & dead `Reminder lead days` row** | `"Copy"` -> `"Copied"` resizes buttons horizontally (`fix-layout-shift`). `UndoBarView` looks like a static card with zero slide/swipe physics. `Reminder lead days` looks non-interactive inside an interactive Settings card. |
| 15 | **Medium** | `strings.xml`, `BridgeFragment.kt`, `before_04_bridge_light.png`, `before_05_settings_light.png`, `before_07_sheet_editor_dark.png` | **Developer jargon & inline examples in labels (`writing.md`)** | User-facing strings leak internal names: `"Block screenshots (FLAG_SECURE)"`, `"Export encrypted vault.akun"`, `"USB ADB bridge mode"`, raw snake_case `"endpoint_host, expiry_local_date"`, and `"(e.g. Ghost VPN)"` / `"(YYYY-MM-DD)"` stuffed into labels instead of field hints. |

---

## 2. Design Governance Reconciliation (Non-Negotiable Floor + Craft Synthesis)

### 2.1 Hard Automated Gates (Must Pass 100%)
Every edit by `ui-components` and `ui-screens` MUST pass:
1. **`./gradlew :app:verifyHallmarkTokens`**:
   - **Zero pure absolutes** (`#000000`, `#FFFFFF`, `#000`, `#FFF`) in ANY XML or Kotlin file.
   - **Zero raw hex literals** outside `res/values/tokens.xml`, `res/values-night/tokens.xml`, and `res/drawable/*.xml` (prefer `@color/akun_*` everywhere, including drawables!).
   - **Zero `<gradient>`** tags in XML drawables (Gate `2a`).
   - **Zero `android:textAllCaps="true"`** (Gate `67`) and `letterSpacing <= 0.03` on labels/headers/chips.
   - **Zero `<i>` tags**, **zero emoji codepoints**, **zero `LayoutTransition(`**, **zero `Toast.makeText`**.
   - **Zero banned strings** in `strings.xml`: no hype buzzwords (`seamless`, `robust`, `empower`, `unleash`, `supercharge`, `streamline`, `next-gen`, `world-class`, `effortless`, `oops`), no em/en dashes (`—`, `–`), no multi-dot chains (`·.*·`), no arrow glyphs (`->`, `→`).
   - **Zero forbidden dependencies**: NO `com.google.android.material`, NO `androidx.compose`, NO `androidx.constraintlayout`, NO `net.java.dev.jna`, NO `androidx.security:security-crypto`.
2. **`./gradlew :app:testDebugUnitTest`** (`HallmarkAppleHigAuditTest.kt`):
   - Preserves ALL 12 audited color tokens passing WCAG AA (`>= 4.5:1` text, `>= 7.0:1` `ink2/paper2`, `>= 3.0:1` UI borders/focus rings) in BOTH Light and Dark configs.
   - Preserves view IDs & assertions: `R.id.txtLockError` (`minHeight > 0`), `R.id.txtRowTitle` (`textSize >= 17sp`), `R.id.txtRowTrailing` (`fontFeatureSettings == "tnum"`), `R.id.txtExpCountdown` (`fontFeatureSettings == "tnum"`), and zero `"dark mode"` text in `fragment_settings.xml`.
3. **`./gradlew :app:lintDebug`**:
   - `abortOnError = true`, `ContentDescription` is error-level. Every decorative `ImageView` MUST set `android:importantForAccessibility="no"`; every interactive `ImageButton` MUST set `android:contentDescription="@string/..."`.
   - `minSdk = 26`: any API 28+ shadow tinting (`outlineAmbientShadowColor` / `outlineSpotShadowColor`) MUST be guarded by `Build.VERSION.SDK_INT >= Build.VERSION_CODES.P` in Kotlin (never unguarded in base `res/values/`).
4. **Footprint Budget**:
   - Release `arm64-v8a` APK MUST remain `<= 4.0 MB` (currently `2.76 MB`; custom Canvas/View components add `< 25 KB`).

### 2.2 Motion & Interaction Rules (Emil Kowalski + WWDC Fluid Interfaces + Hallmark)

| Surface / Interaction | Frequency Tier | Motion Recipe (Exact Values) | Reduced Motion (`!ValueAnimator.areAnimatorsEnabled()`) |
| :--- | :--- | :--- | :--- |
| **Bottom Tab Switch** | `100+/day` | **Zero content slide/fade** (instant fragment swap, `animate-expo`). Tapped tab icon group gets subtle `scale(0.94)` on `ACTION_DOWN` (`100ms`, `EASE_OUT`) -> `1.0` on release (`140ms`, `EASE_OUT`) + `AkunHaptics.selection`. | Instant swap, no scale. |
| **Buttons, Pills, Rows** | `Tens/day` | `ACTION_DOWN`: `scaleX/Y = 0.97f` (`110ms`, `EASE_OUT`). `ACTION_UP/CANCEL`: `scaleX/Y = 1.0f` (`150ms`, `EASE_OUT`). Rows use crisp tonal highlight (`akun_row_pressed`) without scale jitter. | Tonal state change only; scale stays `1.0f`. |
| **`IosSwitchView`** | `Occasional` | Thumb slides via `SpringAnimation` (`stiffness = 600f`, `dampingRatio = 0.86f`) + tactile thumb stretch (`27dp -> 31dp`) while finger is down + 1:1 horizontal drag tracking + smooth track color blend + `AkunHaptics.selection` on state commit. | Instant snap to `0f` or `1f`. |
| **`IosSegmentedControl`** | `Tens/day` | Floating inner capsule glides via `SpringAnimation` (`stiffness = 520f`, `dampingRatio = 0.94f`, zero bounce) on `thumbLeft` & `thumbWidth` drawn on Canvas (zero layout pass — Gate `10a` clean!). `AkunHaptics.selection` fires on tap. | Instant snap to selected segment. |
| **Bottom Sheets (`VaulSheetHost`)** | `Occasional` | Enter: slide from `sheetHeight` -> `0f` via `SpringAnimation` (`stiffness = 460f`, `dampingRatio = 0.90f`) while scrim fades `0 -> 1` and `unlockedShell` scales `1.0 -> 0.965`. Drag: 1:1 finger tracking, upward over-drag `rubberband(overshoot, height, 0.55f)`, release projects `y + project(vY, 0.998f)` -> dismiss if projected `> height * 0.38` or `vY > 1200px/s` with velocity handoff (`dampingRatio = 1.0f`, clamped), else snap back (`dampingRatio = 0.85f`, velocity handoff). **100% interruptible mid-flight.** | `200ms` opacity crossfade on scrim & sheet; zero `translationY` / shell scale. |
| **`UndoBarView` (Sonner-style)** | `Occasional` | Slides up from bottom (`translationY = height + 24dp -> 0f`, `alpha = 0 -> 1`, `280ms`, `EASE_OUT`). Exits down same edge (`200ms`, `EASE_OUT`). Swipe-down dismisses on distance `> 36dp` or velocity `> 0.35dp/ms`. | `150ms` opacity fade in/out only. |
| **Invalid Passphrase Reject** | `Rare` | Horizontal micro-shake (`0 -> -8dp -> 8dp -> -5dp -> 4dp -> 0`, `280ms`, `EASE_OUT`) on lock card input well + `AkunHaptics.reject` + reserved `1lh` error text. | No shake; error border + text + haptic only. |

**Exact Cubic-Bezier Curves (`AkunMotion`):**
- `EASE_OUT = PathInterpolator(0.23f, 1.0f, 0.32f, 1.0f)` — strong ease-out for presses, entrances, exits (NEVER `ease-in`!).
- `EASE_IN_OUT = PathInterpolator(0.77f, 0.0f, 0.175f, 1.0f)` — on-screen movement / morphs.
- `EASE_DRAWER = PathInterpolator(0.32f, 0.72f, 0.0f, 1.0f)` — iOS sheet / switch timing fallback.

---

## 3. Token, Typography, Dimension & Drawable Specification

> **File Ownership:** `ui-components` owns ALL files in Section 3 (`tokens.xml`, `values-night/tokens.xml`, `dimens.xml`, `styles.xml`, `values-night/styles.xml`, `attrs.xml`, and `res/drawable/*.xml`), EXCEPT `res/values/strings.xml` which is owned by `ui-screens`.

### 3.1 Upgraded Light & Dark Color Tokens (`values/tokens.xml` & `values-night/tokens.xml`)

All hex values are slate-tinted (`OKLCH H≈245`), contain **ZERO `#000000` / `#FFFFFF`**, and every foreground/background pair is mathematically verified against WCAG 2.1 AA (`HallmarkAppleHigAuditTest.kt`):

| Token Name | Light (`values/tokens.xml`) | Dark (`values-night/tokens.xml`) | Role & Verified WCAG Contrast |
| :--- | :--- | :--- | :--- |
| `akun_paper` | `#EEF2F6` | `#0A0D12` | Root grouped canvas (crisp separation from `paper_2` in both modes) |
| `akun_paper_2` | `#FAFBFD` | `#151A21` | Inset grouped card, list row, bottom tab bar (`+11` RGB OLED step in Dark!) |
| `akun_paper_3` | `#E4E9EF` | `#202630` | Borderless recessed search bar, input well, secondary press surface |
| `akun_sheet_surface` | `#EEF2F6` | `#12171E` | Sheet background (steps lighter than `#0A0D12` Dark canvas per `dark-mode.md › Mobile`) |
| `akun_sheet_card` | `#FAFBFD` | `#1B222C` | Elevated grouped card inside sheets (`+9` RGB lighter than Dark sheet; `ink`: `14.10:1`, `ink2`: `8.35:1`) |
| `akun_sheet_well` | `#E4E9EF` | `#252D39` | Recessed input & segmented track inside sheets (`+10` RGB lighter than `sheet_card`; fixes `1.00:1` invisible Dark chips!) |
| `akun_sheet_segment_thumb` | `#FAFBFD` | `#343E4D` | Active sliding thumb inside sheet `IosSegmentedControl` (`ink` on thumb: `9.53:1` Dark) |
| `akun_ink` | `#11161C` | `#EDF1F5` | Primary titles & body (`16.16:1` / `17.55:1` Light; `17.14:1` / `15.40:1` Dark) |
| `akun_ink_2` | `#4B525A` | `#B4BCC6` | Secondary text & captions (`7.64:1` on `paper_2` Light; `9.11:1` Dark — exceeds `7:1` goal!) |
| `akun_muted` | `#6A717A` | `#89929E` | Inactive icons, disclosure chevrons, structural icons (`4.77:1` Light; `5.55:1` Dark) |
| `akun_placeholder` | `#525962` | `#9DA6B2` | Input & search placeholder hints (`5.80:1` on Light `paper_3`; `6.18:1` Dark `paper_3`; `5.64:1` Dark `sheet_well` — fixes `4.01:1` WCAG defect!) |
| `akun_rule` | `#CFD6DE` | `#2A313C` | Structural 1dp hairlines (tab bar top edge, sheet header rule) |
| `akun_rule_subtle` | `#E1E6EC` | `#212731` | Ultra-clean card perimeter stroke & inset row dividers (replaces harsh wireframe border) |
| `akun_accent` | `#0066CC` | `#3898EC` | Accent text, active tab, links, icons (`4.95/5.38/4.56:1` Light; `6.37/5.72/4.97:1` Dark) |
| `akun_accent_ink` | `#F7FAFD` | `#060A0F` | Preserved audit token paired with `akun_accent` (`5.31:1` Light; `6.49:1` Dark) |
| `akun_accent_fill` | `#0066CC` | `#0F70D6` | Filled primary button background (`apple-design/references/tokens.md` `--accent-fill` — enables crisp light text in Dark mode!) |
| `akun_accent_fill_ink` | `#F7FAFD` | `#F5F8FC` | Crisp near-white foreground on filled `akun_accent_fill` CTAs (`5.31:1` Light; `4.58:1` Dark — eliminates muddy black-on-blue!) |
| `akun_accent_pressed` | `#0052A8` | `#0B5DB4` | Primary CTA pressed tonal step |
| `akun_badge_bg` | `#C0242B` | `#D13037` | Tab urgent/conflict badge pill background |
| `akun_badge_ink` | `#F7FAFD` | `#F7FAFD` | Crisp near-white tab badge numerals (`5.68:1` Light; `4.79:1` Dark — eliminates muddy black-on-coral!) |
| `akun_focus_ring` | `#0062C4` | `#4AA7F7` | Instant 2dp keyboard/D-pad focus ring (`5.27:1` Light; `7.56:1` Dark) |
| `akun_status_ok` | `#0A723A` | `#54B874` | Healthy / verified status (`4.94:1` on `paper_3` Light; `6.14:1` Dark) |
| `akun_status_warn` | `#9A4E00` | `#E5A345` | Expiring soon / conflict warning (`4.97:1` Light; `6.99:1` Dark) |
| `akun_status_urgent` | `#C0242B` | `#F26B66` | Expired / destructive / error (`4.87:1` Light; `5.12:1` Dark) |
| `akun_tint_accent` | `#E5F0FA` | `#142536` | Tinted pill / squircle badge bg (`akun_accent` on tint: `4.82:1` Light / `5.10:1` Dark) |
| `akun_tint_ok` | `#E3F3EA` | `#14281C` | eSIM badge / healthy pill bg (`akun_status_ok` on tint: `5.25:1` Light / `6.29:1` Dark) |
| `akun_tint_warn` | `#FAF0E2` | `#2C2113` | Plan badge / warning strip bg (`akun_status_warn` on tint: `5.38:1` Light / `7.24:1` Dark) |
| `akun_tint_urgent` | `#FBE8E9` | `#31191A` | Urgent pill / destructive tinted button bg (`akun_status_urgent` on tint: `5.05:1` Light / `5.50:1` Dark) |
| `akun_tint_neutral` | `#EAEFF4` | `#222832` | Notes badge / neutral pill bg (`akun_ink_2` on tint: `6.84:1` Light / `7.72:1` Dark) |
| `akun_switch_track_off` | `#D4DBE2` | `#343C47` | `IosSwitchView` OFF track |
| `akun_switch_track_on` | `#1E8E4B` | `#249A50` | `IosSwitchView` ON track (authentic iOS green; thumb contrast `4.04:1` Light / `3.18:1` Dark) |
| `akun_switch_thumb` | `#FAFBFD` | `#EDF1F5` | `IosSwitchView` thumb knob |
| `akun_segment_track` | `#E4E9EF` | `#1B212A` | `IosSegmentedControl` recessed track (`akun_ink_2` on track: `6.48:1` Light / `8.44:1` Dark) |
| `akun_segment_thumb` | `#FAFBFD` | `#2E3642` | `IosSegmentedControl` sliding capsule (`akun_ink` on thumb: `17.55:1` Light / `10.74:1` Dark) |
| `akun_row_pressed` | `#EAEFF5` | `#1F2630` | Row press highlight inside `akun_paper_2` |
| `akun_undo_surface` | `#182028` | `#232A35` | Sonner-style floating HUD surface |
| `akun_undo_ink` | `#F4F7FA` | `#EDF1F5` | Undo message text (`15.31:1` Light / `12.72:1` Dark) |
| `akun_undo_action` | `#58B0FF` | `#58B0FF` | Undo action text (`7.11:1` Light / `6.24:1` Dark) |
| `akun_shadow_soft` | `#1F11161C` | `#000A0D12` | Subtle ambient shadow tint for Light Canvas controls (`0%` alpha in Dark!) |
| `akun_scrim` | `#5C11161C` | `#A606090D` | Sheet modal backdrop scrim |
| `akun_transparent` | `#00EEF2F6` | `#000A0D12` | Transparent slate fallback |

### 3.2 Dimension Tokens (`res/values/dimens.xml`)

Keep all existing `space_*` and `text_*` names and add the new iOS geometry tokens:

```xml
<!-- Spacing Scale -->
space_3xs = 2dp, space_2xs = 4dp, space_xs = 8dp, space_sm = 12dp, space_md = 16dp, space_lg = 24dp, space_xl = 40dp

<!-- Concentric Radii -->
radius_control = 12dp       <!-- Inputs, compact buttons, search bar -->
radius_group = 16dp         <!-- Inset grouped cards & grouped list ends (upgraded from 14dp) -->
radius_card_lg = 20dp       <!-- Lock screen hero card -->
radius_sheet = 24dp         <!-- Bottom sheet top corners -->
radius_pill = 999dp         <!-- Pills, badges, switches -->
radius_badge_md = 10dp      <!-- 36dp squircle category icon badge -->
radius_badge_sm = 7dp       <!-- 28dp squircle settings/bridge icon badge -->
radius_segment_track = 11dp <!-- IosSegmentedControl outer track -->
radius_segment_thumb = 8.5dp<!-- IosSegmentedControl inner sliding pill (concentric: 11 - 2.5 = 8.5) -->

<!-- Control Geometry & Hit Targets -->
hairline = 1dp
focus_stroke = 2dp
touch_target_min = 48dp
control_visual_height = 36dp
primary_cta_height = 50dp
input_height = 48dp
search_height = 42dp
error_slot_min_height = 18dp
grabber_width = 36dp
grabber_height = 5dp
icon_size_sm = 16dp
icon_size_md = 22dp
icon_size_tab = 24dp
badge_size_sm = 28dp
badge_size_md = 36dp
badge_size_lg = 44dp
badge_size_hero = 64dp
switch_width = 51dp
switch_height = 31dp
button_min_width_copy = 72dp
tab_bar_height = 60dp

<!-- Dynamic Type Scale (sp) -->
text_large_title = 34sp     <!-- Upgraded from 32sp to match Apple HIG Large Title -->
text_screen_title = 22sp
text_section_head = 17sp    <!-- Sheet titles, empty titles, emphasized headlines -->
text_group_header = 14sp    <!-- Indented sentence-case grouped card headers -->
text_body = 17sp            <!-- Preserves Apple HIG 17sp body & HallmarkAppleHigAuditTest -->
text_input = 17sp
text_subhead = 15sp
text_meta = 13sp
text_caption = 12sp
text_tab_label = 11sp       <!-- Crisp iOS tab bar caption (at 11sp HIG minimum) -->
```

### 3.3 Typography & Component Styles (`values/styles.xml` & `values-night/styles.xml`)

- **`Theme.Akun`**: `android:navigationBarColor="@color/akun_paper_2"`, `android:windowLightNavigationBar="true"` (via `values-v27/styles.xml` or runtime `WindowInsetsControllerCompat` in `MainActivity.kt` so navigation pill matches Light/Dark!).
- **`Akun.Text.LargeTitle`**: `34sp`, `sans-serif` + `textStyle="bold"` in Light (`sans-serif-medium` + `textStyle="bold"` or clean `600` weight in Dark via `values-night/styles.xml`), `letterSpacing="-0.025"`, `textColor="@color/akun_ink"`.
- **`Akun.Text.ScreenTitle`**: `22sp`, `sans-serif-medium`, `letterSpacing="-0.015"`, `textColor="@color/akun_ink"`.
- **`Akun.Text.SectionHead`**: `17sp`, `sans-serif-medium`, `letterSpacing="-0.01"`, `textColor="@color/akun_ink"`.
- **`Akun.Text.GroupHeader`**: `14sp`, `sans-serif-medium`, `letterSpacing="0"`, `textColor="@color/akun_ink_2"`, `paddingStart="@dimen/space_md"`, `paddingBottom="@dimen/space_xs"`, `textAllCaps="false"` (sentence case, Gate `67` compliant!).
- **`Akun.Text.Body`**: `17sp`, `sans-serif`, `letterSpacing="0"`, `textColor="@color/akun_ink"`.
- **`Akun.Text.BodyEmphasized`**: `17sp`, `sans-serif-medium`, `letterSpacing="-0.005"`, `textColor="@color/akun_ink"` (for row titles so titles pop cleanly over secondary subtitles!).
- **`Akun.Text.Subhead`**: `15sp`, `sans-serif`, `textColor="@color/akun_ink_2"`.
- **`Akun.Text.Meta`**: `13sp`, `sans-serif`, `textColor="@color/akun_ink_2"`.
- **`Akun.Text.Tabular`** (`parent="Akun.Text.Subhead"`): `fontFeatureSettings="tnum"`, `textColor="@color/akun_ink"`.
- **`Akun.Text.TabularMeta`** (`parent="Akun.Text.Meta"`): `fontFeatureSettings="tnum"`.
- **`Akun.Text.PillBadge`**: `12sp`, `sans-serif-medium`, `fontFeatureSettings="tnum"`, `maxLines="1"`, `paddingStart="10dp"`, `paddingEnd="10dp"`, `paddingTop="4dp"`, `paddingBottom="4dp"`.
- **`Akun.Text.Monospace`**: `15sp`, `monospace`, `fontFeatureSettings="tnum"`, `textColor="@color/akun_ink"`.
- **`Akun.Text.TabLabel`**: `11sp`, `sans-serif-medium`, `maxLines="1"`, `letterSpacing="0.01"`.
- **Buttons**:
  - `Akun.Button.Primary`: `bg_button_primary` (`12dp` radius, `akun_accent_fill`), `akun_accent_fill_ink` (crisp off-white in BOTH Light and Dark!), `17sp` Medium, `minHeight="50dp"`.
  - `Akun.Button.Tinted`: `bg_button_tinted` (`12dp` radius, `akun_tint_accent`), `akun_accent`, `16sp` Medium, `minHeight="48dp"` (replaces harsh bordered gray buttons for secondary prominent actions like `Use biometrics` & `Add record`!).
  - `Akun.Button.Secondary`: `bg_button_secondary` (`12dp` radius, `akun_paper_2` + `1dp` `akun_rule_subtle`), `akun_ink`, `15sp` Medium, `minHeight="48dp"`.
  - `Akun.Button.DestructiveTinted`: `bg_button_destructive_tinted` (`12dp` radius, `akun_tint_urgent`), `akun_status_urgent`, `16sp` Medium, `minHeight="48dp"` (for `Archive` / `Wipe`).
  - `Akun.Button.PillCompact`: `bg_pill_compact_tinted` (`999dp` radius, inset `6dp` top/bottom inside `48dp` height so **visual pill is `36dp` tall** while **touch target stays `48dp`**!), `14sp` Medium, `akun_accent`, `maxLines="1"`.
  - `Akun.Button.PillCompactPrimary`: `bg_pill_compact_accent` (`999dp` radius, `akun_accent_fill`, inset `6dp` top/bottom inside `48dp` height -> `36dp` visual / `48dp` hit!), `14sp` Medium, `akun_accent_fill_ink`, `maxLines="1"` (used for header `Add`, `Pair PC`, and sheet prominent trailing `Save`/`Edit` pill so primary action clearly outranks leading `Cancel`!).
  - `Akun.Button.TextAction`: `bg_text_action`, `akun_accent`, `15sp` Medium, `minHeight="48dp"`, `minWidth="48dp"`.
- **Inputs**:
  - `Akun.Input`: `bg_input_well` (`akun_paper_3` recessed fill + `1dp` transparent resting stroke, lighting up to `1dp` `akun_focus_ring` on focus — constant `1dp` border width across all states per Gate `39a`, zero dark wireframe clutter!). `textColorHint="@color/akun_placeholder"` (`>= 5.80:1` WCAG AA!), `17sp`, `minHeight="48dp"`, `paddingStart="14dp"`, `paddingEnd="14dp"`.
  - `Akun.Input.GroupedRow`: borderless `EditText` (`background="@color/akun_transparent"`), `textColorHint="@color/akun_placeholder"`, used inside an inset grouped form card (`bg_group_container` / `bg_sheet_group_container`), `17sp`, `minHeight="48dp"`, `paddingStart="16dp"`, `paddingEnd="16dp"`.

### 3.4 Required Drawables & Vector Icons (`res/drawable/`, Owner: `ui-components`)

All vectors: `24dp x 24dp`, `viewportWidth="24"`, `viewportHeight="24"`, `1.6dp` stroke width, `round` caps/joins, tinted exclusively via `@color/akun_*` (zero raw hex, zero `<gradient>`):

- **Surface & Control Drawables**:
  - `bg_group_container.xml` (`akun_paper_2`, `16dp` radius, `1dp` `akun_rule_subtle`)
  - `bg_sheet_group_container.xml` (`akun_sheet_card`, `16dp` radius, `1dp` `akun_rule_subtle`)
  - `bg_lock_hero_card.xml` (`akun_paper_2`, `20dp` radius, `1dp` `akun_rule_subtle`)
  - `bg_grouped_row_single.xml` / `bg_grouped_row_top.xml` / `bg_grouped_row_middle.xml` / `bg_grouped_row_bottom.xml` (state-list drawables with `akun_paper_2` default, `akun_row_pressed` pressed/hovered, `2dp` `akun_focus_ring` focused, matching `16dp` top/bottom/all/0 corners so grouped `RecyclerView` rows look authentically iOS!)
  - `bg_button_primary.xml` (`12dp` radius, `akun_accent_fill` / `akun_accent_pressed` / `focus_ring`)
  - `bg_button_tinted.xml` (`12dp` radius, `akun_tint_accent` / `akun_paper_3` / `focus_ring`)
  - `bg_button_destructive_tinted.xml` (`12dp` radius, `akun_tint_urgent` / `akun_paper_3` / `focus_ring`)
  - `bg_button_secondary.xml` (`12dp` radius, `akun_paper_2` + `1dp` `akun_rule_subtle`)
  - `bg_pill_compact_accent.xml` (`<inset android:insetTop="6dp" android:insetBottom="6dp">` wrapping `999dp` pill in `akun_accent_fill` — visual `36dp`, touch `48dp`!)
  - `bg_pill_compact_tinted.xml` (`<inset android:insetTop="6dp" android:insetBottom="6dp">` wrapping `999dp` pill in `akun_tint_accent` — visual `36dp`, touch `48dp`!)
  - `bg_pill_compact_neutral.xml` (`<inset android:insetTop="6dp" android:insetBottom="6dp">` wrapping `999dp` pill in `akun_paper_3` — visual `36dp`, touch `48dp`!)
  - `bg_input_well.xml` (`12dp` radius, `akun_paper_3`, `1dp` `akun_transparent` default / `1dp` `akun_focus_ring` focused)
  - `bg_input_well_error.xml` (`12dp` radius, `akun_tint_urgent`, `1dp` `akun_status_urgent`)
  - `bg_search_well.xml` (`12dp` radius, `akun_paper_3`, zero stroke — crisp borderless iOS search field!)
  - `bg_code_well.xml` (`10dp` radius, `akun_paper_3`, `1dp` `akun_rule_subtle` — for ADB command & pairing URI)
  - `bg_pill_urgent.xml` / `bg_pill_warn.xml` / `bg_pill_ok.xml` / `bg_pill_accent.xml` / `bg_pill_neutral.xml` (`999dp` radius tinted semantic pills for expiry countdowns & category tags)
  - `bg_sheet_surface.xml` (`akun_sheet_surface`, `24dp` top-left/top-right radius, `1dp` top/side `akun_rule_subtle`)
  - `bg_undo_hud.xml` (`16dp` radius, `akun_undo_surface`, `1dp` `akun_rule_subtle`)
  - `bg_badge_urgent.xml` (`999dp` radius, `akun_badge_bg`)
  - `bg_tab_item.xml` (`12dp` radius, `akun_transparent` default / `akun_transparent` pressed — press scale carries feedback cleanly, `2dp` `akun_focus_ring` on keyboard focus!)
- **New & Refined Vector Icons**:
  - Category glyphs: `ic_cat_credential.xml` (key), `ic_cat_esim.xml` (SIM chip), `ic_cat_vpn.xml` (shield), `ic_cat_subscription.xml` (calendar-repeat), `ic_cat_note.xml` (document lines).
  - Action glyphs: `ic_plus.xml`, `ic_lock.xml`, `ic_biometric.xml`, `ic_eye.xml` (keep & refine), `ic_eye_off.xml`, `ic_copy.xml`, `ic_check.xml`, `ic_close.xml` (keep & refine), `ic_search.xml` (keep & refine), `ic_chevron_right.xml` (keep & refine), `ic_alert.xml` (keep & refine).
  - Settings & Bridge glyphs: `ic_timer.xml`, `ic_shield_lock.xml`, `ic_clipboard.xml`, `ic_bell.xml`, `ic_eye_private.xml`, `ic_export.xml`, `ic_key_change.xml`, `ic_trash.xml`, `ic_usb_bridge.xml`, `ic_terminal.xml`, `ic_laptop.xml`, `ic_alert_conflict.xml`.
  - Keep & optically harmonize `ic_akun_launcher.xml`, `ic_tab_vault(_filled).xml`, `ic_tab_expiring(_filled).xml`, `ic_tab_bridge(_filled).xml`, `ic_tab_settings(_filled).xml`: **unified `1.65dp` stroke weight and matched `18dp` optical silhouette inside `24dp` viewport** across all 4 tabs (fixing heavy padlock vs thin arrows mismatch from `before_02_vault_home_light.png`!).

---

## 4. Custom Lightweight Components Contract (Owner: `ui-components`)

All new components live in **`kotlin/id/pribadi/akun/ui/components/`** (package `id.pribadi.akun.ui.components`), plus upgrades to **`ui/UndoBarView.kt`** and **`ui/AkunHaptics.kt`**. Zero external dependencies beyond existing `androidx.core` and `androidx.dynamicanimation`.

### 4.1 `res/values/attrs.xml`
```xml
<resources>
    <declare-styleable name="SquircleIconBadgeView">
        <attr name="badgeTone" format="enum">
            <enum name="accent" value="0" />
            <enum name="ok" value="1" />
            <enum name="warn" value="2" />
            <enum name="urgent" value="3" />
            <enum name="neutral" value="4" />
            <enum name="solid_accent" value="5" />
        </attr>
        <attr name="badgeIcon" format="reference" />
        <attr name="badgeCornerRadius" format="dimension" />
    </declare-styleable>

    <declare-styleable name="IosSegmentedControl">
        <attr name="scrollable" format="boolean" />
        <attr name="elevatedSurface" format="boolean" />
    </declare-styleable>
</resources>
```
*(When `app:elevatedSurface="true"` is set on `IosSegmentedControl` inside a modal sheet, it automatically reads `akun_sheet_well` + `akun_sheet_segment_thumb` instead of `akun_segment_track` + `akun_segment_thumb`, guaranteeing crisp Dark Mode separation inside elevated sheets!)*

### 4.2 `AkunMotion.kt` (`package id.pribadi.akun.ui.components`)
```kotlin
object AkunMotion {
    val EASE_OUT: PathInterpolator        // (0.23f, 1.0f, 0.32f, 1.0f)
    val EASE_IN_OUT: PathInterpolator     // (0.77f, 0.0f, 0.175f, 1.0f)
    val EASE_DRAWER: PathInterpolator     // (0.32f, 0.72f, 0.0f, 1.0f)

    fun isReducedMotion(): Boolean        // !ValueAnimator.areAnimatorsEnabled()

    /** Apple WWDC 2018 exponential-decay momentum projection (px). */
    fun project(velocityPxPerSec: Float, decelerationRate: Float = 0.998f): Float

    /** Apple WWDC 2018 soft rubber-band resistance past boundary. */
    fun rubberband(overshootPx: Float, dimensionPx: Float, constant: Float = 0.55f): Float

    /**
     * Emil Kowalski press-scale feedback (0.97 on ACTION_DOWN in 110ms EASE_OUT;
     * 1.0 on ACTION_UP/CANCEL in 150ms EASE_OUT). Never consumes click events.
     */
    fun attachPressScale(view: View, pressedScale: Float = 0.97f)

    /** Subtle horizontal reject nudge on invalid passphrase (respects reduced motion). */
    fun shakeReject(view: View)

    /** Applies soft Light-mode card lift (1.5dp) and guaranteed 0dp elevation in Dark mode. */
    fun applyLightCardElevation(view: View, elevationDp: Float = 1.5f)
}
```

### 4.3 `IosSwitchView.kt` (`package id.pribadi.akun.ui.components`)
- **Visual Spec**: `51dp x 31dp` rounded capsule track centered vertically inside a `>= 48dp` touch height (`onMeasure` guarantees `minHeight >= 48dp` and `minWidth >= 56dp` so touch target passes `TouchTargetSizeCheck` while visual switch stays exact iOS `51dp x 31dp`!).
- **Physics & Craft**:
  - `thumbProgress` (`0f..1f`) driven by `SpringAnimation(FloatValueHolder, 1f/0f)` with `stiffness = 600f`, `dampingRatio = 0.86f`.
  - Press-stretch: while `ACTION_DOWN` is held, thumb subtly widens from `27dp` to `31dp` toward the opposite edge (authentic iOS `UISwitch` feel!).
  - Horizontal drag support: dragging `> touchSlop` tracks the thumb 1:1 across the track and commits based on midpoint or fling direction on release.
  - Track color blends `akun_switch_track_off` <-> `akun_switch_track_on` via `ArgbEvaluator`.
  - Soft Light-mode thumb shadow (`Paint.setShadowLayer` on software layer or crisp 2-pass concentric translucent ring `akun_shadow_soft`, zero shadow in Dark mode).
  - Keyboard focus draws instant `2dp` `akun_focus_ring` rounded rect around the track.
  - Disabled state: `alpha = 0.55f`, ignores touch.
  - Accessibility: `isClickable = true`, `isFocusable = true`, overrides `onInitializeAccessibilityNodeInfo` (`className = "android.widget.Switch"`, `isCheckable = true`, `isChecked = isChecked`).
- **Locked Public API**:
```kotlin
class IosSwitchView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    var isChecked: Boolean
    fun setChecked(checked: Boolean, animate: Boolean = true)
    fun setOnCheckedChangeListener(listener: ((IosSwitchView, Boolean) -> Unit)?)
}
```

### 4.4 `IosSegmentedControl.kt` (`package id.pribadi.akun.ui.components`)
- **Visual Spec**:
  - Recessed pill track (`akun_segment_track`, `radius_segment_track = 11dp`, `3dp` internal padding).
  - Visual track height `36dp` inside `48dp` outer container (`6dp` invisible top/bottom touch padding so every segment has a full `48dp` touch height!).
  - Active sliding thumb (`akun_segment_thumb`, `radius_segment_thumb = 8.5dp`, crisp Light-mode soft outline/shadow, `0dp` shadow in Dark) drawn directly on Canvas behind child `TextView` segment labels, driven by `SpringAnimation` on `thumbLeftPx` & `thumbWidthPx` (`stiffness = 520f`, `dampingRatio = 0.94f` — zero overshoot, zero `LayoutParams` animation!).
  - Supports **two modes** via `app:scrollable="false|true"`:
    - `scrollable = false` (default): equal-width segments (`2..5` items, e.g., Editor Duration `1m / 3m / 6m / 1y` or Type picker).
    - `scrollable = true`: wraps inner horizontal track in a borderless `HorizontalScrollView` (`scrollbars="none"`, smooth auto-scroll to keep selected segment centered) for Vault Home's 6 category filters (`All`, `Credentials`, `eSIM`, `VPN`, `Plans`, `Notes`).
  - Segment labels: `13sp` Medium (`akun_ink` when selected, `akun_ink_2` when unselected), `maxLines = 1`, zero bold-width shift (uses consistent `sans-serif-medium` across both states, differentiating via color + sliding elevated capsule!).
  - Fires `AkunHaptics.selection(this)` on tap; respects `isReducedMotion()`; supports `setSegmentsEnabled(false)` (e.g., locked record type during Edit mode, `alpha = 0.55f`).
- **Locked Public API**:
```kotlin
class IosSegmentedControl @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    data class Segment(val key: String, val label: String)
    var selectedKey: String
    var onSegmentSelected: ((String) -> Unit)?
    fun setSegments(segments: List<Segment>, initialKey: String? = null)
    fun setSelectedKey(key: String, animate: Boolean = true)
    fun setSegmentsEnabled(enabled: Boolean)
}
```

### 4.5 `SquircleIconBadgeView.kt` (`package id.pribadi.akun.ui.components`)
- **Visual Spec**: Draws a crisp iOS-proportioned rounded square (`cornerRadius = badgeCornerRadius ?: size * 0.28f`) filled with the tone's tinted background (`SOLID_ACCENT` uses `akun_accent_fill` background + `akun_accent_fill_ink` icon tint so Dark mode hero crest stays crisp off-white on rich blue!) + optional `0.75dp` subtle hairline + centered tinted vector icon (`~54%` of badge width, `importantForAccessibility="no"` by default).
- **Locked Public API**:
```kotlin
class SquircleIconBadgeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    enum class Tone { ACCENT, OK, WARN, URGENT, NEUTRAL, SOLID_ACCENT }
    fun configure(tone: Tone, @DrawableRes iconRes: Int)
    fun configureForRecordType(recordType: String)
    // Mapping:
    //   "credential"   -> Tone.ACCENT,  R.drawable.ic_cat_credential
    //   "esim"         -> Tone.OK,      R.drawable.ic_cat_esim
    //   "vpn_proxy"    -> Tone.ACCENT,  R.drawable.ic_cat_vpn
    //   "subscription" -> Tone.WARN,    R.drawable.ic_cat_subscription
    //   else ("note")  -> Tone.NEUTRAL, R.drawable.ic_cat_note
}
```

### 4.6 `VaulSheetController.kt` (`package id.pribadi.akun.ui.components`)
- Replaces the crude inline touch listener in `MainActivity.kt:466-530` with a reusable, interruptible, Vaul + Apple WWDC Fluid Interfaces sheet controller!
- **Features**:
  - **Two Detents**: `enum class Detent { MEDIUM, LARGE }` (`MEDIUM` caps sheet max height at `~58%` of viewport for compact Settings pickers / Wipe / Change Passphrase; `LARGE` caps at `~92%` for Record Detail / Editor).
  - **Drag Region**: Tracks 1:1 across `sheetGrabberArea` AND `sheetHeaderBar` (and intercepts downward pull on `sheetBodyScroll` when `sheetBodyScroll.scrollY == 0` via touch helper!), ignoring multi-touch secondary fingers (`pointerId` tracking!).
  - **Linked Values**: On every drag frame and every spring frame (`addUpdateListener`), computes `openProgress = (1f - (translationY / dismissDist).coerceIn(0f, 1f))` and updates:
    - `scrimBackdrop.alpha = openProgress`
    - `backgroundContentView` (e.g., `unlockedShell`): `scaleX = 1f - 0.035f * openProgress`, `scaleY = 1f - 0.035f * openProgress` (skipped if reduced motion!).
  - **Physics**:
    - Upward over-drag (`rawDy < 0`): `AkunMotion.rubberband(rawDy, sheetHeight, 0.55f)`.
    - Release: computes `velocityY` via `VelocityTracker`, projects `projectedY = translationY + AkunMotion.project(velocityY, 0.998f)`. If `projectedY > sheetHeight * 0.36f || velocityY > 1200f`, animates to `sheetHeight` with `dampingRatio = 1.0f`, `stiffness = 460f`, `setStartVelocity(velocityY)` and fires `onDismissed` at end; else snaps to `0f` with `dampingRatio = 0.86f`, `stiffness = 500f`, `setStartVelocity(velocityY)` + `AkunHaptics.impact`.
    - Interruptible: `ACTION_DOWN` cancels any active `SpringAnimation` and captures `startTranslationY = sheetCard.translationY`.
- **Locked Public API**:
```kotlin
class VaulSheetController(
    private val sheetOverlay: View,
    private val scrimView: View,
    private val sheetCard: View,
    private val dragHandleViews: List<View>,
    private val backgroundScaleTarget: View?,
    private val onDismissed: () -> Unit
) {
    enum class Detent { MEDIUM, LARGE }
    val isShowing: Boolean
    fun show(detent: Detent = Detent.LARGE)
    fun dismiss(animated: Boolean = true)
}
```

### 4.7 `GroupedListHelper.kt` (`package id.pribadi.akun.ui.components`)
- Fixes the `RecyclerView` giant-empty-white-box bug across BOTH `VaultHomeFragment` and `ExpiringFragment`!
```kotlin
object GroupedListHelper {
    enum class Position { SINGLE, TOP, MIDDLE, BOTTOM }
    fun positionOf(index: Int, count: Int): Position
    /**
     * Applies bg_grouped_row_{single,top,middle,bottom}, clipToOutline = true,
     * and hides divider on BOTTOM/SINGLE rows.
     */
    fun applyRowChrome(rowContainer: View, divider: View?, position: Position)
}
```

### 4.8 Upgraded `UndoBarView.kt` (`package id.pribadi.akun.ui`, Owner: `ui-components`)
- Preserves exact class name & signature `UndoBarView(context, attrs)` + `show(message: String, onUndo: () -> Unit)` + `hide()` so `activity_main.xml` and `MainActivity.kt` stay source-compatible!
- Visual upgrade: Floating dark-slate capsule HUD (`bg_undo_hud`, `akun_undo_surface`, `akun_undo_ink`, `akun_undo_action`), crisp leading icon or clean `15sp` Medium message, `Undo` (`akun_undo_action`, `minWidth="56dp"`) + compact `Close` icon button (`ic_close` tinted `akun_undo_ink`, `48dp` touch target), smooth Sonner-style slide-in from bottom (`280ms`, `EASE_OUT`), exit back down (`200ms`, `EASE_OUT`), swipe-down-to-dismiss with `VelocityTracker`, TalkBack auto-dismiss pause preserved.

### 4.9 Upgraded `AkunHaptics.kt` (`package id.pribadi.akun.ui`, Owner: `ui-components`)
- Keep all existing methods (`selection`, `impact`, `confirm`, `reject`, `revealSheet`) intact so nothing breaks during parallel work.

---

## 5. Exact Per-Screen Visual & Layout Upgrades (Owner: `ui-screens`)

> **File Ownership:** `ui-screens` owns `res/values/strings.xml`, all `res/layout/*.xml`, and `MainActivity.kt`, `VaultHomeFragment.kt`, `ExpiringFragment.kt`, `BridgeFragment.kt`, `SettingsFragment.kt`.

### Shell: `activity_main.xml` & `MainActivity.kt`
- **Edge-to-Edge WindowInsets Fix (Solves bottom gray stripe under `bottomTabBar`!):**
  - Do **NOT** apply `bars.bottom` to `rootContainer`! Apply `bars.left`, `bars.top`, `bars.right` to `unlockedShell` (top/sides), `bars.left`, `bars.top`, `bars.right`, `max(bars.bottom, ime.bottom)` to `lockScreen.root`, and apply `bars.bottom` as **`paddingBottom` directly on `bottomTabBar`** (while `sheetCard` applies `max(bars.bottom, ime.bottom)` as bottom padding!). This extends `bottomTabBar`'s `akun_paper_2` surface seamlessly edge-to-edge behind the gesture bar!
- **Bottom Tab Bar (`bottomTabBar`, `minHeight="60dp"` + `1dp` `akun_rule_subtle` top hairline):**
  - Replace `bg_row_selectable` gray flash with `bg_tab_item` + attach `AkunMotion.attachPressScale(tabGroup, 0.94f)` to each tab's icon+label column.
  - Icons upgraded to `24dp` (`@dimen/icon_size_tab`, unified optical stroke weight); labels use `Akun.Text.TabLabel` (`11sp` Medium).
  - Fix urgent/conflict badges (`badgeTabExpiring`, `badgeTabBridge`): nest inside a tight `44dp x 30dp` `FrameLayout` wrapping the icon (`layout_gravity="top|end"`, `minWidth="18dp"`, `height="18dp"`, `textSize="11sp"`, bold `tnum`, `background="@drawable/bg_badge_urgent"`, `textColor="@color/akun_badge_ink"` — crisp off-white numerals in BOTH Light and Dark!).
- **Modal Sheet Host (`sheetOverlay`):**
  - Split `sheetOverlay` into a transparent container holding `View @+id/sheetScrim` (`background="@color/akun_scrim"`, clickable to dismiss) behind `LinearLayout @+id/sheetCard` (`background="@drawable/bg_sheet_surface"`, `layout_marginTop="12dp"` — eliminates the `40dp` top-title slice defect while leaving clean iOS page-sheet top peek over the scaled-back `unlockedShell`!).
  - Sheet header (`@+id/sheetHeaderBar`): `Cancel` (`Akun.Button.TextAction`) on leading edge, `17sp` Medium centered `txtSheetTitle`, **prominent `Akun.Button.PillCompactPrimary`** (`Save`/`Edit`, `akun_accent_fill` + `akun_accent_fill_ink`, `36dp` visual / `48dp` hit!) on trailing edge so primary action clearly outranks `Cancel` (`buttons.md › Style`), `1dp` `akun_rule_subtle` hairline below.
  - Wire `VaulSheetController` with `dragHandleViews = listOf(binding.sheetGrabberArea, binding.sheetHeaderBar)` and `backgroundScaleTarget = binding.unlockedShell`.
  - Apply `WindowInsetsControllerCompat` light/dark status & navigation bar appearance so system nav chrome matches `akun_paper` / `akun_paper_2`.

### Screen 1: Lock / Create Vault (`view_lock_screen.xml` + `MainActivity.kt`)
```text
+------------------------------------------+
|                                          |
|              [ 64dp Crest ]              |
|                   AKUN                   |
|           Local encrypted vault          |
|                                          |
|  +------------------------------------+  |  <- Optional contextual notice pill
|  | [i] 2 PC updates queued for unlock |  |     (akun_tint_accent / akun_tint_warn)
|  +------------------------------------+  |
|                                          |
|  +------------------------------------+  |  <- Inset Grouped Auth Card (20dp radius)
|  | Master passphrase                  |  |
|  | +--------------------------------+ |  |  <- Borderless recessed input well
|  | | ••••••••••••••          [Eye]  | |  |     (Eye toggle embedded inside right edge!)
|  | +--------------------------------+ |  |
|  | (Confirm field on first-run only)  |  |
|  | (18dp reserved error line)         |  |  <- txtLockError (minHeight=18dp preserved)
|  |                                    |  |
|  | [             Unlock             ] |  |  <- 50dp Primary CTA (press scale 0.97)
|  | [       (fp) Use biometrics      ] |  |  <- 48dp Tinted Accent CTA (press scale 0.97)
|  +------------------------------------+  |
|                                          |
|       Stored encrypted on this device    |  <- Quiet 12sp akun_ink_2 footer
+------------------------------------------+
```
- **Key Upgrades**:
  - Centered Hero: `SquircleIconBadgeView` (`64dp x 64dp`, `SOLID_ACCENT` tone — `akun_accent_fill` + `akun_accent_fill_ink` `ic_shield_lock` glyph), `AKUN` (`34sp` Bold, `letterSpacing="-0.025"`), subtitle (`15sp` `akun_ink_2`).
  - Integrated Auth Card (`bg_lock_hero_card`, `20dp` radius, `20dp` padding, `AkunMotion.applyLightCardElevation`).
  - **Embedded eye-toggle**: `editPassphrase` and `btnTogglePassVisibility` share ONE `LinearLayout` well (`bg_input_well`, `48dp` height) with `btnTogglePassVisibility` sitting flush inside the trailing edge (`48dp x 48dp`, `bg_text_action`, swaps `ic_eye` <-> `ic_eye_off`!). Zero detached floating square button!
  - **Tightened error-slot rhythm**: `txtLockError` uses `marginTop="6dp"` + `minHeight="@dimen/error_slot_min_height"` (`18dp`), and `btnLockPrimary` uses `marginTop="8dp"` — eliminating the `42dp` empty dead void above `Unlock` while preserving zero layout jump (Finish `F14`).
  - On invalid passphrase: `AkunMotion.shakeReject(passWell)` + `bg_input_well_error` + `txtLockError` message + `AkunHaptics.reject`.
  - `btnLockPrimary` uses `Akun.Button.Primary` (`akun_accent_fill` + `akun_accent_fill_ink`, crisp off-white text in Dark & Light!); `btnUseBiometrics` uses `Akun.Button.Tinted` with leading `ic_biometric` (`drawableStart` + `drawablePadding="8dp"`) + press scale `0.97`.

### Screen 2: Vault Home Ledger (`fragment_vault_home.xml` + `item_ledger_row.xml` + `VaultHomeFragment.kt`)
- **Top Bar**: `Vault` (`34sp` Bold, `-0.025` tracking) + compact `36dp` visual / `48dp` hit-target neutral pill `Lock` (`bg_pill_compact_neutral`, `ic_lock` or `Lock`) + compact `36dp` visual / `48dp` hit-target accent pill `+ Add` (`Akun.Button.PillCompactPrimary`, `bg_pill_compact_accent`, `akun_accent_fill_ink`, `maxLines = 1`), both with `AkunMotion.attachPressScale`.
- **Search Bar**: Borderless recessed `42dp` rounded well (`bg_search_well`, `12dp` radius) with `18dp` `ic_search` (`akun_muted`), `16sp` input using **`textColorHint="@color/akun_placeholder"` (`5.80:1` Light / `6.18:1` Dark — fixes WCAG AA `4.01:1` defect!)**, and smooth clear button (`ic_close`).
- **Filter Strip**: Replace raw `48dp` `Button` chips with `<id.pribadi.akun.ui.components.IosSegmentedControl android:id="@+id/vaultFilterControl" app:scrollable="true" ... />` (`clipToPadding="false"` with `16dp` start/end inset so last segment never clips mid-letter!). Smooth sliding thumb (`36dp` visual / `48dp` touch) across `All`, `Credentials`, `eSIM`, `VPN`, `Plans`, `Notes`.
- **Expiring Soon Strip** (only when `expiringCount > 0`, Gate `46a`): Clean tinted warm/urgent banner (`bg_group_container` with `28dp` `SquircleIconBadgeView` in `WARN` or `URGENT` tone + `ic_alert`, `15sp` Medium tabular text, and right-aligned `Review` pill link).
- **Inset Grouped Ledger (`recyclerVault` + `item_ledger_row.xml`)**:
  - **CRITICAL FIX**: Remove `recyclerVault.background = bg_group_container`! Leave `recyclerVault` transparent over `akun_paper` with `16dp` horizontal padding (`clipToPadding="false"`).
  - **CRITICAL FIX**: Change `item_ledger_row.xml` root background from opaque `@color/akun_paper_2` to **`@color/akun_transparent`** so it NEVER wipes out rounded corners (neither in Vault nor inside `detailLinkedContainer`!).
  - In `LedgerAdapter.onBindViewHolder`, call `GroupedListHelper.applyRowChrome(holder.rowRoot, holder.divider, GroupedListHelper.positionOf(position, items.size))`!
  - Upgrade `item_ledger_row.xml`:
    - Leading `36dp x 36dp` `SquircleIconBadgeView` (`@+id/badgeRowCategory`, configured via `configureForRecordType(rtype)`).
    - Middle column (`0dp`, `weight=1`):
      - `rowTopPair`: `txtRowTitle` (`Akun.Text.BodyEmphasized`, `17sp` Medium `akun_ink` — preserves `>= 17sp` test!) + `txtRowTrailing` (`Akun.Text.TabularMeta`, `fontFeatureSettings="tnum"` — rendered inside a crisp semantic pill `bg_pill_urgent` / `bg_pill_warn` / `bg_pill_neutral` when showing countdowns like `3d left` or `Today`, or clean tabular text for eSIM phone numbers!).
      - `txtRowSubtitle` (`13sp` `akun_ink_2`, `ellipsize="middle"`).
    - Trailing `16dp` `ic_chevron_right` (`akun_muted`).
    - Inset `1dp` `akun_rule_subtle` divider starting at `64dp` (`16dp` + `36dp` badge + `12dp` gap — exact iOS inset separator alignment with text, NOT cutting under the icon!).
- **Empty / Loading / Error States**:
  - Empty state card includes a centered `44dp` `SquircleIconBadgeView` (`ACCENT`, `ic_tab_vault`), `SectionHead` title, calm body copy, and `Akun.Button.Tinted` `Add record` CTA.
  - Loading skeleton mimics 3 real ledger rows (36dp rounded square placeholder + two rounded text bars in `akun_paper_3` inside `bg_group_container`).

### Screen 3: Record Detail Sheet (`sheet_record_detail.xml` + `MainActivity.kt`)
- **Detent**: `VaulSheetController.Detent.LARGE`.
- **Hero Header** inside sheet body: Horizontal identity block with `44dp x 44dp` `SquircleIconBadgeView` (`@+id/badgeDetailCategory`) + stacked record title (`20sp` Medium `akun_ink`) and category pill (`txtDetailSubtitle` styled as compact tinted pill `bg_pill_neutral` / `bg_pill_accent`).
- **Grouped Details Card (`detailFieldsContainer`, `bg_sheet_group_container`)**:
  - Each field row: `13sp` `akun_ink_2` label above `17sp` `akun_ink` value (or `monospace` for secrets/phone/ICCID/endpoint).
  - **Zero Layout Shift Actions**: `Copy` and `Reveal` buttons use `Akun.Button.PillCompact` with fixed `minWidth="@dimen/button_min_width_copy"` (`72dp`) + `AkunMotion.attachPressScale` so switching `"Copy"` <-> `"Copied"` or `"Reveal"` <-> `"Hide"` causes **ZERO horizontal jitter**!
  - Inset `1dp` `akun_rule_subtle` hairlines between rows.
- **Linked Account / Linked Services Card (`detailLinkedContainer`, `bg_sheet_group_container`)**:
  - Indented `Akun.Text.GroupHeader` (`14sp` `akun_ink_2`) above card; navigable linked rows include `32dp` `SquircleIconBadgeView` + title + subtitle + disclosure chevron.
- **Archive Action**: `btnDetailArchive` uses `Akun.Button.DestructiveTinted` (`bg_button_destructive_tinted`, `akun_status_urgent` text, press scale `0.97`) with generous `24dp` top breathing room.

### Screen 4: Record Editor Sheet (`sheet_record_editor.xml` + `MainActivity.kt`)
- **Detent**: `VaulSheetController.Detent.LARGE`.
- **Type Selector**: Replace raw `48dp` chips with `<id.pribadi.akun.ui.components.IosSegmentedControl android:id="@+id/editorTypeSegment" app:scrollable="true" app:elevatedSurface="true" ... />` (`clipToPadding="false"` so `Notes` never clips mid-letter; `elevatedSurface="true"` uses `akun_sheet_well` + `akun_sheet_segment_thumb` so Dark chips are 100% crisp instead of `1.00:1` invisible!; disabled with `setSegmentsEnabled(false)` when editing an existing record).
- **Inset Grouped Form Cards (Zero Bordered-Box Wall!)**:
  - Instead of 8 dark-bordered boxes floating on the sheet, group inputs cleanly inside `bg_sheet_group_container` cards (`akun_sheet_card` + `1dp` `akun_rule_subtle`):
    1. **Primary Identity Group**: Service/Carrier/Provider + inset hairline + Email/Phone/Protocol + inset hairline + Domain/ICCID/Endpoint. Each row has a **clean jargon-free `13sp` `akun_ink_2` label** (`Carrier`, `Phone number`, `Provider`, `Protocol`, `Endpoint`, `Expiry date`) and puts examples/formats cleanly in `android:hint` (`e.g. by.U`, `+62 812 3456 7890`, `e.g. Ghost VPN`, `WireGuard, SOCKS5`, `YYYY-MM-DD`) per `writing.md › Best practices` & `text-fields.md`!
    2. **Link & Expiry Group** (shown for eSIM, VPN, Plans):
       - Linked account email row + inset hairline.
       - Duration preset `<id.pribadi.akun.ui.components.IosSegmentedControl android:id="@+id/editorDurationSegment" app:scrollable="false" app:elevatedSurface="true" />` (`1m`, `3m`, `6m`, `1y` — 4 equal sliding segments that visibly stay selected when tapped!) + Expiry date row (`tnum`).
    3. **Secret Group** (Credential / VPN): Monospace password/config input (`NEVER` prepopulated) with embedded trailing `ic_eye` / `ic_eye_off` toggle.
    4. **Notes Group**: Clean multiline borderless input inside `bg_sheet_group_container`.
  - Reserved `18dp` `txtEditorError` slot below; `Save` in sheet header uses `Akun.Button.PillCompactPrimary` (`akun_accent_fill` + `akun_accent_fill_ink`) + press scale.

### Screen 5: Expiry Queue (`fragment_expiring.xml` + `item_expiry_row.xml` + `item_expiry_header.xml` + `ExpiringFragment.kt`)
- **Urgency Grouping (Wire up existing `strings.xml` headers!)**:
  - Group `evaluateExpiryQueue()` items into ordered buckets: `Expired` (`< 0d`), `Today` (`0d`), `Within 7 days` (`1..7d`), `Within 30 days` (`8..30d`), `Later` (`> 30d`). Render only non-empty buckets with a clean `item_expiry_header.xml` (`Akun.Text.GroupHeader`, indented `16dp`).
- **Upgraded `item_expiry_row.xml`** (inset grouped per bucket using `GroupedListHelper.applyRowChrome` OR crisp separated cards with `16dp` radius and zero harsh borders — recommend **inset grouped per urgency bucket** so it matches Vault Home & Settings visually!):
  - Top row: `36dp` `SquircleIconBadgeView` (category glyph) + middle (`txtExpTitle` `17sp` Medium + `txtExpMeta` `13sp` `tnum` `ellipsize="middle"`) + trailing semantic **countdown pill** (`txtExpCountdown` with `Akun.Text.PillBadge`, `tnum` preserved, `bg_pill_urgent` / `bg_pill_warn` / `bg_pill_ok`!).
  - Bottom compact action row (indented to align with text at `52dp` start or full-width inside `16dp` padding, wraps cleanly at `320dp` + `fontScale = 1.3f`):
    - `Renew`: `Akun.Button.PillCompact` (`bg_pill_compact_tinted`, `akun_accent`, `36dp` visual / `48dp` hit).
    - `Snooze` & `Dismiss`: quiet `Akun.Button.TextAction` (`akun_ink_2`, `48dp` hit), all with `AkunMotion.attachPressScale`.
- **Empty State**: Centered `44dp` `SquircleIconBadgeView` (`OK`, `ic_tab_expiring`) + clean message + `Akun.Button.Tinted` `Add subscription`.

### Screen 6: Bridge & Conflicts (`fragment_bridge.xml` + `BridgeFragment.kt`)
- **Large Title**: `Bridge` (`34sp` Bold, `-0.025` tracking).
- **Section 1 (`Local PC and AI bridge`, indented `Akun.Text.GroupHeader`)** inside `bg_group_container`:
  - Row 1: `28dp` `SquircleIconBadgeView` (`ACCENT`/`OK`, `ic_usb_bridge`) + **`USB bridge mode`** (plain human copy replacing `"USB ADB bridge mode"`) + status meta (`txtBridgeState`) + **`IosSwitchView` (`@+id/switchBridgeMode`)** (replaces legacy `<Switch>`!).
  - Inset `1dp` `akun_rule_subtle` hairline (indented `56dp`).
  - Row 2: `28dp` `SquircleIconBadgeView` (`WARN`, `ic_shield_lock`) + `Allow secret read (5 min)` (`17sp`) + live `tnum` countdown (`txtSecretReadTtl`) + **`IosSwitchView` (`@+id/switchSecretRead`)**!
  - Inset hairline + **ADB Command Well**: recessed `bg_code_well` (`12dp` padding) holding `txtAdbCommand` (`13sp` monospace) + compact fixed-width `Copy` pill button (`minWidth="72dp"`, switches to `Copied` for `2s` with zero jitter!).
- **Section 2 (`Paired PC clients`)**:
  - Header row with indented `Akun.Text.GroupHeader` + compact `Pair PC` pill button (`Akun.Button.PillCompactPrimary`, `bg_pill_compact_accent`, `akun_accent_fill_ink`, `36dp` visual / `48dp` hit — single filled primary CTA on Bridge screen!).
  - `pairingCodeBox` (shown when pairing): `bg_group_container` with verification code (`17sp` Medium `tnum`), recessed `bg_code_well` for `txtPairingUri`, and `Akun.Button.Tinted` `Copy` (`minWidth="72dp"`).
  - `peersContainer`: inset grouped rows with `28dp` `SquircleIconBadgeView` (`NEUTRAL`, `ic_laptop`), client label (`17sp`) + short ID (`13sp` monospace `akun_ink_2`), `Revoke` destructive text action, and `1dp` inset `akun_rule_subtle` hairlines between peers!
- **Section 3 (`Pending sync conflicts`, shown only when count > 0)**:
  - Each conflict card (`bg_group_container`, `16dp` padding): leading `28dp` `SquircleIconBadgeView` (`WARN`, `ic_alert_conflict`) + record title (`17sp` Medium) + human-readable changed fields (`13sp` `akun_status_warn`, mapping snake_case like `endpoint_host` -> `"Endpoint"`, `expiry_local_date` -> `"Expiry date"`, `password_secret` -> `"Password"`, etc.!) + **`12dp` top margin** (`space_sm`, fixing descender collision!) + balanced equal-height action strip (`Keep local` `Akun.Button.Tinted` + `8dp` gap + `Accept incoming` `Akun.Button.Secondary`), press-scaled.

### Screen 7: Settings & Sheet Pickers (`fragment_settings.xml` + `SettingsFragment.kt`)
- **Large Title**: `Settings` (`34sp` Bold, `-0.025` tracking).
- **Zero legacy `<Switch>` & Zero `AlertDialog.Builder`!**
- **Plain Human Copy (`writing.md`)**:
  - `"Block screenshots (FLAG_SECURE)"` -> **`"Block screenshots"`**
  - `"Export encrypted vault.akun"` -> **`"Export encrypted backup"`**
- **All 3 Grouped Sections** (`Security`, `Reminders`, `Vault and backup`) use indented `Akun.Text.GroupHeader` (`14sp` Medium `akun_ink_2`, sentence case) above crisp `bg_group_container` cards (`16dp` radius, `1dp` `akun_rule_subtle`, Light soft lift), with `28dp` `SquircleIconBadgeView` icons on EVERY row and `56dp`-inset `1dp` `akun_rule_subtle` dividers!
  1. **Security**:
     - `rowAutoLock`: `SquircleIconBadgeView` (`ACCENT`, `ic_timer`) + `Auto-lock timeout` + `txtAutoLockValue` (`tnum`, `akun_ink_2`) + chevron. **Opens `MEDIUM` detent bottom sheet picker (`sheet_settings_picker.xml`) with checkmarked rows instead of `AlertDialog`!**
     - `switchBiometric`: `SquircleIconBadgeView` (`OK`, `ic_biometric`) + `Biometric unlock` + **`IosSwitchView`**!
     - `switchFlagSecure`: `SquircleIconBadgeView` (`ACCENT`, `ic_shield_lock`) + `Block screenshots` + **`IosSwitchView`**!
     - `rowClipboardClear`: `SquircleIconBadgeView` (`NEUTRAL`, `ic_clipboard`) + `Clipboard auto-clear` + `txtClipboardValue` (`tnum`, `akun_ink_2`) + chevron. **Opens `MEDIUM` detent bottom sheet picker!**
  2. **Reminders**:
     - `rowLeadDays` (**now interactive!**): `SquircleIconBadgeView` (`WARN`, `ic_cat_subscription`) + `Reminder lead days` + `txtLeadDaysValue` (`tnum`) + chevron. **Opens `MEDIUM` detent bottom sheet picker** with presets (`30, 7, 3, 1, 0 days`, `7, 3, 1, 0 days`, `3, 1, 0 days`, `1, 0 days`), updating `prefs.leadDaysCsv` & calling `act.repo.syncSettingsToCore()`!
     - `switchLockscreenPrivate`: `SquircleIconBadgeView` (`ACCENT`, `ic_eye_private`) + `Hide details on lockscreen` + **`IosSwitchView`**!
     - `rowNotificationSettings`: `SquircleIconBadgeView` (`URGENT`, `ic_bell`) + `Notification settings` + chevron.
  3. **Vault and backup**:
     - `rowExportVault`: `SquircleIconBadgeView` (`ACCENT`, `ic_export`) + `Export encrypted backup` + chevron.
     - `rowChangePassphrase`: `SquircleIconBadgeView` (`WARN`, `ic_key_change`) + `Change master passphrase` + chevron. **Opens `MEDIUM` detent bottom sheet (`sheet_change_passphrase.xml`) with grouped password inputs & reserved error slot!**
     - `rowWipeVault`: `SquircleIconBadgeView` (`URGENT`, `ic_trash`) + `Wipe local vault` (`akun_status_urgent`). **Opens `MEDIUM` detent bottom sheet (`sheet_wipe_confirm.xml`) with clear warning, recessed `Type WIPE` input, and `Akun.Button.DestructiveTinted` `Wipe` action!**
- **Strict Apple HIG Compliance**: **NO** dark-mode toggle anywhere in `fragment_settings.xml` (verified by `HallmarkAppleHigAuditTest.kt`).

---

## 6. Parallel Execution File Ownership Matrix (Zero Collisions)

`ui-components` and `ui-screens` can execute simultaneously without touching any shared file:

| Owner | Exclusive Files Owned (Create / Modify) | Must NOT Touch |
| :--- | :--- | :--- |
| **`ui-components`** | `res/values/tokens.xml`, `res/values-night/tokens.xml`, `res/values/dimens.xml`, `res/values/styles.xml`, `res/values-night/styles.xml`, `res/values/attrs.xml`, ALL `res/drawable/*.xml`, `kotlin/id/pribadi/akun/ui/components/AkunMotion.kt`, `IosSwitchView.kt`, `IosSegmentedControl.kt`, `SquircleIconBadgeView.kt`, `VaulSheetController.kt`, `GroupedListHelper.kt`, `kotlin/id/pribadi/akun/ui/UndoBarView.kt`, `kotlin/id/pribadi/akun/ui/AkunHaptics.kt` | `res/values/strings.xml`, `res/layout/*.xml`, `MainActivity.kt`, `VaultHomeFragment.kt`, `ExpiringFragment.kt`, `BridgeFragment.kt`, `SettingsFragment.kt` |
| **`ui-screens`** | `res/values/strings.xml`, ALL `res/layout/*.xml` (including new `item_expiry_header.xml`, `sheet_settings_picker.xml`, `sheet_change_passphrase.xml`, `sheet_wipe_confirm.xml`), `kotlin/id/pribadi/akun/ui/MainActivity.kt`, `VaultHomeFragment.kt`, `ExpiringFragment.kt`, `BridgeFragment.kt`, `SettingsFragment.kt` | `tokens.xml`, `dimens.xml`, `styles.xml`, `attrs.xml`, `res/drawable/*.xml`, `ui/components/*`, `UndoBarView.kt`, `AkunHaptics.kt` |

### Exact Locked Contract Symbols Between Agents
- **Custom View XML Tags**:
  - `id.pribadi.akun.ui.components.IosSwitchView`
  - `id.pribadi.akun.ui.components.IosSegmentedControl` (attrs `app:scrollable`, `app:elevatedSurface`)
  - `id.pribadi.akun.ui.components.SquircleIconBadgeView` (attrs `app:badgeTone`, `app:badgeIcon`, `app:badgeCornerRadius`)
  - `id.pribadi.akun.ui.UndoBarView`
- **Public Methods Required by `ui-screens` from `ui-components`**:
  - `AkunMotion.attachPressScale(view, pressedScale = 0.97f)`
  - `AkunMotion.shakeReject(view)`
  - `AkunMotion.applyLightCardElevation(view, elevationDp = 1.5f)`
  - `IosSwitchView.isChecked`, `setChecked(checked, animate)`, `setOnCheckedChangeListener { switch, checked -> }`
  - `IosSegmentedControl.Segment(key, label)`, `setSegments(segments, initialKey)`, `selectedKey`, `setSelectedKey(key, animate)`, `setSegmentsEnabled(enabled)`, `onSegmentSelected`
  - `SquircleIconBadgeView.Tone`, `configure(tone, iconRes)`, `configureForRecordType(recordType)`
  - `VaulSheetController(sheetOverlay, scrimView, sheetCard, dragHandleViews, backgroundScaleTarget, onDismissed)` + `Detent.MEDIUM`, `Detent.LARGE`, `isShowing`, `show(detent)`, `dismiss(animated)`
  - `GroupedListHelper.positionOf(index, count)`, `GroupedListHelper.applyRowChrome(rowContainer, divider, position)`
- **Preserved View IDs Required by `HallmarkAppleHigAuditTest.kt`**:
  - `view_lock_screen.xml`: `@+id/txtLockError` (`minHeight="@dimen/error_slot_min_height"`)
  - `item_ledger_row.xml`: `@+id/txtRowTitle` (`textSize >= 17sp`), `@+id/txtRowTrailing` (`fontFeatureSettings="tnum"`)
  - `item_expiry_row.xml`: `@+id/txtExpCountdown` (`fontFeatureSettings="tnum"`)
  - `fragment_settings.xml`: zero occurrence of `"dark mode"` text.

---

## 7. Verification & Acceptance Checklist (Phase 2 Visual & Build Gate)

1. **Static & Unit Gates**:
   - `./gradlew :app:verifyHallmarkTokens` -> `PASS (0 violations)`
   - `./gradlew :app:testDebugUnitTest` -> `PASS` (including `HallmarkAppleHigAuditTest` Light & Dark contrast + typography + `tnum` checks)
   - `./gradlew :app:lintDebug` -> `PASS (0 errors, ContentDescription clean, zero NewApi errors)`
2. **Release Build & Footprint Gate**:
   - `./gradlew :app:assembleRelease` -> `arm64-v8a` APK `<= 4.0 MB`, zero `material`/`compose`/`constraintlayout`/`jna` on `releaseRuntimeClasspath`.
3. **Visual Audit Gate (`visual-auditor` Phase 2)**:
   - Render all 7 screens in **both Light and Dark modes** + `320dp` width & `fontScale = 1.3f` stress check.
   - Verify visually:
     - Zero legacy OEM `<Switch>` or `AlertDialog` anywhere.
     - Crisp iOS squircle icon badges on Lock, Vault Home, Expiring, Bridge, Settings, Detail sheet.
     - Sliding-thumb `IosSegmentedControl` on Vault Home filters, Editor type picker, and Duration presets.
     - Grouped `RecyclerView` rows wrap tightly around content (no giant empty white rectangle!).
     - Dark Mode surfaces show clear tonal elevation (`#0A0D12` -> `#151A21` -> `#202630`) with zero muddy flatness and `0dp` drop shadows.
     - Light Mode cards pop gently off `#EEF2F6` without dark wireframe outlines.
     - Copy/Reveal label toggles cause zero horizontal layout shift.
