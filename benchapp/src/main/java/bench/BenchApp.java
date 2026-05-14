package bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import oracle.ucp.jdbc.PoolDataSource;
import oracle.ucp.jdbc.PoolDataSourceFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.client.WebClient;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@SpringBootApplication
public class BenchApp implements CommandLineRunner {

    public static void main(String[] args) {
        SpringApplication.run(BenchApp.class, args);
    }

    @Bean
    PoolDataSource oraclePool() throws Exception {
        PoolDataSource pds = PoolDataSourceFactory.getPoolDataSource();
        pds.setConnectionFactoryClassName("oracle.jdbc.pool.OracleDataSource");
        // Required env: ORACLE_URL (jdbc:oracle:thin:@//<host>:1521/<service>), ORACLE_USER, ORACLE_PWD
        String url = System.getenv("ORACLE_URL");
        String user = System.getenv("ORACLE_USER");
        String pwd  = System.getenv("ORACLE_PWD");
        if (url == null || user == null || pwd == null) {
            throw new IllegalStateException("Set ORACLE_URL, ORACLE_USER, ORACLE_PWD env vars before running.");
        }
        pds.setURL(url);
        pds.setUser(user);
        pds.setPassword(pwd);
        pds.setInitialPoolSize(4);
        pds.setMinPoolSize(4);
        pds.setMaxPoolSize(64);
        pds.setConnectionPoolName("BENCH_POOL");
        return pds;
    }

    @Bean
    WebClient teiClient() {
        return WebClient.builder()
            .baseUrl(System.getenv().getOrDefault("TEI_URL", "http://localhost:8081"))
            .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
            .build();
    }

    @Override
    public void run(String... args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        int concurrency = Integer.parseInt(opts.getOrDefault("concurrency", "1"));
        int batch       = Integer.parseInt(opts.getOrDefault("batch", "1"));
        int rowsTarget  = Integer.parseInt(opts.getOrDefault("rows", "1000"));
        boolean reset   = Boolean.parseBoolean(opts.getOrDefault("reset", "true"));

        System.out.printf("=== bench start: concurrency=%d batch=%d rows=%d reset=%s ===%n",
            concurrency, batch, rowsTarget, reset);

        if (reset) wipeColumn();

        List<Row> rows = loadRows(rowsTarget);
        System.out.printf("loaded %d rows from DB%n", rows.size());

        long t0 = System.nanoTime();
        AtomicInteger done = new AtomicInteger();
        List<List<Row>> batches = chunk(rows, batch);

        // Per-request latency capture (synchronized list, fine for ~thousands of entries)
        List<long[]> samples = Collections.synchronizedList(new ArrayList<>(batches.size()));
        // each entry: [embedMs, dbMs, totalMs]

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Semaphore sem = new Semaphore(concurrency);
            List<Future<?>> futures = new ArrayList<>();
            for (List<Row> chunk : batches) {
                sem.acquire();
                futures.add(executor.submit(() -> {
                    try {
                        long[] s = embedAndStore(chunk);
                        samples.add(s);
                        done.addAndGet(chunk.size());
                    } catch (Exception e) {
                        System.err.println("err: " + e.getMessage());
                    } finally {
                        sem.release();
                    }
                }));
            }
            for (Future<?> f : futures) f.get();
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        double rps = rows.size() * 1000.0 / elapsedMs;
        System.out.printf("=== DONE: %d rows in %d ms = %.1f rps (%.2f ms/row) ===%n",
            rows.size(), elapsedMs, rps, elapsedMs / (double) rows.size());

        // Per-request latency stats (per BATCH call, not per row)
        printStats("embed (HTTP→TEI)", samples, 0, batch);
        printStats("db    (UPDATE)",    samples, 1, batch);
        printStats("total (per batch)", samples, 2, batch);

        // Verify in DB
        try (Connection c = oraclePool().getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT COUNT(*) FROM knowledge_base WHERE emb_e5 IS NOT NULL");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            System.out.printf("verify: %d rows have emb_e5 populated%n", rs.getInt(1));
        }

        System.exit(0);
    }

