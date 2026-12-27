# UB Live

An Android app that goes live on **Facebook, YouTube and Instagram at the same time** from the phone's camera.

There is no server in the middle and no subscription. The phone encodes the video once and sends it straight to each platform. The screen is built for someone who is not technical: three platform cards and one big button. The interface is in Hindi and English.

It was written for a small family boutique that sells through live video.

## What it does

- One camera, one encoder (720×1280 portrait, 30 fps, H.264 + AAC), sent to up to three RTMP(S) destinations.
- Each destination reconnects on its own. If one fails, the others keep running.
- Automatic quality: the video bitrate drops on a slow connection and recovers afterwards.
- The live keeps running with the screen off or another app in front (foreground service).
- Asks for a title before going live and sets it on YouTube and Facebook.
- Plan a live for later on YouTube and Facebook, get the links to share, and start that planned live when the time comes.
- Viewer comments from YouTube and Facebook appear on the live screen (read only).

## Three ways to connect a platform

How much works out of the box depends on which way you use.

| Way | What you get | What you need |
|---|---|---|
| **Stream key** (any platform) | Going live | A stream key pasted into Settings. Nothing else. |
| **YouTube login** | Title, public/unlisted, planned lives, comments | Your own Google Cloud project (below) |
| **Facebook automatic** | Title, live post made for you, planned lives, comments | Your own Meta app and a Page access token (below) |

Instagram has no public API for this. The app opens Instagram's Live Producer page inside a helper screen, picks up the one-time stream key, and you still press "Go live" on Instagram. It needs a Professional account, and a new key for every live.

## Build

Requirements: JDK 17 and the Android SDK (compile SDK 36). Android 7.0 or newer on the phone.

```bash
cd ublive
./gradlew testDebugUnitTest   # unit tests
./gradlew assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
```

For a signed release build, create your own keystore and a `ublive/keystore.properties` file:

```properties
storeFile=your-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Then run `./gradlew assembleRelease`. Both files are in `.gitignore`. Keep a backup of the keystore: without it you cannot update an installed app.

## Setting up YouTube login

Google ties sign-in to your app's package name and signing key, so you need your own project.

1. Create a project in the [Google Cloud console](https://console.cloud.google.com/) and enable **YouTube Data API v3**.
2. Configure the OAuth consent screen with the scope `https://www.googleapis.com/auth/youtube`.
3. Create an **Android** OAuth client with the package name `com.uniqueboutique.live` (or your own, if you change `applicationId`) and the SHA-1 of the key you sign with.
4. While the consent screen is in testing, add the Google accounts that will sign in as test users.
5. In the app: Settings → YouTube → connect, and pick the account that owns the channel.

The channel must have live streaming enabled. A new channel waits 24 hours after turning it on.

Quota: a new project gets a daily allowance of API units. Creating a live uses some, and comments are fetched every 10 seconds for as long as the live runs, so very long lives can use it up. Check the current costs in the [quota calculator](https://developers.google.com/youtube/v3/determine_quota_cost).

## Setting up Facebook automatic mode

1. Create an app at [developers.facebook.com](https://developers.facebook.com/) with the use cases for the Live Video API and for managing a Page.
2. Add the permissions `pages_show_list`, `pages_manage_posts`, `pages_read_engagement`, `publish_video`, and `pages_read_user_content` (for comments).
3. Add a privacy policy URL and switch the app to **Live** mode. While an app is in Development mode, the lives it creates are visible only to people who have a role on the app, not to followers.
4. Get a long-lived Page access token for your Page, from an account that manages the Page.
5. In the app: Settings → Facebook → Automatic mode, then enter the Page ID and the token.

The token stops working if that account's password changes or its access to the Page is removed.

## What has been checked

- 33 unit tests, run against local fake YouTube and Facebook servers. Lint reports no errors.
- Used for real lives on YouTube (login mode) and Facebook (automatic mode) on a Samsung S25+ and S23 Ultra.
- **Not yet checked against the real platforms:** planned lives and comments (added in 1.4.0), and Instagram on a real account.

## Things to know

- Video is always portrait.
- A phone call, or another app taking the camera or microphone, can interrupt the live.
- Swiping the app away from recent apps ends the live.
- Keys and tokens are stored only on the phone, in the app's private storage.
- On phones with aggressive battery saving, set the app's battery use to "Unrestricted".

## Code map

| File | Job |
|---|---|
| `LiveEngine.kt` | Camera, encoder, connections, retry, automatic quality, comment polling |
| `MultiRtmpStream.kt` | One video stream to several RTMP servers |
| `MainActivity.kt` | The main screen |
| `SettingsActivity.kt` | Keys, accounts, quality, language |
| `YtApi.kt`, `YtAuth.kt` | YouTube Data API calls and Google sign-in |
| `FbApi.kt` | Facebook Graph API calls |
| `Planned.kt` | Lives planned for later |
| `InstaActivity.kt` | Instagram helper screen |
| `LiveService.kt` | Keeps the live running in the background |

A guide for the person using the app is in [docs/USER-GUIDE.md](docs/USER-GUIDE.md) (English) and [docs/USER-GUIDE-hi.md](docs/USER-GUIDE-hi.md) (Hindi).

## Credits and license

Streaming is built on [RootEncoder](https://github.com/pedroSG94/RootEncoder) (Apache-2.0).

This project is released under the [MIT License](LICENSE). It is not affiliated with Facebook, YouTube or Instagram.
