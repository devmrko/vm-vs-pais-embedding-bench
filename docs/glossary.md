[← 이전: §11 PAIS](./10-pais.md) · [TOC](./README.md) · [다음: 부록 B VM 라이프사이클 →](./vm-lifecycle.md)

# 부록 A. 용어 사전

본문에 나오는 용어 중 익숙하지 않을 수 있는 것들을 분야별로 정리. 가나다순이 아니라 **개념별 묶음**으로 배치해서 한 주제를 읽으면 인접 개념도 자연스럽게 따라오게 함.

## A-1. 임베딩 / ML 모델 관련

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

## A-2. 추론 서버 관련

- **TEI (Text Embeddings Inference)**: HuggingFace의 오픈소스 임베딩 추론 서버. Rust + ONNX Runtime, 컨테이너 한 줄로 실행. `POST /embed` HTTP API. 이 문서의 모든 측정 대상.
- **inference (추론)**: 학습된 모델로 새 입력에 대한 출력을 계산하는 것. "학습"의 반대.
- **batch**: 한 번의 추론 호출에 여러 입력을 묶어서 보내는 것. 같은 가중치를 한 번 메모리에서 읽으면서 N개 입력을 동시 처리하므로 효율적. 단, batch가 너무 크면 메모리·latency 부담.
- **OpenMP**: C/C++에서 흔히 쓰는 멀티코어 병렬화 라이브러리. `RAYON_NUM_THREADS`/`OMP_NUM_THREADS` 환경변수로 사용할 스레드 수 지정. fork-join 모델 — 한 행렬 곱 시작할 때 N 스레드 깨우고, 끝나면 모두 동기화.
- **GEMM (General Matrix Multiply)**: 행렬 곱 표준 연산 (BLAS의 핵심). transformer FFN의 거의 모든 연산이 GEMM. CPU에서 잘 튜닝된 GEMM 라이브러리(MKL, OpenBLAS)가 성능을 좌우.
- **AVX-512 / SIMD**: 한 명령어로 여러 데이터를 동시 처리하는 CPU 확장 (AVX-512는 한 번에 16개 FP32). transformer 추론 가속의 핵심.

## A-3. 하드웨어 / CPU / 메모리

- **OCPU vs vCPU**: OCI에서 OCPU = 물리 코어 1개 = vCPU 2개 (SMT/하이퍼스레드 페어). 이 문서에서 "10 OCPU"는 "20 vCPU"와 같은 말.
- **EPYC Genoa**: AMD의 4세대 EPYC 서버 CPU 코드명 (Zen 4 아키텍처). OCI VM.Standard.E5는 이 CPU 사용. AVX-512 지원.
- **SMT / 하이퍼스레딩**: 한 물리 코어에서 2개의 논리 스레드를 동시에 돌리는 기술. Memory-bound 워크로드는 별 효과 없음(같은 BW 공유).
- **DRAM / DDR5 / HBM / GDDR6**: 컴퓨터 메모리 종류. DDR5는 일반 서버 RAM(80~250 GB/s), GDDR6는 미들레인지 GPU 메모리(예: A10 = 600 GB/s), HBM3는 최상위 GPU 메모리(예: H100 = 3,350 GB/s).
- **메모리 대역폭(memory bandwidth)**: CPU와 DRAM 사이 데이터 전송 최대 속도. 단위 GB/s. 코어 수를 늘려도 함께 늘지 않음. EPYC Genoa 단일 NUMA node 기준 200~250 GB/s.
- **메모리 컨트롤러(memory controller)**: CPU 안에 있는 DRAM 접근 관리 회로. 소켓당 1개 또는 NUMA node당 1개. 모든 코어의 메모리 요청이 여기 큐에 모임.
- **L1/L2/L3 cache**: CPU 코어 가까이에 있는 빠른 메모리 계층. L1(코어당, ~수십 KB) → L2(코어당, ~수 MB) → L3(공유, ~수십 MB). e5-large 가중치 2.2 GB는 L3에 들어가지 않음 — 매번 DRAM에서 읽어야 함.
- **NUMA (Non-Uniform Memory Access)**: 큰 서버에 메모리 컨트롤러가 여러 개 있고, 코어가 자기 NUMA node 메모리에 접근하는 게 빠르고 다른 node 메모리는 느린 구조. 클라우드 VM은 보통 한 NUMA node 안에 배치.

## A-3.5. GPU 관련 (시나리오 G)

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

## A-4. 컨테이너 / 리눅스 격리

- **container**: 같은 OS 커널을 공유하면서 namespace + cgroup으로 프로세스를 격리하는 단위. VM보다 가볍고 빠름.
- **podman / docker**: 컨테이너 실행 도구. podman은 daemonless이고 rootless 모드를 더 깔끔하게 지원.
- **cgroup (control group)**: 리눅스 커널의 자원 제어 메커니즘. CPU 시간, 메모리 사이즈, IO 등을 프로세스 그룹별로 제한.
- **cpuset**: cgroup 중 코어 배정 항목. `--cpuset-cpus 0-9`로 컨테이너가 쓸 수 있는 코어 번호를 강제. CPU 시간은 격리하지만 메모리 대역폭은 격리 못 함.
- **namespace**: 리눅스 커널이 PID/network/mount/user 등을 프로세스별로 분리해 보여주는 메커니즘.
- **rootless vs rootful podman**: rootless는 일반 사용자 권한, 보안 강함. rootful은 root 권한, cpuset 같은 기능 완전 사용. `loginctl enable-linger`로 rootless도 SSH 끊겨도 살아있게 만들 수 있음.
- **OOM (Out Of Memory) kill**: 메모리 한도 초과 시 커널이 프로세스를 강제 종료.

