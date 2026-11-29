# Third-party notices

Tapir's own code is licensed under the Apache License, Version 2.0 (see [LICENSE](LICENSE)). The files listed here come from other projects and stay under their own licences.

## Files in this repository

| Files | From | Licence |
|---|---|---|
| `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar` | Gradle wrapper, Copyright 2015 the original authors | Apache-2.0 |
| `adb/src/test/resources/spake25519_precomp.txt` (data tables), and the SPAKE2 mask points in `adb/src/main/java/app/tapir/agent/adb/crypto/Spake2.kt` | BoringSSL `crypto/curve25519/spake25519.cc`, Copyright 2016 The BoringSSL Authors | Apache-2.0 |
| `llm/src/test/resources/litertlm/gemma-4-E2B-it.litertlm-head`, `gemma-4-E4B-it.litertlm-head` (the first 28,576 bytes of each model file), `llm/src/test/resources/templates/gemma4.jinja`, `llm/src/test/resources/hub/gemma-4-E2B-it-litert-lm.json` | `litert-community/gemma-4-E2B-it-litert-lm` and `gemma-4-E4B-it-litert-lm` on Hugging Face | Apache-2.0 |
| `llm/src/test/resources/templates/qwen3.jinja`, `qwen3_tokenizer_config.json` | `Qwen/Qwen3-0.6B` | Apache-2.0 |
| `llm/src/test/resources/templates/qwen25.jinja` | `Qwen/Qwen2.5-0.5B-Instruct` | Apache-2.0 |
| `llm/src/test/resources/templates/qwq.jinja` | `Qwen/QwQ-32B` | Apache-2.0 |
| `llm/src/test/resources/templates/gptoss.jinja` | `openai/gpt-oss-20b` | Apache-2.0 |
| `llm/src/test/resources/templates/seedoss.jinja` | `ByteDance-Seed/Seed-OSS-36B-Instruct` | Apache-2.0 |
| `llm/src/test/resources/templates/r1distill.jinja` | `deepseek-ai/DeepSeek-R1-Distill-Qwen-1.5B`, Copyright (c) 2023 DeepSeek | MIT |
| `llm/src/test/resources/templates/dsv31.jinja` | `deepseek-ai/DeepSeek-V3.1`, Copyright (c) 2023 DeepSeek | MIT |

These files are test fixtures and build tooling, taken as they are from their sources (the BoringSSL file holds only the data tables, as hex). None of them is part of the app that ships, apart from the two SPAKE2 mask points, which are constants of the protocol. The revision each test fixture was taken from is recorded in `llm/src/test/java/app/tapir/agent/llm/core/ReasoningTest.kt`.

The test vectors in `adb/src/test` for Ed25519 and HKDF are those published in RFC 8032 and RFC 5869.

## Libraries the app is built with

The app links the libraries below; they are downloaded by the build and are not in this repository. All are under the Apache License, Version 2.0. The app shows their licences under Settings > About.

- AndroidX and Jetpack Compose (`androidx.*`)
- Kotlin standard library, kotlinx.coroutines, kotlinx.serialization (`org.jetbrains.kotlin`, `org.jetbrains.kotlinx`), `org.jetbrains:annotations`
- LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android`)
- `com.google.code.gson:gson`, `com.google.errorprone:error_prone_annotations`, `com.google.guava:listenablefuture`, `org.jspecify:jspecify`

## Licence texts

The Apache License, Version 2.0 is in [LICENSE](LICENSE).

### MIT License (DeepSeek)

```
MIT License

Copyright (c) 2023 DeepSeek

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
