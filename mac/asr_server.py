#!/usr/bin/env python3
"""語音辨識：手機 POST 16kHz 單聲道 wav 到 /asr，回傳台灣繁體文字。本機 whisper-server（127.0.0.1:8792）＋ Breeze-ASR-25，錄音不存檔。"""
import json, re, sys, urllib.request, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import opencc

WHISPER, TW = 'http://127.0.0.1:8792', opencc.OpenCC('s2tw')


# 泡泡待命時只等人喊她：短句容易聽歪，連寫幾次才穩
WAKE_PROMPT = '出來吧！' * 8


def transcribe(wav, wake=False):
    b, parts = uuid.uuid4().hex, []
    for k, v in (('response_format', 'json'), ('language', 'zh'), ('temperature', '0.0'), ('prompt', WAKE_PROMPT if wake else '以下是台灣繁體中文，可能夾雜英文。')):
        parts.append(f'--{b}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode())
    parts.append(f'--{b}\r\nContent-Disposition: form-data; name="file"; filename="a.wav"\r\nContent-Type: audio/wav\r\n\r\n'.encode() + wav + b'\r\n')
    parts.append(f'--{b}--\r\n'.encode())
    req = urllib.request.Request(WHISPER + '/inference', b''.join(parts), {'Content-Type': f'multipart/form-data; boundary={b}'})
    text = ''.join(x.strip() for x in json.load(urllib.request.urlopen(req, timeout=10 + len(wav) / 32000)).get('text', '').splitlines())
    return re.sub(r'\[[A-Za-z_ ]+\]|\((?:音樂|掌聲|笑聲)\)', '', TW.convert(text)).strip()


class H(BaseHTTPRequestHandler):
    def out(self, code, text):
        b = text.encode()
        self.send_response(code)
        self.send_header('Content-Type', 'text/plain; charset=utf-8')
        self.send_header('Content-Length', str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        self.out(200, 'ok') if self.path == '/health' else self.out(404, '')

    def do_POST(self):
        n = int(self.headers.get('Content-Length', 0))
        if self.path != '/asr' or not 0 < n < 4_000_000:
            return self.out(404, '')
        try:
            self.out(200, transcribe(self.rfile.read(n), 'wake=1' in (self.headers.get('Content-Type') or '')))
        except Exception as e:
            print('asr 失敗', repr(e)[:200], file=sys.stderr, flush=True)
            self.out(502, 'asr failed')

    def log_message(self, *a):
        pass


if __name__ == '__main__':
    ThreadingHTTPServer(('0.0.0.0', 8791), H).serve_forever()
