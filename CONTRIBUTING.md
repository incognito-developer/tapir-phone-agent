# Contributing to Tapir

**English** · [한국어](CONTRIBUTING.ko.md)

Thank you for your interest. Tapir is maintained by one person in their spare time, so replies may take a few days. Issues, discussions and pull requests may be written in English or Korean.

## Where things go

| You want to… | Go to |
|---|---|
| Report a security problem | [Private report](https://github.com/incognito-developer/tapir-phone-agent/security/advisories/new), never a public issue. See [SECURITY.md](SECURITY.md) |
| Ask how to do something | [Discussions](https://github.com/incognito-developer/tapir-phone-agent/discussions) |
| Report a bug | An issue, with the bug template |
| Share how a model or a phone worked with Tapir | An issue, with the test report template. These are very welcome: only Claude Haiku 5.5 has been tested so far |
| Suggest a feature | An issue, with the feature template. For a large change, please wait for a reply before you write code |

**Never post API keys, passwords or personal data.** Issues are public. Check screenshots and logs before you attach them.

## What Tapir will not do

**Not until a safe way to do it is shown**

- Running a step that needs your approval (buying, sending, deleting, installing, granting permissions, calling) without asking, or an option to turn those checks off.
- Typing passwords, card numbers or other secrets for the user.

For a change in this direction, open an issue with the design before you write code. A pull request that does not explain how it stays safe, and what happens when it fails, will be declined.

**Not at all**

- A server run by the project, analytics, crash reporting, or anything that sends data to the developer.
- Ads or paid features.

## Building and testing

You need a JDK and the Android SDK (API 36). JDK 17 or newer builds the app. The tests need JDK 25 or newer, because three ADB pairing tests use a TLS API that was added in JDK 25. The app runs on Android 12 or newer.

```bash
./gradlew assembleDebug
./gradlew :cloud:test :pilot:test :llm:testDebugUnitTest :app:testDebugUnitTest :hand:testDebugUnitTest :direct:testDebugUnitTest :adb:testDebugUnitTest
```

The same commands run on every pull request. A pull request is merged only when they pass.

The modules are described in the [README](README.md#how-it-is-built). Most logic lives in `pilot` (the step loop and the safeguards) and `cloud` (the provider clients); both are pure Kotlin and can be tested without a phone.

## Rules for code

- **No new third-party libraries.** Apart from first-party Google and JetBrains libraries (AndroidX, Compose, Kotlin, kotlinx) and LiteRT-LM, everything is written in this repository. If you think a dependency is necessary, open an issue first. Every component in the app must also be listed with its licence in [app/oss/licence-rules.txt](app/oss/licence-rules.txt); release builds stop otherwise.
- **Tests come with the change.** A fix includes a test that fails without it. A new behaviour includes tests for it.
- **Safeguards are not weakened.** Changes to approvals, sign-in hand-over, per-app access, limits or what is sent to the provider need a clear reason in the pull request, and tests that show the old protections still hold.
- **Test on a phone** when the change affects what Tapir does on screen, and say in the pull request which phone, Android version, mode (virtual screen or direct control) and model you used.
- Follow the existing style (Kotlin official code style, as set in `gradle.properties`). Keep comments about *why*, not *what*.
- User-facing text goes in `strings.xml` in both English (`values`) and Korean (`values-ko`). If you cannot write one of them, say so in the pull request.

## Code written with AI

Tapir itself was written with the help of an AI model, and contributions made the same way are welcome. You are responsible for every line you submit: read it, understand it, run the tests, and test it on a phone where it matters. Pull requests that look generated and unchecked will be closed.

## Pull requests

- Keep each pull request to one change. Small ones are reviewed faster.
- Describe what changed and why, and how you tested it. The pull request template lists what to include.
- By submitting a contribution, you agree that it is licensed under the [Apache License 2.0](LICENSE), the same as the project.

## Conduct

Be kind and assume good intent. Personal attacks, harassment and discrimination are not accepted, in issues, discussions or pull requests. The maintainer may hide comments, close threads or block accounts that break this.
