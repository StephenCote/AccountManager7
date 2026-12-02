# syntax=docker/dockerfile:1
# ============================================================================
#  AM7 Python media/AI sidecars: embed, tag, face, tts, wordscore.
#
#  One file, one build TARGET per service. Built by docker-compose.test.yml
#  (profiles embed / tag / face / tts / wordscore; `./am7-docker-up.sh --pysvc`
#  for all five). Build context is this directory; the scripts are COPYed
#  unchanged from src/Tools through the named build context `tools`
#  (compose additional_contexts), so the containers run exactly the code the
#  systemd units ran. By hand:
#    docker build --build-context tools=src/Tools --target embed src/docker/pysvc
#
#  TARGET HOST: the DGX Spark - linux/arm64, GB10, CUDA 13. Every base image and
#  wheel here must resolve for aarch64:
#   - python:3.12-slim-bookworm publishes linux/arm64.
#   - torch/torchvision/torchaudio come from TORCH_INDEX. The default is the
#     cu130 index (the one Tools/tagger/setup.sh already uses on the Spark).
#     It ships manylinux aarch64 CUDA wheels whose CUDA runtime arrives as pip
#     nvidia-* packages, so no CUDA base image is needed. The host only needs
#     the driver + nvidia-container-toolkit (docker-compose.pysvc-gpu.yml).
#   - For a CPU-only build (x86 dev box, CI) pass
#       AM7_TORCH_INDEX=https://download.pytorch.org/whl/cpu
#
#  The torch layer is shared by embed/tag/tts/wordscore, so the multi-GB CUDA
#  wheel set is downloaded and stored once. face is TensorFlow (DeepFace) on CPU
#  - faceScanMini.py sets CUDA_VISIBLE_DEVICES=-1 itself - and has no torch.
#
#  Models are NOT baked in. Every service downloads on first start into /models
#  (the am7-pymodels volume, or a host dir via AM7_PYSVC_MODELS), so an image
#  rebuild never re-downloads ~20 GB of weights.
#
#  AMD (ROCm) for `tag` only: TAG_BASE=torch-rocm builds tag FROM the torch-rocm
#  stage below instead of the shared torch layer - the Beelink GTR9 dev box
#  (Radeon 8060S, gfx1151) under Docker Desktop/WSL2. Unset, TAG_BASE=torch and the
#  build is exactly the NVIDIA/CPU one; BuildKit never builds an unreferenced stage.
#  Only tag: tts needs a torchcodec matching torch, which AMD's index does not serve.
# ============================================================================

ARG TAG_BASE=torch

FROM python:3.12-slim-bookworm AS base
ENV PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    HF_HOME=/models/hf \
    TTS_HOME=/models/tts \
    DEEPFACE_HOME=/models/deepface \
    NLTK_DATA=/usr/local/share/nltk_data
# ffmpeg: pydub mp3 export (tts). libgl1/libglib2.0-0: opencv, which deepface pulls in
# non-headless. curl-free on purpose; healthchecks use python's urllib.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg libgl1 libglib2.0-0 \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /app

# ---- shared torch layer ------------------------------------------------------
FROM base AS torch
ARG TORCH_INDEX=https://download.pytorch.org/whl/cu130
RUN pip install torch torchvision torchaudio --index-url "${TORCH_INDEX}" \
 && pip freeze | grep -iE '^(torch|torchvision|torchaudio)==' > /etc/pip-torch-constraints.txt \
 && cat /etc/pip-torch-constraints.txt \
 && python -c "import torch; print('torch', torch.__version__, 'cuda build', torch.version.cuda)"
# Pin the torch trio for every later pip install. Without this, a dependency
# (coqui-tts, sentence-transformers) that wants a different torch makes pip
# silently REPLACE the CUDA build with a PyPI one. With it, the build fails
# loudly instead.
ENV PIP_CONSTRAINT=/etc/pip-torch-constraints.txt

