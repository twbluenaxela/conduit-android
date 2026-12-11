#!/usr/bin/env python3
"""Port of the iOS String Catalogs' translations to the Android app.

  l10n.py wrap  --ios <hermes-conduit checkout>   one-off codemod: wraps UI strings in tr()/trf()
  l10n.py gen   --ios <hermes-conduit checkout>   (re)generates res/values*/l10n_strings.xml,
                                                  the locale list and docs/superpowers/L10N.md

iOS keys are the English strings; so are ours. `gen` finds every string literal
in the app that equals (after %@/%lld -> %s) an iOS catalog key and copies the
iOS translations for the 13 other shipped languages. Nothing is machine
translated: a string iOS doesn't have stays English.
"""
import argparse, glob, hashlib, os, re, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ktlex, catalog

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
SRC = os.path.join(ROOT, 'app/src/main/java/app/conduit/android')
RES = os.path.join(ROOT, 'app/src/main/res')
FOLDER = {'de': 'values-de', 'es': 'values-es', 'fr': 'values-fr', 'id': 'values-in', 'it': 'values-it',
          'ja': 'values-ja', 'ko': 'values-ko', 'pl': 'values-pl', 'pt-BR': 'values-pt-rBR',
          'ru': 'values-ru', 'tr': 'values-tr', 'zh-Hans': 'values-b+zh+Hans', 'zh-Hant': 'values-b+zh+Hant'}

def res_name(pattern):
    return 'l_' + hashlib.sha1(pattern.encode('utf-8')).hexdigest()[:12]

def pattern_of(lit):
    out = []
    for kind, v in lit.parts:
        if kind == 't':
            if '%' in v.replace('%s', ''): return None      # %s: an already-wrapped trf pattern
            out.append(v)
        else: out.append('%s')
    p = ''.join(out)
    if p == '%s' or not re.search(r'[^\W\d_]', p.replace('%s', '')): return None
    if re.fullmatch(r'[a-z0-9_.\-/]+', p): return None         # identifier-like: default, text, on...
    if p != p.strip() or '\n' in p: return None
    return p

def kt_files(sub=''):
    return sorted(glob.glob(os.path.join(SRC, sub, '**/*.kt'), recursive=True))

# ---------------------------------------------------------------- wrap
NOT_DISPLAY_PRE = re.compile(
    r'(?:\b(?:Log\.\w|header|addHeader|getString|putString|putExtra|getStringExtra|startsWith|endsWith|contains|equals|testTag|'
    r'removePrefix|removeSuffix|split|Regex|toRegex|replace|getBoolean|getInt|Uri\.parse|parse|SimpleDateFormat|'
    r'ofPattern|format|requireNotNull|require|check|error|IllegalArgumentException|IllegalStateException)\(\s*$)'
    r'|(?:\b(?:id|key|route|tag|type|kind|mode|name|value|url|path|uri|action|scheme|host|prefKey|testTag|'
    r'contentType|mime|channel|channelId|group|const val \w+)\s*(?::[^=]+)?=\s*$)'
    r'|(?:@\w+\(\s*$)|(?:==\s*$)|(?:!=\s*$)|(?:\bin\s*$)|(?:\bconst\s+val\s+\w+(?:\s*:\s*\w+)?\s*=\s*$)')
DECL = re.compile(r'^(?P<ind> {0,4})(?:(?:private|internal|public|protected|override|const|lateinit|inline|tailrec|suspend|operator|infix|abstract|open|data|sealed|enum|companion|annotation|@\w+(?:\([^)]*\))?)\s+)*(?P<kw>fun|val|var|class|object|interface)\b')

def stale_scope(src, pos):
    """True when [pos] sits in a property initializer that runs once (top level or class member)."""
    lines = src[:pos].split('\n')
    allines = src.split('\n')
    col0 = None; col4 = None
    for i in range(len(lines) - 1, -1, -1):
        line = lines[i]
        m = DECL.match(line)
        if not m: continue
        ind = len(m.group('ind')); kw = m.group('kw')
        if kw in ('val', 'var') and (re.search(r'\bget\(\)', line) or (i + 1 < len(allines) and allines[i + 1].strip().startswith('get()'))):
            kw = 'fun'                       # a getter runs on every read
        if ind == 4 and col4 is None: col4 = kw
        if ind == 0: col0 = kw; break
    if any(re.match(r'^(?:\w+ )*enum class\b', l) for l in reversed(lines) if l and not l.startswith(' ')):
        # enum entries are built once, at class load
        last0 = next(l for l in reversed(lines) if l and not l.startswith(' ') and re.match(r'^(?:@\w+(?:\([^)]*\))?\s+)*(?:\w+ )*(?:fun|val|var|class|object|interface)\b', l))
        if 'enum class' in last0 and (re.match(r'^\s*\w+\(', lines[-1]) or re.match(r'^\s*[\"\w]', lines[-1]) and not lines[-1].lstrip().startswith(('val','fun','get','return')) and lines[-1].count('(')==0 and lines[-1].count('{')==0 or 'enum class' in lines[-1]) and not any(re.match(r'^    (?:\w+ )*fun\b', l) for l in lines[lines.index(last0):]): return True
    if col0 in ('fun',): return False
    if col0 in ('val', 'var'): return True
    return col4 in ('val', 'var')            # in a class/object: a member val (not a fun)

ALLOW_EXPR = r'(?:[a-z]\w*\.)?(?:label|help|title|subtitle|description|detail|hint|caption|message|placeholder|displayName|displayLabel|menuTitle|header|footer)'
TEXT_EXPR = re.compile(r'(\bText\(\s*(?:text\s*=\s*)?)(' + ALLOW_EXPR + r')(\s*[,)])')

def kstr(text):
    return '"' + text.replace('\\', '\\\\').replace('"', '\\"').replace('$', '\\$').replace('\n', '\\n').replace('\t', '\\t') + '"'

def wrap_file(path, cat, report):
    src = open(path).read()
    lits = ktlex.lex(src)
    edits = []   # (start, end, new)
    for lit in lits:
        pat = pattern_of(lit)
        if pat is None or pat not in cat: continue
        pre = src[max(0, lit.start - 60):lit.start]
        pre_s = pre.rstrip()
        post = src[lit.end:lit.end + 80]
        line_rest = post.split('\n')[0]
        if re.search(r'\btrf?\(\s*$', pre_s): continue
        if NOT_DISPLAY_PRE.search(pre_s + ' ') or NOT_DISPLAY_PRE.search(pre_s):
            report['skipped_context'].append((path, pat)); continue
        if re.match(r'\s*(->|==|!=|\.equals|\bto\b|\bin\b)', post) or re.match(r'\s*(,\s*"[^"\n]*"\s*)*->', line_rest):
            report['skipped_context'].append((path, pat)); continue
        if stale_scope(src, lit.start):
            report['stale'].append((os.path.relpath(path, SRC), pat)); continue
        if lit.has_tpl:
            args = ', '.join(v.strip() for k, v in lit.parts if k == 'e')
            new = 'trf(%s, %s)' % (kstr(pat), args)
            report['uses_trf'] = True
        else:
            new = 'tr(%s)' % kstr(pat)
        edits.append((lit.start, lit.end, new, 'trf' if lit.has_tpl else 'tr'))
    for m in TEXT_EXPR.finditer(src):
        edits.append((m.start(2), m.end(2), 'tr(%s)' % m.group(2), 'tr'))
    if not edits: return 0
    # the dynamic edits can overlap nothing, but check
    edits.sort(key=lambda e: e[0])
    for a, b in zip(edits, edits[1:]):
        assert a[1] <= b[0], (path, a, b)
    out = src
    for s, e, new, _ in reversed(edits): out = out[:s] + new + out[e:]
    need = []
    if any(e[3] == 'tr' for e in edits) and 'import app.conduit.android.data.tr\n' not in out: need.append('import app.conduit.android.data.tr')
    if any(e[3] == 'trf' for e in edits) and 'import app.conduit.android.data.trf\n' not in out: need.append('import app.conduit.android.data.trf')
    if need:
        m = re.search(r'^import ', out, re.M)
        if m: out = out[:m.start()] + '\n'.join(need) + '\n' + out[m.start():]
        else:
            m = re.search(r'^package .*\n', out, re.M)
            out = out[:m.end()] + '\n' + '\n'.join(need) + '\n' + out[m.end():]
    open(path, 'w').write(out)
    return len(edits)

