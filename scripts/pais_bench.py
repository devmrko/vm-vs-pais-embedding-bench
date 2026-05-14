#!/usr/bin/env python3
"""Embed-only throughput tester for PAIS, mirroring BenchApp Scenario A shape.

Concurrency = inflight virtual threads (semaphore).
Batch = number of inputs per HTTP request.
Total work = rows / batch HTTP calls.

Run on the PAIS VM itself (localhost:8080), or from elsewhere with --url.
"""
import argparse, json, time, urllib.request, urllib.error, statistics, threading
from concurrent.futures import ThreadPoolExecutor, as_completed

SAMPLE_TEXTS = [
    "Oracle Database introduces native vector search in 23ai, enabling RAG workflows without external vector stores.",
    "Hugging Face Text Embeddings Inference (TEI) is a high-performance toolkit for serving open-source embedding models.",
    "The multilingual-e5-large model produces 1024-dimensional dense embeddings from up to 512 tokens of input text.",
    "On CPU, transformer inference is memory-bandwidth bound rather than compute bound due to low arithmetic intensity.",
    "OCI E5.Flex instances allow flexible OCPU and memory ratios for cost-tuned compute workloads.",
    "Vector indexes in Oracle 23ai support HNSW and IVF, enabling sub-100ms similarity search at scale.",
    "Private AI Services Container packages embedding inference in a self-hosted, OpenAI-compatible REST API.",
    "ONNX Runtime applies graph optimizations and operator fusion to accelerate transformer inference on CPU.",
    "Loom virtual threads in Java 21 enable massive concurrency for I/O-bound workloads without OS thread overhead.",
    "Memory bandwidth scales sublinearly with core count on shared DDR5 controllers, capping multi-instance gains.",
]

def make_inputs(n):
    """Return n inputs, cycled from samples, formatted like the original bench."""
    out = []
    for i in range(n):
        t = SAMPLE_TEXTS[i % len(SAMPLE_TEXTS)]
        out.append(f"Instruct: Retrieve semantically similar text.\nQuery: {t}")
    return out

def call_embed(url, model, inputs, timeout=60):
    body = json.dumps({"model": model, "input": inputs}).encode()
    req = urllib.request.Request(url, data=body,
        headers={"Content-Type": "application/json"}, method="POST")
    t0 = time.perf_counter_ns()
    with urllib.request.urlopen(req, timeout=timeout) as r:
        data = json.loads(r.read())
    t1 = time.perf_counter_ns()
    if "data" not in data or len(data["data"]) != len(inputs):
        raise RuntimeError(f"bad response: got {len(data.get('data', []))} for {len(inputs)} inputs")
    dim = len(data["data"][0]["embedding"])
    return (t1 - t0) / 1e6, dim  # latency ms

def pct(xs, p):
    if not xs: return 0
    s = sorted(xs); i = min(len(s) - 1, int(len(s) * p))
    return s[i]

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8080/v1/embeddings")
    ap.add_argument("--model", default="multilingual-e5-large")
    ap.add_argument("--concurrency", type=int, default=20)
    ap.add_argument("--batch", type=int, default=8)
    ap.add_argument("--rows", type=int, default=200)
    ap.add_argument("--timeout", type=int, default=60)
    args = ap.parse_args()

    rows = make_inputs(args.rows)
    # Chunk into batches
    batches = [rows[i:i+args.batch] for i in range(0, len(rows), args.batch)]
    print(f"=== bench: url={args.url} model={args.model} concurrency={args.concurrency} batch={args.batch} rows={len(rows)} batches={len(batches)} ===")

    latencies = []
    errors = []
    lat_lock = threading.Lock()

    def task(chunk):
        try:
            ms, dim = call_embed(args.url, args.model, chunk, timeout=args.timeout)
            with lat_lock:
                latencies.append(ms)
            return dim
        except Exception as e:
            with lat_lock:
                errors.append(str(e))
            return None

    t0 = time.perf_counter()
    with ThreadPoolExecutor(max_workers=args.concurrency) as ex:
        futures = [ex.submit(task, ch) for ch in batches]
        for f in as_completed(futures):
            f.result()
    elapsed = time.perf_counter() - t0

    ok = len(latencies)
    completed_rows = ok * args.batch
    rps = completed_rows / elapsed if elapsed > 0 else 0
    print(f"=== DONE: {completed_rows} rows in {elapsed*1000:.0f} ms = {rps:.2f} rps ===")
    if latencies:
        print(f"  per-batch latency  n={ok}  min={min(latencies):.0f}  p50={pct(latencies,0.50):.0f}  p90={pct(latencies,0.90):.0f}  p95={pct(latencies,0.95):.0f}  p99={pct(latencies,0.99):.0f}  max={max(latencies):.0f}  mean={statistics.mean(latencies):.1f} ms  (batch={args.batch})")
    if errors:
        print(f"  errors: {len(errors)}  first: {errors[0][:120]}")

if __name__ == "__main__":
    main()
