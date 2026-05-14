# CPU 임베딩 파이프라인 성능 가이드 — 무엇이 처리율을 결정하는가

> **이 문서가 누구에게 도움이 되나**
>
> - 자체 호스팅으로 임베딩 서버를 운영하려고 검토 중인 분
> - GPU 없이 CPU만으로 1만~100만 행 임베딩을 처리해야 하는 분
> - "VM을 더 키우면 빨라지겠지"라고 막연히 생각하던 분
> - "컨테이너 = 자원 격리"라고 알고 있던 분 (스포일러: 절반만 맞음)
> - DB에서 임베딩을 자동 적재하는 패턴을 찾고 있는 분
>
> **실측일**: 2026-05-08 ~ 09 / **장비**: OCI VM.Standard.E5.Flex (AMD EPYC 9J14 Genoa)

---

## 먼저 알아둘 용어 (자주 등장)

이 문서에서 반복적으로 쓰는 약어들을 간단히 정리한다. 자세한 설명은 부록 A.

- **TEI** = **T**ext **E**mbeddings **I**nference. HuggingFace가 만든 *오픈소스 임베딩 추론 서버*. Rust + ONNX Runtime으로 구현되어 있고, podman/docker 한 줄로 띄워서 HTTP `POST /embed` 엔드포인트로 임베딩을 받는다. NVIDIA Triton의 임베딩 전용 경량 버전이라고 생각하면 비슷하다. 이 문서의 모든 측정은 자체 호스팅 TEI 컨테이너에 대한 것.
- **OCPU** = OCI에서 부여하는 *물리 코어 단위*. 1 OCPU = 2 vCPU(SMT/하이퍼스레드 페어). "10 OCPU" = "20 vCPU".
- **VCN** = Virtual Cloud Network. OCI의 사설 네트워크.
- **LB** = Load Balancer. 이 문서에서는 nginx로 직접 띄운 것.
- **rps** = requests per second. 처리율 단위. 이 문서에서는 "초당 처리한 행 수"와 같은 뜻으로 쓴다.
- **p50/p90/p99** = 응답 시간 분포의 중앙값/상위 10%/상위 1% 지점.
- **cpuset** = 컨테이너가 사용할 수 있는 코어 번호를 강제로 제한하는 cgroup 기능 (`--cpuset-cpus 0-9`).
- **A10 / Tensor Core / FP16 / HBM** = §4.7, §6.5 의 GPU 시나리오에서 등장. NVIDIA A10 = Ampere 8.6 세대 GPU(24GB), Tensor Core = 행렬 곱 전용 회로, FP16 = 16비트 부동소수점(메모리 절반·계산 빠름), GDDR6 = A10 의 비디오 메모리(600 GB/s 대역폭).
- **dynamic batching** = 추론 서버가 동시에 들어온 요청을 자동으로 묶어 한 번의 GPU forward 에 보내는 기법. 클라이언트가 batch=1 로 보내도 서버 안에서 batch=32 처럼 처리됨.
- **CDI** = Container Device Interface. NVIDIA GPU 를 podman/docker 컨테이너에 노출하는 표준. `nvidia-ctk cdi generate` 한 줄로 spec 생성.
- **RAG** = Retrieval-Augmented Generation (검색 증강 생성). 사용자 질문 → 임베딩 → 벡터 DB 검색 → LLM 에 컨텍스트로 넣기 → 답변. 임베딩이 (1)·(2) 단계의 핵심 부품. 자세한 정의 부록 A-10.
- **on-prem / air-gap** = on-prem = 클라우드 아닌 자체 데이터센터. air-gap = 인터넷과 *물리적으로* 끊긴 망 (정부·금융·국방 등). air-gap 에서는 외부 모델 download 불가 → §11 PAIS 의 주요 차별점. 부록 A-10.

---

## 0. 5분 요약 (결론 먼저)

transformer 임베딩 파이프라인의 처리율을 결정하는 건 **메모리 대역폭(memory bandwidth)**. 코어 수도 동시성도 아니다. CPU 7가지 + GPU 1가지 시나리오를 직접 측정한 결과 다음 다섯 가지가 명확하게 드러났다.

1. **CPU: VM을 두 배(5→10 OCPU)로 키워도 처리율은 1.43배밖에 안 늘어난다.** rps/vCPU가 0.56 → 0.40으로 *오히려 떨어짐*. 가장 비효율.
2. **같은 10 OCPU 박스에서 TEI를 둘로 쪼개면 +33%.** 비용은 그대로인데 8.0 → 10.7 rps. 그러나 4개로 더 쪼개도 +4%. 박스 안 쪼개기는 2가 sweet spot.
3. **VM을 분리하면 거의 선형 scale.** 5 × 5 OCPU = 28.8 rps (단일 5.6 rps의 5.14배). CPU 클러스터의 정점.
4. **컨테이너는 CPU 시간만 격리할 뿐 메모리 대역폭은 격리하지 않는다.** 이게 1·2번 결과를 모두 설명한다. 그리고 여기서 "메모리"는 **대역폭(GB/s)** 이지 **용량(GB)** 이 아니다 — RAM 을 더 줘도 처리율은 안 오른다 (§6.3 참고).
5. **GPU A10 1대가 모든 CPU 구성을 압도한다.** 675 rps, p50 50ms, $2/h. CPU 5대 클러스터(28.8 rps, $0.65/h) 대비 **23× 처리율 + 7.7× rps/$ 효율**.
6. **Oracle PAIS 컨테이너에서도 같은 형태가 재현된다 (2026-05-14 실측, §11.4).** 5 OCPU 단일 PAIS multilingual-e5-large = **7.5 rps** — TEI의 5.6 rps에서 saturation 패턴은 완전히 동일하고 절대치만 ~30% 우위. 본 리포트의 메커니즘 결론(메모리 대역폭, 세 knob, sweet spot)이 Oracle 패키징에서도 그대로 성립한다는 1차 증거.

> **VM 사이즈 결정 규칙 (요약, §6.4 에서 상세):** 세 자원이 OCPU 와 다른 비율로 움직인다 — vCPU 는 선형, **메모리 대역폭은 sublinear** (5→10 OCPU 는 BW +50% 뿐), **ONNX 내부 sync overhead 는 superlinear**. Sweet spot = 둘 다 위반되기 직전 사이즈. 다른 (모델, CPU, runtime) 조합에선 3개 사이즈를 벤치해서 **rps/vCPU 가 꺾이기 직전**을 sweet spot 으로 잡으면 식 없이도 답이 나온다.

| 비용 budget | 구성 | best rps | per-batch p50 | rps/$/h |
|---|---|---:|---:|---:|
| $0.13/h | 5 OCPU 1 TEI (A) | 5.6 | ~6s | 43 |
| $0.26/h | 10 OCPU 1 TEI (B, *vertical*) | 8.0 | 6.3s | 31 |
| $0.26/h | 10 OCPU 2 cpuset (C) | 10.7 | 6.3s | 41 |
| **$0.65/h** | **5 × 5 OCPU 분리 VM (F)** | **28.8** | **2.5s** | **44** |
| **$2.0/h** | **GPU A10 1대 (G)** | **675** | **50ms** | **337** ← 압도 |

운영 권고:
- **트래픽 적음/배치만**: CPU 5×5 OCPU + LB. (시나리오 F, $0.65/h)
- **상시 RAG, latency 중요, 트래픽 보통 이상**: GPU A10 1~2대. (시나리오 G)
- **단발성 ETL**: A10 잠깐 띄워서 처리하고 즉시 terminate. 1M 행 = $2.

CPU 만 본 부분(§4.1~4.6, §6.1~6.4)은 §3 표·§7 의사결정 트리·§8 비용표를 보면 빠르게 이해 가능. GPU 이야기는 §4.7, §6.5, §8 에 정리. **본 리포트의 결론을 Oracle Private AI Services Container 로 검증·확장하는 후속 벤치 계획은 §11 참고.**

---

## 1. 왜 이 문제가 까다로운가 (배경)

### 1.1 임베딩이라는 작업이 무엇인가

"이 문장의 의미를 1024개의 숫자로 바꿔라" 가 임베딩이다. 의미가 비슷한 두 문장은 1024차원 공간에서 가까이 있고, 다른 두 문장은 멀리 있다. RAG, 의미 검색, 추천 등 모든 LLM 응용의 첫 단계.

이 변환은 **transformer 신경망**으로 한다. 우리가 쓰는 `multilingual-e5-large-instruct`는

- 약 5.6억 개의 학습된 파라미터(가중치)를 가지고 있고
- 가중치 자체로만 **2.2 GB** 의 메모리를 차지한다 (FP32 기준)
- 입력 텍스트 한 건 처리할 때마다 **이 2.2 GB를 한 번 훑어서 곱셈·덧셈** 한다

### 1.2 CPU 임베딩의 본질

GPU에서는 이 작업이 빠르다. GPU의 메모리(HBM)는 800 GB/s 같은 광대역 메모리다. CPU의 메모리(DDR5)는 그보다 한참 느린 100~200 GB/s 정도. 따라서 CPU에서 transformer를 돌리면 **계산이 느린 게 아니라 가중치를 읽어오는 게 느려서** 막힌다. 이걸 *memory-bound* 라고 부른다.

이게 핵심이다. 코어 수가 아니라 메모리 대역폭이 성능을 결정한다는 사실이 이 문서 전체의 출발점.

### 1.3 그런데 왜 자체 호스팅을 고려하나

- **API 호출 단가가 부담**: OCI Generative AI cohere.embed-v4는 호출당 과금. 100만 건 일괄 적재하면 누적 비용이 빠르게 올라감.
- **데이터를 외부로 보내고 싶지 않음**: 컴플라이언스, 사내 정책.
- **응답 시간을 통제하고 싶음**: SaaS API는 가끔 갑자기 느려진다.

대안이 **자체 호스팅 TEI** (Text Embeddings Inference)이다. HuggingFace에서 공개한 오픈소스 임베딩 추론 서버로,

- **Rust + ONNX Runtime** 으로 구현되어 있어 같은 모델을 Python으로 돌릴 때보다 훨씬 빠르고 메모리 효율적
- `intfloat/multilingual-e5-large-instruct` 같은 모델 ID만 주면 자동으로 HuggingFace에서 가중치를 받아 바로 서비스
- HTTP API: `POST /embed`에 `{"inputs": ["text1", "text2", ...]}` 보내면 1024차원 벡터들이 JSON으로 돌아옴
- `podman run -d --name tei -p 8080:8080 -v cache:/data ghcr.io/huggingface/text-embeddings-inference:cpu-1.7 --model-id ...` 한 줄로 띄움
- BERT/RoBERTa/E5/GTE/Jina 등 대부분의 인코더 임베딩 모델 지원
- GPU 빌드(`:latest`)와 CPU 빌드(`:cpu-*`)가 분리됨. 이 문서는 모두 CPU 빌드

쉽게 말하면 **"임베딩 모델을 띄우는 가장 표준적인 컨테이너"** 이고, 이 문서의 모든 측정은 이 TEI를 어떻게 배치하느냐(VM 1대? N대? 컨테이너 1개? 여러 개?)에 대한 것이다.

문제는 **CPU에서 TEI를 어떻게 잘 띄우느냐**가 직관과 어긋난다는 것. 그걸 측정한 결과가 이 문서다.

---

## 2. 실험 설계

### 2.1 무엇을 변화시켰나

- **VM 사이즈**: 5 OCPU(10 vCPU) → 10 OCPU(20 vCPU) — *vertical scale*
- **TEI 인스턴스 수**: 1개 / 2개 / 4개 (cpuset으로 코어 분할)
- **VM 개수**: 1대 vs 2대 vs 5대 (외부 nginx LB) — *horizontal scale*
- **클라이언트 동시성**: Spring Boot + Project Loom 가상 스레드 1~50개
- **배치 크기**: 1 vs 8

### 2.2 무엇을 측정했나

- **wall-clock 처리율 (rps)**: 1000행 한 번에 적재할 때 초당 몇 행
- **per-batch latency**: HTTP 요청 한 건당 min/p50/p90/p95/p99/max (ms)
- **CPU 사용률**: TEI 컨테이너가 실제로 코어를 얼마나 쓰는지

### 2.3 환경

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

---

## 3. 결과 한눈에

세 단계로 측정 — 단일 VM 안에서 vertical → 단일 VM 안에서 분할(cpuset) → VM 자체를 분리(scale-out).

| # | 시나리오 | VM | 추론 인스턴스 | best rps | rps/vCPU | per-batch p50 |
|---|---|---|---|---:|---:|---:|
| A | 단일 박스 baseline | 5 OCPU(10 vCPU) CPU | 1 TEI | 5.6 | 0.56 | ~6s |
| B | Vertical scale | 10 OCPU(20 vCPU) CPU | 1 TEI | 8.0 | 0.40 | 6.3s |
| C | In-box 분할 (2배) | 10 OCPU(20 vCPU) CPU | 2 TEI cpuset | 10.7 | 0.54 | 6.3s |
| D | In-box 분할 (4배) | 10 OCPU(20 vCPU) CPU | 4 TEI cpuset | 11.1 | 0.56 | 6.3s |
| E | 박스 분리 (소형) | 5 × 2 OCPU(4 vCPU) CPU | 5 TEI 분리 VM | 11.6 | 0.58 | 18s |
| F | 박스 분리 (적정) | 5 × 5 OCPU(10 vCPU) CPU | 5 TEI 분리 VM | 28.8 | 0.58 | 2.5s |
| **G** | **GPU 단일 인스턴스** | **VM.GPU.A10.1 (1× A10 24GB)** | **1 TEI(GPU)** | **675** | — | **50ms** |

핵심 관찰 5개:

1. **B vs A**: VM을 두 배로 키웠는데 처리율은 1.43배. *vertical scale은 손해*.
2. **C vs B**: 같은 박스에서 둘로 쪼개면 +33%. ONNX 내부 락 경합이 풀려서.
3. **D vs C**: 더 잘게 쪼개도 +4%만. 박스 BW 천장 때문.
4. **F vs C**: 박스를 분리하면 같은 vCPU 단위 효율(0.58 rps/vCPU)이 그대로 유지되며 곱하기로 늘어남. 이게 진짜 horizontal scale.
5. **G vs F**: GPU 1대(A10) 가 5×5 OCPU CPU 클러스터 대비 **약 23배 처리율**. 비용 곡선까지 합치면 **rps/$ 도 GPU 가 ~2배 우위** (자세한 건 §8).

---

## 4. 시나리오별 상세

### 4.1 시나리오 A: 5 OCPU 단일 TEI — baseline

| concurrency | batch | wall (ms) | rps | verify |
|---:|---:|---:|---:|---:|
| 1  | 1 | 192,813 | 5.2 | 1000 |
| 10 | 1 | 185,291 | 5.4 | 1000 |
| 10 | 8 | 191,122 | 5.2 | 1000 |
| 20 | 8 | 179,835 | **5.6** | 1000 |
| 50 | 8 | 156,870 | 6.4 | **632** ← 일부 silent fail |

