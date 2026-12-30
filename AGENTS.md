# AGENTS.md

Follow all build, architecture, lint, release, and UI verification instructions in [`CLAUDE.md`](CLAUDE.md), which is the single source of truth for AI coding agents working in this repository.

## Mandatory Pre-PR Checklist

- **Kotlin changes**: run `./gradlew :core:testDebugUnitTest :mobile:testDebugUnitTest` and `./gradlew :mobile:lintDebug -PTARGET_ABI=arm64 -PCARGO_PROFILE=release`.
- **Rust changes**: run `cargo fmt --check` and `cargo clippy -- -D warnings` inside `core/src/main/rust/meow-android-ffi/`.
- **UI changes**: render and visually inspect screenshots (narrow viewport such as `w360dp` in English + affected locale, Light & Dark themes, and key interactive states like dialogs/dropdowns), and include screenshot verification in the PR description per [`CLAUDE.md#ui-verification--pr-screenshots`](CLAUDE.md#ui-verification--pr-screenshots). Do not commit temporary screenshot files or scratch test setup.
- **Play Store compliance**: keep any GitHub update / APK download UI and logic strictly behind `!BuildConfig.PLAY_STORE` and never add `REQUEST_INSTALL_PACKAGES`.
