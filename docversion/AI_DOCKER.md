# Docker Compose에서 문맥 AI 실행

이 구성은 Java 문서 앱, MariaDB, Python 문맥 AI 서비스를 개발·시연용으로 함께 실행한다. 현재 AI 추론은 전달받은 4종 모델 중 **mBERT seed 42의 `best/` 체크포인트 하나(약 713MB)**를 사용한다. 전달받은 폴더 전체 약 60.8GB의 다른 모델·seed, 학습 재개용 `last.pt`, 실험 자료, 가상환경은 저장소에 포함하지 않으며 이 추론 실행에 필요하지 않다. 연구·학습 환경 전체를 복제하는 구성은 아니다. 모델 성능이 운영 기준을 통과했다는 뜻은 아니며 DLP V18 비교 정책은 `SHADOW`다.

## 준비

Docker Desktop/Compose와 Git LFS가 필요하다. GitHub 저장소를 클론한 후 루트에서 모델 파일을 받는다:

```powershell
git lfs pull
Get-FileHash -Algorithm SHA256 'docversion/models/context_v2_hard_negative_fresh_v1/mbert/trial_000/seed_42/best/model.safetensors'
```

SHA-256은 `042d4e83def8a7ecfe871f7ddad1dc0b29aca4261de9a2bd0837462534e05f53`이어야 한다. `best/`의 설정·토크나이저 파일과 형제 `complete.json`도 필요하다. AI 서비스가 시작할 때 가중치와 전체 폴더 digest를 검사한다.

## 실행

```powershell
cd docversion
$env:DOCVERSION_MODULE_AI = 'true'
docker compose --profile ai up -d --build ai-service
docker compose --profile ai ps ai-service  # healthy 확인
docker compose --profile container-app --profile ai up -d --build
docker compose ps
```

AI는 CPU로 추론하며, 첫 빌드는 Python·PyTorch 패키지를 다운로드하므로 시간이 걸린다. 앱은 `http://localhost:8080`, 독립 AI 화면과 상태 확인은 `http://127.0.0.1:8060`과 `http://127.0.0.1:8060/health`에 있다. 앱에서 `GET /api/modules`를 조회하면 AI 연결 상태를 볼 수 있다. AI 서비스가 healthy 상태가 된 뒤 앱을 시작한다. 모델은 AI 컨테이너에 읽기 전용으로 마운트하며 Java 이미지의 빌드 입력에서는 제외한다.

원래 작업 폴더처럼 모델을 저장소 밖에 보관한다면 `DOCVERSION_CONTEXT_MODEL_SOURCE`를 `seed_42` 폴더의 절대 경로로 지정하고 실행한다. 이 변수는 Docker 마운트의 호스트 경로만 바꾸며 컨테이너 안의 `best/` 구조는 유지한다.

```powershell
$env:DOCVERSION_CONTEXT_MODEL_SOURCE = 'C:\path\to\seed_42'
$env:DOCVERSION_MODULE_AI = 'true'
docker compose --profile ai up -d --build ai-service
docker compose --profile container-app --profile ai up -d --build
```

기존 `start-triple.ps1`은 Windows 호스트에서 Python AI를 별도 프로세스로 실행하는 경로로 유지한다. Compose 구성의 DB·저장소는 새 named volume으로 시작하므로 기존 로컬 문서와 검사 이력은 자동으로 나타나지 않는다. 운영 서버 배포에는 별도의 계정·DB 암호·포트·SMTP 설정이 필요하다.

Compose AI 이미지는 Python 3.12.16 및 로컬에서 검증한 직접 패키지 버전에 맞춘 **CPU 기반**이다. 로컬의 CUDA 12.6 환경과 하드웨어 성능까지 동일하게 만들지는 않는다. Docker 데몬이 꺼진 환경에서는 실제 이미지 빌드와 새 클론 기동을 검증할 수 없으므로 실행 후 `docker compose ps`, `/health`, `/api/modules`를 확인한다.
