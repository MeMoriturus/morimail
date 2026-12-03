#!/usr/bin/env python3
"""mailadmin - lightweight web admin for docker-mailserver (stdlib only).

Features: login, list/add/delete mail accounts, change password,
manage aliases, view mail logs, container status/restart.
All privileged actions run `docker exec mailserver setup ...` with
strict input validation (no shell).
"""
import html
import http.server
import json
import os
import re
import secrets
import subprocess
import time
import urllib.parse

BASE = os.path.dirname(os.path.abspath(__file__))
PW_FILE = os.path.join(BASE, '.admin_pw')
PORT = int(os.environ.get('MAILADMIN_PORT', '8787'))
CONTAINER = 'mailserver'
DOMAINS = tuple(d.strip().lower() for d in
                os.environ.get('MAILADMIN_DOMAINS', 'example.com').split(',')
                if d.strip())
DOMAIN = DOMAINS[0]
PROTECTED = set(a.strip().lower() for a in
                os.environ.get('MAILADMIN_PROTECTED', '').split(',') if a.strip())
SESSION_TTL = 12 * 3600

MAILSERVER_DIR = os.path.join(os.path.dirname(BASE), 'mailserver')
ENV_PATH = os.path.join(MAILSERVER_DIR, 'mailserver.env')
HOST_RE = re.compile(
    r'^(?=.{1,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,}$')

sessions = {}
EMAIL_RE = re.compile(r'^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$')
FIND_EMAIL_RE = re.compile(r'[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}')


def get_admin_pw():
    if os.path.exists(PW_FILE):
        with open(PW_FILE) as f:
            return f.read().strip()
    pw = secrets.token_urlsafe(18)
    with open(PW_FILE, 'w') as f:
        f.write(pw)
    os.chmod(PW_FILE, 0o600)
    print('ADMIN_PASSWORD=' + pw, flush=True)
    return pw


ADMIN_PW = get_admin_pw()


ANSI_RE = re.compile(r'\x1b\[[0-9;]*m')


def strip_ansi(s):
    return ANSI_RE.sub('', s or '')


def sh(*args, timeout=30):
    try:
        p = subprocess.run(['docker', *args], capture_output=True,
                           text=True, timeout=timeout)
        return p.returncode, strip_ansi(p.stdout), strip_ansi(p.stderr)
    except Exception as e:  # noqa: BLE001
        return 99, '', str(e)


def valid_email(e):
    return bool(EMAIL_RE.match(e or '')) and any(
        (e or '').lower().endswith('@' + d) for d in DOMAINS) \
        and len(e) <= 120


def valid_any_email(e):
    return bool(EMAIL_RE.match(e or '')) and len(e) <= 120


def valid_password(p):
    return isinstance(p, str) and 6 <= len(p) <= 64


def extract_emails(text):
    return sorted(set(m.group(0).lower()
                      for m in FIND_EMAIL_RE.finditer(text or '')))


def read_env():
    kv = {}
    try:
        with open(ENV_PATH) as f:
            for ln in f:
                s = ln.strip()
                if not s or s.startswith('#') or '=' not in s:
                    continue
                k, _, v = s.partition('=')
                kv[k.strip()] = v.strip()
    except FileNotFoundError:
        pass
    return kv


def write_relay(host, port, user, password):
    lines = []
    try:
        with open(ENV_PATH) as f:
            lines = f.read().splitlines()
    except FileNotFoundError:
        lines = []
    out = []
    for ln in lines:
        s = ln.strip()
        if (s and not s.startswith('#') and '=' in s
                and s.partition('=')[0].strip() in (
                    'RELAY_HOST', 'RELAY_PORT', 'RELAY_USER',
                    'RELAY_PASSWORD')):
            continue
        out.append(ln)
    if host:
        out += ['RELAY_HOST=' + host,
                'RELAY_PORT=' + str(port),
                'RELAY_USER=' + user,
                'RELAY_PASSWORD=' + password]
    with open(ENV_PATH, 'w') as f:
        f.write('\n'.join(out) + '\n')