## A-5. 스케일링 용어

- **vertical scale (스케일 업)**: 한 대의 서버를 더 큰 사양으로 키움. CPU 더 많이, RAM 더 많이.
- **horizontal scale (스케일 아웃)**: 같은 사양 서버를 N대로 늘리고 LB로 묶음.
- **replica**: 같은 역할을 하는 인스턴스. 같은 박스 안 컨테이너 replica일 수도, 다른 VM의 replica일 수도 있음.
- **load balancer (LB)**: 여러 backend 중 하나를 골라 요청을 분배. nginx/haproxy/OCI LB 등. 보통 round-robin, least-conn, IP hash 등 알고리즘 선택 가능.
- **upstream / backend**: LB 뒤에 실제로 일하는 서버들. nginx에서는 `upstream { server ...; }` 블록으로 정의.
- **keepalive (HTTP)**: TCP 연결을 한 번 만들고 여러 HTTP 요청에 재사용. 매번 TCP+TLS 핸드셰이크 안 해도 되어 빠름. nginx upstream에서 `keepalive 64;`로 풀 사이즈 지정.
- **in-flight (요청)**: 클라이언트가 보냈지만 응답을 아직 못 받은 진행 중 요청 수.
- **queue saturation (큐 포화)**: 처리 속도보다 들어오는 요청이 많아져서 큐가 한계에 도달, 일부 요청이 timeout으로 실패하는 상태.
- **silent fail**: 예외가 발생했지만 로그/상태로 노출되지 않아 보통은 모르고 지나가는 실패. 운영 함정.

## A-6. Java / 클라이언트

- **Spring Boot**: Java 진영의 표준 애플리케이션 프레임워크. 한 줄로 웹/배치 앱 시작.
- **WebClient**: Spring의 비동기 HTTP 클라이언트. 옛 RestTemplate의 후속. Reactive 또는 Loom 모두와 호환.
- **Reactive (Mono/Flux)**: 비동기·논블로킹 스트림을 다루는 프로그래밍 모델 (Project Reactor 라이브러리). Loom 이전엔 동시성 처리의 표준이었지만 코드가 복잡함.
- **Project Loom / 가상 스레드 (virtual thread)**: JDK 21+ 표준 기능. OS 스레드보다 천 배 가벼운 스레드를 5만 개 띄워도 됨. JDBC/HTTP block 시 자동 양보. Reactive 코드 안 짜도 동기 코드로 고동시성 처리 가능.
- **JDBC**: Java의 표준 DB 인터페이스. Oracle 드라이버는 ojdbc11(JDK 11+ 호환)이 최신.
- **UCP (Universal Connection Pool)**: Oracle JDBC 커넥션 풀. ojdbc와 함께 쓰면 connection 재사용·로드밸런싱·FCF(Fast Connection Failover) 같은 기능 제공.
- **Semaphore**: Java 표준 동시성 도구. N개의 권한 토큰을 가지고 `acquire`/`release`로 동시 실행 수를 제한.

## A-7. Oracle DB 관련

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

## A-8. OCI / 클라우드 / 네트워크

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

## A-9. 측정 용어

- **rps (requests per second)**: 처리율 단위. 이 문서에서는 "초당 처리한 행 수"와 같은 뜻.
- **latency**: 한 요청 처리에 걸린 시간 (ms 단위).
- **throughput**: 단위 시간당 처리량. rps와 비슷한 의미.
- **wall-clock**: 실제 흐른 시간 (CPU 시간이 아닌). 100행을 wall-clock 10초에 처리 = 10 rps.
- **percentile (p50/p90/p95/p99)**: 분포 통계. 100개 측정값 중 작은 순으로 50번째 = p50(중앙값), 90번째 = p90, ..., 99번째 = p99(상위 1% 진입선). p99는 사용자 경험의 worst case 측정에 자주 씀.

## A-10. 운영 / 배포 / 보안 환경 용어

[§11](./10-pais.md) 의 PAIS 비교에서 자주 나오는 운영·정책 쪽 용어. 인프라 기술 자체보다 **"누가 어디에서 어떤 규정 안에서 돌리는가"** 의 문제.

- **on-prem (on-premise, 온프레미스)**: 클라우드(AWS/OCI/Azure)가 아닌 **자체 데이터센터·사내 서버실**에 직접 하드웨어를 두고 운영하는 방식. 반대말은 cloud-hosted. 회사 정책상 데이터를 외부 클라우드에 못 올리거나, 기존 자산을 그대로 활용해야 할 때 선택. 본 리포트의 OCI VM 셋업은 cloud-hosted 지만, PAIS 자체는 **on-prem 으로도 동일하게 돌아감**.

