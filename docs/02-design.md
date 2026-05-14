[← 이전: §1 배경](./01-background.md) · [TOC](./README.md) · [다음: §3 결과 한눈에 →](./03-results-overview.md)

# §2. 실험 설계

## 2.1 무엇을 변화시켰나

- **VM 사이즈**: 5 OCPU(10 vCPU) → 10 OCPU(20 vCPU) — *vertical scale*
- **TEI 인스턴스 수**: 1개 / 2개 / 4개 (cpuset으로 코어 분할)
- **VM 개수**: 1대 vs 2대 vs 5대 (외부 nginx LB) — *horizontal scale*
- **클라이언트 동시성**: Spring Boot + Project Loom 가상 스레드 1~50개
- **배치 크기**: 1 vs 8

## 2.2 무엇을 측정했나

- **wall-clock 처리율 (rps)**: 1000행 한 번에 적재할 때 초당 몇 행
- **per-batch latency**: HTTP 요청 한 건당 min/p50/p90/p95/p99/max (ms)
- **CPU 사용률**: TEI 컨테이너가 실제로 코어를 얼마나 쓰는지

## 2.3 환경

| 구성 요소 | 사양 |
|---|---|
| VM | OCI VM.Standard.E5.Flex (Genoa, 2.3 GHz) |
| OS | Oracle Linux 9 |
| 컨테이너 | podman 5.x (rootful — cpuset이 user slice에 위임 안 되는 이슈로) |
| 추론 서버 | HF TEI v1.7.4 (Rust + ONNX Runtime CPU 빌드) |
| 모델 | `intfloat/multilingual-e5-large-instruct` (1024-dim, ONNX FP32) |
| 클라이언트 | JDK 21 + Spring Boot 3.3.4 + WebClient + Loom virtual threads |
| DB | Oracle 23ai BaseDB 단일 노드, 같은 VCN/서브넷, intra-subnet 1521 |
| 데이터 | `knowledge_base` 1,000 rows, `title || '. ' || content` (평균 ~150 토큰) |

## 2.4 왜 이 구성으로 골랐나 — 컴포넌트별 선택 근거

표만으로는 "왜 이걸 골랐나"가 안 보인다. 각 항목의 대안과 trade-off 를 같이 적는다.

### 2.4.1 VM shape — VM.Standard.E5.Flex (AMD Genoa) + VM.GPU.A10.1

| 후보 | 선택? | 이유 |
|---|---|---|
| **E5.Flex (Genoa, DDR5)** | ✅ | OCI AP-Seoul 최신 세대. DDR5-4800 → 코어당 BW 충분. OCPU 단위로 1~94 까지 ramp 가능 → 스윕에 유리. BYOL 라이선스 친화 ratio |
| E4.Flex (Milan, DDR4) | ❌ | 한 세대 전. DDR4-3200 BW 가 본 워크로드의 sweet spot 을 왜곡함. 같은 모델로 sweet spot 비교했더니 4 OCPU 로 내려감 (메모리에 묶임) |
| X9 (Skylake) | ❌ | OCI 에서 deprecated 경로 |
| A1 (Ampere Altra Arm) | ❌ | ONNX Runtime aarch64 CPU 빌드는 가능하지만 TEI 공식 컨테이너 이미지가 x86_64 위주. 별도 이미지 빌드 필요. 이 벤치는 "공식 이미지를 그대로 쓰는" 경로를 추적 |
| **GPU.A10.1** | ✅ | OCI 에서 quota 신청만 통과되면 가장 싸게 시작 가능한 GPU (~$2/h). A100/H100 은 quota·재고·비용 장벽이 압도적으로 큼 |
| GPU.A100 / H100 | ❌ | quota 받기 어려움. 또한 임베딩 워크로드는 A10 도 batch=8 부터 saturate → A100 이 "정당화" 되는 트래픽이 아주 큼. A10 으로 충분 |

**장점**: 같은 family 안에서 OCPU 만 in-place resize 로 바꿀 수 있어 reboot 1분에 OCPU 5↔10 비교가 가능. 별도 VM launch 없이 vertical scale 측정.
**단점**: AP-Seoul 한정 데이터. US-Phoenix/Frankfurt 의 동일 shape 도 같은 결과를 줄 것이라 추정하지만 검증 안 됨. 다른 vendor (Azure Standard_D*as_v6, AWS m7a) 는 별도 측정 필요.

