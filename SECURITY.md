# Security policy

**English** · [한국어](SECURITY.ko.md)

Tapir operates other apps on your phone, so a flaw in it can do real harm. Thank you for reporting one privately.

## How to report

**Please do not open a public issue for a security problem.** Report it privately here:

**https://github.com/incognito-developer/tapir-phone-agent/security/advisories/new**

Only you and the maintainer can see the report. You need a GitHub account, but you do not need to share an email address.

- Describe what happens, the steps to reproduce it, and the app version, Android version and device.
- **Never include API keys, passwords or personal data**, in the report or in screenshots and logs. Replace them with placeholders.
- Tapir is maintained by one person in their spare time. A first reply may take a few days. Please give a reasonable time for a fix before you publish anything.

Once a fix is released, the advisory is published with credit to you, unless you ask not to be named.

## What counts as a security problem

For example:

- A step that should need your approval (such as buying, sending or deleting) runs without it, a sign-in is not handed over to you, or another safeguard can be bypassed.
- An API key, a conversation or a screen picture is sent somewhere other than the model provider and host you configured.
- Another app on the phone can control Tapir, read its data, or use the helper process that runs with shell privileges on the virtual screen.
- Content shown on screen (a web page, a message) can make Tapir act against your request in a way the safeguards should have stopped.

Things that are **not** security problems: the model misreading a screen or making an ordinary mistake (a [known limit](README.md#known-limits); a test report is welcome), charges from your own model provider, and problems that need someone who already has full control of your unlocked phone.

## Supported versions

Only the latest release is supported. Fixes are not backported.
