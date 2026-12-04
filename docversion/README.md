# docversion — 5.x DLP·6.x AI·9.x 문서 형상관리

RD-SRS-5.1·5.2·5.4의 규칙 기반 민감 데이터 판별, 6.1·5.5의 AI 개인정보 판정 연계, RD-SRS-9.x의 버전·승인·알림·보존 기능을 공통 Spring 호스트에서 제공합니다.
전체 요구사항별 담당 범위와 구현 상태는 [저장소 README](../README.md)를 참고하십시오.

AI 연계 구조·모델·실행·검증 범위는 [AI_INTEGRATION.md](AI_INTEGRATION.md)에 있습니다. 5.5는 독립 6.1 추론 결과를 소비하는 방식으로 연결하며, 기존 `HeuristicScanner`는 판정에 참여하지 않습니다. 6.2~6.7은 이번 구현 범위에 포함하지 않습니다.
배포 저장소에는 AI 서비스·GUI 코드와 기본 문맥 모델의 추론용 파일이 포함됩니다. 모델 가중치는 Git LFS로 관리하며 추가 모델과 합성 실험 자료는 포함하지 않습니다.

현재 비교 정책 `DLP_5X_V18`은 `SHADOW`에서 실행합니다. V17은 한 번 분리된 주민등록번호 후보를 추가했고, V18은 `민증:` 등 명시적 필드에서 짧은 여러 조각으로 끊긴 13자리 값도 `REVIEW_REQUIRED` 근거로 기록합니다. V18의 독립 평가는 아직 진행하지 않았습니다. 이전 V16은 H54L-v1 첫 독립 평가에서 적용 관문을 통과하지 못했습니다. 평가 자료는 별도 보관합니다. 합의된 탐지 범위와 판정 기준은 [DLP_DETECTION_POLICY.md](DLP_DETECTION_POLICY.md)에 있습니다.
5.3은 리얼시큐 Client, 5.6·5.7은 리얼시큐 Web 담당입니다. 문서 내용 승인(9.7)은 외부 반출 승인(5.7)과 별개입니다.

## 구성과 기술

| 구성 | 역할 |
|---|---|
| `dlp-core` | Spring 비의존 탐지 API·규칙·검증기·마스킹 및 단위 시험 |
| `ai-core` | Spring·DB·5.x·9.x 비의존 Java AI 계약, HTTP 연결, 좌표·응답 검증 |
| `ai-service` | 독립 Python 6유형 문맥 모델 추론 서비스와 텍스트 검사 GUI; 기존 KF-DeBERTa 모드 보존 |
| `docversion-app` | 공통 Spring Boot 호스트·인증·DB, 5/6 판정 조립, 선택 가능한 9.x 업무 |

Java 21, Spring Boot 3.3.5, MyBatis 3.0.3, MariaDB 10.11, Apache Tika 2.9.2를 사용합니다.
Java 의존 방향은 `docversion-app → dlp-core / ai-core`입니다. Python 서비스는 별도 프로세스이며 Java·DB 없이도 실행할 수 있습니다. Python·PyTorch 환경과 등록된 모델 파일은 [서비스 안내](ai-service/README.md)를 참고하십시오. 스키마는 Flyway V1~V19로 관리합니다.
C++ 의사코드는 9.x 선행 업무 설계이며, 실제 실행 구성은 이 디렉터리의 Java 코드와 마이그레이션입니다.

## 실행

통합 실행은 Java 21·Maven·실행 중인 Docker Engine/Compose를 사용합니다. AI를 켜는 경우에는 Git LFS로 받은 모델과 Python 환경도 필요합니다. 모델이 없는 환경에서는 `-Modules 5,9`로 실행하거나 `DOCVERSION_MODULE_AI=false`로 설정합니다. **저장소 루트**의 PowerShell에서 실행합니다.

```powershell
.\docversion\start-triple.ps1 -Modules 5,9
.\docversion\stop-triple.ps1
```

