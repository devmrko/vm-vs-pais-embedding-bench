[← 이전: §10 재현 명령](./09-recreate.md) · [TOC](./README.md) · [다음: 부록 A 용어 사전 →](./glossary.md)

# §11. 다음 벤치 후보: Oracle Private AI Services Container (PAIS)

## 11.1 PAIS 가 무엇이고 왜 다음 비교군인가

[Oracle Private AI Services Container](https://www.oracle.com/database/private_ai_services_container/) (이하 **PAIS**) 는 Oracle 이 패키징한 **on-prem (자체 데이터센터/사내 서버) · air-gap (인터넷 차단망) 가능한 임베딩 추론 컨테이너**. 본 리포트의 TEI 와 다음과 같은 점에서 동급 비교 대상.

> 💡 **air-gap 이란?** 보안·규제 때문에 *물리적으로 인터넷에 연결되지 않은* 네트워크 환경. 예: 정부·금융 사내망, 군 시설, 일부 의료 시스템. 모델을 외부에서 download 할 수 없어서 **컨테이너 이미지 안에 모델이 같이 들어있어야** 운영 가능. TEI 는 처음 실행될 때 Hugging Face 에서 모델을 다운로드해야 하므로 air-gap 환경에서는 그대로 못 씀 (별도로 모델 파일을 옮겨와야 함). PAIS 는 이미지 안에 6개 모델이 사전 번들 되어있어서 인터넷 없이 바로 동작. 자세한 정의는 [부록 A-10](./glossary.md#a-10-운영--배포--보안-환경-용어) 참고.

| 항목 | TEI (본 리포트) | Oracle PAIS Container |
|---|---|---|
| 구현 | Rust + ONNX Runtime | ONNX Runtime (multi-thread) |
| API | TEI 고유 (`POST /embed`) | **OpenAI 호환** (`POST /v1/embeddings`) |
| 모델 | HF 모델 ID → 자동 download | **6개 모델 사전 번들** + Oracle ONNX Pipeline 으로 커스텀 import |
| 배포 | `podman run ghcr.io/huggingface/...` | `podman run` Oracle 컨테이너 이미지 |
| 라이선스 | Apache 2.0 (OSS) | Oracle 제공 (AI Database 26ai 연계) |
| Air-gap | ❌ (HF 다운로드 필요) | ✅ (모델이 이미지 내부) |
| DB 연동 | 직접 SQL 호출 필요 | `DBMS_VECTOR` 가 외부 provider 로 호출 가능 |
| 최소 사양 | ~6–8 GB RAM | **16 GB RAM, 22 GB 디스크** (Oracle 명시) |
| GPU 빌드 | ✅ (별도 image) | ⚠️ 확인 필요 (현재 CPU 중심) |

PAIS 가 ONNX Runtime 기반이라 본 리포트의 **메커니즘적 결론은 그대로 적용된다**:
- 메모리 바운드 워크로드 (transformer FFN, 5 ops/byte)
- 세 개의 knob 모델 (vCPU 선형, BW sublinear, ONNX sync superlinear)
- cpuset 은 CPU 시간만 자르고 메모리 대역폭은 못 자름
- VM 분리만이 진정한 BW 격리
- 메모리 사이즈 ≠ 대역폭

→ **시나리오 A–F 는 거의 1:1 재현 가능.** PAIS 의 16 GB 최소 사양도 본 리포트의 ~6–8 GB working set 분석을 거꾸로 확인해주는 수치 (Oracle 은 여러 모델 동시 로드 가능성까지 감안한 여유).

## 11.2 BenchApp 변경 사항 (최소)

```diff
- TEI_URL=http://localhost:8081
+ PAIS_URL=http://localhost:8080/v1/embeddings

# 요청 payload
- {"inputs": ["text1", "text2", ...]}
+ {"input": ["text1", "text2", ...], "model": "intfloat-multilingual-e5-large"}

# 응답 파싱
- vectors = response.json()                              // TEI: [[..],[..]]
+ vectors = response.json().data.map(d -> d.embedding)   // OpenAI: {data:[{embedding:[..]}, ...]}
```

Loom + Semaphore + JDBC writeback + batch sweep 로직은 **전부 그대로** 유지. `WebClient` 의 endpoint 와 JSON 매핑만 갈아끼움.

## 11.3 시나리오 매핑

| 시나리오 | PAIS 에서 재현 | 메모 |
|---|---|---|
| A (5 OCPU 1 인스턴스) | ✅ 동일 podman run, shape 5 OCPU | rps 직접 비교 → TEI 대비 overhead delta 측정 |
| B (10 OCPU 1 인스턴스, vertical) | ✅ | rps/vCPU 가 똑같이 0.40 부근으로 떨어지는지 검증 |
| C (10 OCPU 2 cpuset replica) | ✅ | +33% 패턴 재현 → "세 knob" 모델 universality 검증 |
| D (10 OCPU 4 cpuset replica) | ✅ | +4% 천장 재현 → BW ceiling universality |
| E (5 × 2 OCPU 분리 VM) | ✅ | 동일 |
| F (5 × 5 OCPU 분리 VM) | ✅ | 선형 scale 재현 → NUMA 격리 효과 universality |
| G (A10 GPU) | ❌ | **PAIS 임베딩 서비스의 GPU 빌드는 현재 없음 (2026-05-14 확인).** registry 에 존재하는 GPU 태그는 `gpu-index-26.1.0.0.0` 하나뿐이고, 이는 *vector index* 서비스용 (HNSW/IVF 인덱스 빌드 가속) 으로 `/v1/embeddings` 호출과는 다른 컴포넌트. 따라서 본 리포트의 [§4.7](./04-scenarios.md) (TEI A10 = 675 rps) 가 GPU 임베딩의 유일한 reference 로 남고, PAIS-GPU 임베딩 비교는 **Oracle 이 이미지를 추가로 publish 할 때까지 보류**. 우리 쪽 gap 이 아니라 Oracle 쪽 product gap. |

## 11.4 권장 측정 phase

### Phase 0 — PAIS 설치 가이드 (실제로 거쳐본 단계, 2026-05-14)

본 벤치 환경(`embed-pais-test`, OL9, E5.Flex 5 OCPU / 16 GB / 30 GB 부트디스크) 에서 처음부터 끝까지 실제로 거친 단계. 각 단계마다 실제 부딪힌 함정을 같이 적어둠.

**0-1. VM 프로비저닝 (OCI CLI)**

```bash
# 기존 VM (예: embed-bench-e5) 의 subnet · image OCID 를 참조해서 동일 VCN 안에 띄움
oci compute instance launch \
  --region ap-seoul-1 \
  --availability-domain <AD> \
  --compartment-id <COMPARTMENT_OCID> \
  --shape VM.Standard.E5.Flex \
  --shape-config '{"ocpus":5,"memoryInGBs":16}' \
  --subnet-id <SUBNET_OCID> \
  --image-id <OL9_X86_IMAGE_OCID> \
  --display-name embed-pais-test \
  --assign-public-ip true \
  --ssh-authorized-keys-file ~/.ssh/id_rsa.pub \
  --user-data-file bootstrap-pais.sh \
  --wait-for-state RUNNING
```

`bootstrap-pais.sh` 는 cloud-init 으로 `podman` · `openssl` · `unzip` 만 미리 설치. 인증·라이선스가 필요한 단계는 cloud-init 에서 불가능하므로 수동.

**0-2. Oracle Container Registry — 라이선스 수락 (사람만 가능)**

`container-registry.oracle.com` 은 *podman login 만으로는 부족*. 다음 두 단계 모두 필요:

1. VM 에서 `sudo podman login container-registry.oracle.com` — Oracle SSO 계정 인증
2. **브라우저** 로 https://container-registry.oracle.com 접속 → **Database → private-ai** → **Oracle Standard Terms and Restrictions** 동의 클릭

> ⚠️ 1번만 하고 pull 하면 다음 에러:
> ```
> Error: ... reading manifest 25.1.3.0.0 in container-registry.oracle.com/database/private-ai: requested access to the resource is denied
> ```
> 자격 증명 문제 아님. 반드시 브라우저에서 EULA 동의. 계정당·이미지 패밀리당 1회.

**0-3. 운영자 계정으로 podman login (이게 함정 #1)**

설치 스크립트가 `podman pull` 을 *내부적으로* 부르는데, **이 호출은 sudo 가 아닌 일반 사용자(opc) 로 실행되는 rootless podman**. 따라서 sudo podman login 으로는 부족.

```bash
# opc 사용자로도 별도 login 필수
podman login container-registry.oracle.com  # 같은 SSO 계정 + token
```

또한 디스크가 30 GB 밖에 없으므로 sudo podman 으로 미리 pull 받았으면 옮기지 말고 지우고 시작:

```bash
sudo podman rmi container-registry.oracle.com/database/private-ai:25.1.3.0.0 2>/dev/null
```

**0-4. 컨테이너가 SSH 끊기면 같이 죽지 않게 — linger (함정 #2)**

rootless podman 컨테이너는 *사용자 systemd 세션* 안에서 살고, opc 가 SSH 끊으면 세션이 정리되면서 컨테이너도 같이 SIGTERM. 이걸 막으려면:

```bash
sudo loginctl enable-linger opc
```

이거 안 하면 PAIS 컨테이너가 띄운 직후엔 동작하지만 *백그라운드 작업으로 컨테이너를 시작한 SSH 세션이 종료되는 순간 컨테이너도 graceful shutdown*. 실측에서 `Exit (143) Embedded Application shutting down` 으로 확인.

**0-5. 설치 스크립트 추출**

PAIS 이미지 내부 `/privateai/scripts/privateai-setup-25.1.3.0.0.zip` 에 setup 스크립트들이 들어 있음:

```bash
mkdir -p ~/pais && cd ~/pais
IMAGEID=$(sudo podman create container-registry.oracle.com/database/private-ai:25.1.3.0.0)
sudo mkdir -p scripts-dump
sudo podman cp $IMAGEID:/privateai/scripts/. ./scripts-dump/
sudo podman rm $IMAGEID
sudo unzip -o scripts-dump/privateai-setup-25.1.3.0.0.zip -d .
# → ~/pais/setup/{quickStart,secretsSetup,configSetup,containerSetup,util}.sh + SETUP_README.md
```

**0-6. secretsSetup · configSetup · containerSetup — rootless 로 실행 (함정 #3)**

스크립트가 `podman unshare` 로 컨테이너 UID 2001 ↔ 호스트 UID 매핑을 조회하는데, **sudo 로 돌리면 root 에는 subuid 매핑이 없어서 실패**:

```
Error: please use unshare with rootless
FAIL: No mapping found for container UID 2001
```

따라서 **sudo 없이 opc 로** 실행:

```bash
# 이전 sudo 흔적이 있으면 소유권 회복
sudo chown -R opc:opc ~/pais/secrets ~/pais/data 2>/dev/null
sudo rm -rf ~/pais/data 2>/dev/null

cd ~/pais/setup

# 인증서·API key 생성 (HTTP 만 쓸 거면 키는 안 써도 됨)
bash ./secretsSetup.sh -s ~/pais/secrets \
  --subj "/C=US/ST=CA/L=RWC/O=Oracle/OU=Bench/CN=$(hostname -I | awk '{print $1}')"

# 모델·로그·인증서 데이터 디렉터리 구성
bash ./configSetup.sh -s ~/pais/secrets -d ~/pais/data

# 컨테이너 기동 (HTTP, 포트 8080 — 벤치 단순화를 위해 TLS 끔)
bash ./containerSetup.sh -d ~/pais/data -v 25.1.3.0.0 -n privateai --http -p 8080
```

스크립트가 두 번째 `podman pull` 을 수행하므로 (rootless 영역으로) Phase 0-3 의 login 이 효력 발휘. 약 5.2 GB pull, 5 OCPU 에서 1–2분.

**0-7. 헬스 체크 + 단발 smoke test**

```bash
# 컨테이너 startup ~5초 후
curl -i http://localhost:8080/health   # 200 OK 이면 OK
curl -s http://localhost:8080/v1/models | python3 -m json.tool

# 임베딩 호출 (OpenAI shape)
curl -s -X POST http://localhost:8080/v1/embeddings \
  -H 'Content-Type: application/json' \
  -d '{"model":"multilingual-e5-large","input":["hello world","quick brown fox"]}' \
  | python3 -c 'import sys,json; d=json.load(sys.stdin); print("vectors:",len(d["data"]),"dim:",len(d["data"][0]["embedding"]))'
# → vectors: 2 dim: 1024
```

**0-8. 번들 모델 (참고)**

`/v1/models` 응답 기준 6개 사전 번들:

| 모델 | size | capability |
|---|---:|---|
| `all-minilm-l12-v2` | 127 MB | TEXT |
| `multilingual-e5-base` | 1.04 GB | TEXT |
| `multilingual-e5-large` | 2.09 GB | TEXT  ← 본 벤치 사용 |
| `all-mpnet-base-v2` | 415 MB | TEXT |
| `clip-vit-base-patch32-txt` | 243 MB | TEXT |
| `clip-vit-base-patch32-img` | 335 MB | IMAGE |

커스텀 모델은 Oracle ONNX Pipeline (Sentence-Transformers → ONNX) 으로 변환해 `configSetup.sh -m` 으로 마운트.

**0-9. 라이선스 수락은 1회**

같은 SSO 계정 + 같은 이미지 패밀리면 다른 VM 에서도 재수락 불필요 (서버 측 상태). 단 다른 이미지 패밀리(예: `database/free`) 는 별도.

### Phase 1 — Baseline (✅ 실측 완료, 2026-05-14)

VM: OCI E5.Flex 5 OCPU / 16 GB / OL9 / ap-seoul-1.
컨테이너: `container-registry.oracle.com/database/private-ai:25.1.3.0.0`, HTTP :8080.
모델: 번들 **`multilingual-e5-large`** (FP32, 2.09 GB) — TEI baseline 의 `intfloat/multilingual-e5-large-instruct` 와는 같은 e5-large 24-layer / 1024-dim 아키텍처지만 *instruction-tuned 변종이 아닌 base 변종*. 같은 FLOPs/token.
측정: embed-only (DB 미포함). `embed-bench/scale-out/pais_bench.py` 로 측정. 입력 길이 ~100 token (KB 본문 paragraph 수준).

**시나리오 A 매칭 sweep (medium input, ~100 token):**

| concurrency | batch | rps | p50 batch ms |
|---:|---:|---:|---:|
| 1  | 1 | 6.41 | 138 |
| 1  | 8 | **7.84** | 1018 |
| 10 | 8 | 7.50 | 10,581 |
| 20 | 8 | 7.49 | 16,046 |

→ **5 OCPU 단일 PAIS 천장 ≈ 7.5 rps**, c=10 부터 평탄 (TEI 와 같은 server-saturated 패턴).

**vs TEI Scenario A baseline (5.6 rps, e5-large-instruct, 5 OCPU, end-to-end including DB):**
- 절대치: PAIS ≈ **1.34× TEI**. DB 미포함 보정 (~+5% TEI) 까지 감안하면 **약 +25–30%**.
- 형태(shape): 동일. c=1→c=20 가도 거의 평탄(15.9% 향상) — server-side saturation 패턴 일치.
- 즉 본 리포트의 **메커니즘적 결론(서버가 막혀서 클라이언트 동시성이 별 의미 없음)은 PAIS 에서도 그대로 재현**.

**민감도 — 입력 길이가 핵심 변수:**

| input tokens | c=1 b=1 rps | c=20 b=8 rps |
|---|---:|---:|
| ~25 (한 문장) | 12.8 | 14.5 |
| ~100 (한 문단) | 6.4 | 7.5 |
| 512 (max, truncated) | 1.2 | timeouts (>60s) |

memory-bound transformer 라 input 길이에 거의 선형으로 latency 가 늘어남. TEI baseline 의 1000 row 평균은 ~100 token 수준으로 추정 (PAIS 7.5 rps ↔ TEI 5.6 rps 의 길이/모델 차이 일관성).

**+25~30% 차이 출처 추정** (확정은 Phase 3 필요):
- 가장 가능성 높음: **Oracle 의 ONNX Runtime tuning** (intra_op_num_threads, batch micro-batching, fused kernels) — 같은 5 OCPU 에서 더 짜낸 결과.
- 보조적 가능성: model variant (`-instruct` vs base) 의 prefix/instruction encoding 처리 차이.
- 거의 무관: OpenAI API 어댑터 오버헤드 (응답 JSON 이 살짝 큰 정도, 5 OCPU 천장에 영향 X).

**결론**: PAIS 는 본 리포트의 결론을 *깨지 않는다* — 같은 saturation 패턴, 같은 sweet-spot 가능성. 단, **절대 throughput 은 PAIS 가 ~30% 우위** 라는 측정치를 새로 얻음. self-host 임베딩을 Oracle Database 와 함께 쓸 거면 PAIS 가 단위 OCPU 당 더 효율적이라는 1차 근거.

> 비용 메모: 단발 VM 1h 운영 비용 ≈ $0.13. 측정 종료 후 즉시 terminate (`oci compute instance terminate --region ap-seoul-1 --instance-id <OCID> --force`).

### Phase 2 — Universality (하루, 미실시)
4. 시나리오 C 재현 (cpuset 2 replica). +33% 패턴 검증
5. 시나리오 F 재현 (5 × 5 OCPU 분리 VM). 선형 scale 검증
6. **여기서 두 패턴이 모두 재현되면 본 리포트의 결론을 PAIS 에도 자신 있게 일반화 가능**

### Phase 3 — 동등 모델 (선택, 미실시)
7. `multilingual-e5-large-instruct` 를 Oracle ONNX Pipeline 으로 변환·import (Sentence-Transformers → ONNX)
8. Phase 1·2 를 동일 모델로 재실행 → apples-to-apples 비교

### Phase G — GPU 임베딩 (보류, Oracle product gap)

§11.3 표의 G 행 참고. PAIS 임베딩 서비스의 GPU 빌드가 **registry 에 publish 되지 않음 (2026-05-14 확인)**. 존재하는 GPU 태그 `gpu-index-26.1.0.0.0` 은 vector index 빌드 가속용으로 별도 컴포넌트.

GPU 임베딩 비교 reference 는 본 리포트 [§4.7](./04-scenarios.md) (TEI `:cuda-*` 빌드, A10 = 675 rps) 으로 충분. Oracle 이 추후 GPU 임베딩 이미지를 publish 하면 그때 Phase G 추가.

## 11.5 VM 위에 그냥 임베딩 띄우는 거랑 PAIS 쓰는 거랑 결정적으로 다른가?

자주 나오는 질문이라 따로 정리. **결론부터: 근본적으로 같은 접근, 패키징·튜닝·통합 부분이 다름.** 둘 다 "OCI VM 안의 podman 컨테이너에서 ONNX Runtime 으로 transformer 임베딩 모델 서빙" 이라는 같은 그림.

### 같은 부분 (메커니즘 = 본 리포트 결론이 그대로 성립하는 이유)

| 항목 | TEI (VM 직접) | PAIS |
|---|---|---|
| 추론 엔진 클래스 | ONNX Runtime | ONNX Runtime |
| transformer FFN 산술 강도 | 5 ops/byte | 5 ops/byte |
| CPU 자원 성격 | memory-bandwidth bound | memory-bandwidth bound |
| 컨테이너 격리의 한계 | cpuset 은 CPU 시간만 자름 | 동일 |
| 동시성 응답 | server-saturated, c>1 평탄 | server-saturated, c>1 평탄 (실측 §11.4) |
| sweet spot 위치 | 5 OCPU 부근 | 5 OCPU 부근 (예상, Phase 2 검증 대상) |

→ 본 리포트 [§3](./03-results-overview.md)·[§6.3](./06-mechanism.md)·[§6.4](./06-mechanism.md) 의 모든 결론 (메모리 대역폭, 세 knob, sweet spot 결정 규칙) 은 PAIS 에서도 그대로 적용.

### 다른 부분 (패키징·운영 레벨)

| 항목 | TEI (VM 직접) | PAIS | 실무 영향 |
|---|---|---|---|
| 모델 로드 | HF 에서 자동 다운로드 (cold start 60–90s) | 이미지 내부에 6개 번들 | air-gap 환경 가능 여부 |
| API 형식 | TEI 고유 (`POST /embed`, `{"inputs":[]}`) | OpenAI 호환 (`POST /v1/embeddings`, `{"model":, "input":[]}`) | OCI GenAI 관리형↔self-host 무중단 전환 가능 여부 |
| Oracle DB 연동 | Java/Python 미들웨어 필요 | `DBMS_VECTOR` 가 직접 REST 호출 | RAG 경로 hop 1개 절약 |
| 라이선스 | Apache 2.0 (OSS) | Oracle 라이선스 + Registry EULA 수락 필요 | 정책·규제 환경 |
| 커스텀 모델 | HF 모델 ID 만 주면 됨 | Oracle ONNX Pipeline 으로 변환·import 필요 | 신모델 도입 마찰 |
| 5 OCPU 단일 처리율 (실측) | 5.6 rps (e5-large-instruct, 100tok, end-to-end) | **7.5 rps** (e5-large, 100tok, embed-only) | PAIS 가 ~25–30% 우위 |
| 최소 메모리 (벤더 권고) | ~6–8 GB | **16 GB** (Oracle 명시) | 작은 VM 에서 시작 가능 여부 |

### "그래서 뭘 쓰지?" 의사결정 가이드

```
질문                                              답
─────────────────────────────────────────────  ─────────
air-gap / 사내망 격리 필수?                       → PAIS
Oracle Database 26ai 와 직접 통합?                → PAIS
관리형(OCI GenAI) 으로 마이그레이션 가능성 열어둠? → PAIS (OpenAI API 호환)
오픈소스 라이선스만 사용?                          → TEI
임의 HF 모델 빠른 도입?                            → TEI
OCPU 당 최대 처리율?                              → PAIS (~30% 우위, 단 동일 모델·길이로 Phase 3 재검증 필요)
sweet-spot 사이즈 결정 규칙(§6.4) 적용?           → 둘 다 동일하게 적용
GPU 임베딩 필요?                                  → TEI (PAIS GPU 임베딩 이미지 미배포, §11.3·11.4 Phase G)
```

### 핵심 한 줄

> **"VM 위 임베딩" 이라는 큰 그림에선 TEI 와 PAIS 가 같은 클래스다.** 둘 다 본 리포트의 메커니즘적 결론이 적용된다. 선택은 *throughput* 이 아니라 **운영 요구사항** (air-gap, OpenAI API, DB 직접 호출, 라이선스) 으로 한다. 측정상 PAIS 가 5 OCPU 에서 ~30% 빠른 것은 *추가 보너스* 일 뿐, 결정 변수는 아님.

## 11.6 PAIS 만 측정 가능한 데이터 포인트

본 리포트에 없는 새 측정 가치가 있는 항목:

| 항목 | TEI | PAIS | 가치 |
|---|---|---|---|
| Cold start | HF 다운로드 ~60–90s | 이미지 내부, ~10–30s 예상 | Air-gap 환경·spike 대응 |
| `DBMS_VECTOR` 직접 호출 latency | n/a (Java HTTP 만) | DB 가 직접 PAIS REST 호출 | RAG 경로의 hop 절약 |
| Air-gap 운영 | ❌ | ✅ | 컴플라이언스/오프라인 데모 |
| OpenAI API 호환 | ❌ | ✅ | OCI GenAI 관리형 ↔ self-host 간 무중단 전환 |

특히 **`DBMS_VECTOR` → PAIS 직접 호출 경로**는 본 리포트의 "Java BenchApp → TEI → JDBC" 경로보다 hop 이 하나 줄어듦. RAG 응답 latency 가 critical 한 시나리오에서 의미 있는 차이일 수 있음 — 측정해볼 가치 큼.

## 11.7 참고 자료

- [Oracle Private AI Services Container — 제품 페이지](https://www.oracle.com/database/private_ai_services_container/)
- [User's Guide (26ai)](https://docs.oracle.com/en/database/oracle/oracle-database/26/prvai/install-private-ai-services-container.html)
- [Introducing the NEW Oracle Private AI Services Container (Oracle blog)](https://blogs.oracle.com/database/introducing-the-new-oracle-private-ai-services-container)
- [Getting Started with Private AI Services Container (Oracle blog)](https://blogs.oracle.com/database/getting-started-with-private-ai-services-container)
- [FAQ](https://www.oracle.com/database/private_ai_services_container/faq/)

## 11.8 한 줄 요약

> **PAIS 는 TEI 와 같은 ONNX 가족이라 본 리포트의 모든 메커니즘적 결론이 그대로 적용된다 — 2026-05-14 실측으로 1차 확인됨.** Phase 1 결과: 5 OCPU 단일 PAIS = **7.5 rps** (TEI 5.6 rps 의 ~1.34×, 같은 saturation 형태). A–F 시나리오는 endpoint·payload만 바꾸면 재현 가능하고, Phase 2/3 (cpuset replica, 동등 모델) 은 향후 측정 대상.

---

[← 이전: §10 재현 명령](./09-recreate.md) · [TOC](./README.md) · [다음: 부록 A 용어 사전 →](./glossary.md)