# ---- torch-rocm: AMD gfx1151 (Radeon 8060S / Strix Halo) through WSL2's DXG bridge ----
# Measured 2026-12-01 on the GTR9 under Docker Desktop (scratch/tag-rocm/):
#  - AMD's per-arch wheel bundles the ROCm runtime AND the DXG bridge (librocdxg), so
#    the host needs no ROCm install - only the Adrenalin driver. The container gets
#    /dev/dxg + /usr/lib/wsl (docker-compose.pysvc-rocm.yml).
#  - trixie, not bookworm: the bundled librocdxg.so.1 needs glibc 2.38 (bookworm has 2.36).
#  - The BUNDLED librocdxg hangs the first hipLaunchKernel forever (device enumerates,
#    hipMalloc works, launch never returns; HSA_ENABLE_INTERRUPT/SDMA/queue switches
#    change nothing). librocdxg v1.2.2 from its GitHub release fixes it: fp16 4096^2
#    matmul ~35 TFLOPS. So v1.2.2 replaces the bundled file.
#  - libhsa-runtime64 dlopen()s UNVERSIONED names (librocdxg.so, libhsa-runtime64.so,
#    libnuma.so) that neither the wheel nor Debian ships - hence the symlinks.
FROM python:3.12-slim-trixie AS torch-rocm
ENV PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    HF_HOME=/models/hf
RUN apt-get update \
 && apt-get install -y --no-install-recommends libatomic1 libgomp1 libnuma1 libelf1t64 libdrm2 \
 && rm -rf /var/lib/apt/lists/*
ARG ROCM_TORCH_INDEX=https://repo.amd.com/rocm/whl-multi-arch/
ARG ROCM_TORCH_PACKAGES="torch[device-gfx1151]==2.12.0+rocm7.14.1 torchvision==0.27.0+rocm7.14.1"
RUN pip install --index-url "${ROCM_TORCH_INDEX}" --extra-index-url https://pypi.org/simple ${ROCM_TORCH_PACKAGES} \
 && pip freeze | grep -iE '^(torch|torchvision)==' > /etc/pip-torch-constraints.txt \
 && cat /etc/pip-torch-constraints.txt
ADD --checksum=sha256:28ded1254811192ebace1f76c0227580184af7b27ab2475fb9728295a702d541 \
    https://github.com/ROCm/librocdxg/releases/download/v1.2.2/rocdxg-roct_1.2.2_amd64.deb /tmp/rocdxg.deb
ENV ROCM_SDK_LIB=/usr/local/lib/python3.12/site-packages/_rocm_sdk_core/lib
RUN test -f "${ROCM_SDK_LIB}/libhsa-runtime64.so.1" \
 && dpkg-deb -x /tmp/rocdxg.deb /tmp/rocdxg \
 && cp /tmp/rocdxg/opt/rocm/lib/librocdxg.so.1.2.2 "${ROCM_SDK_LIB}/librocdxg.so.1" \
 && ln -sf librocdxg.so.1 "${ROCM_SDK_LIB}/librocdxg.so" \
 && ln -sf libhsa-runtime64.so.1 "${ROCM_SDK_LIB}/libhsa-runtime64.so" \
 && ln -sf libnuma.so.1 /usr/lib/x86_64-linux-gnu/libnuma.so \
 && rm -rf /tmp/rocdxg /tmp/rocdxg.deb \
 && python -c "import torch; print('torch', torch.__version__, 'hip', torch.version.hip)"
# /usr/lib/wsl/lib (libdxcore.so) is mounted from the WSL VM at run time.
ENV LD_LIBRARY_PATH=/usr/lib/wsl/lib:${ROCM_SDK_LIB} \
    HSA_ENABLE_DXG_DETECTION=1 \
    PIP_CONSTRAINT=/etc/pip-torch-constraints.txt
WORKDIR /app

# ---- embed: embedApiMini.py :8123 (sentence-transformers all-mpnet-base-v2) ----
FROM torch AS embed
RUN pip install fastapi uvicorn sentence-transformers
COPY --from=tools embedApiMini.py /app/
RUN python -c "import fastapi, uvicorn, sentence_transformers; print('embed imports ok')"
EXPOSE 8123
CMD ["python", "embedApiMini.py"]

# ---- wordscore: wordScore.py :8004 (distilgpt2 phrase perplexity) ------------
FROM torch AS wordscore
RUN pip install fastapi uvicorn transformers
COPY --from=tools wordScore.py /app/
RUN python -c "import fastapi, uvicorn; from transformers import GPT2LMHeadModel, GPT2TokenizerFast; print('wordscore imports ok')"
EXPOSE 8004
CMD ["python", "wordScore.py"]

# ---- tag: tagger/image_tagger_api_lg.py :8000 (JoyCaption + WD + NSFW) -------
# TAG_BASE: torch (NVIDIA/CPU, default) or torch-rocm (AMD gfx1151) - see the header.
FROM ${TAG_BASE} AS tag
COPY --from=tools tagger/requirements.txt /app/requirements.txt
RUN pip install -r /app/requirements.txt
COPY --from=tools tagger/image_tagger_api_lg.py /app/
# Everything image_tagger_api_lg.py imports, including the lazily-imported model
# classes, so a transformers API change fails the build, not the first request.
RUN python -c "import fastapi, uvicorn, PIL, accelerate, timm, einops; from transformers import AutoProcessor, AutoModelForCausalLM, LlavaForConditionalGeneration, AutoModelForImageClassification, AutoImageProcessor, pipeline; print('tag imports ok')"
# USE_HUB_KERNELS=NO: transformers 5.x (via its `kernels` dependency) otherwise swaps
# LLaVA's RMSNorm/SiLU/RoPE for Triton kernels DOWNLOADED from the HF Hub at load time
# (kernels-community/liger-kernels, aiter-rope, activation) and compiles them on the
# first request - which needs a C compiler this image does not have: "RuntimeError:
# Failed to find C compiler" -> HTTP 500 on every /tag (measured 2026-12-01 on ROCm;
# the NVIDIA image ships Triton and no compiler too). The plain PyTorch layers are used
# instead, and no code is fetched from the Hub at run time.
ENV MODEL_CACHE_DIR=/models/tagger \
    USE_HUB_KERNELS=NO
EXPOSE 8000
CMD ["python", "image_tagger_api_lg.py"]

# ---- tts: ttsApi.py :8001 (Coqui XTTS v2 + Piper) ----------------------------
FROM torch AS tts
# coqui-tts WITHOUT the [all] extra the host requirements used: [all] adds the
# ja/ko/zh/bn tokenizers (mecab etc.), which ttsApi.py never imports and which
# are the likeliest packages to lack aarch64 wheels. XTTS itself is in the core.
# torchcodec: TTS/__init__.py REQUIRES it on torch >= 2.9 (ImportError at import
# without it - measured 2026-11-28, torch 2.15) and XTTS loads the speaker sample
# through it. It must be the SAME VARIANT as torch, so it comes from TORCH_INDEX
# first: PyPI's torchcodec 0.17.0 is a CUDA 13 build (links libc10_cuda,
# libcudart.so.13, libnvrtc.so.13) and fails to load against a CPU torch with
# "Could not load this library: .../libtorchcodec_image.so" (measured 2026-11-28).
# The PyPI fallback exists only for an index that lacks a wheel for this platform.
# It links the system FFmpeg installed in the base stage.
# six: coqui-tts 0.28 imports it (TTS/tts/utils/text/punctuation.py) without
# declaring it - ModuleNotFoundError at startup otherwise (measured 2026-11-28).
# The import line at the end is a build-time smoke test of everything ttsApi.py
# imports - including torchcodec's decoder, which is what loads the native libs -
# so a missing or mismatched module fails the BUILD instead of the first request.
# transformers<5: coqui-tts 0.28 declares only transformers>=4.57, but XTTS
# generation breaks on the 5.x KV-cache API ("'NoneType' object has no attribute
# 'get_seq_length'" -> HTTP 500 on every xtts request; 4.57.6 works). Measured
# 2026-11-28. Revisit when coqui-tts ships a release tested against 5.x.
# build-essential: monotonic-alignment-search (a coqui-tts dependency) publishes no
# linux/aarch64 wheel, so on the DGX Spark pip compiles it from source and fails with
# "No such file or directory: 'gcc'" (measured 2026-11-28 by a --platform linux/arm64
# cross-build; x86 gets a wheel and never noticed). Installed and purged in this same
# layer so the compiler does not ship in the image.
ARG TORCH_INDEX=https://download.pytorch.org/whl/cu130
RUN apt-get update && apt-get install -y --no-install-recommends build-essential \
 && (pip install torchcodec --index-url "${TORCH_INDEX}" || pip install torchcodec) \
 && pip install fastapi uvicorn "coqui-tts[codec]" "transformers>=4.57,<5" six piper-tts pydub nltk \
 && apt-get purge -y --auto-remove build-essential && rm -rf /var/lib/apt/lists/* \
 && python -m nltk.downloader -d "${NLTK_DATA}" punkt punkt_tab \
 && python -c "import TTS.api, TTS.tts.models.xtts, piper.voice, piper.config, onnxruntime, pydub, nltk; from torchcodec.decoders import AudioDecoder; nltk.data.find('tokenizers/punkt'); print('tts imports ok')"
COPY --from=tools ttsApi.py /app/
# XTTS v2 is CPML-licensed; without this the model download blocks on an
# interactive y/n prompt, which in a container is a hang.
ENV COQUI_TOS_AGREED=1 \
    PIPER_MODELS_DIR=/voices/piper_models \
    XTTS_DEFAULT_VOICE=/voices/female_speaker_0.mp3
EXPOSE 8001
CMD ["python", "ttsApi.py"]

# ---- face: faceScanMini.py :8003 (DeepFace, CPU) -----------------------------
FROM base AS face
RUN pip install fastapi uvicorn pillow numpy opencv-python-headless deepface tf-keras
COPY --from=tools faceScanMini.py /app/
RUN python -c "import fastapi, uvicorn, cv2, numpy, PIL; from deepface import DeepFace; print('face imports ok')"
EXPOSE 8003
CMD ["python", "faceScanMini.py"]
