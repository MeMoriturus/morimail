# mailadmin — tiny web admin for docker-mailserver

One Python file, standard library only. It gives a docker-mailserver
container the small web admin it does not ship with: login, mail accounts
(add / delete / change password), aliases, outbound relay settings, mail
logs, and container status / restart.

For a full one-click setup (mail server + this panel + HTTPS), see
[../deploy/DEPLOY.md](../deploy/DEPLOY.md). To run the panel by hand:

## Run

- Put `mailadmin.py` next to your `mailserver/` compose directory and run it
  (for example under systemd) on the mail host. It listens on
  `MAILADMIN_PORT` (default 8787) and talks to the `mailserver` container
  with `docker exec ... setup ...` — no shell, strict input validation.
- On first start it creates `.admin_pw` next to itself if missing; keep that
  file private (mode 600) and never commit it.
- Serve it only behind an HTTPS reverse proxy. It is a server-management
  surface, not a public page.

## Configuration (environment)

- `MAILADMIN_DOMAINS` — comma-separated mail domains, e.g.
  `example.com,example.org` (default `example.com`)
- `MAILADMIN_PROTECTED` — comma-separated accounts that cannot be deleted
  through the panel, e.g. your primary mailbox
- `MAILADMIN_PORT` — listen port (default 8787)
- `MAILADMIN_BIND` — bind address (default `127.0.0.1`, so it is only
  reachable through your reverse proxy)
- `MAILADMIN_COOKIE_SECURE=1` — add the `Secure` attribute to the session
  cookie when serving over HTTPS

The interface is intentionally black-and-white and minimal, matching the
MoriMail open-source client.

## webmail.py — tiny web mail client

Single stdlib-only Python file: log in with your mailbox address and
password (IMAP authentication; the password lives only in the
in-memory session). Read, write, delete and bulk-clean mail from the
browser. Message bodies are shown as plain text.

Run it behind an HTTPS reverse proxy; it binds `127.0.0.1:8788` by
default. Configuration via environment: `WEBMAIL_BIND`,
`WEBMAIL_PORT`, `WEBMAIL_IMAP_HOST`, `WEBMAIL_IMAP_PORT`,
`WEBMAIL_SMTP_HOST`, `WEBMAIL_SMTP_PORT`, `WEBMAIL_COOKIE_SECURE=1`,
`WEBMAIL_TLS_VERIFY=0` (loopback-only relaxation; verification is on by default).
