#!/usr/bin/env python3
"""本機自然語音（免費、開源）：GET 127.0.0.1:8824/say?voice=serena|vivian|onoanna|voxcpm&text=… → 24kHz 單聲道 16 位元 pcm，邊生成邊送。
Qwen3-TTS 1.7B CustomVoice（前三種）、VoxCPM2（voxcpm，用 ref/voxcpm.wav 固定音色）。模型只在一條執行緒上跑。"""
import os, queue, re, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
import numpy as np
A = os.path.dirname(os.path.abspath(__file__))
QWEN, VOX = 'mlx-community/Qwen3-TTS-12Hz-1.7B-CustomVoice-8bit', 'mlx-community/VoxCPM2-4bit'
SPEAK = {'onoanna': 'ono_anna'}
CLONE = {'lady': 'lady', 'canton': 'canton'}   # VoxCPM2 用 ref/ 裡自己生成的範本固定音色
DOLL = '成年女生，很嗲很甜的娃娃音，音調高，撒嬌的語氣，語速稍快'
INSTRUCT = '自然、放松地聊天，说普通话，语速正常。'   # 指令越長越容易卡住、語氣越會亂跳
REF_TEXT = '哦，主人。我在這裡，什麼事啊？幹，又忘記帶鑰匙喔。好啦，慢慢說，我陪你。'
REF = {'canton': '主人，我喺度。今日會落雨，記得著多件衫，帶埋把遮先出街。你慢慢講，我聽緊。',
       'lady': '哦，主人。我在这里，什么事啊？幹，又忘记带钥匙喔。外套穿厚一点，今天会下雨。'}   # 範本念的字跟 REF_TEXT 不同的放這裡
jobs, models = queue.Queue(), {}


def model(name):
    if name not in models:
        from mlx_audio.tts.utils import load_model
        models[name] = load_model(name)
        if name == VOX:   # 範本聲音只算一次，不用每句重算（每句省約 1 秒）
            import mlx.core as mx
            m, enc, memo = models[name], models[name]._encode_wav, {}

            def cached(wav, padding_mode='right', **k):
                if not isinstance(wav, str):
                    return enc(wav, padding_mode=padding_mode, **k)
                if (wav, padding_mode) not in memo:
                    memo[wav, padding_mode] = enc(wav, padding_mode=padding_mode, **k)
                    mx.eval(memo[wav, padding_mode])
                return memo[wav, padding_mode]
            m._encode_wav = cached
    return models[name]


# 12-19 實量後補到差不多大聲（使用者嫌日本腔太小聲）
GAIN = {'serena': 2.0, 'vivian': 1.0, 'onoanna': 2.9, 'dollc': 1.25, 'dolld': 2.0, 'voxcpm': 1.65, 'dolla': 2.5, 'dollb': 2.1, 'canton': 1.25}