**`top` 측정**: 동시 요청 1개일 때도 TEI 프로세스 CPU = 933% (=9.3 vCPU 사용 중). 즉 코어가 이미 꽉 차 있어서 클라이언트 동시성을 1→20으로 늘려봐야 서버에는 빈 코어가 없다 — 이게 c=20에서 1.08배만 향상된 이유.

**c=50의 함정**: 50 가상 스레드 × batch 8 = in-flight 400 텍스트. TEI 큐가 포화되어 일부 요청이 클라이언트 60초 timeout에 걸려 실패. `embedAndStore`가 예외를 stderr 한 줄로 swallow해서 **368행 누락**. "DONE: 1000 rows" 라인은 입력 길이일 뿐, 진짜 성공 카운트는 verify 라인에서 확인해야 한다. 운영에서 batch 처리 직접 짤 때 흔히 빠지는 함정.

### 4.2 시나리오 B: 10 OCPU 단일 TEI — vertical scale의 함정

VM을 5 → 10 OCPU로 in-place 리사이즈 (`oci compute instance update --shape-config`, 자동 stop+resize+start ~1분).

| concurrency | batch | wall (ms) | rps |
|---:|---:|---:|---:|
| 1  | 1 | 147,776 | 6.8 |
| 10 | 1 | 127,733 | 7.8 |
| 10 | 8 | 125,088 | **8.0** |
| 20 | 8 | 124,867 | 8.0 |

**`top` 측정** (c=20 b=8 동안 8회 샘플):

```
sample 1: TEI cpu=1775%  user_load=98.5%
sample 2: TEI cpu=2000%  user_load=98.9%   ← 20 vCPU 100% 사용
sample 3: TEI cpu=1900%  user_load=98.8%
...
평균:    ~1933% / 2000%   (≒ 96.6% 풀가동)
```

코어는 다 쓰고 있다. 그런데도 5 OCPU 대비 1.43배밖에 안 빨라진 이유는 §7.1에서 자세히 — 결론만 말하면 **메모리 버스 대역폭**이 코어 수에 비례하지 않기 때문.

이 결과는 우연이 아니라 transformer CPU inference의 일반 특성이다. HuggingFace 자체 벤치마크도 코어 더블링 시 1.4~1.6배 정도 나오는 게 일반적.

### 4.3 시나리오 C: 같은 10 OCPU 박스에 2 TEI replica + nginx LB ← **첫 번째 win**

같은 10 OCPU VM에서 TEI를 두 개로 쪼개되 cpuset으로 코어 도메인을 분할.

```bash
# tei-a: vCPU 0-9에 핀
sudo podman run -d --name tei-a --cpuset-cpus 0-9 -p 8082:8080 \
  -v /home/opc/hf-cache:/data:Z \
  -e RAYON_NUM_THREADS=10 -e OMP_NUM_THREADS=10 \
  ghcr.io/huggingface/text-embeddings-inference:cpu-1.7 \
  --model-id intfloat/multilingual-e5-large-instruct --port 8080 --tokenization-workers 10

# tei-b: vCPU 10-19에 핀
sudo podman run -d --name tei-b --cpuset-cpus 10-19 -p 8083:8080 \
  ... 동일 ...
```

> **주의**: rootless podman은 `cpuset` cgroup controller가 user slice에 위임되지 않아 `--cpuset-cpus`가 동작하지 않음. **rootful(`sudo podman`) 필수**, 또는 systemd user slice에 cpuset 위임 설정 필요.

nginx 설정 (`/tmp/nginx.conf`):

```nginx
events { worker_connections 4096; }
http {
  upstream tei {
    server 127.0.0.1:8082;
    server 127.0.0.1:8083;
    keepalive 64;
  }
  server {
    listen 8081;
    location / {
      proxy_pass http://tei;
      proxy_http_version 1.1;
      proxy_set_header Connection "";
    }
  }
}
```

벤치 클라이언트는 **그대로** `http://localhost:8081`을 호출 (코드 변경 없음).

| concurrency | batch | wall (ms) | rps | vs B |
|---:|---:|---:|---:|---:|
| 2  | 1 | 102,005 | 9.8  | +44% |
| 10 | 1 | 96,257  | 10.4 | +33% |
| 10 | 8 | 93,624  | **10.7** | +34% |
| 20 | 8 | 95,385  | 10.5 | +31% |

**왜 같은 박스에서 쪼개기가 효과가 있나?**

ONNX Runtime은 단일 인스턴스 안에서 코어 수가 늘면 *내부 동기화/스케줄링* 오버헤드 때문에 sublinear scaling을 보인다(시나리오 B 결과). 인스턴스를 둘로 쪼개면 각 ONNX 런타임이 자기만의 10 코어 도메인 안에서 병렬화하면 되므로, 인스턴스 *내부*의 lock 경합이 사라진다. cpuset 핀으로 NUMA/캐시 affinity까지 깔끔히 갈라주면 두 인스턴스 사이 메모리 대역폭 경쟁도 어느 정도 분리된다.

같은 비용으로 **+33% 처리율** = 운영에서 거의 항상 채택해야 할 패턴.

### 4.4 시나리오 D: 같은 박스에서 4 TEI replica — 더 쪼개면?

"2가 33% 도움이면 4는 더?"라는 자연스러운 질문에 대한 실측. 같은 10 OCPU 박스를 4개의 cpuset 도메인(0-4 / 5-9 / 10-14 / 15-19)으로 갈라 각각 TEI 인스턴스를 띄우고 nginx upstream에 4개 모두 등록.

| concurrency | batch | wall (ms) | rps | vs C |
|---:|---:|---:|---:|---:|
| 10 | 8 | 45,097 | **11.1** | +4% |
| 20 | 8 | 45,750 | 10.9 | +2% |

per-batch latency 분포는 C와 거의 동일.

**해석**: 메모리 대역폭은 박스 단위로 공유되는 자원이므로 박스 안에서 더 잘게 쪼개도 한계가 있다. 5 vCPU짜리 transformer 인스턴스가 4개 동시에 forward pass를 돌리면, L3·DRAM 채널을 경쟁적으로 두드린다 — 결국 박스 전체로 보면 BW 천장이 똑같다. 그래서 2 → 4 replica는 +4%에 그친다.

> **같은 박스 내 replica sweet spot은 2.** 더 늘리려면 박스를 추가해야 한다.

### 4.4.1 짚고 가기: 시나리오 C vs 2 × 5 OCPU 분리 VM (보간 비교, 미측정)

자주 나오는 질문: "같은 비용으로 10 OCPU 박스에 컨테이너 2개(시나리오 C) vs 5 OCPU 박스 2대 — 어느 쪽이 낫나?"

**측정 주의**: 2 × 5 OCPU 분리 VM 구성은 직접 벤치하지 않았다. 아래 ~11.2 rps 는 시나리오 A(단일 5 OCPU = 5.6 rps) × 2 의 **보간치**. 시나리오 F 에서 5 VM 분리 시 per-VM 효율이 103% 로 측정됐기 때문에 2 VM 구간도 거의 선형으로 본다.

| 항목 | C: 10 OCPU 박스, 2 TEI × cpuset (측정) | 2 × 5 OCPU 분리 VM (보간) |
|---|---:|---:|
| 처리율 | **10.7 rps** | **~11.2 rps** |
| per-batch p50 | 6.3 s | ~6 s (A 와 동등, 큐가 더 짧음) |
| 비용 | $0.26/h (1× 10 OCPU) | $0.26/h (2× 5 OCPU) |
| rps / vCPU | 0.54 | 0.56 |
| 장애 도메인 | 1 VM 죽으면 **0 rps** (SPOF) | 1 VM 죽으면 **5.6 rps** (50% degraded) |
| LB | nginx loopback (~0.1 ms) | OCI LB 또는 별도 nginx VM (~0.3–0.5 ms hop) |
| 메모리 대역폭 | DDR5 ~120 GB/s 를 둘이 공유 | VM 별 ~80 GB/s 독립 (NUMA slice) |
| L3 캐시 | 박스 1개, cpuset 으로 분할되나 공유 | VM 별 완전 분리 |
| 프로비저닝 | shape resize 1회, podman+cpuset | VM 2대 launch, 모델 캐시 2회 다운로드 |
| 운영 부담 | 1 instance 패치/모니터링 | 2 instance |

**결론**:
- **처리율은 사실상 무승부** (10.7 vs ~11.2, 노이즈 범위).
- **HA 가 필요하다면 2 × 5 OCPU 분리 VM** — 비용 동일, SPOF 없음, 향후 시나리오 F(5×5) 로 가는 배치 패턴을 이미 갖춤.
- **단일 테넌트 + 운영 단순성 우선이라면 C** — 패치할 박스가 하나.
- 미래에 트래픽이 늘 가능성이 있으면 분리 VM 패턴을 미리 채택해두는 게 유리. C 에서 F 로 가려면 아키텍처를 갈아엎어야 하지만, 2 VM 에서 5 VM 으로 가는 건 VM 만 추가하면 끝.

이 데이터 포인트를 실제로 측정한다면:
1. F 의 선형성이 2 VM 구간에서도 성립하는지 검증.
2. nginx loopback vs OCI LB 의 실제 hop 비용을 분리해서 측정 (현재 유일하게 추정치).

### 4.5 시나리오 E: 5 × 2 OCPU 분리 VM — 흥미로운 중간 결과

박스를 분리해보자. 처음에는 작은 VM 5대(2 OCPU = 4 vCPU 각각)로.

5대 모두 같은 VCN/서브넷, 모두 단일 TEI 컨테이너 실행, nginx LB는 기존 박스에서 5개 backend로 돌림.

```bash
# 각 VM에서
sudo podman run -d --name tei -p 8080:8080 \
  -v /home/opc/hf-cache:/data:Z \
  -e RAYON_NUM_THREADS=4 -e OMP_NUM_THREADS=4 \
  ghcr.io/huggingface/text-embeddings-inference:cpu-1.7 \
  --model-id intfloat/multilingual-e5-large-instruct \
  --port 8080 --tokenization-workers 4
```

| concurrency | batch | rps | per-batch p50 |
|---:|---:|---:|---:|
| 10 | 8 | 10.0 | 6.7s |
| 20 | 8 | 11.4 | 13.3s |
| **30** | 8 | **11.6** ← 피크 | 18.2s |
| 50 | 8 | 11.4 | 24.7s |

같은 비용($0.26/h)에서 시나리오 C/D와 거의 같은 11 rps. 같은 처리율.

**다른 점은 latency**: per-batch p50 = 18s vs C의 6.3s. 동일 처리율인데 응답이 3배 느리다. **처리율은 같아도, 너무 작은 VM에 쪼개면 응답 시간이 나빠진다.**

이유: 2 OCPU = 4 vCPU짜리 VM 한 대가 처리하는 throughput이 ~2.2 rps밖에 안 나온다. 같은 분량의 일을 처리하려면 5대가 동시에 일을 해야 하고, 각 요청이 한 VM에서 끝나는 데 오래 걸린다.

**선형 scaling은 됐다**: 1대당 2.2 rps × 5대 = 11 rps (실측 11.6). 깨끗한 horizontal scale이지만 1대당 능력이 너무 작아서 의미가 적다.

### 4.6 시나리오 F: 5 × 5 OCPU 분리 VM — clean linear scale ← **진짜 win**

VM 5대를 그대로 두고 OCPU만 2 → 5로 in-place resize (`oci compute instance update`, stop+resize+start 자동 ~1분). 모델 캐시는 부트볼륨에 남아있어 TEI 재기동은 ~60초.

각 VM에서 RAYON_NUM_THREADS=10으로 TEI 재시작 (5 OCPU = 10 vCPU).

| concurrency | batch | wall (ms) | rps | per-batch p50 |
|---:|---:|---:|---:|---:|
| 10 | 8 | 23,022 | 21.7 | 2.5s |
| **20** | 8 | 17,347 | **28.8** ← 피크 | 4.9s |
| 50 | 8 | 18,008 | 27.8 (큐 포화) | 10.5s |

**완벽에 가까운 선형 scaling**:

- 단일 5 OCPU 1 TEI (시나리오 A) = 5.6 rps
- 5 × 5 OCPU 분리 VM = 28.8 rps
- **5.14× / 5 VMs = 103% per-VM efficiency** ← 손실 없음

비용은 $0.65/h, 처리율 28.8 rps → **0.58 rps/vCPU**. 시나리오 E와 같은 per-vCPU 효율. 박스를 분리하면 vCPU당 효율이 그대로 유지된다는 가장 강한 증거.

**처리율과 latency가 모두 좋아졌다.** p50/batch = 2.5s. 단일 박스 6.3s의 절반 이하. 이유: 각 TEI가 받는 in-flight 요청 수가 줄어서 큐가 짧음.

> **핵심**: VM 한 대당 sweet spot OCPU(여기서는 5)를 잡고, 그 단위를 N개 띄우면 cost와 throughput이 같이 N배가 된다. Latency는 오히려 좋아진다. 이게 CPU 임베딩에서 운영해야 할 패턴.

### 4.7 시나리오 G: GPU A10 단일 인스턴스 ← **압도적 win, 다만…**

CPU 5대 클러스터(F)와 같은 워크로드를 단 한 장의 GPU로 처리해보면 어떻게 되는가. **VM.GPU.A10.1** (NVIDIA A10 24GB) 1대 띄워 동일한 1000행 임베딩을 batch 4종 × concurrency 4종 = 16조합 sweep.

#### 셋업
- shape `VM.GPU.A10.1` (15 OCPU + A10 24GB GDDR6, ~$2/h)
- OL 8.10 GPU 이미지 (드라이버 590.48 사전 설치)
- TEI 이미지: `ghcr.io/huggingface/text-embeddings-inference:86-1.7` (Ampere 8.6 빌드, CUDA + Tensor Core 사용)
- 모델: 동일한 `intfloat/multilingual-e5-large-instruct`. **GPU 빌드는 자동으로 FP16** (CPU는 FP32).
- 클라이언트(BenchApp) 는 동일한 origin VM (5 OCPU) 에서 Loom + WebClient.

#### 16조합 결과 (rps)

| batch \ concurrency | c=1 | c=5 | c=20 | c=50 |
|---|---:|---:|---:|---:|
| **batch=1** | 131 | 351 | 542 | 617 |
| **batch=8** | 330 | 573 | 574 | **675** ← peak |
| **batch=32** | 454 | 615 | 540 | 662 |
| **batch=128** | 499 | 595 | 657 | 664 |

#### latency 분포 (대표 셀)

| 셀 | 처리율 | embed p50 | embed p95 | total p50 | 메모 |
|---|---:|---:|---:|---:|---|
| batch=1, c=1 | 131 rps | 4 ms | 7 ms | 6 ms | **최저 latency**. 실시간 single-row 호출 |
| batch=1, c=5 | 351 rps | 9 ms | 12 ms | 12 ms | 5x in-flight 만으로 2.7x rps |
| batch=8, c=5 | 573 rps | 42 ms | 47 ms | 50 ms | **balanced sweet spot** — 큐 짧고 처리량 충분 |
| batch=8, c=50 | 675 rps | 426 ms | 708 ms | 463 ms | peak rps but **latency 폭증** |
| batch=128, c=20 | 657 rps | 1.37 s | 1.46 s | 1.46 s | batch ETL 시나리오. latency 의미 없음 |

