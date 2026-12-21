#### Engine

- Re-enabled full **USB DAC driver**, and it is ready for use.
  - Fixed a lot of internal sync and buffer issues, see the full changelogs for all issues covered so far.

#### User Interface

- Added **Mixer Playlist** folder blacklisting. (by @H1DDENADM1N)
- Added new passive layout for PEQ bands for easy design changes and optimizations.
- Added animation choices for **Carousel Player**.

#### Bug Fixes

- Fixed multiple **Player** instances stacking in the back stack. (by @H1DDENADM1N)
- Fixed ffmpeg decoder re-building for every track causing ANR. (by @H1DDENADM1N)
- Decode bitmaps through pre-def sample size for large covers in UI to prevent huge memory allocation. (by @H1DDENADM1N)
- Fixed **Speed** and **Pitch** closing volume dialog and rapid firing causes app crash. #248
- Fixed excessive knob draws.
- Fixed player not initialized crash.
- Fixed **Crossfade** reusing previous track's sample rate throughout subsequent playbacks. #255

#### Improvements

- Improve **Waveform** decoding. (by @H1DDENADM1N)
- Improve **App Navigation**. (by @H1DDENADM1N)
- Sync deleted **Queue** entries as well to instantly reflect library changes.
- See to beginning from mid-play should count as +1 replay after a threshold has reached/crossed.