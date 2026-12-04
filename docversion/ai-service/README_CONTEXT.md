# 전달받은 문맥 모델 실행

이 모드는 기존 임시 KF-DeBERTa 추론을 전달받은 6유형 문맥 모델의 전체 체크포인트로 교체하는 **기술 연동**이다. 제공 자료에는 운영용 단일 모델·seed 지정이 없다. 현재 로컬 기준은 `google-bert/bert-base-multilingual-cased`의 hard-negative 실행 seed 42이며, 추후 제공자가 모델을 지정하면 경로를 교체한다. 모델 성능 재평가와 운영 적합성 판정은 이 실행 안내의 범위에 포함하지 않는다.

## 로컬 모델과 실행

저장소 루트에서 다음 명령으로 Python 서비스를 단독 실행한다. 현재 PC에서는 CPU를 기본으로 사용한다.

```powershell
& '.\.venv-context\Scripts\python.exe' docversion/ai-service/server.py `
  --context-model 'docversion/models/context_v2_hard_negative_fresh_v1/mbert/trial_000/seed_42/best' `
  --expected-checkpoint-sha256 042d4e83def8a7ecfe871f7ddad1dc0b29aca4261de9a2bd0837462534e05f53 `
  --device cpu --host 127.0.0.1 --port 8060
```

`--context-model`은 `config.json`, `model.safetensors`, `training_metadata.json`, `tokenizer/adapter.json`, `tokenizer/tokenizer_config.json`과 해당 모델의 어휘 파일이 있는 `best` 폴더를 가리킨다. 어휘 파일은 모델마다 다르다. 예를 들어 mBERT는 `tokenizer.json`과 `vocab.txt`, KoBERT는 `spiece.model`을 포함한다. `--expected-checkpoint-sha256`은 해당 `model.safetensors`의 SHA-256을 지정하는 필수 인수다. 기술 기준 값은 `042d4e83def8a7ecfe871f7ddad1dc0b29aca4261de9a2bd0837462534e05f53`이다. 모델 ID는 `google-bert/bert-base-multilingual-cased`, revision은 `3f076fdb1ab68d5b2880cb87a0886f315b8146f8`이다. 받은 연구 코드 digest는 `26dfb9c66506d7223c5347643d9a8179586f253912c4bff83d6d056edcda604a`로 저장된 실행 기록과 일치한다.

서비스는 `model.safetensors` SHA-256을 항상 확인한다. `best`의 형제 경로에 `complete.json`이 있으면 그 파일에 기록된 **전체 `best` 폴더 digest**도 대조한다. 체크포인트를 다른 위치로 옮길 때는 `best/`와 형제 `complete.json`을 함께 복사하는 편이 좋다. `best/`만 있으면 모델 가중치 SHA 검사는 수행되지만 토크나이저·설정까지 묶은 원래 실행의 전체 폴더 digest 검사는 수행되지 않는다.

기본 문맥 모델 한 세트는 Git LFS로 관리한다. 클론한 뒤 `git lfs pull`로 가중치를 받고, 다른 위치의 모델을 사용할 때는 실제 `best` 폴더 경로를 지정한다. 추가 실험 데이터와 가상환경은 저장소에 포함하지 않는다. 복사된 원본 `.venv`는 이전 PC의 절대 경로를 참조하므로 현재 실행에 사용하지 않는다.

### Python 환경

전달 연구의 Python 3.11·CUDA PyTorch 설치 절차는 다음과 같다. 추론에 필요한 고정 버전은 torch 2.8.0, transformers 4.57.3, tokenizers 0.22.1, sentencepiece 0.2.1, huggingface-hub 0.36.0, numpy 2.2.6, safetensors 0.6.2이며 [requirements-context.txt](requirements-context.txt)에 분리했다. 명령은 저장소 루트에서 실행한다.

```powershell
py -3.11 -m venv .venv-context
& '.\.venv-context\Scripts\python.exe' -m pip install --upgrade pip
& '.\.venv-context\Scripts\python.exe' -m pip install torch==2.8.0 --index-url https://download.pytorch.org/whl/cu128
& '.\.venv-context\Scripts\python.exe' -m pip install -r docversion/ai-service/requirements-context.txt
& '.\.venv-context\Scripts\python.exe' -m pip check
```

이 가상환경으로 통합 실행할 때는 `-AiPythonPath '.venv-context/Scripts/python.exe'`를 지정한다. 현재 로컬 기술 스모크에는 기존 `.venv-dlp`(Python 3.12.14, torch 2.7.1+cu126, transformers 4.49.0, tokenizers 0.21.4, sentencepiece 0.2.0, huggingface-hub 0.36.2, numpy 2.5.3, safetensors 0.8.0)를 사용했다. 이 환경에서 CPU 모델 로드와 짧은·긴 입력의 HTTP 추론을 확인했다. 위 고정 버전의 새 환경은 아직 설치·시험하지 않았다.

Java와 함께 실행할 때는 저장소 루트에서 다음 명령을 사용한다.

```powershell
.\docversion\start-triple.ps1 -Modules 5,6,9
.\docversion\stop-triple.ps1
```

시작 스크립트는 모델 파일의 SHA를 확인하고 8060 포트에 이미 실행 중인 서비스가 있으면 해당 서비스의 `checkpointSha256`을 선택한 파일과 대조한다. 다른 모델을 사용할 때는 `-ContextModelDir 'C:\path\to\best'`와 `-ContextModelSha256 '<model.safetensors SHA-256>'`을 **함께** 지정한다. Python 환경은 `-AiPythonPath 'C:\path\to\python.exe'`, 장치는 `-AiDevice cpu|cuda|auto`로 바꾼다. `DOCVERSION_CONTEXT_MODEL_DIR`, `DOCVERSION_CONTEXT_MODEL_SHA256`, `DOCVERSION_AI_PYTHON` 환경 변수도 사용할 수 있으며 명령 매개변수가 우선한다. 현재 시작 스크립트의 기본 장치는 CPU다.

## 요청·응답과 기술 스모크

`GET http://127.0.0.1:8060/health`는 모델 로딩 완료 시 `status=UP`과 모델 ID·revision·`checkpointSha256`을 반환한다. `POST /v1/analyze`의 요청 필드와 원문 SHA 검증은 [기존 HTTP 계약](README.md#http-계약)을 따른다. 이 모드는 `NAME`, `PHONE`, `EMAIL`, `ADDRESS`, `URL`, `RRN`의 13개 BIO 라벨을 사용하며, 모델 출력에 별도 confidence 임계값을 적용하지 않는다(`threshold=0.0`).

