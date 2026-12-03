#!/usr/bin/env python3
"""MoriMail webmail — a tiny single-file web mail client (stdlib only).

Login is IMAP authentication against your mail server; the password is
kept only in the in-memory session, never written to disk. Mail bodies
are shown as plain text (HTML is stripped to text, never rendered).

Serve it behind an HTTPS reverse proxy (the deploy script uses Caddy);
it binds 127.0.0.1 by default. Configuration via environment:
  WEBMAIL_BIND, WEBMAIL_PORT (default 127.0.0.1:8788)
  WEBMAIL_IMAP_HOST, WEBMAIL_IMAP_PORT (default 127.0.0.1:993)
  WEBMAIL_SMTP_HOST, WEBMAIL_SMTP_PORT (default 127.0.0.1:587)
  WEBMAIL_COOKIE_SECURE=1   add Secure to the session cookie (HTTPS)
  WEBMAIL_TLS_VERIFY=0      relax certificate checks for loopback only
                            (default: always verify)
"""
import datetime
import email
import email.header
import email.utils
import html
import http.cookies
import http.server
import imaplib
import os
import re
import secrets
import smtplib
import socket
import socketserver
import ssl
import time
import urllib.parse
from html.parser import HTMLParser

HOST = os.environ.get('WEBMAIL_BIND', '127.0.0.1')
PORT = int(os.environ.get('WEBMAIL_PORT', '8788'))
SESSION_TTL = 12 * 3600
IMAP_HOST = os.environ.get('WEBMAIL_IMAP_HOST', '127.0.0.1')
IMAP_PORT = int(os.environ.get('WEBMAIL_IMAP_PORT', '993'))
SMTP_HOST = os.environ.get('WEBMAIL_SMTP_HOST', '127.0.0.1')
SMTP_PORT = int(os.environ.get('WEBMAIL_SMTP_PORT', '587'))
COOKIE_SECURE = os.environ.get('WEBMAIL_COOKIE_SECURE', '') == '1'
TLS_VERIFY = os.environ.get('WEBMAIL_TLS_VERIFY', '1') != '0'
LOOPBACK = ('127.0.0.1', 'localhost', '::1')


def tls_context(host):
    """Verified TLS by default. WEBMAIL_TLS_VERIFY=0 relaxes checks only
    for loopback (the mail cert names the public hostname, which cannot
    match 127.0.0.1; loopback has no man-in-the-middle)."""
    ctx = ssl.create_default_context()
    if not TLS_VERIFY and host in LOOPBACK:
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
    return ctx
EMAIL_RE = re.compile(r'^[^@\s<>]+@[^@\s<>]+\.[^@\s<>]+$')

# Folders: IMAP name -> display name. Delete moves to Trash (recoverable); only deleting in Trash is permanent.
FOLDER_NAMES = {'INBOX': 'Inbox', 'Trash': 'Trash', 'Junk': 'Junk',
                'Sent': 'Sent', 'Drafts': 'Drafts'}
FOLDER_ORDER = ['INBOX', 'Trash', 'Junk', 'Sent', 'Drafts']
FOLDER_RE = re.compile(r'^[A-Za-z0-9._-]+$')

sessions = {}  # sid -> (addr, password, expiry, csrf_token)
# Failed-login throttling: per (source IP, account), 5 failures per 10 minutes
LOGIN_FAILS = {}
LOGIN_FAIL_LIMIT = 5
LOGIN_FAIL_WINDOW = 600


def valid_folder(name):
    return name if (name and FOLDER_RE.fullmatch(name)) else 'INBOX'


def folder_label(name):
    return FOLDER_NAMES.get(name, name)


def fmt_size(n):
    if n is None:
        return ''
    if n < 1024:
        return f'{n} B'
    if n < 1024 * 1024:
        return f'{n / 1024:.1f} KB'
    return f'{n / 1024 / 1024:.1f} MB'


def before_date(days):
    d = datetime.date.today() - datetime.timedelta(days=days)
    return d.strftime('%d-%b-%Y')  # IMAP BEFORE requires DD-Mon-YYYY


def esc(s):
    return html.escape(s or '', quote=True)


def decode_hdr(v):
    if not v:
        return ''
    try:
        return str(email.header.make_header(email.header.decode_header(v)))
    except Exception:
        return v


class TagStripper(HTMLParser):
    def __init__(self):
        super().__init__()
        self.out = []
        self._skip = 0  # drop style/script content

    def handle_starttag(self, tag, attrs):
        if tag in ('style', 'script'):
            self._skip += 1

    def handle_endtag(self, tag):
        if tag in ('style', 'script') and self._skip:
            self._skip -= 1

    def handle_data(self, d):
        if not self._skip:
            self.out.append(d)

    def get_text(self):
        return ''.join(self.out)


def strip_html(s):
    p = TagStripper()
    try:
        p.feed(s)
    except Exception:
        pass
    t = p.get_text()
    t = re.sub(r'[ \t]+', ' ', t)
    t = re.sub(r'\n{3,}', '\n\n', t)
    return t.strip()