- **air-gap (에어갭, 망분리)**: 보안·규제 때문에 *물리적으로 인터넷에 연결되지 않은* 네트워크 환경. "공기로 분리되어 있다"는 비유적 표현. 외부망과 케이블·무선 어떤 연결도 없음. 흔한 사례:
  - 정부·국방 사내망 (기밀 자료 다룸)
  - 금융권 일부 시스템 (망분리법, 금융보안원 규정)
  - 의료기관 PACS·EMR (환자정보보호)
  - 산업제어시스템 (SCADA, OT)

  air-gap 환경의 핵심 제약 = **외부 인터넷 호출이 일절 불가**. 그래서 모델을 Hugging Face 같은 외부에서 download 받는 방식의 TEI 는 그대로는 못 씀 → 별도 PC 에서 모델 파일 다운받아 USB·내부 망으로 옮겨야 함. 반면 PAIS 는 컨테이너 이미지 안에 모델 6개가 사전 번들 되어 있어 인터넷 없이 바로 동작. **운영·컴플라이언스 관점에서 PAIS 의 가장 큰 차별점 중 하나.**

- **RAG (Retrieval-Augmented Generation, 검색 증강 생성)**: LLM 의 한계(학습 시점 이후 정보 모름, 사내 데이터 모름, hallucination)를 보완하는 패턴. 순서: (1) 사용자 질문을 임베딩으로 변환, (2) 벡터 DB 에서 의미 가까운 문서 N 개 검색, (3) 그 문서들을 컨텍스트로 LLM 프롬프트에 넣음, (4) LLM 이 그 자료 기반으로 답변. **임베딩은 (1)·(2)의 핵심 부품** — 그래서 본 리포트 같은 임베딩 벤치가 의미를 가진다. "ChatGPT 가 우리 회사 매뉴얼 보고 답해주게 하기" 같은 응용의 표준 아키텍처.

- **EULA (End User License Agreement, 최종사용자 사용권 계약)**: 소프트웨어·이미지 사용 전에 사용자가 동의해야 하는 라이선스 약관. Oracle Container Registry 의 PAIS 이미지는 *podman login 인증과 별개로* 웹 콘솔에서 EULA 를 한 번 클릭 동의해야만 pull 가능. "access denied" 에러의 가장 흔한 원인이 이 단계 누락. [§11.4 Phase 0-2](./10-pais.md) 의 핵심 함정.

- **컴플라이언스 (compliance, 규제 준수)**: 산업·국가별 데이터·보안 규제 (GDPR, 개인정보보호법, 망분리, HIPAA, 금융보안 등) 를 만족하면서 시스템을 운영하는 것. "기능적으로 되는가" 와 별개로 "**법적으로 허용되는가**" 의 문제. air-gap·on-prem·EULA 같은 항목이 컴플라이언스 결정에서 자주 등장. 임베딩 워크로드에선 *데이터가 어디로 흘러가는가* 가 핵심 — OpenAI API 외부 호출이 금지된 환경에선 자체 호스팅(TEI/PAIS) 필수.

- **traffic spike (트래픽 급증)**: 평소 RPS 의 수배~수십배 트래픽이 짧은 시간에 몰리는 현상. 예: 뉴스레터 발송 직후, 이벤트 시작 시각, 또는 batch job 동시 실행. cold start 가 느린 GPU 서버는 spike 발생 후 새 인스턴스를 띄워도 모델 로드에 1분 걸려서 그 사이 요청이 다 실패할 수 있음. 그래서 보통 "**미리 띄워두기**" + 약간의 over-provisioning 으로 대응.

- **무중단 전환 (seamless migration)**: 서비스를 멈추지 않고 백엔드를 갈아끼우는 것. PAIS 가 OpenAI API 호환이라 의미가 큰 이유 = 같은 클라이언트 코드로 **자체 호스팅 PAIS ↔ OCI GenAI 관리형 서비스 ↔ OpenAI 공식 API** 사이를 endpoint URL 만 바꿔서 옮길 수 있음. TEI 는 고유 API 라 그 경로가 막힘.

- **SPOF (Single Point Of Failure, 단일 장애점)**: 그 컴포넌트 하나가 죽으면 시스템 전체가 멈추는 지점. 시나리오 G 의 GPU A10 1대 구성이 SPOF — 다중화 하려면 GPU 2대 이상 + LB 필요. CPU 5대 클러스터(시나리오 F)는 1대 죽어도 80% 처리율 유지.

- **idle 비용 (idle cost)**: 트래픽이 없어도 인스턴스를 띄워두기만 해도 발생하는 시간당 과금. GPU A10 = $2/h 이므로 트래픽 없는 새벽에도 켜두면 하루 $48 소진. 절약하려면 traffic spike 대응 능력을 포기하고 stop/start 사이클을 도입해야 함.

---

[← 이전: §11 PAIS](./10-pais.md) · [TOC](./README.md) · [다음: 부록 B VM 라이프사이클 →](./vm-lifecycle.md)
