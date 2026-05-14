#!/bin/bash
# embed-tei-a10 부트스트랩 (GPU 빌드)
# 전제: NVIDIA GPU shape (예: VM.GPU.A10.1) + Oracle-Linux-8.10-Gen2-GPU 이미지.
# OCI GPU 이미지에는 driver 만 있고 podman 은 없으므로 직접 설치한다.
# 2026-05-09 실측: 이 스크립트로 부팅 후 약 75초 만에 첫 임베딩 응답.
set -e

# 1) 드라이버 확인 (이미지에 사전 설치되어 있어야 함)
nvidia-smi -L || { echo "FATAL: GPU/driver 보이지 않음. GPU 이미지인지 확인"; exit 1; }

# 2) podman + nvidia container toolkit 설치
sudo dnf install -y podman nvidia-container-toolkit
sudo systemctl disable --now firewalld 2>/dev/null || true

# 3) CDI spec 생성 (--device nvidia.com/gpu=all 가 동작하려면 필수)
sudo nvidia-ctk cdi generate --output=/etc/cdi/nvidia.yaml

# 4) HF cache
mkdir -p /home/opc/hf-cache
sudo chmod -R a+rwX /home/opc/hf-cache

# 5) TEI GPU 이미지 (CUDA build)
# 태그 종류: 89-1.7 (Ada/L40), 86-1.7 (Ampere/A100/A10), 80-1.7 (A100), turing-1.7 (T4)
TEI_IMG="ghcr.io/huggingface/text-embeddings-inference:86-1.7"
sudo podman pull $TEI_IMG
sudo podman rm -f tei 2>/dev/null || true

# 6) GPU container 기동
# 주의: --max-client-batch-size 기본 32. ETL 에서 batch=128 등 쓰려면 명시.
sudo podman run -d --name tei \
  --device nvidia.com/gpu=all \
  --security-opt=label=disable \
  -p 8080:8080 \
  -v /home/opc/hf-cache:/data \
  $TEI_IMG \
  --model-id intfloat/multilingual-e5-large-instruct \
  --port 8080 \
  --max-batch-tokens 16384 \
  --max-client-batch-size 256 \
  --max-concurrent-requests 512

echo "bootstrap done on $(hostname). 모델 download + GPU upload 약 60~90초."
echo "확인: curl -s http://localhost:8080/info | python3 -m json.tool"
echo "실측 결과 (multilingual-e5-large-instruct, FP16):"
echo "  batch=8 c=50: 675 rps, batch=1 c=1: 131 rps (p50 6ms)"
