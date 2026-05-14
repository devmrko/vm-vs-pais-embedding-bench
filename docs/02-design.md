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

---

[← 이전: §1 배경](./01-background.md) · [TOC](./README.md) · [다음: §3 결과 한눈에 →](./03-results-overview.md)