def short_date(v):
    try:
        dt = email.utils.parsedate_to_datetime(v)
        return dt.strftime('%m-%d %H:%M')
    except Exception:
        return (v or '')[:16]


def imap_conn(addr, pw):
    m = imaplib.IMAP4_SSL(IMAP_HOST, IMAP_PORT, ssl_context=tls_context(IMAP_HOST))
    m.login(addr, pw)
    return m


def with_imap(addr, pw, fn):
    m = imap_conn(addr, pw)
    try:
        return fn(m)
    finally:
        try:
            m.logout()
        except Exception:
            pass


def list_folders(m):
    """Return folder names that exist on the account, sorted by FOLDER_ORDER."""
    typ, data = m.list()
    names = []
    for line in (data or []):
        if not line:
            continue
        s = line.decode('utf-8', 'ignore') if isinstance(line, bytes) else str(line)
        mm = re.search(r'"[^"]*"\s+"?([^"\s]+)"?\s*$', s) or re.search(r'\s(\S+)\s*$', s)
        if mm:
            names.append(mm.group(1))
    if 'INBOX' not in names:
        names.insert(0, 'INBOX')
    return sorted(set(names), key=lambda n: (FOLDER_ORDER.index(n) if n in FOLDER_ORDER else 99, n))


def list_messages(addr, pw, folder='INBOX', limit=50):
    folder = valid_folder(folder)

    def _do(m):
        folders = list_folders(m)
        m.select(folder)
        typ, data = m.uid('search', None, 'ALL')
        uids = data[0].split() if data and data[0] else []
        msgs = []
        for uid in uids[-limit:]:
            typ, f = m.uid('fetch', uid,
                           '(UID FLAGS BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE)])')
            uidnum, flags, raw = None, '', b''
            for part in f:
                if isinstance(part, tuple) and len(part) == 2:
                    head = part[0].decode('utf-8', 'ignore')
                    um = re.search(r'UID (\d+)', head)
                    fm = re.search(r'FLAGS \(([^)]*)\)', head)
                    if um:
                        uidnum = um.group(1)
                    if fm:
                        flags = fm.group(1)
                    raw = part[1]
            if uidnum is None:
                continue
            hm = email.message_from_bytes(raw)
            msgs.append({
                'uid': uidnum,
                'from': decode_hdr(hm.get('From')),
                'subject': decode_hdr(hm.get('Subject')) or '(No subject)',
                'date': short_date(hm.get('Date')),
                'unseen': '\\Seen' not in flags,
            })
        msgs.reverse()
        typ, und = m.uid('search', None, 'UNSEEN')
        unseen = len(und[0].split()) if und and und[0] else 0
        typ, all_ = m.uid('search', None, 'ALL')
        total = len(all_[0].split()) if all_ and all_[0] else 0
        return msgs, unseen, total, folders
    return with_imap(addr, pw, _do)


def get_message(addr, pw, uid, folder='INBOX'):
    if not re.fullmatch(r'\d+', uid):
        return None
    folder = valid_folder(folder)

    def _do(m):
        m.select(folder)
        typ, data = m.uid('fetch', uid.encode(), '(BODY.PEEK[] FLAGS)')
        raw, flags = None, ''
        for part in data:
            if isinstance(part, tuple) and len(part) == 2:
                head = part[0].decode('utf-8', 'ignore')
                fm = re.search(r'FLAGS \(([^)]*)\)', head)
                if fm:
                    flags = fm.group(1)
                raw = part[1]
        if not raw:
            return None
        msg = email.message_from_bytes(raw)
        text, htmlpart = None, None

        def _part_text(p):
            # Legacy Message compat: avoid get_content() (EmailMessage only)
            try:
                payload = p.get_payload(decode=True)
            except Exception:
                return ''
            if payload is None:
                return ''
            charset = p.get_content_charset() or 'utf-8'
            try:
                return payload.decode(charset, errors='replace')
            except Exception:
                return payload.decode('utf-8', errors='replace')

        if msg.is_multipart():
            for p in msg.walk():
                ctype = p.get_content_type()
                if ctype == 'text/plain' and text is None:
                    text = _part_text(p)
                elif ctype == 'text/html' and htmlpart is None:
                    htmlpart = _part_text(p)
        else:
            ctype = msg.get_content_type()
            payload = _part_text(msg)
            if ctype == 'text/html':
                htmlpart = payload
            else:
                text = payload
        body = text if text else strip_html(htmlpart or '')
        # Mark as read
        try:
            m.uid('store', uid.encode(), '+FLAGS', '\\Seen')
        except Exception:
            pass
        return {
            'from': decode_hdr(msg.get('From')),
            'to': decode_hdr(msg.get('To')),
            'subject': decode_hdr(msg.get('Subject')) or '(No subject)',
            'date': decode_hdr(msg.get('Date')),
            'body': body.strip(),
            'unseen': '\\Seen' not in flags,
        }
    return with_imap(addr, pw, _do)


def _clean_uids(uids):
    out = []
    for u in (uids or []):
        u = str(u).strip()
        if re.fullmatch(r'\d+', u):
            out.append(u)
    return out


