# 독립 문서 AI 서비스 (6.1 · 5.5)

기본 로컬 실행은 전달받은 **6유형 문맥 mBERT 체크포인트**를 사용한다. 모델 경로, 실행 명령, 기술 스모크 기준은 [문맥 모델 실행 안내](README_CONTEXT.md)에 있다. 전달 자료에는 운영용 단일 체크포인트 지정이 없어서 mBERT seed 42는 현재 교체 작업의 **기술 기준**으로 선택했다. 모델 성능이나 운영 적합성을 검증했다는 뜻은 아니다.

## 기존 KF-DeBERTa 실행 기록

KF-DeBERTa 부분 전이학습 결과를 복원하는 Python 추론 서비스다. 5.x 규칙 엔진이나 9.x 문서 형상관리, 실험 Python 패키지를 import하지 않는다. AI 탐지 결과를 주판정에 제공하며 규칙 탐지는 별도 비교 대상으로 유지한다. 이 서비스에서 합집합·규칙 점수 혼합·추가 학습을 수행하지 않는다. 사용자 행동 이상탐지(6.2 이후)는 구현 범위에 포함하지 않는다.

아래 명령은 기존 KF-DeBERTa 로컬 실험 환경의 실행 예시다. 배포 저장소에는 `.venv-dlp`와 이 레거시 모델·실험 파일을 포함하지 않는다. 기본 문맥 mBERT 모델 한 세트는 Git LFS로 관리한다. 레거시 모드를 사용하는 서버에서는 Python 환경과 등록된 base 모델·체크포인트를 별도로 설치하고 `--base`, `--checkpoint`에 실제 경로를 지정한다. 기존 검증 환경은 Python 3.12.14, PyTorch 2.7.1+cu126, Transformers 4.49.0, tokenizers 0.21.4, NumPy 2.5.3이다. HTTP 서버는 Python 표준 라이브러리만 사용한다.

```powershell
.\.venv-dlp\Scripts\python.exe docversion/ai-service/server.py `
  --base experiments/dlp_multilingual_20261008/cache/kf_deberta `
  --checkpoint experiments/dlp_multilingual_20261008/transfer_runs/staged_20261016_completed/kf_deberta_partial_finetune.pt `
  --device auto --host 127.0.0.1 --port 8060
