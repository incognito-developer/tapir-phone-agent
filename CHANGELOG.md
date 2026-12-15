# Changelog

**English** · [한국어](CHANGELOG.ko.md)

Notable changes to Tapir. Versions follow [semantic versioning](https://semver.org/); while the version is 0.x, any release may change behaviour or settings.

Downloads are on the [releases page](https://github.com/incognito-developer/tapir-phone-agent/releases). Every release is signed with the same key (certificate SHA-256 `3a02fdf3063141e76e462aa756d94bf142b6ddba0a974ef31a00d9a099f8f89f`) and installs over the previous one.

## [Unreleased]

### Changed

- Build tools and libraries updated: Gradle 9.9.4, Android Gradle Plugin 9.5.3, Kotlin 2.5.0, kotlinx-serialization 1.13.0, and kotlinx-coroutines declared as 1.11.0 (the version the app already used). No change in behaviour is intended.

## [0.1.1] - 2026-12-02

### Changed

- Terms of use, Article 17(4) item 4: it now also names a third-party service refusing to run, or restricting an account, because Tapir is installed or running or because a permission it uses is turned on. Because the terms changed, everyone is asked to agree again at the first launch of this version.
- Terms of use, Article 17(4) item 9 (new): damage from using the app without verifying the published source code, including damage from errors or security vulnerabilities in the app and from a third party's intrusion into the repository or the official release. The source is public so that anyone can verify it, and the official release is provided for convenience.
- The summary on the first-launch terms screen: point 4 now names damage caused by what the agent does and damage from installing the app. A new point 5 says that the source is public and can be built by anyone, that the installation file is provided for convenience and is not guaranteed to be free of errors or security vulnerabilities, and that the developer is not liable for damage from using it without checking the code or from the repository or the installation file being hacked; it asks the user to check the code before installing or using the app. A new point 6 says that apps and services that forbid automated use may refuse to run or restrict an account, and that this is the user's responsibility.
- README: the risks name account suspension and apps that refuse to run. The install section says what point 5 of the consent summary says (the source is public, the installation file is provided for convenience without warranty, no liability for damage from a hack, and a request to check the code first), and the risks point to it. The contribution guide separates what is declined until a safe way to do it is shown from what is not done at all.

### Added

- Contribution guide, security policy, issue and pull request templates, and automatic tests for every pull request.
- README: a "Known limits" section. Results depend on the model, Tapir does not work in apps that protect their screen or refuse to run, and an on-device model may not run on a given phone (it uses about 5 GB of memory, and from Android 17 each app has a memory limit; this is untested on a phone that has the limit). These are not bugs.

## [0.1.0] - 2026-11-30

The first public pre-release.

### Added

- Two ways of working: a virtual screen that Tapir uses on its own while you watch it in a small window (Wi-Fi and Wireless debugging), and direct control of your screen through an accessibility service.
- Cloud model providers with your own API key (Claude, OpenAI, Gemini, OpenAI-compatible servers) and on-device models with LiteRT-LM.
- Safeguards: approval cards for risky steps such as buying, sending or deleting; hand-over of the screen for sign-ins, and no typing into password fields; access set for each app, where an app you have not decided on is asked about first, and system settings, app stores and finance apps start as forbidden.
- Limits: a token budget for each task, a token limit and an estimated spending limit per day and per billing cycle, and a usage ledger.
- Terms of use and data notice on first launch, in English and Korean.

### Tested

- A Samsung phone with Android 16 (One UI 8), with Claude Haiku 5.5 (low effort). Other models and providers are experimental.

[Unreleased]: https://github.com/incognito-developer/tapir-phone-agent/compare/v0.1.1...HEAD
[0.1.1]: https://github.com/incognito-developer/tapir-phone-agent/releases/tag/v0.1.1
[0.1.0]: https://github.com/incognito-developer/tapir-phone-agent/releases/tag/v0.1.0
