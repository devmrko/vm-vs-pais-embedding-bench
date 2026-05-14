[← 이전: §2 실험 설계](./02-design.md) · [TOC](./README.md) · [다음: §4 시나리오 →](./04-scenarios.md)

# §3. 결과 한눈에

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
5. **G vs F**: GPU 1대(A10) 가 5×5 OCPU CPU 클러스터 대비 **약 23배 처리율**. 비용 곡선까지 합치면 **rps/$ 도 GPU 가 ~2배 우위** (자세한 건 [§8](./08-cost-summary.md)).

---

[← 이전: §2 실험 설계](./02-design.md) · [TOC](./README.md) · [다음: §4 시나리오 →](./04-scenarios.md)
