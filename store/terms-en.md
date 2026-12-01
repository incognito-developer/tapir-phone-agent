# Tapir Terms of Use

**Effective date:** 29 November 2026 (UTC)

**Last amended:** 2 December 2026 (UTC). What changed and why is in the supplementary provisions at the end.

This is a translation of the Korean terms. If the two differ, the Korean version applies.

## Chapter 1. General

### Article 1 (Purpose)

These terms set out the rights, duties and responsibilities of the developer and the user, and other necessary matters, for the use of Tapir: Phone Agent ("the app"), which the developer provides for mobile devices.

### Article 2 (Definitions)

In these terms:

1. "Developer" means the person who makes and provides the app.
2. "User" means a person who installs and uses the app under these terms. The app has no sign-up and no accounts.
3. "Agent" means the app's function by which an AI chosen by the user carries out what the user asked for, by looking at the phone's screen and operating it.
4. "AI service" means a third party's AI service that the user connects with their own API key (Anthropic, OpenAI, Google, or a compatible server whose address the user entered).
5. "On-device model" means an AI model that the user downloads to the phone, or picks from a file on the phone, and that runs only on the phone.
6. "Working mode" means the way the agent operates the screen: "Virtual screen", which uses the phone's Wireless debugging feature, or "Direct control", which uses the accessibility service.
7. "Third-party services" means the services and products provided by someone other than the developer that are listed in Article 12(1).
8. "Repository" means the GitHub repository where the app's source code and these terms are published: https://github.com/incognito-developer/tapir-phone-agent
9. "Official release" means an app installation file (APK) that the developer has published on the repository's Releases page.

### Article 3 (Developer information)

The developer shows the following in the repository, where users can easily find it. The privacy policy and these terms can also be read on the pages linked from Settings > About in the app.

1. The developer's nickname
2. How to contact the developer (Article 20)
3. Privacy policy
4. Terms of use
5. Where to get the official release, and the fingerprint of the signing certificate used to check that an app is the official release

### Article 4 (Effect and amendment of the terms)

1. The developer posts these terms on the page linked from Settings > About in the app and in the repository, so that users can read them. Important provisions, such as the developer's disclaimers, are shown in bold.

2. When the developer amends the terms, the developer posts the effective date, the changes and the reasons in the way described in paragraph 1. Earlier versions of the terms can be seen in the repository's change history.

3. Amended terms apply to a user from the time the user installs a version of the app that contains them and, on first launching that version, agrees to the amended terms as shown. A user who does not agree to the amended terms cannot use that version, and may end the agreement by uninstalling the app or keep using an earlier version. A user who keeps using an earlier version remains under the terms they agreed to before.

4. Users may ask the developer about these terms by the means in Article 20.

5. The developer may amend these terms to the extent that this does not violate applicable laws, including the Act on the Regulation of Terms and Conditions, the Act on Promotion of Information and Communications Network Utilization and Information Protection, and the Personal Information Protection Act.

### Article 5 (Formation of the agreement; who may use the app; scope)

1. The agreement is formed when the user, on first launching the installed app, agrees to these terms as shown and starts using the app.

2. **The app is for adults only: 19 or older, or the age of majority where the user lives if that is higher.**

3. These terms apply to the official release. An app that is not the official release (an installation file obtained elsewhere, or an app built from the source code or modified by a third party) is not provided by the developer, and these terms do not govern the relationship between its provider and its users.

### Article 6 (Matters not covered; partial invalidity)

1. Matters not set out in these terms, and the interpretation of these terms, are governed by applicable laws, including the Act on the Regulation of Terms and Conditions, the Act on Promotion of Information and Communications Network Utilization and Information Protection, and the Personal Information Protection Act, or by commercial custom.

2. If any provision of these terms is found invalid or unenforceable under applicable law, the other provisions remain in effect.

## Chapter 2. Personal information

### Article 7 (Personal information and screen captures)

1. The app does not send or collect users' personal information to or on any server run by the developer, and the developer does not include tracking or advertising analytics tools in the app. The information the app handles, and information given in the course of contacting the developer under Article 20, are governed by applicable laws and the privacy policy. The privacy policy can be read on the page linked from Settings > About in the app and in the repository.

2. Screen captures the agent takes for a task are used only for temporary processing to carry out the task, and the app does not keep them permanently in the phone's storage. However, when the user uses an AI service they connected, the screen captures are sent directly to that service to carry out the task.

3. The developer's privacy policy does not apply to information that reaches the AI service the user chose, model hosts, the other apps and services the agent operates, GitHub where the repository is hosted, or the app's runtime environment (the operating system and so on) and third-party components in the course of their communication. The terms and policies of each provider apply.

