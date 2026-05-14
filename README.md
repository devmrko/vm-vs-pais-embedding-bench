# vm-vs-pais-embedding-bench

OCI 위에서 두 가지 임베딩 서빙 방식을 같은 워크로드로 비교한 벤치마크입니다.

- **TEI on VM** — Hugging Face `text-embeddings-inference` 컨테이너를 일반 VM(E5.Flex / GPU.A10)에 podman 으로 띄움
- **Oracle Private AI Services Container (PAIS)** — Oracle 이 공식 배포하는 사설 임베딩 서비스 컨테이너 (ONNX, OpenAI 호환 API)

같은 모델 클래스 (`multilingual-e5-large` family), 같은 Oracle DB 26ai 백엔드, 같은 BenchApp(Java + Spring WebFlux + UCP) 클라이언트로 처리율과 latency 를 측정했습니다.

## 무엇이 들어있나

```
docs/
  EMBED_BENCH_REPORT_KO.md   # 시나리오 A~G + PAIS 비교 (한글 본문)
benchapp/                    # Spring Boot CLI bench client (TEI/PAIS 양쪽 호출 가능)
scripts/
  bootstrap-cpu.sh           # E5.Flex CPU 노드용 TEI podman 부트스트랩
  bootstrap-gpu.sh           # GPU.A10 노드용 TEI 부트스트랩 (nvidia-container-toolkit 포함)
  bootstrap-pais.sh          # Oracle PAIS 컨테이너 (rootless podman, systemd linger)
  nginx.conf                 # 시나리오 F 의 5-backend round-robin LB
  recreate.sh                # 5×5 OCPU 또는 GPU A10 스케일아웃 재현
  pais_bench.py              # PAIS /v1/embeddings 단일 클라이언트 sweep
  vms.txt                    # 토폴로지 스냅샷 (자격증명 제거됨)
  gpu-a10-sweep.out          # 시나리오 G raw 결과
```

## 본문은 어디?

벤치 의도, 측정 방법, 시나리오 A~G 결과, 그리고 §11 의 PAIS 도입/비교/제품 갭 분석 모두 한 파일에 들어있습니다:

➡ [`docs/EMBED_BENCH_REPORT_KO.md`](docs/EMBED_BENCH_REPORT_KO.md)

핵심 인덱스:

- **§4** — 시나리오 A (단일 VM 1 replica) ~ G (GPU A10)
- **§6** — 왜 5 OCPU 가 sweet spot 인가 (DRAM bandwidth bound, ONNX sync overhead)
- **§7** — PL/SQL 에서 임베딩 호출 (`UTL_HTTP` + `TO_VECTOR`)
- **§11** — Oracle PAIS Container 소개, TEI 와의 같은 점/다른 점, 설치 runbook (9 step), GPU 제품 갭

## 자기 환경에서 돌리려면

1. **Oracle DB 26ai PDB 1개** 가 같은 VCN 의 사설 subnet 에 있어야 함. 스키마/시퀀스/테이블은 §7.1 참고.
2. **Oracle Container Registry 라이선스 accept** — `container-registry.oracle.com/database/private-ai` 페이지에서 클릭 후 `podman login` ([memory 참고](https://github.com/devmrko/vm-vs-pais-embedding-bench#)).
3. `scripts/vms.txt` 의 placeholder 를 본인 환경 값으로 채움.
4. `scripts/recreate.sh cpu` 또는 `gpu` 로 노드 launch.
5. origin VM 에서:
   ```bash
   export ORACLE_URL="jdbc:oracle:thin:@//<db-private-ip>:1521/<your-pdb-service>"
   export ORACLE_USER=<schema-user>
   export ORACLE_PWD=<schema-pwd>
   export TEI_URL=http://localhost:8081
   cd benchapp && ./gradlew bootJar
   java --enable-preview -jar build/libs/embed-bench-0.1.0.jar \
     --concurrency=10 --batch=8 --rows=1000 --reset=true
   ```

## 사전에 알아둘 것

- 본 결과는 **AP-Seoul** 리전, **E5.Flex** / **A10** shape 기준. 다른 CPU 세대(E4, X9 등)로 옮기면 sweet spot 이 바뀝니다 — §6.4 의 결정 규칙 참고.
- PAIS 의 GPU 빌드는 2026-05-14 기준 **존재하지 않음** (Oracle 제품 갭). `gpu-index-26.1.0.0.0` 태그는 vector index service 용이지 임베딩 서비스가 아님. §11.3 row G 참고.
- BenchApp 은 `ORACLE_URL` / `ORACLE_USER` / `ORACLE_PWD` 환경변수 없이는 시작하지 않습니다. 자격증명 하드코딩을 막기 위한 의도된 동작입니다.

## 라이선스

문서 (`docs/`) 는 CC-BY-4.0. 코드 (`benchapp/`, `scripts/`) 는 Apache-2.0.