#### 5가지 관찰

1. **batch=1, c=1 만으로도 131 rps** — 단일 동기 호출만 해도 5×5 OCPU CPU 클러스터의 28.8 rps 대비 **4.5배**. 짧은 텍스트라도 GPU 워밍 자체가 압도적.
2. **A10 saturation ≈ 670 rps** — batch=8 이상에서는 어느 조합이든 660~675 rps 부근으로 수렴. GPU 가 가득 찬 상태.
3. **TEI dynamic batching 의 위력**: batch=1, c=50 만으로도 617 rps. 클라이언트가 1행씩 보내도 서버가 자동으로 묶어서 처리. → **클라이언트는 배치를 안 짜도 된다**.
4. **batch ↑ vs concurrency ↑ 는 거의 동등**: batch=8 c=5 (573 rps) ≈ batch=1 c=20 (542 rps). 둘 다 *효과적인 batch* 를 만드는 다른 길.
5. **batch=128 의 함정**: peak rps 는 비슷한데 **latency 가 1.5초까지 뜀**. 실시간 RAG 에서는 절대 사용 X. 야간 ETL 등 throughput 만 중요한 경우에만.

#### CPU vs GPU 직접 비교 (동일 데이터셋)

| 구성 | best rps | 비용 | 1000행 처리 시간 | rps / $ |
|---|---:|---:|---:|---:|
| 단일 5 OCPU CPU (A) | 5.6 | $0.13/h | 178 s | 43 |
| 5 × 5 OCPU CPU (F) | 28.8 | $0.65/h | 35 s | 44 |
| **A10 GPU (G)** | **675** | **$2.0/h** | **1.5 s** | **337** |

→ **A10 1대 = CPU 클러스터 23.4× 처리율 + 7.7× 비용 효율**. 게다가 latency 도 batch=1/c=1 시 6ms 로 CPU 1행당 ~178ms 의 **30분의 1**.

#### 그럼 왜 항상 GPU 만 쓰지 않나 — GPU 의 실전 제약

| 제약 | 내용 |
|---|---|
| 비용 절댓값 | A10 = $2/h = **월 $1,440**. 트래픽 적은 환경에서는 비싸 보임. 24/7 idle 비용 큼 |
| Quota | OCI 콘솔에서 `gpu-a10-count` 미리 신청 필요 (default 0). 신청 → 승인 1~3일 |
| Cold start | TEI(GPU) 첫 기동 = 모델 download(2.2GB) + GPU load = 약 60~90초. 스케일링 반응 느림 |
| Driver 의존 | nvidia-driver, nvidia-container-toolkit, CDI spec 생성 필요. 운영 부담 ↑ |
| 단일 GPU = SPOF | 빠르지만 죽으면 0 rps. CPU 5대는 1대 죽어도 4대 살아남음. GPU 도 LB 뒤 2대 권장 |
| 배치 기반 GPU 가성비 | batch=1, c=1 의 GPU 활용률은 ~20%. 트래픽이 일정 수준 이상일 때만 GPU 가 정당화됨 |

#### 어느 트래픽부터 GPU 가 정당화되는가 (rough)

```
일 요청 수 → 추천 구성
< 50K       → 외부 API (OpenAI/Cohere). 인프라 0
50K ~ 500K  → CPU 1~3대 (시나리오 F 의 mini 버전). GPU 는 과한 쓰임
500K ~ 5M   → A10 1~2대 + LB. GPU 가성비 정점
> 5M        → L40S/H100 또는 A10 다대 LB. 배치 ETL 따로
```

#### 한 줄 결론

**GPU A10 1대는 CPU 5대 클러스터를 모든 면(처리율·latency·rps/$)에서 압도한다.** 다만 quota·cold start·idle 비용·SPOF 때문에 *항상* 정답은 아니다. 트래픽이 일정 수준 이상이고 latency 가 critical 한 RAG 라면 GPU 를, 가벼운 검색이라면 CPU 5대 또는 외부 API 가 합리적.

---

## 5. 그런데 동시성/Loom은 왜 큰 효과가 없었나

CPU 자체 호스팅 시나리오에서는 **클라이언트 동시성이 크게 의미가 없다**(서버가 막힘). 시나리오 A·B에서 c=1 → c=20으로 가도 1.08~1.17배 향상에 그친 이유.

단, **시나리오 C 이후 LB 구성에서는 c=2 → c=10에서 의미 있는 향상**(9.8 → 10.7 rps)이 있었음 — 여러 backend가 있을 때는 in-flight 요청 수를 늘려야 LB가 분산할 거리가 생기기 때문.

### 5.1 그럼에도 Loom을 쓴 이유

```java
try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
    Semaphore sem = new Semaphore(concurrency); // in-flight cap
    for (List<Row> chunk : batches) {
        sem.acquire();
        executor.submit(() -> {
            try { embedAndStore(chunk); }       // HTTP block + JDBC block
            finally { sem.release(); }
        });
    }
}
```

가상 스레드는 HTTP/JDBC blocking 시 carrier thread를 자동 양보한다. 즉 **가상 스레드 50,000개를 띄워도 OS 입장에서는 carrier(=물리 코어 수)만 살아 있다**. Reactive 코드(Mono/Flux 체이닝)를 짤 필요 없이, 보기 좋은 동기 블로킹 코드로 50,000 동시성을 처리한다.

I/O 종류별 정리:

| I/O | 어디서? | 비용 | Loom 효과 |
|---|---|---|---|
| HTTP to TEI | localhost loopback (≒ 0.1 ms) | 거의 무료 | park/unpark만 |
| JDBC UPDATE | VCN intra-subnet (~0.5 ms) | 작음 | park/unpark |
| TEI 추론 | TEI 내부 CPU | **여기가 벽** | 무관 |
| 메모리 버스 | TEI VM의 DRAM | sublinear scaling 원인 | 무관 |

결론: **Loom + Spring 조합은 동시성 처리를 공짜로 해주지만, 처리율 상한을 결정하는 건 추론 서버 쪽**이다.

### 5.2 Python vs Java — 클라이언트 동시성 관점에서

> "이건 Python 으로 짜도 되지 않나?" 라는 질문이 자주 나온다. 짧은 답: **이번처럼 추론서버가 외부에 있고 클라이언트가 fan-out 만 한다면 어느 쪽으로도 동작은 한다.** 다만 동시성 모델의 결이 달라서 코드 모양과 운영 부담이 달라진다.

#### (1) 작업의 본질 — I/O bound 인가, CPU bound 인가

| 단계 | 어디서 일어나는가 | bound | Python 적합도 | Java 적합도 |
|---|---|---|---|---|
| 텍스트 만들기, 요청 직렬화 | 클라이언트 | CPU (가벼움) | OK | OK |
| HTTP → TEI, 응답 대기 | 네트워크 + TEI 서버 | **I/O** | OK (asyncio/threading) | OK (Loom/Reactor) |
| 벡터 직렬화 후 JDBC UPDATE | 네트워크 + DB | **I/O** | 미묘 (드라이버 GIL 이슈) | OK |
| 임베딩 계산 자체 | TEI 컨테이너 (CPU/GPU) | CPU/메모리 대역폭 | **무관** (서버에서 함) | **무관** |

핵심: 클라이언트는 **fan-out + 결과 모으기** 만 하므로 I/O 가 주력이다. 진짜 무거운 일은 TEI 컨테이너가 한다.

#### (2) 동시성 모델 비교

| 항목 | Python | Java (Loom 이후) |
|---|---|---|
| 진짜 멀티코어 병렬 | **GIL 때문에 제한**. 멀티코어 = `multiprocessing` 또는 `asyncio` + `aiohttp` | 진짜 OS 스레드 N개 → 진짜 N코어 활용 |
| 1만 동시 HTTP 호출 | `asyncio.gather(*[client.post(...) for x in inputs])` (이벤트 루프) | `executor.submit(...)` × 1만 (가상 스레드) |
| 동기 블로킹 코드 | I/O 시 GIL 풀려서 thread 100개까지는 OK, 그 이상은 무거움 | **카리어 스레드 양보**해서 5만 동시도 OK |
| async vs sync 코드 색깔 | `async def` / `await` 라는 "함수 색"이 전염됨 (color problem) | Loom 이후 **함수 색 없음** — 같은 코드가 sync 처럼 보이지만 안에서 양보 |
| JDBC 류 동기 라이브러리 | psycopg2/oracledb 는 sync. async 쓰려면 `aio*` 별도 드라이버 필요 | UCP/JDBC 그대로 → 가상스레드가 알아서 처리 |

#### (3) 같은 일을 하는 코드 모양 비교

**Python (asyncio + aiohttp + asyncpg/oracledb)**:
```python
import asyncio, aiohttp, oracledb

async def embed_and_store(session, pool, chunk):
    async with session.post(TEI, json={"inputs":[r.text for r in chunk]}) as resp:
        vecs = await resp.json()
    async with pool.acquire() as conn:
        await conn.executemany(
            "UPDATE knowledge_base SET emb_e5 = TO_VECTOR(:1) WHERE id = :2",
            [(json.dumps(v), r.id) for v, r in zip(vecs, chunk)])

async def main():
    sem = asyncio.Semaphore(20)
    async with aiohttp.ClientSession() as s, oracledb.create_pool_async(...) as pool:
        async def worker(chunk):
            async with sem: await embed_and_store(s, pool, chunk)
        await asyncio.gather(*[worker(c) for c in batches])

asyncio.run(main())
```

**Java (Spring + Loom)**:
```java
try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
    Semaphore sem = new Semaphore(20);
    for (var chunk : batches) {
        sem.acquire();
        executor.submit(() -> { try { embedAndStore(chunk); } finally { sem.release(); }});
    }
}
```

겉보기 길이는 비슷한데:
- **Python 은 `async`/`await` 가 전염**된다. `embed_and_store` 가 async 면 그걸 부르는 함수도 async, 또 그걸 부르는 함수도 async. main 까지 색칠된다.
- **Java 는 평범한 sync 코드** 처럼 짜고, runtime 이 알아서 가상스레드 위에서 양보 처리. 색깔 없음.

#### (4) 처리율 차이가 나는 곳

이번 실험 같이 **TEI 가 병목**일 때는 Python 으로 짜도 처리율은 거의 같다. 차이가 나는 지점은:

1. **클라이언트 CPU 부담이 클 때** (예: 벡터 1024차 → JSON 직렬화 1만 건/초)
   - Python: GIL 때문에 단일 프로세스로는 코어 1개분만 사용. `multiprocessing` 으로 우회 가능하지만 코드 복잡.
   - Java: 가상 스레드가 여러 코어에 자연스럽게 흩어짐.

2. **DB 커넥션 풀 + 트랜잭션 관리**
   - Oracle 의 경우 `oracledb` 비동기 API 가 비교적 신생. UCP/JDBC 만큼 성숙하지 않음.
   - 이번 실험은 UCP `setMaxPoolSize(64)` 한 줄로 끝났음.

3. **장기 운영 메트릭/스레드 덤프**
   - Java: jstack/jcmd/JFR 로 가상스레드 상태 다 볼 수 있음.
   - Python asyncio: 디버깅 도구가 더 거칠다 (`asyncio.tasks.all_tasks()` 등).

#### (5) 그래서 언제 어느 쪽?

| 상황 | 추천 |
|---|---|
| TEI/임베딩 서버를 **자기가 호스팅** + 클라이언트도 운영 | **Java + Loom** (이번 케이스) — 코드도 단순, 진단도 단단 |
| 단발성 ETL, 한 번 돌리고 끝 | **Python + asyncio** — 글루 코드 짜기 짧음 |
| OpenAI 같은 외부 API 만 호출 | 둘 다 OK. 팀 언어 따라 |
| 임베딩 *모델 자체* 를 클라이언트 안에서 돌림 (sentence-transformers 직접 import) | **Python 거의 강제** — 모델 생태계가 Python 중심. 단, 그 순간 GIL/멀티프로세스 이슈가 정면으로 옴. → 그래서 TEI 같은 별도 서버를 두는 패턴이 표준이 된 것 |
| Oracle DB 와 직접 묶어야 함 | **Java** — 드라이버 성숙도 압도적 |

> 한 줄 요약: 임베딩처럼 *서버가 따로 있고 클라이언트는 fan-out* 만 하는 워크로드는, **Loom 이후 Java 가 동시성 코드 가독성/멀티코어/진단** 면에서 우위. Python 은 *모델을 import 해서 쓸 때* 와 *글루 스크립트* 에서 강하다.

---

## 6. 핵심 개념 — 왜 이런 일이 일어나는가

여기서부터는 위 결과들이 *왜* 나오는지 이해하는 부분이다. 모르고 아키텍처 결정만 따라 해도 되지만, 알면 다음 작업할 때 직접 판단할 수 있다.

### 6.1 Transformer 추론은 CPU에서 메모리 바운드다

Transformer forward pass는 대략 이렇게 흘러간다:

```
입력 토큰 → embedding lookup
        → [layer 1: Multi-Head Attention + FFN]
        → [layer 2: ...]
        → ...
        → [layer 24: ...] ← e5-large는 24 layer
        → 1024-dim 벡터 출력
```

각 레이어에서 일어나는 핵심 연산은 **거대한 행렬 곱**이다. 가중치 행렬(예: 1024 × 4096)에 입력 활성값(예: 1024개 float)을 곱한다.

여기서 중요한 게 **arithmetic intensity** — "메모리에서 1바이트 읽어올 때마다 산술 연산을 몇 번 하는가". Transformer FFN 레이어의 arithmetic intensity는 대략 **2~10 ops/byte** 수준이다. 매우 낮다.

CPU의 능력을 보자.
- AMD Genoa 5 GHz × AVX-512 × FP32 → 이론상 ~640 GFLOPS / core
- DDR5 메모리 대역폭 → 200 GB/s 안팎 (전체 박스)

640 GFLOPS짜리 코어가 200 GB/s 메모리에서 데이터를 받으려면, 1바이트당 3,200 ops를 해야 균형이 맞는다. Transformer는 **1바이트당 5 ops** 수준이다. 즉 **코어는 99% 시간을 메모리 기다리는 데 쓴다**. 코어를 더 추가해도 메모리는 똑같이 200 GB/s.

이게 바로 "memory-bound"이고, 시나리오 B에서 vertical scale이 1.43배밖에 안 늘어난 근본 이유.

GPU는 이 문제가 덜하다. HBM 대역폭이 800 GB/s ~ 1 TB/s 수준이라 arithmetic intensity가 낮아도 코어가 굶지 않는다.

### 6.2 ONNX Runtime의 직렬 한계

ONNX Runtime이 CPU 빌드일 때 transformer를 어떻게 돌리는지:

- 각 레이어 *내부*는 OpenMP로 병렬화 (RAYON_NUM_THREADS / OMP_NUM_THREADS 환경변수)
- 하지만 **레이어들 사이는 직렬** — layer 1 끝나야 layer 2 시작
- 레이어 내부 GEMM(행렬 곱)도 단일 스레드 풀의 lock 경합이 코어 수에 비례해서 늘어난다

