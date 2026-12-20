"""GB子 的手腳：新聞、天氣、查資料、調語氣。全部免費、免金鑰；每個來源有備援，都失敗就老實說。"""
import json, re, time, urllib.request
from email.utils import parsedate_to_datetime
from html import unescape
from urllib.parse import quote
UA = {'User-Agent': 'Mozilla/5.0'}


def get(url, t=6):
    return urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=t).read().decode('utf-8', 'replace')


def when(s):
    return parsedate_to_datetime(s).astimezone().strftime('%m/%d %H:%M')


def titles(url, n=6):
    items = re.findall(r'<item>(.*?)</item>', get(url), re.S)[:n]
    out = []
    for i in items:
        t = re.search(r'<title>(?:<!\[CDATA\[)?(.*?)(?:\]\]>)?</title>', i, re.S)
        d = re.search(r'<pubDate>(.*?)</pubDate>', i)
        if t:
            out.append(f"{unescape(t.group(1)).strip()}（{when(d.group(1)) if d else '時間不明'}）")
    if not out:
        raise ValueError('沒有標題')
    return '\n'.join(out)


def news(topic=''):
    topic = '' if re.fullmatch(r'(今日|今天|最新|general|top|大|重大|台灣|頭條|新聞)*', topic or '', re.I) else topic
    tail = 'hl=zh-TW&gl=TW&ceid=TW:zh-Hant'
    if topic:
        return titles(f'https://news.google.com/rss/search?q={quote(topic + " when:7d")}&{tail}')
    try:
        return titles(f'https://news.google.com/rss?{tail}')
    except Exception:
        return titles('https://news.ltn.com.tw/rss/all.xml')


# 縣市座標寫死：地名查詢會把高雄查成別國的同名地
CITY = {'台北': (25.04, 121.56), '新北': (25.01, 121.46), '基隆': (25.13, 121.74), '桃園': (24.99, 121.30), '新竹': (24.81, 120.97), '苗栗': (24.56, 120.82),
        '台中': (24.15, 120.67), '彰化': (24.08, 120.54), '南投': (23.91, 120.68), '雲林': (23.71, 120.54), '嘉義': (23.48, 120.45), '台南': (22.99, 120.20),
        '高雄': (22.63, 120.30), '屏東': (22.68, 120.49), '宜蘭': (24.75, 121.75), '花蓮': (23.98, 121.60), '台東': (22.76, 121.14), '澎湖': (23.57, 119.58),
        '金門': (24.43, 118.32), '馬祖': (26.16, 119.95), '連江': (26.16, 119.95)}


def weather(place=''):
    place = (place or '').replace('臺', '台').strip() or '台北'
    city = next((c for c in CITY if c in place), None)
    try:
        g = {'name': city, 'latitude': CITY[city][0], 'longitude': CITY[city][1]} if city else None
        r = [] if g else json.loads(get(f'https://geocoding-api.open-meteo.com/v1/search?name={quote(place)}&count=5&language=zh&format=json')).get('results') or []
        g = g or next((x for x in r if x.get('country_code') == 'TW'), r[0] if r else None)
        if not g:
            return f'找不到「{place}」這個地方'
        d = json.loads(get('https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s&current=temperature_2m,apparent_temperature,precipitation'
                           '&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=3' % (g['latitude'], g['longitude'])))
        c, y = d['current'], d['daily']
        return f"{g['name']}{'' if city else '（' + g.get('country', '') + '）'} 現在 {c['temperature_2m']} 度，體感 {c['apparent_temperature']} 度，目前雨量 {c['precipitation']} 毫米\n" + '\n'.join(
            f"{n} {y['temperature_2m_min'][i]}～{y['temperature_2m_max'][i]} 度，降雨機率 {y['precipitation_probability_max'][i]}%" for i, n in enumerate(('今天', '明天', '後天')))
    except Exception:
        return get(f'https://wttr.in/{quote(place)}?format=%l+%t+%C&lang=zh-tw')


def lookup(query):
    out = []
    try:
        q = json.loads(get('https://zh.wikipedia.org/w/api.php?action=query&format=json&variant=zh-tw&prop=extracts&exintro=1&explaintext=1&exchars=500'
                           f'&generator=search&gsrlimit=2&gsrsearch={quote(query)}'))
        out += [f"【維基】{p['title']}：{p.get('extract', '')}" for p in q.get('query', {}).get('pages', {}).values()]
    except Exception:
        pass
    try:
        out.append('【新聞標題】' + news(query))
    except Exception:
        pass
    if not out:
        raise ValueError('查不到')
    return '\n'.join(out)


def fn(name, desc, **props):
    return {'type': 'function', 'function': {'name': name, 'description': desc, 'parameters': {
        'type': 'object', 'properties': {k: {'type': 'string', 'description': v} for k, v in props.items()}, 'required': list(props)}}}


TOOLS = [
    fn('news', '查最新新聞標題。主人問新聞、最近發生什麼事時用', topic='主題，問大新聞就留空字串'),
    fn('weather', '查現在和三天內的天氣', place='地名，沒說就填空字串'),
    fn('lookup', '查人、事、物的資料（維基百科和新聞）。不確定的事實先查再講', query='要查的關鍵字'),
    fn('voice_style', '主人要你改變講話的語氣或快慢時用，會真的改掉你的聲音', style='完整描述新的語氣，例如：更溫柔、講快一點'),
    fn('ask_boss', '把事情交給總機（就是 Claude，主人也會叫他 cloud、雲端）去做或去問。主人叫你問總機、問 Claude，或要做的事你自己的工具做不到'
       '（例如做專案、改程式、查進度、查額度、處理檔案）時用。主人只是在聊天、開玩笑時不要用', request='用主人的角度把要做的事寫清楚'),
]
RUN = {'news': news, 'weather': weather, 'lookup': lookup}


def run(name, args):
    try:
        return RUN[name](**{k: str(v) for k, v in args.items()})[:1800]
    except Exception as e:
        return f'資料來源暫時無法使用（{time.strftime("%H:%M")}，{type(e).__name__}）。照實跟主人說查不到，不要編。'
