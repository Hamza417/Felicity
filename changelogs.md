#### Crossfade

- Added native **Crossfade** support using a custom shared mixer architecture.
    - Added crossfade overlap duration slider in **Audio** preferences.
    - Added toggle to skip crossfading manual skips.

#### Library

- Added `_.m4b_` support to the library. by @H1DDENADM1N
- Added _`.srt`_ support in the lrc parsing and rendering. by @H1DDENADM1N

#### Scanner

- Optimized to whole scanner logic to run 80% faster overall, from 12 secs to <2 second in my
  device.
    - Optimize scanner to eliminate IPC calls and compares hashes directly.
    - Optimize to do path resolution first by checking missing paths first.
    - Process m3u files first.
    - Remove multiple audio indexing to gain half second extra performance.

#### User Interface

- Added some more headphone profiles in the **Equalizer Presets** panel.
- Added dedicated popup menu for cards to create unique UI behavior for menus for cards like EQ
  presets panel.
- Updated the **Simple Home** interface design.
- Added RG info in the **Audio Pipeline** dialog.

#### Bug Fixes

- Fixed **Weather** effect not restarting/resuming.
- Fixed applying presets has inconsistent toggle state in **Equalizer**.
- Fixed waveform label clipping.
- Fixed word-to-word highlighting in line lyrics view.
- Fixed residual back event consumption by the popup menu.
- Fixed waveform animating its initial cold state.
- Fixed broken playback state saving. #184
- Fixed blank **Mini Player** seek state on cold launches. #184
- Fixed **Folders Hierarchy** re-animating on canceled predictive back gesture.
- Fixed player widget crashing when running/restarting while app is not active.
- Fixed empty widget background.
- Changed glide transformation hierarchy to fix artifacts in loaded images.
- Fixed purchase flow security issues. #190
- Fixed trial → purchase interface coordination.

#### Improvements

- Improved EQ Preset badges design.
- Improved preferences to take clicks on the whole preference bounds not just the popup/switch
  region.
- Improved notification state strings for better state updates.
- Improved label gravity change of waveform, now with an animation.
- Improved player layouts to fix shrinking media controls when not stacking them.
- Improved lyrics line view design in player screen.
- Improved **Audio Pipeline** dialog interface.
- Improved **Dashboard** data loading to be much optimized, smooth and faster.
- Improved **MusicBrainz Info** section design and animation.

#### Removed

- Removed audio ducking on **Delete Confirmation** dialog.