def cmd_wrap(cat):
    report = {'skipped_context': [], 'stale': []}
    total = 0
    for f in kt_files('ui'):
        if f.endswith('AppLanguageController.kt') or f.endswith('AppearanceSettingsScreen.kt'): continue
        n = wrap_file(f, cat, report); total += n
        if n: print('%4d %s' % (n, os.path.relpath(f, SRC)))
    print('wrapped', total, '| left in initializers', len(report['stale']), '| context-skipped', len(report['skipped_context']))

# ---------------------------------------------------------------- stale fixes
CONST_LINE = re.compile(r'^(?P<ind>\s*)(?P<mods>(?:(?:private|internal|public|protected|override)\s+)*)(?:const\s+)?val\s+(?P<name>\w+)(?:\s*:\s*String)?\s*=\s*(?P<lit>"(?:[^"\\$\n]|\\.)*")\s*$')

def fix_consts(path, cat):
    src = open(path).read(); out = []; n = 0
    for line in src.split('\n'):
        m = CONST_LINE.match(line)
        if m:
            lits = ktlex.lex(m.group('lit'))
            p = pattern_of(lits[0]) if lits else None
            if p and p in cat:
                out.append('%s%sval %s: String get() = tr(%s)' % (m.group('ind'), m.group('mods'), m.group('name'), m.group('lit')))
                n += 1; continue
        out.append(line)
    if n:
        t = '\n'.join(out)
        if 'import app.conduit.android.data.tr\n' not in t and not re.search(r'^package app\.conduit\.android\.data\s*$', t, re.M):
            m = re.search(r'^import ', t, re.M)
            t = t[:m.start()] + 'import app.conduit.android.data.tr\n' + t[m.start():]
        open(path, 'w').write(t)
    return n

def split_top(text):
    parts = []; depth = 0; cur = []; i = 0
    while i < len(text):
        c = text[i]
        if c == '"':
            j = i + 1
            while text[j] != '"':
                j += 2 if text[j] == '\\' else 1
            cur.append(text[i:j + 1]); i = j + 1; continue
        if c in '([{': depth += 1
        if c in ')]}': depth -= 1
        if c == ',' and depth == 0: parts.append(''.join(cur)); cur = []
        else: cur.append(c)
        i += 1
    if ''.join(cur).strip(): parts.append(''.join(cur))
    return parts

def match_close(text, i):
    depth = 0
    while i < len(text):
        c = text[i]
        if c == '"':
            i += 1
            while text[i] != '"': i += 2 if text[i] == '\\' else 1
        elif c in '([{': depth += 1
        elif c in ')]}':
            depth -= 1
            if depth == 0: return i
        i += 1
    raise ValueError('unbalanced')

def fix_enums(path, cat):
    src = open(path).read(); n = 0
    pos = 0
    while True:
        m = re.compile(r'enum class (\w+)\(').search(src, pos)
        if not m: break
        pos = m.end()
        try:
            hdr_end = match_close(src, m.end() - 1)
            params = split_top(src[m.end():hdr_end])
            b0 = src.index('{', hdr_end); b1 = match_close(src, b0)
            body = src[b0 + 1:b1]
            semi = None
            depth = 0; k = 0
            while k < len(body):
                c = body[k]
                if c == '"':
                    k += 1
                    while body[k] != '"': k += 2 if body[k] == '\\' else 1
                elif c in '([{': depth += 1
                elif c in ')]}': depth -= 1
                elif c == ';' and depth == 0: semi = k; break
                k += 1
            entries_txt = body[:semi] if semi is not None else body
            entries = []
            for e in split_top(entries_txt):
                em = re.match(r'\s*(?:/\*.*?\*/\s*|//[^\n]*\n\s*)*(\w+)\s*\((.*)\)\s*$', e, re.S)
                if em: entries.append(split_top(em.group(2)))
        except (ValueError, IndexError):
            print('  skipped enum in', os.path.basename(path), m.group(1)); continue
        targets = []
        for i, prm in enumerate(params):
            pm = re.match(r'\s*val\s+(\w+)\s*:\s*String\s*(=.*)?$', prm, re.S)
            if not pm: continue
            ok = False
            for a in entries:
                if i < len(a):
                    lits = ktlex.lex(a[i].strip())
                    if len(lits) == 1 and lits[0].start == 0 and lits[0].end == len(a[i].strip()):
                        p = pattern_of(lits[0])
                        if p and p in cat: ok = True
            if ok: targets.append((i, pm.group(1)))
        if not targets: continue
        new_params = list(params)
        getters = []
        for i, name in targets:
            new_params[i] = params[i].replace('val ' + name, 'private val %sEn' % name, 1)
            getters.append('    val %s: String get() = tr(%sEn)' % (name, name))
        new_hdr = ','.join(new_params)
        if semi is None:
            body2 = body.rstrip() + ';\n' + '\n'.join(getters) + '\n'
        else:
            body2 = body[:semi + 1] + '\n' + '\n'.join(getters) + body[semi + 1:]
        src = src[:m.end()] + new_hdr + src[hdr_end:b0 + 1] + body2 + src[b1:]
        pos = m.end()
        n += len(targets)
        # tr import (data package needs none)
    if n:
        if 'import app.conduit.android.data.tr\n' not in src and not re.search(r'^package app\.conduit\.android\.data\s*$', src, re.M):
            mm = re.search(r'^import ', src, re.M)
            src = src[:mm.start()] + 'import app.conduit.android.data.tr\n' + src[mm.start():]
        open(path, 'w').write(src)
    return n

SKIP_FILES = ('AppLanguageController.kt', 'AppearanceSettingsScreen.kt', 'AppStrings.kt', 'AppLanguage.kt', 'ProfileSettings.kt', 'Parse.kt')

def cmd_rest(cat):
    report = {'skipped_context': [], 'stale': []}
    for sub in ['ui', 'calls', 'voice', 'push', 'data', 'proto', 'net']:
        for f in kt_files(sub):
            if f.endswith(SKIP_FILES): continue
            a = wrap_file(f, cat, report); b = fix_consts(f, cat); c = fix_enums(f, cat)
            if a or b or c: print('%3d wrapped %2d consts %2d enum fields  %s' % (a, b, c, os.path.relpath(f, SRC)))

# ---------------------------------------------------------------- gen
def xml_text(s):
    s = s.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
    s = s.replace('\\', '\\\\').replace('"', '\\"').replace('\n', '\\n').replace('\t', '\\t')
    return '"' + s + '"'

def ph_count(s): return len(re.findall(r'%(?:\d+\$)?s', s))

