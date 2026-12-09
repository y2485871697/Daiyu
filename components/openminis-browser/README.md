# OpenMinis browser sources

This directory contains a pinned snapshot of `OpenMinis/OpenMinis@4ef29002e88db1e20e462ec2ff46916e8a7dcb45` and its string resources. See [source-manifest.json](source-manifest.json) for the file inventory and [NOTICE](../../THIRD_PARTY/task19/OpenMinis-NOTICE.md) for attribution and changes.

The Android app compiles six upstream files: `BrowserAction.kt`, `BrowserActionInput.kt`, `BrowserActionResult.kt`, `BrowserUseJS.kt`, `InterceptedDialogQueue.kt`, and `BrowserUseManager.kt`. The rest of the browser host is in `adapter/src/main/kotlin/` and the app's browser package. [The Gradle configuration](../../app/build.gradle.kts) lists the selected files.