def _chunks(seq, n=200):
    for i in range(0, len(seq), n):
        yield seq[i:i + n]


def ensure_folder(m, name):
    """Create and subscribe the folder if missing (Dovecot usually creates it; this is a fallback)."""
    typ, _ = m.select(name)
    if typ == 'OK':
        return True
    try:
        m.create(name)
    except Exception:
        pass
    try:
        m.subscribe(name)
    except Exception:
        pass
    typ, _ = m.select(name)
    return typ == 'OK'


def search_uids(m, criteria):
    typ, data = m.uid('search', None, *criteria)
    if typ != 'OK' or not data or not data[0]:
        return []
    return [u.decode() for u in data[0].split()]


def total_size(m, uids):
    """Total bytes for a batch (RFC822.SIZE); None when too many to avoid slowing the page."""
    if not uids:
        return 0
    if len(uids) > 1000:
        return None
    total = 0
    for chunk in _chunks(uids, 200):
        typ, data = m.uid('fetch', ','.join(chunk), '(RFC822.SIZE)')
        if typ != 'OK':
            continue
        for part in (data or []):
            s = part.decode('utf-8', 'ignore') if isinstance(part, bytes) else str(part)
            mm = re.search(r'RFC822\.SIZE (\d+)', s)
            if mm:
                total += int(mm.group(1))
    return total


def move_uids(m, src, dest, uids):
    """Move mail from src to dest. Prefer IMAP MOVE; fall back to COPY + delete + one expunge."""
    uids = _clean_uids(uids)
    if not uids or src == dest:
        return 0
    if not ensure_folder(m, dest):
        return 0
    typ, _ = m.select(src)
    if typ != 'OK':
        return 0
    done = 0
    need_expunge = False
    for chunk in _chunks(uids):
        seq = ','.join(chunk)
        moved = False
        try:
            typ, _ = m.uid('MOVE', seq, dest)
            moved = (typ == 'OK')
        except Exception:
            moved = False
        if moved:
            done += len(chunk)
            continue
        typ, _ = m.uid('copy', seq, dest)
        if typ != 'OK':
            continue
        m.uid('store', seq, '+FLAGS', '\\Deleted')
        need_expunge = True
        done += len(chunk)
    if need_expunge:
        m.expunge()
    return done


def delete_uids_permanent(m, folder, uids):
    """Permanently delete (single expunge)."""
    uids = _clean_uids(uids)
    if not uids:
        return 0
    typ, _ = m.select(folder)
    if typ != 'OK':
        return 0
    for chunk in _chunks(uids):
        m.uid('store', ','.join(chunk), '+FLAGS', '\\Deleted')
    m.expunge()
    return len(uids)


def delete_message(addr, pw, uid, folder='INBOX'):
    """Delete one message: move to Trash normally (recoverable); permanent in Trash."""
    if not re.fullmatch(r'\d+', uid):
        return False
    folder = valid_folder(folder)

    def _do(m):
        if folder == 'Trash':
            return delete_uids_permanent(m, folder, [uid]) > 0
        return move_uids(m, folder, 'Trash', [uid]) > 0
    return with_imap(addr, pw, _do)


def bulk_action(addr, pw, folder, uids, action):
    """Bulk actions: delete (Trash/permanent), restore (Trash -> Inbox), seen (mark read)."""
    folder = valid_folder(folder)
    uids = _clean_uids(uids)

    def _do(m):
        if action == 'delete':
            if folder == 'Trash':
                return delete_uids_permanent(m, folder, uids)
            return move_uids(m, folder, 'Trash', uids)
        if action == 'restore':
            return move_uids(m, folder, 'INBOX', uids)
        if action == 'seen':
            typ, _ = m.select(folder)
            if typ != 'OK':
                return 0
            for chunk in _chunks(uids):
                m.uid('store', ','.join(chunk), '+FLAGS', '\\Seen')
            return len(uids)
        return 0
    return with_imap(addr, pw, _do)


# Cleanup rules: key -> (title, description, folder, criteria fn, action trash/permanent)
def cleanup_rules():
    return [
        ('smart90', '✨ One-click cleanup (recommended)', 'Move read mail older than 90 days to Trash',
         'INBOX', lambda: ['SEEN', 'BEFORE', before_date(90)], 'trash'),
        ('read30', 'Clean read mail · older than 30 days', 'Read mail older than 30 days',
         'INBOX', lambda: ['SEEN', 'BEFORE', before_date(30)], 'trash'),
        ('read180', 'Clean read mail · older than 180 days', 'Read mail older than 180 days',
         'INBOX', lambda: ['SEEN', 'BEFORE', before_date(180)], 'trash'),
        ('read365', 'Clean read mail · older than 1 year', 'Read mail older than 1 year',
         'INBOX', lambda: ['SEEN', 'BEFORE', before_date(365)], 'trash'),
        ('old90', 'Clean all old mail · older than 90 days', 'All mail older than 90 days, read or unread (unread mail is included; use with care)',
         'INBOX', lambda: ['BEFORE', before_date(90)], 'trash'),
        ('seen_all', 'Clean all read mail', 'Move all read mail in the inbox to Trash (use with care)',
         'INBOX', lambda: ['SEEN'], 'trash'),
        ('large5m', 'Clean large mail · over 5 MB', 'Mail with large attachments takes the most space',
         'INBOX', lambda: ['LARGER', '5242880'], 'trash'),
        ('inbox_all', 'Move entire inbox to Trash', '⚠️ Warning: empties the inbox (mail remains in Trash and can be restored within 30 days)',
         'INBOX', lambda: ['ALL'], 'trash'),
        ('empty_junk', 'Empty Junk', 'Permanently deletes the Junk folder. This cannot be undone.',
         'Junk', lambda: ['ALL'], 'permanent'),
        ('empty_trash', '🗑️ Empty Trash', 'Permanently deletes Trash. This cannot be undone.',
         'Trash', lambda: ['ALL'], 'permanent'),
    ]


