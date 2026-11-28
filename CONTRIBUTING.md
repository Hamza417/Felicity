# Contributing to Felicity

Thanks for taking the time to contribute to Felicity. This project has a deliberate architecture, custom UI design, and a focus on keeping things simple, fast, and maintainable. Please read through these guidelines before opening a pull request.

### What's Welcome

- **Bug fixes & crash fixes:** Always welcome and the fastest way to get a PR merged.
- **Performance improvements:** Especially when backed by profiling or measurable bottlenecks.
- **Translations:** New locales or fixes to existing string resources.
- **Bug reports:** Clear reproduction steps, device/Android version, and logcat output are hugely appreciated.

### Feature PRs

Felicity's UI, architecture, and feature design are intentionally opinionated. Large feature PRs, even well-written ones, introduce new abstractions, state transitions, and long-term maintenance overhead that may not fit the direction of the app.

- If you have a feature idea, **open an issue first** to discuss it.
- Please wait for feedback in the issue before investing time in writing code for a new feature or UI change.
- Feature PRs or major refactors opened without prior discussion may be closed if they don't align with the project's direction.

### AI-Assisted Pull Requests

Using AI tools to help you code is completely fine, provided you review, understand, and take ownership of the code you submit.

- Be ready to explain the root cause, why your fix is the right approach, and how it interacts with the rest of the lifecycle (service state, crossfade, playback queue, rotation, etc.).
- Please avoid submitting large, unverified diffs or unnecessary abstractions.
- Make sure to test your changes on a real device, including edge cases, rather than only checking that the debug build compiles.

### Pull Request Guidelines

1. **_Keep it focused:_** Stick to one bug or fix per PR, and avoid bundling unrelated cleanups, formatting changes, or refactors.
2. **_Keep it simple_:** Prefer the smallest, cleanest fix over adding new layers, dependencies, or database migrations.
3. **_Explain the root cause_:** Briefly describe *why* the bug happened and *how* your change fixes it.
4. **_Verify on device_:** Note what you tested (e.g., audio formats, crossfade enabled/disabled, background playback, cold start).
5. **_Attach a test APK_:** Include an unsigned or debug-signed test APK with your PR so the changes can be quickly verified on a device.

### Reporting Bugs

When opening an issue, please include:
- Steps to reproduce the issue
- Expected vs. actual behavior
- App version, Android version, and device model
- Relevant logcat output (especially for playback, decoder, or crash issues)
