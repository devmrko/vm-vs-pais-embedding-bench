#!/bin/bash
# embed-pais-test 부트스트랩 — podman 설치까지만, PAIS 컨테이너는 user 가 SSH 후 직접 띄움
# PAIS 는 container-registry.oracle.com 에 Oracle 계정 podman login 이 필요해서
# cloud-init 단계에선 인증을 못 함. 여기까지만 자동화하고 다음은 README_PAIS.md 참고.
set -e

VCPU=$(nproc)
echo "vCPU detected: $VCPU"

sudo dnf install -y podman openssl >/dev/null 2>&1
sudo systemctl disable --now firewalld >/dev/null 2>&1 || true

mkdir -p /home/opc/pais
sudo chmod -R a+rwX /home/opc/pais

# 다음 단계 안내문
cat > /home/opc/NEXT_STEPS.md <<'EOF'
# Oracle PAIS 컨테이너 띄우기 — 여기서부터 수동

1. Oracle Container Registry 로그인 (Oracle SSO 계정 필요):

   sudo podman login container-registry.oracle.com

2. PAIS 셋업 스크립트 추출:

   cd /home/opc/pais
   IMAGEID=$(sudo podman create container-registry.oracle.com/database/private-ai:25.1.3.0.0)
   sudo podman cp $IMAGEID:/privateai/scripts/privateai-setup-25.1.3.0.0.zip .
   sudo podman rm $IMAGEID
   unzip privateai-setup-25.1.3.0.0.zip
   cd privateai-setup-25.1.3.0.0

3. quickStart.sh 실행 (가이드 따라 TLS / model 선택):

   sudo ./quickStart.sh

   - 번들 모델 중 e5-large 계열 선택
   - 포트는 기본 (443 TLS 또는 8080 평문 — 가이드 확인)

4. 헬스 체크:

   curl -k https://localhost/v1/embeddings -X POST \
     -H 'Content-Type: application/json' \
     -d '{"input":["hello world"], "model":"<bundled-model-name>"}'

5. 벤치 클라이언트는 origin VM 에서:

   PAIS_URL=https://<this-vm-private-ip>/v1/embeddings \
   java -jar build/libs/embed-bench-0.1.0.jar --client=pais --scenario=A
EOF

echo "bootstrap done on $(hostname). vCPU=$VCPU"
echo "Next: SSH in and follow /home/opc/NEXT_STEPS.md"