### 2.4.2 추론 서버 — HF TEI

| 후보 | 선택? | 이유 |
|---|---|---|
| **HF text-embeddings-inference (TEI)** | ✅ | (a) 공식 컨테이너 (`ghcr.io/huggingface/text-embeddings-inference`) 가 CPU·CUDA·Ampere 빌드를 모두 제공 — 같은 코드 경로로 CPU↔GPU 비교 가능. (b) Rust + ONNX Runtime → JIT warmup 없이 안정적. (c) 동적 배칭이 서버에서 자동 → 클라이언트 batch=1 으로 보내도 server-side 배칭 |
| vLLM | ❌ | LLM 추론에 최적화 (paged attention 등). 임베딩은 vLLM 의 강점 영역이 아니고 모델 지원 범위도 좁음 |
| BentoML / Triton + ONNX | ❌ | 더 유연하지만 서빙 코드를 직접 짜야 함. "공식 컨테이너 그대로" 비교가 안 됨 |
| FastAPI + sentence-transformers | ❌ | 가장 흔한 패턴이지만 Python GIL + uvicorn 워커 모델 한계. dynamic batching 직접 구현 필요. 본 벤치의 baseline 아님 |
| **Oracle PAIS Container** | ✅ (별도 챕터) | OCI 환경에서 Oracle 이 공식 배포. air-gap·EULA 측면에서 TEI 가 못 채우는 자리. [§11](./10-pais.md) 참고 |

**장점**: 공식 이미지를 `podman pull` 한 줄로 비교 시작. CPU/GPU 결과를 같은 binary semantic 위에서 비교.
**단점**: TEI 가 채택한 max-batch-tokens, max-client-batch-size 같은 내부 기본값이 결과에 영향. 다른 추론 서버(예: 자체 ONNX Runtime 직접 호출)는 다른 sweet spot 을 보일 수 있음.

### 2.4.3 모델 — `intfloat/multilingual-e5-large-instruct` (1024-dim, FP32 ONNX)

| 후보 | 선택? | 이유 |
|---|---|---|
| **multilingual-e5-large-instruct** | ✅ | (a) 한국어 retrieval 품질이 production-ready 수준. (b) 1024-dim 으로 Oracle 23ai `VECTOR(1024)` 와 자연스럽게 매칭. (c) instruct 프롬프트 prefix 가 있어 "query vs passage" 분리 — 실전 RAG 에 가까움. (d) PAIS 도 같은 `multilingual-e5-large` family 를 제공 → 공정 비교 가능 |
| BGE-M3 (1024-dim) | ❌ | 강력하지만 dense + sparse + multivec hybrid → 본 벤치는 dense 단일축만 측정. 다른 축은 별도 벤치가 필요 |
| OpenAI `text-embedding-3-large` (3072-dim) | ❌ | 관리형 API 라 self-host 비교 대상이 아님. cost-comparison 에서만 등장 |
| e5-large (영문 only) | ❌ | 한국어 사용 시나리오에 부적합 |
| multilingual-e5-base (768-dim) | ❌ | 더 빠르지만 품질이 instruct 만큼 안 나옴. "품질 충분하면서 가장 무거운 축" 측정이 목표 |
| FP16 / INT8 quantized | ❌ | CPU 빌드는 FP32 가 ONNX Runtime 의 기본. quantize 시 정확도 하락이 워크로드별로 다르고 본 측정 축이 아님. GPU 빌드는 TEI 가 자동 FP16 → 그 자체로 CPU↔GPU 의 정직한 비교 |

**장점**: 한국어 RAG production 후보 모델 중 가장 부담스러운 축(1024-dim FP32 large). 이게 sweet spot 5 OCPU 면 base 모델은 더 작은 OCPU 에서도 sweet spot 잡힘 → 본 결과가 lower bound.
**단점**: 더 가벼운 모델(base, small) 에서는 sweet spot OCPU 가 달라짐. [§6.4](./06-mechanism.md) 의 결정 규칙으로 일반화.

### 2.4.4 컨테이너 런타임 — rootful podman

