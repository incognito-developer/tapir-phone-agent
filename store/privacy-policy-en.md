# Tapir Privacy Policy

Effective date: 29 November 2026 (UTC)

This is a translation of the Korean privacy policy. If the two differ, the Korean version applies.

Tapir: Phone Agent ("the app") lets an AI carry out tasks you give it in chat by looking at your phone's screen and operating it. This policy explains what information the app handles, where it is stored and where it is sent.

## Summary

- The app is not built to send your information to the developer. The app has no developer-run server.
- Your conversation and screen captures are sent to the AI service you chose, with your own API key.
- Everything else is stored on your phone, and you can delete it at any time.
- The AI can make mistakes. If the agent opens an app or screen you did not intend, a capture of that screen may be sent to the AI service too. Keep an eye on the screen while a task runs.

## 1. Information that reaches the developer

The app is not built to send anything to the developer. The app has no developer-run server, no sign-up or account, and no advertising, analytics or crash-reporting tools. Nor does the app have any function that sends your conversations, screens, API key or usage records to the developer.

Nor is the app built to contact GitHub or the developer to check for updates or for any other reason.

### GitHub

The app's source code and installation files are published in a GitHub repository (https://github.com/incognito-developer/tapir-phone-agent).

- When you view the repository or download an installation file, GitHub may receive connection information such as your IP address. That information is handled under GitHub's policies.
- GitHub shows the developer aggregate statistics such as download counts per installation file and repository visit counts. The developer cannot tell from these who downloaded the app.
- What you do on GitHub yourself, such as opening an issue or starring the repository, is public together with your GitHub account name, and the developer can see it too.
- GitHub: https://docs.github.com/site-policy/privacy-policies/github-general-privacy-statement

## 2. Information sent to the AI service you choose

The app gives your task to the AI you chose in Settings. What leaves your phone depends on that choice.

- Claude: sent to Anthropic's servers (api.anthropic.com).
- OpenAI: sent to OpenAI's servers (api.openai.com).
- Gemini: sent to Google's servers (generativelanguage.googleapis.com).
- OpenAI-compatible server: sent to the server at the address you typed in.
- On-device model: your conversation and screen are not sent; everything is processed on the phone. The connection made when downloading a model file is explained under "Downloading an on-device model" below.

What is sent:

- Your requests and the earlier content of that conversation
- Screenshots of the screen the agent is working on. A screenshot can contain everything visible on that screen.
- The task's progress log (which actions were taken and how they turned out)
- The names of apps (including package names) when needed: the installed apps whose names match an app the agent was asked to open, and an app the agent may not use or that you declined to let it use
- When typing, the kind of input field (single-line, multi-line, or whether it is a password field). The text already in the field is not sent separately.

The app is built to work as follows:

- Your conversation and screen captures are sent when you start a task or send a message.
- Apart from that, when the app starts, when you open Settings, and when you change the AI, the API key or the server address there, the app asks the AI service you chose for its model list and sends your API key with it to check the key. When you check the connection in Settings, a short test request may be sent too. No conversation or screen content is sent then.
- While you operate the screen yourself (for example after a login screen is handed to you), no screenshot is taken or sent.
- Screens of apps you set to "Forbidden" are not captured. Finance apps, system settings and app-install apps stay forbidden until you change them. Finance apps are recognised by name, so some may be missed; please check yours in Settings. When a small window of a forbidden app (a handle, a floating button and the like) sits on top of another screen, the rest of that screen may be captured with that area covered, depending on your setting.
- The agent does not type into fields marked as password fields.
- Data is sent with your own API key and is handled under that AI service's terms and privacy policy.
  - Anthropic: https://www.anthropic.com/legal/privacy
  - OpenAI: https://openai.com/policies/privacy-policy
  - Google (Gemini API): https://ai.google.dev/gemini-api/terms
- Anthropic's, OpenAI's and Google's servers may be located outside your country (for example in the United States). Choosing these services means the data above is transferred there.
- Transfers to internet addresses are always encrypted (HTTPS). If you connect an OpenAI-compatible server on your home or office network over http://, the data is sent unencrypted, and the app shows a warning.

### Limits and cautions

The above describes how the app is built to work; it is not a guarantee that it always works that way. Errors in the app, failures to recognise a screen, and the AI model's limits or hallucinations (judgements that do not match the facts) can make it behave differently.

- The agent may open an app or screen that neither you nor the developer intended, and a capture of that screen may be sent to the AI service.
- The app may fail to recognise a forbidden app's window or a password field.
- Other people's information visible on screen can be captured and sent as well.
- Notifications and pop-ups that appear on screen during a task (text-message verification codes, messenger previews, banking alerts and so on) can be captured and sent too. It is best to turn on Do Not Disturb while a task runs.

It is best not to start a task on a screen that shows sensitive information. Keep an eye on the screen while a task runs, and stop it at once if you see an action you did not intend.

