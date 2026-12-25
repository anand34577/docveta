# Docveta for Android

Kotlin + Jetpack Compose client for a Docveta server. It also works on its own, without one.

Scanning is the app's own: live page detection, automatic capture, gallery import, crop with corner
and edge handles, perspective correction, filters and the PDF writer are plain Kotlin in
`app/src/main/java/app/docveta/android/scan/`, unit-tested on the JVM. No Google Play services,
offline. Page corners come from [DocAligner](https://github.com/DocsaidLab/DocAligner)
(Apache-2.0; its 83 MB FastViT-SA24 heatmap model in `assets/scan`, on ONNX Runtime's CPU, about
0.2 s a frame), see `PageFinder`. Its smaller models cut pages short on real photos. On 32-bit
phones, which have no ONNX Runtime, pages are found by brightness and by outline (straight
edges) instead; see `DocumentDetector` and `PageEdges`.

## Build

Needs JDK 17 and the Android SDK (platform 34). Create `local.properties` with
`sdk.dir=C:/path/to/Android/Sdk`, then:

```
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest    # scanner, OCR, upload and API tests
./gradlew connectedDebugAndroidTest  # reads a page with the real models on a phone or emulator
```

The OCR models are taken from `workers/onnx/models` (or `DOCVETA_OCR_MODELS`): build them with
`workers/onnx/convert.py`, or unpack a release's `docveta-ocr-models-<version>.zip` there. Without
them the app still builds; it just leaves reading text to the server.

## Releases

Pushing a `v*` tag builds a signed APK in GitHub Actions and attaches it to the release. Add four
repository **secrets** (not variables): `ANDROID_KEYSTORE_BASE64` (`base64 -w0 release.jks`),
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. The version comes from
the tag. Keep the keystore: updates must be signed with the same key.

## What's in the app

Everything the web app does: Inbox, documents with filters, saved views and bulk actions, the
document viewer with details, custom fields, notes, text, versions, similar documents, history and
page arranging, Ask, spaces (members, tags, correspondents, types, custom fields, workflows, AI,
scanning), settings (profile, security, notifications, tokens) and, for administrators, the whole
Administration area. It can also set up a new server and accept invitation links.

The phone can also read a
scan's text itself (Settings → This phone) and send a searchable PDF. It uses the same PaddleOCR
models as the server's OCR engine, on ONNX Runtime (`scan/PpOcr.kt`, `scan/OnnxOcr.kt`), offline
and without Google services. English and Devanagari come with the app; Tamil, Telugu and Kannada
are downloaded once from the release when needed. 32-bit phones leave reading to the server.

## Without a server, and offline

*Use without a server* on the first screen keeps everything on the phone. The screens don't know the
difference: every request goes through `ApiClient.send`, and `data/PhoneSide.kt` answers it.

- `data/Library.kt` holds the documents that are only on this phone, one folder each (the file,
  `doc.json`, `text.json`), written so that a crash leaves the old or the new state. Ids start with `local-`.
- `data/Mirror.kt` holds, per account, what the phone knows of the server's documents and the queue of
  changes made offline. They are sent in order; a change to a detail somebody else changed too waits
  for a decision (Uploads screen).
- `upload/UploadManager.kt` sends the library's documents: file, then details, notes and text. The
  copy on the phone goes only after the server's document has been checked.
- `data/LocalSearch.kt` understands the same search words as the server.

Not available without a connection: sharing links, versions, page arranging, Ask, custom fields of
documents on the phone, and files of server documents never opened on this phone.

*Settings → Save a copy* writes a ZIP (not encrypted) of the documents on the phone and reads it back.

## Signing in

Enter the server address, then email and password (and the two-step code if asked). The app
then swaps the web session for a long-lived access token kept in encrypted storage. Servers
that only offer single sign-on: create a token in the web app (Settings, API tokens) and paste it.

## Known limits

- A page the scanner can't find (white paper on an equally white desk, say) opens the crop screen
  so the corners can be placed by hand.
- The interface is English only for now (so is the web app).
- Changing the password, two-step sign-in and creating API tokens ask for your password: the
  server only allows these from a fresh sign-in, never with the phone's stored token. People who
  sign in only with single sign-on do these in a browser.
- Phones signed in before administration came to the app: Administration asks for the password
  once to get a token with the admin permission.
- Offline, documents on the server can be searched by their details, not by the text inside them.
