#!/bin/bash
# 第一次安裝：Apple 晶片的 Mac。會下載約 8GB（辨識模型 1.7GB，其餘是語音模型，第一次啟動時下載）
set -e
cd "$(dirname "$0")"
[ "$(uname -m)" = arm64 ] || { echo "需要 Apple 晶片（M1 以上）的 Mac"; exit 1; }
command -v brew >/dev/null || { echo "請先安裝 Homebrew：https://brew.sh"; exit 1; }
for f in python@3.13 ffmpeg whisper.cpp; do brew list "$f" >/dev/null 2>&1 || brew install "$f"; done
"$(brew --prefix python@3.13)/bin/python3.13" -m venv .venv
.venv/bin/pip install -q -r requirements.txt
mkdir -p models
M=models/ggml-breeze-asr-25-q8_0.bin
[ -s "$M" ] || { curl -fL -C - -o "$M.part" https://huggingface.co/alan314159/Breeze-ASR-25-whispercpp/resolve/main/ggml-model-q8_0.bin; mv "$M.part" "$M"; }
echo "669eb226a0e23b42" | grep -q "$(shasum -a 256 "$M" | cut -c1-16)" || { echo "模型檔不完整，刪掉 $M 再跑一次"; exit 1; }
if ! security find-generic-password -s nvidia-api-key >/dev/null 2>&1 && [ -z "$NVIDIA_API_KEY" ]; then
  echo "還差一把免費的 AI 金鑰：到 https://build.nvidia.com 申請，然後執行下面這行，貼上金鑰："
  echo "security add-generic-password -s nvidia-api-key -a \"\$USER\" -w"
fi
echo "裝好了。執行 ./start.sh 開始"
