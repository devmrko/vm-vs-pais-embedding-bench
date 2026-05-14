# CPU 임베딩 파이프라인 성능 가이드 — 무엇이 처리율을 결정하는가

> **이 문서가 누구에게 도움이 되나**
>
> - 자체 호스팅으로 임베딩 서버를 운영하려고 검토 중인 분
> - GPU 없이 CPU만으로 1만~100만 행 임베딩을 처리해야 하는 분
> - "VM을 더 키우면 빨라지겠지"라고 막연히 생각하던 분
> - "컨테이너 = 자원 격리"라고 알고 있던 분 (스포일러: 절반만 맞음)
> - DB에서 임베딩을 자동 적재하는 패턴을 찾고 있는 분
>
> **실측일**: 2026-05-08 ~ 09 (TEI) / 2026-05-14 (PAIS) — **장비**: OCI VM.Standard.E5.Flex (AMD EPYC 9J14 Genoa) + VM.GPU.A10.1

---

## 5분 요약 (결론 먼저)

transformer 임베딩 파이프라인의 처리율을 결정하는 건 **메모리 대역폭(memory bandwidth)**. 코어 수도 동시성도 아니다. CPU 7가지 + GPU 1가지 시나리오를 직접 측정한 결과 다음 다섯 가지가 명확하게 드러났다.

1. **CPU: VM을 두 배(5→10 OCPU)로 키워도 처리율은 1.43배밖에 안 늘어난다.** rps/vCPU가 0.56 → 0.40으로 *오히려 떨어짐*. 가장 비효율.
2. **같은 10 OCPU 박스에서 TEI를 둘로 쪼개면 +33%.** 비용은 그대로인데 8.0 → 10.7 rps. 그러나 4개로 더 쪼개도 +4%. 박스 안 쪼개기는 2가 sweet spot.
3. **VM을 분리하면 거의 선형 scale.** 5 × 5 OCPU = 28.8 rps (단일 5.6 rps의 5.14배). CPU 클러스터의 정점.
4. **컨테이너는 CPU 시간만 격리할 뿐 메모리 대역폭은 격리하지 않는다.** 이게 1·2번 결과를 모두 설명한다. 그리고 여기서 "메모리"는 **대역폭(GB/s)** 이지 **용량(GB)** 이 아니다 — RAM 을 더 줘도 처리율은 안 오른다 ([§6.3](./06-mechanism.md) 참고).
5. **GPU A10 1대가 모든 CPU 구성을 압도한다.** 675 rps, p50 50ms, $2/h. CPU 5대 클러스터(28.8 rps, $0.65/h) 대비 **23× 처리율 + 7.7× rps/$ 효율**.
6. **Oracle PAIS 컨테이너에서도 같은 형태가 재현된다** (2026-05-14 실측, [§11.4](./10-pais.md)). 5 OCPU 단일 PAIS multilingual-e5-large = **7.5 rps** — TEI의 5.6 rps에서 saturation 패턴은 완전히 동일하고 절대치만 ~30% 우위. 본 리포트의 메커니즘 결론이 Oracle 패키징에서도 그대로 성립한다는 1차 증거.

> **VM 사이즈 결정 규칙 (요약, [§6.4](./06-mechanism.md) 에서 상세):** 세 자원이 OCPU 와 다른 비율로 움직인다 — vCPU 는 선형, **메모리 대역폭은 sublinear** (5→10 OCPU 는 BW +50% 뿐), **ONNX 내부 sync overhead 는 superlinear**. Sweet spot = 둘 다 위반되기 직전 사이즈. 다른 (모델, CPU, runtime) 조합에선 3개 사이즈를 벤치해서 **rps/vCPU 가 꺾이기 직전**을 sweet spot 으로 잡으면 식 없이도 답이 나온다.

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

---

## 어떤 질문으로 왔나 — 빠른 분기

