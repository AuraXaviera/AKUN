# AKUN — Minimalist iOS-Style Android UI & Hallmark Anti-Slop Specification

**Document ID:** `02_UI_DESIGN_HALLMARK.md`  
**Scope:** Requirement R1 (Minimalist iOS-Style Android UI System, Tokens, 7 Screen Flows & Android Anti-Slop Gates)  
**Framework Target:** Native Android Views + `ViewBinding` + `RecyclerView` + `SpringAnimation` (Zero `com.google.android.material`)  
**Design Governance:** Dual-skill baseline — **Hallmark v2.0.0** (`C:\Users\Administrator\.gemini\config\skills\hallmark\SKILL.md`) anti-slop Floor + **Apple Design Skill (`dickwu/apple-design-skill`)** (`C:\Users\Administrator\.gemini\config\skills\apple-design\SKILL.md`) Apple HIG 5-lens review & iOS ergonomics  
**Phase:** Active Specification (Implementation `M0`–`M6`)

---

## 1. Hallmark App-Screen Framing & Design Direction

### 1.1 Picks Block (App-Screen Scope)

Per `hallmark/references/flow.md` § App screens, AKUN is a utility/vault application rather than a marketing site; therefore marketing-only rules (hero fold, 80-word budget, stock photography, macrostructure rotation) step aside while the **Floor**, **Tokens**, **Contrast**, **State Completeness**, **Tabular Numerals**, and **Copy Hygiene** bind strictly.

- **Scope:** App Screens (`shape: app screen`, `modes: light+dark`, `posture: restrained`)
- **Direction:** Minimalist iOS-inspired utilitarian ledger — calm slate-tinted paper (`paper`), crisp grouped inset wells (`paper_2`) separated by `1dp` hairlines (`rule`), a single restrained blue signal (`accent`, `< 5%` viewport area), zero elevation drop shadows in dark mode, and zero decorative ornament.
- **Screen:** Unified Vault Ledger with inline linked-record rows, live expiry strip, and 4-tab bottom navigation (`Vault`, `Expiring`, `Bridge`, `Settings`).
- **Signature:** **Unified Vault Ledger & Live Expiry Strip** — opening directly after unlock into the real searchable ledger showing parent-child record links (`by.U` linked to `user@gmail.com`; `Ghost VPN` linked to `user@gmail.com` with right-aligned tabular `12d left`), instead of a greeting banner above four generic KPI cards.
- **Material:** Real user vault entries (credentials, notes, eSIMs, VPN/proxy plans), real `days_remaining` countdowns, real ADB bridge/conflict states. Zero invented counts, zero fake metrics (Gate `46a`).

---

## 2. OKLCH-Derived Color & Surface Token Architecture

### 2.1 Color Discipline Rules
1. **No Pure Absolutes (Gate `7a`/`7b`):** `#000000` and `#FFFFFF` are **strictly forbidden** anywhere in `tokens.xml`, `values-night/tokens.xml`, layouts, or Kotlin code. All neutrals are tinted toward the slate-blue anchor hue (`OKLCH H = 245`, `C = 0.003–0.012`).
2. **No Raw Color Literals (Gate `48`):** Every XML `background`, `textColor`, `tint`, and `stroke` must reference `@color/akun_*`.
3. **Single Signal Restraint (Gate `23`):** `accent` occupies `< 5%` of any screen (primary CTA, active nav item, focus ring, inline action links).
4. **Dark Mode Parity, Never Inversion (`dark-mode.md`):**
   - Dark surfaces step **lighter** by `+3.5% L` per elevation level (`paper` `14.0% L` -> `paper_2` `17.5% L` -> `paper_3` `21.0% L`), so grouped containers are never darker than their canvas.
   - **Zero drop shadows (`android:elevation="0dp"`) in Dark Mode:** Elevation relies solely on the lightness ladder and `1dp` `rule` hairlines.
   - `accent` chroma decreases (`0.170` -> `0.140`) and lightness increases (`54%` -> `62%`) to prevent neon glare on dark grounds, with `accent_ink` re-paired (`#04080C`) to maintain `5.60:1` contrast.
5. **Semantic Color + Text/Icon Pairing:** `status_ok`, `status_warn`, and `status_urgent` are **always** paired with explicit text (`12d left`, `Expired`, `Sync failed`) or vector icons — never color alone.

### 2.2 Locked Light & Dark Token Table (`res/values/tokens.xml` & `res/values-night/tokens.xml`)