Git LFS 모델과 Python 환경을 준비한 로컬 환경에서는 `-Modules 5,6,9`로 AI도 켤 수 있습니다. 이 명령의 기본 AI 경로는 전달받은 mBERT seed 42 **기술 기준**이며 모델 폴더·SHA·Python 환경은 [문맥 모델 실행 안내](ai-service/README_CONTEXT.md)에 따라 지정할 수 있습니다. 8082에서 모델 없이 GUI를 쓰려면 `.\docversion\start-triple.ps1 -Port 8082 -Modules 5,9`로 호스트 앱을 실행합니다. 이 앱은 Docker Compose의 `app`(8080)과 DB는 공유하지만 문서 저장소는 다르므로 동시에 문서를 처리하지 마세요. 기본 `docker compose up -d`는 DB·Adminer·MailHog만 올립니다.

개발·시연 DB 볼륨을 완전히 초기화할 때만 먼저 `.\docversion\stop-triple.ps1 -Services app`으로 8082를 종료하고, `docversion` 디렉터리에서 `docker compose down -v` 후 `docker compose up -d`를 실행한 다음 `.\start-triple.ps1 -Port 8082 -Modules 5,9`로 재시작하세요. `down -v`는 DB와 저장 파일을 삭제합니다. 실행 중인 8082는 새 DB에 Flyway 마이그레이션을 다시 적용하지 않습니다. GUI 실험을 rev1부터 다시 할 때는 DB 전체 초기화 대신 새로운 업로드 폴더를 쓰면 됩니다.

