[← 이전: 부록 A 용어 사전](./glossary.md) · [TOC](./README.md)

# 부록 B. VM 라이프사이클 (강연 데모용)

한 줄 요약:

```bash
# 일시 정지 (compute 과금 멈춤)
oci compute instance action --action SOFTSTOP --instance-id $VM_INSTANCE_ID --region $VM_REGION

# 다시 깨우기
oci compute instance action --action START --instance-id $VM_INSTANCE_ID --region $VM_REGION

# TEI 재기동 (rootful은 자동 시작 안 됨)
ssh opc@$VM_PUBLIC_IP 'sudo podman start tei-a tei-b nginx-lb'
```

분리 VM 5대도 동일 패턴, instance ID만 다름. 강연 끝나고 며칠 안 쓸 거면 SOFTSTOP, 영구 폐기는 terminate.

---

[← 이전: 부록 A 용어 사전](./glossary.md) · [TOC](./README.md)