코어를 10개 → 20개로 늘리면:
- GEMM 자체는 약 1.5~1.7배 정도 빨라진다 (메모리 바운드라 선형 안 됨)
- 하지만 OpenMP fork/join 비용은 코어 수에 *비례*해서 늘어난다
- 결과: 1.43배 향상 (시나리오 B와 정확히 일치)

인스턴스를 둘로 쪼개면 (시나리오 C):
- 각 인스턴스가 자기만의 OpenMP 스레드 풀(10개)을 가짐
- fork/join 비용이 작아짐
- L3 캐시도 cpuset 핀으로 분리됨
- 결과: +33%

더 잘게 쪼개도(시나리오 D, 4 인스턴스 × 5 코어) 추가 이득이 4%인 이유: 박스 전체의 메모리 대역폭은 변하지 않으니까.

### 6.3 컨테이너는 무엇을 격리하고 무엇을 격리하지 않나 ★

이 부분이 가장 흔하게 오해되는 지점. **컨테이너(podman/docker)는 자원 격리를 절반만 한다.**

#### 컨테이너가 격리하는 것 (cgroup + namespace)

| 자원 | 어떻게 | 효과 |
|---|---|---|
| CPU **시간** | cgroup v2 cpu.max / cpuset.cpus | ✓ 커널 스케줄러가 강제 |
| RAM **사이즈** | cgroup v2 memory.max | ✓ 초과하면 OOM kill |
| 파일시스템 | mount namespace | ✓ |
| 네트워크 포트 | network namespace | ✓ |
| PID | PID namespace | ✓ |

#### 컨테이너가 *격리하지 않는* 것

| 자원 | 왜 격리 못 하나 |
|---|---|
| **DRAM 대역폭** | 소켓당 메모리 버스가 1개. cgroup에 `memory_bandwidth.max` 같은 항목 자체가 없음. |
| **L3 캐시** | 모든 코어가 공유. 한 컨테이너의 working set이 다른 컨테이너의 캐시 라인을 evict. Intel CAT가 있긴 하지만 거의 안 쓰임. |
| **메모리 컨트롤러 큐** | 소켓당 하나, 모든 코어가 FIFO로 공유. |
| **PCIe / NIC 대역폭** | 물리 링크 공유. |
| **디스크 IOPS** (기본) | 명시적 `blkio.throttle` 설정 필요. |
| **하이퍼스레드 페어** | 같은 물리 코어의 2개 vCPU에 핀하면 SMT siblings끼리 싸움. |

`--cpuset-cpus`는 *코어에서 보내는 시간*을 격리한다. *그 코어에서 메모리로 가는 대역폭*은 격리하지 않는다. cpuset 0-4와 cpuset 5-9 두 컨테이너는 서로 다른 코어를 쓰지만, **같은 DRAM 채널을 동시에 두드린다**.

이게 4-replica 결과(+4%)의 근본 원인. 컨테이너 4개로 잘게 쪼개도 박스 전체로 보면 메모리 버스는 한 개니까 이미 가득 찬 상태.

#### 그럼 왜 2-replica는 +33% 나왔나

ONNX Runtime *내부*의 락 경합 문제와 메모리 대역폭 문제는 *별개*다. 시나리오 B에서 사용하지 못한 처리율의 일부는 "대역폭 부족"이 아니라 "ONNX 내부 sync overhead" 때문이었다. 둘로 쪼개면 sync overhead가 풀리면서 *남아있던 BW 여유*까지 다 쓰게 됨. 그게 +33%.

4로 쪼개면 sync overhead는 이미 충분히 풀렸고, 남은 건 BW 천장뿐. 그래서 +4%만.

#### VM은 왜 다른가 (mostly)

분리된 VM 한 대는 호스트의 NUMA 토폴로지에서 자기 슬라이스를 받는다. OCI E5.Flex는 VM을 NUMA 단위에 맞춰 배치하려고 한다 — 가능하면 한 NUMA node 또는 별도 호스트로. 두 VM이 같은 호스트의 다른 NUMA node에 있으면, 각자가 자기 메모리 컨트롤러와 자기 DRAM 채널을 쓴다. 이 시점에서 *진짜 격리*가 일어난다.

같은 호스트의 같은 NUMA node에 두 VM이 있을 수도 있다. 그럴 땐 격리가 완벽하지 않을 수 있지만, 클라우드 사업자의 placement 알고리즘이 그런 충돌을 회피하려고 한다.

#### 메모리 "사이즈" vs 메모리 "대역폭" — 가장 흔한 혼동

"컨테이너끼리 메모리 싸움이 나는 거 아닌가?" 라는 질문을 받으면, 먼저 어떤 *메모리* 인지부터 갈라야 한다. 둘은 완전히 다른 자원이고, 병목이 되는 건 **하나뿐**.

| 자원 | 단위 | cgroup/container 격리? | 임베딩 병목인가? |
|---|---|---|---|
| **메모리 사이즈** (RAM 용량) | GB | ✅ `memory.max` 로 강제, 초과 시 OOM kill | ❌ **아니다** — 더 줘도 처리율 변화 없음 |
| **메모리 대역폭** (DRAM 처리량) | GB/s | ❌ **불가** — `memory_bandwidth.max` 같은 항목이 cgroup 에 존재하지 않음 | ✅ **이게 천장** |

즉 시나리오 C 에서 두 컨테이너가 "다투는" 자원은 **대역폭(GB/s)**이지 **용량(GB)** 이 아니다. 용량은 cgroup 이 강제할 수 있지만, 대역폭은 OS/하이퍼바이저 레벨에서 격리하는 표준 방법이 없다. 그래서 박스를 잘게 쪼개도 (시나리오 D) 의미가 없고, VM 을 분리해야만 (시나리오 F) 풀린다 — VM 분리는 NUMA slice 단위로 메모리 컨트롤러 자체가 갈라지기 때문.

#### 그럼 RAM 은 얼마면 충분한가 — `intfloat/multilingual-e5-large-instruct` 기준

대역폭이 천장인 것과 별개로, "용량은 얼마 줘야 하나"는 자주 묻는다.

| 구성 요소 | 풋프린트 |
|---|---:|
| 모델 가중치 (FP32, 5.6억 파라미터) | 2.2 GB |
| ONNX Runtime + tokenizer + arena allocator | ~1–2 GB |
| 요청당 activation 버퍼 (batch=8, 짧은 텍스트) | <1 GB |
| HF 모델 캐시 (디스크) | 2.2 GB |
| OS + podman + nginx | ~1–2 GB |
| **TEI 컨테이너당 working set** | **~4–6 GB** |

→ 권장 메모리:

| VM | 컨테이너 | 실제 필요 | 본 리포트 사용값 |
|---|---|---:|---:|
| 5 OCPU 1 TEI | 1 | ~6–8 GB | 30 GB |
| 10 OCPU 2 TEI (C) | 2 | ~12–16 GB | 30 GB |
| 5 OCPU 분리 VM 1 TEI (F) | 1 | ~6–8 GB | **30 GB** (§10.3 launch 의 `memoryInGBs:30`) |

본 리포트가 30 GB 를 사용한 건 OCI E5.Flex 의 기본 ratio (~6 GB/OCPU) 를 그대로 따른 것. **8 GB 면 동작, 16 GB 면 batch 증가·OS 캐시 여유까지 안전**. 30 GB 는 명백히 과할당이지만 OCI 에서 RAM 단가는 OCPU 단가 대비 매우 낮아 비용 영향은 미미.

> **메모리 더 준다고 rps 가 오르지 않는다.** 임베딩 처리율을 올리고 싶으면 OCPU(=메모리 채널 할당) 를 손대거나, 박스를 분리해 대역폭을 확보해야 한다. RAM 양은 OOM 만 안 나면 끝.

#### 한 줄 룰

> **"컨테이너는 CPU 시간을 자르고, VM은 메모리 대역폭을 자른다."**

Memory-bound 워크로드(transformer 추론, 메모리 내 분석, columnar 스캔) → VM 단위로 쪼개야 효과. CPU-bound 워크로드(이미지 처리, 암호화, 웹 서버) → 컨테이너로 충분.

### 6.4 왜 5 OCPU가 sweet spot인가

VM당 OCPU별로 TEI 한 대당 처리율을 정리하면:

| VM 사이즈 | 1 TEI rps | rps/vCPU |
|---|---:|---:|
| 2 OCPU (4 vCPU) | ~2.2 | 0.55 |
| 5 OCPU (10 vCPU) | 5.6 | 0.56 |
| 10 OCPU (20 vCPU) | 8.0 | **0.40** ← 떨어짐 |

5 OCPU까지는 거의 선형. 10 OCPU로 넘어가면 ONNX 내부 sync overhead가 생겨서 효율이 떨어진다.

- 너무 작으면 (2 OCPU): 1대당 throughput이 2.2 rps밖에 안 나와서 큐가 깊어지고 latency가 나쁨 — 시나리오 E.
- 너무 크면 (10 OCPU): vCPU당 효율이 떨어지고 ONNX 내부 락 경합 증가 — 시나리오 B.

#### 세 개의 knob — sweet spot 의 구조

"왜 하필 5 OCPU 인가" 를 한 줄로 답하면 "**세 자원이 서로 다른 비율로 OCPU 와 함께 움직이고, 5 OCPU 가 셋 다 맞아떨어지는 지점**" 이기 때문이다.

| Knob | OCPU 와 함께 어떻게 scale 하나 | 의미 |
|---|---|---|
| 1. vCPU 개수 | **선형** (1 OCPU = 2 vCPU) | 병렬 GEMM 처리량 |
| 2. 메모리 대역폭 (VM slice) | **sublinear** (~×1.5 for ×2 OCPU) | OCI 가 호스트 DDR5 채널을 OCPU 에 비례하게 잘라주지만 완전 선형은 아님 |
| 3. ONNX runtime 내부 sync overhead | **superlinear** (thread 수에 따라) | 스레드풀 dispatch, GEMM scheduler lock, L3 cache line bouncing |

OCPU별 실측:

| VM | vCPU | BW slice | BW/vCPU | Sync overhead | 병목 |
|---|---:|---:|---:|---|---|
| 2 OCPU | 4 | ~40 GB/s | 10 GB/s | 매우 낮음 | **vCPU 부족** (cores 가 적어 BW 를 다 못 씀) |
| **5 OCPU** | **10** | **~80 GB/s** | **8 GB/s** | **낮음** | **균형** ← sweet spot |
| 10 OCPU | 20 | ~120 GB/s | 6 GB/s | **눈에 띄게 증가** | sync 가 천장 (BW 는 남는데 못 씀) |
| 20 OCPU (가설) | 40 | ~180 GB/s | 4.5 GB/s | 더 큼 | sync + BW/thread 둘 다 |

핵심 관찰:
- **BW 는 OCPU 따라 sublinear 증가** — 5→10 OCPU 는 BW 가 +50% 뿐 (코어는 +100%).
- **sync overhead 는 thread 수 따라 superlinear 증가** — 10 thread 까지는 무시할 수 있지만 20 thread 부터는 cycles 의 20~30% 가 coordination 에 낭비.
- 두 곡선이 교차하는 지점이 **rps/vCPU 가 꺾이는 지점** = 그 직전 사이즈가 sweet spot.

#### 일반 결정 규칙 — 다른 모델/CPU/런타임 으로 확장

위의 "5" 는 **(e5-large-instruct, AMD Genoa, ONNX Runtime 1.x)** 조합의 답이지 보편 상수가 아니다. 다른 조합에선 다음 규칙으로 다시 계산:

```
가장 큰 VM 사이즈를 골라라. 단, 다음 둘 다 만족할 것:

  (a) vCPU 1개당 BW ≥ workload 가 필요로 하는 BW/thread
       즉:  (VM_BW_share / vCPU_count) × arithmetic_intensity  ≥  peak_FLOPS_per_vCPU
       위반 시: cores 가 메모리 기다리며 굶음

  (b) 총 thread 수 ≤ runtime 의 sync-overhead knee
       위반 시: thread 간 coordination 비용이 superlinear 로 증가
```

본 워크로드의 숫자:
- e5-large: 1.1 GB 가중치 (FP32, ONNX 최적화 반영) 를 forward 1회당 한 번 stream
- AMD Genoa core peak (AVX-512 FP32): ~50 GFLOPS/vCPU
- arithmetic intensity: ~5 ops/byte
- → **vCPU 1개당 ~10 GB/s 면 안 굶음** (50 GFLOPS / 5 ops·byte⁻¹)
- ONNX 1.x sync knee: ~10–15 thread

→ 위 표의 BW/vCPU 칸과 대조하면 5 OCPU(8 GB/s) 가 (a)의 임계에 가까우면서 (b)는 통과, 10 OCPU(6 GB/s) 는 (a) 도 살짝 위반 + (b) 도 위반.

#### 다른 조합으로 sweet spot 은 어디로 움직이나

| 변경 | (a) 에 미치는 영향 | (b) 에 미치는 영향 | sweet spot |
|---|---|---|---|
| 더 작은 모델 (e5-base, MiniLM) | forward 당 BW 필요량 ↓ → 같은 BW/vCPU 로 더 많은 vCPU 먹임 | 동일 | **위로** (8–10 OCPU 예상) |
| 더 큰 모델 (mxbai-large, 7B) | BW 필요량 ↑ → 같은 BW/vCPU 로 적은 vCPU만 먹임 | 동일 | **아래로**, 일정 크기 넘으면 CPU 자체가 불가 |
| 더 빠른 CPU 코어 (Sapphire Rapids+, AVX-512 VNNI) | peak FLOPS/vCPU ↑ → BW/vCPU 임계 더 높아짐 | 동일 | **아래로** (코어가 더 빨라지면 BW 굶주림 더 일찍 발생) |
| 더 넓은 DDR (DDR5-6400, 8채널) | BW slice ↑ → BW/vCPU 임계 더 쉽게 통과 | 동일 | **위로** |
| 더 똑똑한 runtime (vLLM, hand-tuned) | 동일 | sync knee 가 더 높은 thread 수까지 미뤄짐 | **위로** |

#### 실전 단축: 3개 사이즈만 벤치하면 끝

위 식을 일일이 풀 필요 없이, **세 사이즈(작음/중간/큼)에서 rps/vCPU 를 측정하고 *꺾이는 지점 직전*을 sweet spot으로** 잡으면 된다. 본 리포트의 데이터로 보면:

```
2 OCPU: 0.55 rps/vCPU
5 OCPU: 0.56 rps/vCPU   ← peak, 직전 사이즈와 거의 동등
10 OCPU: 0.40 rps/vCPU  ← 꺾임 (둘 중 한 knob 위반)
```

→ "5 가 sweet spot" 이라는 결론이 한 줄로 떨어진다. 이 패턴은 어떤 (모델, CPU, runtime) 조합에서도 통한다.

#### 10 OCPU 에서의 탈출구 — Scenario C 가 왜 통하는가