# Android-only wording where iOS reads the same for two different buttons,
# and Android-only strings the catalogs never had: translated by hand into
# Chinese (the maintainer's languages) until iOS has a translation to copy.
# Every other language keeps English for these, as before.
OVERRIDES = {
    "New job": {"zh-Hant": "新增排程", "zh-Hans": "新建排程"},
    "Rings like a phone call when Hermes calls you.": {"zh-Hant": "Hermes 呼叫你時，會像一般電話一樣響起。", "zh-Hans": "Hermes 呼叫你时，会像一般电话一样响起。"},
    "Calls from Hermes you didn't answer.": {"zh-Hant": "你未接聽的 Hermes 來電。", "zh-Hans": "你未接听的 Hermes 来电。"},
    "This bot's chat could not be looked up. Try again.": {"zh-Hant": "找不到這個機器人的聊天室，請再試一次。", "zh-Hans": "找不到这个机器人的聊天室，请再试一次。"},
    "You are %s, a persistent named agent (profile `%s`) on this machine.": {"zh-Hant": "你是 %s，是一台機器上具名且持續存在的代理程式（設定檔 `%s`）。", "zh-Hans": "你是 %s，是这台机器上具名且持续存在的代理（配置文件 `%s`）。"},
    "Hermes sent a profile the app can't read.": {"zh-Hant": "Hermes 傳回的設定檔無法讀取。", "zh-Hans": "Hermes 返回的配置文件无法读取。"},
    "Could not build a safe Hermes request (invalid toolset name).": {"zh-Hant": "無法建立安全的 Hermes 請求（工具集名稱無效）。", "zh-Hans": "无法建立安全的 Hermes 请求（工具集名称无效）。"},
    "Small": {"zh-Hant": "小", "zh-Hans": "小"},
    "Large": {"zh-Hant": "大", "zh-Hans": "大"},
    "Extra large": {"zh-Hant": "特大", "zh-Hans": "特大"},
    "Monospace": {"zh-Hant": "等寬字體", "zh-Hans": "等宽字体"},
    "The gateway named no session": {"zh-Hant": "閘道器沒有回傳工作階段", "zh-Hans": "网关没有返回会话"},
    "session.context_breakdown returned no breakdown": {"zh-Hant": "session.context_breakdown 沒有回傳明細", "zh-Hans": "session.context_breakdown 没有返回明细"},
    "message.react returned no row": {"zh-Hant": "message.react 沒有回傳該列", "zh-Hans": "message.react 没有返回该行"},
    "session.branch returned no session": {"zh-Hant": "session.branch 沒有回傳工作階段", "zh-Hans": "session.branch 没有返回会话"},
    "Could not build a safe Hermes request (invalid id). The operation was cancelled before any data changed.": {"zh-Hant": "無法建立安全的 Hermes 請求（ID 無效），操作已在任何資料變更前取消。", "zh-Hans": "无法建立安全的 Hermes 请求（ID 无效），操作已在任何数据变更前取消。"},
    "Could not load": {"zh-Hant": "無法載入", "zh-Hans": "无法载入"},
    "The dashboard returned no config.": {"zh-Hant": "主控台沒有回傳設定。", "zh-Hans": "控制台没有返回配置。"},
    "Hermes answered the Pulse feed without a cards list.": {"zh-Hant": "Hermes 回傳的 Pulse 動態缺少卡片清單。", "zh-Hans": "Hermes 返回的 Pulse 动态缺少卡片列表。"},
    "Hermes answered Pulse's settings without saying whether Pulse is on.": {"zh-Hant": "Hermes 回傳的 Pulse 設定沒有說明 Pulse 是否開啟。", "zh-Hans": "Hermes 返回的 Pulse 设置没有说明 Pulse 是否开启。"},
    "Hermes answered what Pulse learned without a lessons list.": {"zh-Hant": "Hermes 回傳的 Pulse 學習內容缺少教訓清單。", "zh-Hans": "Hermes 返回的 Pulse 学习内容缺少经验列表。"},
    "Hermes answered what Pulse left out without its list.": {"zh-Hant": "Hermes 回傳的 Pulse 遺漏內容缺少清單。", "zh-Hans": "Hermes 返回的 Pulse 遗漏内容缺少列表。"},
    "Hermes brought the item up without its card.": {"zh-Hant": "Hermes 提出了該項目，卻沒有附上卡片。", "zh-Hans": "Hermes 提出了该项，却没有附上卡片。"},
    "Hermes answered the suggestion without the suggestion.": {"zh-Hant": "Hermes 回傳的建議不完整，缺少建議內容。", "zh-Hans": "Hermes 返回的建议不完整，缺少建议内容。"},
    "The host has no sync route for this.": {"zh-Hant": "主機沒有此項目的同步路徑。", "zh-Hans": "主机没有此项目的同步路径。"},
    "malformed host key": {"zh-Hant": "主機金鑰格式錯誤", "zh-Hans": "主机密钥格式错误"},
    "key id mismatch": {"zh-Hant": "金鑰 ID 不符", "zh-Hans": "密钥 ID 不符"},
    "Bad credentials": {"zh-Hant": "帳號或密碼錯誤", "zh-Hans": "账号或密码错误"},
    "Not a Hermes dashboard": {"zh-Hant": "不是 Hermes 主控台", "zh-Hans": "不是 Hermes 控制台"},
    "Network error": {"zh-Hant": "網路錯誤", "zh-Hans": "网络错误"},
    "Server error (HTTP %s)": {"zh-Hant": "伺服器錯誤（HTTP %s）", "zh-Hans": "服务器错误（HTTP %s）"},
    "response too large": {"zh-Hant": "回應過大", "zh-Hans": "响应过大"},
    "not found": {"zh-Hant": "找不到", "zh-Hans": "找不到"},
    "invalid dashboard URL: %s": {"zh-Hant": "主控台網址無效：%s", "zh-Hans": "控制台网址无效：%s"},
    "socket is not open": {"zh-Hant": "連線尚未開啟", "zh-Hans": "连接尚未打开"},
    "socket closed before open completed": {"zh-Hant": "連線在開啟完成前已關閉", "zh-Hans": "连接在打开完成前已关闭"},
    "socket closed before frame could be sent": {"zh-Hant": "連線在傳送封包前已關閉", "zh-Hans": "连接在发送数据包前已关闭"},
    "socket closed%s": {"zh-Hant": "連線已關閉%s", "zh-Hans": "连接已关闭%s"},
    "ping failed": {"zh-Hant": "連線測試失敗", "zh-Hans": "连接测试失败"},
    "This bot's chat could not be confirmed. Try again.": {"zh-Hant": "無法確認這個機器人的聊天室，請再試一次。", "zh-Hans": "无法确认这个机器人的聊天室，请再试一次。"},
    "Approvals and questions from Hermes wait on you, so they interrupt.": {"zh-Hant": "Hermes 的核准與問題會等你處理，因此會跳出提醒。", "zh-Hans": "Hermes 的批准与问题会等你处理，因此会弹出提醒。"},
    "Replies, failures and finished tasks from Hermes.": {"zh-Hant": "Hermes 的回覆、失敗與完成的任務。", "zh-Hans": "Hermes 的回复、失败与完成的任务。"},
    "Set the push relay's address first.": {"zh-Hant": "請先設定推播中繼器的位址。", "zh-Hans": "请先设置推送中继器的地址。"},
    "Turn on notifications on this device before pairing.": {"zh-Hant": "配對前，請先在此裝置開啟通知。", "zh-Hans": "配对前，请先在此设备开启通知。"},
    "Sign in to your dashboard before pairing.": {"zh-Hant": "配對前，請先登入你的主控台。", "zh-Hans": "配对前，请先登录你的控制台。"},
    "The plugin didn't say which pairing it made.": {"zh-Hant": "外掛沒有說明建立了哪一組配對。", "zh-Hans": "插件没有说明建立了哪一组配对。"},
    "The dashboard didn't take this phone's encryption key.": {"zh-Hant": "主控台沒有接受這支手機的加密金鑰。", "zh-Hans": "控制台没有接受这部手机的加密密钥。"},
    "The push relay's address isn't a URL Conduit can use.": {"zh-Hant": "推播中繼器的位址不是 Conduit 可用的網址。", "zh-Hans": "推送中继器的地址不是 Conduit 可用的网址。"},
    "The push relay must use HTTPS (or this phone's own loopback address).": {"zh-Hant": "推播中繼器必須使用 HTTPS（或這支手機本身的環回位址）。", "zh-Hans": "推送中继器必须使用 HTTPS（或这部手机本身的回环地址）。"},
    "The push relay's answer wasn't one Conduit understands.": {"zh-Hant": "推播中繼器的回應是 Conduit 無法理解的內容。", "zh-Hans": "推送中继器的响应是 Conduit 无法理解的内容。"},
    "This session": {"zh-Hant": "此工作階段", "zh-Hans": "此会话"},
    "Couldn't load Hermes' model catalog.": {"zh-Hant": "無法載入 Hermes 的模型目錄。", "zh-Hans": "无法载入 Hermes 的模型目录。"},
    "Bots Home, New Group Chat and Mention a Bot follow this order. Pinned bots stay first.": {"zh-Hant": "機器人首頁、新群組聊天與「提及機器人」都會依此順序排列；釘選的機器人始終排在最前。", "zh-Hans": "机器人首页、新群组聊天与「提及机器人」都会依此顺序排列；置顶的机器人始终排在最前。"},
    "This Hermes has no Bot Mode yet.": {"zh-Hant": "這個 Hermes 尚未支援機器人模式。", "zh-Hans": "这个 Hermes 尚未支持机器人模式。"},
    "Couldn't load your bots.": {"zh-Hant": "無法載入你的機器人。", "zh-Hans": "无法载入你的机器人。"},
    "No bots yet.": {"zh-Hant": "尚無機器人。", "zh-Hans": "尚无机器人。"},
    "No bots match “%s”.": {"zh-Hant": "沒有符合「%s」的機器人。", "zh-Hans": "没有符合「%s」的机器人。"},
    "This permanently deletes the bot's Hermes profile, with its chats, memory and skills. This can't be undone.": {"zh-Hant": "這會永久刪除此機器人的 Hermes 設定檔，連同其聊天、記憶與技能，且無法復原。", "zh-Hans": "这会永久删除此机器人的 Hermes 配置文件，连同其聊天、记忆与技能，且无法恢复。"},
    "The host rings the phone calls go to at once, with no chat and no model, and says where it went.": {"zh-Hant": "主機會立即撥打電話來電要響的那支手機，不開聊天室、不用模型，並會說明撥打結果。", "zh-Hans": "主机会立即拨打电话来电要响的那部手机，不开聊天室、不用模型，并会说明拨打结果。"},
    "When a job you asked about is done, Hermes calls you so you can talk it through. Your phone rings like a phone call; where it can't, a “Hermes wants to talk” notification comes instead: tap Talk to answer.": {"zh-Hant": "當你問過的工作完成時，Hermes 會打電話給你，讓你直接討論。你的手機會像一般電話一樣響起；無法這樣做時，則會改以「Hermes 想跟你談談」的通知代替：點「接聽」來接聽。", "zh-Hans": "当你问过的工作完成时，Hermes 会打电话给你，让你直接讨论。你的手机会像一般电话一样响起；无法这样做时，则会改以「Hermes 想跟你谈谈」的通知代替：点「接听」来接听。"},
    "On this phone. Off, a “Hermes wants to talk” notification comes instead: tap Talk to answer.": {"zh-Hant": "在這支手機上。關閉時，則會改以「Hermes 想跟你談談」的通知代替：點「接聽」來接聽。", "zh-Hans": "在这部手机上。关闭时，则会改以「Hermes 想跟你谈谈」的通知代替：点「接听」来接听。"},
    "Use the same ringtone as other bots": {"zh-Hant": "與其他機器人使用相同鈴聲", "zh-Hans": "与其他机器人使用相同铃声"},
    "Each bot can ring with its own tone, any sound on this phone.": {"zh-Hant": "每個機器人都能用自己的鈴聲，任選這支手機上的任何聲音。", "zh-Hans": "每个机器人都能用自己的铃声，任选这部手机上的任何声音。"},
    "Calls from %s connect on their own after the wait. Decline while it rings to stop it. A call never answers while you're on another call. Android may keep the call ringing until you tap Answer when the app is closed.": {"zh-Hant": "%s 的來電在等待後會自動接通。響鈴時按拒絕即可停止。你通話中時來電不會自動接聽。App 關閉時，Android 可能會讓電話一直響到你點「接聽」。", "zh-Hans": "%s 的来电在等待后会自动接通。响铃时按拒绝即可停止。你通话中时来电不会自动接听。App 关闭时，Android 可能会让电话一直响到你点「接听」。"},
    "A call you answer starts on the speaker instead of the earpiece, unless headphones or a car are connected. For every bot, on this phone. Takes effect once live voice is added.": {"zh-Hant": "你接聽的來電會從喇叭開始播放，而不是聽筒，除非已連接耳機或車用裝置。適用於每一個機器人，僅限這支手機。加入即時語音後生效。", "zh-Hans": "你接听的来电会从扬声器开始播放，而不是听筒，除非已连接耳机或车载装置。适用于每个机器人，仅限这部手机。加入实时语音后生效。"},
    "Save note": {"zh-Hant": "儲存備註", "zh-Hans": "保存备注"},
    "Hermes didn't take that change. The settings are back as the host keeps them.": {"zh-Hant": "Hermes 沒有接受這項變更，設定已還原為主機保存的內容。", "zh-Hans": "Hermes 没有接受这项变更，设置已还原为主机保存的内容。"},
    "Ask in any chat or voice call: “Call me when the tests finish.” Your phone rings once the job is done, and answering opens that chat.": {"zh-Hant": "在任何聊天室或語音通話中提出：「測試完成時打電話給我。」工作完成後你的手機會響起，接聽就會開啟該聊天室。", "zh-Hans": "在任何聊天室或语音通话中提出：「测试完成时打电话给我。」工作完成后你的手机会响起，接听就会打开该聊天室。"},
    "%s / %s. One line per thing worth a call; Hermes checks it before each call it decides to make.": {"zh-Hant": "%s / %s。每件值得一通電話的事寫一行；Hermes 會在決定撥打前先檢查這些內容。", "zh-Hans": "%s / %s。每件值得一通电话的事写一行；Hermes 会在决定拨打前先检查这些内容。"},
    "Search skills, tools": {"zh-Hant": "搜尋技能、工具", "zh-Hans": "搜索技能、工具"},
    "Text": {"zh-Hant": "文字", "zh-Hans": "文字"},
    "The size and face of chat text on this phone. Every message and reply follows it.": {"zh-Hant": "這支手機上聊天文字的大小與字型。每則訊息與回覆都套用。", "zh-Hans": "这部手机上聊天文字的大小与字体。每条消息与回复都套用。"},
    "Text size": {"zh-Hant": "文字大小", "zh-Hans": "文字大小"},
    "Font style": {"zh-Hant": "字型樣式", "zh-Hans": "字体样式"},
    "Typing": {"zh-Hant": "輸入", "zh-Hans": "输入"},
    "What the keyboard does while you write in the composer.": {"zh-Hant": "你在編輯器中寫字時鍵盤的行為。", "zh-Hans": "你在编辑器中写字时键盘的行为。"},
    "Off, Return starts a new line in your message.": {"zh-Hant": "關閉時，Return 會在訊息中換行。", "zh-Hans": "关闭时，Return 会在消息中换行。"},
    "Autocorrect and capitalise sentences": {"zh-Hant": "自動校正與句首大寫", "zh-Hans": "自动校正与句首大写"},
    "Corrects misspellings and starts each sentence with a capital.": {"zh-Hant": "校正錯字，並讓每個句子以大寫字母開始。", "zh-Hans": "校正错字，并让每个句子以大写字母开始。"},
    "Replies": {"zh-Hant": "回覆", "zh-Hans": "回复"},
    "How a long reply is drawn in the transcript.": {"zh-Hant": "長回覆在記錄中的顯示方式。", "zh-Hans": "长回复在记录中的显示方式。"},
    "Collapse long replies": {"zh-Hant": "折疊長回覆", "zh-Hans": "折叠长回复"},
    "A long reply starts folded, with Show more under it.": {"zh-Hant": "長回覆預設折疊，下方會顯示「顯示更多」。", "zh-Hans": "长回复默认折叠，下方会显示「显示更多」。"},
    "Collapse replies longer than": {"zh-Hant": "折疊超過以下長度的回覆", "zh-Hans": "折叠超过以下长度的回复"},
    "The largest file this phone stages for an upload.": {"zh-Hant": "這支手機暫存上傳的最大檔案。", "zh-Hans": "这部手机暂存上传的最大文件。"},
    "Attachment limit": {"zh-Hant": "附件上限", "zh-Hans": "附件上限"},
    "How the agent's working is shown in the chat.": {"zh-Hant": "代理程式的執行過程在聊天中的顯示方式。", "zh-Hans": "代理程序的执行过程在聊天中的显示方式。"},
    "Show tool steps as": {"zh-Hant": "工具步驟的顯示方式", "zh-Hans": "工具步骤的显示方式"},
    "Show scheduled-job reports in chat": {"zh-Hant": "在聊天中顯示排程工作報告", "zh-Hans": "在聊天中显示定时任务报告"},
    "A scheduled job's report appears in its chat when it runs.": {"zh-Hant": "排程工作執行時，其報告會出現在該聊天室中。", "zh-Hans": "定时任务运行时，其报告会出现在该聊天室中。"},
    "Feedback": {"zh-Hant": "反饋", "zh-Hans": "反馈"},
    "The touches this phone acknowledges.": {"zh-Hant": "這支手機回應的觸控。", "zh-Hans": "这部手机响应的触控。"},
    "A short buzz when a message is sent or held.": {"zh-Hant": "訊息送出或保留時短暫震動。", "zh-Hans": "消息发出或保留时短暂震动。"},
    "No messages yet. Say hello.": {"zh-Hant": "尚無訊息，打聲招呼吧。", "zh-Hans": "尚无消息，打声招呼吧。"},
    "Next, enter the address Hermes gave you on the sign-in screen. Change Connection signs out of this dashboard so you can enter it.": {"zh-Hant": "接著，輸入 Hermes 在登入畫面給你的位址。「變更連線」會登出這個主控台，讓你輸入它。", "zh-Hans": "接着，输入 Hermes 在登录界面给你的地址。「变更连接」会退出这个控制台，让你输入它。"},
    "Your connection": {"zh-Hant": "你的連線", "zh-Hans": "你的连接"},
    "How will this phone reach Hermes?": {"zh-Hant": "這支手機該如何連到 Hermes？", "zh-Hans": "这部手机该如何连到 Hermes？"},
    "Tailscale is installed on the Hermes machine.": {"zh-Hant": "Hermes 電腦上已安裝 Tailscale。", "zh-Hans": "Hermes 电脑上已安装 Tailscale。"},
    "Tailscale is installed on this phone.": {"zh-Hant": "這支手機上已安裝 Tailscale。", "zh-Hans": "这部手机上已安装 Tailscale。"},
    "Saved dashboard · %s": {"zh-Hant": "已儲存的主控台 · %s", "zh-Hans": "已保存的控制台 · %s"},
    "Need help connecting?": {"zh-Hant": "需要幫忙連線？", "zh-Hans": "需要帮助连接？"},
    "Next, enter the address Hermes gave you on the sign-in screen.": {"zh-Hant": "接著，在登入畫面輸入 Hermes 給你的位址。", "zh-Hans": "接着，在登录界面输入 Hermes 给你的地址。"},
    "http://100.x.x.x:9119 or https://…": {"zh-Hant": "http://100.x.x.x:9119 或 https://…", "zh-Hans": "http://100.x.x.x:9119 或 https://…"},
    "Change Connection": {"zh-Hant": "變更連線", "zh-Hans": "变更连接"},
    "Change Connection signs out of this dashboard so you can enter a different address.": {"zh-Hant": "「變更連線」會登出這個主控台，讓你輸入不同的位址。", "zh-Hans": "「变更连接」会退出这个控制台，让你输入不同的地址。"},
    "This Hermes has no Group Chat yet.": {"zh-Hant": "這個 Hermes 尚無群組聊天。", "zh-Hans": "这个 Hermes 尚无群组聊天。"},
    "Disband group chat": {"zh-Hant": "解散群組聊天", "zh-Hans": "解散群组聊天"},
    "Say something. Use @ to address one bot, or @all.": {"zh-Hant": "說點什麼。用 @ 指定某個機器人，或用 @all 指定全部。", "zh-Hans": "说点什么。用 @ 指定某个机器人，或用 @all 指定全部。"},
    "Retry sending: %s": {"zh-Hant": "重新傳送：%s", "zh-Hans": "重新发送：%s"},
    "It stops the room's work and can't be reopened.": {"zh-Hant": "這會停止群組的工作，且無法重新開啟。", "zh-Hans": "这会停止群组的工作，且无法重新开启。"},
    "%s needs approval": {"zh-Hant": "%s 需要核准", "zh-Hans": "%s 需要批准"},
    "Allow once": {"zh-Hant": "允許一次", "zh-Hans": "允许一次"},
    "React": {"zh-Hant": "反應", "zh-Hans": "反应"},
    "This phone": {"zh-Hant": "這支手機", "zh-Hans": "这部手机"},
    "After pairing, run these on the same Hermes profile. First confirm the local relay credential, then send a test. You should receive the test notification on this phone within a few seconds.": {"zh-Hant": "配對後，請在同一個 Hermes 設定檔執行這些步驟。先確認本機中繼器憑證，再傳送測試。你應該會在幾秒內在這支手機上收到測試通知。", "zh-Hans": "配对后，请在同一个 Hermes 配置文件运行这些步骤。先确认本机中继器凭据，再发送测试。你应该会在几秒内在这部手机上收到测试通知。"},
    "Another phone is paired. Pairing here moves its notifications to this one.": {"zh-Hant": "已有另一支手機完成配對。在這裡配對會將其通知移轉到這支手機。", "zh-Hans": "已有另一部手机完成配对。在这里配对会将其通知转移到这部手机。"},
    "Paired. Notifications and calls from %s now come to this phone.": {"zh-Hant": "已配對。來自 %s 的通知與來電現在會送到這支手機。", "zh-Hans": "已配对。来自 %s 的通知与来电现在会送到这部手机。"},
    "No relay is set. Enter your push relay's URL to turn on notifications.": {"zh-Hant": "尚未設定中繼器。輸入你的推播中繼器網址即可開啟通知。", "zh-Hans": "尚未设置中继器。输入你的推送中继器网址即可开启通知。"},
    "Use this phone's time zone (%s)": {"zh-Hant": "使用這支手機的時區（%s）", "zh-Hans": "使用这部手机的时区（%s）"},
    "Hour": {"zh-Hant": "小時", "zh-Hans": "小时"},
    "Minute": {"zh-Hant": "分鐘", "zh-Hans": "分钟"},
    "A chat you pin next goes on top.": {"zh-Hant": "你釘選的下一個聊天室會移到最上方。", "zh-Hans": "你置顶的下一个聊天室会移到最上方。"},
    "Sign out": {"zh-Hant": "登出", "zh-Hans": "退出登录"},
    "Reconnect only reconnects Conduit.": {"zh-Hant": "「重新連線」只會重新連線到 Conduit。", "zh-Hans": "「重新连接」只会重新连接到 Conduit。"},
    "Each dashboard keeps its own sign-in and cookies on this device.": {"zh-Hant": "每個主控台在這台裝置上都有自己的登入資訊與 cookie。", "zh-Hans": "每个控制台在这台设备上都有自己的登录信息与 cookie。"},
    "Dashboards": {"zh-Hant": "主控台", "zh-Hans": "控制台"},
    "Signed in as": {"zh-Hant": "目前登入", "zh-Hans": "当前登录"},
    "This dashboard's saved sign-in and cookies will be deleted from this device.": {"zh-Hant": "這個主控台在此裝置上保存的登入資訊與 cookie 將被刪除。", "zh-Hans": "这个控制台在此设备上保存的登录信息与 cookie 将被删除。"},
    "Sign in to your Hermes dashboard": {"zh-Hant": "登入你的 Hermes 主控台", "zh-Hans": "登录你的 Hermes 控制台"},
    "Dashboard URL": {"zh-Hant": "主控台網址", "zh-Hans": "控制台网址"},
    "Insecure connection: this http:// address isn't on a private or Tailscale network.": {"zh-Hant": "不安全的連線：此 http:// 位址不在私人或 Tailscale 網路中。", "zh-Hans": "不安全的连接：此 http:// 地址不在私人或 Tailscale 网络中。"},
    "Unencrypted connection": {"zh-Hant": "未加密的連線", "zh-Hans": "未加密的连接"},
    "%s is a public address reached over http://, so this connection is not encrypted. Your username, password, session token or Cloudflare secret, if entered, will be sent in cleartext and could be read or changed along the way.": {"zh-Hant": "%s 是公開位址，且透過 http:// 連線，連線本身未加密。若你已輸入使用者名稱、密碼、工作階段權杖或 Cloudflare 密鑰，它們將以明文傳送，可能在傳送途中被讀取或竄改。", "zh-Hans": "%s 是公开地址，并通过 http:// 连接，连接本身未加密。如果你已输入用户名、密码、会话令牌或 Cloudflare 密钥，它们将以明文发送，可能在发送途中被读取或篡改。"},
    "Connect anyway": {"zh-Hant": "仍要連線", "zh-Hans": "仍要连接"},
    "Move to…": {"zh-Hant": "移至…", "zh-Hans": "移至…"},
    "Add a comment": {"zh-Hant": "新增留言", "zh-Hans": "添加评论"},
    "Delete task": {"zh-Hant": "刪除任務", "zh-Hans": "删除任务"},
    "Delete task?": {"zh-Hant": "刪除任務？", "zh-Hans": "删除任务？"},
    "This permanently deletes “%s” and cannot be undone.": {"zh-Hant": "這會永久刪除「%s」，且無法復原。", "zh-Hans": "这会永久删除「%s」，且无法恢复。"},
    "%s. Sorts the table by this column": {"zh-Hant": "%s。依此欄排序表格", "zh-Hans": "%s。依此列排序表格"},
    "Open in Maps": {"zh-Hant": "在地圖中開啟", "zh-Hans": "在地图中打开"},
    "%s lines added, %s lines removed": {"zh-Hant": "新增 %s 行，移除 %s 行", "zh-Hans": "新增 %s 行，删除 %s 行"},
    "YOU'LL NEED": {"zh-Hant": "你會需要", "zh-Hans": "你会需要"},
    "Start timer": {"zh-Hant": "開始計時", "zh-Hans": "开始计时"},
    "Round %s": {"zh-Hant": "第 %s 輪", "zh-Hans": "第 %s 轮"},
    "system default": {"zh-Hant": "系統預設", "zh-Hans": "系统默认"},
    "Share what Health Connect holds": {"zh-Hant": "分享 Health Connect 保存的內容", "zh-Hans": "分享 Health Connect 保存的内容"},
    "Share where you are, at the detail you choose": {"zh-Hant": "以你選擇的詳細程度分享你的位置", "zh-Hans": "以你选择的详细程度分享你的位置"},
    "Your fingerprint, face or screen lock unlocks the saved sign-in when Conduit opens.": {"zh-Hant": "Conduit 開啟時，你的指紋、臉部或螢幕鎖定會解鎖已保存的登入。", "zh-Hans": "Conduit 打开时，你的指纹、面部或屏幕锁定会解锁已保存的登录。"},
    "Unlock with biometrics to open your saved sign-in": {"zh-Hant": "使用生物辨識解鎖已儲存的登入", "zh-Hans": "使用生物识别解锁已保存的登录"},
    "This dashboard is saved, but no screen lock is set up to guard it.": {"zh-Hant": "此儀表板已儲存，但尚未設定螢幕鎖定來保護它。", "zh-Hans": "此仪表板已保存，但尚未设置屏幕锁定来保护它。"},
    "Step %s of 2": {"zh-Hant": "步驟 %s / 2", "zh-Hans": "步骤 %s / 2"},
    "Free to use": {"zh-Hant": "免費使用", "zh-Hans": "免费使用"},
    "Connecting…": {"zh-Hant": "正在連線…", "zh-Hans": "正在连接…"},
    "Scan Code": {"zh-Hant": "掃描代碼", "zh-Hans": "扫描代码"},
    "Point the camera at the code Hermes shows. For an address shown as text, tap it.": {"zh-Hant": "將相機對準 Hermes 顯示的代碼。若顯示的是文字位址，請點它。", "zh-Hans": "将相机对准 Hermes 显示的代码。若显示的是文字地址，请点它。"},
    "That code isn't a dashboard address.": {"zh-Hant": "那個代碼不是主控台位址。", "zh-Hans": "那个代码不是控制台地址。"},
    "This device can't scan codes. Type or paste the address instead.": {"zh-Hant": "這台裝置無法掃描代碼，請改為輸入或貼上位址。", "zh-Hans": "这台设备无法扫描代码，请改为输入或粘贴地址。"},
    "Hermes rings you, ringtones, answer automatically": {"zh-Hant": "Hermes 會打電話給你、鈴聲、自動接聽", "zh-Hans": "Hermes 会打电话给你、铃声、自动接听"},
    "Who can find what your bots hold": {"zh-Hant": "誰能找到你的機器人保存的內容", "zh-Hans": "谁能找到你的机器人保存的内容"},
    "Cloudflare Tunnel (free)": {"zh-Hant": "Cloudflare Tunnel（免費）", "zh-Hans": "Cloudflare Tunnel（免费）"},
    "No Tailscale needed: Cloudflare gives the dashboard a public HTTPS address you enter in Conduit.": {"zh-Hant": "不需要 Tailscale：Cloudflare 會為主控台提供一個公開 HTTPS 位址，輸入 Conduit 即可。", "zh-Hans": "不需要 Tailscale：Cloudflare 会为主控台提供一个公开 HTTPS 地址，输入 Conduit 即可。"},
    "Want a free public address without Tailscale's install? Choose Cloudflare Tunnel.": {"zh-Hant": "想要免費的公開位址又不想安裝 Tailscale？選擇 Cloudflare Tunnel。", "zh-Hans": "想要免费的公开地址又不想安装 Tailscale？选择 Cloudflare Tunnel。"},
    "Reach Hermes with a Cloudflare Tunnel": {"zh-Hant": "用 Cloudflare Tunnel 連到 Hermes", "zh-Hans": "用 Cloudflare Tunnel 连到 Hermes"},
    "A free Cloudflare Tunnel gives Conduit a public HTTPS address for your dashboard — no Tailscale needed:": {"zh-Hant": "免費的 Cloudflare Tunnel 會為你的主控台提供公開 HTTPS 位址，不需要 Tailscale：", "zh-Hans": "免费的 Cloudflare Tunnel 会为你的主控台提供公开 HTTPS 地址，不需要 Tailscale："},
    "cloudflared is installed on the Hermes machine.": {"zh-Hant": "Hermes 電腦上已安裝 cloudflared。", "zh-Hans": "Hermes 电脑上已安装 cloudflared。"},
    "Hermes starts a quick tunnel for the dashboard (cloudflared tunnel --url http://localhost:9119, with your dashboard port), or a named tunnel on your own domain.": {"zh-Hant": "Hermes 會為主控台建立快速隧道（cloudflared tunnel --url http://localhost:9119，請換成你的主控台連接埠），或在你自己的網域上建立命名隧道。", "zh-Hans": "Hermes 会为主控台建立快速隧道（cloudflared tunnel --url http://localhost:9119，请换成你的主控台端口），或在你自己的域名上建立命名隧道。"},
    "A quick tunnel's address changes when it restarts, and anyone who finds it can try to sign in — keep your dashboard password strong. A named tunnel on your own domain (optionally behind Cloudflare Access) is steadier. Conduit itself never exposes your machine; the tunnel runs on the Hermes machine.": {"zh-Hant": "快速通道的位址在重啟後會改變，而且任何人找到它都能試著登入，請保持主控台密碼夠強。自有網域的命名通道（可再加上 Cloudflare Access）更穩定。Conduit 本身不會對外公開你的電腦；通道是在 Hermes 電腦上運行的。", "zh-Hans": "快速隧道的地址在重启后会改变，而且任何人找到它都能尝试登录，请保持控制台密码足够强。自有域名的命名隧道（可再加上 Cloudflare Access）更稳定。Conduit 本身不会对外公开你的电脑；隧道是在 Hermes 电脑上运行的。"},
    "Ask Hermes to set up a Cloudflare Tunnel": {"zh-Hant": "請 Hermes 設定 Cloudflare Tunnel", "zh-Hans": "请 Hermes 设置 Cloudflare Tunnel"},
    "Please put my Hermes dashboard behind a free Cloudflare Tunnel so I can reach Conduit from anywhere without Tailscale: a quick tunnel is fine to start (cloudflared tunnel --url http://localhost:<dashboard port>), or a named tunnel on a domain I own if I have one. Keep dashboard authentication enabled, and tell me the exact HTTPS address to enter in Conduit.": {"zh-Hant": "請幫我的 Hermes 主控台建立免費的 Cloudflare Tunnel，讓我不用 Tailscale 也能隨處使用 Conduit：先用快速通道即可（cloudflared tunnel --url http://localhost:<主控台連接埠>），若我有自有網域則用命名通道。請保持主控台驗證開啟，並告訴我要在 Conduit 輸入的確切 HTTPS 位址。", "zh-Hans": "请帮我的 Hermes 控制台建立免费的 Cloudflare Tunnel，让我不用 Tailscale 也能随处使用 Conduit：先用快速隧道即可（cloudflared tunnel --url http://localhost:<控制台端口>），若我有自有域名则用命名隧道。请保持控制台验证开启，并告诉我要输入的确切 HTTPS 地址。"},
    "Hermes · %s": {"zh-Hant": "Hermes · %s", "zh-Hans": "Hermes · %s"},
    "On your screen": {"zh-Hant": "在你的螢幕上", "zh-Hans": "在你的屏幕上"},
    "Cloudflare Access": {"zh-Hant": "Cloudflare Access", "zh-Hans": "Cloudflare Access"},
    "Only for a dashboard behind Cloudflare Access. Create a service token in Cloudflare Zero Trust and paste its Client ID and secret; the secret stays on this device, bound to this dashboard's address.": {"zh-Hant": "僅適用於位於 Cloudflare Access 後方的主控台。請在 Cloudflare Zero Trust 建立服務權杖，並貼上其 Client ID 與密鑰；密鑰只會留在這台裝置上，並綁定這個主控台的位址。", "zh-Hans": "仅适用于位于 Cloudflare Access 后面的控制台。请在 Cloudflare Zero Trust 创建服务令牌，并粘贴其 Client ID 与密钥；密钥只会留在这台设备上，并绑定这个控制台的地址。"},
    "Saved — leave blank to keep it": {"zh-Hant": "已保存，留空即可保留", "zh-Hans": "已保存，留空即可保留"},
    "Save Cloudflare Access Token": {"zh-Hant": "保存 Cloudflare Access 權杖", "zh-Hans": "保存 Cloudflare Access 令牌"},
    "Clear Cloudflare Access Token": {"zh-Hant": "清除 Cloudflare Access 權杖", "zh-Hans": "清除 Cloudflare Access 令牌"},
    "Reconnect if sign-in was refused.": {"zh-Hant": "若登入被拒絕，請重新連線。", "zh-Hans": "若登录被拒绝，请重新连接。"},
    "If the tunnel sits behind Cloudflare Access, create a service token there and paste its Client ID and secret on the sign-in screen.": {"zh-Hant": "如果通道位於 Cloudflare Access 後方，請在那裡建立服務權杖，並在登入畫面貼上其 Client ID 與密鑰。", "zh-Hans": "如果隧道位于 Cloudflare Access 后面，请在那里创建服务令牌，并在登录界面粘贴其 Client ID 与密钥。"},
    "App updates": {"zh-Hant": "應用程式更新", "zh-Hans": "应用更新"},
    "Auto-update": {"zh-Hant": "自動更新", "zh-Hans": "自动更新"},
    "Wi-Fi only": {"zh-Hant": "僅限 Wi-Fi", "zh-Hans": "仅限 Wi-Fi"},
    "Stable": {"zh-Hant": "穩定版", "zh-Hans": "稳定版"},
    "Pre-release": {"zh-Hant": "預發行版", "zh-Hans": "预发布版"},
    "Release channel": {"zh-Hant": "發行頻道", "zh-Hans": "发布频道"},
    "Check for updates": {"zh-Hant": "檢查更新", "zh-Hans": "检查更新"},
    "Checking for updates…": {"zh-Hant": "正在檢查更新…", "zh-Hans": "正在检查更新…"},
    "Download": {"zh-Hant": "下載", "zh-Hans": "下载"},
    "Install": {"zh-Hant": "安裝", "zh-Hans": "安装"},
    "Version": {"zh-Hant": "版本", "zh-Hans": "版本"},
    "Current version": {"zh-Hant": "目前版本", "zh-Hans": "当前版本"},
    "Current version %s": {"zh-Hant": "目前版本 %s", "zh-Hans": "当前版本 %s"},
    "Latest version": {"zh-Hant": "最新版本", "zh-Hans": "最新版本"},
    "Last checked": {"zh-Hant": "上次檢查", "zh-Hans": "上次检查"},
    "Never": {"zh-Hant": "從未", "zh-Hans": "从未"},
    "From GitHub Releases": {"zh-Hant": "來自 GitHub Releases", "zh-Hans": "来自 GitHub Releases"},
    "Version %s is available": {"zh-Hant": "版本 %s 已推出", "zh-Hans": "版本 %s 已发布"},
    "Version %s is available.": {"zh-Hant": "版本 %s 已推出。", "zh-Hans": "版本 %s 已发布。"},
    "Version %s is downloaded and ready to install.": {"zh-Hant": "版本 %s 已下載，可以安裝了。", "zh-Hans": "版本 %s 已下载，可以安装了。"},
    "Version %s is ready to install": {"zh-Hant": "版本 %s 可以安裝了", "zh-Hans": "版本 %s 可以安装了"},
    "Downloading version %s": {"zh-Hant": "正在下載版本 %s", "zh-Hans": "正在下载版本 %s"},
    "Downloading…": {"zh-Hant": "正在下載…", "zh-Hans": "正在下载…"},
    "Downloading… %s percent done": {"zh-Hant": "正在下載…已完成 %s%", "zh-Hans": "正在下载…已完成 %s%"},
    "Conduit is downloading its update.": {"zh-Hant": "Conduit 正在下載更新。", "zh-Hans": "Conduit 正在下载更新。"},
    "Tap to install the update.": {"zh-Hant": "點按即可安裝更新。", "zh-Hans": "点按即可安装更新。"},
    "A downloaded app update is ready to install.": {"zh-Hant": "已下載的應用程式更新可以安裝了。", "zh-Hans": "已下载的应用更新可以安装了。"},
    "Download new versions automatically, then tap to install.": {"zh-Hant": "自動下載新版本，然後點按即可安裝。", "zh-Hans": "自动下载新版本，然后点按即可安装。"},
    "Only download automatically on unmetered networks.": {"zh-Hant": "僅在未計量網路上自動下載。", "zh-Hans": "仅在未计量网络上自动下载。"},
    "With auto-update off, a new version appears here and at the top of Settings instead of downloading.": {"zh-Hant": "關閉自動更新時，新版本會出現在此處與設定頂部，而不會自動下載。", "zh-Hans": "关闭自动更新时，新版本会出现在此处与设置顶部，而不会自动下载。"},
    "Pre-release versions may be less stable.": {"zh-Hant": "預發行版可能比較不穩定。", "zh-Hans": "预发布版可能不太稳定。"},
    "Updates come from GitHub Releases over HTTPS. Android only installs an update signed with the same key as this app.": {"zh-Hant": "更新來自 GitHub Releases（透過 HTTPS）。Android 只會安裝與此應用程式使用相同金鑰簽署的更新。", "zh-Hans": "更新来自 GitHub Releases（通过 HTTPS）。Android 只会安装与此应用使用相同密钥签名的更新。"},
    "You're up to date.": {"zh-Hant": "已是最新版本。", "zh-Hans": "已是最新版本。"},
    "The download didn't finish. Try again.": {"zh-Hant": "下載未完成，請再試一次。", "zh-Hans": "下载未完成，请再试一次。"},
    "Couldn't check for updates. Try again.": {"zh-Hant": "無法檢查更新，請再試一次。", "zh-Hans": "无法检查更新，请再试一次。"},
}

