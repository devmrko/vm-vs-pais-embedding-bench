[← 이전: §3 결과 한눈에](./03-results-overview.md) · [TOC](./README.md) · [다음: §5 동시성/Loom →](./05-concurrency.md)

# §4. 시나리오별 상세

## 4.1 시나리오 A: 5 OCPU 단일 TEI — baseline

| concurrency | batch | wall (ms) | rps | verify |
|---:|---:|---:|---:|---:|
| 1  | 1 | 192,813 | 5.2 | 1000 |
| 10 | 1 | 185,291 | 5.4 | 1000 |
| 10 | 8 | 191,122 | 5.2 | 1000 |
| 20 | 8 | 179,835 | **5.6** | 1000 |
| 50 | 8 | 156,870 | 6.4 | **632** ← 일부 silent fail |

**`top` 측정**: 동시 요청 1개일 때도 TEI 프로세스 CPU = 933% (=9.3 vCPU 사용 중). 즉 코어가 이미 꽉 차 있어서 클라이언트 동시성을 1→20으로 늘려봐야 서버에는 빈 코어가 없다 — 이게 c=20에서 1.08배만 향상된 이유.

**c=50의 함정**: 50 가상 스레드 × batch 8 = in-flight 400 텍스트. TEI 큐가 포화되어 일부 요청이 클라이언트 60초 timeout에 걸려 실패. `embedAndStore`가 예외를 stderr 한 줄로 swallow해서 **368행 누락**. "DONE: 1000 rows" 라인은 입력 길이일 뿐, 진짜 성공 카운트는 verify 라인에서 확인해야 한다. 운영에서 batch 처리 직접 짤 때 흔히 빠지는 함정.

## 4.2 시나리오 B: 10 OCPU 단일 TEI — vertical scale의 함정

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

코어는 다 쓰고 있다. 그런데도 5 OCPU 대비 1.43배밖에 안 빨라진 이유는 [§7.1](./07-architecture.md)에서 자세히 — 결론만 말하면 **메모리 버스 대역폭**이 코어 수에 비례하지 않기 때문.

이 결과는 우연이 아니라 transformer CPU inference의 일반 특성이다. HuggingFace 자체 벤치마크도 코어 더블링 시 1.4~1.6배 정도 나오는 게 일반적.

## 4.3 시나리오 C: 같은 10 OCPU 박스에 2 TEI replica + nginx LB ← **첫 번째 win**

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

## 4.4 시나리오 D: 같은 박스에서 4 TEI replica — 더 쪼개면?

"2가 33% 도움이면 4는 더?"라는 자연스러운 질문에 대한 실측. 같은 10 OCPU 박스를 4개의 cpuset 도메인(0-4 / 5-9 / 10-14 / 15-19)으로 갈라 각각 TEI 인스턴스를 띄우고 nginx upstream에 4개 모두 등록.

| concurrency | batch | wall (ms) | rps | vs C |
|---:|---:|---:|---:|---:|
| 10 | 8 | 45,097 | **11.1** | +4% |
| 20 | 8 | 45,750 | 10.9 | +2% |

per-batch latency 분포는 C와 거의 동일.

**해석**: 메모리 대역폭은 박스 단위로 공유되는 자원이므로 박스 안에서 더 잘게 쪼개도 한계가 있다. 5 vCPU짜리 transformer 인스턴스가 4개 동시에 forward pass를 돌리면, L3·DRAM 채널을 경쟁적으로 두드린다 — 결국 박스 전체로 보면 BW 천장이 똑같다. 그래서 2 → 4 replica는 +4%에 그친다.

> **같은 박스 내 replica sweet spot은 2.** 더 늘리려면 박스를 추가해야 한다.

## 4.4.1 짚고 가기: 시나리오 C vs 2 × 5 OCPU 분리 VM (보간 비교, 미측정)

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

## 4.5 시나리오 E: 5 × 2 OCPU 분리 VM — 흥미로운 중간 결과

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

## 4.6 시나리오 F: 5 × 5 OCPU 분리 VM — clean linear scale ← **진짜 win**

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

## 4.7 시나리오 G: GPU A10 단일 인스턴스 ← **압도적 win, 다만…**

CPU 5대 클러스터(F)와 같은 워크로드를 단 한 장의 GPU로 처리해보면 어떻게 되는가. **VM.GPU.A10.1** (NVIDIA A10 24GB) 1대 띄워 동일한 1000행 임베딩을 batch 4종 × concurrency 4종 = 16조합 sweep.

### 셋업
- shape `VM.GPU.A10.1` (15 OCPU + A10 24GB GDDR6, ~$2/h)
- OL 8.10 GPU 이미지 (드라이버 590.48 사전 설치)
- TEI 이미지: `ghcr.io/huggingface/text-embeddings-inference:86-1.7` (Ampere 8.6 빌드, CUDA + Tensor Core 사용)
- 모델: 동일한 `intfloat/multilingual-e5-large-instruct`. **GPU 빌드는 자동으로 FP16** (CPU는 FP32).
- 클라이언트(BenchApp) 는 동일한 origin VM (5 OCPU) 에서 Loom + WebClient.

### 16조합 결과 (rps)

