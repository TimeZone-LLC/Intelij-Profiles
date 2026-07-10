# Changelog

## x.x.x

### Added
- "Create Profiles from Folder" — scan a root folder (e.g. `~/Developer/RemoteGit`) and turn its
  org/repo tree into profiles in one pass: each subfolder becomes a profile, its subfolders become
  the projects. A checkbox tree lets you prune anything you don't want; real-looking repos (have
  `.git`/`.idea`/a build file) start checked, tooling/build folders start unchecked, and a folder
  with no real projects starts unchecked. Same-named profiles merge (new paths added) instead of
  duplicating. Available from the dropdown and the settings page. Backed by a pure, unit-tested
  `engine/FolderScanner`.
- Quick-switch and cycling actions (no default shortcuts — bind them in Settings → Keymap):
  "Switch Profile…" (speed-search popup), "Switch to Next Profile", "Switch to Previous Profile".
- "Update Active Profile from Open Windows" — re-capture your currently open windows into the active
  profile without visiting settings.
- Project counts in the dropdown rows ("Name — N projects").
- Settings page: reorder profiles (move up/down), duplicate a profile, and "Remove missing" to drop
  project paths whose folder no longer exists (missing paths are flagged in the list).
- Export / Import profiles as JSON (settings page) for backup or moving between machines; round-trip
  covered by `io/ProfilesJson` unit tests.

### Changed
- Shared the profile-switch popup rows between the toolbar dropdown and the new quick-switch action
  (`ui/ProfilePopups`); unified user-facing balloons behind a single `Notifications` helper.
- Read the plugin's own version from a build-filtered resource instead of a `@Internal`
  plugin-descriptor lookup, removing one source of internal-API usage.
- Rewrote the profile-switch engine around a strictly serial reconcile pass.
- Window focus now uses the public `WindowManager` instead of the internal `ProjectUtil.focusProjectWindow`.
- Rewrote the switch engine's reconcile pass for speed with many projects: canonical real-path keys
  are memoized, the open-window set is scanned once per pass and maintained as a ledger, progress
  counts update incrementally, and each open awaits a real frame-settle signal (frame visible +
  bounded wait) instead of blind event-queue drains.
- Rebuilt the main-toolbar widget on the public `CustomComponentAction` API (previously the
  IDE-internal `ExpandableComboAction`); it now refreshes push-based from the engine's status flow,
  repainting only itself instead of invalidating every toolbar in the IDE after each window
  open/close.
- Project close now uses the public `ProjectManager.closeAndDispose` path. Closes honor standard
  close handling and can be refused (unsaved state, a plugin veto such as a running debug session);
  a refused close is reported and the switch ends with a "did not fully apply" warning instead of
  force-closing silently.
- Tightened `verifyPlugin` to fail on any internal, deprecated, experimental, scheduled-for-removal,
  non-extendable, or override-only API usage, plus structure, dependency, and compatibility problems.

### Fixed
- Switching a profile no longer garbles the main toolbar / project tabs when the profile has many
  projects. The switch engine now opens and closes projects one at a time (awaiting each window's frame
  settle before the next), matching how the platform itself reopens multiple projects, instead of firing
  up to 32 concurrent opens/closes that raced frame and tab construction.
- A long profile name or emoji can no longer blow out the toolbar widget width and crowd the
  Project/Branch widgets (the widget label is width-capped).
- Profile switches no longer stutter the whole IDE: the engine stopped broadcasting an IDE-wide UI
  refresh after every window open and close.

### Removed
- Per-profile color. The color picker did nothing useful, so the whole color feature was removed — the
  settings color selector, the stored `color` field, and the JSON `color` key. Profiles keep their
  name, icon/emoji, and projects.
- All internal and deprecated platform API usage (the internal `forceCloseProjectAsync` close and the
  deprecated `loadAndOpenProject` fallback); the plugin now verifies clean with zero flagged usages.

## 1.0.1 - 2026-06-29

### Added
- Profiles dropdown in the new-UI main toolbar (next to the Project and Branch widgets), built on
  `ExpandableComboAction` and registered in `MainToolbarLeft`.
- `ProfilesService` — application-level persistent store of profiles (name, color, project paths)
  plus the active-profile pointer, serialized to `arcane-profiles.xml`.
- Profile switching engine (`engine/ProfileSwitchEngine`): a declarative, level-triggered reconciler
  that drives the open project set to exactly the active profile's projects — opens the missing ones
  (canonical real-path identity + dedup-before-open, so never a duplicate window), force-closes the
  extras (veto-free, so none are left behind), and focuses the primary. Only the active profile stays
  loaded (low RAM). Rapid switching is serialized and coalesces to the last pick (cancelling the
  superseded switch); the primary opens before anything closes, so the IDE never quits or flashes the
  Welcome screen mid-switch.
- Creating a profile (toolbar or Welcome screen) immediately switches to it (opens its projects).
- Welcome-screen "New Profile Workspace" button to build and open a profile when no project is open.
- "Save Current Windows as Profile" action that captures all open projects into a new profile.
- "New Profile" action that names a profile and selects any number of project folders at once via a
  multi-select folder picker.
- Settings page (Settings → Tools → Profiles) to rename profiles, add/remove projects via a
  multi-select folder chooser, and delete profiles.
- Warning notification when a profile references project paths that no longer exist on disk.
- Pure path-normalization helper (`ProjectPaths`) with unit tests; `ProfilesService` CRUD unit tests.

- Per-profile color and icon (a built-in icon or a typed emoji), shown in the toolbar and the
  dropdown.
- Empty-profile guard: switching to a profile with no (existing) projects leaves your open windows
  unchanged and explains, instead of closing everything; creating an empty profile asks first.

### Notes
- Platform-level plugin (depends only on `com.intellij.modules.platform`); loads in IntelliJ IDEA,
  WebStorm, PyCharm, GoLand, etc. `sinceBuild = 253` (2025.3.2+).