| 선택 | 이유 |
|---|---|
| **rootful podman (`sudo podman`)** | OL9 기본. `--cpuset-cpus` 가 user slice 에 위임 안 되는 OL9/cgroup v2 이슈 회피. K8s 없이 단일 노드 비교라 `systemd --user` 보다 단순 |
| rootless podman | cpuset 위임 설정 추가 필요. 본 벤치는 회피 |
| docker | OL9 기본 패키지 아님. podman 으로 충분 |
| Kubernetes | 1~5대 비교에 K8s 오버헤드가 커서 신호 손실 가능. 운영 단계로 가면 K8s 권장 — 본 벤치 결과는 그대로 transfer |

**장점**: 1줄 `podman run` 으로 재현 가능. side-effect 적음.
**단점**: rootful 이라 production 보안 정책에서는 rootless + cpuset 위임 설정으로 옮겨야 함. 이건 셋업 차이일 뿐 처리율에는 영향 없음.

### 2.4.5 클라이언트 — Spring Boot + Loom + WebClient + UCP

| 후보 | 선택? | 이유 |
|---|---|---|
| **JDK 21 + Spring Boot + Loom + WebClient + UCP** | ✅ | 같은 vCN/JDBC pool 로 TEI 호출과 DB 적재를 한 트랜잭션 흐름에서 측정. Loom 가상스레드로 1~50 concurrency 를 thread pool 튜닝 없이 변경. 실제 Oracle 운영 환경에서 가장 자주 쓰는 스택 |
| Python locust/k6 | ❌ | HTTP 부하만 보면 되지만 본 벤치는 DB 적재까지 wall-clock 으로 묶음 |
| ab / wrk | ❌ | 단일 endpoint 부하 측정용. DB 적재 포함 시 부적합 |
| 순수 reactive (Mono/Flux) | ❌ | Loom 으로 동기 블로킹 코드 그대로 두고 concurrency 만 늘리는 게 더 단순. 결과는 동등 ([§5](./05-concurrency.md) 참고) |

**장점**: 운영 코드에 가장 가까운 클라이언트. "벤치는 잘 나오는데 실제 앱에서 안 나옴" 갭이 적음.
**단점**: BenchApp 1대(5 OCPU) 의 출력 한계가 ~30 rps. GPU sweep 의 675 rps 는 클라이언트 측이 잠재적 병목 → [§4.7](./04-scenarios.md) 의 BenchApp profile 로 검증.

### 2.4.6 DB — Oracle 23ai BaseDB 단일 노드, 같은 VCN/서브넷

| 선택 | 이유 |
|---|---|
| **23ai BaseDB 단일 노드, intra-subnet 1521** | (a) Vector type 네이티브 지원. (b) intra-subnet → 네트워크 hop latency 가 결과에 노이즈로 끼지 않음. (c) BaseDB 라 라이선스/패치 부담 최소 |
| ADB-S / ADW | 동등하게 가능. 본 벤치는 BaseDB 1대로 충분 |
| 외부 region DB | 절대 X — 네트워크 latency 가 모든 측정을 망침 |

**장점**: DB 가 결과에 미치는 영향 최소화 — 진짜 측정하고 싶은 임베딩 서빙에 집중.
**단점**: 다중 PDB / RAC / Data Guard 토폴로지의 영향은 측정 안 됨. 그건 별도 벤치 (DB 측 병목 측정) 영역.

## 2.5 이 설계 자체의 장점과 한계

본 벤치 방법론(workload, 측정축, 시나리오 구성) 그 자체의 강·약점.

### 장점