def cmd_gen(cat):
    for _p, _t in OVERRIDES.items():
        if _p in cat: cat[_p][1].update(_t)
        else:
            # Android-only wording (no iOS catalog entry): synthesize one,
            # English pattern plus the languages OVERRIDES translates.
            entry = {'en': _p}; entry.update(_t)
            cat[catalog.norm(_p)] = (_p, entry)
    used = {}
    for f in kt_files():
        for lit in ktlex.lex(open(f).read()):
            p = pattern_of(lit)
            if p and p in cat: used[p] = True
    names = {p: res_name(p) for p in used}
    assert len(set(names.values())) == len(names), 'resource name collision'
    def to_android(t):   # iOS specifiers -> %s / %1$s
        return re.sub(r'%(\d+\$)?(?:@|lld|ld|d|u|lu)', lambda m: '%' + (m.group(1) or '') + 's', t)
    def write(folder, entries):
        d = os.path.join(RES, folder); os.makedirs(d, exist_ok=True)
        lines = ['<?xml version="1.0" encoding="utf-8"?>',
                 '<!-- Generated by tools/l10n/l10n.py from the iOS String Catalogs. Do not edit by hand. -->',
                 '<resources>']
        for name, text in sorted(entries.items()):
            lines.append('    <string name="%s" formatted="false">%s</string>' % (name, xml_text(text)))
        lines.append('</resources>\n')
        open(os.path.join(d, 'l10n_strings.xml'), 'w').write('\n'.join(lines))
    def is_plural(p): return isinstance(cat[p][1].get('en'), dict)
    def forms(p, lang):
        v = cat[p][1].get(lang)
        if v is None: return {}
        return v if isinstance(v, dict) else {'other': v}
    dflt = {}
    for p in used:
        if is_plural(p):
            for c, t in forms(p, 'en').items(): dflt['%s_%s' % (names[p], c)] = to_android(t)
            dflt.setdefault('%s_other' % names[p], p)
        else: dflt[names[p]] = p
    per_lang = {}
    dropped = []
    for lang, folder in FOLDER.items():
        e = {}
        for p in used:
            for c, t in forms(p, lang).items():
                val = to_android(t)
                ok = ph_count(val) <= ph_count(p) if is_plural(p) else ph_count(val) == ph_count(p)
                if not ok: dropped.append((lang, p)); continue
                e[('%s_%s' % (names[p], c)) if is_plural(p) else names[p]] = val
        per_lang[folder] = e
    # Plural categories some languages have (few/many) but English doesn't
    # still need a default-locale entry, or release lint fails them as
    # ExtraTranslation. The default text is the English "other" form;
    # English plural rules only ever select one/other.
    for e in per_lang.values():
        for key in e:
            if key not in dflt:
                base = key.rsplit('_', 1)[0]
                dflt[key] = dflt.get(base + '_other') or dflt.get(base) or key
    write('values', dflt)
    for folder, e in per_lang.items():
        write(folder, e)
    # locales for Android 13+ system settings, and keep the generated names from being shrunk
    os.makedirs(os.path.join(RES, 'xml'), exist_ok=True)
    tags = ['en', 'de', 'es', 'fr', 'id', 'it', 'ja', 'ko', 'pl', 'pt-BR', 'ru', 'tr', 'zh-Hans', 'zh-Hant']
    open(os.path.join(RES, 'xml/locales_config.xml'), 'w').write(
        '<?xml version="1.0" encoding="utf-8"?>\n<locale-config xmlns:android="http://schemas.android.com/apk/res/android">\n'
        + ''.join('    <locale android:name="%s" />\n' % t for t in tags) + '</locale-config>\n')
    os.makedirs(os.path.join(RES, 'raw'), exist_ok=True)
    open(os.path.join(RES, 'raw/keep_l10n.xml'), 'w').write(
        '<?xml version="1.0" encoding="utf-8"?>\n<resources xmlns:tools="http://schemas.android.com/tools"\n'
        '    tools:keep="@string/l_*" />\n')
    print('strings:', len(used), 'languages:', len(FOLDER), 'dropped (placeholder mismatch):', len(dropped))
    for d in dropped[:10]: print('  dropped', d)
    return used