```

`--device cpu` 또는 `--device cuda`로 명시할 수 있다. auto는 사용 가능한 CUDA, 그 외에는 CPU를 선택한다. 모델은 프로세스 시작 시 한 번만 읽고 이후 재사용한다. base와 checkpoint 경로를 이동할 수 있으나 등록된 파일 SHA가 같아야 한다. 증분 `.pt`만으로는 추론할 수 없으며 base 가중치·토크나이저가 함께 필요하다. 체크포인트 SHA와 base 6개 파일 SHA를 시작 시 검사하고, `weights_only=True`, `local_files_only=True`, `trust_remote_code=False`를 사용한다. 네트워크 모델 다운로드는 비활성화한다. base 캐시와 연구 결과 파일은 수정하지 않는다.

독립 시연 화면은 <http://127.0.0.1:8060/>이며 9.x 없이 텍스트를 검사한다. 브라우저 저장소를 사용하지 않고 화면에 탐지 유형·위치·점수만 출력한다. 원문은 사용자가 입력한 textarea에만 남으며 지우기 버튼으로 비울 수 있다.

### HTTP 계약

`GET /health`는 `{ "status": "UP" | "STARTING" | "DOWN", "model": {...} }`을 반환한다. 모델 로딩 전/실패 시 HTTP 503, 준비 완료 시 HTTP 200이다. health에는 원문·탐지값·로컬 파일 경로를 넣지 않는다.

`POST /v1/analyze`, `Content-Type: application/json`:

```json
{
  "schemaVersion": "1",
  "requestId": "request-123",
  "contentId": "content-123",
  "textSha256": "원문을 UTF-8로 인코딩한 SHA-256 소문자 64자리",
  "text": "검사할 원문",
  "scope": "FULL"
}
```

요청에는 위 6개 필드만 허용한다. scope는 FULL 또는 DELTA이며 문자열 식별자는 1~256자다. 원문은 정규화나 줄바꿈 변환 없이 UTF-8 SHA를 검증한다. 원문 한도는 Unicode 코드 포인트 50,000자, JSON 본문 한도는 1 MiB다. 초과 입력은 자르지 않고 실패한다. JSON 중복 키와 잘못된 Unicode도 거절한다.

응답 필드:

```json
{
  "schemaVersion": "1",
  "requestId": "request-123",
  "textSha256": "요청과 같은 SHA-256",
  "status": "COMPLETED",
  "coordinateSystem": "UNICODE_CODE_POINT",
  "coverage": {"complete": true, "processedCharacters": 10, "totalCharacters": 10, "windows": 1},
  "model": {
    "modelId": "kakaobank/kf-deberta-base",
    "revision": "363b171d71443b0874b0bf9cea053eb5b1650633",
    "checkpointSha256": "5386be68b1af368713df8b13ed500d43e23783ed3de34801c99373ecccb317c9",
    "threshold": 0.7,
    "tokenizerVersion": "BertTokenizerFast;transformers=4.49.0;tokenizers=0.21.4"
  },
  "findings": [],
  "error": null
}
```

findings는 `{type,start,end,confidence}`만 담는다. type은 SSN, CREDIT_CARD, BANK_ACCOUNT, PHONE, EMAIL 중 하나이며 시작을 포함하고 끝을 제외하는 코드 포인트 구간이다. Java의 UTF-16 인덱스와 다르므로 클라이언트에서 변환해야 한다. 원문·탐지값은 응답이나 로그에 넣지 않는다. 같은 유형·시작·끝의 중복만 제거하고 겹치는 다른 구간이나 다른 유형은 유지한다.

coverage.complete는 **제공된 검사 입력 전체 처리 여부**다. DELTA의 입력을 모두 처리하면 true지만 그 결과를 전체 문서 판정으로 사용할 수 없다. 호출자가 원래 요청 scope와 contentId/textSha256를 함께 보존해야 한다. 이 서비스는 문서 안전 여부나 차단 정책을 직접 판정하지 않는다. 빈 입력도 전체 처리된 정상 결과로 표현한다.

실패 응답은 status=FAILED, 빈 findings, complete=false, processedCharacters=0, error={code,message}다. 오류 메시지에 원문이나 예외 내용을 포함하지 않는다. 입력 오류는 HTTP 400, 길이 초과 413, 잘못된 미디어 유형 415, 미준비/동시 추론 BUSY는 503, 모델 추론 오류는 500이다. 실패를 탐지 없음/정상 허용으로 해석하면 안 된다.

### 추론과 운영 범위

등록된 부분 전이학습 delta에서 마지막 두 블록과 공통 11라벨 BIO head를 복원한다. 모든 파라미터를 freeze하고 eval + inference_mode로 실행한다. 추가 업데이트는 0회다. FP32, eager attention, 특수 토큰 포함 256토큰, 내용 48토큰 겹침, 창 8개씩 처리를 유지한다. 모든 창의 softmax 확률을 원래 전역 토큰 위치별로 평균한 다음 한 번 BIO 복원한다. 토큰 가장자리 공백만 offset에서 제외하며 원문은 변형하지 않는다. orphan I는 새 개체를 시작하고 같은 유형 I는 겹침 또는 공백 간격일 때 연결한다. 개체 confidence는 선택된 BIO 라벨 확률의 FP32 평균이고 0.7 이상을 보존한다. 이 점수는 보정된 개인정보 확률이나 규칙의 정수 점수가 아니다.

프로세스 내부 동시 추론은 1개다. 추가 추론 요청은 큐에 무한 적재하지 않고 BUSY를 반환한다. HTTP 동시 연결은 16개, 읽기 타임아웃은 15초다. 기본 바인딩은 로컬 루프백이며 CORS를 열지 않는다. 서비스를 외부 네트워크에 노출할 때의 인증·TLS·요청자별 제어는 배포 계층에서 제공해야 한다. 요청 원문을 access log에 남기지 않는다. 모델 로딩 실패는 DOWN으로 노출한다. 모델 교체는 파일 검증과 서비스 재시작을 통해 수행한다.

이 체크포인트는 합성자료 9,000개로 학습하고 검증자료에서 임계값을 선택한 1 seed 연구 후보다. 독립 실문서 성능·정책 안전성·처리 지연 SLA를 입증하지 않으며 운영 적합성은 별도 자료로 확인해야 한다. 기존 규칙과의 단순 합집합 정책은 이 서비스에 적용하지 않았다.

### 검증

아래 모델 검증 예시는 별도 보관한 실험 자료와 모델 파일이 있는 로컬 환경에서만 실행한다.

```powershell
.\.venv-dlp\Scripts\python.exe -m unittest discover -s docversion/ai-service/tests -v
.\.venv-dlp\Scripts\python.exe docversion/ai-service/verify_model.py `
  --base experiments/dlp_multilingual_20261008/cache/kf_deberta `
  --checkpoint experiments/dlp_multilingual_20261008/transfer_runs/staged_20261016_completed/kf_deberta_partial_finetune.pt `
  --dataset experiments/dlp_multilingual_20261008/generated/candidate_seed20261015_v2/test.jsonl `
  --expected experiments/dlp_multilingual_20261008/transfer_runs/staged_20261016_completed/kf_deberta_partial_finetune_test_predictions.jsonl `
  --device cuda --output docversion/ai-service/verification_gpu.json
```

verify_model은 저장된 정상 예측 중 첫 비어 있지 않은 결과 한 건을 고정 선택해 HTTP 추론의 유형·구간·confidence를 대조한다. 기존 예측/정답을 서비스 런타임에 사용하지 않으며 모델이나 정책을 재선택하지 않는다. 빈 문자열과 emoji·NFD·NBSP·ZWSP가 포함된 짧은 원문도 실제 모델로 확인한다. verification JSON에는 원문이나 탐지값이 없고 입력 해시·구간 일치 여부·개수만 기록한다. CPU 검증은 같은 명령의 `--device cpu`와 새 output 경로를 사용한다.

2026-10-17 검증: unittest 17개 통과. GPU와 CPU의 258자 저장 fixture에서 탐지 3개의 유형·구간이 일치했고 confidence 최대 절대차는 각각 2.98e-7, 2.38e-7이었다. `--fixture-id annual_benefit_case_chronology.case00000.KOR` 및 `--dataset .../test_long.jsonl`로 확인한 8,945자/20창 장문에서도 2개 유형·구간이 일치했고 confidence 최대 절대차는 1.67e-6이었다. 결과는 `verification_gpu.json`, `verification_cpu.json`, `verification_long_gpu.json`에 기록했다. 이 검증은 구현 일치 확인이며 전체 평가를 재실행한 결과가 아니다.
