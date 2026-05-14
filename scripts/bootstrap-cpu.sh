#!/bin/bash
# embed-tei-N 부트스트랩 (CPU 빌드, podman rootful)
# 5 OCPU = 10 vCPU 기준. 더 작거나 큰 VM이면 RAYON/OMP 값 조정.
set -e

VCPU=$(nproc)
echo "vCPU detected: $VCPU"

sudo dnf install -y podman >/dev/null 2>&1
sudo systemctl disable --now firewalld >/dev/null 2>&1 || true

mkdir -p /home/opc/hf-cache
sudo chmod -R a+rwX /home/opc/hf-cache

sudo podman pull ghcr.io/huggingface/text-embeddings-inference:cpu-1.7 >/dev/null 2>&1
sudo podman rm -f tei >/dev/null 2>&1 || true

sudo podman run -d --name tei \
  -p 8080:8080 \
  -v /home/opc/hf-cache:/data:Z \
  -e RAYON_NUM_THREADS=$VCPU \
  -e OMP_NUM_THREADS=$VCPU \
  ghcr.io/huggingface/text-embeddings-inference:cpu-1.7 \
  --model-id intfloat/multilingual-e5-large-instruct \
  --port 8080 \
  --tokenization-workers $VCPU >/dev/null

echo "bootstrap done on $(hostname). vCPU=$VCPU"
echo "model warm-up takes ~60s. check: curl http://localhost:8080/health"
