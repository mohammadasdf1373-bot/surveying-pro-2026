# JADX APK Workbench

This branch is an isolated analysis workspace. It does not change the app source on the main branch.

## Use
1. Open a GitHub Codespace on branch `jadx-apk-workbench`.
2. Wait for post-create setup to finish. It installs Java/JADX automatically.
3. Upload the Fast DWG APK into the `apk-input` folder in the VS Code Explorer.
4. The watcher automatically decompiles it into `jadx-output/<APK-name>/`.
5. Do not commit the APK or decompiled output. They are excluded locally from Git commits.

JADX reconstructs readable code from compiled APK bytecode; it does not recover the original source project exactly.