def pcm(r, gain=1.0):
    a = np.array(r.audio, dtype=np.float32).reshape(-1)
    sr = int(getattr(r, 'sample_rate', 24000))
    if sr == 48000:
        a = a[:len(a) // 2 * 2].reshape(-1, 2).mean(1)
    elif sr != 24000:
        a = np.interp(np.arange(0, len(a), sr / 24000), np.arange(len(a)), a)
    a = a * gain
    over = np.abs(a) > .7   # 太大聲的地方柔順壓下來，不破音
    a = np.where(over, np.sign(a) * (.7 + .28 * np.tanh((np.abs(a) - .7) / .28)), a)
    return (np.clip(a, -1, 1) * 32767).astype('<i2').tobytes()


def gen(voice, text, style=''):
    if voice == 'canton':
        # 廣東話：接著範本往下念（prompt）才清楚，實測跟微軟標準粵語差不多（12-20，只給 ref_audio 會念糊，不要改）；切短句早點開口
        return (r for p in short(text) for r in model(VOX).generate(text=p, ref_audio=A + '/ref/canton.wav', prompt_audio=A + '/ref/canton.wav', prompt_text=REF['canton'], inference_timesteps=6))
    if voice in CLONE:
        # 這個模型不能邊生成邊送，一句一句做，第一句先出去
        parts = [p for p in re.split(r'(?<=[。！？!?\n])', text) if re.search(r'\w', p)]
        return (r for p in parts for r in model(VOX).generate(text=p.strip(), ref_audio=A + f'/ref/{CLONE[voice]}.wav', ref_text=REF.get(voice, REF_TEXT), inference_timesteps=6))
    # 開頭「嗯，」「沒有，」的逗號會讓它停很久甚至漏字，拿掉
    # 一口氣念太長會越念越偏（12-19 念到變廣東話），切成短句
    return (c for p in split(text) for c in tidy(model(QWEN).generate(
        text=re.sub(r'^(\w{1,3})，', r'\1', p), voice=SPEAK[voice], lang_code='japanese' if KANA.search(p) else 'chinese', temperature=0.6,   # 太高忽高忽低、太低（0.3）短句會卡住漏字（12-20 實測）
       
        instruct=('' if KANA.search(p) else '') + (DOLL if voice.startswith('doll') else INSTRUCT) + (f'。主人的要求：{style}' if style else ''),
        stream=True, streaming_interval=0.4, max_tokens=60 + len(p) * 8)))


def short(text, n=18):
    out = []
    for p in re.split(r'(?<=[，。！？!?\n])', text):
        p = p.strip()
        if not re.search(r'\w', p):
            continue
        if out and out[-1][-1] in '，' and len(out[-1]) + len(p) <= n:
            out[-1] += p
        else:
            out.append(p)
    return out


class Chunk:
    sample_rate = 24000

    def __init__(self, audio):
        self.audio = audio


def tidy(chunks):
    """一句念完後模型有時不會停，會拖一段空白或雜音：空白最多留 0.35 秒，空白超過 3 秒才當這句念完（句中停頓有時會超過 1 秒，太早停會漏字）。"""
    B, quiet, spoke = 1200, 0, False   # 50ms 一格
    for r in chunks:
        a, keep = np.array(r.audio, dtype=np.float32).reshape(-1), []
        for i in range(0, len(a), B):
            b = a[i:i + B]
            if np.sqrt(np.mean(b ** 2)) < .004:
                quiet += 1
                if spoke and quiet > 60:
                    if keep:
                        yield Chunk(np.concatenate(keep))
                    return
                if quiet > (7 if spoke else 1):
                    continue
            else:
                quiet, spoke = 0, True
            keep.append(b)
        if keep:
            yield Chunk(np.concatenate(keep))


KANA = re.compile('[\u3041-\u3096\u30a1-\u30fa]')


def split(text, n=45):
    out = []
    # 中文句子裡夾「日文」就拆開，日文那段用日文念
    for p in re.split(r'(?<=[。！？!?\n])|(?=[「『][^」』]*[\u3041-\u30fa])|(?<=[\u3041-\u30fa][」』])', text):
        p = p.strip()
        if not re.search(r'\w', p):
            continue
        if out and len(out[-1]) + len(p) <= n and bool(KANA.search(p)) == bool(KANA.search(out[-1])):
            out[-1] += p
        else:
            out.append(p)
    return out


def worker():
    try:
        for v in ('onoanna', 'canton'):   # 先暖機
            for _ in gen(v, '好。'):
                pass
    except Exception as e:
        print('暖機失敗', repr(e), flush=True)
    while True:
        voice, text, style, out, stop = jobs.get()
        try:
            for r in gen(voice, text, style):
                if stop.is_set():
                    break
                out.put(pcm(r, GAIN.get(voice, 1.0)))
        except Exception as e:
            print(time.strftime('%m-%d %H:%M:%S'), voice, repr(e)[:300], flush=True)
        out.put(None)


class H(BaseHTTPRequestHandler):
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == '/ping':
            self.send_response(200); self.end_headers(); return self.wfile.write(b'ok')
        voice, text = (q.get('voice') or [''])[0], (q.get('text') or [''])[0].strip()[:500]
        if u.path != '/say' or not text or (voice not in SPEAK and voice not in CLONE):
            self.send_response(404); return self.end_headers()
        out, stop = queue.Queue(), threading.Event(); jobs.put((voice, text, (q.get('style') or [''])[0][:80], out, stop))
        try:
            b = out.get(timeout=25)
            if b is None:
                self.send_response(502); return self.end_headers()
            self.send_response(200); self.send_header('Content-Type', 'audio/pcm'); self.end_headers()
            while b is not None:
                self.wfile.write(b); self.wfile.flush(); b = out.get(timeout=25)
        except (queue.Empty, OSError):
            stop.set()

    def log_message(self, *a):
        pass


if __name__ == '__main__':
    threading.Thread(target=worker, daemon=True).start()
    ThreadingHTTPServer(('127.0.0.1', 8824), H).serve_forever()
