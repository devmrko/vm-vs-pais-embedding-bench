[← 이전: §8 비용표](./08-cost-summary.md) · [TOC](./README.md) · [다음: §11 PAIS →](./10-pais.md)

# §10. 재현 명령

## 10.1 환경 변수

```bash
source .embed-vm.env   # gitignored — sample below
# VM_INSTANCE_ID, VM_PUBLIC_IP, VM_REGION, COMPARTMENT, SUBNET, IMAGE 등이 정의됨
#
# .embed-vm.env example:
#   VM_PUBLIC_IP=<public-ip>
#   COMPARTMENT=<your-compartment-ocid>
#   SUBNET=<your-subnet-ocid>
#   IMAGE=<ol8-image-ocid>
```

## 10.2 시나리오 C (단일 박스 2 cpuset replica)

[§4.3](./04-scenarios.md) podman run 두 줄과 nginx config 그대로 실행. 벤치 클라이언트:

```bash
ssh opc@$VM_PUBLIC_IP
cd /home/opc/embed-bench
ORACLE_URL="jdbc:oracle:thin:@//<db-private-ip>:1521/<your-pdb-service>" \
ORACLE_USER=<schema-user> \
ORACLE_PWD=<schema-pwd> \
TEI_URL="http://localhost:8081" \
java --enable-preview -jar build/libs/embed-bench-0.1.0.jar \
  --concurrency=10 --batch=8 --rows=1000 --reset=true
```

## 10.3 시나리오 F (5 × 5 OCPU 분리 VM)

```bash
# OCI CLI로 VM 5대 launch (shape-config = 5 OCPU, 30 GB)
# NOTE: memoryInGBs:30 은 OCI 기본 ratio(6 GB/OCPU) 그대로. 임베딩 워크로드 실제 필요량은 ~6–8 GB ([§6.3](./06-mechanism.md) 참고).
# RAM 양은 처리율과 무관 — OOM 만 피하면 끝. 더 줄이고 싶다면 8~16 GB 로 내려도 무방.
for i in 1 2 3 4 5; do
  oci compute instance launch \
    --availability-domain "<AD-name>:AP-SEOUL-1-AD-1" \
    --compartment-id $COMPARTMENT --shape VM.Standard.E5.Flex \
    --shape-config '{"ocpus":5,"memoryInGBs":30}' \
    --image-id $IMAGE --subnet-id $SUBNET \
    --display-name "embed-tei-$i" \
    --metadata "{\"ssh_authorized_keys\":\"$(cat sshkey.pub)\"}" \
    --wait-for-state RUNNING &
done
wait

# 각 VM에서 podman + TEI 부트스트랩 (bootstrap.sh 참고)
# nginx upstream에 5개 사설 IP 등록 ([§4.6](./04-scenarios.md) 참고)

# 벤치
ORACLE_URL="..." TEI_URL="http://localhost:8081" \
java --enable-preview -jar build/libs/embed-bench-0.1.0.jar \
  --concurrency=20 --batch=8 --rows=1000 --reset=true
```

## 10.4 시나리오 G (GPU A10)

```bash
# 0) quota 확인 (default 0 일 수 있음)
oci limits value list --compartment-id $TENANCY --service-name compute \
  --region ap-seoul-1 --query 'data[?contains(name,`a10`)]'

# 1) GPU 이미지 OCID (OL 8.10 GPU pre-installed driver)
oci compute image list --region ap-seoul-1 \
  --compartment-id $TENANCY --operating-system "Oracle Linux" \
  --shape VM.GPU.A10.1 --sort-by TIMECREATED --sort-order DESC \
  --query 'data[?contains("display-name",`8.10`) && contains("display-name",`GPU`)] | [0].id' \
  --raw-output

# 2) launch (private subnet, public IP)
oci compute instance launch --region ap-seoul-1 \
  --availability-domain "<AD-name>:AP-SEOUL-1-AD-1" \
  --compartment-id $COMPARTMENT \
  --shape VM.GPU.A10.1 \
  --subnet-id $SUBNET --image-id $GPU_IMAGE \
  --display-name embed-tei-a10 --hostname-label embed-tei-a10 \
  --assign-public-ip true \
  --metadata "{\"ssh_authorized_keys\":\"$(cat sshkey.pub)\"}" \
  --wait-for-state RUNNING

# 3) 부팅 후 podman + nvidia-container-toolkit 설치
ssh opc@$GPU_PUBLIC_IP <<'EOF'
sudo dnf install -y podman nvidia-container-toolkit
sudo nvidia-ctk cdi generate --output=/etc/cdi/nvidia.yaml
sudo systemctl disable --now firewalld
mkdir -p /home/opc/hf-cache && sudo chmod -R a+rwX /home/opc/hf-cache
sudo podman pull ghcr.io/huggingface/text-embeddings-inference:86-1.7
sudo podman run -d --name tei \
  --device nvidia.com/gpu=all --security-opt=label=disable \
  -p 8080:8080 -v /home/opc/hf-cache:/data \
  ghcr.io/huggingface/text-embeddings-inference:86-1.7 \
  --model-id intfloat/multilingual-e5-large-instruct \
  --port 8080 --max-batch-tokens 16384 --max-client-batch-size 256
EOF

# 4) sweep (origin VM 에서)
TEI_URL=http://$GPU_PRIVATE_IP:8080 \
ORACLE_URL="jdbc:oracle:thin:@//<db-private-ip>:1521/<your-pdb-service>" \
ORACLE_USER=<schema-user> ORACLE_PWD=<schema-pwd> \
for B in 1 8 32 128; do for C in 1 5 20 50; do
  java --enable-preview -jar build/libs/embed-bench-0.1.0.jar \
    --concurrency=$C --batch=$B --rows=1000 --reset=true | grep -E "DONE|embed|db|total|verify"
done; done

# 5) 끝나면 즉시 terminate (시간당 $2)
oci compute instance terminate --instance-id $A10_OCID \
  --region ap-seoul-1 --force --preserve-boot-volume false
```

## 10.5 시나리오 D (PL/SQL 병렬)

[§7.3](./07-architecture.md)의 SQL 블록을 본인 스키마(예: `VECDEMO`)에서 실행:

```bash
sqlplus <user>/<password>@//<db-private-ip>:1521/<your-pdb-service>
```

소스 (Java 클라이언트): `benchapp/`
GPU sweep raw output: 본인 환경에서 `recreate.sh gpu` 돌린 후 생성
재현 스크립트: `scripts/recreate.sh gpu`

---

[← 이전: §8 비용표](./08-cost-summary.md) · [TOC](./README.md) · [다음: §11 PAIS →](./10-pais.md)
