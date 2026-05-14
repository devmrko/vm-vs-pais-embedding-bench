[← 이전: §4 시나리오](./04-scenarios.md) · [TOC](./README.md) · [다음: §6 메커니즘 →](./06-mechanism.md)

# §5. 그런데 동시성/Loom은 왜 큰 효과가 없었나

CPU 자체 호스팅 시나리오에서는 **클라이언트 동시성이 크게 의미가 없다**(서버가 막힘). 시나리오 A·B에서 c=1 → c=20으로 가도 1.08~1.17배 향상에 그친 이유.

단, **시나리오 C 이후 LB 구성에서는 c=2 → c=10에서 의미 있는 향상**(9.8 → 10.7 rps)이 있었음 — 여러 backend가 있을 때는 in-flight 요청 수를 늘려야 LB가 분산할 거리가 생기기 때문.

## 5.1 그럼에도 Loom을 쓴 이유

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

## 5.2 Python vs Java — 클라이언트 동시성 관점에서

> "이건 Python 으로 짜도 되지 않나?" 라는 질문이 자주 나온다. 짧은 답: **이번처럼 추론서버가 외부에 있고 클라이언트가 fan-out 만 한다면 어느 쪽으로도 동작은 한다.** 다만 동시성 모델의 결이 달라서 코드 모양과 운영 부담이 달라진다.

### (1) 작업의 본질 — I/O bound 인가, CPU bound 인가

| 단계 | 어디서 일어나는가 | bound | Python 적합도 | Java 적합도 |
|---|---|---|---|---|
| 텍스트 만들기, 요청 직렬화 | 클라이언트 | CPU (가벼움) | OK | OK |
| HTTP → TEI, 응답 대기 | 네트워크 + TEI 서버 | **I/O** | OK (asyncio/threading) | OK (Loom/Reactor) |
| 벡터 직렬화 후 JDBC UPDATE | 네트워크 + DB | **I/O** | 미묘 (드라이버 GIL 이슈) | OK |
| 임베딩 계산 자체 | TEI 컨테이너 (CPU/GPU) | CPU/메모리 대역폭 | **무관** (서버에서 함) | **무관** |

핵심: 클라이언트는 **fan-out + 결과 모으기** 만 하므로 I/O 가 주력이다. 진짜 무거운 일은 TEI 컨테이너가 한다.

### (2) 동시성 모델 비교

| 항목 | Python | Java (Loom 이후) |
|---|---|---|
| 진짜 멀티코어 병렬 | **GIL 때문에 제한**. 멀티코어 = `multiprocessing` 또는 `asyncio` + `aiohttp` | 진짜 OS 스레드 N개 → 진짜 N코어 활용 |
| 1만 동시 HTTP 호출 | `asyncio.gather(*[client.post(...) for x in inputs])` (이벤트 루프) | `executor.submit(...)` × 1만 (가상 스레드) |
| 동기 블로킹 코드 | I/O 시 GIL 풀려서 thread 100개까지는 OK, 그 이상은 무거움 | **카리어 스레드 양보**해서 5만 동시도 OK |
| async vs sync 코드 색깔 | `async def` / `await` 라는 "함수 색"이 전염됨 (color problem) | Loom 이후 **함수 색 없음** — 같은 코드가 sync 처럼 보이지만 안에서 양보 |
| JDBC 류 동기 라이브러리 | psycopg2/oracledb 는 sync. async 쓰려면 `aio*` 별도 드라이버 필요 | UCP/JDBC 그대로 → 가상스레드가 알아서 처리 |

### (3) 같은 일을 하는 코드 모양 비교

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

### (4) 처리율 차이가 나는 곳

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

### (5) 그래서 언제 어느 쪽?

| 상황 | 추천 |
|---|---|
| TEI/임베딩 서버를 **자기가 호스팅** + 클라이언트도 운영 | **Java + Loom** (이번 케이스) — 코드도 단순, 진단도 단단 |
| 단발성 ETL, 한 번 돌리고 끝 | **Python + asyncio** — 글루 코드 짜기 짧음 |
| OpenAI 같은 외부 API 만 호출 | 둘 다 OK. 팀 언어 따라 |
| 임베딩 *모델 자체* 를 클라이언트 안에서 돌림 (sentence-transformers 직접 import) | **Python 거의 강제** — 모델 생태계가 Python 중심. 단, 그 순간 GIL/멀티프로세스 이슈가 정면으로 옴. → 그래서 TEI 같은 별도 서버를 두는 패턴이 표준이 된 것 |
| Oracle DB 와 직접 묶어야 함 | **Java** — 드라이버 성숙도 압도적 |

> 한 줄 요약: 임베딩처럼 *서버가 따로 있고 클라이언트는 fan-out* 만 하는 워크로드는, **Loom 이후 Java 가 동시성 코드 가독성/멀티코어/진단** 면에서 우위. Python 은 *모델을 import 해서 쓸 때* 와 *글루 스크립트* 에서 강하다.

---

[← 이전: §4 시나리오](./04-scenarios.md) · [TOC](./README.md) · [다음: §6 메커니즘 →](./06-mechanism.md)