1. **단일 변수 sweep**: 시나리오 A→B (5→10 OCPU vertical), C→D (1→2→4 replica), E→F (2→5 OCPU horizontal) 가 각각 한 축만 바꾸도록 설계됨. 신호 분리가 깨끗.
2. **공식 이미지·공식 모델·관리형 DB** 조합: 누구나 OCI 콘솔과 `podman pull` 만으로 재현 가능. 비표준 빌드 없음.
3. **wall-clock + per-batch latency 동시 측정**: 처리율만 보는 벤치는 batch=128 같은 cheating 셀에서 오해를 만든다. p50/p95/p99 까지 측정해 latency-bound 시나리오와 throughput-bound 시나리오를 구분.
4. **운영 코드에 가까운 클라이언트**: BenchApp 의 JDBC pool / Loom 가상스레드 / WebClient 는 production Java 앱과 같은 코드 패턴 → 결과의 transfer 손실이 적음.
5. **CPU·GPU·PAIS 를 같은 BenchApp 으로 측정**: 클라이언트 한 종류로 세 가지 백엔드를 측정 → 클라이언트 측 노이즈가 비교에서 cancel.
6. **메커니즘 설명까지 진행** ([§6](./06-mechanism.md)): 숫자만 나열한 게 아니라 "왜 sweet spot 이 5 OCPU 인가" 를 DRAM BW + ONNX sync 모델로 설명 → 다른 CPU 세대로 일반화 가능.

### 한계

1. **단일 region, 단일 vendor (OCI AP-Seoul)**: AWS/Azure/GCP 의 같은 OCPU 등가물에서 결과가 그대로 나올지 직접 측정 안 함. 메커니즘 모델 ([§6](./06-mechanism.md)) 로 추정만 가능.
2. **단일 모델 (multilingual-e5-large-instruct)**: 더 가벼운/무거운 모델, 다른 family(BGE, GTE, jina) 는 sweet spot OCPU 가 다를 수 있음. 일반화는 [§6.4](./06-mechanism.md) 결정 규칙.
3. **1000행 데이터셋**: 너무 작아서 long-running steady-state 의 GC·캐시 stabilization 효과를 못 잡음. 10만~100만 행 ETL 의 결과는 약간 다를 수 있음 (대체로 더 좋아짐 — warmup 분산).
4. **2 × 5 OCPU 분리 VM 미측정**: 시나리오 C 와 F 사이 데이터 포인트 한 칸이 비어 있음. [§4.4.1](./04-scenarios.md) 에서 ~11.2 rps 로 보간만 함.
5. **단일 LB topology (nginx loopback / nginx VM)**: OCI Load Balancer 서비스 자체의 hop 비용은 별도 측정 안 함. 운영에서는 OCI LB 가 자연스러우나 본 벤치의 nginx 와 비교 시 hop 차이가 있을 수 있음.
6. **PAIS GPU 빌드 비측정**: Oracle 이 임베딩용 GPU 빌드를 배포 안 함 (2026-05-14 기준 제품 갭). 즉 PAIS↔TEI 의 GPU 비교는 본 벤치 범위 밖.
7. **batch=8 까지만 본 시나리오 다수**: GPU sweep (G) 외에는 batch ≥ 32 의 latency-기반 trade-off 를 깊게 안 봄. 야간 ETL 시나리오는 G 의 batch=128 한 셀로만 다룸.
8. **인증·암호화 미포함**: HTTPS·mTLS·토큰 검증의 오버헤드는 측정 안 함. air-gap 사설 VCN 가정. 인터넷 노출 LB 라면 별도 측정 필요.

위 한계는 모두 *의도된 scope 제약*이지 결함이 아니다 — "OCI 1 region 에서 multilingual-e5-large 를 production-ready 수준으로 자체 호스팅할 때 OCPU 를 어떻게 잡는가" 라는 단일 질문에 집중하기 위한 선택.

## 2.6 전체 아키텍처 다이어그램

벤치 1회 (예: 시나리오 F, 5×5 OCPU 분리 VM) 의 요청 흐름:

