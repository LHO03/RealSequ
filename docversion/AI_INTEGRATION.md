# 5.x 6.x 9.x 모듈 실행

이번 연결 범위는 **6.1 저장 자료 ML 민감정보 구분 및 5.5 연계**다. 사용자 행위 이상탐지 등 6.2~6.7은 구현 범위에 포함하지 않는다.

## 구조

```text
공통 Spring 호스트와 인증·저장·텍스트 추출
  ├─ 5.x dlp-core        규칙 검사와 비교 결과
  ├─ 6.x ai-core        독립 Java 계약과 HTTP 연결
  │     └─ ai-service   독립 Python 문맥 모델 추론과 직접 검사 GUI
  └─ 9.x docversion-app 버전·diff·승인·보존 업무
```

Java AI 라이브러리는 Spring·DB·5.x·9.x에 의존하지 않는다. Python 서비스는 Java/DB 없이 별도로 실행할 수 있다. 기존 Spring 앱이 공통 호스트 역할도 유지하며, 9.x 모듈을 끄면 해당 HTTP 업무와 배경 작업을 등록하지 않는다. 공통 인증용 DB 스키마까지 물리적으로 분리한 별도 제품 패키지는 이번 변경에 포함하지 않는다.

## 모델과 판정

- 기본 기술 기준은 전달받은 hard-negative 실행의 mBERT seed 42 전체 체크포인트다. 모델 ID는 `google-bert/bert-base-multilingual-cased`, revision은 `3f076fdb1ab68d5b2880cb87a0886f315b8146f8`, `model.safetensors` SHA-256은 `042d4e83def8a7ecfe871f7ddad1dc0b29aca4261de9a2bd0837462534e05f53`이다. 제공자가 운영용 단일 모델을 지정한 기록은 없으므로 이 선택은 서비스 연동을 확인하기 위한 기준이다.
- 전체 모델과 tokenizer를 `--context-model` 경로에서 읽는다. `NAME`, `PHONE`, `EMAIL`, `ADDRESS`, `URL`, `RRN`의 13개 BIO 라벨을 사용하며 추가 confidence 임계값은 적용하지 않는다(`threshold=0.0`). 학습은 최대 512토큰 입력을 사용했지만 서비스는 긴 문서를 최대 512토큰 창으로 나누어 추론한다.
- 5.x 규칙 모듈과 함께 실행할 때 새 주판정은 `CONTEXT_AI_CARD_ACCOUNT_RULE_V1`, 출처는 `AI_AND_RULE`로 기록한다. 기존 KF-DeBERTa 경로의 `AI_ANY_ENTITY_V1`/`AI_PRIMARY`는 레거시 모드에 남는다.
- 모델 식별 정보가 없거나 알 수 없는 모델이면 Java는 `decisionSource=AI_UNAVAILABLE`, `decisionPolicy=AI_MODEL_UNAVAILABLE`, 주판정 `UNDETERMINED`를 기록한다. `/api/modules`도 사용 불가 모드를 표시한다. 설정상 V16이 `ENFORCE`여도 문맥 모델과 사용 불가 상태의 주판정을 덮어쓰지 않는다. 5.x가 켜져 있으면 V16 결과는 `shadowPolicy`에 둔다.
- 기본 문맥 모델 한 세트는 Git LFS로 관리한다. 추가 모델과 실험 데이터는 포함하지 않는다. 실행 경로와 기술 스모크 기준은 [문맥 모델 안내](ai-service/README_CONTEXT.md)를 따른다.
- AI 필수 상태에서 연결 실패·계약 오류·부분 추출·범위 초과는 판정 보류다. 규칙 결과가 있어도 자동으로 안전 판정으로 내려가지 않는다.
- HTTP 입력의 문자 한도는 50,000 Unicode code point / JSON 본문 1MiB다. 문맥 모델은 본문 최대 510토큰·인접 창 중첩 64토큰·stride 446으로 분할하고, 전역 토큰 위치별 확률을 평균한 뒤 전체 문서에서 BIO를 한 번 복원한다. 1,024창 초과 또는 원문 문자 누락은 오류로 돌려주며 조용히 자르지 않는다. FULL은 전체 추출문을 검사한다. 새 DELTA(`deltaInputPolicy=OVERLAP_V1`)는 수정 버전의 변경 지점 앞뒤 기본 3줄을 포함하고, 겹치는 범위는 합치며 떨어진 범위는 독립 검사한다. `deltaContextLines`·`deltaWindows`를 결과에 기록하고 위치는 수정 버전에서 추출한 전체 본문 기준으로 반환한다. 기존 DELTA 결과의 위치는 추가 줄을 모은 입력 기준이다. DELTA는 문서 전체 판정으로 사용하지 않는다. 이 줄 단위 오버랩과 모델 내부의 64토큰 창 중첩은 별개다.

## 시작과 종료

전제는 Java 21, Maven, 실행 중인 Docker Desktop이다. AI를 켜는 로컬 통합 실행에는 Python 환경과 Git LFS 모델 파일도 필요하다. 배포 저장소에는 가상환경·추가 모델·실험 데이터는 포함하지 않는다. 모델이 없는 환경에서는 `-Modules 5,9`로 실행한다. 기본 문맥 모델 경로와 상세 내용은 `ai-service/README_CONTEXT.md`에 있다.

저장소 루트에서 PowerShell로 실행한다.

```powershell
.\docversion\start-triple.ps1 -Modules 5,9
.\docversion\start-triple.ps1 -Modules 5,6,9 -AiPythonPath '.venv-context/Scripts/python.exe'
.\docversion\start-triple.ps1 -Modules 5,6,9 -ContextModelDir 'C:\path\to\best' -ContextModelSha256 '<model.safetensors SHA-256>' -AiPythonPath 'C:\path\to\python.exe'
.\docversion\start-triple.ps1 -Modules 6
.\docversion\stop-triple.ps1
```