    void wipeColumn() throws Exception {
        try (Connection c = oraclePool().getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                     "UPDATE knowledge_base SET emb_e5 = NULL")) {
                int n = ps.executeUpdate();
                c.commit();
                System.out.printf("wiped emb_e5 on %d rows%n", n);
            }
        }
    }

    record Row(int id, String text) {}

    List<Row> loadRows(int limit) throws Exception {
        List<Row> out = new ArrayList<>();
        try (Connection c = oraclePool().getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT id, title || '. ' || content FROM knowledge_base " +
                 "WHERE ROWNUM <= ? ORDER BY id")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Row(rs.getInt(1), rs.getString(2)));
                }
            }
        }
        return out;
    }

    static <T> List<List<T>> chunk(List<T> in, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < in.size(); i += size) {
            out.add(in.subList(i, Math.min(i + size, in.size())));
        }
        return out;
    }

    long[] embedAndStore(List<Row> chunk) throws Exception {
        long tStart = System.nanoTime();

        // 1) call TEI /embed with the batch
        List<String> inputs = new ArrayList<>(chunk.size());
        for (Row r : chunk) {
            inputs.add("Instruct: Retrieve semantically similar text.\nQuery: " + r.text());
        }
        Map<String, Object> body = Map.of("inputs", inputs);
        long tEmbedStart = System.nanoTime();
        @SuppressWarnings("unchecked")
        List<List<Double>> vectors = teiClient().post()
            .uri("/embed")
            .bodyValue(body)
            .retrieve()
            .bodyToMono(List.class)
            .timeout(Duration.ofSeconds(60))
            .block();
        long tEmbedEnd = System.nanoTime();

        if (vectors == null || vectors.size() != chunk.size()) {
            throw new RuntimeException("embed returned " +
                (vectors == null ? "null" : vectors.size()) + " vectors for " + chunk.size() + " inputs");
        }

        // 2) bulk UPDATE into Oracle, one batch per chunk
        long tDbStart = System.nanoTime();
        try (Connection c = oraclePool().getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                     "UPDATE knowledge_base SET emb_e5 = TO_VECTOR(?) WHERE id = ?")) {
                for (int i = 0; i < chunk.size(); i++) {
                    Row r = chunk.get(i);
                    List<Double> v = vectors.get(i);
                    ps.setString(1, vectorToString(v));
                    ps.setInt(2, r.id());
                    ps.addBatch();
                }
                ps.executeBatch();
                c.commit();
            }
        }
        long tDbEnd = System.nanoTime();

        return new long[] {
            (tEmbedEnd - tEmbedStart) / 1_000_000,  // embed ms
            (tDbEnd    - tDbStart)    / 1_000_000,  // db ms
            (tDbEnd    - tStart)      / 1_000_000,  // total ms (per batch)
        };
    }

    static void printStats(String label, List<long[]> samples, int idx, int batch) {
        if (samples.isEmpty()) { System.out.printf("%s: (no samples)%n", label); return; }
        long[] arr = new long[samples.size()];
        for (int i = 0; i < samples.size(); i++) arr[i] = samples.get(i)[idx];
        java.util.Arrays.sort(arr);
        double sum = 0; for (long v : arr) sum += v;
        double mean = sum / arr.length;
        long min = arr[0];
        long max = arr[arr.length - 1];
        long p50 = arr[(int)(arr.length * 0.50)];
        long p90 = arr[(int)(arr.length * 0.90)];
        long p95 = arr[(int)(arr.length * 0.95)];
        long p99 = arr[Math.min(arr.length - 1, (int)(arr.length * 0.99))];
        System.out.printf("  %-22s n=%4d  min=%4d  p50=%5d  p90=%5d  p95=%5d  p99=%5d  max=%5d  mean=%6.1f ms  (per-batch, batch=%d)%n",
            label, arr.length, min, p50, p90, p95, p99, max, mean, batch);
    }

    static String vectorToString(List<Double> v) {
        StringBuilder sb = new StringBuilder(v.size() * 12);
        sb.append('[');
        for (int i = 0; i < v.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(v.get(i).toString());
        }
        sb.append(']');
        return sb.toString();
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (String a : args) {
            if (a.startsWith("--") && a.contains("=")) {
                String[] kv = a.substring(2).split("=", 2);
                m.put(kv[0], kv[1]);
            }
        }
        return m;
    }
}