```
                  ┌────────────────────────────────────────────────────────┐
                  │  OCI AP-Seoul, single VCN, single private subnet       │
                  │                                                        │
   사용자 ─SSH→  │   ┌──────────────────────┐                              │
   (jump host)    │   │ origin VM (5 OCPU)   │                              │
                  │   │  ─ JDK 21 (Loom on)  │                              │
                  │   │  ─ Spring Boot 3.3   │                              │
                  │   │  ─ WebClient (HTTP)  │                              │
                  │   │  ─ UCP (JDBC pool)   │                              │
                  │   │  ─ BenchApp .jar     │                              │
                  │   │  ─ nginx LB :8081 ───┼──┐                           │
                  │   └──────┬───────────────┘  │ HTTP keepalive            │
                  │          │ JDBC TLS         │ (upstream 5 backend)      │
                  │          │ :1521            ▼                           │
                  │   ┌──────▼───────────┐  ┌──────────────────────────┐    │
                  │   │ Oracle 23ai DB   │  │ tei-1 .. tei-5            │   │
                  │   │  (BaseDB 1 node) │  │  ─ podman (rootful)       │   │
                  │   │  ─ VECTOR(1024)  │  │  ─ ghcr.io/huggingface/   │   │
                  │   │  ─ knowledge_base│  │      text-embeddings-inf  │   │
                  │   │     1000 rows    │  │      ence:cpu-1.7         │   │
                  │   └──────────────────┘  │  ─ Rust + ONNX Runtime    │    │
                  │                          │  ─ multilingual-e5-large │    │
                  │                          │    -instruct (FP32)      │    │
                  │                          │  ─ HF model cache mount  │    │
                  │                          │     /home/opc/hf-cache   │    │
                  │                          │  ─ each: 5 OCPU = 10 vCPU│   │
                  │                          │  ─ RAYON_NUM_THREADS=10  │    │
                  │                          └──────────────────────────┘    │
                  └────────────────────────────────────────────────────────┘

흐름:  BenchApp → UCP → DB (SELECT 1000 rows)
       BenchApp → WebClient → nginx :8081 → TEI :8080 (HTTP /embed, batch=8)
       BenchApp → UCP → DB (UPDATE emb_e5 = vector)
       wall-clock = SELECT 시작 ~ 1000번째 UPDATE 끝
```

시나리오에 따라 변경되는 부분만 다름:
- A/B: TEI 1개 in-place, nginx 없음
- C/D: TEI 2~4개 가 같은 VM, nginx loopback
- E/F: TEI 가 별도 VM 5대, nginx 가 origin VM 에 있음
- G: TEI 1개가 GPU VM (A10), nginx 없음
- PAIS: TEI 자리에 Oracle PAIS Container — endpoint 가 `/v1/embeddings` (OpenAI 호환)

## 2.7 요소 기술 — 무엇이, 왜 거기에

각 컴포넌트의 역할·버전·이걸 고른 1줄 이유. 자세한 trade-off 는 §2.4 / §11 / §5 참고.

