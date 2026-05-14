[← 이전: §5 동시성/Loom](./05-concurrency.md) · [TOC](./README.md) · [다음: §7 실전 아키텍처 →](./07-architecture.md)

# §6. 핵심 개념 — 왜 이런 일이 일어나는가

여기서부터는 위 결과들이 *왜* 나오는지 이해하는 부분이다. 모르고 아키텍처 결정만 따라 해도 되지만, 알면 다음 작업할 때 직접 판단할 수 있다.

## 6.1 Transformer 추론은 CPU에서 메모리 바운드다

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

## 6.2 ONNX Runtime의 직렬 한계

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

## 6.3 컨테이너는 무엇을 격리하고 무엇을 격리하지 않나 ★

이 부분이 가장 흔하게 오해되는 지점. **컨테이너(podman/docker)는 자원 격리를 절반만 한다.**

### 컨테이너가 격리하는 것 (cgroup + namespace)

| 자원 | 어떻게 | 효과 |
|---|---|---|
| CPU **시간** | cgroup v2 cpu.max / cpuset.cpus | ✓ 커널 스케줄러가 강제 |
| RAM **사이즈** | cgroup v2 memory.max | ✓ 초과하면 OOM kill |
| 파일시스템 | mount namespace | ✓ |
| 네트워크 포트 | network namespace | ✓ |
| PID | PID namespace | ✓ |

### 컨테이너가 *격리하지 않는* 것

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

### 그럼 왜 2-replica는 +33% 나왔나

ONNX Runtime *내부*의 락 경합 문제와 메모리 대역폭 문제는 *별개*다. 시나리오 B에서 사용하지 못한 처리율의 일부는 "대역폭 부족"이 아니라 "ONNX 내부 sync overhead" 때문이었다. 둘로 쪼개면 sync overhead가 풀리면서 *남아있던 BW 여유*까지 다 쓰게 됨. 그게 +33%.

4로 쪼개면 sync overhead는 이미 충분히 풀렸고, 남은 건 BW 천장뿐. 그래서 +4%만.

### VM은 왜 다른가 (mostly)

분리된 VM 한 대는 호스트의 NUMA 토폴로지에서 자기 슬라이스를 받는다. OCI E5.Flex는 VM을 NUMA 단위에 맞춰 배치하려고 한다 — 가능하면 한 NUMA node 또는 별도 호스트로. 두 VM이 같은 호스트의 다른 NUMA node에 있으면, 각자가 자기 메모리 컨트롤러와 자기 DRAM 채널을 쓴다. 이 시점에서 *진짜 격리*가 일어난다.

같은 호스트의 같은 NUMA node에 두 VM이 있을 수도 있다. 그럴 땐 격리가 완벽하지 않을 수 있지만, 클라우드 사업자의 placement 알고리즘이 그런 충돌을 회피하려고 한다.

### 메모리 "사이즈" vs 메모리 "대역폭" — 가장 흔한 혼동

"컨테이너끼리 메모리 싸움이 나는 거 아닌가?" 라는 질문을 받으면, 먼저 어떤 *메모리* 인지부터 갈라야 한다. 둘은 완전히 다른 자원이고, 병목이 되는 건 **하나뿐**.

| 자원 | 단위 | cgroup/container 격리? | 임베딩 병목인가? |
|---|---|---|---|
| **메모리 사이즈** (RAM 용량) | GB | ✅ `memory.max` 로 강제, 초과 시 OOM kill | ❌ **아니다** — 더 줘도 처리율 변화 없음 |
| **메모리 대역폭** (DRAM 처리량) | GB/s | ❌ **불가** — `memory_bandwidth.max` 같은 항목이 cgroup 에 존재하지 않음 | ✅ **이게 천장** |

즉 시나리오 C 에서 두 컨테이너가 "다투는" 자원은 **대역폭(GB/s)**이지 **용량(GB)** 이 아니다. 용량은 cgroup 이 강제할 수 있지만, 대역폭은 OS/하이퍼바이저 레벨에서 격리하는 표준 방법이 없다. 그래서 박스를 잘게 쪼개도 (시나리오 D) 의미가 없고, VM 을 분리해야만 (시나리오 F) 풀린다 — VM 분리는 NUMA slice 단위로 메모리 컨트롤러 자체가 갈라지기 때문.

### 그럼 RAM 은 얼마면 충분한가 — `intfloat/multilingual-e5-large-instruct` 기준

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
| 5 OCPU 분리 VM 1 TEI (F) | 1 | ~6–8 GB | **30 GB** ([§10.3](./09-recreate.md) launch 의 `memoryInGBs:30`) |

본 리포트가 30 GB 를 사용한 건 OCI E5.Flex 의 기본 ratio (~6 GB/OCPU) 를 그대로 따른 것. **8 GB 면 동작, 16 GB 면 batch 증가·OS 캐시 여유까지 안전**. 30 GB 는 명백히 과할당이지만 OCI 에서 RAM 단가는 OCPU 단가 대비 매우 낮아 비용 영향은 미미.

