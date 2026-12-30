## Summary

<!-- What does this PR change, and why? Link the issue it closes, if any. -->

## Screenshots / Visual Verification

<!--
Required for PRs with user-visible UI changes (screens, dialogs, rows, copy, or layout).
Attach before/after or key-state screenshots (narrow viewport e.g. 360dp, Light & Dark themes).
For non-UI changes, write "N/A (non-UI change)".
-->

## Verification

- [ ] Kotlin unit tests pass (`./gradlew :core:testDebugUnitTest :mobile:testDebugUnitTest`, including `StringsParityTest`)
- [ ] Android Lint passes (`./gradlew :mobile:lintDebug -PTARGET_ABI=arm64 -PCARGO_PROFILE=release`)
- [ ] Rust checks pass (`cargo fmt --check` and `cargo clippy -- -D warnings`), if Rust code was changed
- [ ] UI screenshot verification completed (narrow viewport, Light & Dark themes, key states), if UI was changed
- [ ] Any GitHub release / APK update paths stay gated behind `!BuildConfig.PLAY_STORE`, if update code was touched
