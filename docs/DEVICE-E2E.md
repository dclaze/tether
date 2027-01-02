# Android device verification

The device smoke tests require a dedicated Android emulator, Node 22.13+ (Node 24 recommended), Android SDK/build tools, JDK 17+, and Chrome/Chromium. They reset Tether data for their respective test packages. Set `ANDROID_SERIAL` explicitly to an `emulator-*` serial. The runner confirms the emulator kernel property before changing anything. Use a dedicated emulator without other open test sessions. The synthetic owner taps actual Android UI; results describe emulator behavior, separate from any owner's physical phone.

## Local repeatable suite

Build once from the checkout with the standard Rust/NDK Android prerequisites:

```sh
npm ci --ignore-scripts
(cd webrtc-proof/android-fixture && ../../android/gradlew :app:generateFixtureCertificate)
(cd android && ./gradlew -PshareRelayFixture=true -PagentUiFixture=true \
  -PagentSignalingOrigin=https://localhost:28765/teststage \
  :app:assembleDebug :app:assembleDebugAndroidTest)
ANDROID_SERIAL=emulator-5554 npm run test:device
```

This suite uses the separately named `.sharetest` APK, an ephemeral local TLS signaling fixture, and isolated credentials. It checks the rendered connected Jolt reactions and harness avatar/path, actual copy/return including Activity destruction, real SDK admission, browser and canvas control, message/reply and decisions, persistent grants, Jolt and machine-helper recovery, machine-service restart, offline revocation retry and server confirmation. A nonzero instrumentation result or SDK exit fails the suite. It requires exclusive local port 28765 and removes its reverse tunnel afterwards. `TETHER_FIXTURE_APK` and `TETHER_FIXTURE_TEST_APK` can point to prebuilt artifacts from the same local fixture source and certificate.

For a focused trace test, add `-PtemporaryPairingDiagnostics=true` to the fixture build and run `ANDROID_SERIAL=emulator-5554 TETHER_TEST_DIAGNOSTICS=true TETHER_TEST_TRACE_ONLY=1 npm run test:device`. The synthetic owner grants the session, and the test verifies phone, broker and agent trace events plus an actually rendered Jolt message. This focused run does not cover the rest of the device suite or a physical phone.

## Opt-in hosted signed artifact smoke

This uses the exact downloaded APK and approved live broker, with fresh synthetic rooms and an isolated named machine service. The host must explicitly provide the artifact hash, expected signing certificate SHA-256 and signaling origin. The networkless ephemeral receiver captures the actual sensitive clipboard in a foreground Activity and clears it. It privately transfers unchanged copied invitation text to the SDK, which supports raw JSON and the self-contained prompt. The assistant claims the invitation while the receiver remains foregrounded, then the owner returns to Tether and explicitly approves. The canary verifies app return, consent, actual connected path, supplied avatar pixels, changed visible Jolt pixels in the connected mascot region after a remote reaction, Jolt message, visible decision and selected response, plus owner disconnect and denied post-revocation access. Only screenshots without capability text are saved to an optional private evidence directory.

```sh
ANDROID_SERIAL=emulator-5554 \
TETHER_TEST_HOSTED=1 \
TETHER_TEST_APK=/absolute/path/to/signed-preview.apk \
TETHER_TEST_APK_SHA256=<artifact-sha256> \
TETHER_TEST_SIGNER_SHA256=<certificate-sha256> \
TETHER_TEST_SIGNALING_ORIGIN=https://<approved-broker> \
TETHER_TEST_EVIDENCE=/absolute/private/evidence-directory \
npm run test:device:hosted
```

Set `TETHER_TEST_COLD_PROCESS=1` to exercise return after real Android process death using the debuggable preview APK on the isolated emulator. The test verifies that the old app PID disappears, the SDK claims while the app process is absent, and a new PID must present an explicit approval before connection or actions. `TETHER_TEST_COLD_PROCESS_EXPIRY=1` adds another copied invitation and checks that a cold return after its original broker deadline shows the expired state, with no restored connection. To run only the expiry case, set `TETHER_TEST_COLD_PROCESS_EXPIRY_ONLY=1`. The expiry case takes about ten minutes with updated agent invitations.

Optional persistent mode requires a separate pre-enrolled synthetic identity (`TETHER_TEST_PERSISTENT_ENROLLMENT_ID=15-smoke-<unique-timestamp>`) and `TETHER_TEST_PERSISTENT_KEY_FILE` pointing to its owner-private seed. The canary does not provision an enrollment itself. Verify the enrollment slot and its pair slots are empty before conditionally provisioning the public manifest with `sharing/aws/enrollment-admin.mjs`; remove only this test enrollment after confirmed grant deletion. Never supply the real machine identity or its credentials. `TETHER_TEST_PERSISTENT_ONLY=1` skips the direct case when it has already passed. This path explicitly consents to background Jolt and persistence, checks the actual background message, refuses offscreen page canvas, restarts the isolated machine service, reconnects without another approval, revokes on the emulator, and checks that the prior server capability and local pairing credential are gone. A cleanup failure retains the private local revocation credential and fails the smoke test.

No external owner approval, physical-device installation, or TURN-relay coverage is implied by either runner.

## Full hosted journey

`npm run test:device:journey` combines the remote paths in one run using the exact signed APK and a real broker. Set every `TETHER_TEST_*` artifact, signer, origin, and synthetic enrollment variable shown above. The dedicated emulator and synthetic enrollment safeguards still apply. The wrapper requires the full configuration and runs these phases:

1. Copy the invitation into the private receiver; background Tether, dismiss Jolt, kill the app process, then join through the broker.
2. Check that Jolt reappears over another foreground app, opens the review screen, and that the SDK is not connected until the synthetic owner approves. Check the rendered Jolt reaction, message, decision reply and session disconnect.
3. Use a **separate** assistant-generated persistent pairing link. Explicitly approve background Jolt and persistent pairing on the emulator. Verify a floating message, kill the phone process, observe a new process and a delivered Jolt message after recovery, restart the machine service and check delivery again without another approval, then revoke and check both server and local credential removal.
4. Stop the test service, clear emulator data, remove the receiver and private invitation, and verify cleanup. Failure output identifies the phase and only allowlisted machine state and diagnostic event codes.

The copied invitation currently grants a session only; the persistent case requires its own link and approval. This command does not prove durable pairing from the copied invitation, behavior on the owner's actual phone, or reliability through device reboot, force-stop, network transitions or TURN. Android overlay and notification permissions are granted only on the isolated emulator. An assertion fails the run if a phase, consent boundary, cleanup or expected recovery is not confirmed.
