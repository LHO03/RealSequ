# 구현 출처와 변경 범위

운영 Python 패키지는 `experiments` 모듈을 import하지 않는다. 다음 저장소 내부 연구 구현의 필요한 추론 부분만 독립 코드로 옮겼다. 원본 파일은 변경하지 않았다. 아래 SHA-256은 독립 서비스 구현 시 확인한 원본이다.

| 원본 (`experiments/dlp_multilingual_20261008/` 아래) | SHA-256 | 반영한 부분 |
|---|---|---|
| transfer_model.py | 91a62aaec8f67a4565a85eb25ffd34a43e5be8637116647bd9ceb61ebf28bca0 | KF base FP32/eager 로딩, 마지막 두 블록·head delta 복원 및 shape/dtype 검증 |
| transfer_data.py | 042d7a3283ed491fa155ed4d499e32e346b336259516ed6a02463e39d9cda5bd | 11라벨 순서, 256/48 창, 원문 offset, 전역 BIO 복원 |
| frozen_encoder.py | e3e328cf7bc42cbef5f826afa88faec27c1d87d12b9a091effb3386c8ce5dffa | fast tokenizer의 CLS/text/SEP·원문 offset 계약 |
| run_transfer.py | 1237ca1ae8cb22801b40462f32dda44fa2231cc389acd277cf49f03df8943b42 | 창별 softmax를 전역 토큰 위치에서 평균한 후 1회 decode |
| evaluation.py | a9ac180f4332becffbbad36d3aea9d10b4d8a34816ae63a97ab1800013f75668 | 토큰 offset 가장자리 공백 제거, 정확 동일 유형·구간 중복 제거 |
| fewshot_readout.py | 8c9f4dfa435682a02fda05ceab7212390eaba9a46d2d8e33723bbe484ad71f26 | confidence >= threshold의 포함 경계 |

학습·gold 라벨 접근·평가 점수 계산·임계값 탐색·데이터 선택은 운영 코드로 옮기지 않았다. 여러 모델용 adapter 대신 등록된 KF-DeBERTa만 허용한다. CPU에서도 실행하도록 CUDA 전용 계측을 제거했고 HTTP 전송·요청 검증·동시 추론 제한을 새로 추가했다. 실험과 동일한 BIO/창 병합/임계값 정책은 유지한다.

base 모델은 `kakaobank/kf-deberta-base`, revision `363b171d71443b0874b0bf9cea053eb5b1650633`이며 원래 cache의 LICENSE(MIT)를 따른다. 공식 설명: <https://huggingface.co/kakaobank/kf-deberta-base>. 학습된 delta는 이 저장소의 `transfer_runs/staged_20261016_completed/kf_deberta_partial_finetune.pt`이며 SHA-256 `5386be68b1af368713df8b13ed500d43e23783ed3de34801c99373ecccb317c9`다. 모델 가중치는 서비스 소스에 복사하지 않았다.

## 6유형 문맥 모델 모드

`--context-model` 모드는 전달받은 `experiments/same_surface_pii/`의 학습 코드에서 추론에 필요한 계약만 독립적으로 구현한다. `experiments` 패키지를 import하지 않고, 학습·정답 주석·평가 코드를 실행하지 않는다.

| 원본 | SHA-256 | 반영한 부분 |
|---|---|---|
| `context_pii_v2/modeling.py` | `e6475012e959850a68a41d95cc52c4fa21b0336dd634b6a26970dd71c4f73d25` | 토크나이저별 CLS/text/SEP, KoBERT SentencePiece 원문 위치 복원, 창당 512토큰 |
| `context_pii_v2/data.py` | `3ca3462ec76c151d16e1a88e9721b8db4ae0d403e87e1d6c44aecf00f3fb1c78` | 13라벨 BIO 순서와 연결 규칙 |

새 서비스 구현은 로컬 `best/`의 전체 `model.safetensors`, 설정 및 토크나이저를 읽는다. 길이가 512토큰을 넘는 문서는 510개 내용 토큰과 64개 겹침을 가진 창으로 전부 처리하고, 겹친 토큰의 softmax를 평균한 뒤 전체 문서에서 BIO를 한 번 복원한다. 선택된 BIO 라벨의 실제 softmax 확률을 구간별 평균해 confidence로 전송하며 추가 임계값은 적용하지 않는다. 모델 파일은 서비스 소스에 복사하지 않았다.