GUI는 `http://localhost:8080`이고 demo 계정은 기존 `alice/alice123`, `bob/bob123`, `admin/admin123`이다. 독립 텍스트 검사와 기존 업로드·버전 검사에서 결과를 볼 수 있다. Python 독립 GUI는 `http://127.0.0.1:8060`이다. 시작 스크립트는 CPU를 기본 장치로 사용하며 `-AiDevice cpu|cuda|auto`로 바꿀 수 있다. 모델을 교체할 때는 `-ContextModelDir`와 `-ContextModelSha256`을 함께 지정한다. 대응하는 환경 변수는 `DOCVERSION_CONTEXT_MODEL_DIR`, `DOCVERSION_CONTEXT_MODEL_SHA256`이다. Python 환경은 `-AiPythonPath`/`DOCVERSION_AI_PYTHON`으로 바꾼다. 실행 로그와 이 스크립트가 시작한 PID 기록은 `.runtime/`에 저장한다. 종료 스크립트는 자기 PID·시작시각·명령이 일치하는 앱과 AI 프로세스만 종료하고 DB 볼륨은 변경하지 않는다. 기존에 따로 시작한 프로세스는 자동 종료하지 않는다.

Docker 앱은 `ai-core`를 함께 빌드한다. Compose에서 AI 프로필을 사용할 때 서비스 연결 기본값은 `http://ai-service:8060`이다. 다른 AI 배포를 사용할 경우 `DOCVERSION_AI_BASE_URL`로 덮어쓴다. Java와 Python을 모두 호스트에서 실행하는 시작 스크립트는 `127.0.0.1:8060`을 사용한다.

## API와 보존

- `GET /api/modules`: 실제 모듈 선택·AI 연결 상태·현재 모델 정보.
- `POST /api/inspect` with `{"text":"검사할 텍스트"}`: 9.x 버전 업무 없이 선택된 5/6 모듈로 직접 검사. 인증 필요.
- `POST /api/ai/analyze`: 6.x가 켜진 경우의 직접 검사 별칭.
- `GET /api/ai/analyses/{runId}`: 직접 검사 요청자 자신의 저장 결과.
- 기존 `/api/documents/{fileId}/versions/{versionId}/dlp` 및 `/rescan` 유지. AI·규칙의 분리 결과와 모델·coverage가 추가된다.
- `GET /api/documents/{fileId}/versions/{versionId}/dlp/runs`: 접근 권한이 있는 버전의 검사 실행 목록.

V19는 기존 V1~V18을 수정하지 않고 실행 이력·텍스트 완전성·작업 세대를 추가한다. 재검사 이력은 새 행으로 남고, 진행 중 재검사는 409로 거절한다. 오래된 작업의 결과는 현재 작업 세대와 일치할 때만 짧은 DB 트랜잭션에서 반영한다. 저장 결과에는 원문 대신 마스킹값과 위치·확신도·모델 식별자만 보존한다.

전달받은 모델의 기술 연동 스모크는 로딩·계약·저장·표시를 확인한다. 연구 성능 재평가나 운영 정확도 검증은 이 작업 범위에 넣지 않는다.

## 기존 KF-DeBERTa 통합 검증 이력

아래 항목은 이전 KF-DeBERTa 경로의 검증 기록이다. 새 문맥 모델의 기술 스모크 결과와 구분한다.

- Java 기존 기능을 포함한 첫 전체 회귀 검사 135건이 통과했다. 이후 추가한 실제 MariaDB 통합 검사 4건과 관련 회귀 검사를 다시 수행했다. AI 관련 Java 검사는 `ai-core` 16건과 앱 22건으로 총 38건 통과했다.
- Python 서비스 단위 검사 17건이 통과했다. GPU·CPU 및 장문 입력의 기존 실험 결과와 유형·위치·확신도 일치 검증은 `ai-service/verification_*.json`에 있다. 이는 구현 복원 확인이며 새 성능평가나 학습이 아니다.
- 실제 모델·로컬 MariaDB·HTTP 세션을 사용해 통합, AI 단독, 규칙 단독, 9.x 단독, AI 연결 실패의 다섯 설정을 검증했다. 합성 문서 업로드, FULL/DELTA 분리, 마스킹, 모델 식별자, 접근 권한, 재검사 이력, 검사 모듈 미사용 시 503, AI 장애 시 판정 보류가 통과했다.
- 통합 HTML과 독립 AI HTML의 실제 제공, JavaScript 구문과 DOM 동작을 검증했다. 현재 환경에 브라우저 자동 연결이 없어 실제 화면 클릭과 시각 검증은 수행하지 못했다.
- 시작·종료 스크립트의 실제 기동·종료를 검증했으며, 종료 후 AI Python 프로세스와 8080·8060·임시 시험 8082 리스너가 남지 않음을 확인했다. 공유 Docker와 DB 볼륨은 유지했다.

전체 모듈을 켠 로컬 실험 환경에서는 다음 명령으로 HTTP 통합 검증을 재현할 수 있다. `verify-triple.py`, 합성 fixture, Python 환경은 배포 저장소에 포함하지 않는다. 이 명령은 시연 DB에 시험 문서와 새 버전을 만들며, 검증 결과에는 원문과 마스킹 전 값을 기록하지 않는다.

```powershell
.\.venv-dlp\Scripts\python.exe docversion/verify-triple.py --output docversion/.runtime/verification_triple.json
```

이번 실행의 다섯 설정별 결과는 `.runtime/verification_*.json`에 저장했다. 브라우저로 확인할 때는 통합 GUI에 로그인한 뒤 독립 텍스트 검사 또는 새 문서 업로드를 사용한다.