10 OCPU 를 한 ONNX 인스턴스로 쓰면 (b) 가 위반된다. 그러나 cpuset 으로 둘로 쪼개면(시나리오 C), **각 ONNX 인스턴스는 10 thread 만 보게 되므로 (b) 가 풀린다.** BW 는 둘이 나눠 쓰지만(per-instance ~60 GB/s, 한 단위 5 OCPU 대비 작음) sync overhead 가 풀리는 이득이 더 커서 +33% 회복. 이게 §4.3 의 메커니즘.

5 OCPU 분리 VM(시나리오 F) 은 (a)·(b) 모두 만족 + 각 VM 이 독립 BW slice 까지 받으므로(§6.3 참고) 진정한 의미의 선형 scaling 달성.
- 5 OCPU: GEMM 병렬화는 10 vCPU로 충분히 활용, ONNX 내부 sync는 아직 무거워지지 않음, 1대당 5.6 rps로 큐도 짧음.

다른 모델/CPU 세대에서는 sweet spot이 다를 수 있지만, **현재 e5-large 클래스 모델 + AMD Genoa 조합에서는 5 OCPU**가 검증된 답.

### 6.5 GPU 가 왜 압도적으로 빠른가 — 본질

CPU 5 OCPU = 5.6 rps, A10 GPU = 675 rps. **120배 차이**가 어디서 오는가? 막연히 "GPU 가 빠르다" 가 아니라 transformer 내부에서 정확히 어떤 자원이 풀려서 그런지 봐야 다음 모델·하드웨어 결정을 할 수 있다.

#### (1) 메모리 대역폭 — 가장 큰 변수

§6.1 에서 봤듯이 transformer 추론은 **메모리 바운드** (산술 intensity ≈ 5 ops/byte). 즉 처리율 ≈ 메모리 대역폭 / 모델 파라미터 크기.

| 자원 | 메모리 종류 | 대역폭 | e5-large(1.1GB) 1회 forward 최소 시간 |
|---|---|---:|---:|
| 5 OCPU CPU (Genoa DDR5) | DDR5-4800 4채널 (VM 할당) | ~80 GB/s | 14 ms |
| 10 OCPU CPU | DDR5-4800 4채널 (VM 할당) | ~120 GB/s | 9 ms |
| **A10 GPU** | **GDDR6 24GB** | **600 GB/s** | **1.8 ms** |
| (참고) H100 | HBM3 80GB | 3,350 GB/s | 0.3 ms |

→ 메모리 대역폭만으로 A10 = CPU 의 **5~7배**. 거기에 FP16 로 모델 사이즈가 절반(1.1GB → 0.55GB) 이라 다시 **2배**. 이론치 차이 = **10~14배**.

#### (2) Tensor Core — fused matmul

A10 (Ampere 8.6) 은 GEMM(행렬 곱) 전용 ASIC인 **Tensor Core** 가 있다. CPU 의 AVX-512 SIMD 가 한 번에 8 개 FP32 곱셈인 반면, Tensor Core 는 한 사이클에 4×4×4 FP16 행렬 곱(64 FMA = 128 FLOP) 처리. 산술 처리량이 다른 차원.

→ 이론 FP16 throughput: A10 = **125 TFLOPS** vs Genoa 1 코어 (AVX-512) = ~0.05 TFLOPS. 코어 10개 = 0.5 TFLOPS. **A10 ≈ Genoa CPU 250 vCPU 분량**.

#### (3) Dynamic batching — GPU 의 진짜 손잡이

이번 측정에서 가장 인상적이었던 부분: **batch=1, c=50 만으로 617 rps**. 클라이언트는 1행씩 보냈는데도 처리율이 peak 의 91%.

이유: TEI 가 GPU 앞단에 **continuous batching** 큐를 둠. 들어오는 요청을 동적으로 묶어서 한 번의 GPU forward 에 같이 흘려보냄. GPU 의 SIMD 폭이 매우 넓어서, batch=1 forward 와 batch=32 forward 의 **wall-clock 차이가 별로 없다** — 어차피 cores 가 남아돔.

CPU 는 정반대다. CPU 의 OpenMP 스레드는 이미 batch=1 처리에도 100% 차서, batch=2 는 거의 정확히 2배 시간이 걸린다. 즉 CPU 는 **batch 가 손잡이가 아니다**.

#### (4) 대신 GPU 가 못 하는 것

| 영역 | CPU | GPU |
|---|---|---|
| 첫 응답 cold start | 빠름 (단일 process boot) | 느림 (모델 GPU upload 60s+) |
| idle 시 비용 | 낮음 ($0.13/h) | 높음 ($2/h) |
| 트래픽 spike 적응 | 즉시 다중 인스턴스 | scale up 분 단위 |
| Quota | 무제한 | 신청·승인 필요 |
| 매우 작은 batch (대화형 1행) latency | ~178 ms | 6 ms (압도) |
| 매우 큰 batch (ETL) | 5×5 OCPU 로 28.8 rps | 1×A10 로 675 rps (압도) |

#### (5) 한 줄 룰

> **CPU 는 메모리 대역폭이 천장. GPU 는 메모리 대역폭이 천장이지만 천장이 5~7배 높고, FP16/Tensor Core/dynamic batching 가 곱해져 최종 100~120배 차이가 난다.**

같은 transformer 라도 **모델이 작아질수록 (예: e5-base, MiniLM)** 차이는 줄어든다 — CPU 가 캐시 안에 모델을 통째로 넣을 수 있게 되면 메모리 대역폭 병목이 풀려서 GPU 우위가 10~30배 정도로 좁혀진다. 반대로 **모델이 커질수록 (예: 7B LLM, 임베딩 모델 mxbai-large)** GPU 우위가 더 벌어진다.

---

## 7. 실전 권장 아키텍처

### 7.1 의사결정 트리

```
요청 패턴은 어떤가?
├── (1) 가끔, < 50K req/일
│   └── OCI Generative AI (cohere.embed-v4) 관리형 API. 인프라 0.
│       PL/SQL 한 줄: DBMS_VECTOR_CHAIN.UTL_TO_EMBEDDINGS
│
├── (2) 정기 배치, 50K~500K/일, latency 무관
│   └── CPU 자체 호스팅:
│       ├── 처리율 우선 → N × 5 OCPU 분리 VM + LB (시나리오 F)
│       ├── 비용 절약 우선 → 1 × 10 OCPU + 2 cpuset replica (시나리오 C)
│       └── DB 자동 적재 → PL/SQL DBMS_PARALLEL_EXECUTE → LB (§7.3)
│
├── (3) 실시간 RAG, p95 < 50ms 필요
│   ├── 트래픽 낮음(<10 rps): CPU 5 OCPU 1대로도 OK (시나리오 A)
│   └── 트래픽 중~상: GPU A10 1~2대 (시나리오 G).
│       batch=1, c=1 에서 6ms p50 — 단일 호출 latency 압도
│
├── (4) 야간 ETL, 500K~5M 행
│   └── GPU A10 1대 = 시간당 약 240만 행 처리 (675 rps × 3600s).
│       CPU 5×5 OCPU 클러스터 대비 23x 빠르고 7.7x 비용 효율.
│       batch=128, c=20 으로 큐 가득 채워 throughput 모드.
│
└── (5) > 5M 행/일 또는 < 5ms p95
    └── L40S/H100 또는 A10 다대 LB. 별도 측정 권장.
```

### 7.2 Java 클라이언트 패턴 (인라인 응답)

사용자 질의응답 같은 저지연 inline 호출은 Spring Boot + Loom + WebClient가 자연스럽다.

```java
@Bean
PoolDataSource oraclePool() {
  PoolDataSource pds = PoolDataSourceFactory.getPoolDataSource();
  pds.setURL("jdbc:oracle:thin:@//db-host:1521/PDB1");
  pds.setMinPoolSize(4); pds.setMaxPoolSize(64);
  return pds;
}

@Bean
WebClient teiClient() {
  return WebClient.builder().baseUrl("http://lb-host:8081").build();
}

// 호출
List<List<Double>> v = teiClient.post().uri("/embed")
   .bodyValue(Map.of("inputs", texts))
   .retrieve().bodyToMono(List.class).block();
```

핵심: `spring.threads.virtual.enabled=true`로 Loom 활성화하고, `Executors.newVirtualThreadPerTaskExecutor()`로 N 가상 스레드 띄우고, 안에서는 동기 블로킹 코드 그대로. Reactive 안 써도 됨.

### 7.3 PL/SQL `DBMS_PARALLEL_EXECUTE` → LB 패턴 (배치)

DB가 자체적으로 병렬 슬레이브를 띄워 LB로 fan-out. Java 앱 자체가 필요 없음. *대량 백필*이나 *주기 재계산*에 정석.

**전제**: ACL이 LB(=동일 VCN 사설 IP) 또는 외부 임베딩 API 도메인을 허용해야 함 (`DBMS_NETWORK_ACL_ADMIN.APPEND_HOST_ACE`).

```sql
-- 0) HTTP 호출 함수 (UTL_HTTP)
CREATE OR REPLACE FUNCTION embed_via_lb(p_text CLOB) RETURN VECTOR IS
  l_req     UTL_HTTP.REQ;
  l_res     UTL_HTTP.RESP;
  l_body    CLOB;
  l_chunk   VARCHAR2(32767);
  l_emb     VECTOR;
  l_payload CLOB;
BEGIN
  l_payload := JSON_OBJECT('inputs' VALUE JSON_ARRAY(
    'Instruct: Retrieve semantically similar text.' || CHR(10) ||
    'Query: ' || p_text RETURNING CLOB) RETURNING CLOB);

  l_req := UTL_HTTP.BEGIN_REQUEST('http://<origin-vm-ip>:8081/embed', 'POST', 'HTTP/1.1');
  UTL_HTTP.SET_HEADER(l_req, 'Content-Type', 'application/json');
  UTL_HTTP.SET_HEADER(l_req, 'Content-Length', LENGTH(l_payload));
  UTL_HTTP.WRITE_TEXT(l_req, l_payload);

  l_res := UTL_HTTP.GET_RESPONSE(l_req);
  l_body := EMPTY_CLOB(); DBMS_LOB.CREATETEMPORARY(l_body, TRUE);
  BEGIN
    LOOP
      UTL_HTTP.READ_TEXT(l_res, l_chunk, 32767);
      DBMS_LOB.WRITEAPPEND(l_body, LENGTH(l_chunk), l_chunk);
    END LOOP;
  EXCEPTION WHEN UTL_HTTP.END_OF_BODY THEN UTL_HTTP.END_RESPONSE(l_res);
  END;

  -- 응답은 [[...1024 floats...]] — 첫 배열만 꺼내 vector 리터럴화
  SELECT TO_VECTOR(JSON_QUERY(l_body, '$[0]' RETURNING CLOB))
    INTO l_emb FROM dual;
  RETURN l_emb;
END;
/

-- 1) 병렬 작업 정의 및 실행
DECLARE
  l_task VARCHAR2(30) := 'EMBED_KB_E5';
  l_sql  CLOB := q'[
    BEGIN
      FOR r IN (SELECT id, title || '. ' || content t
                  FROM knowledge_base
                 WHERE rowid BETWEEN :start_id AND :end_id
                   AND emb_e5 IS NULL) LOOP
        UPDATE knowledge_base
           SET emb_e5 = embed_via_lb(r.t)
         WHERE id = r.id;
      END LOOP;
      COMMIT;
    END;]';
BEGIN
  BEGIN DBMS_PARALLEL_EXECUTE.DROP_TASK(l_task); EXCEPTION WHEN OTHERS THEN NULL; END;
  DBMS_PARALLEL_EXECUTE.CREATE_TASK(l_task);
  DBMS_PARALLEL_EXECUTE.CREATE_CHUNKS_BY_ROWID(
    task_name   => l_task,
    table_owner => USER,
    table_name  => 'KNOWLEDGE_BASE',
    by_row      => TRUE,
    chunk_size  => 50);
  DBMS_PARALLEL_EXECUTE.RUN_TASK(
    task_name      => l_task,
    sql_stmt       => l_sql,
    language_flag  => DBMS_SQL.NATIVE,
    parallel_level => 10);   -- 슬레이브 수
END;
/

-- 2) 진행 상태 조회
SELECT status, COUNT(*) FROM user_parallel_execute_chunks
 WHERE task_name = 'EMBED_KB_E5' GROUP BY status;
```

**예상 처리율**: TEI 클러스터 처리율(시나리오 F = ~28 rps)에서 plateau. 1,000행 약 35초.

**이 패턴의 장점**:

| 항목 | Java 클라이언트 | PL/SQL 병렬 |
|---|---|---|
| 배포 단위 | jar + JVM + UCP 설정 | DB 안 PL/SQL 1개 |
| 네트워크 hop | DB→Java(JDBC) + Java→TEI(HTTP) | DB→TEI(HTTP) 한 번 |
| UPDATE 비용 | JDBC round-trip per batch | 로컬 (free) |
| 실패 재개 | 직접 구현 필요 | `DBMS_PARALLEL_EXECUTE`가 chunk별 status로 자동 |
| 스케줄링 | crontab/k8s job | `DBMS_SCHEDULER` |
| 인증/ACL | jar에 password, env | DB credential, ACL 한 번 설정 |
| 모니터링 | 앱 로그 별도 | `*_parallel_execute_chunks` 뷰 |

**단점**:
- DB CPU에 JSON 파싱·UTL_HTTP I/O 부하가 추가됨 (BaseDB 1 OCPU에서 슬레이브 10개 정도까지는 무난).
- BYOL CPU 라이선스를 임베딩 I/O로 소진하는 셈 — 라이선스 모델 확인 필요.
- TLS/keepalive 튜닝이 UTL_HTTP에서는 Java만큼 풍부하지 않음.

> **추천 조합**: 일회성/야간 배치/운영 자동화는 **PL/SQL 병렬**, 사용자 요청 응답 같은 저지연 inline 호출은 **Java 클라이언트**가 자연스럽다.

또 다른 옵션: Oracle 23ai의 `DBMS_VECTOR_CHAIN.UTL_TO_EMBEDDINGS`를 쓰면 OCI Generative AI(`cohere.embed-v4.0`) 호출이 PL/SQL 한 줄로 끝나고, 위 함수를 작성할 필요가 없다. 단 자체 호스팅 TEI는 `provider=ocigenai` 어댑터 대상이 아니어서 위처럼 직접 UTL_HTTP를 짜야 한다.

---

## 8. 비용/처리율 종합표

