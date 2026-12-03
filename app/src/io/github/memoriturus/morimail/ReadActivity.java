package io.github.memoriturus.morimail;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ReadActivity extends Activity {
    private String folder;
    private long uid;
    private MailClient.MsgDetail detail;
    private TextView subjectView;
    private TextView metaView;
    private TextView bodyView;
    private ScrollView bodyScroll;
    private WebView htmlView;
    private LinearLayout attachBox;
    private LinearLayout toggleBox;
    private Button starBtn;
    private Button htmlBtn;
    private Button plainBtn;
    private Button imgBtn;
    private boolean showingHtml = false;
    private boolean remoteImages = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ServerConfig.init(this);
        folder = getIntent().getStringExtra("folder");
        uid = getIntent().getLongExtra("uid", -1);

        int pad = Ui.dp(this, 20);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        // ---- Header: subject / meta / attachments / view toggle (fixed) ----
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(pad, pad, pad, Ui.dp(this, 6));

        subjectView = Ui.label(this, "Opening…", 21, Ui.TEXT, true);
        header.addView(subjectView);

        metaView = Ui.label(this, "", 14, Ui.MUTED, false);
        LinearLayout.LayoutParams mP = new LinearLayout.LayoutParams(-1, -2);
        mP.topMargin = Ui.dp(this, 10);
        mP.bottomMargin = Ui.dp(this, 14);
        header.addView(metaView, mP);

        header.addView(Ui.divider(this), new LinearLayout.LayoutParams(-1, Ui.dp(this, 1)));

        attachBox = new LinearLayout(this);
        attachBox.setOrientation(LinearLayout.VERTICAL);
        header.addView(attachBox);

        toggleBox = new LinearLayout(this);
        toggleBox.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tP = new LinearLayout.LayoutParams(-1, -2);
        tP.topMargin = Ui.dp(this, 12);
        toggleBox.setVisibility(View.GONE);

        htmlBtn = Ui.softButton(this, "HTML");
        htmlBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showHtml(); }
        });
        toggleBox.addView(htmlBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        plainBtn = Ui.softButton(this, "Plain text");
        LinearLayout.LayoutParams pP = new LinearLayout.LayoutParams(0, -2, 1f);
        pP.leftMargin = Ui.dp(this, 8);
        plainBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPlain(); }
        });
        toggleBox.addView(plainBtn, pP);

        imgBtn = Ui.softButton(this, "Load images");
        LinearLayout.LayoutParams iP = new LinearLayout.LayoutParams(0, -2, 1f);
        iP.leftMargin = Ui.dp(this, 8);
        imgBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { enableRemoteImages(); }
        });
        toggleBox.addView(imgBtn, iP);

        header.addView(toggleBox, tP);
        root.addView(header);

        // ---- Plain-text body (scrolls) ----
        bodyScroll = new ScrollView(this);
        bodyView = Ui.label(this, "", 16, Ui.TEXT, false);
        bodyView.setTextIsSelectable(true);
        bodyView.setPadding(pad, Ui.dp(this, 8), pad, pad);
        bodyScroll.addView(bodyView);
        root.addView(bodyScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- HTML body (WebView, scrolls) ----
        htmlView = new WebView(this);
        htmlView.setBackgroundColor(Ui.BG);
        htmlView.setVisibility(View.GONE);
        WebSettings ws = htmlView.getSettings();
        ws.setJavaScriptEnabled(false);
        ws.setDomStorageEnabled(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setLoadsImagesAutomatically(true);
        // Remote images off by default (tracking pixels, bandwidth); inline data-URI images unaffected
        ws.setBlockNetworkImage(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setSupportZoom(true);
        ws.setUseWideViewPort(true);
        htmlView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleLink(request.getUrl().toString());
            }
            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleLink(url);
            }
        });
        root.addView(htmlView, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- Bottom actions ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 6));

        Button replyBtn = Ui.accentButton(this, "Reply");
        replyBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (detail != null) compose(true); }
        });
        bar.addView(replyBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        Button fwdBtn = Ui.softButton(this, "Forward");
        LinearLayout.LayoutParams fP = new LinearLayout.LayoutParams(0, -2, 1f);
        fP.leftMargin = Ui.dp(this, 8);
        bar.addView(fwdBtn, fP);
        fwdBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (detail != null) compose(false); }
        });

        starBtn = Ui.softButton(this, "☆ Star");
        LinearLayout.LayoutParams stP = new LinearLayout.LayoutParams(0, -2, 1f);
        stP.leftMargin = Ui.dp(this, 8);
        bar.addView(starBtn, stP);
        starBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (detail != null) toggleStar(); }
        });
        root.addView(bar);

        LinearLayout bar2 = new LinearLayout(this);
        bar2.setOrientation(LinearLayout.HORIZONTAL);
        bar2.setPadding(pad, 0, pad, Ui.dp(this, 14));

        Button unreadBtn = Ui.softButton(this, "Mark as unread");
        unreadBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { markUnread(); }
        });
        bar2.addView(unreadBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        Button delBtn = Ui.softButton(this, "Delete");
        LinearLayout.LayoutParams dP = new LinearLayout.LayoutParams(0, -2, 1f);
        dP.leftMargin = Ui.dp(this, 8);
        bar2.addView(delBtn, dP);
        delBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { confirmDelete(); }
        });
        root.addView(bar2);

        setContentView(root);
        load();
    }

    private boolean handleLink(String url) {
        if (url == null) return true;
        String u = url.trim();
        if (u.startsWith("http://") || u.startsWith("https://")
                || u.startsWith("mailto:") || u.startsWith("tel:")) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)));
            } catch (Exception e) {
                Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show();
            }
        }
        // Block all other schemes; never navigate inside the WebView
        return true;
    }

    private void showHtml() {
        if (detail == null || detail.html == null) return;
        showingHtml = true;
        htmlView.setVisibility(View.VISIBLE);
        bodyScroll.setVisibility(View.GONE);
        htmlBtn.setText("● HTML");
        plainBtn.setText("Plain text");
        imgBtn.setVisibility(remoteImages ? View.GONE : View.VISIBLE);
    }

    private void showPlain() {
        showingHtml = false;
        htmlView.setVisibility(View.GONE);
        bodyScroll.setVisibility(View.VISIBLE);
        htmlBtn.setText("HTML");
        plainBtn.setText("● Plain text");
        imgBtn.setVisibility(View.GONE);
    }

    private void enableRemoteImages() {
        remoteImages = true;
        htmlView.getSettings().setBlockNetworkImage(false);
        imgBtn.setVisibility(View.GONE);
        htmlView.reload();
        Toast.makeText(this, "Loading remote images…", Toast.LENGTH_SHORT).show();
    }

    /** Wrap mail HTML with phone-friendly CSS; insert into head for full documents. */
    static String wrapHtml(String html) {
        String css = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                + "<style>"
                + "body{font-family:sans-serif;font-size:16px;line-height:1.65;color:#111111;"
                + "word-wrap:break-word;overflow-wrap:anywhere;margin:10px;}"
                + "img{max-width:100%!important;height:auto!important;}"
                + "table{max-width:100%!important;}"
                + "td,th{word-break:break-word;}"
                + "pre{white-space:pre-wrap;}"
                + "a{color:#111111;text-decoration:underline;}"
                + "</style>";
        String lower = html.toLowerCase(Locale.ROOT);
        if (lower.contains("<html")) {
            Matcher headM = Pattern.compile("(?i)<head(\\s[^>]*)?>").matcher(html);
            if (headM.find()) {
                return html.substring(0, headM.end()) + css + html.substring(headM.end());
            }
            Matcher htmlM = Pattern.compile("(?i)<html(\\s[^>]*)?>").matcher(html);
            if (htmlM.find()) {
                return html.substring(0, htmlM.end()) + "<head>" + css + "</head>" + html.substring(htmlM.end());
            }
            return html;
        }
        return "<!DOCTYPE html><html><head>" + css + "</head><body>" + html + "</body></html>";
    }

    private String email() { return SecureStore.getEmail(this); }
    private String pw() {
        try { return SecureStore.getPassword(this); } catch (Exception e) { return ""; }
    }

    private void load() {
        Bg.run(new Bg.Work<MailClient.MsgDetail>() {
            public MailClient.MsgDetail run() throws Exception {
                return MailClient.getMessage(email(), pw(), folder, uid);
            }
        }, new Bg.Done<MailClient.MsgDetail>() {
            public void ok(MailClient.MsgDetail d) {
                detail = d;
                subjectView.setText(d.subject);
                String date = d.date == null ? "" :
                        new SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(d.date);
                metaView.setText("From: " + d.from + "\nTo: " + d.to + "\nDate: " + date);
                bodyView.setText(d.body == null || d.body.trim().length() == 0 ? "(No message body)" : d.body);
                starBtn.setText(d.starred ? "★ Starred" : "☆ Star");
                renderAttachments();
                if (d.html != null && d.html.trim().length() > 0) {
                    toggleBox.setVisibility(View.VISIBLE);
                    htmlView.loadDataWithBaseURL(null, wrapHtml(d.html), "text/html", "UTF-8", null);
                    showHtml();
                } else {
                    toggleBox.setVisibility(View.GONE);
                    showPlain();
                }
            }
            public void fail(Exception e) {
                subjectView.setText("Could not open message");
                bodyView.setText(LoginActivity.friendly(e));
            }
        });
    }

    private void renderAttachments() {
        attachBox.removeAllViews();
        if (detail == null || detail.attachments.isEmpty()) return;
        TextView head = Ui.label(this, "Attachments", 14, Ui.ACCENT_DARK, true);
        LinearLayout.LayoutParams hP = new LinearLayout.LayoutParams(-1, -2);
        hP.topMargin = Ui.dp(this, 12);
        attachBox.addView(head, hP);
        for (final MailClient.AttachmentInfo ai : detail.attachments) {
            Button b = Ui.softButton(this, "📎 " + ai.name + (ai.size > 0 ? " (" + fmtSize(ai.size) + ")" : ""));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.topMargin = Ui.dp(this, 6);
            attachBox.addView(b, p);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { openAttachment(ai); }
            });
        }
    }

    private static String fmtSize(int n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return (n / 1024) + " KB";
        return String.format(Locale.getDefault(), "%.1f MB", n / 1048576.0);
    }

    private void openAttachment(final MailClient.AttachmentInfo ai) {
        Toast.makeText(this, "Fetching attachment…", Toast.LENGTH_SHORT).show();
        Bg.run(new Bg.Work<File>() {
            public File run() throws Exception {
                File dir = new File(getCacheDir(), "attachments");
                if (!dir.exists()) dir.mkdirs();
                pruneAttachmentCache(dir);
                String safe = safeAttachmentName(ai.name);
                // Unique name: message uid + attachment index + original name, so same-name files never overwrite
                File f = new File(dir, uid + "_" + ai.index + "_" + safe);
                // Write .part first, rename on success; delete partial files on failure
                File part = new File(dir, f.getName() + ".part");
                try {
                    FileOutputStream fos = new FileOutputStream(part);
                    try {
                        MailClient.downloadAttachment(email(), pw(), folder, uid, ai.index, fos);
                    } finally { fos.close(); }
                    if (f.exists()) f.delete();
                    if (!part.renameTo(f)) throw new Exception("Attachment could not be saved. Please try again.");
                } catch (Exception e) {
                    part.delete();
                    throw e;
                }
                return f;
            }
        }, new Bg.Done<File>() {
            public void ok(File f) {
                try {
                    Uri uri = AttachmentProvider.uriFor(f);
                    Intent it = new Intent(Intent.ACTION_VIEW);
                    String type = getContentResolver().getType(uri);
                    it.setDataAndType(uri, type == null ? "*/*" : type);
                    it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(it, "Open attachment with"));
                } catch (Exception e) {
                    Toast.makeText(ReadActivity.this, "No app can open this attachment", Toast.LENGTH_LONG).show();
                }
            }
            public void fail(Exception e) {
                Toast.makeText(ReadActivity.this, "Attachment failed: " + LoginActivity.friendly(e), Toast.LENGTH_LONG).show();
            }
        });
    }

    /** Sanitize attachment names: strip separators/controls, map "." / ".." / empty to attachment, truncate to 100 chars keeping the extension. */
    private static String safeAttachmentName(String name) {
        String t = name == null ? "" : name.replaceAll("[\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (t.length() == 0 || t.equals(".") || t.equals("..")) t = "attachment";
        if (t.length() > 100) {
            int dot = t.lastIndexOf('.');
            String ext = (dot > 0 && t.length() - dot <= 10) ? t.substring(dot) : "";
            t = t.substring(0, 100 - ext.length()) + ext;
        }
        return t;
    }

    /** Attachment cache cleanup: keep files under 30 minutes; delete files older than 3 days, or oldest first when over 50 MB. */
    private static void pruneAttachmentCache(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        long now = System.currentTimeMillis();
        long total = 0;
        for (File f : files) total += f.length();
        java.util.Arrays.sort(files, new java.util.Comparator<File>() {
            public int compare(File a, File b) { return Long.compare(a.lastModified(), b.lastModified()); }
        });
        for (File f : files) {
            if (now - f.lastModified() < 30L * 60 * 1000) continue;
            if (now - f.lastModified() > 72L * 60 * 60 * 1000 || total > 50L * 1024 * 1024) {
                total -= f.length();
                f.delete();
            }
        }
    }

    private void toggleStar() {
        final boolean next = !detail.starred;
        Bg.run(new Bg.Work<Object>() {
            public Object run() throws Exception {
                MailClient.setFlag(email(), pw(), folder, uid, "star", next);
                return null;
            }
        }, new Bg.Done<Object>() {
            public void ok(Object o) {
                detail.starred = next;
                starBtn.setText(next ? "★ Starred" : "☆ Star");
            }
            public void fail(Exception e) {
                Toast.makeText(ReadActivity.this, "Star failed: " + LoginActivity.friendly(e), Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void markUnread() {
        Bg.run(new Bg.Work<Object>() {
            public Object run() throws Exception {
                MailClient.setFlag(email(), pw(), folder, uid, "seen", false);
                return null;
            }
        }, new Bg.Done<Object>() {
            public void ok(Object o) {
                Toast.makeText(ReadActivity.this, "Marked as unread", Toast.LENGTH_SHORT).show();
                finish();
            }
            public void fail(Exception e) {
                Toast.makeText(ReadActivity.this, "Failed: " + LoginActivity.friendly(e), Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void compose(boolean isReply) {
        Intent it = new Intent(this, ComposeActivity.class);
        if (isReply) {
            it.putExtra("to", extractEmail(detail.from));
            String s = detail.subject;
            it.putExtra("subject", s.regionMatches(true, 0, "Re:", 0, 3) ? s : "Re: " + s);
            it.putExtra("body", "\n\n---- Original message ----\n" + quote(detail.body));
        } else {
            it.putExtra("subject", "Fwd: " + detail.subject);
            it.putExtra("body", "\n\n---- Forwarded message ----\nFrom: " + detail.from + "\nSubject: " + detail.subject + "\n\n" + detail.body);
        }
        startActivity(it);
    }

    private static String quote(String body) {
        if (body == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\n")) sb.append("> ").append(line).append("\n");
        return sb.toString();
    }

    static String extractEmail(String s) {
        if (s == null) return "";
        Matcher m = Pattern.compile("<([^>]+)>").matcher(s);
        if (m.find()) return m.group(1);
        return s.trim();
    }

    private void confirmDelete() {
        final boolean inTrash = folder.equalsIgnoreCase("Trash");
        new AlertDialog.Builder(this)
                .setMessage(inTrash ? "Delete permanently from Trash? This cannot be undone." : "Move this message to Trash?")
                .setPositiveButton("Delete", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { doDelete(); }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void doDelete() {
        Bg.run(new Bg.Work<Boolean>() {
            public Boolean run() throws Exception {
                return MailClient.deleteMessage(email(), pw(), folder, uid);
            }
        }, new Bg.Done<Boolean>() {
            public void ok(Boolean permanent) {
                Toast.makeText(ReadActivity.this, permanent ? "Deleted permanently" : "Moved to Trash", Toast.LENGTH_SHORT).show();
                finish();
            }
            public void fail(Exception e) {
                Toast.makeText(ReadActivity.this, "Delete failed: " + LoginActivity.friendly(e), Toast.LENGTH_LONG).show();
            }
        });
    }
}
