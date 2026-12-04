# WingFactor Android

Native Android app for WingFactor support chat. It uses the same accounts, member links, conversations and message history as the website.

- **Members** open their private WingFactor support link.
- **Teammates** sign in to see assigned conversations, member names and staff notes.
- **Admins** manage conversations and teammates, review alerts, mute individual chats and see interview and certification slot totals from the admin dashboard.

Chat includes live messages, delivery and read receipts, typing indicators, document and gallery uploads, camera, voice notes, message copying, deletion and voice and video calls. Staff use the Chats inbox, and administrators switch to the read-only booking dashboard from the bottom bar. The app follows the Android light or dark setting.

## Booking totals

The dashboard opens on **Today in IST**, with **Upcoming** and **All time** filters. It counts reserved seats, so two confirmed or pending bookings for the same interview start time count as two. Interview totals exclude demos and cancellations. Certification totals exclude cancelled and blocked slots. Today and All time include completed and no-show interviews. Upcoming shows slots whose actual start time has yet to pass. Both services enforce the WingFactor support administrator role before returning totals.

## Build

Use JDK 17 or 21 and Android SDK 36. Windows app builds use `gradlew.bat` in place of `./gradlew`.

```sh
node --test backend/test/*.test.mjs
./gradlew lintDebug testDebugUnitTest assembleDebug bundleRelease
```

Install `app/build/outputs/apk/debug/app-debug.apk` for testing. The release bundle at `app/build/outputs/bundle/release/app-release.aab` needs your upload signing key for distribution. Android 8.0 and later are supported.

## Android notifications

1. Register the Android app ID `net.wingfactor.app` in your Firebase project and place its Android client configuration at `app/google-services.json`.
2. Enable the Firebase Cloud Messaging HTTP v1 API. In the support Supabase project, set the Edge Function secret `WINGFACTOR_FIREBASE_SERVICE_ACCOUNT` to a credential scoped to send FCM messages in that Firebase project. Store the service account only in the server secret.
3. Build the APK with the Firebase configuration. For the `testing` branch workflow, set the repository Actions secret `WINGFACTOR_FIREBASE_ANDROID_CONFIG` to the contents of the Android client JSON. The resulting debug APK is available in the **wingfactor-debug** workflow artifact.
4. Sign in and enable notifications when prompted, or open **Device notifications** from the chat or workspace menu. Use **Send a test alert** to check device delivery once the matching backend integration is deployed. Then send a message and place a call from a second account with the test phone locked and the app dismissed from Recents.

Firebase must be configured in both the APK and the support backend for Android device delivery. Android notification permission and the relevant channels must be enabled. When the app is dismissed from Recents, FCM can deliver without the activity running. Android Settings → Force stop prevents background delivery until the app is reopened. Device delivery uses data-only FCM, checks the active session binding and omits names and message bodies from lock-screen alerts. Existing server rules continue to control per-chat mute, access revocation, unanswered-message reminders and escalations.

### Backend

The two read-only counts endpoints live in `backend/mobile-counts` and `backend/certification-counts`. Bundle each entry point with `backend/counts-common.mjs` and deploy to its matching Supabase project. The existing support session cookie is the authentication credential, so the endpoints validate it in their own handlers.

The Wingchat API and the scheduled Wingchat worker both dispatch support push jobs. To prepare either deployed function's source with the Android adapter, run `node backend/native-push/integrate.mjs <current-function-source> <deployment-bundle>`. Use a clean copy of each function’s upstream source as input. Deploy the output with the intended function slug and existing worker schedule. The Android device test endpoint targets only the requesting session’s registered device. Keep the service account and signing key out of Git.

## Release checks

Verify the following on two Android phones and a web session with test accounts.

- Exercise the member, teammate and admin roles, and compare all three dashboard filters with the booking systems.
- Send text, photos, documents and voice notes in both directions. Verify receipt ticks, typing, unread, waiting and closed filters, per-chat mute and access revocation.
- Place and receive voice and video calls between Android and the web. Check app-closed notifications, denied permissions, poor connectivity and Wi-Fi/mobile handovers.
- Publish the official Android signing certificate SHA-256 for `net.wingfactor.app` at `https://wingfactor.net/.well-known/assetlinks.json` before verifying automatic link opening on a signed install. In test builds, members can paste their link in the app.