def cmd_report(cat, used):
    """Words in the UI the iOS catalogs don't have (or that we left alone)."""
    miss = {}
    for f in kt_files():
        if f.endswith(SKIP_FILES[:-2]) and not f.endswith('ProfileSettings.kt'): continue
        src = open(f).read()
        for lit in ktlex.lex(src):
            p = pattern_of(lit)
            if p is None or p in cat: continue
            if not re.search(r'[A-Za-z]{3,}.* [A-Za-z]|^[A-Z][a-z]{3,}', p): continue
            pre = src[max(0, lit.start - 40):lit.start].rstrip()
            if not re.search(r'(Text\(|\b(?:text|title|label|placeholder|subtitle|contentDescription|description|hint|message|help|detail)\s*=|[A-Z]\w*\()$', pre): continue
            miss.setdefault(os.path.relpath(f, SRC), []).append(p)
    stale = {}
    for f in kt_files('ui'):
        src = open(f).read()
        for lit in ktlex.lex(src):
            p_ = pattern_of(lit)
            if p_ is None or p_ not in cat: continue
            if re.search(r'\btrf?\(\s*$', src[max(0, lit.start - 12):lit.start]): continue
            if stale_scope(src, lit.start):
                stale.setdefault(os.path.relpath(f, SRC), []).append(p_)
    out = ['# Localization status', '',
           'Generated by `python3 tools/l10n/l10n.py gen --ios <hermes-conduit>`; see the PR that added App language.', '',
           '## Not translated: the iOS catalogs have no entry', '',
           'Shown in English in every language until iOS has a translation to copy (port, don\'t invent).', '']
    for f, ps in sorted(miss.items()):
        out.append('### `%s`' % f)
        out += ['- ' + p.replace('\n', ' ') for p in dict.fromkeys(ps)]
        out.append('')
    out += ['## Translated in the catalogs but built once at launch', '',
            'These sit in top-level `val`s, objects or enum entries, which are built once, so a language pick would not',
            'reach them. Wrap them where they are drawn (`Text(tr(item.title))`) or turn the `val` into a `get()`.', '']
    for f, ps in sorted(stale.items()):
        out.append('### `%s`' % f)
        out += ['- ' + x.replace('\n', ' ') for x in dict.fromkeys(ps)]
        out.append('')
    open(os.path.join(ROOT, 'docs/superpowers/L10N-untranslated.md'), 'w').write('\n'.join(out))
    print('untranslated listed:', sum(len(set(v)) for v in miss.values()))

if __name__ == '__main__':
    ap = argparse.ArgumentParser(); ap.add_argument('mode', choices=['wrap', 'gen', 'rest']); ap.add_argument('--ios', required=True)
    a = ap.parse_args()
    cat = {k: v for k, v in catalog.load(a.ios).items()}
    if a.mode == 'wrap': cmd_wrap(cat)
    elif a.mode == 'rest': cmd_rest(cat)
    else: cmd_report(cat, cmd_gen(cat))