def cleanup_stats(addr, pw):
    """How many messages/size each rule would clean now. Returns (rules_with_stats, folders)."""
    def _do(m):
        folders = list_folders(m)
        out = []
        for key, title, desc, folder, crit_fn, action in cleanup_rules():
            if folder != 'INBOX' and folder not in folders and key != 'empty_trash':
                continue
            typ, _ = m.select(folder)
            if typ != 'OK':
                out.append((key, title, desc, folder, action, 0, 0))
                continue
            uids = search_uids(m, crit_fn())
            out.append((key, title, desc, folder, action, len(uids), total_size(m, uids)))
        return out, folders
    return with_imap(addr, pw, _do)


def cleanup_run(addr, pw, rule_key):
    """Run one cleanup rule; return messages processed. Rules are allowlisted server-side against injection."""
    rule = None
    for r in cleanup_rules():
        if r[0] == rule_key:
            rule = r
            break
    if not rule:
        return 0
    _, _, _, folder, crit_fn, action = rule

    def _do(m):
        typ, _ = m.select(folder)
        if typ != 'OK':
            return 0
        uids = search_uids(m, crit_fn())
        if not uids:
            return 0
        if action == 'permanent':
            return delete_uids_permanent(m, folder, uids)
        return move_uids(m, folder, 'Trash', uids)
    return with_imap(addr, pw, _do)


def send_mail(addr, pw, to, subject, body):
    from email.message import EmailMessage
    msg = EmailMessage()
    msg['From'] = addr
    msg['To'] = to
    msg['Subject'] = subject or '(No subject)'
    msg['Date'] = email.utils.formatdate()
    msg.set_content(body or '')
    ctx = tls_context(SMTP_HOST)
    with smtplib.SMTP(SMTP_HOST, SMTP_PORT) as s:
        s.ehlo()
        s.starttls(context=ctx)
        s.ehlo()
        s.login(addr, pw)
        s.send_message(msg)


# ---------------- HTTP ----------------
CSS = """<style>
body{font-family:system-ui,-apple-system,sans-serif;background:#fafafa;color:#111111;
margin:0;padding:0} .wrap{max-width:640px;margin:0 auto;padding:16px}
h1{font-size:20px;margin:8px 0} h1 a{color:inherit;text-decoration:none}
.card{background:#fff;border:1px solid #e5e5e5;border-radius:8px;padding:16px;margin-bottom:12px}
input,textarea{width:100%;box-sizing:border-box;padding:10px 12px;font-size:15px;
border:1px solid #cccccc;border-radius:8px;margin-bottom:10px;background:#ffffff;color:#111111}
textarea{min-height:180px;resize:vertical}
button{padding:10px 18px;font-size:15px;border:0;border-radius:8px;background:#111111;color:#fff}
button.ghost{background:#eeeeee;color:#737373} a.btn{display:inline-block;padding:9px 16px;
font-size:14px;border-radius:8px;background:#111111;color:#fff;text-decoration:none}
a.ghostbtn{display:inline-block;padding:9px 16px;font-size:14px;border-radius:8px;
background:#eeeeee;color:#737373;text-decoration:none}
.mail{display:block;padding:12px 4px;border-bottom:1px solid #e5e5e5;text-decoration:none;color:inherit}
.mail:last-child{border-bottom:0} .mail.unseen{background:#eeeeee;border-radius:8px}
.mail .f{font-size:14px;color:#737373} .mail .s{font-size:15px;margin:2px 0}
.mail .d{font-size:12px;color:#737373} .dot{display:inline-block;width:8px;height:8px;
border-radius:50%;background:#111111;margin-right:6px}
pre.body{white-space:pre-wrap;word-break:break-word;font-family:inherit;font-size:15px;
line-height:1.7;margin:12px 0} .meta{font-size:13px;color:#737373;line-height:1.8}
.topbar{display:flex;justify-content:space-between;align-items:center;margin-bottom:4px}
.err{color:#111111;font-size:14px;margin-bottom:10px} .okmsg{color:#111111;font-size:14px;margin-bottom:10px}
.loginbox{max-width:360px;margin:60px auto}
.folders{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:10px}
.folders a{padding:6px 12px;font-size:13px;border-radius:999px;background:#eeeeee;color:#737373;text-decoration:none}
.folders a.on{background:#111111;color:#fff}
.mailrow{display:flex;align-items:flex-start;gap:8px;border-bottom:1px solid #e5e5e5}
.mailrow:last-child{border-bottom:0}
.mailrow .mail{flex:1;border-bottom:0}
.chk{width:20px;height:20px;margin-top:14px;accent-color:#111111;flex:none}
.toolbar{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-bottom:8px}
.toolbar button{padding:8px 13px;font-size:13px}
button.danger{background:#111111}
select.pill{padding:8px;border-radius:8px;border:1px solid #cccccc;background:#ffffff;font-size:14px}
.rule{display:flex;justify-content:space-between;gap:10px;align-items:center;padding:12px 0;border-bottom:1px solid #e5e5e5}
.rule:last-child{border-bottom:0}
.rule .t{font-size:15px} .rule .desc{font-size:13px;color:#737373;margin-top:2px}
.rule .cnt{font-size:13px;color:#111111;white-space:nowrap}
.rule button{white-space:nowrap}
button:disabled{opacity:.4}
</style>"""


