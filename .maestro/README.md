# Downloader Maestro tests

Run from the repository root with Bun, Node 26, Java 21 and Maestro CLI 2.4.0.
Use one dedicated simulator or emulator at a time. The runner binds 127.0.0.1:18765.
Only a debug app built in Vite's maestro mode with the downloaderE2E flag and a launch UUID loads the test panel.

## Android

Start an emulator, set ANDROID_SERIAL to its serial, then run

```sh
bash scripts/maestro/prepare.sh android
adb -s "$ANDROID_SERIAL" install -r build/downloader.apk
bun run verify:maestro:android
```

The runner force-stops the example, waits for its activities to disappear and sets up adb reverse.
Flows use unique directories and never clear application state.

## iOS

Set IOS_UDID to an available iPhone simulator identifier, then run

```sh
bash scripts/maestro/prepare.sh ios
bun run verify:maestro:ios
```

Pass a flow path to either test script to run just that case, for example
`bun run verify:maestro:ios .maestro/flows/kill-relaunch.yaml`.
Find JUnit results and diagnostics under `build/maestro-<platform>/`.

CI builds one unsigned simulator app before booting any device. Two parallel jobs install
the same archive and run disjoint halves of the sorted flow list. Each job starts Maestro once.
The runner logs the active flow in `progress.log`. The inactivity limit is 180 seconds
during startup and 90 seconds during a flow. Only the active launch can refresh the timer,
once per milestone in order: panel ready, scenario started, partial transfer observed
(when applicable), and assertions passed. Maestro output and ordinary HTTP traffic do not count.
Held downloads stay open until release, the next launch or runner shutdown.
Each launch gets a fresh UUID. Maestro waits up to 15 seconds for the WebView to
acknowledge that UUID after mounting its controls, including on relaunch.

## Coverage

| Flow | Assertion |
| --- | --- |
| foreground-once | Exact file size and one completion through a two-second observation window |
| background | Settings on iOS or Home on Android hides the app before Maestro releases the remaining response, then the same app returns with a complete file |
| memory-pressure-signal | Hold the second half until a native memory callback, then verify all 128 KiB and one completion over two seconds |
| parallel-batch | Check the batch generation and both running children before releasing the responses. Verify terminal progress, exact sizes, one completion and iOS DONE states with continued processing requested |
| invalid-batch | Android rejects mixed engines. iOS rejects combining a single URL with files |
| cancel-cleanup | Stop after positive partial progress, then verify the task and files are gone |
| http-404, http-503 | Exact HTTP error and no output |
| bad-url | Malformed host rejection |
| unwritable | A file blocks the parent directory. Expect Cocoa error 516 or Android directory creation failure |
| connection-loss | Drop a live socket after 64 KiB. Android must fail without output. iOS background URLSession must reconnect and deliver the complete MiB |
| kill-relaunch | Stop the app during a 32 MiB transfer at 640 KiB/s. Check that no final file was published, clean up and complete a fresh download |

The kill test writes the ID to a native file and confirms the response is live before stopping the app. On Android it requires the partial response to close before relaunch. On iOS the background session can survive termination. The test checks recovery through a fresh download. It stops any surviving iOS task and removes test-owned staging files left by Android process death.
The disconnect test exercises transport loss. It does not disable the device network.

The memory flow waits for positive download progress before signaling the foreground app.
Android uses `adb -s "$ANDROID_SERIAL" shell am send-trim-memory app.capgo.downloader RUNNING_CRITICAL`
and checks that exact level in `onTrimMemory`. The debug activity also logs it under `DownloaderE2E`.
On iOS the runner uses `touch -c "$(xcrun simctl getenv "$IOS_UDID" SIMULATOR_MEMORY_WARNINGS)"`
and waits for UIKit's `didReceiveMemoryWarning`.
Only the native callback unlocks the app's acknowledgment. The server requires it for the same transfer before sending the remaining bytes.
This tests signal handling while the process stays alive.