## Chapter 3. Duties of the parties

### Article 8 (Developer's duties)

1. The developer exercises the developer's rights and performs the developer's duties under applicable laws and these terms in good faith.

2. The developer publishes a privacy policy and complies with it.

### Article 9 (User's duties)

1. In using the app, users must not:

   1. operate another person's device or account without permission, or misuse another person's identity, payment method or account;
   2. collect, store, post or distribute other people's personal information without authorisation;
   3. deceive others for gain or cause harm to others;
   4. infringe the intellectual property or portrait rights of the developer or others, or defame or damage others;
   5. use the agent in an app or service that forbids automated operation, in violation of its terms;
   6. use the app for the purpose of interfering with or destroying the normal operation of computer software, hardware or telecommunications equipment;
   7. impersonate the developer, or distribute a modified app in a way that makes it look like the official release or like something the developer made;
   8. otherwise violate applicable laws or act against public morals or accepted social norms.

2. The user is responsible for the security of the device as a whole, including the phone's lock, keeping operating system security updates installed, whether the phone is rooted or its system altered, protection against malware and use of safe networks, and for managing the AI service API key, Wireless debugging and the accessibility permission. Unless the developer acted with intent or gross negligence, the developer is not liable for damage caused by poor device security, an altered device environment, or allowing another person to use the app. Keeping Wireless debugging and the accessibility permission turned on can lower the phone's security level; turning them on and off is the user's own decision and responsibility.

3. **The agent works on the user's device on the user's instructions, settings and delegated permissions. Except where caused by the developer's intent or gross negligence, the user is responsible for the actions the agent performs and their results.** The user must watch the progress while the agent is working and stop the task at once on seeing an action they did not intend. For anything hard to undo, such as payments, orders, transfers, sent messages and deletions, the user must check the result themselves.

4. AI service charges are borne by the user under the user's own agreement with that service.

5. If the user starts a task while another person's information is visible on screen, that information may be sent to the AI service the user chose, so it is the user's responsibility to make sure they are allowed to handle it. Unexpected sensitive information shown on screen while the agent is working, such as notifications and pop-ups (text-message verification codes, messenger previews, banking alerts and so on), may also be sent to the AI service along with a screen capture, so the user should take care to prevent such exposure, for example by using Do Not Disturb.

6. The user is responsible for checking and verifying the reliability and safety (whether they contain malicious code, have security vulnerabilities, collect information without authorisation and so on) of compatible servers and on-device models (model files downloaded from Hugging Face or elsewhere, or picked on the phone) that the user connects or adds. The developer does not inspect or warrant the safety of servers or models the user adds.

## Chapter 4. Use of the service

### Article 10 (Provision of the service)

1. The developer makes the app available to the user from the time the user installs it and agrees to these terms. The app is free.

2. The app has no developer-run server. The agent works on the basis of an external generative AI service the user connected or an on-device model on the phone, and the content the agent generates, types and sends, and its operation of the screen, are carried out by that AI.

3. **The app is provided "as is" and "as available". The developer does not warrant that it works without error, that it fits a particular purpose, or that tasks are carried out as intended and without interruption.**

4. Features marked "Labs" in the app have not been fully verified. They may behave differently from what is expected, and may change or be removed without notice.

### Article 11 (Limits of AI and safeguards)

1. **The AI can make mistakes. Because of the AI model's limits or hallucinations (judgements that do not match the facts), the agent may misread the screen, misunderstand a request, or perform actions that neither the user nor the developer intended.** Examples are opening an app or screen that was not intended, entering or sending the wrong content, and making an unintended payment, order or deletion.

2. The app provides supplementary safeguards such as forbidden apps, protection of password fields, confirmation requests before important actions, and usage limits. However, these safeguards are only aids to reduce mistakes, and they may not work as intended because of the working mode (Virtual screen or Direct control), the screen structure of the target app, operating system restrictions, failures to recognise a screen, misjudgement by the AI, or errors in the app. The developer does not warrant that the safeguards prevent every mistake or malfunction.

3. The developer does not make or operate the AI models, and does not warrant the accuracy, lawfulness or suitability of the AI's judgements or of the actions that follow from them.

4. **The user must carefully watch the agent's actions and progress while it works, and must stop the task at once on noticing an unintended action.** Tasks where a mistake could cause serious loss, such as financial, medical, legal or contractual matters, should not be given to the agent, or if they are, the user must check each step and the result themselves.

