#### Decoder

- Added native **Resampler** to allow passthrough modes and prevent forced system resampling.
- Added proper AIFF, AIFC, AIF format support.
- Handle RAW audio in the native audio pipeline.

#### Equalizer

- Wave graph for tonal knobs that includes **Bass**, **Treble**, **Tape Saturation**, and **Stereo Widening**.
- Wave graph for reverb knobs and its values.

#### User Interface

- Added new **Tracer** theme for **Visualizer**.
- Added drag lock button for **Playing Queue** panel. #200
- Added **Finish Last Song** toggle in the **Sleep Timer**. #216
- Added reset button for **Speed** and **Pitch**.

#### Bug Fixes

- Fixed list style not changing in the **Simple Home**.
- Fixed deleting a song starts playing the next song if the current state was paused.
- Fixed **Waveform** animating its initial states.
- Fixed **Pager** recycling everything on canceled predictive back gesture event.
- Fixed **LRC Line View** contrast issues.
- Fixed crash caused by **Pager** transition. #206
- Fixed some minor contrast issues in **Knob**.
- Fixed various visibility logic for **Volume** dialog.
- Fixed observer colliding with manual volume changes creating two volume knob owners preventing temporarily volume changes.
- Fixed some memory leaks.
- Fixed abnormal 0-value deflection on **Speed** and **Pitch**.

#### Improvements

- Progressive **Waveform** data transition for a much smoother and premium effect.
- Smooth delete animation for pager in **Player** panels.
- Blend weather transitory phases for smooth weather shifts.
- Improved auto-swipe for **Pager** for even smoother scrolling on song changes.
- Improved **Visualizer** to have interpolated colors and appropriate palettes.
- Landscape layout for **Sleep Timer**. #216
- Accent/Diacritic insensitive filtering in **Search**. #236
- Always load **Waveform** from database before debouncing. #225
- Optimize the **Knob** to consume less resources and improve performance significantly.

#### Changes
- Relative seeking on **Waveform** for full mode instead of absolute seeking.
- Skip including stale M3U playlists. #205
- Moved **Speed**, **Pitch** and **Balance** knobs to the **Volume** dialog.
- Prevent generating **Waveform** for really long audio files.
- Default **Player** style to **Carousel**.

#### Removed

- Removed **Volume Dialog** toggle.
- Removed **Volume Position** options.
- Removed pan line, blinking, and round indicator from **Knob**.