> **메모리 더 준다고 rps 가 오르지 않는다.** 임베딩 처리율을 올리고 싶으면 OCPU(=메모리 채널 할당) 를 손대거나, 박스를 분리해 대역폭을 확보해야 한다. RAM 양은 OOM 만 안 나면 끝.

### 한 줄 룰

> **"컨테이너는 CPU 시간을 자르고, VM은 메모리 대역폭을 자른다."**

Memory-bound 워크로드(transformer 추론, 메모리 내 분석, columnar 스캔) → VM 단위로 쪼개야 효과. CPU-bound 워크로드(이미지 처리, 암호화, 웹 서버) → 컨테이너로 충분.

## 6.4 왜 5 OCPU가 sweet spot인가

VM당 OCPU별로 TEI 한 대당 처리율을 정리하면:

| VM 사이즈 | 1 TEI rps | rps/vCPU |
|---|---:|---:|
| 2 OCPU (4 vCPU) | ~2.2 | 0.55 |
| 5 OCPU (10 vCPU) | 5.6 | 0.56 |
| 10 OCPU (20 vCPU) | 8.0 | **0.40** ← 떨어짐 |

5 OCPU까지는 거의 선형. 10 OCPU로 넘어가면 ONNX 내부 sync overhead가 생겨서 효율이 떨어진다.

- 너무 작으면 (2 OCPU): 1대당 throughput이 2.2 rps밖에 안 나와서 큐가 깊어지고 latency가 나쁨 — 시나리오 E.
- 너무 크면 (10 OCPU): vCPU당 효율이 떨어지고 ONNX 내부 락 경합 증가 — 시나리오 B.

### 세 개의 knob — sweet spot 의 구조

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

### 일반 결정 규칙 — 다른 모델/CPU/런타임 으로 확장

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

### 다른 조합으로 sweet spot 은 어디로 움직이나

| 변경 | (a) 에 미치는 영향 | (b) 에 미치는 영향 | sweet spot |
|---|---|---|---|
| 더 작은 모델 (e5-base, MiniLM) | forward 당 BW 필요량 ↓ → 같은 BW/vCPU 로 더 많은 vCPU 먹임 | 동일 | **위로** (8–10 OCPU 예상) |
| 더 큰 모델 (mxbai-large, 7B) | BW 필요량 ↑ → 같은 BW/vCPU 로 적은 vCPU만 먹임 | 동일 | **아래로**, 일정 크기 넘으면 CPU 자체가 불가 |
| 더 빠른 CPU 코어 (Sapphire Rapids+, AVX-512 VNNI) | peak FLOPS/vCPU ↑ → BW/vCPU 임계 더 높아짐 | 동일 | **아래로** (코어가 더 빨라지면 BW 굶주림 더 일찍 발생) |
| 더 넓은 DDR (DDR5-6400, 8채널) | BW slice ↑ → BW/vCPU 임계 더 쉽게 통과 | 동일 | **위로** |
| 더 똑똑한 runtime (vLLM, hand-tuned) | 동일 | sync knee 가 더 높은 thread 수까지 미뤄짐 | **위로** |

### 실전 단축: 3개 사이즈만 벤치하면 끝

위 식을 일일이 풀 필요 없이, **세 사이즈(작음/중간/큼)에서 rps/vCPU 를 측정하고 *꺾이는 지점 직전*을 sweet spot으로** 잡으면 된다. 본 리포트의 데이터로 보면:

```
2 OCPU: 0.55 rps/vCPU
5 OCPU: 0.56 rps/vCPU   ← peak, 직전 사이즈와 거의 동등
10 OCPU: 0.40 rps/vCPU  ← 꺾임 (둘 중 한 knob 위반)
```

→ "5 가 sweet spot" 이라는 결론이 한 줄로 떨어진다. 이 패턴은 어떤 (모델, CPU, runtime) 조합에서도 통한다.

### 10 OCPU 에서의 탈출구 — Scenario C 가 왜 통하는가

10 OCPU 를 한 ONNX 인스턴스로 쓰면 (b) 가 위반된다. 그러나 cpuset 으로 둘로 쪼개면(시나리오 C), **각 ONNX 인스턴스는 10 thread 만 보게 되므로 (b) 가 풀린다.** BW 는 둘이 나눠 쓰지만(per-instance ~60 GB/s, 한 단위 5 OCPU 대비 작음) sync overhead 가 풀리는 이득이 더 커서 +33% 회복. 이게 [§4.3](./04-scenarios.md) 의 메커니즘.