def apply_relay():
    p = subprocess.run(['docker', 'compose', 'up', '-d'],
                       cwd=MAILSERVER_DIR, capture_output=True,
                       text=True, timeout=180)
    return p.returncode, (p.stdout + p.stderr)[-600:]


def read_accounts():
    """真实账号只认 postfix-accounts.cf（每行 邮箱|密码哈希）。
    旧版从 `setup email list` 输出里抓所有邮箱，会把账号名下的
    [ aliases -> ... ] 一行里的别名地址误报成账号，已修。"""
    rc, out, _ = sh('exec', CONTAINER, 'cat',
                    '/tmp/docker-mailserver/postfix-accounts.cf')
    accounts = []
    if rc == 0:
        for line in (out or '').splitlines():
            s = line.strip()
            if not s or s.startswith('#'):
                continue
            e = s.split('|')[0].strip().lower()
            if e:
                accounts.append(e)
    return accounts


def read_aliases():
    """别名只认 postfix-virtual.cf，按文件里的先后顺序解析（别名在前、目标在后）。
    旧版用排序过的邮箱集合猜顺序，me@ 会排在 muse1@ 前面导致方向反转，已修。"""
    rc, out, _ = sh('exec', CONTAINER, 'cat',
                    '/tmp/docker-mailserver/postfix-virtual.cf')
    aliases = []
    if rc == 0:
        for line in (out or '').splitlines():
            s = line.strip()
            if not s or s.startswith('#'):
                continue
            parts = s.replace(',', ' ').split()
            if len(parts) >= 2:
                aliases.append({'alias': parts[0].lower(),
                                'target': parts[1].lower()})
    return aliases


def api_state():
    rc3, out3, _ = sh('ps', '--filter', 'name=' + CONTAINER,
                      '--format', '{{.Status}}')
    return {
        'ok': True,
        'accounts': read_accounts(),
        'aliases': read_aliases(),
        'container': (out3 or '').strip() or 'unknown',
        'email_rc': 0,
        'alias_rc': 0,
    }


LOGIN_HTML = """<!doctype html><html lang="zh"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>邮局小后台</title><style>
body{font-family:system-ui,sans-serif;background:#fafafa;color:#111111;
margin:0;padding:32px 16px} .box{max-width:380px;margin:0 auto;background:#fff;
border:1px solid #e5e5e5;border-radius:8px;padding:24px}
h1{font-size:20px;margin:0 0 4px} p.sub{color:#737373;font-size:13px;margin:0 0 16px}
input{width:100%;box-sizing:border-box;padding:10px 12px;font-size:15px;
border:1px solid #cccccc;border-radius:6px;margin-bottom:12px}
button{width:100%;padding:11px;font-size:15px;border:0;border-radius:6px;
background:#111111;color:#fff} .err{color:#111111;font-weight:600;font-size:13px}
</style></head><body><div class="box">
<h1>邮局小后台</h1><p class="sub">轻量邮局管理面板</p>
<!--msg-->
<form method="post" action="/login">
<input type="password" name="password" placeholder="管理密码" autocomplete="current-password">
<button type="submit">进入</button></form></div></body></html>"""

