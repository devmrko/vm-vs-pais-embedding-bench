[TOC](./README.md) · [다음: §2 실험 설계 →](./02-design.md)

# §1. 왜 이 문제가 까다로운가 (배경)

## 1.1 임베딩이라는 작업이 무엇인가

"이 문장의 의미를 1024개의 숫자로 바꿔라" 가 임베딩이다. 의미가 비슷한 두 문장은 1024차원 공간에서 가까이 있고, 다른 두 문장은 멀리 있다. RAG, 의미 검색, 추천 등 모든 LLM 응용의 첫 단계.

이 변환은 **transformer 신경망**으로 한다. 우리가 쓰는 `multilingual-e5-large-instruct`는

- 약 5.6억 개의 학습된 파라미터(가중치)를 가지고 있고
- 가중치 자체로만 **2.2 GB** 의 메모리를 차지한다 (FP32 기준)
- 입력 텍스트 한 건 처리할 때마다 **이 2.2 GB를 한 번 훑어서 곱셈·덧셈** 한다

## 1.2 CPU 임베딩의 본질

GPU에서는 이 작업이 빠르다. GPU의 메모리(HBM)는 800 GB/s 같은 광대역 메모리다. CPU의 메모리(DDR5)는 그보다 한참 느린 100~200 GB/s 정도. 따라서 CPU에서 transformer를 돌리면 **계산이 느린 게 아니라 가중치를 읽어오는 게 느려서** 막힌다. 이걸 *memory-bound* 라고 부른다.

이게 핵심이다. 코어 수가 아니라 메모리 대역폭이 성능을 결정한다는 사실이 이 문서 전체의 출발점.

## 1.3 그런데 왜 자체 호스팅을 고려하나

- **API 호출 단가가 부담**: OCI Generative AI cohere.embed-v4는 호출당 과금. 100만 건 일괄 적재하면 누적 비용이 빠르게 올라감.
- **데이터를 외부로 보내고 싶지 않음**: 컴플라이언스, 사내 정책.
- **응답 시간을 통제하고 싶음**: SaaS API는 가끔 갑자기 느려진다.

대안이 **자체 호스팅 TEI** (Text Embeddings Inference)이다. HuggingFace에서 공개한 오픈소스 임베딩 추론 서버로,

- **Rust + ONNX Runtime** 으로 구현되어 있어 같은 모델을 Python으로 돌릴 때보다 훨씬 빠르고 메모리 효율적
- `intfloat/multilingual-e5-large-instruct` 같은 모델 ID만 주면 자동으로 HuggingFace에서 가중치를 받아 바로 서비스
- HTTP API: `POST /embed`에 `{"inputs": ["text1", "text2", ...]}` 보내면 1024차원 벡터들이 JSON으로 돌아옴
- `podman run -d --name tei -p 8080:8080 -v cache:/data ghcr.io/huggingface/text-embeddings-inference:cpu-1.7 --model-id ...` 한 줄로 띄움
- BERT/RoBERTa/E5/GTE/Jina 등 대부분의 인코더 임베딩 모델 지원
- GPU 빌드(`:latest`)와 CPU 빌드(`:cpu-*`)가 분리됨. 이 문서는 모두 CPU 빌드

쉽게 말하면 **"임베딩 모델을 띄우는 가장 표준적인 컨테이너"** 이고, 이 문서의 모든 측정은 이 TEI를 어떻게 배치하느냐(VM 1대? N대? 컨테이너 1개? 여러 개?)에 대한 것이다.

문제는 **CPU에서 TEI를 어떻게 잘 띄우느냐**가 직관과 어긋난다는 것. 그걸 측정한 결과가 이 문서다.

---

[TOC](./README.md) · [다음: §2 실험 설계 →](./02-design.md)