| Token Name | Light Mode (`OKLCH` -> `sRGB Hex`) | Dark Mode (`OKLCH` -> `sRGB Hex`) | Semantic Role |
| :--- | :--- | :--- | :--- |
| `akun_paper` | `oklch(96.5% 0.006 245)` -> `#F0F4F7` | `oklch(14.0% 0.010 245)` -> `#060A0D` | Root screen canvas background |
| `akun_paper_2` | `oklch(99.0% 0.003 245)` -> `#FAFCFE` | `oklch(17.5% 0.010 245)` -> `#0D1115` | Inset grouped container & list row surface |
| `akun_paper_3` | `oklch(93.5% 0.008 245)` -> `#E5EAEF` | `oklch(21.0% 0.010 245)` -> `#15191D` | Recessed search bar, segmented well, input well |
| `akun_ink` | `oklch(20.0% 0.012 245)` -> `#12171B` | `oklch(94.0% 0.008 245)` -> `#E7ECF0` | Primary titles, headings, primary row text |
| `akun_ink_2` | `oklch(44.0% 0.010 245)` -> `#4E5358` | `oklch(74.0% 0.010 245)` -> `#A6ACB1` | Subtitles, helper text, captions, secondary metadata |
| `akun_muted` | `oklch(55.0% 0.010 245)` -> `#6D7277` | `oklch(62.0% 0.010 245)` -> `#81878C` | Input field 1dp borders, placeholders, inactive icons |
| `akun_rule` | `oklch(86.0% 0.008 245)` -> `#CDD2D6` | `oklch(28.0% 0.010 245)` -> `#25292E` | 1dp hairline dividers & grouped container stroke |
| `akun_accent` | `oklch(50.5% 0.170 245)` -> `#0068BD` | `oklch(62.0% 0.140 245)` -> `#288DD4` | Primary CTA fill, active tab, links (`< 5%` viewport) |
| `akun_accent_ink` | `oklch(98.0% 0.004 245)` -> `#F6F9FB` | `oklch(13.0% 0.012 245)` -> `#04080C` | Text/icon color inside filled `akun_accent` buttons |
| `akun_focus_ring` | `oklch(50.0% 0.190 245)` -> `#0066C6` | `oklch(67.0% 0.160 245)` -> `#1E9CF0` | Instant 2dp keyboard/D-pad/switch-access focus outline |
| `akun_status_ok` | `oklch(48.0% 0.130 152)` -> `#007136` | `oklch(68.0% 0.120 152)` -> `#59AD73` | Active healthy status, Bridge verified |
| `akun_status_warn` | `oklch(51.0% 0.155 68)` -> `#9D4F00` | `oklch(74.0% 0.130 72)` -> `#DD9C42` | Approaching expiry (7d / 3d), pending conflicts |
| `akun_status_urgent` | `oklch(51.0% 0.185 25)` -> `#B92229` | `oklch(67.0% 0.165 25)` -> `#E96560` | <= 1d / expired, error borders, destructive actions |

### 2.3 Verified WCAG 2.1 Contrast Matrix (Gate `40` & `41`)

| Foreground / Background Pair | Light Contrast | Dark Contrast | Threshold & Usage Rule |
| :--- | :--- | :--- | :--- |
| `akun_ink` on `akun_paper` | **16.31:1** | **16.70:1** | >= 4.5:1 (Screen headings, body) |
| `akun_ink` on `akun_paper_2` | **17.54:1** | **15.93:1** | >= 4.5:1 (List rows, form inputs) |
| `akun_ink` on `akun_paper_3` | **14.90:1** | **14.85:1** | >= 4.5:1 (Search well, chips) |
| `akun_ink_2` on `akun_paper_2` | **7.56:1** | **8.26:1** | >= 4.5:1 (All readable captions & helper text) |
| `akun_ink_2` on `akun_paper_3` | **6.42:1** | **7.70:1** | >= 4.5:1 (Segmented filter text) |
| `akun_muted` on `akun_paper_2` | **4.72:1** | **5.21:1** | >= 3.0:1 (Field borders, placeholders) |
| `akun_muted` on `akun_paper` | **4.39:1** | **5.47:1** | >= 3.0:1 (Field edges only; readable text uses `akun_ink_2`) |
| `akun_accent_ink` on `akun_accent` | **5.35:1** | **5.60:1** | >= 4.5:1 (Primary CTA label, Gate `41`) |
| `akun_accent` on `akun_paper` | **5.11:1** | **4.99:1** | >= 4.5:1 (Canvas links, bottom-nav active label) |
| `akun_accent` on `akun_paper_2` | **5.50:1** | **5.28:1** | >= 4.5:1 (Card/row action links) |
| `akun_accent` on `akun_paper_3` | **4.67:1** | **4.57:1** | >= 4.5:1 (Selected segmented filter / input-well links) |
| `akun_focus_ring` on `akun_paper` | **5.11:1** | **6.69:1** | >= 3.0:1 (Instant 2dp focus ring, Gate `26a`) |
| `akun_status_ok` on `akun_paper` / `_2` / `_3` | **5.56 / 5.98 / 5.08:1** | **6.58 / 6.90 / 5.96:1** | >= 4.5:1 (Verified / healthy text on all surfaces) |
| `akun_status_warn` on `akun_paper` / `_2` / `_3` | **5.35 / 5.75 / 4.88:1** | **7.67 / 8.04 / 6.95:1** | >= 4.5:1 (Expiring warning text on all surfaces) |
| `akun_status_urgent` on `akun_paper` / `_2` / `_3` | **5.71 / 6.14 / 5.22:1** | **5.59 / 5.86 / 5.07:1** | >= 4.5:1 (Urgent / error text on all surfaces) |

> **Contract Note:** Because Light `akun_muted` on `akun_paper` (`4.39:1`) and `akun_paper_3` (`4.01:1`) sits cleanly above `3:1` for UI edges/placeholders but slightly under `4.5:1` for small text, **all readable helper lines, field labels, and captions MUST use `akun_ink_2` (`>= 6.42:1`)**. `akun_muted` is reserved strictly for `1dp` input borders, placeholder hints, and inactive icon strokes.

---

## 3. Typography & Tabular Numerals (`craft.md` § 1)

1. **Font Families (2-Role Cap, Zero Bundled Font Bloat):**
   - **Primary UI & Display:** System grotesk (`android:fontFamily="sans-serif"` / `"sans-serif-medium"`). Allowed under `flow.md` § App screens and saves ~400–600 KB APK size.
   - **Strict Monospace Outlier (Gate `64`):** `android:fontFamily="monospace"` used **exclusively** for passwords, TOTP codes, ICCID/EID identifiers, VPN endpoints/configs, pairing codes, and JSON-RPC payloads. Never applied to labels, headings, or navigation.