DASH_HTML = """<!doctype html><html lang="zh"><head><meta charset="utf-8"><meta name="csrf" content="<!--csrf-->">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>邮局小后台</title><style>
body{font-family:system-ui,sans-serif;background:#fafafa;color:#111111;margin:0;padding:16px}
.wrap{max-width:640px;margin:0 auto} h1{font-size:20px}
.card{background:#fff;border:1px solid #e5e5e5;border-radius:8px;padding:16px;margin-bottom:14px}
.card h2{font-size:15px;margin:0 0 10px;color:#111111}
.row{display:flex;gap:8px;margin-bottom:8px;flex-wrap:wrap}
input,select{flex:1;min-width:0;padding:9px 10px;font-size:14px;border:1px solid #cccccc;border-radius:6px}
button{padding:9px 14px;font-size:14px;border:0;border-radius:6px;background:#111111;color:#fff}
button.ghost{background:#eeeeee;color:#111111} button.danger{background:#fff;color:#111111;border:1px solid #111111}
.item{display:flex;justify-content:space-between;align-items:center;padding:8px 0;border-top:1px solid #eeeeee;font-size:14px}
.item small{color:#737373} pre{background:#111111;color:#ffffff;border-radius:6px;
padding:12px;font-size:12px;overflow:auto;max-height:320px;white-space:pre-wrap}
.top{display:flex;justify-content:space-between;align-items:center;margin-bottom:12px}
a.logout{font-size:13px;color:#737373} .ok{color:#111111;font-size:13px} .err{color:#111111;font-weight:600;font-size:13px}
.status{font-size:13px;color:#737373}
</style></head><body><div class="wrap">
<div class="top"><h1>邮局小后台</h1><a class="logout" href="/logout">退出</a></div>
<div class="card"><h2>状态</h2><div class="status" id="status">加载中…</div>
<div class="row" style="margin-top:8px"><button class="ghost" onclick="doRestart()">重启邮局容器</button>
<button class="ghost" onclick="loadLogs()">查看日志</button></div></div>
<div class="card"><h2>邮箱账号</h2><div id="accounts"></div>
<div class="row"><input id="new-email" placeholder="新邮箱，如 hi@example.com">
<input id="new-pass" type="text" placeholder="密码（6位以上）" style="max-width:170px">
<button onclick="addAccount()">添加</button></div><div id="acc-msg"></div></div>
<div class="card"><h2>别名</h2><div id="aliases"></div>
<div class="row"><input id="alias-a" placeholder="别名，如 all@example.com">
<input id="alias-t" placeholder="投递到，如 you@example.com">
<button onclick="addAlias()">添加</button></div><div id="alias-msg"></div></div>
<div class="card"><h2>发件中继</h2>
<div class="status" id="relay-status">加载中…</div>
<div class="row"><input id="relay-host" placeholder="中继地址，如 smtp.example.com">
<input id="relay-port" placeholder="端口" value="587" style="max-width:90px"></div>
<div class="row"><input id="relay-user" placeholder="中继用户名（一般是邮箱）">
<input id="relay-pass" type="password" placeholder="中继密码 / SMTP 密钥"></div>
<div class="row"><button onclick="saveRelay()">保存并应用</button>
<button class="ghost" onclick="delRelay()">关闭中继</button></div>
<div id="relay-msg"></div>
<p class="status">如果服务器封了 25 端口出站，发件需要走中继。保存后邮局容器会重建，约一分钟生效，期间收信短暂中断。密钥只保存在你自己的服务器上。</p></div>
<div class="card"><h2>邮件日志</h2><pre id="logs">点「查看日志」加载…</pre></div>
</div><script>
async function jget(u){const r=await fetch(u);return r.json()}
async function jpost(u,d){const r=await fetch(u,{method:'POST',
headers:{'Content-Type':'application/x-www-form-urlencoded',
'X-CSRF':document.querySelector('meta[name=csrf]').content},
body:new URLSearchParams(d)});return r.json()}
function esc(s){return s.replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]))}
async function refresh(){
 const s=await jget('/api/state');
 document.getElementById('status').textContent='容器：'+s.container+' ｜ 账号 '+s.accounts.length+' 个 ｜ 别名 '+s.aliases.length+' 条';
 document.getElementById('accounts').innerHTML=s.accounts.map(a=>
  `<div class="item"><span>${esc(a)}</span><span>
   <button class="ghost" onclick="chpass('${esc(a)}')">改密码</button>
   <button class="danger" onclick="delAccount('${esc(a)}')">删除</button></span></div>`).join('')||'<small>暂无</small>';
 document.getElementById('aliases').innerHTML=s.aliases.map(x=>
  `<div class="item"><span>${esc(x.alias)} <small>→ ${esc(x.target)}</small></span>
   <button class="danger" onclick="delAlias('${esc(x.alias)}','${esc(x.target)}')">删除</button></span></div>`).join('')||'<small>暂无</small>';
}
async function addAccount(){
 const email=document.getElementById('new-email').value.trim();
 const password=document.getElementById('new-pass').value;
 const r=await jpost('/api/account/add',{email,password});
 msg('acc-msg',r); if(r.ok)refresh();
}
async function delAccount(email){
 if(!confirm('确定删除 '+email+' 吗？'))return;
 const r=await jpost('/api/account/del',{email}); msg('acc-msg',r); if(r.ok)refresh();
}
async function chpass(email){
 const password=prompt('给 '+email+' 设新密码（6位以上）：'); if(!password)return;
 const r=await jpost('/api/account/passwd',{email,password}); msg('acc-msg',r);
}
async function addAlias(){
 const alias=document.getElementById('alias-a').value.trim();
 const target=document.getElementById('alias-t').value.trim();
 const r=await jpost('/api/alias/add',{alias,target}); msg('alias-msg',r); if(r.ok)refresh();
}
async function delAlias(alias,target){
 if(!confirm('确定删除别名 '+alias+' 吗？'))return;
 const r=await jpost('/api/alias/del',{alias,target}); msg('alias-msg',r); if(r.ok)refresh();
}
async function loadLogs(){
 document.getElementById('logs').textContent='加载中…';
 const r=await jget('/api/logs?n=150');
 document.getElementById('logs').textContent=r.logs||'(空)';
}
async function doRestart(){
 if(!confirm('确定重启邮局容器吗？收信会中断约半分钟。'))return;
 const r=await jpost('/api/restart',{}); alert(r.ok?'已发送重启指令':'失败：'+(r.error||''));
 setTimeout(refresh,8000);
}
function msg(id,r){document.getElementById(id).innerHTML=
 r.ok?'<span class="ok">✓ '+(esc(r.msg||'ok'))+'</span>':'<span class="err">✗ '+esc(r.error||r.msg||'失败')+'</span>'}
async function loadRelay(){
 const r=await jget('/api/relay');
 document.getElementById('relay-status').textContent=r.enabled?
  ('已启用：'+r.host+':'+r.port+'（'+r.user+'）'):'未启用（当前仅收信）';
 if(r.host)document.getElementById('relay-host').value=r.host;
 if(r.port)document.getElementById('relay-port').value=r.port;
 if(r.user)document.getElementById('relay-user').value=r.user;
}
async function saveRelay(){
 const host=document.getElementById('relay-host').value.trim();
 const port=document.getElementById('relay-port').value.trim()||'587';
 const user=document.getElementById('relay-user').value.trim();
 const password=document.getElementById('relay-pass').value;
 document.getElementById('relay-msg').innerHTML='<span class="status">应用中，约一分钟…</span>';
 const r=await jpost('/api/relay',{host,port,user,password});
 msg('relay-msg',r); loadRelay();
}
async function delRelay(){
 if(!confirm('确定关闭发件中继吗？之后将只能收信、不能发信。'))return;
 const r=await jpost('/api/relay',{host:'',port:'',user:'',password:''});
 msg('relay-msg',r); loadRelay();
}
refresh();
loadRelay();
</script></body></html>"""


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = 'mailadmin/1.0'

    def log_message(self, *a):
        pass

    def _token(self):
        for part in self.headers.get('Cookie', '').split(';'):
            k, _, v = part.strip().partition('=')
            if k == 'sess':
                return v
        return None

    def authed(self):
        t = self._token()
        return t in sessions and sessions[t][0] > time.time()

    def csrf_ok(self):
        t = self._token()
        if t not in sessions:
            return False
        return secrets.compare_digest(self.headers.get('X-CSRF', ''), sessions[t][1])

    def send_html(self, body, code=200, cookie=None):
        data = body.encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        if cookie:
            self.send_header('Set-Cookie', cookie)
        self.end_headers()
        self.wfile.write(data)

    def send_json(self, obj, code=200):
        data = json.dumps(obj, ensure_ascii=False).encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def read_form(self):
        try:
            n = int(self.headers.get('Content-Length', 0) or 0)
        except ValueError:
            n = 0
        raw = self.rfile.read(min(n, 65536)).decode('utf-8', 'replace')
        return dict(urllib.parse.parse_qsl(raw))

    def do_GET(self):  # noqa: C901
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path == '/logout':
            sessions.pop(self._token(), None)
            self.send_response(302)
            self.send_header('Location', '/')
            self.send_header('Set-Cookie', 'sess=; Path=/; Max-Age=0')
            self.end_headers()
            return
        if not self.authed():
            self.send_html(LOGIN_HTML)
            return
        if path == '/api/state':
            self.send_json(api_state())
            return
        if path == '/api/logs':
            q = urllib.parse.parse_qs(parsed.query)
            try:
                n = min(max(int(q.get('n', ['150'])[0]), 20), 500)
            except ValueError:
                n = 150
            rc, out, err = sh('exec', CONTAINER, 'setup', 'debug',
                              'show-mail-logs', timeout=25)
            text = out or err or '(empty)'
            self.send_json({'ok': rc == 0, 'logs': text[-20000:]})
            return
        if path == '/api/relay':
            kv = read_env()
            self.send_json({'ok': True,
                            'host': kv.get('RELAY_HOST', ''),
                            'port': kv.get('RELAY_PORT', '587'),
                            'user': kv.get('RELAY_USER', ''),
                            'enabled': bool(kv.get('RELAY_HOST', ''))})
            return
        self.send_html(DASH_HTML.replace('<!--csrf-->', sessions[self._token()][1]))

    def do_POST(self):  # noqa: C901
        path = urllib.parse.urlparse(self.path).path
        if path == '/login':
            f = self.read_form()
            if f.get('password') == ADMIN_PW:
                tok = secrets.token_urlsafe(24)
                sessions[tok] = (time.time() + SESSION_TTL, secrets.token_urlsafe(24))
                self.send_html(
                    '<meta http-equiv="refresh" content="0;url=/" />',
                    cookie=('sess=%s; HttpOnly; SameSite=Lax' % tok) + ('; Secure' if os.environ.get('MAILADMIN_COOKIE_SECURE') == '1' else '') + '; Path=/')
            else:
                self.send_html(LOGIN_HTML.replace(
                    '<!--msg-->',
                    '<p class="err">密码不对，再试试~</p>'), code=401)
            return
        if not self.authed():
            self.send_json({'ok': False, 'error': 'unauthorized'}, 401)
            return
        if not self.csrf_ok():
            self.send_json({'ok': False, 'error': 'bad csrf token'}, 403)
            return
        f = self.read_form()

        if path == '/api/account/add':
            email = f.get('email', '').strip().lower()
            pw = f.get('password', '')
            if not valid_email(email):
                return self.send_json(
                    {'ok': False, 'error': '邮箱格式不对（仅限 @%s）' % ' / @'.join(DOMAINS)})
            if not valid_password(pw):
                return self.send_json({'ok': False, 'error': '密码要 6-64 位'})
            if email in read_accounts():
                return self.send_json({'ok': False, 'error': '这个账号已经存在啦'})
            if any(a['alias'] == email for a in read_aliases()):
                return self.send_json(
                    {'ok': False, 'error': '这个地址已经是别名啦，先删掉那条别名再建账号'})
            rc, out, err = sh('exec', CONTAINER, 'setup', 'email', 'add',
                              email, pw, timeout=60)
            return self.send_json({'ok': rc == 0,
                                   'msg': (out or err or 'ok')[:500]})

        if path == '/api/account/del':
            email = f.get('email', '').strip().lower()
            if not valid_email(email):
                return self.send_json({'ok': False, 'error': '邮箱格式不对'})
            if email in PROTECTED:
                return self.send_json({'ok': False, 'error': '主账号不能删哦'})
            rc, out, err = sh('exec', CONTAINER, 'setup', 'email', 'del',
                              email, timeout=60)
            return self.send_json({'ok': rc == 0,
                                   'msg': (out or err or 'ok')[:500]})

        if path == '/api/account/passwd':
            email = f.get('email', '').strip().lower()
            pw = f.get('password', '')
            if not valid_email(email):
                return self.send_json({'ok': False, 'error': '邮箱格式不对'})
            if not valid_password(pw):
                return self.send_json({'ok': False, 'error': '密码要 6-64 位'})
            rc, out, err = sh('exec', CONTAINER, 'setup', 'email', 'update',
                              email, pw, timeout=60)
            return self.send_json({'ok': rc == 0,
                                   'msg': (out or err or 'ok')[:500]})

        if path == '/api/alias/add':
            alias = f.get('alias', '').strip().lower()
            target = f.get('target', '').strip().lower()
            if not valid_email(alias):
                return self.send_json(
                    {'ok': False, 'error': '别名格式不对（仅限 @%s）' % ' / @'.join(DOMAINS)})
            if not valid_any_email(target):
                return self.send_json({'ok': False, 'error': '目标邮箱格式不对'})
            accounts = read_accounts()
            aliases = read_aliases()
            if alias in accounts:
                return self.send_json(
                    {'ok': False, 'error': '这个地址本身就是邮箱账号，不能再拿来当别名喔'})
            if any(a['alias'] == alias for a in aliases):
                return self.send_json({'ok': False, 'error': '这个别名已经有了'})
            if (any(target.endswith('@' + d) for d in DOMAINS) and target not in accounts
                    and all(a['alias'] != target for a in aliases)):
                return self.send_json(
                    {'ok': False, 'error': '投递目标 %s 不是现有的邮箱账号，信投过去会没人收——'
                                            '是不是把「别名」和「投递到」两个框填反啦？' % target})
            rc, out, err = sh('exec', CONTAINER, 'setup', 'alias', 'add',
                              alias, target, timeout=60)
            return self.send_json({'ok': rc == 0,
                                   'msg': (out or err or 'ok')[:500]})

        if path == '/api/alias/del':
            alias = f.get('alias', '').strip().lower()
            target = f.get('target', '').strip().lower()
            if not valid_email(alias):
                return self.send_json({'ok': False, 'error': '别名格式不对'})
            if not valid_any_email(target):
                return self.send_json({'ok': False, 'error': '目标邮箱格式不对'})
            rc, out, err = sh('exec', CONTAINER, 'setup', 'alias', 'del',
                              alias, target, timeout=60)
            return self.send_json({'ok': rc == 0,
                                   'msg': (out or err or 'ok')[:500]})

        if path == '/api/restart':
            rc, out, err = sh('restart', CONTAINER, timeout=60)
            return self.send_json({'ok': rc == 0,
                                   'msg': (out or err or 'ok')[:300]})

        if path == '/api/relay':
            host = f.get('host', '').strip().lower()
            port_s = f.get('port', '').strip()
            user = f.get('user', '').strip()
            pw = f.get('password', '')
            if not host:
                write_relay('', 0, '', '')
                rc, msg = apply_relay()
                return self.send_json(
                    {'ok': rc == 0, 'msg': '已关闭发件中继。' + msg[-200:]})
            if not HOST_RE.match(host):
                return self.send_json({'ok': False, 'error': '中继地址格式不对'})
            try:
                port = int(port_s)
                assert 1 <= port <= 65535
            except (ValueError, AssertionError):
                return self.send_json({'ok': False, 'error': '端口要是 1-65535'})
            if not (1 <= len(user) <= 128) or '\n' in user:
                return self.send_json({'ok': False, 'error': '用户名不对'})
            if not (1 <= len(pw) <= 128) or '\n' in pw:
                return self.send_json(
                    {'ok': False, 'error': '密码不对（1-128 位，不能换行）'})
            write_relay(host, port, user, pw)
            rc, msg = apply_relay()
            return self.send_json(
                {'ok': rc == 0,
                 'msg': '已保存并应用，容器重建中，约一分钟后生效。' + msg[-200:]})

        self.send_json({'ok': False, 'error': 'unknown action'}, 404)


def main():
    # prune expired sessions occasionally
    now = time.time()
    for t in [t for t, (exp, _c) in sessions.items() if exp < now]:
        sessions.pop(t, None)
    bind = os.environ.get('MAILADMIN_BIND', '127.0.0.1')
    srv = http.server.ThreadingHTTPServer((bind, PORT), Handler)
    print('mailadmin listening on port %d' % PORT, flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
