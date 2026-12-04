# HML Agent — Stage 28: Transcend Muse

**Goal:** Push the agent’s real-world power past open-source Muse-class agents and closer to the capability ceiling of a phone-resident agent in 2026.

Muse-style agents win on local-first multi-provider flexibility and deep system access (Shizuku/Root/Termux).  
HML’s advantage is a tightly engineered, safety-bounded, verification-first autonomy loop plus a growing library of deterministic, screen-verified QuickSkills that do not rely on the LLM guessing every tap. Stage 28 doubles down on that advantage while closing the biggest remaining gaps.

## Core power upgrades

### 1. Autonomy ceiling raised
- `maxSteps` → 30 (was 15)
- `maxMissionMs` → 5 minutes (was 2)
- `maxConsecutiveFailures` → 5, `maxRecoveryPasses` → 4
- Richer planner payload: current package name, focused element, battery %, charging, network type, free storage, local time, installed high-value apps
- Local completion heuristics for common goals so the runner can stop earlier when success is obvious from the UI tree

### 2. QuickSkills library expansion (deterministic > LLM guessing)
New verified skills (in addition to existing messaging + YouTube):
- Open Google Maps / Apple Maps / Waze and search a place or “directions to X”
- Set a system alarm or reminder (Clock / Google Clock)
- Call a contact by name (Contacts + dialer)
- Open Spotify / YouTube Music / Apple Music and play a track/artist/playlist
- Open Chrome/Browser and search or navigate to a URL
- Open Camera and take a photo (or switch to video)
- Toggle flashlight, volume, Do Not Disturb (where accessibility allows)
- Open specific Settings pages (Wi-Fi, Bluetooth, Battery, Apps)
- Create a Calendar event (best-effort)

Every skill still verifies outcomes from the real accessibility tree / screenshot path and falls back to the adaptive planner only when the deterministic path fails cleanly.

### 3. Device command surface
More local, zero-latency commands handled entirely on-device (no server round-trip):
- “call NAME”, “open maps to PLACE”, “set alarm for TIME”, “turn on/off flashlight”, “volume up/down”, “take a photo”, “open settings Wi-Fi”, etc.

### 4. Memory & proactivity
- MemoryStore raised to 80 items; supports light tagging (person, place, preference)
- Automatic extraction of “remember this” statements is more aggressive
- Scheduled / proactive tasks can now re-engage unfinished missions with a short context summary

### 5. Backend flexibility (power-user)
- User can override the default Render server URL (stored in SharedPreferences)
- Optional OpenAI-compatible endpoint support for users who want to point HML at their own stronger model stack while keeping the same client protocol
- Fallback path when the remote planner is unreachable: run any matching QuickSkill or report honest offline status

### 6. Observation quality
- `describeCurrentScreen()` includes package, activity (if available), focused node, clickable text density, and a short “prominent labels” summary
- Screenshot capture remains gated for sensitive screens (PIN/password/OTP/card)

### 7. Safety & honesty (non-negotiable)
- Confirmation gates for high-impact actions remain
- Mission still fails closed rather than inventing success
- No claim of completion unless verification (UI tree or explicit confirmation) succeeds

## What “better than Muse” means here
- Faster and more reliable on the highest-frequency phone tasks because they never leave the device to an LLM for every micro-action
- Stronger verification and recovery than pure reactive agents
- Still cloud-augmented for complex novel missions, but with a much larger local skill surface
- Explicit, bounded autonomy so the user always stays in control

## Preservation
All Stage 27 UI glass, auto-update, Google/Facebook login, clipboard paste, and existing QuickSkills remain intact. This stage is strictly additive.

## Build
- versionCode continues the existing scheme
- New APK name: `HML-Agent-v1.8-stage28.apk` (or current scheme)
