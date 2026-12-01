<div align="center">

<img src="docs/images/icon.png" width="112" alt="Tapir 아이콘">

# Tapir: Phone Agent

**하고 싶은 일을 말하면 AI가 휴대폰의 앱을 대신 조작합니다. 중요한 일은 하기 전에 먼저 묻습니다.**

<a href="README.md"><img src="https://img.shields.io/badge/English-8c959f?style=for-the-badge" alt="English"></a>
<a href="README.ko.md"><img src="https://img.shields.io/badge/%ED%95%9C%EA%B5%AD%EC%96%B4-1f2328?style=for-the-badge" alt="한국어"></a>

<img src="https://img.shields.io/badge/Android-12%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="안드로이드 12 이상">
<img src="https://img.shields.io/badge/Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin">
<img src="https://img.shields.io/badge/server-none-555555?style=flat-square" alt="서버 없음">
<a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache%202.0-0969da?style=flat-square" alt="아파치 라이선스 2.0"></a>
<img src="https://img.shields.io/badge/status-experimental-bf8700?style=flat-square" alt="상태: 실험 단계">

[이용약관](store/terms-ko.md) · [개인정보처리방침](store/privacy-policy-ko.md) · [위험](#위험) · [알려진 한계](#알려진-한계) · [기여하기](CONTRIBUTING.ko.md) · [보안](SECURITY.ko.md)

</div>

<br>

<p align="center">
  <img src="docs/images/demo.gif" width="300" alt="화면 녹화: 안부 문자를 보내 달라고 하자 Tapir가 자기 화면에서 메시지 앱을 열고, 인사말을 입력하고, 보내기 전에 묻고, 결과를 보고합니다">
</p>

<table align="center">
  <tr>
    <td align="center" width="33%"><img src="docs/images/screen-working.png" width="220" alt="Tapir가 가상 화면에서 메시지 앱을 조작하는 모습. 채팅 위 작은 창에 보입니다"></td>
    <td align="center" width="33%"><img src="docs/images/screen-approval.png" width="220" alt="문자를 보내기 전에 화면 그림과 함께 승인을 묻는 Tapir"></td>
    <td align="center" width="33%"><img src="docs/images/screen-report.png" width="220" alt="문자 전송이 실패했고 다시 보내지 않고 멈췄다고 보고하는 Tapir"></td>
  </tr>
  <tr>
    <td align="center"><b>1. 조작합니다</b><br><sub>자기 화면에서 메시지 앱을</sub></td>
    <td align="center"><b>2. 묻습니다</b><br><sub>보내기 전에, 화면 그림과 함께</sub></td>
    <td align="center"><b>3. 보고합니다</b><br><sub>무슨 일이 있었는지, 다시 시도하지 않고</sub></td>
  </tr>
</table>

<p align="center"><sub>"안부 문자 보내 줘"라고 하자, Tapir가 자기 화면에서 메시지 앱을 조작하고, 인사말을 직접 쓰고, 보내기 전에 묻고, 결과를 보고합니다. 화면은 영어로 설정된 폰에서 가상의 번호로 녹화해서, 실제로 전송된 문자는 없습니다. 시연에 쓴 모델은 Claude Haiku 5.5(추론 강도 low)입니다. 녹화의 일부는 빠르게 재생됩니다.</sub></p>

> [!WARNING]
> **실험 단계입니다.** 지금까지 폰 한 대(안드로이드 16, One UI 8의 삼성 폰)에서만 써 봤습니다. 완성된 제품이 아니라 개인 프로젝트입니다. 폰을 조작하는 에이전트는 실수할 수 있으니, 써 보기 전에 [위험](#위험)을 읽고, 작업하는 동안 지켜봐 주세요.
>
> **테스트한 모델은 Claude Haiku 5.5(추론 강도 low)뿐입니다.** 다른 모델과 제공자는 실험 기능으로 넣어 두었습니다. 쓰다가 문제가 생기면 [이슈](https://github.com/incognito-developer/tapir-phone-agent/issues)로 알려 주세요. 이슈는 누구나 볼 수 있으니 API 키나 개인정보는 올리지 마세요.

## Tapir의 특징

- **폰 하나로 동작합니다.** PC도, 별도 서버도, 가입도 필요 없습니다. 본인의 API 키나 폰에서 돌아가는 모델을 쓰면 됩니다.
- **먼저 물어봅니다.** 구매, 전송, 삭제, 설치, 권한 허용, 전화 걸기는 승인을 받습니다.
- **통제권은 사용자에게 있습니다.** 모든 작업을 지켜보고, 언제든 멈출 수 있고, 어떤 앱을 다룰지 직접 정합니다.

## 두 가지 작업 방식

| | 가상 화면 | 직접 조작 |
|---|---|---|
| **Tapir가 일하는 곳** | 보이지 않는 두 번째 화면. 작은 창으로 지켜봅니다 | 지금 보고 있는 화면 |
| **내 화면** | 가려지지 않습니다. 작업을 넘겨받았다가 다시 맡길 수 있습니다 | 작업이 끝날 때까지 Tapir가 씁니다 |
| **필요한 것** | Wi-Fi와 안드로이드의 무선 디버깅. 페어링은 Tapir가 폰 안에서 직접 합니다 | Tapir의 접근성 서비스. Wi-Fi는 필요 없습니다 |

## 하는 일

- **모델 선택**: Claude, OpenAI, Gemini(각자의 API 형식), OpenAI 형식을 쓰는 서버, 폰에서 돌아가는 모델(LiteRT-LM, 실험실 표시). 지금까지는 Claude Haiku 5.5만 테스트했고, 나머지는 실험 기능입니다.
- **먼저 물어봅니다**: 한 앱에 대해 작업 전체를 승인할 수 있지만, 결제를 언급하는 단계는 매번 묻습니다.
- **대신 로그인하지 않습니다**: 로그인으로 보이는 단계에서는 화면을 사용자에게 넘깁니다. 비밀번호 칸에는 입력하지 않습니다.
- **앱별 허용**: 앱마다 매번 묻기, 이번 대화 동안 허용, 항상 허용, 금지 중에서 고릅니다. 금융 앱은 금지로 시작합니다.
- **한도**: 작업당 토큰 예산, 그리고 하루와 결제 주기별 토큰 한도와 지출 한도(추정치)
- **멈추는 방법**: 알림의 멈춤 버튼, 화면을 본 뒤 누르기 전에 화면이 돌아가면 멈춤, Tapir 창이 하나도 없이 3분 동안 답을 기다리면 멈춤

## 동작 방식

```mermaid
%%{init: {"sequence": {"mirrorActors": false}}}%%
sequenceDiagram
    autonumber
    actor U as 사용자
    participant T as Tapir<br/>(휴대폰)
    participant M as 모델<br/>(고른 제공자 또는<br/>기기 내 모델)
    participant A as 다른 앱<br/>(가상 화면 또는<br/>직접 조작)

    U->>T: 채팅으로 요청
    loop 작업이 끝날 때까지
        T->>A: 화면 보기
        Note over T,A: 금지한 앱의 화면은 캡처하지 않음
        T->>M: 요청, 대화, 화면 전송
        M-->>T: 다음 동작과 지금 하려는 일
        T->>T: 앱별 허용, 한도, 비밀번호 칸 확인
        alt 허용된 동작
            T->>A: 누르기, 입력, 스크롤
        else 승인이 필요한 동작 (구매, 전송, 삭제 등)
            T->>U: 화면 그림과 함께 질문
            U-->>T: 승인 또는 거절
            T->>A: 승인한 경우에만 실행
        else 로그인으로 보이는 단계
            T->>U: 화면을 사용자에게 넘김
            U-->>T: 직접 로그인한 뒤 다시 맡김
        else 허용되지 않은 동작
            T->>M: 거부하고 이유를 알림
        end
    end
    T->>U: 결과 보고
    Note over U,A: 사용자는 작업 내내 지켜보고, 어느 단계에서든 멈출 수 있음
```

풀어서 설명하면 이렇습니다.

1. **요청합니다.** 하고 싶은 일을 채팅에 평소 말로 적습니다.
2. **Tapir가 화면을 봅니다.** 작업 중인 앱의 화면을 봅니다. 금지로 설정한 앱의 화면은 캡처하지 않습니다.
3. **모델이 정합니다.** 요청, 지금까지의 대화, 화면을 보고 다음 동작을 고르고, 지금 하려는 일을 말합니다.
4. **Tapir가 확인합니다.** 그 동작을 사용자의 설정과 대조합니다. 쓸 수 있는 앱인지, 한도 안인지, 비밀번호 칸은 아닌지 봅니다.
5. **실행하거나, 묻거나, 멈춥니다.** 안전한 단계는 바로 실행합니다. 구매, 전송, 삭제, 설치, 권한 허용, 전화 걸기는 승인을 기다립니다. 로그인은 사용자에게 넘깁니다. 허용되지 않은 동작은 거부하고 모델에게 이유를 알립니다.
6. **되풀이합니다.** 작업이 끝날 때까지 반복한 뒤 결과를 보고합니다. 사용자는 어느 단계에서든 멈출 수 있습니다.

## 폰 밖으로 나가는 것

- Tapir에는 서버가 없고, 앱은 개발자에게 정보를 보내도록 만들어지지 않았습니다.
- 단계마다 요청 내용, 대화, 화면 그림 또는 화면을 읽은 글이 사용자가 고른 모델 제공자에게만 전송됩니다. 제공자가 무엇을 보관하는지는 그 제공자의 약관을 따릅니다.
- 스크린샷은 폰에 저장하지 않습니다. 대화, 작업 기록, 사용량 장부는 지울 때까지 앱 전용 저장소에 보관되고 백업에서 제외됩니다.
- API 키는 Android Keystore로 암호화되고, 설정한 호스트로만 전송됩니다.

자세한 내용은 [개인정보처리방침](store/privacy-policy-ko.md)에 있습니다.

## 시작하기

### 설치

앱은 안드로이드 12 이상, 64비트 ARM 폰(arm64-v8a)에서 동작합니다.

Tapir의 소스 코드는 공개되어 있고, 직접 빌드할 수도 있습니다([소스에서 빌드](#소스에서-빌드)). 설치 파일은 편의를 위해 제공됩니다. 오류나 보안 취약점이 없다고 보증하지 않습니다. 개발자의 고의나 중대한 과실이 없는 한, 코드를 확인하지 않고 사용해서 생긴 손해와 저장소나 설치 파일이 해킹되어 생긴 손해는 개발자가 책임지지 않습니다([이용약관](store/terms-ko.md) 제17조). 설치하거나 사용하기 전에 저장소의 코드를 직접 확인해 주세요.

1. [Releases](https://github.com/incognito-developer/tapir-phone-agent/releases)에서 `tapir-<버전>.apk`를 내려받습니다.
2. 폰에서 파일을 열고, 안드로이드가 물으면 그 앱에서 설치하도록 허용합니다. 스토어에서 받은 앱이 아니라서 Play 프로텍트가 알 수 없는 앱이라고 경고할 수 있습니다.
3. 업데이트는 새 APK를 기존 앱 위에 설치하면 됩니다. 모든 릴리스는 같은 키로 서명되므로 설정과 대화가 그대로 남습니다.

<details>
<summary><b>내려받은 파일 확인</b></summary>

APK의 SHA-256은 같은 릴리스의 `SHA256SUMS.txt`에 있습니다. APK 서명 인증서의 SHA-256 지문은 다음과 같습니다.

```
3a02fdf3063141e76e462aa756d94bf142b6ddba0a974ef31a00d9a099f8f89f
```

```bash
sha256sum -c SHA256SUMS.txt
apksigner verify --print-certs tapir-<버전>.apk
```

</details>

### 설정

1. 이용약관에 동의하고 작업 방식을 고릅니다: 가상 화면 또는 직접 조작.
2. 가상 화면은 개발자 옵션에서 무선 디버깅을 켜고 앱의 페어링 안내를 따릅니다. 직접 조작은 Tapir의 접근성 서비스를 켭니다. 안드로이드 13 이상에서는 파일로 설치한 앱을 먼저 허용해야 합니다: Tapir의 앱 정보에서 ⋮를 누르고 **제한된 설정 허용**을 고릅니다.
3. 설정에서 모델 제공자를 고르고 API 키를 입력하거나, 기기 내 모델을 내려받습니다.
4. 채팅에 요청을 적고, Tapir가 일하는 동안 화면을 지켜봅니다.

### 소스에서 빌드

JDK(17 이상)와 Android SDK(API 36)가 필요합니다.

```bash
./gradlew assembleDebug
```

디버그 빌드는 릴리스와 다른 키로 서명되므로 릴리스 위에 설치할 수 없습니다. 먼저 다른 쪽을 지워야 하고, 지우면 그 앱의 데이터도 사라집니다.

<details>
<summary><b>테스트 실행</b></summary>

테스트는 JDK 25 이상이 필요합니다. ADB 페어링 테스트 3개가 JDK 25에 추가된 TLS API를 씁니다.

```bash
./gradlew :cloud:test :pilot:test :llm:testDebugUnitTest :app:testDebugUnitTest :hand:testDebugUnitTest :direct:testDebugUnitTest :adb:testDebugUnitTest
```

</details>

## 위험

- **잘못 조작할 수 있습니다.** 모델은 화면을 잘못 읽거나 요청을 잘못 이해할 수 있습니다. Tapir는 위험한 단계 전에 묻지만, 그 판단은 모델이 "지금 하려는 일"이라고 말한 내용에 기대고 있어서 놓치는 경우가 있습니다. 한 번의 탭이 결과를 낳는 앱에서는 특히 지켜봐 주세요.
- **모델 비용은 사용자가 냅니다.** 단계마다 제공자에게 요청이 갑니다. 긴 작업 전에 한도를 정해 두세요.
- **화면이 제공자에게 전송됩니다.** Tapir가 조작하는 앱에 보이는 것은 다른 사람의 메시지와 본인의 개인정보를 포함해 모두 모델로 갑니다.
- **다른 앱의 약관과 계정 정지.** 자동 조작을 금지하는 앱과 사이트가 있습니다. 특정 앱에 Tapir를 써도 되는지는 사용자가 확인해야 합니다. Tapir를 썼거나, 설치해 두었거나 권한을 켜 두었다는 이유만으로 서비스가 실행을 거부하거나 계정을 제한·정지할 수 있고, 개발자는 이를 책임지지 않습니다([이용약관](store/terms-ko.md) 제12조, 제17조).
- **셸 권한.** 가상 화면은 무선 디버깅이라는 개발자 기능을 쓰고, 보조 프로세스는 일반 앱보다 넓은 권한을 가집니다.
- **소스 코드와 설치 파일.** 설치 파일은 보증 없이 편의를 위해 제공됩니다. 자세한 내용은 [설치](#설치)에 있습니다.

Tapir는 어떤 보증도 없이 있는 그대로 제공됩니다. [라이선스](LICENSE)를 확인해 주세요. 앱을 사용하기 전에 [이용약관](store/terms-ko.md)과 [개인정보처리방침](store/privacy-policy-ko.md)도 읽어 주세요.

## 알려진 한계

아래는 버그가 아니라 예상된 동작입니다.

- **결과는 모델에 따라 달라집니다.** 성능이 낮은 모델일수록 화면을 잘못 읽거나, 같은 동작을 되풀이하거나, 일찍 멈추는 일이 잦습니다. Tapir는 화면을 모델에 전달하고 모델이 고른 동작을 확인할 뿐, 모델의 판단력을 높이지는 못합니다.
- **화면을 보호하는 앱에서는 동작하지 않습니다.** 은행, 결제, 일부 메신저와 영상 앱처럼 화면 캡처를 막아 둔 앱은 Tapir에게 검은 화면으로 보입니다. Tapir는 화면을 볼 수 없다고 알리고 멈추며, 이 보호를 우회하지 않습니다.
- **실행을 거부하는 앱이 있습니다.** 개발자 옵션이나 접근성 서비스가 켜져 있으면 실행되지 않는 앱, 가상 화면에서 열리지 않는 앱이 있습니다. Tapir는 이런 설정을 앱에게 숨기지 않습니다.
- **기기 내 모델은 폰에 따라 돌아가지 않을 수 있습니다.** 모델 하나가 메모리를 약 5GB 사용합니다. 메모리가 부족하면 Android가 모델이나 Tapir, 작업 중인 앱을 닫습니다. Android 17부터는 앱 하나가 사용할 수 있는 메모리에 한도가 있고(폰의 전체 메모리에 따라 정해집니다), 한도를 넘으면 앱이 느려지거나 종료됩니다. 설정의 모델 목록에 나오는 "이 폰에 맞는지" 표시는 이 한도를 반영하지 않으며, 한도가 있는 폰에서는 테스트하지 못했습니다. 모델이 실제로 돌아가는지는 직접 확인해 주세요. 돌아가는 폰에서도 API 방식보다 훨씬 느리고 덜 정확합니다.

이런 경우도 테스트 결과로 알려 주시면 도움이 되지만, 버그로 다루지는 않습니다.

## 만든 방식

모든 코드는 이 저장소에 Kotlin으로 들어 있습니다. Google과 JetBrains의 자체 라이브러리(AndroidX, Compose, Kotlin 표준 라이브러리, kotlinx.coroutines, kotlinx.serialization)와 기기 내 모델용 Google LiteRT-LM 말고는 외부 의존성이 없습니다. ADB 클라이언트(페어링, TLS, 통신 규약), 세 제공자용 HTTP·SSE 클라이언트, 화면 읽기를 모두 직접 구현했습니다.

<details>
<summary><b>모듈</b></summary>

| 모듈 | 내용 |
|---|---|
| `app` | 앱 본체: 채팅, 설정, 조작 화면, 알림, 저장 |
| `pilot` | 단계 반복: 프롬프트, 도구, 승인, 한도, 일시 정지. 순수 Kotlin |
| `cloud` | Claude, OpenAI, Gemini, OpenAI 호환 서버 클라이언트. 순수 Kotlin |
| `llm` | LiteRT-LM 기기 내 모델: 내려받기, 보관, 생성 |
| `adb` | 폰에서 도는 ADB 클라이언트: 무선 디버깅 페어링과 연결 |
| `hand` | 셸 권한으로 도는 보조 프로세스: 가상 디스플레이, 입력, 화면 읽기 |
| `direct` | 접근성 서비스를 통한 직접 조작 |
| `lab-*` | 각 계층을 만들 때 쓴 작은 시험용 앱 |

</details>

Kotlin 약 51,000줄, 테스트 약 23,000줄(단위 테스트 약 1,300개)입니다.

## 만든 과정

Tapir는 개발자 한 명이 설계하고 지휘했으며, AI(Claude)의 도움으로 작성했습니다. 무엇을 만들지 정하고, 빌드마다 폰에서 시험하고, 잘못된 점을 알려 준 것은 개발자이고, 코드와 테스트는 모델과 함께 작성하고 검증했습니다.

## 참여하기

Tapir는 개인이 여가 시간에 관리합니다. 답변까지 며칠이 걸릴 수 있습니다.

- **질문과 아이디어:** [Discussions](https://github.com/incognito-developer/tapir-phone-agent/discussions)에 올려 주세요.
- **버그, 모델이나 폰에서 써 본 결과:** [이슈](https://github.com/incognito-developer/tapir-phone-agent/issues/new/choose)로 올려 주세요. Claude Haiku 5.5 말고 다른 모델의 결과는 특히 반갑습니다.
- **보안 문제:** 공개 이슈가 아니라 [비공개 신고](https://github.com/incognito-developer/tapir-phone-agent/security/advisories/new)로 보내 주세요. 자세한 내용은 [SECURITY.ko.md](SECURITY.ko.md)에 있습니다.
- **코드 기여:** 먼저 [CONTRIBUTING.ko.md](CONTRIBUTING.ko.md)를 읽어 주세요. 한국어로 써도 됩니다. 바뀐 내용은 [CHANGELOG.ko.md](CHANGELOG.ko.md)에 있습니다.

## Tapir를 쓰신다면

라이선스 범위 안에서 자유롭게 쓰고, 고치고, 배포하실 수 있습니다. 이 코드를 바탕으로 무언가를 만드셨다면 정보 화면이나 크레딧에 "Built on Tapir by incognito-developer"와 https://github.com/incognito-developer 링크를 넣어 주시면 감사하겠습니다. 조건이 아니라 부탁입니다.

## 라이선스

Copyright 2026 incognito-developer. [Apache License, Version 2.0](LICENSE)으로 배포합니다. [NOTICE](NOTICE)도 함께 봐 주세요. 다른 프로젝트에서 온 파일은 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)에 정리했습니다.

Tapir는 독립 프로젝트이며 Anthropic, OpenAI, Google, 삼성과 제휴하거나 그들의 보증을 받지 않았습니다. Claude, OpenAI, Gemini, Android, Galaxy는 각 소유자의 상표입니다.