### Downloading an on-device model (Hugging Face)

To use an on-device model, its file has to be downloaded first. Only when you start a download in Settings does the app contact the model host: Hugging Face (huggingface.co) or the address you typed.

- The server you connect to may receive connection information such as your IP address and the file requested. How that information is handled is governed by the policy of whoever runs that server.
  - Hugging Face: https://huggingface.co/privacy
  - An address you typed in: that website's privacy policy
- The app does not send your conversation, screen content or API key in this process.
- The downloaded model file is stored in Tapir's private storage on your phone (excluded from backup), and is removed when you delete it in Settings or uninstall the app.
- When you pick a model file that is already on your phone, Android's file picker is used and the app reads only the file you picked. No connection is made then.

## 3. Information stored on your phone

The following is stored in the app's private storage on your phone, which Android keeps other apps from accessing. It is set to be excluded from cloud backup and device-to-device transfer. If the phone's security is compromised (rooting, malware, someone else using your unlocked phone and so on), this protection may not hold.

- API key: encrypted with the Android Keystore; only the last 4 characters are shown.
- Conversations: each conversation is stored separately: the chat, the context sent back to the AI, and the state needed to continue an interrupted task. This can include what the AI wrote about the screen. Screenshots are not stored.
- Conversation list: per conversation, its title (the first line of your first request, at most 60 characters), start and latest times, task count, token count and estimated cost.
- Task history: per task, its title (the first line of your request), the conversation it belongs to, the AI and working mode used, duration, step count, token count, estimated cost and outcome. No screen content.
- Notification list: the text of what the agent asked you and of task-finished or task-paused notices, and the conversation each belongs to.
- Usage ledger: per day, token counts and estimated cost (used for the limits). No conversation or screen content.
- Settings: chosen AI, per-app permission levels, working mode, limits, the prices you entered and similar.

The app does not store passwords separately. However, if you type a password into the chat yourself, it is stored on your phone as part of that conversation and may be sent to the AI service you chose. It is best not to type passwords into the chat.

For troubleshooting, the app writes operation records (app package names, the kind of action and its outcome) to the phone's system log. It is built not to record conversation or screen content, and the app does not send this log off the phone.

## 4. Accessibility service

The Android accessibility service is used only if you turn on "Direct control". It is used to:

- capture the screen, perform taps, swipes and text entry, and press Back and Home for the task you gave;
- read the list of on-screen elements (including their text) on the phone, in order to find input fields and to make sure nothing is typed into password fields. This list is not sent off the phone;
- check which app each window on screen belongs to, so that forbidden apps are neither read nor operated;
- detect your touch during a task, so the agent can stop at once;
- show a control window over other apps.

The app is built not to send information obtained through it anywhere except as described in section 2, and does not use it for advertising or analytics. The "Limits and cautions" in section 2 apply to Direct control as well. You can turn the accessibility service off at any time in the phone's Settings > Accessibility.

## 5. Wireless debugging

The "Virtual screen" mode works by the app connecting to the phone's own Wireless debugging feature. The connection stays inside the phone; no other device or server is involved. The key used for it is stored on the phone.

Wireless debugging is a developer feature. While it is on, your phone's security level may be lower, so it is best to turn it off when you are not using the app. You turn it on and off yourself in the phone's Settings.

## 6. Permissions the app uses

- Internet: to talk to the AI service you chose and to download on-device model files.
- Notifications: to show task progress, the agent's questions and task-finished or task-paused notices.
- Foreground service: to continue the task you gave after you leave the Tapir screen, and to let you stop it from the notification.
- List of installed (launchable) apps: to find the app to open and to show per-app permission levels.
- Network state: so that on a connection that costs money, such as mobile data, a model file is not downloaded until you confirm once more.
- Wake lock: to keep the phone from going to sleep and cutting off a task or a model download.

The app does not request location, contacts, camera, microphone, or photo and file access.

## 7. Retention and deletion

Information stored on your phone is kept until you delete it.

- In the History tab, long-press a conversation or tap its delete button to delete that one conversation, together with its task records and notifications.
- "Delete all conversations and records" in Settings deletes every conversation, task record and notification.
- "Reset usage" in Settings deletes the usage ledger. (Deleting conversations does not clear it.)
- You can remove the API key in Settings.
- Uninstalling the app removes everything stored on the phone.
- To delete data already sent to an AI service, contact that service.

## 8. Age

The app is intended for adults (19 or older, or the age of majority where you live if that is higher) and is not directed to minors.

## 9. Changes

When this policy changes, the new version is posted in the repository with a new effective date. Earlier versions can be seen in the repository's change history.

## 10. Contact

For questions about privacy, open an issue in the repository (Issues). Anyone can read issues, so do not post personal information, API keys, or screen captures that show personal information. Report security problems that should not be public through "Report a vulnerability" on the repository's Security tab.