학습 설정의 `max_length=512`와 서버 입력 한도는 다르다. 서버는 문서를 최대 **50,000 Unicode code point / 1MiB JSON 본문**까지 받으며, 토큰을 특수 토큰 포함 최대 512개인 창으로 나누어 처리한다. 한 창의 본문은 최대 510토큰, 인접 창은 본문 64토큰을 겹치게 배치한다(stride 446). 원래 문서의 같은 토큰에 대한 창별 softmax 확률을 평균한 뒤, 전체 문서에서 BIO를 한 번 복원한다. `coverage.windows`는 실제 처리 창 수이며 모든 토큰과 원문의 비공백 문자가 처리됐을 때만 `coverage.complete=true`다. 토크나이저가 원문 문자를 빠뜨리면 `TOKENIZATION_INCOMPLETE`/HTTP 422, 1,024창을 초과하면 `MODEL_INPUT_TOO_LONG`/HTTP 413으로 원문을 자르지 않고 실패한다.

기술 스모크의 확인 대상은 서비스 기동, 모델 ID와 파일 SHA, 짧은 합성 입력의 유형·원문 좌표·coverage, Java `/api/inspect`와 문서 버전 경로의 응답·저장·표시다. 5.x 규칙 모듈과 함께 실행하면 Java 판정은 `decisionPolicy=CONTEXT_AI_CARD_ACCOUNT_RULE_V1`, 주판정 출처는 `AI_AND_RULE`로 기록된다. 모델 식별 정보를 얻지 못하거나 알 수 없는 모델이면 Java는 `decisionSource=AI_UNAVAILABLE`, `decisionPolicy=AI_MODEL_UNAVAILABLE`, 주판정 `UNDETERMINED`를 기록하고 `/api/modules`에도 사용 불가 모드를 표시한다. 설정상 V16이 `ENFORCE`여도 문맥 모델과 모델 사용 불가 상태의 주판정을 덮어쓰지 않는다. 모델이 고장 나거나 서비스가 응답하지 않으면 정상·비민감으로 처리하지 않고 실패 상태를 확인한다.

2026-11-12 로컬 실제 모델 스모크는 기존 `.venv-dlp` CPU 환경의 mBERT seed 42와 실행 중인 Java 8080·MariaDB에서 `verify-triple.py`의 기본 `context` 모드로 통과했다. 모델 ID·SHA·전체 coverage, 합성 카드·계좌 규칙 경로와 마스킹, 직접 분석 저장 조회와 접근 권한, 업로드 `FULL`·재검사 이력·수정 버전 `FULL/DELTA`를 확인했다. 결과 영수증은 `.runtime/verification_context_triple.json`에 식별자와 점검 항목만 기록한다. 별도 `AiInspectionIntegrationTest` 5건은 **모의 원격 모델 응답과 실제 Testcontainers MariaDB/Flyway**로 저장·정책 경로를 확인한 테스트다. 실제 모델 탐지 성능을 측정한 결과로 해석하지 않는다.

이 스모크는 전달받은 모델이 **우리 서비스에서 정상 작동하는지** 확인한다. 탐지율, 오탐률, 실문서 성능을 다시 측정하거나 모델을 재선정하는 시험은 아니다.
