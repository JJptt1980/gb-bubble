#!/bin/bash
# 開啟四個服務；按 Ctrl-C 全部關掉
cd "$(dirname "$0")"
P=.venv/bin/python
whisper-server -m models/ggml-breeze-asr-25-q8_0.bin --host 127.0.0.1 --port 8792 -l zh -t 6 >/dev/null 2>&1 & A=$!
$P asr_server.py & B=$!
$P tts_server.py & C=$!
$P bubble_server.py & D=$!
trap 'kill $A $B $C $D 2>/dev/null' EXIT
echo "在手機 App 的「Mac 位址」填：$(ipconfig getifaddr en0 || ipconfig getifaddr en1)"
echo "第一次啟動要下載語音模型，完成前先用「俏皮」這個聲音"
wait
