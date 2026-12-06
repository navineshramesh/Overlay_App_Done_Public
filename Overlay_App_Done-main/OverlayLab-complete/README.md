# OverlayLab

Android overlay utility with configurable image placement, touch-through mode, and an accessibility-based auto-trigger.

## Build on GitHub Actions

1. Upload the contents of this folder to a GitHub repository (the `.github` folder must remain at repository root).
2. Push to a branch or run **Actions → Build OverlayLab APK → Run workflow**.
3. Download the `OverlayLab-debug-apk` artifact from the completed workflow.

The workflow installs JDK 17 and Gradle 8.9, then runs `gradle assembleDebug`.

## Build locally

Requires JDK 17, Android SDK Platform 35, and Gradle 8.9:

```bash
gradle assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

## Accessibility behavior

The service uses native click/selection events and throttled active-window scans on content/window-state updates. Scrolling events are intentionally ignored. Some custom-rendered surfaces expose no accessible text or nodes; Android accessibility APIs cannot reliably infer navigation from such surfaces.