def page(title, body, addr=None):
    nav = ''
    if addr:
        nav = (f'<div class="topbar"><span style="font-size:13px;color:#737373">{esc(addr)}</span>'
               f'<span><a class="ghostbtn" href="/cleanup">🧹 Cleanup</a> '
               f'<a class="ghostbtn" href="/compose">Compose</a> '
               f'<a class="ghostbtn" href="/logout">Log out</a></span></div>')
    return ('<!doctype html><html lang="en"><head><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            f'<title>{esc(title)} · MoriMail</title>{CSS}</head><body><div class="wrap">'
            f'{nav}<h1><a href="/inbox">MoriMail Webmail</a></h1>{body}</div></body></html>')


def login_page(err='', csrf=''):
    e = f'<div class="err">{esc(err)}</div>' if err else ''
    return ('<!doctype html><html lang="en"><head><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            f'<title>Log in · MoriMail</title>{CSS}</head><body><div class="wrap"><div class="loginbox">'
            f'<div class="card"><h1>MoriMail Webmail</h1>{e}'
            '<form method="post" action="/login">'
            f'<input type="hidden" name="csrf" value="{esc(csrf)}">'
            '<input name="email" placeholder="Email address" autocomplete="username">'
            '<input name="password" type="password" placeholder="Password" autocomplete="current-password">'
            '<button style="width:100%">Log in</button></form></div></div></div></body></html>')


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = 'webmail/1.0'

    def log_message(self, *a):
        pass

    def send_html(self, s, code=200, cookie=None):
        body = s.encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        if cookie:
            self.send_header('Set-Cookie', cookie)
        self.end_headers()
        self.wfile.write(body)

    def redirect(self, loc, cookie=None):
        self.send_response(302)
        self.send_header('Location', loc)
        if cookie:
            self.send_header('Set-Cookie', cookie)
        self.end_headers()

    def get_session(self):
        cookie = self.headers.get('Cookie', '')
        c = http.cookies.SimpleCookie()
        try:
            c.load(cookie)
        except Exception:
            return None
        if 'sid' not in c:
            return None
        sid = c['sid'].value
        s = sessions.get(sid)
        if not s:
            return None
        addr, pw, exp, csrf = s
        if exp < time.time():
            sessions.pop(sid, None)
            return None
        return (sid, addr, pw, csrf)

    def csrf_field(self, csrf):
        return f'<input type="hidden" name="csrf" value="{esc(csrf)}">'

    def csrf_ok(self, sess, form):
        return bool(sess) and secrets.compare_digest(form.get('csrf', ''), sess[3])

    def cookie_value(self, name):
        c = http.cookies.SimpleCookie()
        try:
            c.load(self.headers.get('Cookie', ''))
        except Exception:
            return ''
        return c[name].value if name in c else ''

    def send_login(self, err='', code=200):
        tok = secrets.token_urlsafe(24)
        cookie = f'lcsrf={tok}; Path=/; HttpOnly; SameSite=Lax' + ('; Secure' if COOKIE_SECURE else '')
        self.send_html(login_page(err, tok), code, cookie)

    def login_csrf_ok(self, form):
        want = self.cookie_value('lcsrf')
        return bool(want) and secrets.compare_digest(form.get('csrf', ''), want)

    def login_key(self, addr):
        return (self.client_address[0], (addr or '').strip().lower())

    def login_throttled(self, addr):
        key = self.login_key(addr)
        now = time.time()
        fails = [x for x in LOGIN_FAILS.get(key, []) if now - x < LOGIN_FAIL_WINDOW]
        LOGIN_FAILS[key] = fails
        return len(fails) >= LOGIN_FAIL_LIMIT

    def login_failed(self, addr):
        LOGIN_FAILS.setdefault(self.login_key(addr), []).append(time.time())

    def login_succeeded(self, addr):
        LOGIN_FAILS.pop(self.login_key(addr), None)

    def read_form(self):
        n = int(self.headers.get('Content-Length') or 0)
        raw = self.rfile.read(min(n, 2 * 1024 * 1024)).decode('utf-8', 'ignore')
        d = urllib.parse.parse_qs(raw)
        return {k: v[0] for k, v in d.items()}

    def read_form_multi(self):
        n = int(self.headers.get('Content-Length') or 0)
        raw = self.rfile.read(min(n, 2 * 1024 * 1024)).decode('utf-8', 'ignore')
        return urllib.parse.parse_qs(raw)

    # ---- routes ----
    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path, q = parsed.path, urllib.parse.parse_qs(parsed.query)
        sess = self.get_session()

        if path in ('/', '/inbox'):
            if not sess:
                return self.send_login()
            _, addr, pw, csrf = sess
            folder = valid_folder(q.get('folder', ['INBOX'])[0])
            try:
                msgs, unseen, total, folders = list_messages(addr, pw, folder)
            except Exception as e:
                return self.send_html(page(folder_label(folder),
                    f'<div class="card"><div class="err">Failed to load: {esc(str(e))}</div></div>', addr))
            tabs = ''.join(
                f'<a class="{"on" if f == folder else ""}" href="/inbox?folder={urllib.parse.quote(f)}">'
                f'{esc(folder_label(f))}</a>'
                for f in folders if f in FOLDER_NAMES or f == 'INBOX')
            items = []
            for m in msgs:
                cls = 'mail unseen' if m['unseen'] else 'mail'
                dot = '<span class="dot"></span>' if m['unseen'] else ''
                items.append(
                    f'<div class="mailrow"><input class="chk" type="checkbox" name="uids" value="{m["uid"]}">'
                    f'<a class="{cls}" href="/mail?uid={m["uid"]}&folder={urllib.parse.quote(folder)}">'
                    f'<div class="f">{dot}{esc(m["from"])}</div>'
                    f'<div class="s">{esc(m["subject"])}</div>'
                    f'<div class="d">{esc(m["date"])}</div></a></div>')
            badge = f' ({unseen} unread)' if unseen else ''
            if folder == 'Trash':
                bulk_btns = ('<button class="ghost" type="submit" name="action" value="restore">Restore selected</button>'
                             '<button class="danger" type="submit" name="action" value="delete">Delete permanently</button>')
            else:
                bulk_btns = ('<button class="ghost" type="submit" name="action" value="seen">Mark as read</button>'
                             '<button type="submit" name="action" value="delete">Delete selected</button>')
            # Note: the selection <script> must come after the list (end of body),
            # otherwise checkboxes are not parsed yet and querySelectorAll finds nothing.
            toolbar = (
                '<div class="toolbar"><label style="font-size:13px">'
                '<input type="checkbox" id="allchk" style="width:16px;height:16px;accent-color:#111111"> Select all on this page</label>'
                f'<span class="meta" id="selcnt">0 selected · {total} total</span>{bulk_btns}</div>')
            clean_tip = ('<div class="card" style="background:#eeeeee"><div style="font-size:15px">🧹 Mailbox cleanup</div>'
                         '<div class="meta">Bulk delete, one-click cleanup of old read mail, and emptying Trash are all here.</div>'
                         '<a class="btn" href="/cleanup" style="margin-top:8px">Open cleanup</a></div>'
                         ) if folder == 'INBOX' else ''
            body = (f'<div class="folders">{tabs}</div>'
                    f'<form method="post" action="/bulk" id="bulkform">{self.csrf_field(csrf)}'
                    f'<input type="hidden" name="folder" value="{esc(folder)}">'
                    f'<div class="card"><h1 style="font-size:16px">{esc(folder_label(folder))}{badge}</h1>'
                    + (toolbar + ''.join(items) if items else '<div class="meta">Nothing here yet.</div>')
                    + '</div></form>' + clean_tip
                    + '<script>'
                      'var cbs=document.querySelectorAll(".chk"),'
                      'cnt=document.getElementById("selcnt"),'
                      'allchk=document.getElementById("allchk");'
                      'function upd(){var n=0;cbs.forEach(function(c){if(c.checked)n++});'
                      f'cnt.textContent=n+" selected · {total} total";'
                      'if(allchk)allchk.checked=(cbs.length>0&&n===cbs.length)}'
                      'cbs.forEach(function(c){c.addEventListener("change",upd)});'
                      'if(allchk)allchk.addEventListener("change",function(e){'
                      'cbs.forEach(function(c){c.checked=e.target.checked});upd()});'
                      'upd();'
                      'document.getElementById("bulkform").addEventListener("submit",function(e){'
                      'var a=(e.submitter&&e.submitter.value)||"";var n=0;'
                      'cbs.forEach(function(c){if(c.checked)n++});'
                      'if(!n){e.preventDefault();alert("Select at least one message first.");return}'
                      'if(a==="delete"){var t=document.querySelector("input[name=folder]").value==="Trash"'
                      '?"Permanently delete "+n+(n===1?" selected message":" selected messages")+"? This cannot be undone.":"Move "+n+(n===1?" selected message":" selected messages")+" to Trash?";'
                      'if(!confirm(t))e.preventDefault()}});'
                      '</script>')
            return self.send_html(page(folder_label(folder), body, addr))

        if path == '/cleanup':
            if not sess:
                return self.redirect('/')
            _, addr, pw, csrf = sess
            done = q.get('done', [''])[0]
            okmsg = (f'<div class="card"><div class="okmsg">✓ Cleanup complete. {esc(done)} {"message" if done == "1" else "messages"} processed.</div></div>'
                     if done.isdigit() and int(done) > 0 else '')
            try:
                stats, folders = cleanup_stats(addr, pw)
            except Exception as e:
                return self.send_html(page('Cleanup',
                    f'<div class="card"><div class="err">Failed to load: {esc(str(e))}</div></div>', addr))
            rows = []
            for key, title, desc, folder, action, cnt, size in stats:
                noun = 'message' if cnt == 1 else 'messages'
                cnt_txt = f'{cnt} {noun}' + (f' · {fmt_size(size)}' if size else '')
                dis = ' disabled' if cnt == 0 else ''
                verb = 'Permanently delete' if action == 'permanent' else 'Move to Trash'
                rows.append(
                    f'<div class="rule"><div><div class="t">{esc(title)}</div>'
                    f'<div class="desc">{esc(desc)} ({esc(folder_label(folder))})</div></div>'
                    f'<div style="text-align:right"><div class="cnt">{cnt_txt}</div>'
                    f'<form method="post" action="/cleanup/do" '
                    f'onsubmit="return confirm(\'{verb} {cnt} {noun}?\')">'
                    f'{self.csrf_field(csrf)}'
                    f'<input type="hidden" name="rule" value="{key}">'
                    f'<button type="submit"{dis}>Clean up</button></form></div></div>')
            body = (okmsg + '<div class="card"><h1 style="font-size:16px">🧹 Clean up mail</h1>'
                    '<div class="meta">Deleting moves mail to <b>Trash</b> by default, so mistakes can be restored from Trash; '
                    'only Empty Trash / Empty Junk deletes permanently. Each button shows how many messages it would clean now, and asks once more before cleaning.</div>'
                    + ''.join(rows) + '</div>'
                    '<a class="ghostbtn" href="/inbox?folder=Trash">View Trash</a> '
                    '<a class="ghostbtn" href="/inbox">Back to inbox</a>')
            return self.send_html(page('Clean up mail', body, addr))

        if path == '/mail':
            if not sess:
                return self.redirect('/')
            _, addr, pw, csrf = sess
            uid = q.get('uid', [''])[0]
            folder = valid_folder(q.get('folder', ['INBOX'])[0])
            try:
                m = get_message(addr, pw, uid, folder)
            except Exception:
                m = None
            if not m:
                return self.send_html(page('Message', '<div class="card"><div class="err">Could not load this message</div></div>', addr))
            if folder == 'Trash':
                actions = (
                    f'<form method="post" action="/bulk" style="display:inline">{self.csrf_field(csrf)}'
                    f'<input type="hidden" name="folder" value="Trash">'
                    f'<input type="hidden" name="uids" value="{uid}">'
                    f'<button class="ghost" type="submit" name="action" value="restore">Restore to inbox</button></form> '
                    f'<form method="post" action="/delete" style="display:inline" '
                    f'onsubmit="return confirm(\'Permanently delete this message? This cannot be undone.\')">{self.csrf_field(csrf)}'
                    f'<input type="hidden" name="uid" value="{uid}">'
                    f'<input type="hidden" name="folder" value="Trash">'
                    f'<button class="ghost" type="submit">Delete permanently</button></form>')
            else:
                actions = (
                    f'<a class="btn" href="/compose?reply={uid}&folder={urllib.parse.quote(folder)}">Reply</a> '
                    f'<form method="post" action="/delete" style="display:inline" '
                    f'onsubmit="return confirm(\'Move this message to Trash?\')">{self.csrf_field(csrf)}'
                    f'<input type="hidden" name="uid" value="{uid}">'
                    f'<input type="hidden" name="folder" value="{esc(folder)}">'
                    f'<button class="ghost" type="submit">Delete</button></form>')
            body = (f'<div class="card"><div class="s" style="font-size:17px;font-weight:bold">{esc(m["subject"])}</div>'
                    f'<div class="meta">From: {esc(m["from"])}<br>To: {esc(m["to"])}<br>Date: {esc(m["date"])}</div>'
                    f'<pre class="body">{esc(m["body"]) or "(Empty message)"}</pre>'
                    f'{actions}</div>')
            return self.send_html(page(m['subject'], body, addr))

        if path == '/compose':
            if not sess:
                return self.redirect('/')
            _, addr, pw, csrf = sess
            to, subject, qbody = '', '', ''
            ruid = q.get('reply', [''])[0]
            if ruid:
                try:
                    m = get_message(addr, pw, ruid, valid_folder(q.get('folder', ['INBOX'])[0]))
                    if m:
                        to = m['from']
                        subject = m['subject']
                        if not subject.lower().startswith('re:'):
                            subject = 'Re: ' + subject
                        qbody = '\n\n--- Original message ---\n' + m['body']
                except Exception:
                    pass
            body = (f'<div class="card"><h1 style="font-size:16px">Compose</h1>'
                    f'<form method="post" action="/send">{self.csrf_field(csrf)}'
                    f'<input name="to" placeholder="To" value="{esc(to)}">'
                    f'<input name="subject" placeholder="Subject" value="{esc(subject)}">'
                    f'<textarea name="body" placeholder="Write something…">{esc(qbody)}</textarea>'
                    '<button type="submit">Send</button></form></div>')
            return self.send_html(page('Compose', body, addr))

        if path == '/logout':
            if sess:
                sessions.pop(sess[0], None)
            return self.redirect('/', 'sid=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax' + ('; Secure' if COOKIE_SECURE else ''))

        return self.send_html(page('404', '<div class="card">Page not found.</div>',
                                   sess[1] if sess else None), 404)

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path == '/login':
            f = self.read_form()
            addr = f.get('email', '').strip()
            if not self.login_csrf_ok(f) or self.login_throttled(addr):
                if self.login_throttled(addr):
                    time.sleep(5)
                return self.send_login('Incorrect email or password. Please try again.', 401)
            pw = f.get('password', '').strip()  # Phone keyboards often add spaces; ignore surrounding whitespace
            try:
                m = imap_conn(addr, pw)
                m.logout()
            except Exception:
                self.login_failed(addr)
                time.sleep(1)
                return self.send_login('Incorrect email or password. Please try again.', 401)
            self.login_succeeded(addr)
            sid = secrets.token_urlsafe(32)
            sessions[sid] = (addr, pw, time.time() + SESSION_TTL, secrets.token_urlsafe(24))
            secure = '; Secure' if COOKIE_SECURE else ''
            return self.redirect('/inbox',
                                 f'sid={sid}; Path=/; Max-Age={SESSION_TTL}; HttpOnly; SameSite=Lax{secure}')

        sess = self.get_session()
        if not sess:
            return self.redirect('/')
        _, addr, pw, csrf = sess

        if path == '/send':
            f = self.read_form()
            if not self.csrf_ok(sess, f):
                return self.redirect('/')
            to = f.get('to', '').strip()
            subject = f.get('subject', '').strip()
            body = f.get('body', '')
            if not EMAIL_RE.match(to):
                err = '<div class="card"><div class="err">Invalid recipient address</div>'
                err += '<a class="ghostbtn" href="/compose">Back</a></div>'
                return self.send_html(page('Compose', err, addr))
            try:
                send_mail(addr, pw, to, subject, body)
                ok = ('<div class="card"><div class="okmsg">✓ Message sent.</div>'
                      '<a class="btn" href="/inbox">Back to inbox</a></div>')
            except Exception as e:
                ok = (f'<div class="card"><div class="err">Send failed: {esc(str(e))}</div>'
                      '<a class="ghostbtn" href="/compose">Back</a></div>')
            return self.send_html(page('Send', ok, addr))

        if path == '/delete':
            f = self.read_form()
            if not self.csrf_ok(sess, f):
                return self.redirect('/')
            folder = valid_folder(f.get('folder', 'INBOX'))
            try:
                delete_message(addr, pw, f.get('uid', ''), folder)
            except Exception:
                pass
            return self.redirect(f'/inbox?folder={urllib.parse.quote(folder)}')

        if path == '/bulk':
            f = self.read_form_multi()
            if not self.csrf_ok(sess, {'csrf': (f.get('csrf') or [''])[0]}):
                return self.redirect('/')
            folder = valid_folder((f.get('folder') or ['INBOX'])[0])
            action = (f.get('action') or [''])[0]
            uids = f.get('uids') or []
            # Compat: checkboxes use name=uids; single-message restore uses uids too
            try:
                bulk_action(addr, pw, folder, uids, action)
            except Exception:
                pass
            return self.redirect(f'/inbox?folder={urllib.parse.quote(folder)}')

        if path == '/cleanup/do':
            f = self.read_form()
            if not self.csrf_ok(sess, f):
                return self.redirect('/')
            rule = f.get('rule', '')
            try:
                n = cleanup_run(addr, pw, rule)
            except Exception:
                n = 0
            return self.redirect(f'/cleanup?done={n}')

        return self.redirect('/')


class Threaded(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def finish_request(self, request, client_address):
        # A silent connection must not stall the accept loop: bound each
        # connection's reads in its worker thread.
        request.settimeout(60)
        try:
            super().finish_request(request, client_address)
        finally:
            try:
                request.close()
            except Exception:
                pass


if __name__ == '__main__':
    srv = Threaded((HOST, PORT), Handler)
    print(f'webmail listening on http://{HOST}:{PORT} (put HTTPS in front)', flush=True)
    srv.serve_forever()