| 당신의 질문 | 먼저 볼 것 |
|---|---|
| "5분만에 결론만" | 위 5분 요약 + [§8 비용표](./08-cost-summary.md) |
| "왜 VM 키우면 처리율이 안 늘어?" | [§6.1–6.3 메커니즘](./06-mechanism.md) |
| "VM 몇 OCPU 가 정답?" | [§6.4 sweet spot 결정 규칙](./06-mechanism.md) |
| "GPU 가 정말 그렇게 빨라?" | [§4.7 GPU 시나리오](./04-scenarios.md) + [§6.5 GPU 메커니즘](./06-mechanism.md) |
| "CPU/GPU 중 뭘 쓰지?" | [§7.1 의사결정 트리](./07-architecture.md) + [§8 비용표](./08-cost-summary.md) |
| "DB 에서 PL/SQL 로 자동 적재" | [§7.3 PL/SQL 패턴](./07-architecture.md) |
| "Java 클라이언트 코드 패턴" | [§7.2](./07-architecture.md) + [§5 Loom/동시성](./05-concurrency.md) |
| "Python vs Java 어느 쪽?" | [§5.2](./05-concurrency.md) |
| "Oracle PAIS 가 뭐고 어떻게 비교?" | [§11 PAIS](./10-pais.md) |
| "air-gap, EULA, RAG... 용어 헷갈림" | [부록 A 용어 사전](./glossary.md) — 특히 [A-10 운영·보안](./glossary.md#a-10-운영--배포--보안-환경-용어) |
| "실제로 다시 재현하려면" | [§10 재현 명령](./09-recreate.md) + [VM 라이프사이클](./vm-lifecycle.md) |

---

## 챕터 목록 (순차 읽기)

| # | 파일 | 한 줄 |
|---|---|---|
| 0 | (this README) | 5분 요약 + TOC + 결정 트리 |
| 1 | [01-background.md](./01-background.md) | 임베딩이 왜 memory-bound 인가, TEI 가 뭔가 |
| 2 | [02-design.md](./02-design.md) | 변화시킨 변수, 측정한 지표, 실험 환경 |
| 3 | [03-results-overview.md](./03-results-overview.md) | 시나리오 A~G 결과 한 표 |
| 4 | [04-scenarios.md](./04-scenarios.md) | 각 시나리오 상세 (수치·해석·함정) ★ |
| 5 | [05-concurrency.md](./05-concurrency.md) | Loom 효과, Python vs Java |
| 6 | [06-mechanism.md](./06-mechanism.md) | **왜 이렇게 되는가** — memory-bound·컨테이너·sweet spot·GPU 본질 ★ |
| 7 | [07-architecture.md](./07-architecture.md) | 의사결정 트리, Java 패턴, PL/SQL 병렬 |
| 8 | [08-cost-summary.md](./08-cost-summary.md) | 비용/처리율 종합표 + 한 줄 요약 |
| 9 | [09-recreate.md](./09-recreate.md) | 재현 명령 (OCI CLI + benchapp) |
| 10 | [10-pais.md](./10-pais.md) | Oracle PAIS 비교 — 같은 점·다른 점·설치·실측 |
| A | [glossary.md](./glossary.md) | 용어 사전 (10개 카테고리) |
| B | [vm-lifecycle.md](./vm-lifecycle.md) | VM stop/start/terminate 한 줄 명령 |

★ = "이거만 읽으면 핵심은 다 잡힘" 표시. 시간 없으면 §4 + §6.

---

## 먼저 알아둘 약어 (전체 문서 공통)

자세한 설명은 [glossary.md](./glossary.md) 참고. 여기는 자주 등장하는 핵심만.

- **TEI** = **T**ext **E**mbeddings **I**nference. HuggingFace가 만든 *오픈소스 임베딩 추론 서버*. Rust + ONNX Runtime. `podman/docker` 한 줄로 띄워서 `POST /embed` 로 임베딩 받음. 이 문서의 모든 측정은 자체 호스팅 TEI 컨테이너에 대한 것.
- **PAIS** = **P**rivate **AI** **S**ervices Container. Oracle 이 배포하는 on-prem/air-gap 가능한 임베딩 컨테이너. ONNX Runtime + OpenAI 호환 API. [§11](./10-pais.md) 참고.
- **OCPU** = OCI에서 부여하는 *물리 코어 단위*. 1 OCPU = 2 vCPU (SMT 페어). "10 OCPU" = "20 vCPU".
- **VCN** = Virtual Cloud Network. OCI의 사설 네트워크.
- **LB** = Load Balancer. 이 문서에서는 nginx 로 직접 띄움.
- **rps** = requests per second. 처리율 단위. "초당 처리한 행 수" 와 같은 뜻.
- **p50 / p90 / p99** = 응답 시간 분포의 중앙값 / 상위 10% / 상위 1% 지점.
- **cpuset** = 컨테이너가 쓸 수 있는 코어 번호를 강제하는 cgroup 기능 (`--cpuset-cpus 0-9`).
- **A10 / Tensor Core / FP16** = GPU 시나리오 ([§4.7](./04-scenarios.md), [§6.5](./06-mechanism.md)). NVIDIA A10 = Ampere 8.6 GPU (24GB), Tensor Core = 행렬 곱 전용 회로, FP16 = 16비트 부동소수점.
- **dynamic batching** = 추론 서버가 동시에 들어온 요청을 자동으로 묶어 한 번의 GPU forward 로 처리.
- **CDI** = Container Device Interface. NVIDIA GPU 를 podman 컨테이너에 노출하는 표준.
- **RAG** = Retrieval-Augmented Generation. 사용자 질문 → 임베딩 → 벡터 DB 검색 → LLM 컨텍스트 주입. 임베딩이 이 워크플로의 핵심 부품.
- **on-prem / air-gap** = on-prem = 클라우드 아닌 자체 데이터센터. air-gap = 인터넷과 *물리적으로* 끊긴 망 (정부·금융·국방 등). air-gap 에서는 외부 모델 download 불가 → [§11](./10-pais.md) PAIS 의 주요 차별점.

---

## 원본 통합 문서

이 문서는 원래 단일 1700줄 markdown 으로 작성됐다 ([_archive/EMBED_BENCH_REPORT_KO.md](./_archive/EMBED_BENCH_REPORT_KO.md)). 위 챕터 분할이 더 읽기 쉽지만, 한 번에 검색·인쇄하고 싶다면 archive 본을 참고.

**§ 표기 → 파일 매핑** (검색용):

| 표기 | 파일 |
|---|---|
| §1.x | [01-background.md](./01-background.md) |
| §2.x | [02-design.md](./02-design.md) |
| §3 | [03-results-overview.md](./03-results-overview.md) |
| §4.x (A~G 시나리오) | [04-scenarios.md](./04-scenarios.md) |
| §5.x (Loom, Python vs Java) | [05-concurrency.md](./05-concurrency.md) |
| §6.1 (memory-bound) | [06-mechanism.md](./06-mechanism.md) |
| §6.2 (ONNX 직렬 한계) | [06-mechanism.md](./06-mechanism.md) |
| §6.3 (컨테이너 격리 ★) | [06-mechanism.md](./06-mechanism.md) |
| §6.4 (5 OCPU sweet spot) | [06-mechanism.md](./06-mechanism.md) |
| §6.5 (GPU 본질) | [06-mechanism.md](./06-mechanism.md) |
| §7.1 (의사결정 트리) | [07-architecture.md](./07-architecture.md) |
| §7.2 (Java 패턴) | [07-architecture.md](./07-architecture.md) |
| §7.3 (PL/SQL 병렬) | [07-architecture.md](./07-architecture.md) |
| §8 (비용/처리율 표) | [08-cost-summary.md](./08-cost-summary.md) |
| §9 (한 줄 요약) | [08-cost-summary.md](./08-cost-summary.md) |
| §10.x (재현 명령) | [09-recreate.md](./09-recreate.md) |
| §11.x (PAIS) | [10-pais.md](./10-pais.md) |
| 부록 A (용어 사전) | [glossary.md](./glossary.md) |
| 부록 B (VM 라이프사이클) | [vm-lifecycle.md](./vm-lifecycle.md) |
