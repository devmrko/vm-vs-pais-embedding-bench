[← 이전: §6 메커니즘](./06-mechanism.md) · [TOC](./README.md) · [다음: §8 비용표 →](./08-cost-summary.md)

# §7. 실전 권장 아키텍처

## 7.1 의사결정 트리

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

## 7.2 Java 클라이언트 패턴 (인라인 응답)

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

## 7.3 PL/SQL `DBMS_PARALLEL_EXECUTE` → LB 패턴 (배치)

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

[← 이전: §6 메커니즘](./06-mechanism.md) · [TOC](./README.md) · [다음: §8 비용표 →](./08-cost-summary.md)
