# HML Agent — Stage 30: True Mobile Partner

Stage 30 builds additively on Stage 29 (preserving all UI, glass composer/header, login, Google Drive cloud backup, alarms, auto-update, and full-match autonomy) to make HML Agent a capable, general mobile partner.

## Multi-SIM & Direct Number Calling (`SimCallHelper`)
- Parses natural SIM/carrier requests in English and Banglish (`"call Mummy via SIM 1"`, `"call Abbu on SIM 2"`, `"dial 017... using Robi"`, `"Mummy ke SIM 1 diye call koro"`).
- Resolves both saved contacts (including relationship aliases in `ContactResolver`) and raw phone numbers.
- Selects the matching `PhoneAccountHandle` via `SubscriptionManager` + `TelecomManager.callCapablePhoneAccounts` (`READ_PHONE_STATE` added to manifest & runtime permissions).
- Includes `SimChooserApprover` in `HmlAccessibilityService` to auto-select the requested SIM if an OEM dialer still displays a SIM picker dialog.
- Scheduled calls (`"call Mummy via SIM 1 at 5pm"`) also preserve SIM selection.

## Creative Social Messaging & Instagram DM (`CreativeMessageComposer`, `QuickSkills`)
- Recognizes generative/creative messaging goals without literal message text (e.g., `"wish Donald Trump His birthday in Instagram"`, `"congratulate Rafiq on WhatsApp"`).
- Composes a warm, ready-to-send message via `/chat` (with an offline fallback template) before automating the target app.
- Upgraded `MessageSkill` with a two-path Instagram DM engine:
  1. Direct/Messages Inbox search for existing threads.
  2. Explore Search -> Accounts -> Profile -> Message button for public figures / new contacts, with honest reporting if the account restricts incoming DMs.
- WhatsApp fast-path opens resolved phone contacts directly via `api.whatsapp.com/send` before clicking Send.

## Full-Match Chess & Expanded Partner Control (`HmlAccessibilityService`, `AutonomousTaskRunner`, `OverlayBubble`)
- `ChessSkill` scans all installed launchable chess apps (not just 3 hardcoded packages) and preserves active games (`freshStart = false`).
- `AutonomousTaskRunner` supports `tap_sequence` / multi-point `tap_point` (`"x1,y1 -> x2,y2"`), `long_press`, `drag`, `scroll_left`, `scroll_right`, `home`, `recents`, `notifications`, `quick_settings`, `open_url`, and `call`.
- `HmlAccessibilityService.describeCurrentScreen()` now reports interactive controls with normalized `@(x,y)` coordinates, switch/check states, focus state, resource IDs for unlabeled icon buttons, and visible `[text]` elements.
- `captureScreenshotBase64()` scales frames to <= 1024px and recycles bitmaps to stay fast and memory-safe across 280-step matches.
- `OverlayBubble` adds a live `✕` Stop control on the floating pill and renders high-risk action confirmations (`delete`, `pay`, `buy`, `uninstall`, `resign`, etc.) directly over the active app when overlay permission is granted, while executing user-commanded sends/calls directly without blocking.

## Everyday Device Partner Shortcuts (`DeviceCommandHandler`, `ScheduledActionHandler`)
- Added volume/ringer/media controls (`mute`, `vibrate`, `unmute`, `volume up/down`, `max volume`, `pause/resume/next/previous music`), Settings panel shortcuts (`wifi/bluetooth/display/sound/battery/location/accessibility settings`), direct `mailto:` composer, and relative scheduling (`"in 5 minutes"`, `"set a timer for 10 mins"`).
