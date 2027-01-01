#### Engine

- True mute at volume 0 on USB DAC and widen volume curve to -90 dB. (by @H1DDENADM1N)
- Added **Fidelity** and **DSP** scores in the **Audio Pipeline** dialog. (by @H1DDENADM1N)
- Fixed static noises on Hi-Res and Hi-Sample audio playbacks on **Oboe** output sink.

#### User Interface

- **Pull To Search** on all scrollable lists, and views in the app.
- Added option to use pre- and post-DSP visualization for songs.
- Added **Scan Library** button on **Dashboard**.
- Updated/Revamped the **Simple Player** UI (it looks the best now).
- Added toggle to mirror all **Visualizer** styles.
- Added new **Needles** style in the **Visualizer**.

#### Bug Fixes

- Fixed PEQ labels visibile in band edit dialog.
- Fixed corrupt playback stats. #261
- Fixed error notification only showing media ID. #242
- Treat near-EOF decode/parse errors as track completion. #242

#### Improvements

- Store total duration and timestamps in **Playback Stats** for future uses like wraps and better song recommendations.
- Ellipsizing on single line lrc view.
- Improved flex stack to use justified stacking and allow partial overlapping to prevent shrinking of transport buttons.
- _No Lyrics Found_ indication on **Line LRC** view.

#### Removed

- Candies in weather.
- Unnecessary and unused carousel flags.
- Removed **Mirror** style from the **Visualizer**.