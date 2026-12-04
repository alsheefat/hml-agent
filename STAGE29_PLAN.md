# HML Agent — Stage 29: Game On (build fix)

Stage 29 is Stage 28 full-match autonomy plus a CI compile fix for cloud history.

## Build fix
- ConversationCloud: use `Request.method("PATCH", body)` instead of `.patch(...)`
- Safer Google account / token acquisition for Drive app-data backup
- MainActivity restore callback avoids fragile labeled returns

## Full-match autonomy (from Stage 28 power pass)
- 280 steps / 45 minutes for full matches
- Soft recovery mid-match
- wait / swipe / tap_point for board games
- Only ends on GAME_OVER / results UI

## Cloud history
- Google Drive appData backup so chats survive uninstall after Google sign-in