| 옵션 | 시간당 | best rps | per-batch p50 | 1M rows 시간 | rps/$/h | 비고 |
|---|---|---:|---:|---:|---:|---|
| 5 OCPU 1 TEI (A) | $0.13 | 5.6 | ~6s | 50시간 | 43 | baseline |
| 10 OCPU 1 TEI (B) | $0.26 | 8.0 | 6.3s | 35시간 | 31 | vertical, *최악* |
| 10 OCPU 2 cpuset (C) | $0.26 | 10.7 | 6.3s | 26시간 | 41 | 같은 비용 +33% |
| 10 OCPU 4 cpuset (D) | $0.26 | 11.1 | 6.3s | 25시간 | 43 | BW 천장 |
| 5 × 2 OCPU (E) | $0.26 | 11.6 | 18s | 24시간 | 45 | latency 나쁨 |
| **5 × 5 OCPU (F)** | $0.65 | 28.8 | 2.5s | 10시간 | 44 | CPU 클러스터 정점 |
| **GPU A10 (G)** | **$2.0** | **675** | **50ms** | **25분** | **337** | **압도적 win** |
| OCI Gen AI cohere.embed-v4 | API 과금 | 동시성 비례 | ~수백 ms | 수 시간 | — | 인프라 0 |

핵심 takeaway:
- **rps/$/h 효율**: G (337) > F (44) > A (43). **GPU 가 비싸 보이지만 처리량당 단가는 7.7배 싸다**.
- **1M 행 ETL**: GPU 25분 vs CPU 클러스터 10시간 — 단발성 ETL 이라면 A10 1시간만 띄우고 끄면 $2 로 끝. CPU 클러스터 10시간 = $6.5.
- **상시 가동**: 트래픽이 일정 수준 이상(>500K req/일) 이면 GPU 가 정답. 그 미만이면 CPU 5×5 또는 외부 API 가 idle 비용 측면에서 유리.
- **latency 측면**: GPU batch=1 c=1 = 6ms p50. CPU 어떤 구성도 못 따라옴 (CPU 최저 = 178ms). 실시간 RAG 는 GPU 또는 외부 API.

---

## 9. 한 줄 요약

> "임베딩 파이프라인의 처리율을 결정하는 건 **클라이언트 동시성**도 **VM 사이즈**도 아니라 **메모리 대역폭**이다. CPU 라면 컨테이너가 메모리 대역폭을 격리 못하므로 한 박스를 키우지 말고 **5 OCPU × N 으로 분리해 LB 뒤에 두어라** — F 시나리오. 트래픽이 일정 수준 이상이거나 latency 가 critical 하다면 **GPU A10 1대가 CPU 5×5 클러스터를 23배 처리율 + 30배 낮은 latency 로 누른다** — G 시나리오. 어느 쪽이든, 단가가 아니라 *처리량당 단가(rps/$/h)* 로 보면 GPU 가 7.7배 효율적이다."

---

## 10. 재현 명령

### 10.1 환경 변수

```bash
source .embed-vm.env   # gitignored — sample below
# VM_INSTANCE_ID, VM_PUBLIC_IP, VM_REGION, COMPARTMENT, SUBNET, IMAGE 등이 정의됨
#
# .embed-vm.env example:
#   VM_PUBLIC_IP=<public-ip>
#   COMPARTMENT=<your-compartment-ocid>
#   SUBNET=<your-subnet-ocid>
#   IMAGE=<ol8-image-ocid>
```

### 10.2 시나리오 C (단일 박스 2 cpuset replica)

§4.3 podman run 두 줄과 nginx config 그대로 실행. 벤치 클라이언트:

```bash
ssh opc@$VM_PUBLIC_IP
cd /home/opc/embed-bench
ORACLE_URL="jdbc:oracle:thin:@//<db-private-ip>:1521/<your-pdb-service>" \
ORACLE_USER=<schema-user> \
ORACLE_PWD=<schema-pwd> \
TEI_URL="http://localhost:8081" \
java --enable-preview -jar build/libs/embed-bench-0.1.0.jar \
  --concurrency=10 --batch=8 --rows=1000 --reset=true
```

### 10.3 시나리오 F (5 × 5 OCPU 분리 VM)

```bash
# OCI CLI로 VM 5대 launch (shape-config = 5 OCPU, 30 GB)
# NOTE: memoryInGBs:30 은 OCI 기본 ratio(6 GB/OCPU) 그대로. 임베딩 워크로드 실제 필요량은 ~6–8 GB (§6.3 참고).
# RAM 양은 처리율과 무관 — OOM 만 피하면 끝. 더 줄이고 싶다면 8~16 GB 로 내려도 무방.
for i in 1 2 3 4 5; do
  oci compute instance launch \
    --availability-domain "<AD-name>:AP-SEOUL-1-AD-1" \
    --compartment-id $COMPARTMENT --shape VM.Standard.E5.Flex \
    --shape-config '{"ocpus":5,"memoryInGBs":30}' \
    --image-id $IMAGE --subnet-id $SUBNET \
    --display-name "embed-tei-$i" \
    --metadata "{\"ssh_authorized_keys\":\"$(cat sshkey.pub)\"}" \
    --wait-for-state RUNNING &
done
wait

# 각 VM에서 podman + TEI 부트스트랩 (bootstrap.sh 참고)
# nginx upstream에 5개 사설 IP 등록 (§4.6 참고)

# 벤치
ORACLE_URL="..." TEI_URL="http://localhost:8081" \
java --enable-preview -jar build/libs/embed-bench-0.1.0.jar \
  --concurrency=20 --batch=8 --rows=1000 --reset=true
```

### 10.4 시나리오 G (GPU A10)

```bash
# 0) quota 확인 (default 0 일 수 있음)
oci limits value list --compartment-id $TENANCY --service-name compute \
  --region ap-seoul-1 --query 'data[?contains(name,`a10`)]'

# 1) GPU 이미지 OCID (OL 8.10 GPU pre-installed driver)
oci compute image list --region ap-seoul-1 \
  --compartment-id $TENANCY --operating-system "Oracle Linux" \
  --shape VM.GPU.A10.1 --sort-by TIMECREATED --sort-order DESC \
  --query 'data[?contains("display-name",`8.10`) && contains("display-name",`GPU`)] | [0].id' \
  --raw-output

# 2) launch (private subnet, public IP)
oci compute instance launch --region ap-seoul-1 \
  --availability-domain "<AD-name>:AP-SEOUL-1-AD-1" \
  --compartment-id $COMPARTMENT \
  --shape VM.GPU.A10.1 \
  --subnet-id $SUBNET --image-id $GPU_IMAGE \
  --display-name embed-tei-a10 --hostname-label embed-tei-a10 \
  --assign-public-ip true \
  --metadata "{\"ssh_authorized_keys\":\"$(cat sshkey.pub)\"}" \
  --wait-for-state RUNNING

# 3) 부팅 후 podman + nvidia-container-toolkit 설치
ssh opc@$GPU_PUBLIC_IP <<'EOF'
sudo dnf install -y podman nvidia-container-toolkit
sudo nvidia-ctk cdi generate --output=/etc/cdi/nvidia.yaml
sudo systemctl disable --now firewalld
mkdir -p /home/opc/hf-cache && sudo chmod -R a+rwX /home/opc/hf-cache
sudo podman pull ghcr.io/huggingface/text-embeddings-inference:86-1.7
sudo podman run -d --name tei \
  --device nvidia.com/gpu=all --security-opt=label=disable \
  -p 8080:8080 -v /home/opc/hf-cache:/data \
  ghcr.io/huggingface/text-embeddings-inference:86-1.7 \
  --model-id intfloat/multilingual-e5-large-instruct \
  --port 8080 --max-batch-tokens 16384 --max-client-batch-size 256
EOF

# 4) sweep (origin VM 에서)
TEI_URL=http://$GPU_PRIVATE_IP:8080 \
ORACLE_URL="jdbc:oracle:thin:@//<db-private-ip>:1521/<your-pdb-service>" \
ORACLE_USER=<schema-user> ORACLE_PWD=<schema-pwd> \
for B in 1 8 32 128; do for C in 1 5 20 50; do
  java --enable-preview -jar build/libs/embed-bench-0.1.0.jar \
    --concurrency=$C --batch=$B --rows=1000 --reset=true | grep -E "DONE|embed|db|total|verify"
done; done

# 5) 끝나면 즉시 terminate (시간당 $2)
oci compute instance terminate --instance-id $A10_OCID \
  --region ap-seoul-1 --force --preserve-boot-volume false
```

### 10.5 시나리오 D (PL/SQL 병렬)

§7.3의 SQL 블록을 본인 스키마(예: `VECDEMO`)에서 실행:

```bash
sqlplus <user>/<password>@//<db-private-ip>:1521/<your-pdb-service>
```

소스 (Java 클라이언트): `benchapp/`
GPU sweep raw output: 본인 환경에서 `recreate.sh gpu` 돌린 후 생성
재현 스크립트: `scripts/recreate.sh gpu`

---

## 11. 다음 벤치 후보: Oracle Private AI Services Container (PAIS)

### 11.1 PAIS 가 무엇이고 왜 다음 비교군인가