| batch \ concurrency | c=1 | c=5 | c=20 | c=50 |
|---|---:|---:|---:|---:|
| **batch=1** | 131 | 351 | 542 | 617 |
| **batch=8** | 330 | 573 | 574 | **675** ← peak |
| **batch=32** | 454 | 615 | 540 | 662 |
| **batch=128** | 499 | 595 | 657 | 664 |

### latency 분포 (대표 셀)

| 셀 | 처리율 | embed p50 | embed p95 | total p50 | 메모 |
|---|---:|---:|---:|---:|---|
| batch=1, c=1 | 131 rps | 4 ms | 7 ms | 6 ms | **최저 latency**. 실시간 single-row 호출 |
| batch=1, c=5 | 351 rps | 9 ms | 12 ms | 12 ms | 5x in-flight 만으로 2.7x rps |
| batch=8, c=5 | 573 rps | 42 ms | 47 ms | 50 ms | **balanced sweet spot** — 큐 짧고 처리량 충분 |
| batch=8, c=50 | 675 rps | 426 ms | 708 ms | 463 ms | peak rps but **latency 폭증** |
| batch=128, c=20 | 657 rps | 1.37 s | 1.46 s | 1.46 s | batch ETL 시나리오. latency 의미 없음 |

### 5가지 관찰

1. **batch=1, c=1 만으로도 131 rps** — 단일 동기 호출만 해도 5×5 OCPU CPU 클러스터의 28.8 rps 대비 **4.5배**. 짧은 텍스트라도 GPU 워밍 자체가 압도적.
2. **A10 saturation ≈ 670 rps** — batch=8 이상에서는 어느 조합이든 660~675 rps 부근으로 수렴. GPU 가 가득 찬 상태.
3. **TEI dynamic batching 의 위력**: batch=1, c=50 만으로도 617 rps. 클라이언트가 1행씩 보내도 서버가 자동으로 묶어서 처리. → **클라이언트는 배치를 안 짜도 된다**.
4. **batch ↑ vs concurrency ↑ 는 거의 동등**: batch=8 c=5 (573 rps) ≈ batch=1 c=20 (542 rps). 둘 다 *효과적인 batch* 를 만드는 다른 길.
5. **batch=128 의 함정**: peak rps 는 비슷한데 **latency 가 1.5초까지 뜀**. 실시간 RAG 에서는 절대 사용 X. 야간 ETL 등 throughput 만 중요한 경우에만.

### CPU vs GPU 직접 비교 (동일 데이터셋)

| 구성 | best rps | 비용 | 1000행 처리 시간 | rps / $ |
|---|---:|---:|---:|---:|
| 단일 5 OCPU CPU (A) | 5.6 | $0.13/h | 178 s | 43 |
| 5 × 5 OCPU CPU (F) | 28.8 | $0.65/h | 35 s | 44 |
| **A10 GPU (G)** | **675** | **$2.0/h** | **1.5 s** | **337** |

→ **A10 1대 = CPU 클러스터 23.4× 처리율 + 7.7× 비용 효율**. 게다가 latency 도 batch=1/c=1 시 6ms 로 CPU 1행당 ~178ms 의 **30분의 1**.

### 그럼 왜 항상 GPU 만 쓰지 않나 — GPU 의 실전 제약

| 제약 | 내용 |
|---|---|
| 비용 절댓값 | A10 = $2/h = **월 $1,440**. 트래픽 적은 환경에서는 비싸 보임. 24/7 idle 비용 큼 |
| Quota | OCI 콘솔에서 `gpu-a10-count` 미리 신청 필요 (default 0). 신청 → 승인 1~3일 |
| Cold start | TEI(GPU) 첫 기동 = 모델 download(2.2GB) + GPU load = 약 60~90초. 스케일링 반응 느림 |
| Driver 의존 | nvidia-driver, nvidia-container-toolkit, CDI spec 생성 필요. 운영 부담 ↑ |
| 단일 GPU = SPOF | 빠르지만 죽으면 0 rps. CPU 5대는 1대 죽어도 4대 살아남음. GPU 도 LB 뒤 2대 권장 |
| 배치 기반 GPU 가성비 | batch=1, c=1 의 GPU 활용률은 ~20%. 트래픽이 일정 수준 이상일 때만 GPU 가 정당화됨 |

### 어느 트래픽부터 GPU 가 정당화되는가 (rough)

```
일 요청 수 → 추천 구성
< 50K       → 외부 API (OpenAI/Cohere). 인프라 0
50K ~ 500K  → CPU 1~3대 (시나리오 F 의 mini 버전). GPU 는 과한 쓰임
500K ~ 5M   → A10 1~2대 + LB. GPU 가성비 정점
> 5M        → L40S/H100 또는 A10 다대 LB. 배치 ETL 따로
```

### 한 줄 결론

**GPU A10 1대는 CPU 5대 클러스터를 모든 면(처리율·latency·rps/$)에서 압도한다.** 다만 quota·cold start·idle 비용·SPOF 때문에 *항상* 정답은 아니다. 트래픽이 일정 수준 이상이고 latency 가 critical 한 RAG 라면 GPU 를, 가벼운 검색이라면 CPU 5대 또는 외부 API 가 합리적.

---

[← 이전: §3 결과 한눈에](./03-results-overview.md) · [TOC](./README.md) · [다음: §5 동시성/Loom →](./05-concurrency.md)
