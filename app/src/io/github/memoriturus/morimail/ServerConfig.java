package io.github.memoriturus.morimail;

import android.content.Context;
import android.content.SharedPreferences;

/** Server settings: host, ports, and admin URL stored locally and fed to MailClient at startup. */
public class ServerConfig {
    public static final String DEFAULT_HOST = "mail.example.com";
    public static final int DEFAULT_IMAP_PORT = 993;
    public static final int DEFAULT_SMTP_PORT = 587;
    public static final String DEFAULT_ADMIN_URL = "";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("server", Context.MODE_PRIVATE);
    }

    public static String host(Context c) {
        return prefs(c).getString("host", DEFAULT_HOST);
    }

    public static int imapPort(Context c) {
        return prefs(c).getInt("imap_port", DEFAULT_IMAP_PORT);
    }

    public static int smtpPort(Context c) {
        return prefs(c).getInt("smtp_port", DEFAULT_SMTP_PORT);
    }

    public static String adminUrl(Context c) {
        return prefs(c).getString("admin_url", DEFAULT_ADMIN_URL);
    }

    /** Feed the saved settings to MailClient. Call once when each screen opens. */
    public static void init(Context c) {
        MailClient.setServer(host(c), imapPort(c), smtpPort(c));
    }

    /** Save settings. Returns null on success, otherwise a human-readable error. */
    public static String save(Context c, String host, int imapPort, int smtpPort, String adminUrl) {
        String h = host == null ? "" : host.trim();
        if (h.length() == 0) return "Server address is required";
        if (h.contains("://") || h.contains("/") || h.contains(" ") || h.contains(":")) {
            return "Enter only a host name or IP, without https:// or a port";
        }
        if (imapPort < 1 || imapPort > 65535) return "IMAP port must be 1-65535";
        if (smtpPort < 1 || smtpPort > 65535) return "SMTP port must be 1-65535";
        String a = adminUrl == null ? "" : adminUrl.trim();
        if (a.length() > 0 && !a.startsWith("https://")) {
            return "Admin URL must start with https:// (or be left blank)";
        }
        prefs(c).edit()
                .putString("host", h)
                .putInt("imap_port", imapPort)
                .putInt("smtp_port", smtpPort)
                .putString("admin_url", a)
                .apply();
        MailClient.setServer(h, imapPort, smtpPort);
        return null;
    }
}