[Oracle Private AI Services Container](https://www.oracle.com/database/private_ai_services_container/) (이하 **PAIS**) 는 Oracle 이 패키징한 **on-prem (자체 데이터센터/사내 서버) · air-gap (인터넷 차단망) 가능한 임베딩 추론 컨테이너**. 본 리포트의 TEI 와 다음과 같은 점에서 동급 비교 대상.

> 💡 **air-gap 이란?** 보안·규제 때문에 *물리적으로 인터넷에 연결되지 않은* 네트워크 환경. 예: 정부·금융 사내망, 군 시설, 일부 의료 시스템. 모델을 외부에서 download 할 수 없어서 **컨테이너 이미지 안에 모델이 같이 들어있어야** 운영 가능. TEI 는 처음 실행될 때 Hugging Face 에서 모델을 다운로드해야 하므로 air-gap 환경에서는 그대로 못 씀 (별도로 모델 파일을 옮겨와야 함). PAIS 는 이미지 안에 6개 모델이 사전 번들 되어있어서 인터넷 없이 바로 동작. 자세한 정의는 부록 A-10 참고.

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

### 11.2 BenchApp 변경 사항 (최소)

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

### 11.3 시나리오 매핑

| 시나리오 | PAIS 에서 재현 | 메모 |
|---|---|---|
| A (5 OCPU 1 인스턴스) | ✅ 동일 podman run, shape 5 OCPU | rps 직접 비교 → TEI 대비 overhead delta 측정 |
| B (10 OCPU 1 인스턴스, vertical) | ✅ | rps/vCPU 가 똑같이 0.40 부근으로 떨어지는지 검증 |
| C (10 OCPU 2 cpuset replica) | ✅ | +33% 패턴 재현 → "세 knob" 모델 universality 검증 |
| D (10 OCPU 4 cpuset replica) | ✅ | +4% 천장 재현 → BW ceiling universality |
| E (5 × 2 OCPU 분리 VM) | ✅ | 동일 |
| F (5 × 5 OCPU 분리 VM) | ✅ | 선형 scale 재현 → NUMA 격리 효과 universality |
| G (A10 GPU) | ❌ | **PAIS 임베딩 서비스의 GPU 빌드는 현재 없음 (2026-05-14 확인).** registry 에 존재하는 GPU 태그는 `gpu-index-26.1.0.0.0` 하나뿐이고, 이는 *vector index* 서비스용 (HNSW/IVF 인덱스 빌드 가속) 으로 `/v1/embeddings` 호출과는 다른 컴포넌트. 따라서 본 리포트의 §4.7 (TEI A10 = 675 rps) 가 GPU 임베딩의 유일한 reference 로 남고, PAIS-GPU 임베딩 비교는 **Oracle 이 이미지를 추가로 publish 할 때까지 보류**. 우리 쪽 gap 이 아니라 Oracle 쪽 product gap. |

### 11.4 권장 측정 phase

#### Phase 0 — PAIS 설치 가이드 (실제로 거쳐본 단계, 2026-05-14)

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

#### Phase 1 — Baseline (✅ 실측 완료, 2026-05-14)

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

#### Phase 2 — Universality (하루, 미실시)
4. 시나리오 C 재현 (cpuset 2 replica). +33% 패턴 검증
5. 시나리오 F 재현 (5 × 5 OCPU 분리 VM). 선형 scale 검증
6. **여기서 두 패턴이 모두 재현되면 본 리포트의 결론을 PAIS 에도 자신 있게 일반화 가능**

#### Phase 3 — 동등 모델 (선택, 미실시)
7. `multilingual-e5-large-instruct` 를 Oracle ONNX Pipeline 으로 변환·import (Sentence-Transformers → ONNX)
8. Phase 1·2 를 동일 모델로 재실행 → apples-to-apples 비교

#### Phase G — GPU 임베딩 (보류, Oracle product gap)

§11.3 표의 G 행 참고. PAIS 임베딩 서비스의 GPU 빌드가 **registry 에 publish 되지 않음 (2026-05-14 확인)**. 존재하는 GPU 태그 `gpu-index-26.1.0.0.0` 은 vector index 빌드 가속용으로 별도 컴포넌트.

GPU 임베딩 비교 reference 는 본 리포트 §4.7 (TEI `:cuda-*` 빌드, A10 = 675 rps) 으로 충분. Oracle 이 추후 GPU 임베딩 이미지를 publish 하면 그때 Phase G 추가.

### 11.5 VM 위에 그냥 임베딩 띄우는 거랑 PAIS 쓰는 거랑 결정적으로 다른가?

자주 나오는 질문이라 따로 정리. **결론부터: 근본적으로 같은 접근, 패키징·튜닝·통합 부분이 다름.** 둘 다 "OCI VM 안의 podman 컨테이너에서 ONNX Runtime 으로 transformer 임베딩 모델 서빙" 이라는 같은 그림.

#### 같은 부분 (메커니즘 = 본 리포트 결론이 그대로 성립하는 이유)

| 항목 | TEI (VM 직접) | PAIS |
|---|---|---|
| 추론 엔진 클래스 | ONNX Runtime | ONNX Runtime |
| transformer FFN 산술 강도 | 5 ops/byte | 5 ops/byte |
| CPU 자원 성격 | memory-bandwidth bound | memory-bandwidth bound |
| 컨테이너 격리의 한계 | cpuset 은 CPU 시간만 자름 | 동일 |
| 동시성 응답 | server-saturated, c>1 평탄 | server-saturated, c>1 평탄 (실측 §11.4) |
| sweet spot 위치 | 5 OCPU 부근 | 5 OCPU 부근 (예상, Phase 2 검증 대상) |

→ 본 리포트 §3·§6.3·§6.4 의 모든 결론 (메모리 대역폭, 세 knob, sweet spot 결정 규칙) 은 PAIS 에서도 그대로 적용.

#### 다른 부분 (패키징·운영 레벨)

| 항목 | TEI (VM 직접) | PAIS | 실무 영향 |
|---|---|---|---|
| 모델 로드 | HF 에서 자동 다운로드 (cold start 60–90s) | 이미지 내부에 6개 번들 | air-gap 환경 가능 여부 |
| API 형식 | TEI 고유 (`POST /embed`, `{"inputs":[]}`) | OpenAI 호환 (`POST /v1/embeddings`, `{"model":, "input":[]}`) | OCI GenAI 관리형↔self-host 무중단 전환 가능 여부 |
| Oracle DB 연동 | Java/Python 미들웨어 필요 | `DBMS_VECTOR` 가 직접 REST 호출 | RAG 경로 hop 1개 절약 |
| 라이선스 | Apache 2.0 (OSS) | Oracle 라이선스 + Registry EULA 수락 필요 | 정책·규제 환경 |
| 커스텀 모델 | HF 모델 ID 만 주면 됨 | Oracle ONNX Pipeline 으로 변환·import 필요 | 신모델 도입 마찰 |
| 5 OCPU 단일 처리율 (실측) | 5.6 rps (e5-large-instruct, 100tok, end-to-end) | **7.5 rps** (e5-large, 100tok, embed-only) | PAIS 가 ~25–30% 우위 |
| 최소 메모리 (벤더 권고) | ~6–8 GB | **16 GB** (Oracle 명시) | 작은 VM 에서 시작 가능 여부 |

#### "그래서 뭘 쓰지?" 의사결정 가이드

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

#### 핵심 한 줄

> **"VM 위 임베딩" 이라는 큰 그림에선 TEI 와 PAIS 가 같은 클래스다.** 둘 다 본 리포트의 메커니즘적 결론이 적용된다. 선택은 *throughput* 이 아니라 **운영 요구사항** (air-gap, OpenAI API, DB 직접 호출, 라이선스) 으로 한다. 측정상 PAIS 가 5 OCPU 에서 ~30% 빠른 것은 *추가 보너스* 일 뿐, 결정 변수는 아님.

### 11.6 PAIS 만 측정 가능한 데이터 포인트

본 리포트에 없는 새 측정 가치가 있는 항목:

| 항목 | TEI | PAIS | 가치 |
|---|---|---|---|
| Cold start | HF 다운로드 ~60–90s | 이미지 내부, ~10–30s 예상 | Air-gap 환경·spike 대응 |
| `DBMS_VECTOR` 직접 호출 latency | n/a (Java HTTP 만) | DB 가 직접 PAIS REST 호출 | RAG 경로의 hop 절약 |
| Air-gap 운영 | ❌ | ✅ | 컴플라이언스/오프라인 데모 |
| OpenAI API 호환 | ❌ | ✅ | OCI GenAI 관리형 ↔ self-host 간 무중단 전환 |

특히 **`DBMS_VECTOR` → PAIS 직접 호출 경로**는 본 리포트의 "Java BenchApp → TEI → JDBC" 경로보다 hop 이 하나 줄어듦. RAG 응답 latency 가 critical 한 시나리오에서 의미 있는 차이일 수 있음 — 측정해볼 가치 큼.

### 11.7 참고 자료

- [Oracle Private AI Services Container — 제품 페이지](https://www.oracle.com/database/private_ai_services_container/)
- [User's Guide (26ai)](https://docs.oracle.com/en/database/oracle/oracle-database/26/prvai/install-private-ai-services-container.html)
- [Introducing the NEW Oracle Private AI Services Container (Oracle blog)](https://blogs.oracle.com/database/introducing-the-new-oracle-private-ai-services-container)
- [Getting Started with Private AI Services Container (Oracle blog)](https://blogs.oracle.com/database/getting-started-with-private-ai-services-container)
- [FAQ](https://www.oracle.com/database/private_ai_services_container/faq/)

### 11.8 한 줄 요약

> **PAIS 는 TEI 와 같은 ONNX 가족이라 본 리포트의 모든 메커니즘적 결론이 그대로 적용된다 — 2026-05-14 실측으로 1차 확인됨.** Phase 1 결과: 5 OCPU 단일 PAIS = **7.5 rps** (TEI 5.6 rps 의 ~1.34×, 같은 saturation 형태). A–F 시나리오는 endpoint·payload만 바꾸면 재현 가능하고, Phase 2/3 (cpuset replica, 동등 모델) 은 향후 측정 대상.

---

## 부록 A. 용어 사전

본문에 나오는 용어 중 익숙하지 않을 수 있는 것들을 분야별로 정리. 가나다순이 아니라 **개념별 묶음**으로 배치해서 한 주제를 읽으면 인접 개념도 자연스럽게 따라오게 함.

### A-1. 임베딩 / ML 모델 관련

- **임베딩(embedding)**: 텍스트(혹은 이미지/오디오)를 일정 길이의 숫자 벡터로 바꾼 결과. "이 문장의 의미를 1024개의 숫자로 표현" — 의미가 비슷한 두 문장은 벡터 공간에서 가까움. 의미 검색·RAG·추천의 기본 단위.
- **transformer**: 2017년 등장한 신경망 구조. 현재 LLM/임베딩 모델 대부분의 기반. 입력 토큰 시퀀스를 여러 *layer*에 통과시켜 의미 벡터로 변환. e5-large는 24개 layer로 구성.
- **forward pass**: 신경망이 입력 → 출력으로 한 번 흘러가는 과정. 학습 중에는 backward pass(역전파)도 있지만, 추론(inference) 단계에서는 forward만. 임베딩 추출 = forward pass 1회.
- **layer / Multi-Head Attention / FFN**: transformer 한 층은 두 부분으로 구성. *Attention*은 토큰들끼리 서로를 참조하는 부분, *FFN(Feed-Forward Network)*은 각 토큰을 독립적으로 변환하는 거대 행렬 곱 부분. FFN이 전체 연산의 70~80%를 차지.
- **token**: 모델 입력 단위. 한국어는 한 글자가 보통 1~3개 토큰으로 쪼개짐. e5-large 입력 한도는 512 토큰.
- **가중치(weights) / parameters**: 학습된 신경망 내부 숫자들. e5-large는 약 5.6억 개. FP32(4바이트)로 저장하면 ~2.2 GB.
- **GFLOPS**: Giga FLoating-point OPerations per Second. 1초에 몇 십억 번의 부동소수점 연산을 할 수 있는가. CPU 코어 1개 5 GHz × AVX-512 ≈ 640 GFLOPS.
- **arithmetic intensity (산술 강도)**: "메모리에서 1바이트 읽어올 때마다 산술 연산을 몇 번 하는가". 높으면 compute-bound, 낮으면 memory-bound. Transformer FFN은 5 ops/byte 정도로 매우 낮음 — 이게 CPU에서 transformer가 메모리 바운드인 핵심 이유.
- **memory-bound vs compute-bound**: 성능 한계가 메모리에서 데이터 가져오는 속도냐, 코어가 계산하는 속도냐의 구분. CPU 위 transformer 추론은 memory-bound, 암호화·이미지 처리는 보통 compute-bound.
- **HuggingFace**: ML 모델 공유 플랫폼이자 회사. `https://huggingface.co/intfloat/multilingual-e5-large-instruct` 처럼 모델을 받음. TEI도 HuggingFace가 만든 오픈소스.
- **multilingual-e5-large-instruct**: 이 문서에서 쓴 임베딩 모델. 100개 이상 언어 지원, 1024차원 출력, instruct 변종은 "Instruct: ...\nQuery: ..." 형식 프롬프트로 좀 더 정밀한 임베딩.
- **BERT / RoBERTa / E5 / GTE / Jina**: 임베딩에 자주 쓰이는 인코더 모델 계열. TEI는 이 모두를 지원.
- **FP32 / FP16 / INT8**: 가중치를 저장하는 정밀도. FP32 = 4바이트, FP16 = 2바이트, INT8 = 1바이트. 낮은 정밀도일수록 메모리 사용량과 BW 부담이 줄지만, 정확도 손실 가능. 이 문서는 FP32 측정.
- **ONNX (Open Neural Network Exchange)**: ML 모델을 프레임워크 독립적으로 저장하는 표준 포맷. PyTorch/TensorFlow 모두 export 가능.
- **ONNX Runtime**: ONNX 포맷 모델을 실제로 실행하는 런타임. CPU/GPU/NPU 백엔드 지원. TEI는 내부적으로 이걸 사용.

### A-2. 추론 서버 관련

- **TEI (Text Embeddings Inference)**: HuggingFace의 오픈소스 임베딩 추론 서버. Rust + ONNX Runtime, 컨테이너 한 줄로 실행. `POST /embed` HTTP API. 이 문서의 모든 측정 대상.
- **inference (추론)**: 학습된 모델로 새 입력에 대한 출력을 계산하는 것. "학습"의 반대.
- **batch**: 한 번의 추론 호출에 여러 입력을 묶어서 보내는 것. 같은 가중치를 한 번 메모리에서 읽으면서 N개 입력을 동시 처리하므로 효율적. 단, batch가 너무 크면 메모리·latency 부담.
- **OpenMP**: C/C++에서 흔히 쓰는 멀티코어 병렬화 라이브러리. `RAYON_NUM_THREADS`/`OMP_NUM_THREADS` 환경변수로 사용할 스레드 수 지정. fork-join 모델 — 한 행렬 곱 시작할 때 N 스레드 깨우고, 끝나면 모두 동기화.
- **GEMM (General Matrix Multiply)**: 행렬 곱 표준 연산 (BLAS의 핵심). transformer FFN의 거의 모든 연산이 GEMM. CPU에서 잘 튜닝된 GEMM 라이브러리(MKL, OpenBLAS)가 성능을 좌우.
- **AVX-512 / SIMD**: 한 명령어로 여러 데이터를 동시 처리하는 CPU 확장 (AVX-512는 한 번에 16개 FP32). transformer 추론 가속의 핵심.

### A-3. 하드웨어 / CPU / 메모리

- **OCPU vs vCPU**: OCI에서 OCPU = 물리 코어 1개 = vCPU 2개 (SMT/하이퍼스레드 페어). 이 문서에서 "10 OCPU"는 "20 vCPU"와 같은 말.
- **EPYC Genoa**: AMD의 4세대 EPYC 서버 CPU 코드명 (Zen 4 아키텍처). OCI VM.Standard.E5는 이 CPU 사용. AVX-512 지원.
- **SMT / 하이퍼스레딩**: 한 물리 코어에서 2개의 논리 스레드를 동시에 돌리는 기술. Memory-bound 워크로드는 별 효과 없음(같은 BW 공유).
- **DRAM / DDR5 / HBM / GDDR6**: 컴퓨터 메모리 종류. DDR5는 일반 서버 RAM(80~250 GB/s), GDDR6는 미들레인지 GPU 메모리(예: A10 = 600 GB/s), HBM3는 최상위 GPU 메모리(예: H100 = 3,350 GB/s).
- **메모리 대역폭(memory bandwidth)**: CPU와 DRAM 사이 데이터 전송 최대 속도. 단위 GB/s. 코어 수를 늘려도 함께 늘지 않음. EPYC Genoa 단일 NUMA node 기준 200~250 GB/s.
- **메모리 컨트롤러(memory controller)**: CPU 안에 있는 DRAM 접근 관리 회로. 소켓당 1개 또는 NUMA node당 1개. 모든 코어의 메모리 요청이 여기 큐에 모임.
- **L1/L2/L3 cache**: CPU 코어 가까이에 있는 빠른 메모리 계층. L1(코어당, ~수십 KB) → L2(코어당, ~수 MB) → L3(공유, ~수십 MB). e5-large 가중치 2.2 GB는 L3에 들어가지 않음 — 매번 DRAM에서 읽어야 함.
- **NUMA (Non-Uniform Memory Access)**: 큰 서버에 메모리 컨트롤러가 여러 개 있고, 코어가 자기 NUMA node 메모리에 접근하는 게 빠르고 다른 node 메모리는 느린 구조. 클라우드 VM은 보통 한 NUMA node 안에 배치.

### A-3.5. GPU 관련 (시나리오 G)

- **NVIDIA A10**: 2020년 발표된 데이터센터급 미들레인지 GPU. 24GB GDDR6, 600 GB/s 대역폭, FP16 약 125 TFLOPS, Tensor Core 포함. OCI `VM.GPU.A10.1` shape 에 1장 들어감.
- **L40S / H100**: A10 의 상위 라인. L40S = Ada Lovelace 세대(48GB GDDR6), H100 = Hopper 세대(80GB HBM3, 3,350 GB/s). 가격도 비례해서 비쌈.
- **CUDA**: NVIDIA GPU 위에서 일반 연산을 돌리기 위한 플랫폼/언어. PyTorch/ONNX Runtime/TEI 등 ML 프레임워크의 백엔드.
- **Tensor Core**: NVIDIA GPU 안의 행렬 곱 전용 ASIC 회로. 한 사이클에 4×4×4 FP16 행렬 곱(64 FMA = 128 FLOP) 처리. Ampere 세대(A100/A10) 부터 본격 도입. transformer GEMM 가속의 핵심.
- **FP16 / BF16 / INT8**: GPU 가 잘 쓰는 작은 부동소수점/정수 타입. FP32(32비트) 대신 FP16(16비트) 쓰면 메모리 절반·연산 2배·정확도 비슷. TEI GPU 빌드는 자동으로 FP16 적용.
- **TFLOPS**: Tera FLoating-point Operations Per Second. 1 TFLOPS = 1조 FLOP/sec. A10 FP16 = 125 TFLOPS, EPYC Genoa 1코어(AVX-512) ≈ 0.05 TFLOPS.
- **dynamic batching / continuous batching**: 추론 서버가 동시에 도착한 개별 요청을 자동으로 묶어 한 번의 GPU forward 에 보내는 기법. TEI 의 핵심 기능. 클라이언트가 batch=1 로 보내도 서버 안에서 batch=32 처럼 처리되어 GPU 가 놀지 않음.
- **GPU saturation**: GPU 의 SM(Streaming Multiprocessor) 또는 메모리 대역폭이 100% 차서 더 이상 batch 키워도 처리율이 안 늘어나는 상태. 이번 측정의 batch=8/c=50 부근 = A10 saturation.
- **cold start (GPU)**: GPU 컨테이너 첫 기동 시 모델 download → GPU memory upload → CUDA 컨텍스트 초기화에 60~90초 걸림. CPU(< 30초) 보다 느림. 그래서 GPU 는 미리 띄워두는 게 운영 패턴.
- **CDI (Container Device Interface)**: NVIDIA GPU 를 podman/docker 컨테이너에 노출하는 표준. `nvidia-ctk cdi generate --output=/etc/cdi/nvidia.yaml` 로 spec 만들고 `--device nvidia.com/gpu=all` 로 사용.
- **nvidia-container-toolkit**: 컨테이너 안에서 GPU 사용 가능하게 해주는 NVIDIA 공식 패키지. CDI spec 생성기(`nvidia-ctk`) 포함.
- **`--max-batch-tokens` / `--max-client-batch-size`**: TEI 서버 옵션. `max-batch-tokens` = 한 GPU forward 에 들어가는 *총 토큰 수* 한도(예: 16384 → 길이 512 문장 32개). `max-client-batch-size` = 한 HTTP 요청에 들어올 수 있는 입력 행 수(기본 32, ETL 용으로 256~512 권장).

### A-4. 컨테이너 / 리눅스 격리

- **container**: 같은 OS 커널을 공유하면서 namespace + cgroup으로 프로세스를 격리하는 단위. VM보다 가볍고 빠름.
- **podman / docker**: 컨테이너 실행 도구. podman은 daemonless이고 rootless 모드를 더 깔끔하게 지원.
- **cgroup (control group)**: 리눅스 커널의 자원 제어 메커니즘. CPU 시간, 메모리 사이즈, IO 등을 프로세스 그룹별로 제한.
- **cpuset**: cgroup 중 코어 배정 항목. `--cpuset-cpus 0-9`로 컨테이너가 쓸 수 있는 코어 번호를 강제. CPU 시간은 격리하지만 메모리 대역폭은 격리 못 함.
- **namespace**: 리눅스 커널이 PID/network/mount/user 등을 프로세스별로 분리해 보여주는 메커니즘.
- **rootless vs rootful podman**: rootless는 일반 사용자 권한, 보안 강함. rootful은 root 권한, cpuset 같은 기능 완전 사용. `loginctl enable-linger`로 rootless도 SSH 끊겨도 살아있게 만들 수 있음.
- **OOM (Out Of Memory) kill**: 메모리 한도 초과 시 커널이 프로세스를 강제 종료.

### A-5. 스케일링 용어

- **vertical scale (스케일 업)**: 한 대의 서버를 더 큰 사양으로 키움. CPU 더 많이, RAM 더 많이.
- **horizontal scale (스케일 아웃)**: 같은 사양 서버를 N대로 늘리고 LB로 묶음.
- **replica**: 같은 역할을 하는 인스턴스. 같은 박스 안 컨테이너 replica일 수도, 다른 VM의 replica일 수도 있음.
- **load balancer (LB)**: 여러 backend 중 하나를 골라 요청을 분배. nginx/haproxy/OCI LB 등. 보통 round-robin, least-conn, IP hash 등 알고리즘 선택 가능.
- **upstream / backend**: LB 뒤에 실제로 일하는 서버들. nginx에서는 `upstream { server ...; }` 블록으로 정의.
- **keepalive (HTTP)**: TCP 연결을 한 번 만들고 여러 HTTP 요청에 재사용. 매번 TCP+TLS 핸드셰이크 안 해도 되어 빠름. nginx upstream에서 `keepalive 64;`로 풀 사이즈 지정.
- **in-flight (요청)**: 클라이언트가 보냈지만 응답을 아직 못 받은 진행 중 요청 수.
- **queue saturation (큐 포화)**: 처리 속도보다 들어오는 요청이 많아져서 큐가 한계에 도달, 일부 요청이 timeout으로 실패하는 상태.
- **silent fail**: 예외가 발생했지만 로그/상태로 노출되지 않아 보통은 모르고 지나가는 실패. 운영 함정.

### A-6. Java / 클라이언트

- **Spring Boot**: Java 진영의 표준 애플리케이션 프레임워크. 한 줄로 웹/배치 앱 시작.
- **WebClient**: Spring의 비동기 HTTP 클라이언트. 옛 RestTemplate의 후속. Reactive 또는 Loom 모두와 호환.
- **Reactive (Mono/Flux)**: 비동기·논블로킹 스트림을 다루는 프로그래밍 모델 (Project Reactor 라이브러리). Loom 이전엔 동시성 처리의 표준이었지만 코드가 복잡함.
- **Project Loom / 가상 스레드 (virtual thread)**: JDK 21+ 표준 기능. OS 스레드보다 천 배 가벼운 스레드를 5만 개 띄워도 됨. JDBC/HTTP block 시 자동 양보. Reactive 코드 안 짜도 동기 코드로 고동시성 처리 가능.
- **JDBC**: Java의 표준 DB 인터페이스. Oracle 드라이버는 ojdbc11(JDK 11+ 호환)이 최신.
- **UCP (Universal Connection Pool)**: Oracle JDBC 커넥션 풀. ojdbc와 함께 쓰면 connection 재사용·로드밸런싱·FCF(Fast Connection Failover) 같은 기능 제공.
- **Semaphore**: Java 표준 동시성 도구. N개의 권한 토큰을 가지고 `acquire`/`release`로 동시 실행 수를 제한.

### A-7. Oracle DB 관련

- **Oracle 23ai**: Oracle Database 23c "ai" 변종. 2024년 출시, native VECTOR 타입과 vector index, embedding 함수 등이 추가됨.
- **BaseDB (Base Database Service)**: OCI에서 단일 노드 또는 RAC 형태로 DB를 띄우는 IaaS 가까운 서비스. ATP/ADW(Autonomous)와 달리 OS·DB 패치 일부 직접.
- **PDB (Pluggable Database)**: Oracle의 멀티테넌트 구조에서 한 컨테이너 DB(CDB) 안에 여러 PDB가 들어감. 본 벤치에서는 Oracle DB 26ai PDB 한 개를 사용.
- **VECTOR / TO_VECTOR**: Oracle 23ai의 native 벡터 타입과 변환 함수. `TO_VECTOR('[0.1, 0.2, ...]')` 형태로 문자열 리터럴에서 변환. 인덱스도 가능 (`VECTOR_INDEX_HNSW`, `VECTOR_INDEX_IVF`).
- **DBMS_PARALLEL_EXECUTE**: 큰 테이블을 chunk로 쪼개서 백그라운드 슬레이브 N개로 병렬 처리하게 해주는 PL/SQL 패키지. chunk별 status 자동 관리, 실패 시 재시작 가능.
- **DBMS_VECTOR_CHAIN**: Oracle 23ai에서 임베딩·청킹·Generative AI 호출 같은 RAG 파이프라인 작업을 PL/SQL에서 한 줄로 부를 수 있게 해주는 패키지.
- **UTL_HTTP**: PL/SQL에서 외부 HTTP 호출을 하는 표준 패키지. ACL 등록 필요.
- **ACL (Access Control List, network)**: Oracle DB가 외부 네트워크 호출 가능한 호스트/포트 화이트리스트. `DBMS_NETWORK_ACL_ADMIN.APPEND_HOST_ACE`로 추가.
- **ROWID**: 행을 식별하는 Oracle 내부 물리 주소. `DBMS_PARALLEL_EXECUTE.CREATE_CHUNKS_BY_ROWID`로 chunk 분할 시 빠름.
- **BYOL (Bring Your Own License)**: 클라우드에서 기존 보유한 Oracle DB 라이선스를 가져와 쓰는 옵션. CPU 라이선스가 라이선스 단가의 큰 부분이라 임베딩 I/O로 CPU를 태우면 라이선스 효율이 떨어질 수 있음.

### A-8. OCI / 클라우드 / 네트워크

- **OCI (Oracle Cloud Infrastructure)**: Oracle의 IaaS/PaaS.
- **VCN (Virtual Cloud Network)**: OCI의 사설 네트워크. AWS의 VPC에 해당.
- **subnet**: VCN 안의 IP 대역. 같은 subnet의 인스턴스끼리는 보통 자유롭게 통신.
- **security list / NSG**: VCN의 방화벽 규칙. NSG는 인스턴스 단위, security list는 subnet 단위.
- **availability domain (AD)**: 한 region 안에서 물리적으로 분리된 데이터센터.
- **shape / shape-config**: VM 타입과 OCPU/메모리 수치. E5.Flex 같은 Flex shape는 OCPU·메모리를 자유 설정.
- **VM.GPU.A10.1**: OCI 의 단일 A10 GPU shape. 15 OCPU + 240 GB RAM + 1× A10 24GB. 약 $2/h. quota 기본값 0 일 수 있어 사전 신청 필요.
- **GPU 이미지 (Oracle-Linux-8.10-Gen2-GPU)**: NVIDIA driver 가 사전 설치된 OL8 이미지. `oci compute image list ... --shape VM.GPU.A10.1` 로 OCID 조회.
- **service limit / quota**: OCI 가 새 계정/compartment에 거는 자원 상한. `oci limits value list ... --query 'data[?contains(name,\`a10\`)]'` 로 확인. 부족하면 콘솔에서 service request 로 증액.
- **SOFTSTOP vs STOP**: OCI VM 정지 방법. SOFTSTOP은 ACPI shutdown 시도 후 강제, STOP은 즉시 강제. 데이터 안전을 위해 SOFTSTOP 권장.
- **boot volume**: VM의 OS가 들어있는 가상 디스크. VM 삭제해도 보존 가능 (`--preserve-boot-volume true`).
- **TLS / keepalive**: TLS는 HTTPS 암호화. keepalive는 위에서 설명. UTL_HTTP의 TLS keepalive는 Java만큼 정교하지 않음.

### A-9. 측정 용어

- **rps (requests per second)**: 처리율 단위. 이 문서에서는 "초당 처리한 행 수"와 같은 뜻.
- **latency**: 한 요청 처리에 걸린 시간 (ms 단위).
- **throughput**: 단위 시간당 처리량. rps와 비슷한 의미.
- **wall-clock**: 실제 흐른 시간 (CPU 시간이 아닌). 100행을 wall-clock 10초에 처리 = 10 rps.
- **percentile (p50/p90/p95/p99)**: 분포 통계. 100개 측정값 중 작은 순으로 50번째 = p50(중앙값), 90번째 = p90, ..., 99번째 = p99(상위 1% 진입선). p99는 사용자 경험의 worst case 측정에 자주 씀.

### A-10. 운영 / 배포 / 보안 환경 용어

§11 의 PAIS 비교에서 자주 나오는 운영·정책 쪽 용어. 인프라 기술 자체보다 **"누가 어디에서 어떤 규정 안에서 돌리는가"** 의 문제.

- **on-prem (on-premise, 온프레미스)**: 클라우드(AWS/OCI/Azure)가 아닌 **자체 데이터센터·사내 서버실**에 직접 하드웨어를 두고 운영하는 방식. 반대말은 cloud-hosted. 회사 정책상 데이터를 외부 클라우드에 못 올리거나, 기존 자산을 그대로 활용해야 할 때 선택. 본 리포트의 OCI VM 셋업은 cloud-hosted 지만, PAIS 자체는 **on-prem 으로도 동일하게 돌아감**.

- **air-gap (에어갭, 망분리)**: 보안·규제 때문에 *물리적으로 인터넷에 연결되지 않은* 네트워크 환경. "공기로 분리되어 있다"는 비유적 표현. 외부망과 케이블·무선 어떤 연결도 없음. 흔한 사례:
  - 정부·국방 사내망 (기밀 자료 다룸)
  - 금융권 일부 시스템 (망분리법, 금융보안원 규정)
  - 의료기관 PACS·EMR (환자정보보호)
  - 산업제어시스템 (SCADA, OT)

  air-gap 환경의 핵심 제약 = **외부 인터넷 호출이 일절 불가**. 그래서 모델을 Hugging Face 같은 외부에서 download 받는 방식의 TEI 는 그대로는 못 씀 → 별도 PC 에서 모델 파일 다운받아 USB·내부 망으로 옮겨야 함. 반면 PAIS 는 컨테이너 이미지 안에 모델 6개가 사전 번들 되어 있어 인터넷 없이 바로 동작. **운영·컴플라이언스 관점에서 PAIS 의 가장 큰 차별점 중 하나.**

- **RAG (Retrieval-Augmented Generation, 검색 증강 생성)**: LLM 의 한계(학습 시점 이후 정보 모름, 사내 데이터 모름, hallucination)를 보완하는 패턴. 순서: (1) 사용자 질문을 임베딩으로 변환, (2) 벡터 DB 에서 의미 가까운 문서 N 개 검색, (3) 그 문서들을 컨텍스트로 LLM 프롬프트에 넣음, (4) LLM 이 그 자료 기반으로 답변. **임베딩은 (1)·(2)의 핵심 부품** — 그래서 본 리포트 같은 임베딩 벤치가 의미를 가진다. "ChatGPT 가 우리 회사 매뉴얼 보고 답해주게 하기" 같은 응용의 표준 아키텍처.

- **EULA (End User License Agreement, 최종사용자 사용권 계약)**: 소프트웨어·이미지 사용 전에 사용자가 동의해야 하는 라이선스 약관. Oracle Container Registry 의 PAIS 이미지는 *podman login 인증과 별개로* 웹 콘솔에서 EULA 를 한 번 클릭 동의해야만 pull 가능. "access denied" 에러의 가장 흔한 원인이 이 단계 누락. §11.4 Phase 0-2 의 핵심 함정.

- **컴플라이언스 (compliance, 규제 준수)**: 산업·국가별 데이터·보안 규제 (GDPR, 개인정보보호법, 망분리, HIPAA, 금융보안 등) 를 만족하면서 시스템을 운영하는 것. "기능적으로 되는가" 와 별개로 "**법적으로 허용되는가**" 의 문제. air-gap·on-prem·EULA 같은 항목이 컴플라이언스 결정에서 자주 등장. 임베딩 워크로드에선 *데이터가 어디로 흘러가는가* 가 핵심 — OpenAI API 외부 호출이 금지된 환경에선 자체 호스팅(TEI/PAIS) 필수.

- **traffic spike (트래픽 급증)**: 평소 RPS 의 수배~수십배 트래픽이 짧은 시간에 몰리는 현상. 예: 뉴스레터 발송 직후, 이벤트 시작 시각, 또는 batch job 동시 실행. cold start 가 느린 GPU 서버는 spike 발생 후 새 인스턴스를 띄워도 모델 로드에 1분 걸려서 그 사이 요청이 다 실패할 수 있음. 그래서 보통 "**미리 띄워두기**" + 약간의 over-provisioning 으로 대응.

- **무중단 전환 (seamless migration)**: 서비스를 멈추지 않고 백엔드를 갈아끼우는 것. PAIS 가 OpenAI API 호환이라 의미가 큰 이유 = 같은 클라이언트 코드로 **자체 호스팅 PAIS ↔ OCI GenAI 관리형 서비스 ↔ OpenAI 공식 API** 사이를 endpoint URL 만 바꿔서 옮길 수 있음. TEI 는 고유 API 라 그 경로가 막힘.

- **SPOF (Single Point Of Failure, 단일 장애점)**: 그 컴포넌트 하나가 죽으면 시스템 전체가 멈추는 지점. 시나리오 G 의 GPU A10 1대 구성이 SPOF — 다중화 하려면 GPU 2대 이상 + LB 필요. CPU 5대 클러스터(시나리오 F)는 1대 죽어도 80% 처리율 유지.

- **idle 비용 (idle cost)**: 트래픽이 없어도 인스턴스를 띄워두기만 해도 발생하는 시간당 과금. GPU A10 = $2/h 이므로 트래픽 없는 새벽에도 켜두면 하루 $48 소진. 절약하려면 traffic spike 대응 능력을 포기하고 stop/start 사이클을 도입해야 함.

---

## 부록 B. VM 라이프사이클 (강연 데모용)

자세한 stop/start/terminate 명령은 `VM_LIFECYCLE_KO.md`. 한 줄 요약:

```bash
# 일시 정지 (compute 과금 멈춤)
oci compute instance action --action SOFTSTOP --instance-id $VM_INSTANCE_ID --region $VM_REGION

# 다시 깨우기
oci compute instance action --action START --instance-id $VM_INSTANCE_ID --region $VM_REGION

# TEI 재기동 (rootful은 자동 시작 안 됨)
ssh opc@$VM_PUBLIC_IP 'sudo podman start tei-a tei-b nginx-lb'
```

분리 VM 5대도 동일 패턴, instance ID만 다름. 강연 끝나고 며칠 안 쓸 거면 SOFTSTOP, 영구 폐기는 terminate.