2. **Weights (At Most 2 Weights):** Regular (`400`, `sans-serif`) and Medium/Semibold (`500`/`600`, `sans-serif-medium`) in Light Mode; in Dark Mode, avoid heavy bold weights on large lists to counter optical halation (`dark-mode.md`).
3. **iOS-Aligned Dynamic Type Scale (`typography.md › Ensuring legibility`, `typography.md › Specifications › Large (default)`):**
   - Elevates body copy to Apple's `17sp` mobile legibility default (`accessibility.md › Vision`) while preserving clean Android `sp` system font scaling (Dynamic Type equivalent per `cross-platform.md`).

| Role Token | Size (`sp`) | Line Height (`sp`) | Weight | Apple HIG Style Mapping | Usage |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `text_large_title` | `32sp` | `38sp` | Bold (`700`) / Medium (`500` dark) | Large Title | Resting top-level screen titles (`Vault`, `Expiring`, `Bridge`, `Settings`), collapsing to `17sp` Semibold inline toolbar title on scroll |
| `text_screen_title` | `22sp` | `28sp` | Medium (`500`) | Title 2 | Sheet titles, Lock screen wordmark |
| `text_section_head` | `17sp` | `22sp` | Medium (`500`) | Headline | Grouped section headers (`Linked records`, `Security`), inline scrolled toolbar title — sentence case |
| `text_body` | `17sp` | `22sp` | Regular (`400`) | Body | Primary list row titles, notes body, settings rows (`accessibility.md › Vision`: 17pt mobile default) |
| `text_input` | `17sp` | `22sp` | Regular (`400`) | Body | `EditText` inputs (`>= 16sp` prevents cramp/zoom) |
| `text_subhead` | `15sp` | `20sp` | Regular (`400`) | Subhead | Secondary values, linked account previews |
| `text_meta` | `13sp` | `18sp` | Regular (`400`) | Footnote | Subtitles, field labels, helper/error text, chips (`>= 11sp` floor) |
| `text_tab_label` | `12sp` | `15sp` | Medium (`500`) | Caption 1 | Single-word bottom tab labels (`maxLines = 1`) |

4. **Mandatory Typography & Dynamic Type Adaptation Rules:**
   - **Tabular Numerals (Finish `F6`):** `android:fontFeatureSettings="tnum"` is **mandatory** on all `days_remaining` countdowns (`12d left`), ISO dates (`2026-12-31`), record counts, timestamps, and port numbers (`18492`).
   - **Middle Truncation (`lists-and-tables.md › Content`):** Long emails, E.164 phone numbers, and ICCIDs use `android:ellipsize="middle"` in single-line previews so both the prefix and domain/last digits remain recognizable.
   - **Large-Font Stacked Fallback (`typography.md › Supporting Dynamic Type`, `layout.md › Adaptability`):** When `resources.configuration.fontScale >= 1.3f`, horizontal row pairs (title + right-aligned `days_remaining` or phone number) switch cleanly to a vertical stacked layout so neither clips.
   - **Banned:** `android:textAllCaps="true"` (Gate `67`), `android:letterSpacing > 0.03` on labels/headers/chips, eyebrow labels above headings (Gate `54`), single italic words inside roman headings (Gate `38i`), light/thin weights for small text (`typography.md › Ensuring legibility`).

---

## 4. Surface Ladder, Geometry, Motion & States