5. Token counts and amounts shown in the app are estimates; what the user is actually charged is what the AI service bills. The app's limits are not a reliable cap on spending, and repeated work (loops) and the like can lead to higher API charges than expected.

### Article 12 (Third-party services and products)

1. The app has no developer-run server. It relies on the following third-party services and products ("third-party services"), which the user chose and connected, which are already on the user's phone, or which are used to distribute and run the app.

   1. The AI service the user connected with their own API key, and its provider (Anthropic, OpenAI, Google, or the operator of a compatible server whose address the user entered)
   2. On-device models the user chose and their makers and distributors, and the place they are downloaded from (Hugging Face or an address the user entered). Each model may have its own terms (licence).
   3. The other apps and websites the agent operates, and the providers of those services (shopping, messaging, finance, social networks and so on)
   4. The phone's manufacturer and the provider of its operating system (Android), and the features they provide (Wireless debugging, the accessibility service, screen capture, notifications and so on)
   5. GitHub, where the repository and the official release are published
   6. Mobile carriers, internet providers and the networks the user uses (Wi-Fi, VPN and so on)
   7. Third-party software libraries and runtime components included in or used by the app to implement or run its features

2. Third-party services are not made or run by the developer, and the developer does not act for their providers or warrant their services. Use of a third-party service is governed by the terms and policies between the user and its provider; the user must read and follow them.

3. How each provider stores, collects and uses the information sent or exposed in communicating with the AI service, compatible server or model host the user connected (requests, conversations, screen captures, and network metadata such as IP addresses, access records and device information), including whether it is used to train models, depends on that provider's terms and policies and on the settings the user made in that service. The developer cannot control this.

4. The following are outside the developer's control, and because of them all or part of the app may stop working or work differently from before:

   1. outages, slow responses and errors of the AI service the user connected; changes to or withdrawal of its models; changes to its prices, limits or policies; suspension of the API key or account;
   2. the quality and errors of on-device models; changes to or removal of model files or of the places they are downloaded from;
   3. changes to the screens or features of the apps and services the agent operates; detection or blocking of automated operation; account restrictions;
   4. security vulnerabilities of the phone's manufacturer or operating system provider, and updates or policy changes by them (including installation restrictions and developer verification policies) that change or restrict features the app uses, such as Wireless debugging, the accessibility service and background running, or the installation of the app; weakened security and differences in behaviour caused by the user's device environment, such as missing security updates, rooting, an altered system, or malware infection;
   5. outages or policy changes at GitHub, or restrictions on the repository or account, that make the repository or the official release unavailable;
   6. network outages and quality;
   7. defects, security vulnerabilities or unannounced behaviour changes in the third-party libraries and open-source components included in the app, and other matters beyond the developer's reasonable control;
   8. malfunctions caused by malicious instructions hidden in external content the agent reads, such as screens, notifications, web pages and messages (prompt injection and the like), or security vulnerabilities, malicious behaviour or unauthorised information collection by compatible servers or on-device models that the user connected or added.

5. Some apps and services forbid automated operation in their terms. The user must check a service's terms before using the agent in it, and bears any disadvantage, such as account restrictions, that follows from violating them.

6. The developer's liability for damage connected with third-party services is governed by Article 17.

### Article 13 (Changes and discontinuation)

1. The developer may change the app's features for operational or technical reasons, and posts the changes on the repository's Releases page.

2. If there is a reason that makes it difficult to continue providing the app, the developer may stop publishing new versions and fixing errors, and in that case posts this in the repository.

3. Because the app is free, no refund or compensation is due for the discontinuation in paragraph 2.

### Article 14 (Copyright and licence)

1. Copyright in the app made by the developer (including its source code, design, user interface and documents) belongs to the developer.

2. The app (including the official release) and its source code are distributed under the Apache License, Version 2.0. Anyone may copy, modify and distribute the app and its source code under the conditions of that licence, and on copying, modification and distribution that licence prevails over these terms. The cautions, conditions of use and the developer's disclaimers that apply when using the official release are set out in these terms.

3. Third-party open-source software included in the app is subject to its own licence. The licences can be read in Settings > About in the app and in the repository.

4. Rights in the conversations and task content the user enters belong to the user. The app is not built to send them to the developer.

### Article 15 (Ending the agreement)

1. The user may end the agreement at any time by uninstalling the app. Uninstalling deletes the conversations, records and settings stored on the phone, and they cannot be recovered.

2. To delete information already sent to an AI service, the user must ask that service.

## Chapter 5. Damages and disclaimers

### Article 16 (Damages)

