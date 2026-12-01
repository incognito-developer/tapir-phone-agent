# 변경 기록

[English](CHANGELOG.md) · **한국어**

Tapir의 주요 변경 사항입니다. 버전은 [유의적 버전](https://semver.org/lang/ko/)을 따르며, 0.x 동안은 어느 릴리스에서든 동작이나 설정이 바뀔 수 있습니다.

내려받기는 [릴리스 페이지](https://github.com/incognito-developer/tapir-phone-agent/releases)에 있습니다. 모든 릴리스는 같은 키로 서명되어(인증서 SHA-256 `3a02fdf3063141e76e462aa756d94bf142b6ddba0a974ef31a00d9a099f8f89f`) 이전 버전 위에 설치됩니다.

## [다음 버전]

### 추가

- 기여 안내, 보안 정책, 이슈와 풀 리퀘스트 양식, 모든 풀 리퀘스트에 대한 자동 테스트.
- README에 "알려진 한계" 절 추가. 결과는 모델에 따라 달라지고, 화면을 보호하거나 실행을 거부하는 앱에서는 동작하지 않습니다. 이는 버그가 아닙니다.

## [0.1.0] - 2026-11-30

첫 공개 사전 릴리스입니다.

### 추가

- 두 가지 작업 방식: Tapir가 따로 마련된 화면에서 일하고 사용자는 작은 창으로 지켜보는 가상 화면(Wi-Fi와 무선 디버깅 필요), 접근성 서비스로 사용자 화면을 조작하는 직접 조작.
- 사용자 API 키로 쓰는 클라우드 모델 제공자(Claude, OpenAI, Gemini, OpenAI 호환 서버)와 LiteRT-LM 기반 기기 내 모델.
- 안전장치: 구매, 전송, 삭제 같은 위험한 단계의 승인 카드, 로그인 때 화면 넘기기와 비밀번호 칸 입력 금지, 앱별 허용(정하지 않은 앱은 먼저 묻고, 시스템 설정·앱 스토어·금융 앱은 금지로 시작).
- 한도: 작업당 토큰 예산, 하루와 결제 주기별 토큰 한도와 지출 한도(추정치), 사용량 장부.
- 첫 실행 때 이용약관과 데이터 안내(영어, 한국어).

### 테스트

- 안드로이드 16(One UI 8) 삼성 폰, Claude Haiku 5.5(추론 강도 low). 나머지 모델과 제공자는 실험 기능입니다.

[다음 버전]: https://github.com/incognito-developer/tapir-phone-agent/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/incognito-developer/tapir-phone-agent/releases/tag/v0.1.0