### 4.1 Surface Ladder & Spacing Scale (`craft.md` § 3)
- **Spacing Tokens:** `space_3xs = 2dp`, `space_2xs = 4dp`, `space_xs = 8dp`, `space_sm = 12dp`, `space_md = 16dp`, `space_lg = 24dp`, `space_xl = 40dp`. Zero arbitrary spacing literals in XML (Gate `24a`).
- **One Containment Layer Only (Gate `4` + `lists-and-tables.md › Style`):** Screens render `akun_paper` canvas holding iOS-style inset grouped containers (`akun_paper_2`, `14dp` concentric corner radius matching `tokens.md`, `1dp` `akun_rule` border, `0dp` elevation). **Never nest a card inside a card.** Rows inside a grouped container are separated by `1dp` inset `akun_rule` hairlines (`16dp` start margin) and navigable rows carry a subtle `16dp` trailing disclosure chevron (`lists-and-tables.md › Mobile`).
- **Two-Layer Functional Chrome (`liquid-glass.md › The two layers` & `Cross-platform translation`):** Content rows and grouped containers remain strictly opaque (`akun_paper_2`, zero blur/glass on content). Top toolbar and bottom tab bar form the functional layer (`akun_paper_2` opaque/lightly elevated chrome with `1dp` scroll-edge `akun_rule` hairline, honoring Android's performance/battery rule in `liquid-glass.md` instead of expensive cross-version Android backdrop blur).
- **System Appearance Parity (`dark-mode.md › Best practices`):** AKUN follows Android's systemwide Light/Dark setting automatically (`values/` and `values-night/`) with **no app-specific theme switcher**; elevated modal sheets in Dark Mode step one tonal notch lighter (`akun_paper_3`, `21% L`) above base `akun_paper` (`14% L`) and `akun_paper_2` (`17.5% L`) (`dark-mode.md › Mobile`).
- **Tactile Haptics (`playing-haptics.md › Best practices` & `Phone (iOS)`):** Discrete, optional, system-respecting haptics (`View.performHapticFeedback` only when device haptics are enabled):
  - **Selection (`CLOCK_TICK`):** tab switches, segmented filter chips, duration preset chips.
  - **Impact (`CONTEXT_CLICK`):** copy secret, reveal toggle, swipe-action threshold.
  - **Outcome (`CONFIRM` / `REJECT` on API 30+, fallback `VIRTUAL_KEY`):** vault unlocked, record saved, invalid passphrase.
- **Sheet Modality & Anatomy (`sheets.md › Anatomy` & `Mobile (iOS, iPadOS)`):** Only **one** sheet onscreen at a time; top `36dp x 5dp` grabber pill (with TalkBack action); leading **`Cancel`** + trailing prominent **`Save`/`Done`** (never `Cancel` + `Back` + `Done` simultaneously); swipe-down to dismiss (with discard prompt if dirty); medium detent (~55%) for focused quick sheets (Pair PC, Linked Account Picker) and full-height sheet for multi-field editors.
- **Tab Bar Discipline (`tab-bars.md › Best practices`):** 4 single-word tabs (`Vault`, `Expiring`, `Bridge`, `Settings`), never disabled/hidden while unlocked, **filled** vector icons for selected tab vs outlined for unselected, red pill badge (`akun_status_urgent` + `akun_accent_ink`) reserved strictly for urgent/expired counts on `Expiring` and pending conflicts on `Bridge`. Preserves scroll/filter state per tab.
- **TalkBack-Safe Undo (`accessibility.md › Cognitive`):** Custom `UndoBarView` auto-dismisses after `8s` during normal touch use, pauses auto-dismiss while TalkBack/touch exploration is active (`AccessibilityManager.isTouchExplorationEnabled`), and always exposes an explicit `Dismiss` button alongside `Undo`.
- **Control Heights & Hit Targets (Gate `39b`):**
  - Inline buttons, segmented filter chips, copy chips, and row action pills have a compact **`36dp–40dp` visual height** while enforcing a **`>= 48dp` x `48dp` touch target** via `TouchDelegate` expansion or outer invisible hit padding.
  - Primary full-width CTAs (`Unlock`, `Save`, `Renew`) are **`48dp`** tall (one filled primary CTA per screen, Finish `F4`).
  - Inputs share the exact `44dp–48dp` height of adjacent action buttons (`39a`) with a constant `1dp` `akun_muted` border (never changing `border-width` on focus or error).
  - Every input reserves `android:minLines="1"` / `minHeight="18dp"` on its `13sp` helper/error slot below the field so validation errors never shift layout (Finish `F14`).

### 4.2 Motion & Reduced-Motion Contract (`craft.md` § 5, Gates `10a`, `15`, `27`)
- **Allowed Properties Only:** `translationY`, `alpha`, `scaleX`/`scaleY` via `androidx.dynamicanimation.animation.SpringAnimation` (`stiffness = 450f`, `dampingRatio = 0.88f` — zero bounce/overshoot on UI state, Gate `12`) or `ViewPropertyAnimator` (`120ms` micro / `220ms` short).
- **Banned Animations (Gate `10a`):** Never animate `LayoutParams.width`, `height`, `margin`, `padding`, or `top`/`left`. Never use `LayoutTransition` bounds morphing.
- **Instant Focus Ring (Gate `15`):** `2dp` `akun_focus_ring` inset/outer stroke renders in `0ms` on keyboard/D-pad/switch focus.
- **Reduced Motion (Gate `27`):** Check `ValueAnimator.areAnimatorsEnabled()` (which honors Android OS "Remove animations" / `TRANSITION_ANIMATION_SCALE == 0`). When `false`, snap `alpha`/`translationY` immediately to final state.

### 4.3 8 Interactive Control States & 4 Data-Region States (`interaction-and-states.md`)

Every interactive control explicitly implements all **8 states**:

| State | Visual & Behavior Contract |
| :--- | :--- |
| **Default** | Base token fill (`akun_accent` for primary, `akun_paper_2` + `1dp` `akun_rule` for secondary), constant `1dp` `akun_muted` border on inputs. |
| **Hover / Pointer** | Single signal on Chromebook/mouse pointer (`StateListDrawable` `state_hovered`): step surface to `akun_paper_3` (no scale bounce). |
| **Focus** | Instant `2dp` `akun_focus_ring` (`state_focused`), `>= 3:1` contrast, `0ms` duration. |
| **Pressed** | `state_pressed`: `1dp` `translationY` drop (`120ms`) or single tonal step darker (`akun_paper_3`), no loud Material ripple wash. |
| **Disabled** | Three channels together (`39a`): `alpha = 0.55f`, `isEnabled = false`, `isClickable = false`, plus inline reason text if near primary attention. |
| **Loading** | Inline `16dp` deterministic/circular progress beside or replacing button text while preserving exact button width; input stays non-jumping. |
| **Error** | `1dp` `akun_status_urgent` border + inline `13sp` `akun_status_urgent` message in reserved `1lh` slot (`accessibilityLiveRegion="polite"`). |
| **Success** | Shown **only** after `akun-ffi` returns `{ "ok": true }` (Gate `70`): e.g., Copy button label switches quietly to `Copied` for `2s` without a celebratory toast (Gate `16`). |

Every data-loaded region renders all **4 states**:

1. **Loading:** Skeleton rows matching the exact grouped row geometry (`akun_paper_3` static/subtle `alpha` pulse, stopped if `areAnimatorsEnabled() == false`).
2. **Empty:** Plain sentence naming what is empty, why it matters, and 1 primary action (e.g., *"No saved records yet. Add a credential, note, eSIM, or VPN plan to encrypt it locally."* + `Add record` button). Never bare *"No results"*.
3. **Error:** Plain explanation of what broke, why if known, and 1 recovery action — zero *"Oops"*, zero exclamation marks (e.g., *"Could not read vault file. The header check failed. Restore a backup or wipe and recreate."*).
4. **Full:** Live grouped ledger / queue / sheet.

### 4.4 Copy Hygiene Rules (Gates `19`, `30a`, `63`)
- **Zero middle-dot meta chains (`A · B · C`):** Place metadata on separate clean lines, right-aligned trailing columns, or plain comma separation (Gate `63`).
- **Zero glued arrows (`Unlock ->`, `View ->`):** Buttons use plain verbs (`Unlock`, `Save`, `Open credential`).
- **Zero decorative status dots:** Use crisp `16dp` 1.5dp-stroke `VectorDrawable` icons or text status pills (`Expired`, `3d left`).
- **Zero emojis as icons (Gate `30a`):** Only uniform `1.5dp` stroke `VectorDrawable`s.
- **Zero em/en dashes (`—`, `–`) in UI copy (Gate `19`):** Use commas, colons, or parentheses.
- **Undo over Confirm:** Archiving/deleting a record runs immediately via `nativeDeleteRecord(..., hardDelete = false)` and shows an `8s` in-layout custom `UndoBarView` (`akun_paper_2` + `1dp` `akun_rule` border + `48dp` `Undo` button, zero Material `Snackbar`); wiping the entire vault requires typing `WIPE` in a confirmation dialog.

---

## 5. Seven Core Screen Flows & Wireframes

All screens sit inside `MainActivity` (`FLAG_SECURE` enabled by default). Bottom navigation (`Vault`, `Expiring`, `Bridge`, `Settings`) appears only while unlocked on top-level tabs (`48dp` item height, single line labels, `maxLines = 1`, Gate `49a`).

### Screen 1: Lock / Biometric Unlock Screen
- **Purpose:** Cold-start entry (`<= 250 ms`), passphrase or `BiometricPrompt` unlock, optional first-run Vault Creation state.
- **Layout:**
  - Top left: `AKUN` wordmark (`24sp` Medium, `akun_ink`) + subtitle *"Local encrypted vault"* (`13sp`, `akun_ink_2`).
  - Optional contextual banner (only when `pending_sealed_count > 0` or `KeyPermanentlyInvalidatedException` occurred): grouped `akun_paper_2` well stating *"2 PC updates queued for unlock"* or *"Biometrics changed on this device. Enter your master passphrase to unlock and re-enable."*
  - Input group: Visible label *"Master passphrase"* above `48dp` input (`1dp` `akun_muted` border, `16sp`, `inputType="textPassword"`, `48dp` show/hide vector button, `18dp` reserved error slot below).
  - Primary CTA (`48dp` filled `akun_accent`): `Unlock` (or `Create vault` on first run, with a second confirm field).
  - Secondary CTA (`44dp` outlined `akun_rule`, rendered only if `bio_key_wrap.bin` exists AND `BiometricManager.canAuthenticate(BIOMETRIC_STRONG) == BIOMETRIC_SUCCESS`): `Use biometrics` (`BiometricPrompt.CryptoObject` with `PromptInfo.setNegativeButtonText("Use passphrase")`).

```text
+------------------------------------------+
|  AKUN                                    |
|  Local encrypted vault                   |
|                                          |
|  +------------------------------------+  |
|  | 2 PC updates queued for unlock     |  |
|  +------------------------------------+  |
|                                          |
|  Master passphrase                       |
|  +------------------------------------+  |
|  | ••••••••••••••               [Eye] |  |
|  +------------------------------------+  |
|  (1lh reserved error line)               |
|                                          |
|  [              Unlock                ]  |
|  [          Use biometrics            ]  |
+------------------------------------------+
```

### Screen 2: Vault Home / Ledger Index (Signature Screen)
- **Purpose:** Immediate access to all records + live expiry alerts without dashboard card clutter.
- **Layout:**
  - Top bar: `Vault` (`24sp` Medium) + compact `36dp` (`48dp` hit target) `Lock` action + primary `Add` button (`36dp` visual / `48dp` hit target).
  - Search well (`akun_paper_3`, `44dp` height): *"Search emails, numbers, providers"* + clear `48dp` target.
  - Horizontal scrollable filter chips (`All`, `Credentials`, `eSIM`, `VPN`, `Notes` — sentence case, `maxLines = 1`, `36dp` visual / `48dp` hit target).
  - **Expiring Soon Strip** (rendered **only** when `expiring_count > 0` — never zero-padded or invented): `akun_paper_2` grouped well with `status_warn` / `status_urgent` left accent icon + *"Ghost VPN expires in 3d"* + right-aligned `Review` action.
  - **Grouped Ledger List (`RecyclerView` inside `akun_paper_2` rounded group):**
    - Example `eSIM` row: Line 1 `by.U` (title) + `+62 851-0000-1234` (`tnum`, right-aligned or Line 2); Line 2 `Linked: user@gmail.com` (`13sp`, `akun_ink_2`).
    - Example `VPN` row: Line 1 `Ghost VPN` + `12d left` (`tnum`, `status_warn` or `ink_2`); Line 2 `Linked: user@gmail.com` (`13sp`, `akun_ink_2`).
    - Example `Credential` row: Line 1 `Gmail`; Line 2 `user@gmail.com`.
  - **4 States:** Skeleton list (`Loading`), plain message + `Add record` (`Empty`), corrupt/query error + `Retry` (`Error`), populated ledger (`Full`).

```text
+------------------------------------------+
|  Vault                  [Lock]   [+ Add] |
|  +------------------------------------+  |
|  | Search emails, numbers, providers  |  |
|  +------------------------------------+  |
|  [All] [Credentials] [eSIM] [VPN] [Notes]|
|                                          |
|  +------------------------------------+  |
|  | [!] Ghost VPN expires in 3d Review |  |
|  +------------------------------------+  |
|                                          |
|  +------------------------------------+  |
|  | by.U               +62 851...1234  |  |
|  | Linked: user@gmail.com             |  |
|  |------------------------------------|  |
|  | Ghost VPN                 12d left |  |
|  | Linked: user@gmail.com             |  |
|  |------------------------------------|  |
|  | Gmail                              |  |
|  | user@gmail.com                     |  |
|  +------------------------------------+  |
|------------------------------------------|
|  Vault   |  Expiring  | Bridge | Settings|
+------------------------------------------+
```

### Screen 3: Record Detail & Inline Editor
- **Purpose:** View masked credentials/notes/links, perform safe `SecretBuffer` reveal/copy, edit inline, or archive with Undo.
- **Secret & Copy Contract:**
  - `password_secret`, `totp_secret`, and `config_secret` arrive masked (`null`) from `nativeGetRecordDetail`.
  - Tapping `Reveal` invokes `nativeRevealSecret` -> loads `SecretBuffer` into monospace `TextView` -> auto-clears on `onStop` / back navigation / lock.
  - Tapping `Copy` sets `EXTRA_IS_SENSITIVE = true`, records SHA-256 in `ClipboardGuard`, closes `SecretBuffer`, and updates the button label quietly from `Copy` to `Copied` for `2s` (no toast, Gate `16`).
- **Linked Records Section:**
  - If viewing `by.U` eSIM: shows grouped row `Linked account` -> `user@gmail.com` (tappable to navigate directly to the Gmail Credential detail).
  - If viewing `Gmail` Credential: shows `Linked services` listing `by.U (+62 851...)` and `Ghost VPN (12d left)` with one-tap navigation.
- **Inline Editing & Undo Delete:** `Edit` toggles inputs in-place (preserving constant `1dp` borders). `Archive` triggers `nativeDeleteRecord(..., hardDelete = false)` and displays the `8s` custom `UndoBarView` (`Undo` action).

### Screen 4: Linked eSIM & VPN/Proxy Management Views
- **Purpose:** Structured creation/editing flows for relational `eSIM` (`by.U` -> Gmail) and `VPN/Proxy` (`Ghost VPN` -> Account + duration/expiry) records.
- **eSIM Form Fields:**
  - Carrier (`by.U`), Phone number E.164 (`+62851...`, `tnum`), ICCID / EID (optional, `monospace`), Plan name, **Linked account picker** (inline bottom sheet searching existing `credential` records or creating a password-nullable stub `user@gmail.com`), Activation date, Expiry date (optional), Reminder lead-time override.
- **VPN/Proxy Form Fields:**
  - Provider (`Ghost VPN`), Protocol (`WireGuard`, `SOCKS5`, `HTTPS`, `OpenVPN`), Endpoint host (`monospace`), **Linked account picker** (`user@gmail.com`), Start date (`tnum`), Duration preset chips (`1 month`, `3 months`, `6 months`, `1 year`, `Custom date`), Computed expiry preview (`tnum`, e.g., `Expires 2027-01-19`), Config / key secret (`monospace`, masked), Auto-renew switch, Reminder lead-time override.

### Screen 5: Expiry Timeline / Queue Screen
- **Purpose:** Dedicated urgency queue for all tracked subscriptions, eSIMs, and VPN/Proxy plans.
- **Layout & Actions:**
  - Contextual `POST_NOTIFICATIONS` permission warning banner (only if denied on API 33+, with `Open settings` button).
  - Grouped urgency sections (sentence case headers: `Expired`, `Today`, `Within 7 days`, `Within 30 days`, `Later`).
  - Each row shows provider/carrier title, linked account subtitle on Line 2, right-aligned `tnum` badge (`-2d`, `Today`, `3d left`, `12d left`), and a responsive 2-row wrapping action strip (`Renew` primary `36dp` visual / `48dp` hit-target pill on row 1 alongside `Snooze` / `Dismiss` or an `Actions` overflow menu wrapping cleanly onto row 2 at `320dp` width and `fontScale = 1.3f` with `maxLines = 1` per button label and zero clipping).
  - `Renew` extends expiry by plan duration or custom date; `Snooze` (`24h` / `3d` picker); `Dismiss` suppresses the current expiry cycle.
  - Empty state: *"No tracked expiries yet. Add a VPN plan, proxy, or eSIM expiry date to get local reminders."* + `Add subscription`.

### Screen 6: PC / AI Bridge Status & Conflict Approval Sheet
- **Purpose:** Local USB/ADB bridge control, pairing, short-lived `Allow Secret Read` gating, and field-level conflict resolution.
- **Layout:**
  - **Bridge Status Well:** Current state (`Off`, `Listening on ADB`, `Paired session active` — paired with vector icon, never status dot alone) + toggle switch starting/stopping `AkunBridgeService` (`dataSync` FGS). Includes ADB command hint in `monospace`: `adb forward tcp:18492 localabstract:akun_bridge_v1`.
  - **Secret Access Gate:** `Allow secret read` toggle (default `OFF`). When enabled, displays live `tnum` countdown (`Active for 04:59`, auto-reverts to `OFF` at `00:00` or vault lock).
  - **Paired PC Clients:** List from `bridge_peers.bin` with label, paired date (`tnum`), and `Revoke` (`48dp` touch target) + `Pair PC` button (displays one-time pairing payload in `monospace`).
  - **Conflict Approval Queue:** Shown when `pending_conflicts > 0`. Each conflict card (single container, no nested cards) shows record title, field name, `Local` value vs `Incoming (PC)` value side-by-side or stacked, and explicit choices: `Keep local`, `Accept incoming`, or `Merge`.

### Screen 7: Settings Screen
- **Purpose:** Security, reminder, backup, and destructive lifecycle controls in clean iOS-style grouped inset sections.
- **Sections (Sentence-case headers, zero tracked caps):**
  1. **Security:** Auto-lock timeout (`Immediate`, `30s`, `2m`, `5m`), Biometric unlock toggle & enrollment status, `FLAG_SECURE` screen protection toggle (default `ON`), Clipboard auto-clear duration (`15s`, `30s`, `60s`, `Off`).
  2. **Reminders:** Default lead times (`30, 7, 3, 1, 0 days`, `tnum`), Lockscreen privacy mode toggle (default `ON` — hides provider/email on lockscreen), Notification permission status shortcut.
  3. **Vault & Backup:** Export encrypted `vault.akun` (Android SAF document picker), Change master passphrase (calls `nativeChangePassphrase`, preserving biometric DEK wrap), Wipe vault (red text action requiring typed confirmation `WIPE`).

---

## 6. Android-Native Anti-Slop Design Gate Checklist

> **Tooling Verification Note:** Hallmark's web linter (`scripts/sloplint.mjs`) parses HTML/CSS/JSX only and **cannot** parse Android XML layouts or Kotlin views. During `M4` and `M6`, AKUN enforces every applicable Hallmark v2.0.0 Floor and App-Screen gate using **Android Lint**, a **Gradle XML/Kotlin static gate task**, **Robolectric layout/contrast tests**, and **Espresso accessibility/hit-target checks** (`05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md`).

| Gate ID | Tier | Hallmark Rule Adapted to Android Native Views | Android Automated Verification Method |
| :--- | :--- | :--- | :--- |
| **`2a`** | Floor | Zero purple-blue, purple-pink, or cyan-on-dark gradients anywhere (`shape/gradient`). | Static XML check rejecting `<gradient>` with banned hue ranges; single `akun_accent` only. |
| **`4`** | Floor | One containment layer only: never nest a bordered/tinted card inside another card. | Static XML hierarchy check + Robolectric view-tree walk verifying max 1 `paper_2` container depth. |
| **`7a`/`7b`** | Floor | Zero `#000000`, `#FFFFFF`, `#000`, or `#FFF` in tokens, layouts, or Kotlin code. | Gradle static check scanning `res/**/*.xml` and `src/**/*.kt` for pure black/white hex literals. |
| **`10a`** | Floor | Never animate layout bounds (`width`, `height`, `margin`, `padding`, `LayoutTransition`). Only `translationY`, `alpha`, `scale`. | Kotlin AST/detekt/grep check banning `LayoutTransition` and `ValueAnimator` modifying `LayoutParams`. |
| **`15`/`26a`** | Floor | Every interactive element has an instant (`0ms`) `>= 3:1` focus ring (`akun_focus_ring`). | Focus-state drawable audit + Espresso keyboard/D-pad traversal test verifying `state_focused` ring. |
| **`16`** | Reflex | Zero celebratory toasts for visible actions (e.g., Copy shows quiet inline `Copied`, not a Toast). | Lint/detekt check restricting `Toast.makeText` across `ui/` packages. |
| **`19`** | Floor | Zero hype buzzwords (*seamless, robust, empower, unleash, supercharge, streamline, next-gen, world-class, effortless*), zero `Oops`, zero `!` in errors, zero em/en dashes (`—`, `–`) in `strings.xml` (literal vault verb `Unlock` is permitted). | Gradle static check parsing `strings.xml` against banned hype/punctuation regex (excluding literal `Unlock`). |
| **`23`** | Reflex | `akun_accent` covers `< 5%` of rendered viewport area. | Robolectric pixel-histogram test on all 7 screens (light + dark) asserting accent pixel ratio `< 5%`. |
| **`24a`** | Floor | Zero raw `dp` spacing literals on margins/paddings where `@dimen/space_*` tokens exist. | Android Lint / custom XML check asserting `@dimen/space_` usage in layout attributes. |
| **`26b`** | Reflex | All interactive controls implement all 8 states (`default`, `hover`, `focus`, `pressed`, `disabled`, `loading`, `error`, `success`). | Robolectric component state matrix test driving `isEnabled`, `isFocused`, `isPressed`, `isHovered`, error/loading/success flags. |
| **`27`** | Floor | Every `SpringAnimation`/`ViewPropertyAnimator` checks `ValueAnimator.areAnimatorsEnabled()` and collapses cleanly under reduced motion. | Robolectric test with `animatorDurationScale = 0f` verifying instant end-state visibility. |
| **`30a`** | Floor | Zero emojis standing in for UI icons; uniform `1.5dp` stroke `VectorDrawable`s only. | Static check rejecting Unicode emoji ranges in `strings.xml` and layout text attributes. |
| **`33`** | Floor | All interactive `ImageButton`/`ImageView` icons have `contentDescription`; decorative icons set `importantForAccessibility="no"`. | Android Lint `ContentDescription` rule (set to `error` severity) + Espresso `AccessibilityChecks`. |
| **`34`** | Floor | Zero horizontal overflow or clipped views at `320dp–360dp` width and `fontScale = 1.3f`. | Robolectric/Espresso screenshot + bounds check at `320dp` width and `fontScale = 1.3f`. |
| **`38i`** | Floor | Zero single italic words inside a roman heading. | Static check rejecting `<i>` or partial italic `Spannable` in heading resources. |
| **`39a`** | Floor | Constant `1dp` input border across states; input height matches adjacent button (`44–48dp`); disabled uses `0.55` alpha + `isEnabled=false` + reason. | XML style audit + Espresso state check confirming unchanged `padding`/stroke width on error & focus. |
| **`39b`** | Reflex | App controls `36–40dp` visual height paired with `>= 48dp` x `48dp` touch target (`TouchDelegate` or outer hit padding). | Espresso `AccessibilityChecks` (`TouchTargetSizeCheck` enforced at `48dp` minimum). |
| **`40`/`41`** | Floor | Text contrast `>= 4.5:1`, icons/borders/focus rings `>= 3.0:1`, `akun_accent_ink` paired on `akun_accent`. | Unit test computing exact WCAG contrast for every pair in `values/tokens.xml` & `values-night/tokens.xml`. |
| **`46a`** | Floor | Zero invented metrics, zero placeholder counts, Expiry Strip hidden when count is `0`. | Robolectric UI test on empty vault verifying zero fabricated stat rows or badges. |
| **`48`** | Floor | Zero raw hex colors or raw `fontFamily` strings outside `tokens.xml`. | Gradle static XML check verifying `@color/akun_*` and `@style/` token indirection. |
| **`49a`** | Floor | Button labels, chips, and bottom-nav labels never wrap (`maxLines = 1`). | Robolectric layout check at `320dp` + `fontScale = 1.3f` asserting `lineCount <= 1` on buttons/tabs. |
| **`50`** | Floor | Long emails, ICCIDs, and URLs wrap cleanly or ellipsize inside container (`LinearLayout` with `layout_width="0dp"` and `layout_weight="1"`). | Robolectric stress test with 120-char email + 22-digit ICCID confirming no parent overflow (zero `ConstraintLayout` needed). |
| **`54`** | Floor | Zero inert eyebrow labels above headings. | UI review & XML check verifying section headers open cleanly without pre-heading tag strips. |
| **`63`** | Floor | Zero multi-dot `A · B · C` chains, zero glued arrows (`->` / `→`), zero decorative status dots. | Gradle static check scanning `strings.xml` and Kotlin UI formatters for `·.*·`, `→`, `->` in button text. |
| **`64`** | Floor | `monospace` used **strictly** for secrets, TOTP, ICCIDs, endpoints, pairing codes, and RPC logs. | XML audit rejecting `fontFamily="monospace"` on labels, titles, headers, or nav controls. |
| **`67`** | Floor | Zero `android:textAllCaps="true"` and zero `letterSpacing > 0.03` on labels, headers, chips, or nav items. | Android Lint / Gradle XML check failing build on any `textAllCaps="true"` or tracked caps. |
| **`70`** | Floor | Zero fake success UI before `akun-ffi` returns `{ "ok": true }`. | ViewModel unit tests verifying `Copied` / `Saved` / `Unlocked` states emit solely after `Result.Ok`. |
| **`73`** | Floor | No text occluded behind bottom navigation, floating controls, or IME soft keyboard (`adjustResize` + `WindowInsets` padding). | Espresso test with open IME verifying active input & error helper line remain fully visible. |
| **`F4`** | Finish | At most one filled `akun_accent` primary CTA per screen/sheet. | View-hierarchy assertion checking filled-primary button count `<= 1` per screen. |
| **`F6`** | Finish | `fontFeatureSettings="tnum"` on all expiry days remaining, dates, counts, and ports. | Static XML check verifying `tnum` on all numeric/date display `TextView` styles. |
| **`F14`** | Finish | Helper/error slot below every input reserves `minHeight` (`18dp` / `1lh`) so error text causes zero layout jump. | Robolectric test comparing `Y` coordinates of sibling views before and after validation error. |
| **`HIG-A11Y`** | Apple HIG Critical | Body default `17sp`, minimum `11sp`, no thin/light weights on small text, stacked layout fallback at `fontScale >= 1.3f`, middle ellipsis on long emails/ICCIDs (`accessibility.md › Vision`, `typography.md`, `lists-and-tables.md`). | Robolectric `fontScale = 1.3f` / `1.5f` layout check + `styles.xml` size/weight check. |
| **`HIG-NAV`** | Apple HIG High | 4 single-word tabs (never hidden/disabled unlocked), filled active icons, badges strictly on urgent/conflicts; sheets show 1-at-a-time with grabber + leading `Cancel` / trailing `Save` + swipe-down dismiss (`tab-bars.md`, `sheets.md`). | Instrumentation tab-state & sheet anatomy check. |
| **`HIG-CHROME`** | Apple HIG High | Zero glass/blur in content layer, opaque/clean functional bar with scroll-edge rule, zero app-specific dark-mode toggle (`liquid-glass.md`, `dark-mode.md`). | XML drawable audit + Settings screen assertion confirming no redundant theme switcher. |
| **`HIG-INTERACT`** | Apple HIG Medium | Never prepopulate password fields (`entering-data.md`), provide onscreen button alternatives for swipe actions (`accessibility.md › Mobility`), TalkBack pauses `UndoBarView` auto-dismiss (`accessibility.md › Cognitive`), restrained system haptics (`playing-haptics.md`). | Unit/Robolectric checks on Lock/Editor/UndoBar/Haptics helpers. |
