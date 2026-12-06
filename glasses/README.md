<p align="center">
  <img src="companion/src/main/res/drawable-nodpi/mochi_mark.png" alt="" width="160">
</p>

<h1 align="center">MoCHI Glasses</h1>

<p align="center">
  A conference assistant on a heads-up display: Rokid AR glasses with an Android phone, or the phone alone.
</p>

<p align="center">
  <img alt="Android 10 or newer" src="https://img.shields.io/badge/Android-10%2B-3DDC84">
</p>

MoCHI Glasses is a research project. Its assistant, **the Guide**, is a voice you talk to. On Rokid AR glasses it hears you, answers in your ear and shows short cards in your view, and the glasses’ camera lets it read and watch what you are looking at. You stay in the conversation or at the poster instead of looking down at a phone. Without glasses, the phone does the same on its own.

<p align="center">
  <img src="docs/images/hud.jpg" alt="Three views through the glasses, with green see-through cards over a conference hall. Plan: the Guide asks whether to add Accessibility in Everyday Life on April 14 to My plan, and waits for a spoken yes or no. Look: a frame scans the poster ahead. Watch: the Visual assistant points out a poster on the right that matches your interests." width="760">
</p>

## What you can do

- **Plan your conference.** Ask for a briefing, find talks by topic or author, learn where and when someone presents, and keep a personal plan.
- **Look once.** Ask what is in front of you, and the Guide reads the poster, slide, name badge or scene, then answers your follow-up questions. Save what matters with your own note.
- **Keep watching.** Tell the Visual assistant what to look for, such as posters that match your interests, people nearby or one person you hope to meet, and it speaks up when it sees one. Change the goal any time by saying so.
- **Meet people.** The Guide finds a person’s work in the program and keeps a list of people to meet.
- **Talk your way.** Talk hands-free and interrupt at any time, or use two-finger gestures on the touchpad. Short sounds tell you what the Guide is doing.
- **Pick up where you left off.** The Guide learns your interests as you talk. Conversations and saved readings stay on your phone, so you can review or continue them later.

Every reply is spoken and every state has a sound, so you can use it without looking. The phone app works with TalkBack, follows your font size, and has light, dark and high-contrast themes.

The phone app keeps your plan, starts the camera tasks and holds your settings.

<p align="center">
  <img src="docs/images/plan.png" alt="My plan: the sessions you planned, by day, with overlapping sessions marked" width="240">
  <img src="docs/images/glasses.png" alt="The Glasses tab: Look once and Keep watching, each a large button above a list of specific requests, in the dark theme" width="240">
  <img src="docs/images/settings.png" alt="Settings, grouped into Conference, You, Guide and Device" width="240">
</p>

## Get started

### What you need

- An Android phone with Android 10 or newer.
- Optional: Rokid AR glasses (Android 12 or newer) paired with the phone over Bluetooth.
- An OpenAI API key for the Guide. For the Visual assistant, a Gemini API key as well.

### Install

1. Download the phone and glasses APKs from the latest [release](https://github.com/MoCHI-apps/MoCHI-apps-dev/releases), or build them yourself as described under [Build](#build).
2. Install the phone APK on your phone.
3. For glasses, install the glasses APK with `adb install`, and pair the glasses with your phone in Bluetooth settings.

### Set up

1. **On the phone,** open MoCHI Glasses and choose **Practice with my glasses**, or **I'll use my phone only**.
2. **On the glasses** (skip this with the phone only), open **MoCHI Glasses HUD** from the app list and follow its three steps: allow Bluetooth, the camera and the microphone; let the HUD show its cards; choose your phone. On Rokid glasses, the second step turns on **MoCHI Glasses HUD cards** in Accessibility settings.
3. **Back on the phone,** setup connects to the glasses, lets you choose a voice and a talk style, and then offers a hands-on practice of about eight minutes that teaches every gesture and sound. You can skip it and repeat it later under **Settings → Guided practice**.
4. **Finish on the home screen.** It lists what is left: add your OpenAI key, and choose your conference so the Guide knows the program. Add a Gemini key under **Settings → Model services** for the Visual assistant. Keys are encrypted with the Android Keystore and stay on your phone. To look around first, choose **Try sample answers first**: the Guide then replies with built-in examples, without a key.

### Talking to the Guide on glasses

| Talk style | How it works |
| --- | --- |
| **Hands-free** (default) | Hold two fingers on the touchpad until the rising tone, then just talk. Pause to send, talk over the Guide to interrupt, and answer its questions with yes or no. |
| **Tap to talk** | Tap with two fingers to talk and again to send. Swipe forward for yes and back for no. Suited to loud rooms. |

Change the talk style under **Settings → Voice and conversation**. Every state has a sound; **Interaction sounds** on the same page plays each one.

## Privacy

- Conversations, photos, notes and your plan are stored only on your phone. **Settings → Data and storage** exports or clears them.
- To answer you, what you say, the photos you ask about and your personal context are sent to the model providers you set up: OpenAI, and Google Gemini for the Visual assistant.
- The conference program comes from the ACM SIGCHI program service.

## For developers

### Build

You need JDK 17 and Android SDK Platform 35. Open the repository in Android Studio, or build from the command line:

```sh
./gradlew :phone:assembleDebug :app:assembleDebug
```

The debug APKs are written to `phone/build/outputs/apk/debug/` and `app/build/outputs/apk/debug/`. A new debug install starts with sample answers; add `-PcompanionLive=true` to start it with the live Guide, as release builds do. Optional service settings are listed in [`local.properties.example`](local.properties.example).

### Test

```sh
./gradlew :companion:testDebugUnitTest :app:testDebugUnitTest   # JVM unit tests
./gradlew :companion:connectedDebugAndroidTest                    # on a connected phone
```

### Project layout

| Module | Contents |
| --- | --- |
| [`phone/`](phone) | The installable phone app: manifest, launcher icon and window theme |
| [`companion/`](companion) | The phone app itself: the Compose interface, the Guide, the conference program, the guided practice and local storage |
| [`app/`](app) | The glasses app: HUD, touchpad gestures, camera, microphone and speech |
| [`shared/`](shared) | Code used on both devices: the Bluetooth link, audio, interaction sounds and HUD cards |
| [`scripts/`](scripts) | Tools for copying and compressing glasses recordings |

The phone interface is built from shared components in [`Design.kt`](companion/src/main/java/org/mochiapps/glasses/companion/Design.kt). Its icons are Material Icons, copied into [`MochiIcons.kt`](companion/src/main/java/org/mochiapps/glasses/companion/MochiIcons.kt).

### Documentation

- [The camera](docs/camera.md): one look or the Visual assistant, and how the Guide chooses.
- [Hands-free conversation](docs/hands-free.md): voice turn-taking, interruptions and the sounds.
- [Guided practice](docs/wizard.md): the onboarding curriculum and how it is tested.
- [Staying connected](docs/connection.md): how the phone and glasses reconnect, and what to do when they cannot.
- [Integration names](docs/rename-inventory.md): identifiers that must not change.

## License

Copyright © 2026 MoCHI Glasses contributors.

MoCHI Glasses is free software: you can redistribute it and/or modify it under the terms of the [GNU Affero General Public License, version 3](LICENSE) (AGPL-3.0-only), as published by the Free Software Foundation. It is distributed in the hope that it will be useful, but without any warranty; without even the implied warranty of merchantability or fitness for a particular purpose. See the license for details.

If you distribute a modified version, or let people use one over a network, you must offer them its source code under the same license.

Third-party components and their licenses are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md); the phone app shows them under **Settings → Open-source licenses**.
