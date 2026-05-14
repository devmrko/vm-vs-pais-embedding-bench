#!/bin/bash
# 다음 번 데모/GPU 비교 때 5대 다시 만드는 스켈레톤.
# CPU 모드와 GPU 모드 둘 다 가능하도록 SHAPE 변수만 바꾸면 됨.
set -e

REGION=ap-seoul-1
COMPARTMENT=__FILL_ME__         # Your compartment OCID

# >>> Fill these from the OCI console before running <<<
SUBNET=__FILL_ME__              # Private subnet OCID inside the same VCN as the DB
IMAGE_OL8=__FILL_ME__           # Oracle Linux 8 image OCID
SSH_PUB=$(cat ~/.ssh/id_ed25519.pub 2>/dev/null || cat ~/.ssh/id_rsa.pub)

# 모드 선택
MODE="${1:-cpu}"   # cpu | gpu

if [ "$MODE" = "cpu" ]; then
  SHAPE=VM.Standard.E5.Flex
  SHAPE_CFG='{"ocpus":5,"memoryInGBs":20}'
  BOOTSTRAP=$(base64 < "$(dirname "$0")/bootstrap-cpu.sh")
elif [ "$MODE" = "gpu" ]; then
  SHAPE=VM.GPU.A10.1
  SHAPE_CFG=''                   # GPU shape 은 fixed
  IMAGE_OL8=__FILL_ME_GPU_IMAGE__  # GPU 이미지 OCID (driver 포함)
  BOOTSTRAP=$(base64 < "$(dirname "$0")/bootstrap-gpu.sh")
else
  echo "usage: $0 [cpu|gpu]"; exit 1
fi

for i in 1 2 3 4 5; do
  echo "=== launching embed-tei-$i ($MODE) ==="
  ARGS=(
    --region "$REGION"
    --compartment-id "$COMPARTMENT"
    --availability-domain "__FILL_ME__:AP-SEOUL-1-AD-1"
    --shape "$SHAPE"
    --subnet-id "$SUBNET"
    --image-id "$IMAGE_OL8"
    --display-name "embed-tei-$i"
    --hostname-label "embed-tei-$i"
    --assign-public-ip true
    --metadata "{\"ssh_authorized_keys\":\"$SSH_PUB\",\"user_data\":\"$BOOTSTRAP\"}"
    --wait-for-state RUNNING
  )
  [ -n "$SHAPE_CFG" ] && ARGS+=(--shape-config "$SHAPE_CFG")
  oci compute instance launch "${ARGS[@]}" \
    --query 'data.id' --raw-output
done
