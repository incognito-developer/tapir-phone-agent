<div align="center">

<img src="docs/images/icon.png" width="112" alt="Tapir icon">

# Tapir: Phone Agent

**Tell your phone what you want done. An AI operates your apps for you, and asks before anything that matters.**

<a href="README.md"><img src="https://img.shields.io/badge/English-1f2328?style=for-the-badge" alt="English"></a>
<a href="README.ko.md"><img src="https://img.shields.io/badge/%ED%95%9C%EA%B5%AD%EC%96%B4-8c959f?style=for-the-badge" alt="한국어"></a>

<img src="https://img.shields.io/badge/Android-12%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 12 or newer">
<img src="https://img.shields.io/badge/Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin">
<img src="https://img.shields.io/badge/server-none-555555?style=flat-square" alt="No server">
<a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache%202.0-0969da?style=flat-square" alt="Apache License 2.0"></a>
<img src="https://img.shields.io/badge/status-experimental-bf8700?style=flat-square" alt="Status: experimental">

[Terms of use](store/terms-en.md) · [Privacy policy](store/privacy-policy-en.md) · [Risks](#risks) · [Known limits](#known-limits) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)

</div>

<br>

<p align="center">
  <img src="docs/images/demo.gif" width="300" alt="Screen recording: asked to send a friendly hello text, Tapir opens Messages on its own screen, types a greeting, asks before sending, and reports back">
</p>

<table align="center">
  <tr>
    <td align="center" width="33%"><img src="docs/images/screen-working.png" width="220" alt="Tapir working in Messages on its virtual screen, shown in a small window over the chat"></td>
    <td align="center" width="33%"><img src="docs/images/screen-approval.png" width="220" alt="Tapir asking for approval before sending the text, with a picture of the screen"></td>
    <td align="center" width="33%"><img src="docs/images/screen-report.png" width="220" alt="Tapir reporting that the text failed to send and that it stopped without resending"></td>
  </tr>
  <tr>
    <td align="center"><b>1. It works</b><br><sub>in Messages, on its own screen</sub></td>
    <td align="center"><b>2. It asks</b><br><sub>before sending, with a picture</sub></td>
    <td align="center"><b>3. It reports</b><br><sub>what happened, without retrying</sub></td>
  </tr>
</table>

<p align="center"><sub>Asked to "send a friendly hello text", Tapir works in Messages on its own screen, writes the greeting, asks before sending, and reports back. Recorded with a fictional number, so nothing was delivered. The model was Claude Haiku 5.5 with low effort. Parts of the recording are sped up.</sub></p>

> [!WARNING]
> **Experimental.** Tapir has been used on one phone so far (a Samsung phone on Android 16, One UI 8). It is a personal project, not a finished product. An agent that operates your phone can make mistakes: read [Risks](#risks) before you try it, and watch it while it works.
>
> **Tested model: Claude Haiku 5.5 (low effort) only.** The other models and providers are included as experimental features. If something goes wrong with one, please [open an issue](https://github.com/incognito-developer/tapir-phone-agent/issues). Issues are public, so do not post API keys or personal information.

## Why Tapir

- **On the phone alone.** No PC, no companion server, no account with us. You bring your own API key, or a model that runs on the phone.
- **It asks first.** Buying, sending, deleting, installing, granting permissions and calling need your OK.
- **You stay in charge.** You watch every task, can stop it at any moment, and decide which apps it may touch.

## Two ways of working

| | Virtual screen | Direct control |
|---|---|---|
| **Where Tapir works** | A second, invisible screen, which you watch in a small window | The screen in front of you |
| **Your own screen** | Not taken over. You can take over the task and hand it back | Taken over until the task ends |
| **What it needs** | Wi-Fi and Android's Wireless debugging. Tapir pairs with it by itself, on the phone | Tapir's accessibility service. No Wi-Fi needed |

## What it does

- **Your choice of model.** Claude, OpenAI and Gemini, each in its own API format; any server that speaks the OpenAI format; or a model that runs on the phone (LiteRT-LM, marked Labs). Only Claude Haiku 5.5 has been tested so far; the rest are experimental.
- **It asks first.** You can approve a whole task for one app, but steps that mention payment are asked every time.
- **It does not log in for you.** When a step looks like a sign-in, Tapir hands the screen to you. It does not type into password fields.
- **Per-app access.** For each app you choose: ask every time, allow for this conversation, always allow, or never. Finance apps start as never.
- **Limits.** A token budget per task, and a token limit and an estimated spending limit per day and per billing cycle.
- **Ways to stop.** A Stop button in the notification, a pause when the screen turns between looking and tapping, and a pause when Tapir has waited for you for three minutes with no Tapir window open.

## How it works

```mermaid
%%{init: {"sequence": {"mirrorActors": false}}}%%
sequenceDiagram
    autonumber
    actor U as You
    participant T as Tapir<br/>(on your phone)
    participant M as Model<br/>(provider you chose,<br/>or on-device)
    participant A as Other app<br/>(virtual screen or<br/>direct control)

    U->>T: Type a request in the chat
    loop Until the task is done
        T->>A: Look at the screen
        Note over T,A: Forbidden apps are not captured
        T->>M: Request, conversation and screen
        M-->>T: Next action and what it is about to do
        T->>T: Check per-app access, limits and password fields
        alt Allowed
            T->>A: Tap, type or scroll
        else Needs your OK (buying, sending, deleting and so on)
            T->>U: Ask, with a picture of the screen
            U-->>T: Approve or decline
            T->>A: Act only if you approved
        else Looks like a sign-in
            T->>U: Hand the screen to you
            U-->>T: Sign in yourself, then hand it back
        else Not allowed
            T->>M: Refuse, and tell the model why
        end
    end
    T->>U: Report what happened
    Note over U,A: You watch the whole time and can stop at any step
```

In words:

1. **You ask** in the chat, in your own words.
2. **Tapir looks** at the screen of the app it is working in. Screens of apps you set to Forbidden are not captured.
3. **The model decides** the next action from your request, the conversation so far and the screen, and says what it is about to do.
4. **Tapir checks** that action against your settings: which apps it may use, the limits, and whether the field is a password field.
5. **Then it acts, asks or stops.** Safe steps run at once. Steps that buy, send, delete, install, grant permissions or call wait for your OK. Sign-ins are handed to you. Anything not allowed is refused, and the model is told why.
6. **It repeats** until the task is done, then reports back. You can stop it at any step.

## What leaves your phone

- Tapir has no server, and the app is not built to send anything to the developer.
- Each step sends your request, the conversation and a picture or a text reading of the screen to the model provider you chose, and to nobody else. What that provider keeps is governed by its own terms.
- Screenshots are not stored on the phone. Conversations, task records and the usage ledger are kept in the app's private storage until you delete them, and are excluded from backups.
- API keys are encrypted with the Android Keystore and are sent only to the host you configured.

The [privacy policy](store/privacy-policy-en.md) has the details.

## Getting started

### Install

The app needs Android 12 or newer on a 64-bit ARM phone (arm64-v8a).

Tapir's source code is public, and you can build it yourself ([Build from source](#build-from-source)). The installation file is provided for convenience. It is not guaranteed to be free of errors or security vulnerabilities. Unless the developer acted with intent or gross negligence, the developer is not liable for damage from using it without checking the code, or from the repository or the installation file being hacked (Article 17 of the [terms of use](store/terms-en.md)). Please check the code in the repository before you install or use it.

1. Download `tapir-<version>.apk` from [Releases](https://github.com/incognito-developer/tapir-phone-agent/releases).
2. Open the file on the phone and allow installs from that app when Android asks. Play Protect may warn you about an unknown app, because it did not come from a store.
3. To update, install the new APK over the old one. Every release is signed with the same key, so your settings and conversations stay.

<details>
<summary><b>Checking the download</b></summary>

The SHA-256 of the APK is listed in `SHA256SUMS.txt` in the same release. The APK is signed with a certificate whose SHA-256 fingerprint is:

```
3a02fdf3063141e76e462aa756d94bf142b6ddba0a974ef31a00d9a099f8f89f
```

```bash
sha256sum -c SHA256SUMS.txt
apksigner verify --print-certs tapir-<version>.apk
```

</details>

### Set up

1. Agree to the terms of use, then choose how Tapir works: virtual screen or direct control.
2. For the virtual screen, turn on Wireless debugging in Developer options and follow the pairing steps in the app. For direct control, turn on Tapir's accessibility service. On Android 13 and newer, an app installed from a file must first be allowed: open Tapir's App info, tap ⋮ and choose **Allow restricted settings**.
3. In Settings, choose a model provider and enter your API key, or download an on-device model.
4. Type a request in the chat, and watch the screen while Tapir works.

### Build from source

You need a JDK (17 or newer) and the Android SDK (API 36).

```bash
./gradlew assembleDebug
```

A debug build is signed with a different key from the releases, so it cannot be installed over a release. Uninstall the other one first, which deletes its data.

<details>
<summary><b>Running the tests</b></summary>

The tests need JDK 25 or newer: three ADB pairing tests use a TLS API that was added in JDK 25.

```bash
./gradlew :cloud:test :pilot:test :llm:testDebugUnitTest :app:testDebugUnitTest :hand:testDebugUnitTest :direct:testDebugUnitTest :adb:testDebugUnitTest
```

</details>

## Risks

- **It can do the wrong thing.** Models misread screens and misunderstand requests. Tapir asks before risky steps, but the check relies on what the model says it is about to do, and it will miss cases. Watch what it does, especially in apps where a tap has consequences.
- **You pay for the model.** Every step is a request to your provider. Set the limits before a long task.
- **Screens are sent to the provider.** Whatever is visible in the app Tapir is operating goes to the model, including other people's messages and your personal data.
- **Other apps' terms and account suspension.** Some apps and sites forbid automated use. Whether you may use Tapir with a given app is for you to check. A service may refuse to run, or restrict or suspend your account, because Tapir was used, or merely because it is installed or its permissions are turned on. The developer is not responsible for that (Articles 12 and 17 of the [terms of use](store/terms-en.md)).
- **Shell privilege.** The virtual screen uses Wireless debugging, a developer feature that gives the helper process more access than a normal app has.
- **Source code and the installation file.** The installation file is provided for convenience, without warranty. See [Install](#install).

Tapir is provided as is, without warranty of any kind. See the [licence](LICENSE). Before using the app, please also read the [terms of use](store/terms-en.md) and the [privacy policy](store/privacy-policy-en.md).

## Known limits

These are expected behaviour, not bugs.

- **Results depend on the model.** The weaker the model, the more often it misreads a screen, repeats the same action or stops early. Tapir passes the screen to the model and checks the action it chooses; it cannot make the model's judgement better.
- **It does not work in apps that protect their screen.** Apps that block screenshots, such as banking and payment apps and some messaging and video apps, look like a black screen to Tapir. Tapir says that it cannot see the screen and stops. It does not work around this protection.
- **Some apps refuse to run.** Some apps do not run while Developer options or an accessibility service is on, and some do not open on the virtual screen. Tapir does not hide these settings from apps.
- **An on-device model may not run on your phone.** One model uses about 5 GB of memory. When memory runs short, Android closes the model, Tapir, or the app being worked on. From Android 17, each app has a memory limit that depends on the phone's total memory, and an app over the limit is slowed down or closed. The "fits this phone" note in the model list in Settings does not take this limit into account, and Tapir has not been tested on a phone that has it. Please check for yourself that the model runs. Even where it runs, it is much slower and less accurate than the API choices.

A test report about such a case still helps, but it will not be handled as a bug.

## How it is built

Everything is written in Kotlin in this repository. Apart from first-party Google and JetBrains libraries (AndroidX, Compose, the Kotlin standard library, kotlinx.coroutines, kotlinx.serialization) and Google's LiteRT-LM for on-device models, there are no third-party dependencies: the ADB client (pairing, TLS, the wire protocol), the HTTP and server-sent-events clients for the three providers, and the screen reading are all in this code.

<details>
<summary><b>Modules</b></summary>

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

</details>

About 51,000 lines of Kotlin and 23,000 lines of tests (about 1,300 unit tests).

## How this was made

Tapir was designed and directed by one developer and written with AI assistance (Claude). The developer decided what to build, tested each build on a phone and reported what went wrong; the code and tests were written and verified with the model.

## Contributing

Tapir is maintained by one person in their spare time, so replies may take a few days.

- **Questions and ideas:** [Discussions](https://github.com/incognito-developer/tapir-phone-agent/discussions).
- **Bugs, and how a model or a phone worked for you:** [issues](https://github.com/incognito-developer/tapir-phone-agent/issues/new/choose). Reports on models other than Claude Haiku 5.5 are especially welcome.
- **Security problems:** a [private report](https://github.com/incognito-developer/tapir-phone-agent/security/advisories/new), never a public issue. See [SECURITY.md](SECURITY.md).
- **Code:** read [CONTRIBUTING.md](CONTRIBUTING.md) first. Changes are listed in [CHANGELOG.md](CHANGELOG.md).

## If you use Tapir

You are free to use, change and ship this code within the licence. If you build something on it, I would appreciate a credit on an About or credits screen: "Built on Tapir by incognito-developer" with a link to https://github.com/incognito-developer. This is a request, not a condition.

## Licence

Copyright 2026 incognito-developer. Licensed under the [Apache License, Version 2.0](LICENSE); see also [NOTICE](NOTICE). Files that come from other projects are listed in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

Tapir is an independent project. It is not affiliated with or endorsed by Anthropic, OpenAI, Google or Samsung. Claude, OpenAI, Gemini, Android and Galaxy are trademarks of their owners.