5 OCPU 분리 VM(시나리오 F) 은 (a)·(b) 모두 만족 + 각 VM 이 독립 BW slice 까지 받으므로([§6.3](#63-컨테이너는-무엇을-격리하고-무엇을-격리하지-않나-) 참고) 진정한 의미의 선형 scaling 달성.
- 5 OCPU: GEMM 병렬화는 10 vCPU로 충분히 활용, ONNX 내부 sync는 아직 무거워지지 않음, 1대당 5.6 rps로 큐도 짧음.

다른 모델/CPU 세대에서는 sweet spot이 다를 수 있지만, **현재 e5-large 클래스 모델 + AMD Genoa 조합에서는 5 OCPU**가 검증된 답.

## 6.5 GPU 가 왜 압도적으로 빠른가 — 본질

CPU 5 OCPU = 5.6 rps, A10 GPU = 675 rps. **120배 차이**가 어디서 오는가? 막연히 "GPU 가 빠르다" 가 아니라 transformer 내부에서 정확히 어떤 자원이 풀려서 그런지 봐야 다음 모델·하드웨어 결정을 할 수 있다.

### (1) 메모리 대역폭 — 가장 큰 변수

[§6.1](#61-transformer-추론은-cpu에서-메모리-바운드다) 에서 봤듯이 transformer 추론은 **메모리 바운드** (산술 intensity ≈ 5 ops/byte). 즉 처리율 ≈ 메모리 대역폭 / 모델 파라미터 크기.

| 자원 | 메모리 종류 | 대역폭 | e5-large(1.1GB) 1회 forward 최소 시간 |
|---|---|---:|---:|
| 5 OCPU CPU (Genoa DDR5) | DDR5-4800 4채널 (VM 할당) | ~80 GB/s | 14 ms |
| 10 OCPU CPU | DDR5-4800 4채널 (VM 할당) | ~120 GB/s | 9 ms |
| **A10 GPU** | **GDDR6 24GB** | **600 GB/s** | **1.8 ms** |
| (참고) H100 | HBM3 80GB | 3,350 GB/s | 0.3 ms |

→ 메모리 대역폭만으로 A10 = CPU 의 **5~7배**. 거기에 FP16 로 모델 사이즈가 절반(1.1GB → 0.55GB) 이라 다시 **2배**. 이론치 차이 = **10~14배**.

### (2) Tensor Core — fused matmul

A10 (Ampere 8.6) 은 GEMM(행렬 곱) 전용 ASIC인 **Tensor Core** 가 있다. CPU 의 AVX-512 SIMD 가 한 번에 8 개 FP32 곱셈인 반면, Tensor Core 는 한 사이클에 4×4×4 FP16 행렬 곱(64 FMA = 128 FLOP) 처리. 산술 처리량이 다른 차원.

→ 이론 FP16 throughput: A10 = **125 TFLOPS** vs Genoa 1 코어 (AVX-512) = ~0.05 TFLOPS. 코어 10개 = 0.5 TFLOPS. **A10 ≈ Genoa CPU 250 vCPU 분량**.

### (3) Dynamic batching — GPU 의 진짜 손잡이

이번 측정에서 가장 인상적이었던 부분: **batch=1, c=50 만으로 617 rps**. 클라이언트는 1행씩 보냈는데도 처리율이 peak 의 91%.

이유: TEI 가 GPU 앞단에 **continuous batching** 큐를 둠. 들어오는 요청을 동적으로 묶어서 한 번의 GPU forward 에 같이 흘려보냄. GPU 의 SIMD 폭이 매우 넓어서, batch=1 forward 와 batch=32 forward 의 **wall-clock 차이가 별로 없다** — 어차피 cores 가 남아돔.

CPU 는 정반대다. CPU 의 OpenMP 스레드는 이미 batch=1 처리에도 100% 차서, batch=2 는 거의 정확히 2배 시간이 걸린다. 즉 CPU 는 **batch 가 손잡이가 아니다**.

### (4) 대신 GPU 가 못 하는 것

| 영역 | CPU | GPU |
|---|---|---|
| 첫 응답 cold start | 빠름 (단일 process boot) | 느림 (모델 GPU upload 60s+) |
| idle 시 비용 | 낮음 ($0.13/h) | 높음 ($2/h) |
| 트래픽 spike 적응 | 즉시 다중 인스턴스 | scale up 분 단위 |
| Quota | 무제한 | 신청·승인 필요 |
| 매우 작은 batch (대화형 1행) latency | ~178 ms | 6 ms (압도) |
| 매우 큰 batch (ETL) | 5×5 OCPU 로 28.8 rps | 1×A10 로 675 rps (압도) |

### (5) 한 줄 룰

> **CPU 는 메모리 대역폭이 천장. GPU 는 메모리 대역폭이 천장이지만 천장이 5~7배 높고, FP16/Tensor Core/dynamic batching 가 곱해져 최종 100~120배 차이가 난다.**

같은 transformer 라도 **모델이 작아질수록 (예: e5-base, MiniLM)** 차이는 줄어든다 — CPU 가 캐시 안에 모델을 통째로 넣을 수 있게 되면 메모리 대역폭 병목이 풀려서 GPU 우위가 10~30배 정도로 좁혀진다. 반대로 **모델이 커질수록 (예: 7B LLM, 임베딩 모델 mxbai-large)** GPU 우위가 더 벌어진다.

---

[← 이전: §5 동시성/Loom](./05-concurrency.md) · [TOC](./README.md) · [다음: §7 실전 아키텍처 →](./07-architecture.md)
