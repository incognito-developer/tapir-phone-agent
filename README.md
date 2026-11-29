# Tapir: Phone Agent

Tapir is an Android app in which an AI model operates the other apps on your phone for you. You type what you want done; Tapir looks at the screen, taps, types and scrolls, and asks you before anything that costs money or cannot be undone.

It runs on the phone alone. There is no PC, no companion server and no account with us: you bring your own API key (or a model that runs on the phone).

한국어 설명은 [README.ko.md](README.ko.md)에 있습니다.

<p align="center">
  <img src="docs/images/demo.gif" width="300" alt="Screen recording: asked to send a friendly hello text, Tapir opens Messages on its own screen, types a greeting, asks before sending, and reports back">
</p>

<p align="center">
  <img src="docs/images/screen-working.png" width="240" alt="Tapir working in Messages on its virtual screen, shown in a small window over the chat">
  <img src="docs/images/screen-approval.png" width="240" alt="Tapir asking for approval before sending the text, with a picture of the screen">
  <img src="docs/images/screen-report.png" width="240" alt="Tapir reporting that the text failed to send and that it stopped without resending">
</p>

<p align="center"><sub>Asked to "send a friendly hello text", Tapir works in Messages on its own screen, writes the greeting, asks before sending, and reports back. Recorded with a fictional number, so nothing was delivered.</sub></p>

> **Status: experimental.** Tapir has been used on one phone so far (a Samsung phone on Android 16, One UI 8). It is a personal project, not a finished product. An agent that operates your phone can make mistakes; read [Risks](#risks) before you try it.

## What it does

- **Two ways of working.**
  - *Virtual screen*: Tapir works on a second, invisible screen, so your own screen is not taken over. You watch it in a small window while it works, and can take over and hand back. This needs Wi-Fi and Android's Wireless debugging, which Tapir pairs with by itself, on the phone.
  - *Direct control*: Tapir operates the screen you are looking at, through an accessibility service. No Wi-Fi is needed, but you cannot use the phone meanwhile.
- **Your choice of model.** Claude, OpenAI and Gemini, each in its own API format; any server that speaks the OpenAI format; or a model that runs on the phone (LiteRT-LM, marked Labs).
- **It asks first.** Buying, sending, deleting, installing, granting permissions and calling need your OK. You can approve a whole task for one app, but steps that mention payment are asked every time.
- **It does not log in for you.** When a step looks like a sign-in, Tapir hands the screen to you. It does not type into password fields.
- **Per-app access.** For each app you choose: ask every time, allow for this conversation, always allow, or never. Finance apps start as never.
- **Limits.** A token budget per task, and a token limit and an estimated spending limit per billing cycle.
- **You stay in charge.** A Stop button in the notification, a pause when the screen turns between looking and tapping, and a pause when Tapir has waited for you for three minutes with no Tapir window open.

## What leaves your phone

- Tapir has no server, and the app is not built to send anything to the developer.
- Each step sends your request, the conversation and a picture or a text reading of the screen to the model provider you chose, and to nobody else. What that provider keeps is governed by its own terms.
- Screenshots are not stored on the phone. Conversations, task records and the usage ledger are kept in the app's private storage until you delete them, and are excluded from backups.
- API keys are encrypted with the Android Keystore and are sent only to the host you configured.

## How it is built

Everything is written in Kotlin in this repository. Apart from first-party Google and JetBrains libraries (AndroidX, Compose, the Kotlin standard library, kotlinx.coroutines, kotlinx.serialization) and Google's LiteRT-LM for on-device models, there are no third-party dependencies: the ADB client (pairing, TLS, the wire protocol), the HTTP and server-sent-events clients for the three providers, and the screen reading are all in this code.

| Module | What it is |
|---|---|
| `app` | The app: chat, settings, the agent screen, notifications, storage |
| `pilot` | The step loop: prompt, tools, approvals, limits, pauses. Pure Kotlin |
| `cloud` | Clients for Claude, OpenAI, Gemini and OpenAI-compatible servers. Pure Kotlin |
| `llm` | On-device models with LiteRT-LM: download, storage, generation |
| `adb` | An ADB client that runs on the phone: Wireless debugging pairing and connection |
| `hand` | The helper process that runs with shell privilege: virtual display, input, screen reading |
| `direct` | Direct control through an accessibility service |
| `lab-*` | Small test apps used while building each layer |

About 51,000 lines of Kotlin and 23,000 lines of tests (about 1,200 unit tests).

## Build

You need a JDK (17 or newer) and the Android SDK (API 36).

```bash
./gradlew assembleDebug
```

```bash
./gradlew :cloud:test :pilot:test :llm:testDebugUnitTest :app:testDebugUnitTest :hand:testDebugUnitTest :direct:testDebugUnitTest
```

The app needs Android 12 or newer. There is no prebuilt APK yet.

## Set up

1. Install the app and choose how Tapir works: virtual screen or direct control.
2. For the virtual screen, turn on Wireless debugging in Developer options and follow the pairing steps in the app. For direct control, turn on Tapir's accessibility service.
3. In Settings, choose a model provider and enter your API key, or download an on-device model.
4. Type a request in the chat.

## Risks

- **It can do the wrong thing.** Models misread screens and misunderstand requests. Tapir asks before risky steps, but the check relies on what the model says it is about to do, and it will miss cases. Watch what it does, especially in apps where a tap has consequences.
- **You pay for the model.** Every step is a request to your provider. Set the limits before a long task.
- **Screens are sent to the provider.** Whatever is visible in the app Tapir is operating goes to the model, including other people's messages and your personal data.
- **Other apps' terms.** Some apps and sites forbid automated use. Whether you may use Tapir with a given app is for you to check.
- **Shell privilege.** The virtual screen uses Wireless debugging, a developer feature that gives the helper process more access than a normal app has.

Tapir is provided as is, without warranty of any kind. See the [licence](LICENSE). Before using the app, please also read the [terms of use](store/terms-en.md) and the [privacy policy](store/privacy-policy-en.md).

## How this was made

Tapir was designed and directed by one developer and written with AI assistance (Claude). The developer decided what to build, tested each build on a phone and reported what went wrong; the code and tests were written and verified with the model.

## If you use Tapir

You are free to use, change and ship this code within the licence. If you build something on it, I would appreciate a credit on an About or credits screen: "Built on Tapir by incognito-developer" with a link to https://github.com/incognito-developer. This is a request, not a condition.

## Licence

Copyright 2026 incognito-developer. Licensed under the [Apache License, Version 2.0](LICENSE); see also [NOTICE](NOTICE). Files that come from other projects are listed in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

Tapir is an independent project. It is not affiliated with or endorsed by Anthropic, OpenAI, Google or Samsung. Claude, OpenAI, Gemini, Android and Galaxy are trademarks of their owners.
