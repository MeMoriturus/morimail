# MoriMail

A tiny Android email client for your own mail server — pure Java + Jakarta Mail,
no Gradle, no AndroidX, no Google services. The whole app is about 3,100 lines
in 13 Java files and the APK is about 470 KB.

It was built as the companion client for a lightweight personal mail setup
(docker-mailserver on a small VPS), and it talks plain IMAP (993) / SMTP (587)
so it works with any standard mail server once the server address is set.

## Features

- Server settings built in: point it at your own IMAP/SMTP server
  (host and ports) from the login screen or Settings
- Login with the password encrypted on-device (Android Keystore, AES-GCM)
- Folder list, inbox with unread markers, read / reply / forward / compose
- HTML mail rendered safely (parser-based allowlist sanitizer via jsoup,
  JavaScript off, remote images off by default)
- Attachments: receive and send, with size limits and cache cleanup
- Server-side search, multi-select, drafts, signature, multiple accounts
- New-mail notifications via JobScheduler (no Firebase)
- Optional embedded admin page for your own mail server

## Build

No Gradle: `./build.sh` uses aapt2 + javac + d8 directly and finds the
JDK and Android SDK in the usual places (`JAVA_HOME`, `ANDROID_HOME`,
`/usr/lib/jvm/...`, `~/Android/Sdk`). On first build it downloads the
Jakarta Mail and jsoup jars from Maven Central and verifies their
SHA-256 checksums. It produces an unsigned APK;
`KEYSTORE_PASS=... ./build.sh --release` signs it with your own keystore
(kept out of git).

On Ubuntu/Debian:

```sh
sudo apt update
sudo apt install -y openjdk-17-jdk-headless unzip zip wget   # JDK 21 works too
mkdir -p ~/Android/Sdk/cmdline-tools
wget https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
unzip commandlinetools-linux-11076708_latest.zip -d ~/Android/Sdk/cmdline-tools
mv ~/Android/Sdk/cmdline-tools/cmdline-tools ~/Android/Sdk/cmdline-tools/latest
yes | ~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager --licenses
~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager "platforms;android-34" "build-tools;35.0.0"
./build.sh
```

(build-tools 35 or newer: the d8 in 34.0.0 crashes on JDK 21.)

## Deploy your own server

One script sets up docker-mailserver, the admin panel and certificates
on a small Ubuntu/Debian VPS: see [deploy/DEPLOY.md](deploy/DEPLOY.md).

## Status

Personal project, published as-is. It is not a replacement for full-featured
clients like Thunderbird for Android or FairEmail — it is deliberately small.

## License

Apache-2.0 — see `LICENSE`. Copyright 2026 the MoriMail authors.
The Jakarta Mail and jsoup jars downloaded at build time keep their own
licenses (Jakarta Mail: EPL-2.0 / GPL-2.0 with Classpath Exception;
jsoup: MIT); see `NOTICE` and `third-party/`.
