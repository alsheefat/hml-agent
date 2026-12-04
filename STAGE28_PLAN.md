# HML Agent — Stage 28 (full-match autonomy)

Highest client-side autonomy pass. The agent can stay inside a live game and attempt to finish the entire match, not just one move.

## Full match mode

Triggered when the goal implies finishing a game, for example:
- "play a full match of chess"
- "finish the game"
- "play until the end"
- "play chess" / "play a match of chess" (defaults to full match)
- chess / lichess / ludo / carrom / free fire / pubg match language

Budgets when full match is active:
- **280 steps**
- **45 minutes**
- Soft recovery: failed taps reset the failure streak instead of aborting the match
- Longer observation history (24 steps)
- Higher network retry tolerance
- Opponent turns use `wait` (up to 8 seconds)

Exit only when:
- The planner returns `done` with **GAME_OVER** in reasoning, or
- The screen/reasoning shows win / lose / draw / checkmate / results UI, or
- The user cancels, or
- The step/time budget is exhausted (agent reports moves played and offers to continue)

## Actions the match loop understands

- `tap` — text targets
- `tap_point` — `x,y` in 0..1 screen fractions (piece → square, HUD buttons)
- `swipe` — `x1,y1,x2,y2` fractions
- `wait` — opponent thinking / loading
- `scroll_*`, `back`, `type`, `launch_app`, `verify`, `done`

## Also in Stage 28

- Google Drive app-data chat restore after uninstall (same Google account)
- Install skill: Play Store package map + TapTap website path
- Chess skill opens Chess.com / Lichess then hands control to the match loop
- Screen descriptions include package name and pixel size

## Limits (honest)

- Needs Accessibility enabled and a reachable planner (`/screen-action`) with vision
- Chess strength depends on the remote model reading the board from screenshots
- Competitive multiplayer (Free Fire / PUBG) only works when already in a controllable match UI; the agent will not purchase items or touch chat
- Android may still show system install / permission dialogs the user must approve

## Preservation

Stage 27 UI, login, auto-update, messaging, and YouTube skills remain.
