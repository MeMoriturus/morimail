# Deploy your own MoriMail server

One script sets up the whole kit on a small VPS: docker-mailserver for
mail, the MoriMail admin panel behind HTTPS, certificates, firewall and
DKIM. The Android app then just needs your server address.

## Before you start

- A fresh **Ubuntu 22.04/24.04 or Debian 12** VPS with a public IPv4.
  Minimum: **1 CPU core, 1 GB RAM, 10 GB disk** (the mail container
  idles around 100 MB; the script adds a 2 GB swapfile on tiny
  machines). 2 GB RAM is comfortable if you expect lots of mail.
- A **domain** you control, with access to its DNS settings.
- Ports **25, 80, 443, 587, 993** free on the VPS.
- Some providers block outbound port 25. The script detects this and
  offers a relay setup (see below); receiving mail works either way.

## Install

```sh
git clone <this repo> morimail
cd morimail
sudo bash deploy/install.sh
```

The script asks for your domain, your first mailbox name and this
server's public IP (detected automatically). Then it prints the DNS
records to add and waits while you add them.

Re-running the script is safe: it keeps your mail, DKIM keys, admin
password and mailboxes.

## DNS records

The script prints the exact values (including your DKIM key). In short:

| Type | Host | Value |
|---|---|---|
| A | `mail` | your VPS IPv4 |
| A | `admin` | your VPS IPv4 |
| A | `webmail` | your VPS IPv4 |
| MX | `@` | `mail.<domain>` priority 10 |
| TXT | `@` | `v=spf1 mx -all` |
| TXT | `mail._domainkey` | `v=DKIM1; ...` (printed by the script) |
| TXT | `_dmarc` | `v=DMARC1; p=quarantine; rua=mailto:postmaster@<domain>` |

Common pitfalls:

- Enter `mail._domainkey` as the host, not the full
  `mail._domainkey.<domain>.<domain>` — most DNS panels append the
  domain for you.
- The DKIM value is long; paste it as one string. Some panels split
  TXT records automatically.
- **PTR / reverse DNS** is set in your VPS provider's panel, not at
  the registrar: point your IP's PTR at `mail.<domain>`. Without it,
  big providers may flag direct sending; a relay avoids the issue.

## Connect the app

Open MoriMail, tap **Server settings** on the login screen, and enter
what the script printed at the end:

- Host: `mail.<domain>`
- IMAP port: `993`
- SMTP port: `587`
- Admin URL: `https://admin.<domain>`

Log in with your full mailbox address and its password. The admin
panel uses the admin password the script generated; it is stored in
`/opt/morimail/admin/.admin_pw` on the server.

Prefer a browser? Open `https://webmail.<domain>` and log in with the
same mailbox address and password — the webmail covers reading,
writing, deleting and bulk cleanup.

## If outbound port 25 is blocked

Receiving mail and app login still work; only direct sending is
affected. Two ways out:

1. Ask your VPS provider to unblock port 25 and set PTR.
2. Use an SMTP relay such as Brevo's free tier. Re-run the script,
   accept the relay prompt, and enter the relay host, username and
   SMTP key. For Brevo, change your SPF record to
   `v=spf1 mx include:spf.brevo.com ~all` (the script prints this).

## Check deliverability

Send a test mail to an address you own and to
[mail-tester.com](https://www.mail-tester.com). SPF, DKIM and DMARC
should all pass.

## Backup

Everything lives in two places:

```sh
sudo tar czf morimail-backup.tgz /opt/morimail /etc/letsencrypt
```

## Uninstall

```sh
sudo docker compose -f /opt/morimail/mailserver/docker-compose.yml down
sudo systemctl disable --now morimail-admin
sudo rm /etc/systemd/system/morimail-admin.service
```

Deleting `/opt/morimail` afterwards removes the server **and all
mail** — back up first if in doubt.