Except as otherwise provided in Article 17, if the developer or the user causes damage to the other by violating these terms, that party is liable to compensate for it, unless that party acted without intent or negligence.

### Article 17 (Developer's disclaimers)

1. The developer is not liable for failing to provide the app because of a natural disaster or a comparable event of force majeure.

2. The developer is not liable for problems in using the app that are caused by the user's intent or negligence, unless the user had an unavoidable or justifiable reason.

3. **The developer is not liable for damage to the user arising from use of the app, which is provided free of charge. This does not apply where the damage is caused by the developer's intent or gross negligence.**

4. **The damage in paragraph 3 includes:**

   1. **damage caused by actions the agent performed (such as mistaken payments, orders, transfers, messages or deletions, and loss of data);**
   2. **damage from a screen, a notification, a pop-up or other unintended information being sent to an AI service;**
   3. **damage from a safeguard not working as intended;**
   4. **damage from a third-party service refusing to run, or restricting the user's account, because the app is installed or running, because a permission the app uses (such as Wireless debugging or the accessibility service) is turned on, or because the agent was used;**
   5. **AI service charges (including charges higher than expected because of repeated work);**
   6. **damage from security incidents or information leaks caused by security vulnerabilities of the phone's manufacturer or operating system, or by the user's device environment (rooting, missing security updates, malware infection, unsafe networks and so on);**
   7. **damage from prompt injection contained in external content such as screens, notifications, web pages and messages, or from security vulnerabilities or malicious behaviour of compatible servers or on-device models that the user connected or added;**
   8. **damage from installing or using an app that is not the official release (an installation file obtained elsewhere, or an app modified or built by a third party);**
   9. **damage from using the app without verifying the source code published in the repository (including damage from errors or security vulnerabilities in the app, and from a third party's intrusion into the repository or the official release). The source code is published in the repository so that anyone can verify it, and the official release is provided for the user's convenience.**

5. Unless the developer acted with intent or gross negligence, the developer is not liable for the user failing to obtain, or losing, a benefit the user expected from using the app, or for indirect, special, incidental, consequential or punitive damages.

6. Unless the developer acted with intent or gross negligence, the developer is not liable for damage to the user caused by third-party services' outages, changes, discontinuation, charges, policies or independent data processing (including the matters in Article 12(4)), and has no duty to intervene in transactions or disputes between the user and a third-party service provider or anyone else.

7. The developer is not liable where the user cannot use all or part of the app because of a change of mobile device, a change of operating system version or the like. This does not apply where it is caused by the developer's intent or gross negligence.

8. The developer is not liable where the user has deleted conversations, records or settings. This does not apply where it is caused by the developer's intent or gross negligence.

9. This article does not limit mandatory rights that the law guarantees to consumers, and does not apply to the extent the law does not allow it.

## Chapter 6. Other provisions

### Article 18 (Notices to users)

Because the developer does not collect users' contact details, notices to all users are given by posting them in the repository for at least 7 days.

### Article 19 (Jurisdiction, governing law and language)

1. These terms are governed by and interpreted under the laws of the Republic of Korea. This does not exclude consumer protection rights under mandatory laws of the country or region where the user lives that cannot be waived.

2. If a dispute between the developer and a user is brought to court, the competent court is the one determined by the procedures laid down by the laws of the Republic of Korea.

3. These terms may be provided in Korean and English. If the Korean and English versions differ or conflict in interpretation, the Korean version prevails.

### Article 20 (Contact and feedback)

1. For questions, opinions or complaints about these terms or the app, open an issue in the repository (Issues).

2. Anyone can read issues. Do not post personal information, API keys, or screen captures that show personal information in an issue.

3. Report security problems privately through "Report a vulnerability" on the repository's Security tab, not in a public issue.

## Supplementary provision

These terms take effect on 29 November 2026 (UTC).

## Supplementary provision (amendment of 2 December 2026)

1. Effective date: the amended terms take effect on 2 December 2026 (UTC). Under Article 4(3), they apply to a user from the time that user agrees to them.

2. What changed: Article 17(4) item 4 now also covers a third-party service refusing to run, or restricting the user's account, because the app is installed or running or because a permission the app uses is turned on. Article 17(4) item 9 (damage from using the app without verifying the source code published in the repository) is new.

3. Why: to make clear that an app or service the agent did not operate may still refuse to run, or restrict an account, merely because the app is installed or because Wireless debugging or the accessibility service is turned on. And to make clear that, because the source code is public and the official release is provided for convenience, the risk of using the app without verifying the source code is the user's.