모듈 설정은 서버의 `DOCVERSION_MODULE_DLP`, `DOCVERSION_MODULE_AI`, `DOCVERSION_MODULE_VERSIONING`으로도 지정할 수 있습니다. 브라우저에서 인증 정책이나 모듈 사용 여부를 바꾸지 않습니다. 9.x를 꺼도 공통 호스트·인증 DB는 필요하며, 독립 텍스트 검사로 5.x 또는 6.x를 사용할 수 있습니다. 시작·종료 스크립트의 프로세스 보존 방식과 상세 설정은 [통합 실행 안내](AI_INTEGRATION.md#시작과-종료)에 있습니다.

`DOCVERSION_DLP_POLICY_MODE=SHADOW`가 기본값입니다. V18 비교 판정과 근거는 `shadowPolicy`에 저장합니다. 문맥 모델과 5.x 규칙을 함께 켠 구성에서는 `CONTEXT_AI_CARD_ACCOUNT_RULE_V1`/`AI_AND_RULE`로 판정 출처를 기록합니다. 모델 식별 정보를 얻지 못하면 `AI_MODEL_UNAVAILABLE`/`AI_UNAVAILABLE`와 주판정 `UNDETERMINED`를 기록하고 `/api/modules`에도 사용 불가 모드를 표시합니다. 문맥 모델과 모델 사용 불가 상태는 V18을 `ENFORCE`로 설정해도 주판정을 덮어쓰지 않습니다. 기존 KF-DeBERTa 경로는 `AI_ANY_ENTITY_V1`/`AI_PRIMARY`를 유지합니다. H54L-v1의 이전 합성 평가에서 V16은 적용 관문을 통과하지 못해 `ENFORCE`로 전환하지 않았습니다. V17과 V18은 아직 독립 평가하지 않았습니다. 이전 검사 기록은 당시 정책 버전을 보존하며, 저장된 문서에 새 정책을 적용하려면 재검사가 필요합니다. 상세 평가 자료는 별도 보관합니다.
이 9건은 합성 문서의 `FULL` 검사 최종 판정 오류이며 실제 유출 건수가 아닙니다. `SHADOW`는 운영 AI 주 판정을 자동으로 차단하지 않습니다. 반출 차단은 5.3 Client 담당이며 5.x 검사 결과만으로 반출 허가를 판단하지 않습니다.

Docker 이미지로 모델 없이 앱을 실행할 경우에는 **이 디렉터리**에서 아래 명령을 사용합니다. Compose는 Nextcloud 미연동 구성으로 MariaDB·앱·Adminer·MailHog를 기동합니다. AI 기능은 [AI Docker 실행 안내](AI_DOCKER.md)에 따라 별도 `ai` 프로필을 선택합니다. 컨테이너의 AI 연결 기본 주소는 `http://ai-service:8060`이며 `DOCVERSION_AI_BASE_URL`로 변경할 수 있습니다.

```powershell
$env:DOCVERSION_MODULE_AI = 'false'
docker compose --profile container-app up --build
```

| 서비스 | 주소 | 용도 |
|---|---|---|
| 앱 | http://localhost:8080 | HTTP API·시연 콘솔 |
| 독립 AI 서비스 (`ai` 프로필 선택 시) | http://127.0.0.1:8060 | Python 서비스의 직접 텍스트 검사 GUI |
| Adminer | http://localhost:8081 | Server `mariadb`, DB·계정·비밀번호 `nextcloud` |
| MailHog | http://localhost:8025 | 시연 이메일 수신 확인 |

기본 `demo` 프로필에서 사용자 테이블이 비어 있으면 다음 계정을 생성합니다.

| 계정 | 비밀번호 | 역할 |
|---|---|---|
| alice | alice123 | USER |
| bob | bob123 | USER |
| admin | admin123 | ADMIN |

운영 시 `SPRING_PROFILES_ACTIVE=prod`를 지정하면 데모 계정은 생성되지 않습니다.
자세한 설치 절차는 [INSTALL.md](INSTALL.md)에 있습니다.

```powershell
curl.exe http://localhost:8080/actuator/health
docker compose down
```

앱 헬스 응답은 `{"status":"UP"}`입니다. AI 연결 상태는 별도로 `GET /api/modules`에서 확인합니다. `docker compose down`은 컨테이너를 정지하며 DB·저장소 볼륨은 유지합니다.

앱 GUI는 모듈 상태, 독립 텍스트 검사, 버전별 AI 주 판정과 규칙 비교 결과를 표시합니다. 9.x가 꺼지면 버전관리 화면을 숨기며, 5.x·6.x 검사 모듈을 모두 끄면 텍스트 검사 버튼도 비활성화합니다. 입력 한도는 50,000 Unicode 코드포인트이며 초과 원문을 몰래 자르지 않습니다.

## 처리 흐름

### 5.x·6.x 민감 데이터 검사

1. 최초 업로드 또는 수정본 업로드로 버전을 저장합니다.
2. 버전 저장 후 FULL 검사 작업을 적재합니다.
3. `DlpScanWorker`가 본문과 추출 완전성을 확보하여 선택된 규칙·AI 모듈을 호출합니다. 추출 텍스트는 diff와 공유합니다.
4. 수정 버전의 diff가 완료되고 원본 변경이 확인되면 변경 지점마다 새 버전의 앞뒤 기본 3줄을 포함한 DELTA 검사도 적재합니다. 겹치는 범위는 합치고 떨어진 범위는 각각 검사합니다.
5. 최종 판정과 출처, 분리된 AI·규칙 결과, 모델·검사 범위, 마스킹값을 API로 조회합니다.

기본 규칙은 주민번호·카드·계좌·휴대전화·이메일 5종입니다. 체크섬과 주변 문맥 조건은 규칙에 따라 적용됩니다.
AI가 꺼진 규칙 주 판정에서는 기본 임계값 50과 규칙 점수 합계를 비교하며, 패턴 존재 여부와 임계값 초과 여부는 다를 수 있습니다.

기본 문맥 모델은 전달받은 6유형 전체 체크포인트를 추가 학습 없이 읽고 `NAME`, `PHONE`, `EMAIL`, `ADDRESS`, `URL`, `RRN`의 원문 위치를 반환합니다. 5.x 규칙도 켜면 카드·계좌 유형을 규칙에서 보완하며 `CONTEXT_AI_CARD_ACCOUNT_RULE_V1` 정책과 `AI_AND_RULE` 출처를 기록합니다. 이 연결의 확인 범위는 서비스 기동·HTTP 계약·결과 저장과 화면 표시입니다. 기존 KF-DeBERTa 모드는 `AI_ANY_ENTITY_V1`의 5유형·확신도 0.7 정책으로 별도 유지합니다.

비교 정책 `DLP_5X_V18`은 규칙의 8유형 근거, 검증 상태, 문맥, 주체 연결, 검사 범위와 네 가지 문서 판정을 기록합니다. `주민등록번호:` 또는 `민증:`으로 명시된 짧은 필드에서 13자리 숫자가 여러 번 끊겨 있으면 검토 후보로 기록하고, 확인된 번호로 승격하지 않습니다. 이 후보의 검증 실패 표시는 원문 형식 훼손을 뜻하며, 숫자만 재조합한 체크섬 결과를 확정 근거로 쓰지 않습니다. V18의 독립 평가 결과는 아직 없습니다. 이전 V16과 기존 KF-DeBERTa 경로를 사용한 H54L-v1 독립 합성 평가에서 SHADOW 결합 문서 판정은 24/72, 엄격 관문은 6/72였고 SHADOW 위험한 비민감 판정 6건이 나왔습니다. 당시 `AI_ANY_ENTITY_V1`은 21/72 문서 판정 일치, 위험한 비민감 판정 9건이었습니다. 이 수치는 새 문맥 모델이나 V17·V18의 결과가 아닙니다. V16은 운영 적용 관문을 통과하지 못했습니다. 평가 자료는 별도 보관합니다.

9.x 없이 사용할 때는 GUI의 텍스트 직접 검사 또는 `POST /api/inspect`에 `{"text":"검사할 원문"}`을 전달합니다. Spring 호스트의 이 경로는 인증 후 선택된 5/6 모듈로 동기 검사하고 실행 결과를 보존합니다. Python 서비스의 독립 GUI·HTTP 계약은 [별도 안내](ai-service/README.md)에 있습니다.

| 구분 | 값과 의미 |
|---|---|
| 검사 범위 | `FULL`: 버전 전체 판정용, `DELTA`: 변경 지점과 앞뒤 기본 3줄의 보조 검사 |
| 작업 상태 | `PENDING → PROCESSING → COMPLETED / FAILED` |
| 판정 | 기존 최종 정책: `SENSITIVE`, `NOT_SENSITIVE`, `UNDETERMINED`; 새 정책: 여기에 `REVIEW_REQUIRED` 추가 |
| AI 위치 | 입력 원문의 코드포인트 기준, 시작 포함·끝 제외 |
| 규칙 위치 | 입력 원문의 UTF-16 기준 시작 위치·길이 |

클라이언트는 FULL의 작업 상태와 판정을 함께 확인해야 합니다. 검사 대기·실패·판정 불가를 안전으로 간주하면 안 됩니다.
AI가 꺼진 상태에서 활성 규칙도 없으면 규칙 엔진은 `UNDETERMINED`를 반환합니다. AI 주 판정에서 AI 연결 실패·계약 오류·부분 추출·범위 초과가 발생하면 규칙 결과로 자동 대체하지 않고 판정을 보류합니다. `deltaInputPolicy=OVERLAP_V1`인 새 DELTA 결과의 위치는 수정 버전에서 추출한 전체 본문 기준입니다(AI·정책 근거는 코드포인트, 규칙은 UTF-16). `deltaContextLines`와 `deltaWindows`가 검사 문맥과 구간을 기록하고, `deltaChangedRanges`는 실제 수정된 줄 또는 삭제 지점의 인접 줄을 별도로 기록합니다. 화면에서는 탐지 위치가 이 줄과 겹치면 `변경 지점`, 검사 문맥에만 있으면 `주변 기존 내용`으로 표시합니다. 줄 단위 구분이므로 `변경 지점`도 해당 개인정보가 새로 유입됐다는 뜻은 아닙니다. 이전 DELTA 결과에는 이 표시가 없으며, 위치는 당시 추가 줄을 모은 입력 기준입니다. 과거 결과는 자동으로 바꾸지 않으며, 명시적으로 DELTA 재검사를 요청하면 새 방식을 적용합니다. 완전성이 미기록이거나 불완전한 비교 결과는 이때 다시 계산합니다. DELTA 결과는 문서 전체 판정이 아닙니다.
문서 검사 화면의 AI·규칙 결과 아래에는 두 검사와 정책 근거의 탐지 위치를 합쳐 가린 본문 미리보기가 있습니다. 명시적인 `주민등록번호:` 또는 `민증:` 필드는 탐지 결과가 없어도 빈 줄이나 본문 끝까지 값을 보수적으로 가립니다. 필드 경계가 길거나 불분명하면 원문 표시를 거부합니다. 문서 열람 권한과 버전 소속을 확인한 뒤 가져온 본문이 검사 당시의 SHA-256과 일치하고 추출·미리보기가 완전할 때만 표시합니다. DELTA에서는 검사 구간만 표시합니다. 다른 형태의 미탐지 정보는 남을 수 있으므로, 이 화면은 비식별 완료본이나 배포용 문서가 아닙니다.
앞뒤 줄 수는 `DOCVERSION_DLP_DELTA_CONTEXT_LINES`로 조정하며 기본값은 3, 최소값은 1입니다. DELTA의 구간이 32개를 넘거나 검사 입력 합계가 50,000코드포인트를 넘으면 자르지 않고 `UNDETERMINED`로 기록합니다. 120초가 지난 뒤 남은 구간도 검사하지 않고 판정 불가로 남깁니다. diff가 해시 비교로만 가능하거나 추출이 불완전한 경우도 같습니다. FULL 작업과 결과는 이 제한과 별개입니다.
버전 커밋 직후 해당 버전의 FULL 검사를 별도 실행기에서 깨웁니다. 업로드 응답은 검사를 기다리지 않으며, 기존 15초 주기·최대 20건의 폴링은 깨우기 누락과 재시도를 복구합니다. DELTA는 별도 diff 완료 후 적재되는 보조 검사입니다. 작업 대기·실패·판정 불가는 안전 판정이 아닙니다.
5.2 합성 지연 측정 스크립트와 시험 문서는 배포 저장소에 포함하지 않습니다. 스크립트는 수정 요청 시작부터 FULL·DELTA 완료를 0.5초 간격으로 관측해 p50·p95·최댓값과 미완료 건수를 기록했습니다. 2026-10-22 8082의 4KiB 합성 TXT에서 변경 전 단건·동시 2건의 FULL 관측 시간은 15.0~15.8초, 변경 후 같은 조건은 0.57~0.61초였습니다. 변경 후 동시 10건의 FULL p95는 2.17초(10/10 완료)였고 DELTA p95는 13.58초였습니다. 변경 후 합성 DOCX 동시 5건의 FULL p95는 1.10초(5/5 완료), DELTA p95는 1.64초였습니다. 이 기록은 오버랩 도입 전 측정이며, 새 DELTA 방식의 지연은 아직 측정하지 않았습니다. 이 작은 표본은 지연 상한 또는 운영 SLA를 입증하지 않습니다.
검사 모듈이 활성화된 경우 새 버전의 `FULL/PENDING` 작업은 버전 행과 같은 DB 트랜잭션에서 생성합니다. 작업 등록에 실패하면 버전 저장도 롤백되고 업로드한 원본 파일은 보상 삭제됩니다. 검사 모듈을 끈 동안 생성한 버전은 재활성화 후 대조·백필 대상입니다.
기존에 누락된 작업은 `files_versions`와 `dlp_scans`를 대조하여 버전당 한 건씩 복구할 수 있습니다. 자동 대조는 `DOCVERSION_DLP_RECONCILE_ENABLED=false`가 기본값이며, 모든 보존 버전의 원본을 해당 앱이 읽을 수 있는지 확인한 뒤 `true`로 켭니다. 기본 설정은 60초마다 최대 100건을 등록하고, 기존 `COMPLETED`·`FAILED` 작업은 변경하지 않습니다. 8080과 8082는 DB를 공유하지만 저장소가 달라, 이 확인 없이 과거 버전 전체에 대한 자동 대조를 켜면 원본을 읽지 못하는 작업이 생길 수 있습니다.

### 9.x 버전과 승인

업로드는 새 경로이면 최초 버전을, 같은 소유자·경로이면 수정 버전을 생성합니다.
수정 시 문서 행 잠금 아래 리비전을 증가시키고 변경 이력과 이해관계자 알림을 기록합니다.
승인 요청은 현재 버전을 대상으로 고정되며, 열린 요청이 있는 동안 새 버전 업로드를 차단합니다.
승인 후 수정본을 올리면 수정본 초안으로 전환됩니다.

시연 순서: Alice 업로드 → 수정본 업로드 → 인접 버전 비교 → 검토중 전환 → Bob에게 승인 요청 → Bob 승인 → 알림 확인.
diff와 DLP 검사는 비동기이므로 각각의 작업 상태를 조회하여 완료를 확인합니다.

## 주요 API

`/api/auth/**`를 제외한 아래 업무 API는 로그인이 필요합니다. 행위자는 세션 신원으로 결정합니다.
문서 조회는 소유자·구독자·관리자, 변경은 해당 서비스의 소유권·승인 자격 검사에 따릅니다.

### 민감 데이터 판별

| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/api/modules` | 서버 모듈 설정, 판정 모드, 현재 AI 연결·모델 정보 |
| POST | `/api/inspect` | `{"text":"..."}`로 9.x 없이 직접 검사, 최대 50,000 코드포인트 |
| POST | `/api/ai/analyze` | 6.x가 켜졌을 때 직접 검사 별칭 |
| GET | `/api/ai/analyses/{runId}` | 직접 검사 요청자 자신의 저장 결과 |
| GET | `/api/documents/{fileId}/versions/{versionId}/dlp?scope=FULL` | 버전 검사 상태·판정·탐지 항목 |
| GET | `/api/documents/{fileId}/versions/{versionId}/dlp/runs?scope=FULL` | 접근 가능한 버전·범위의 검사 실행 목록 |
| GET | `/api/documents/{fileId}/dlp` | 문서의 버전별 검사 목록 |
| POST | `/api/documents/{fileId}/versions/{versionId}/dlp/rescan?scope=FULL` | 소유자의 재검사 요청 |
| GET | `/api/dlp/rules` | 규칙 요약·임계값 조회, ADMIN |
| POST | `/api/dlp/rules/reload` | DB 규칙 재적재, ADMIN |

`scope`는 `FULL` 또는 `DELTA`를 사용합니다. 규칙 생성·수정·삭제 API는 제공하지 않습니다.
Web 관리 기능과 DB 변경 또는 별도 API의 연동 계약이 필요합니다.
재검사는 같은 버전·범위의 최신 작업 상태를 대기로 되돌리며, 완료 결과는 `inspection_runs`에 새 실행 기록으로 남깁니다. 진행 중인 작업의 재검사는 HTTP 409로 거절합니다. 최신 조회에는 기존 필드와 함께 `decisionSource`, `decisionPolicy`, `ai`, `rule`, `modules`가 포함됩니다. AI 주 판정의 기존 `totalScore/threshold` 필드 0/0을 규칙 점수로 해석하면 안 됩니다.

### 버전·이력·상태

| 메서드 | 경로 | 설명 |
|---|---|---|
| POST | `/api/documents/upload` | `file`, `folder`, 선택 `reason`으로 업로드 |
| POST | `/api/documents/{fileId}/versions` | 수정본 `file`, 선택 `reason` 업로드 |
| GET | `/api/documents/{fileId}/versions` | `targetTimestamp`, `limit`, `offset` 기반 조회 |
| GET | `/api/documents/{fileId}/versions/{versionId}/content` | 버전 파일 다운로드 |
| GET | `/api/documents/{fileId}/activity` | 변경 이력 |
| GET | `/api/documents/{fileId}/diff` | `fromVersionId`, `toVersionId`의 기존 비교 작업 조회 |
| POST | `/api/documents/{fileId}/diff/retry` | 실패한 기존 비교 작업 재시도 |
| GET · POST | `/api/documents/{fileId}/status` | 상태 조회·전이 |
| GET | `/api/documents/{fileId}/status-history` | 상태 이력 |

### 승인·알림·보존

| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/api/documents/{fileId}/approval` | 승인 요청과 이력 |
| POST | `/api/documents/{fileId}/approval/request` | `approvers`, `mode=ALL/MAJORITY/SEQUENTIAL`, 선택 `comment` |
| POST | `/api/documents/{fileId}/approval/{approve\|reject\|cancel\|retract}` | 승인·반려·취소·번복 |
| GET · POST | `/api/approval/delegation` | 위임 조회·설정 |
| POST | `/api/approval/delegation/revoke` | 위임 해지 |
| GET | `/api/notifications` | 내 알림 |
| POST | `/api/notifications/{id}/read` | 읽음 처리 |
| GET | `/api/notifications/outbox` | 발송 작업 조회, ADMIN |
| POST | `/api/documents/{fileId}/subscribe` · `/unsubscribe` | 구독 관리 |
| GET · POST | `/api/retention/policies` | 정책 조회·생성, ADMIN |
| POST | `/api/retention/policies/{id}` · `/{id}/deactivate` · `/{id}/apply` | 정책 수정·비활성화·적용, ADMIN |

## 테스트와 평가

Java 21과 Maven이 필요합니다. 아래 명령은 `docversion/` 기준입니다.

```bash
mvn -pl dlp-core test
mvn -pl ai-core test
mvn test
```

두 모듈별 명령은 Docker 없이 규칙 엔진과 Java AI 계약을 시험합니다. 전체 `mvn test`는 MariaDB Testcontainers를 사용하므로 Docker가 필요합니다. Python 서비스 시험·실제 모델 복원 대조와 이번 통합 변경의 검증 범위는 [AI 통합 안내](AI_INTEGRATION.md) 및 [서비스 검증 안내](ai-service/README.md#검증)를 참고하십시오. 아래 기존 테스트 수는 2026-09-05 당시의 이력이며 신규 전체 테스트 수를 뜻하지 않습니다.
테스트에서는 `docversion.scheduling.enabled=false`로 자동 스케줄링을 끄고 필요한 워커를 직접 호출합니다.
Docker API 호환 설정은 `docversion-app/src/test/resources/docker-java.properties`에 있습니다.

서버 기동 후:

```powershell
powershell -ExecutionPolicy Bypass -File .\docversion_test.ps1
```

2026-09-05 검토에서 기존 Docker 비의존 테스트 74건이 통과했습니다.
엔진 47건은 규칙·검증기·마스킹·겹침·측정 결함 회귀를, 앱 27건은 추출 상한·MIME·diff 상한·예외 매핑·LIKE 이스케이프를 확인했습니다.
해당 검토에서 DB·HTTP 전체 통합 시험과 부하 시험은 재실행하지 않았습니다.

2026-08-31의 기존 합성 평가 문서 25종·파일 63개와 V18 수정 근거, 이후 독립 평가 자료는 배포 저장소 밖에 보관합니다. 최신 규칙의 전체 평가 지표는 별도 측정 결과로 확인해야 합니다.

## Flyway 마이그레이션

| 버전 | 내용 |
|---|---|
| V1 | 문서·버전·diff·활동 이력 |
| V2~V3 | 문서 상태와 승인 요청 |
| V4~V5 | 알림·아웃박스·구독·보존 정책 |
| V6~V7 | 사용자·역할·이메일 |
| V8~V9 | 다중 승인자와 위임 |
| V10~V13 | 경로 유일 제약, 승인 대상 버전, diff 작업 상태, 알림 중복 키 |
| V14 | DLP 규칙·키워드 스키마와 패턴 5종 |
| V15 | DLP 검사·탐지 항목과 버전 텍스트 캐시 메타데이터 |
| V16~V17 | DLP 점수 상한 해제와 계좌 규칙 수정 |
| V18 | 측정 결과를 반영한 계좌 오탐 감소와 Amex 카드 패턴 추가 |
| V19 | AI·규칙 실행 이력, 추출·diff 원문 완전성, 작업 세대와 최신 실행 연결 |

이미 적용한 마이그레이션 파일을 수정하지 않고 새 번호로 변경을 추가합니다.
기존 버전의 `text_status=PENDING`만으로 DLP 작업이 자동 생성되지는 않습니다. 누락된 `FULL` 작업은 위 대조 기능을 활성화하면 보존 중인 모든 버전을 대상으로 순차 백필합니다.

## 알려진 제약

이번 연계에서 문서 추출 단계의 완전성을 기록하고 부분 추출이면 판정을 보류하도록 반영했습니다. 검사 결과 저장은 작업 행을 잠그고 현재 세대를 확인한 뒤 탐지 항목·실행 이력·최종 판정을 하나의 짧은 DB 트랜잭션으로 반영합니다. 오래된 작업의 결과는 현재 상태를 덮어쓰지 않습니다. 다음 제약은 별도로 남아 있습니다.

| 영역 | 남은 문제 |
|---|---|
| 규칙 검사 길이 | 규칙 엔진은 여전히 앞 500만 UTF-16 단위까지만 검사하므로 규칙 단독 판정의 후반부 미검사·비민감 확정 문제 보완 필요. AI 입력 50,000 코드포인트 제한과 별개 |
| 작업 적재 | 새 버전의 DLP `FULL`은 버전과 원자적으로 등록. 기존 누락 `FULL`의 자동 백필은 저장소 확인 후 별도 활성화 필요. diff와 `DELTA` 적재 실패 복구는 미구현 |
| 실시간성 | 새 버전의 FULL은 커밋 후 즉시 깨우며 기존 15초 폴링으로 복구. 4KiB 합성 TXT 동시 10건에서 FULL p95 2.17초, 합성 DOCX 동시 5건에서 FULL p95 1.10초. PDF·대용량·장시간 부하와 지연 상한은 미검증. DELTA는 diff 주기 때문에 더 늦을 수 있음 |
| 버전 비교 | 인접 버전만 자동 적재. 비연속 버전쌍은 조회·retry만으로 작업 생성 불가 |
| 시점 조회 | 이전 결과가 없으면 미래 버전을 반환하는 fallback 존재 |
| 승인 위임 | 대리인의 문서 열람 권한과 본인 승인자 겸임 시 대리 판정 처리 보완 필요 |
| 보존 | 폴더 구분자 경계, 중첩 정책 충돌, 수정값 검증 보완 필요 |
| 지원 형식 | HWP 텍스트 추출 미지원. 추출 불가 시 DLP는 판정 불가, diff는 해시 비교로 처리 |
| 파일 처리 | 기본 업로드 20MB, 요청 25MB. 전량 메모리 적재로 대용량·동시 접근 검증 필요 |
| 운영 | 고아 파일 정리, 다중 인스턴스 정합성, 세션 기반 웹 사용의 CSRF 보호 보완 필요 |
| AI 운영 검증 | 합성자료에서 선정한 1 seed 후보이며 실제 업무 자료 정확도·동시 접근·처리 지연 SLA 검증 필요 |

이 문서는 현재 구현 상태를 설명하며 전체 명세의 인수 완료를 선언하지 않습니다.
문서 갱신: 2026-10-25.