| 계층 | 요소 기술 | 버전 / shape | 역할 | 왜 이걸 |
|---|---|---|---|---|
| 컴퓨트 (CPU) | OCI VM.Standard.E5.Flex | AMD EPYC Genoa, 2.3 GHz, DDR5-4800 | 추론·클라이언트·LB 호스팅 | OCI AP-Seoul 최신 세대. OCPU in-place resize → vertical sweep |
| 컴퓨트 (GPU) | OCI VM.GPU.A10.1 | NVIDIA A10 24GB GDDR6, OL 8.10 GPU image | 시나리오 G 단일 노드 | OCI 에서 가장 부담 적은 GPU. quota 만 통과되면 즉시 launch |
| OS | Oracle Linux 9 (CPU) / 8.10 (GPU) | OCI 공식 image | 기반 OS | OCI 와의 통합성, ksplice, 패치 안정 |
| 컨테이너 런타임 | podman (rootful) | 5.x | TEI/PAIS 컨테이너 실행 | OL9 기본. K8s 없이 단순. cpuset 위임 이슈 회피 |
| GPU 통합 | nvidia-container-toolkit + CDI | OL 8.10 GPU image 사전 설치 | GPU 컨테이너 device 전달 | `--device nvidia.com/gpu=all` 한 줄로 GPU 접근 |
| 추론 서버 (CPU) | HF Text Embeddings Inference (TEI) | `ghcr.io/.../text-embeddings-inference:cpu-1.7` | 임베딩 endpoint (/embed) | Rust + ONNX Runtime. 공식 이미지. 서버측 dynamic batching |
| 추론 서버 (GPU) | HF TEI Ampere build | `:86-1.7` | 같은 endpoint, GPU 가속 | A10 = compute capability 8.6 매칭. CUDA + FP16 자동 |
| 추론 서버 (Oracle) | Private AI Services Container | `container-registry.oracle.com/database/private-ai:<tag>` | OpenAI 호환 `/v1/embeddings` | EULA 통과 air-gap 환경. Oracle 공식 지원 채널. 자세한 비교는 [§11](./10-pais.md) |
| ML 모델 | `intfloat/multilingual-e5-large-instruct` | 1024-dim, FP32 ONNX | 한국어 retrieval embedding | 한국어 production-ready 품질. 23ai `VECTOR(1024)` 와 매칭. instruct prompt prefix |
| 임베딩 차원 | 1024 | (모델 정의) | DB 컬럼 `VECTOR(1024)` | e5-large 표준 출력 차원 |
| 모델 캐시 | `/home/opc/hf-cache` 호스트 mount | (디스크) | 컨테이너 재시작 시 다운로드 회피 | TEI `-v /home/opc/hf-cache:/data:Z` 마운트. cold start 60s → 5s |
| 병렬화 (TEI 내부) | `RAYON_NUM_THREADS` + `OMP_NUM_THREADS` + `--tokenization-workers` | OCPU 마다 = vCPU 수 | ONNX Runtime / tokenizer 스레드 풀 | vCPU 수와 정확히 일치시켜 oversubscription 회피 |
| LB | nginx | OL9 패키지 (1.x) | TEI 인스턴스 round-robin + keepalive | 시나리오 C/D/F 에서 클라이언트가 단일 URL 사용. proxy_http_version 1.1 + Connection "" 로 backend keepalive |
| 클라이언트 JVM | OpenJDK 21 | `--enable-preview` 로 가상스레드 켬 | BenchApp 실행 | Loom 가상스레드. 1만 동시 호출도 thread pool 튜닝 불필요 |
| 클라이언트 프레임워크 | Spring Boot | 3.3.4 | DI, 환경변수 로딩, CLI runner | 운영 Java 앱과 동일 패턴 |
| HTTP 클라이언트 | Spring WebClient (Netty) | 3.3.4 동봉 | TEI/PAIS POST 호출 | reactive but Loom 가상스레드 안에서 동기 `.block()` 으로 호출 |
| 동시성 모델 | Project Loom (Virtual Threads) | JDK 21 | `--concurrency=N` 만큼 가상스레드 동시 호출 | 동기 블로킹 코드 그대로 두고 N 만 늘림. [§5](./05-concurrency.md) |
| JDBC | ojdbc11 | 23ai 호환 | DB 연결 | 23ai 의 VECTOR 타입 바인딩 지원 |
| Connection pool | Oracle UCP (`PoolDataSource`) | ojdbc11 동봉 | JDBC pool min/max | min=4 / max=64. JDBC round-trip 안정화 |
| 데이터베이스 | Oracle Database 23ai BaseDB | 단일 노드 PDB | 1000행 SELECT + UPDATE | `VECTOR` 타입 네이티브. intra-subnet 1521 |
| Vector 타입 | `VECTOR(1024, FLOAT32)` | 23ai | 임베딩 컬럼 `emb_e5` | DB 측에서 cosine/inner-product 인덱싱 가능 (본 벤치는 적재만) |
| 벤치 데이터셋 | `knowledge_base` 테이블 | 1000 rows, `title \|\| '. ' \|\| content` ≈ 150 tok 평균 | 측정 입력 | 한국어 RAG 운영 데이터의 typical 길이대 |
| 네트워크 | OCI VCN + private subnet | intra-subnet 1521/8080/8081 | 모든 노드 동일 subnet | 네트워크 hop noise 최소화. public IP 는 SSH 만 |
| OS-level monitoring | `top`, `vmstat`, `mpstat` | OL9 패키지 | TEI CPU%, user_load 측정 | 시나리오 B/C 의 cpuset 검증에 사용 |
| 측정 산출 | wall-clock (ms), rps, per-batch p50/p95/p99 | BenchApp 자체 측정 | 결과 표의 모든 셀 | 처리율만 보면 batch=128 cheat 셀에 속음 — latency 동시 측정 필수 |

> 모든 컴포넌트는 OCI 콘솔 또는 공식 패키지 리포에서 그대로 받을 수 있는 것만 사용 — 비표준 빌드/패치 없음. 그래서 본 벤치 결과는 "내 환경에서 재현 가능한 결과" 의 lower bound 로 봐도 됨.

---

[← 이전: §1 배경](./01-background.md) · [TOC](./README.md) · [다음: §3 결과 한눈에 →](./03-results-overview.md)
