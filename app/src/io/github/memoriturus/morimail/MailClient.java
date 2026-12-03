package io.github.memoriturus.morimail;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import javax.activation.DataHandler;
import javax.mail.Address;
import javax.mail.Authenticator;
import javax.mail.FetchProfile;
import javax.mail.Flags;
import javax.mail.Folder;
import javax.mail.Message;
import javax.mail.Multipart;
import javax.mail.Part;
import javax.mail.PasswordAuthentication;
import javax.mail.Session;
import javax.mail.Store;
import javax.mail.Transport;
import javax.mail.UIDFolder;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;
import javax.mail.internet.MimeUtility;
import javax.mail.search.BodyTerm;
import javax.mail.search.FromStringTerm;
import javax.mail.search.OrTerm;
import javax.mail.search.SearchTerm;
import javax.mail.search.SubjectTerm;
import javax.mail.util.ByteArrayDataSource;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;

/** Pure JavaMail logic layer (no Android dependency; desktop-testable). */
public class MailClient {
    private static volatile String cfgHost = System.getProperty("morimail.host", "mail.example.com");
    private static volatile int cfgImapPort = Integer.getInteger("morimail.imapPort", 993);
    private static volatile int cfgSmtpPort = Integer.getInteger("morimail.smtpPort", 587);

    /** Server settings (fed by the UI at startup; desktop tests may use -Dmorimail.host etc.). */
    public static void setServer(String host, int imapPort, int smtpPort) {
        if (host != null && host.trim().length() > 0) cfgHost = host.trim();
        if (imapPort > 0 && imapPort < 65536) cfgImapPort = imapPort;
        if (smtpPort > 0 && smtpPort < 65536) cfgSmtpPort = smtpPort;
    }

    public static String host() { return cfgHost; }
    public static int imapPort() { return cfgImapPort; }
    public static int smtpPort() { return cfgSmtpPort; }

    public static class FolderInfo {
        public String name;
        public String display;
        public int unread;
    }

    public static class MsgSummary {
        public long uid;
        public String subject;
        public String from;
        public Date date;
        public boolean seen;
        public boolean starred;
        public boolean hasAttach;
        public String snippet;
    }

    public static class MsgDetail {
        public long uid;
        public String subject;
        public String from;
        public String to;
        public Date date;
        public String body;
        /** Sanitized HTML body with inline images embedded (null when there is no HTML body). */
        public String html;
        public boolean starred;
        public List<AttachmentInfo> attachments = new ArrayList<AttachmentInfo>();
    }

    public static class AttachmentInfo {
        public int index;
        public String name;
        public int size;
        public String contentType;
    }

    public static class AttachData {
        public String name;
        public String mime;
        public byte[] data;
    }

    public static String displayFolder(String name) {
        if (name == null) return "";
        if (name.equalsIgnoreCase("INBOX")) return "Inbox";
        if (name.equalsIgnoreCase("Sent") || name.equalsIgnoreCase("Sent Messages")) return "Sent";
        if (name.equalsIgnoreCase("Trash") || name.equalsIgnoreCase("Deleted Messages")) return "Trash";
        if (name.equalsIgnoreCase("Drafts")) return "Drafts";
        if (name.equalsIgnoreCase("Junk") || name.equalsIgnoreCase("Spam")) return "Junk";
        if (name.equalsIgnoreCase("Archive")) return "Archive";
        return name;
    }

    private static Store connect(final String email, final String pw) throws Exception {
        Properties p = new Properties();
        p.put("mail.store.protocol", "imaps");
        p.put("mail.imaps.host", cfgHost);
        p.put("mail.imaps.port", String.valueOf(cfgImapPort));
        p.put("mail.imaps.ssl.enable", "true");
        p.put("mail.imaps.peek", "true");
        p.put("mail.imaps.partialfetch", "true");
        p.put("mail.imaps.fetchsize", "8192");
        p.put("mail.imaps.connectiontimeout", "15000");
        p.put("mail.imaps.timeout", "30000");
        Session s = Session.getInstance(p);
        Store store = s.getStore("imaps");
        store.connect(cfgHost, email, pw);
        return store;
    }

    private static Session smtpSession(final String email, final String pw) {
        Properties p = new Properties();
        p.put("mail.smtp.host", cfgHost);
        p.put("mail.smtp.port", String.valueOf(cfgSmtpPort));
        p.put("mail.smtp.auth", "true");
        p.put("mail.smtp.starttls.enable", "true");
        p.put("mail.smtp.starttls.required", "true");
        p.put("mail.smtp.connectiontimeout", "15000");
        p.put("mail.smtp.timeout", "30000");
        return Session.getInstance(p, new Authenticator() {
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(email, pw);
            }
        });
    }

    public static void testConnection(String email, String pw) throws Exception {
        Store st = connect(email, pw);
        try { st.getFolder("INBOX").getMessageCount(); } finally { st.close(); }
    }

    public static List<FolderInfo> listFolders(String email, String pw) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder[] fs = st.getDefaultFolder().list("*");
            List<FolderInfo> out = new ArrayList<FolderInfo>();
            for (Folder f : fs) {
                if ((f.getType() & Folder.HOLDS_MESSAGES) == 0) continue;
                FolderInfo fi = new FolderInfo();
                fi.name = f.getFullName();
                fi.display = displayFolder(fi.name);
                try { fi.unread = f.getUnreadMessageCount(); } catch (Exception e) { fi.unread = -1; }
                out.add(fi);
            }
            return out;
        } finally { st.close(); }
    }

    private static MsgSummary toSummary(UIDFolder uf, Message m, boolean withSnippet) throws Exception {
        MsgSummary ms = new MsgSummary();
        ms.uid = uf.getUID(m);
        String subj = m.getSubject();
        ms.subject = (subj == null || subj.trim().length() == 0) ? "(No subject)" : subj;
        ms.from = formatAddresses(m.getFrom());
        ms.date = m.getSentDate() != null ? m.getSentDate() : m.getReceivedDate();
        ms.seen = m.isSet(Flags.Flag.SEEN);
        ms.starred = m.isSet(Flags.Flag.FLAGGED);
        String ct = m.getContentType();
        String ctl = ct == null ? "" : ct.toLowerCase();
        ms.hasAttach = ctl.contains("multipart/mixed") || ctl.contains("multipart/related");
        ms.snippet = "";
        if (withSnippet) {
            try {
                if (m.getSize() > 0 && m.getSize() < 300000) {
                    String t = extractText(m);
                    if (t != null) {
                        t = t.replaceAll("\\s+", " ").trim();
                        ms.snippet = t.length() > 90 ? t.substring(0, 90) + "…" : t;
                    }
                }
            } catch (Exception ignored) { }
        }
        return ms;
    }

    public static List<MsgSummary> listMessages(String email, String pw, String folderName, int limit) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder(folderName);
            f.open(Folder.READ_ONLY);
            int total = f.getMessageCount();
            List<MsgSummary> out = new ArrayList<MsgSummary>();
            if (total == 0) { f.close(false); return out; }
            int start = Math.max(1, total - limit + 1);
            Message[] msgs = f.getMessages(start, total);
            FetchProfile fp = new FetchProfile();
            fp.add(FetchProfile.Item.ENVELOPE);
            fp.add(FetchProfile.Item.FLAGS);
            fp.add(FetchProfile.Item.CONTENT_INFO);
            fp.add(UIDFolder.FetchProfileItem.UID);
            f.fetch(msgs, fp);
            UIDFolder uf = (UIDFolder) f;
            for (int i = msgs.length - 1; i >= 0; i--) {
                out.add(toSummary(uf, msgs[i], true));
            }
            f.close(false);
            return out;
        } finally { st.close(); }
    }

    public static List<MsgSummary> search(String email, String pw, String folderName, String query, int limit) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder(folderName);
            f.open(Folder.READ_ONLY);
            SearchTerm term = new OrTerm(new SearchTerm[]{
                    new SubjectTerm(query), new FromStringTerm(query), new BodyTerm(query)});
            Message[] found = f.search(term);
            Arrays.sort(found, new Comparator<Message>() {
                public int compare(Message a, Message b) {
                    try {
                        Date da = a.getSentDate(), db = b.getSentDate();
                        if (da == null) return 1;
                        if (db == null) return -1;
                        return db.compareTo(da);
                    } catch (Exception e) { return 0; }
                }
            });
            UIDFolder uf = (UIDFolder) f;
            List<MsgSummary> out = new ArrayList<MsgSummary>();
            for (int i = 0; i < found.length && i < limit; i++) {
                out.add(toSummary(uf, found[i], true));
            }
            f.close(false);
            return out;
        } finally { st.close(); }
    }

    public static MsgDetail getMessage(String email, String pw, String folderName, long uid) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder(folderName);
            f.open(Folder.READ_WRITE);
            Message m = ((UIDFolder) f).getMessageByUID(uid);
            if (m == null) throw new Exception("Message not found");
            MsgDetail d = new MsgDetail();
            d.uid = uid;
            String subj = m.getSubject();
            d.subject = (subj == null || subj.trim().length() == 0) ? "(No subject)" : subj;
            d.from = formatAddresses(m.getFrom());
            d.to = formatAddresses(m.getRecipients(Message.RecipientType.TO));
            d.date = m.getSentDate() != null ? m.getSentDate() : m.getReceivedDate();
            d.starred = m.isSet(Flags.Flag.FLAGGED);
            HtmlParts hp = collectHtmlParts(m);
            if (hp.html != null && hp.html.trim().length() > 0) {
                d.html = buildDisplayHtml(hp);
            }
            if (hp.plain != null && hp.plain.trim().length() > 0) {
                d.body = hp.plain;
            } else if (hp.html != null && hp.html.trim().length() > 0) {
                d.body = stripHtml(hp.html);
            } else {
                d.body = extractText(m);
            }
            collectAttachments(m, d.attachments, new int[]{0});
            m.setFlag(Flags.Flag.SEEN, true);
            f.close(false);
            return d;
        } finally { st.close(); }
    }

    /** Body parts split from a message: plain text, raw HTML, inline images by Content-ID. */
    /** Inline-image caps: 1 MB each, 4 MB total; oversized images become placeholders to avoid OOM on large mail. */
    public static final int MAX_INLINE_PER_IMAGE = 1024 * 1024;
    public static final int MAX_INLINE_TOTAL = 4 * 1024 * 1024;
    public static final int MAX_INLINE_IMAGES = 20;
    /** Attachment download cap by decoded bytes; stops oversized attachments filling the cache. */
    public static final long MAX_DOWNLOAD_BYTES = 25L * 1024 * 1024;

    public static class HtmlParts {
        public String plain;
        public String html;
        public Map<String, byte[]> inlineData = new HashMap<String, byte[]>();
        public Map<String, String> inlineMime = new HashMap<String, String>();
        public java.util.Set<String> inlineSkipped = new java.util.HashSet<String>();
        public int inlineTotalBytes = 0;
    }

    public static HtmlParts collectHtmlParts(Part part) throws Exception {
        HtmlParts out = new HtmlParts();
        collectPart(part, out);
        return out;
    }

    private static void collectPart(Part part, HtmlParts out) throws Exception {
        if (part.isMimeType("multipart/*")) {
            Object c = part.getContent();
            if (c instanceof Multipart) {
                Multipart mp = (Multipart) c;
                for (int i = 0; i < mp.getCount(); i++) collectPart(mp.getBodyPart(i), out);
            }
            return;
        }
        String cid = null;
        try {
            String[] h = part.getHeader("Content-ID");
            if (h != null && h.length > 0 && h[0] != null) {
                cid = h[0].trim();
                if (cid.startsWith("<")) cid = cid.substring(1);
                if (cid.endsWith(">")) cid = cid.substring(0, cid.length() - 1);
                cid = cid.trim();
            }
        } catch (Exception ignored) { }
        if (part.isMimeType("image/*") && cid != null && cid.length() > 0) {
            if (!out.inlineData.containsKey(cid) && !out.inlineSkipped.contains(cid)) {
                String ct0 = part.getContentType();
                if (ct0 != null && ct0.toLowerCase().startsWith("image/svg")) { out.inlineSkipped.add(cid); return; }
                if (out.inlineData.size() >= MAX_INLINE_IMAGES) { out.inlineSkipped.add(cid); return; }
                byte[] data = readBytesCapped(part, MAX_INLINE_PER_IMAGE);
                if (data != null && out.inlineTotalBytes + data.length <= MAX_INLINE_TOTAL) {
                    out.inlineData.put(cid, data);
                    out.inlineTotalBytes += data.length;
                    String ct = part.getContentType();
                    out.inlineMime.put(cid, ct == null ? "application/octet-stream" : ct.split(";")[0].trim());
                } else {
                    out.inlineSkipped.add(cid);
                }
            }
            return;
        }
        String disp = part.getDisposition();
        String fn = part.getFileName();
        if (fn != null || Part.ATTACHMENT.equalsIgnoreCase(disp)) return;
        if (part.isMimeType("text/plain")) {
            if (out.plain == null) {
                Object c = part.getContent();
                out.plain = c == null ? "" : c.toString();
            }
        } else if (part.isMimeType("text/html")) {
            if (out.html == null) {
                Object c = part.getContent();
                out.html = c == null ? "" : c.toString();
            }
        }
    }

    private static byte[] readBytesCapped(Part part, int cap) throws Exception {
        InputStream in = part.getInputStream();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > cap) return null;
            }
            return bos.toByteArray();
        } finally { in.close(); }
    }

    /** Replace cid: inline images with data URIs, then sanitize for direct WebView use. */
    public static String buildDisplayHtml(HtmlParts hp) {
        if (hp == null || hp.html == null) return null;
        String html = hp.html;
        for (Map.Entry<String, byte[]> e : hp.inlineData.entrySet()) {
            String mime = hp.inlineMime.get(e.getKey());
            if (mime == null) mime = "application/octet-stream";
            String dataUri = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(e.getValue());
            html = replaceCid(html, e.getKey(), dataUri);
        }
        for (String cid : hp.inlineSkipped) {
            html = replaceCid(html, cid,
                    "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7");
        }
        return sanitizeHtml(html);
    }

    /** Replace cid:xxx case-insensitively ($ and \ cannot corrupt the replacement). */
    private static String replaceCid(String html, String cid, String replacement) {
        return java.util.regex.Pattern.compile("cid:" + java.util.regex.Pattern.quote(cid),
                java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(html).replaceAll(java.util.regex.Matcher.quoteReplacement(replacement));
    }

    /**
     * Mail HTML sanitization with jsoup parsing + an allowlist (Cleaner/Safelist),
     * not regex guessing. Keep only layout tags/attributes; drop scripts, frames, forms,
     * event attributes, and dangerous schemes; keep only safe layout properties in inline style.
     * The WebView also disables JavaScript and blocks remote images by default as a second layer.
     */
    private static final Safelist MAIL_SAFELIST = buildMailSafelist();

    private static Safelist buildMailSafelist() {
        Safelist sl = new Safelist(Safelist.relaxed()) {
            @Override
            public boolean isSafeAttribute(String tagName, Element el, Attribute attr) {
                // data: allows only raster-image base64; svg/html are rejected
                if ("img".equals(tagName) && "src".equals(attr.getKey())) {
                    String v = attr.getValue() == null ? "" : attr.getValue().trim();
                    if (v.regionMatches(true, 0, "data:", 0, 5)) {
                        return v.matches("(?i)data:image/(png|jpe?g|gif|webp|bmp);base64,[A-Za-z0-9+/=]+");
                    }
                }
                return super.isSafeAttribute(tagName, el, attr);
            }
        };
        sl.addTags("hr", "center", "font", "s", "del", "ins", "abbr");
        sl.addAttributes(":all", "style", "dir", "lang");
        sl.addAttributes("table", "align", "bgcolor", "border", "cellpadding", "cellspacing", "width", "height");
        sl.addAttributes("tr", "align", "valign", "bgcolor", "width", "height");
        sl.addAttributes("td", "align", "valign", "bgcolor", "colspan", "rowspan", "width", "height");
        sl.addAttributes("th", "align", "valign", "bgcolor", "colspan", "rowspan", "width", "height");
        sl.addAttributes("tbody", "align", "valign", "bgcolor");
        sl.addAttributes("thead", "align", "valign", "bgcolor");
        sl.addAttributes("tfoot", "align", "valign", "bgcolor");
        sl.addAttributes("col", "align", "valign", "width", "span");
        sl.addAttributes("colgroup", "align", "valign", "width", "span");
        sl.addAttributes("div", "align");
        sl.addAttributes("p", "align");
        sl.addAttributes("h1", "align");
        sl.addAttributes("h2", "align");
        sl.addAttributes("h3", "align");
        sl.addAttributes("h4", "align");
        sl.addAttributes("h5", "align");
        sl.addAttributes("h6", "align");
        sl.addAttributes("hr", "align");
        sl.addAttributes("font", "color", "face", "size");
        sl.addAttributes("img", "src", "alt", "title", "width", "height", "align", "border");
        sl.addAttributes("a", "href", "title");
        sl.removeProtocols("a", "href", "ftp", "ftps");
        sl.addProtocols("a", "href", "http", "https", "mailto", "tel");
        sl.addProtocols("img", "src", "http", "https", "data");
        sl.addEnforcedAttribute("a", "rel", "nofollow noopener noreferrer");
        return sl;
    }

    private static final java.util.Set<String> CSS_PROPS = new java.util.HashSet<String>(java.util.Arrays.asList(
            "color", "background-color", "font", "font-family", "font-size", "font-style",
            "font-weight", "font-variant", "text-align", "text-decoration", "text-indent",
            "text-transform", "letter-spacing", "word-spacing", "line-height",
            "margin", "margin-top", "margin-right", "margin-bottom", "margin-left",
            "padding", "padding-top", "padding-right", "padding-bottom", "padding-left",
            "border", "border-top", "border-right", "border-bottom", "border-left",
            "border-color", "border-style", "border-width", "border-collapse", "border-spacing",
            "width", "max-width", "min-width", "height", "max-height", "min-height",
            "display", "vertical-align", "white-space", "table-layout",
            "list-style", "list-style-type", "float", "clear", "overflow"));

    /** Keep only layout properties in inline style; drop declarations with url()/expression()/escapes. */
    private static String filterStyle(String style) {
        StringBuilder sb = new StringBuilder();
        for (String decl : style.split(";")) {
            int colon = decl.indexOf(':');
            if (colon <= 0) continue;
            String prop = decl.substring(0, colon).trim().toLowerCase();
            String val = decl.substring(colon + 1).trim();
            String low = val.toLowerCase();
            if (!CSS_PROPS.contains(prop)) continue;
            if (low.contains("url(") || low.contains("expression(") || low.contains("@import")
                    || low.contains("javascript:") || low.contains("\\") || low.contains("/*")) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(prop).append(':').append(val);
        }
        return sb.toString();
    }

    public static String sanitizeHtml(String html) {
        if (html == null) return null;
        Document dirty = Jsoup.parse(html);
        Document clean = new Cleaner(MAIL_SAFELIST).clean(dirty);
        clean.outputSettings().prettyPrint(false);
        for (Element el : clean.body().getAllElements()) {
            if (el.hasAttr("style")) {
                String filtered = filterStyle(el.attr("style"));
                if (filtered.length() == 0) el.removeAttr("style");
                else el.attr("style", filtered);
            }
        }
        return clean.body().html();
    }

    /** Whether a part is an attachment leaf: named, marked attachment, or a forwarded message. collect and find share this rule; indexes count attachments only. */
    static boolean isAttachmentPart(Part part) throws Exception {
        if (part.isMimeType("message/rfc822")) return true;
        String disp = part.getDisposition();
        return part.getFileName() != null || Part.ATTACHMENT.equalsIgnoreCase(disp);
    }

    static void collectAttachments(Part part, List<AttachmentInfo> out, int[] counter) throws Exception {
        if (part.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) part.getContent();
            for (int i = 0; i < mp.getCount(); i++) collectAttachments(mp.getBodyPart(i), out, counter);
            return;
        }
        if (!isAttachmentPart(part)) return;
        String fn = part.getFileName();
        AttachmentInfo ai = new AttachmentInfo();
        ai.index = counter[0]++;
        ai.name = fn == null ? "Attachment" : MimeUtility.decodeText(fn);
        ai.size = part.getSize();
        String ct = part.getContentType();
        ai.contentType = ct == null ? "application/octet-stream" : ct.split(";")[0].trim();
        out.add(ai);
    }

    /** Find the index-th attachment in collectAttachments order and write it out. */
    public static void downloadAttachment(String email, String pw, String folderName, long uid,
                                          final int targetIndex, OutputStream out) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder(folderName);
            f.open(Folder.READ_ONLY);
            Message m = ((UIDFolder) f).getMessageByUID(uid);
            if (m == null) throw new Exception("Message not found");
            try {
                Part found = findPart(m, targetIndex, new int[]{0});
                if (found == null) throw new Exception("Attachment not found");
                InputStream in = found.getInputStream();
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_DOWNLOAD_BYTES) {
                            throw new Exception("Attachment too large (over 25 MB)");
                        }
                        out.write(buf, 0, n);
                    }
                } finally { in.close(); }
                out.flush();
            } finally { f.close(false); }
        } finally { st.close(); }
    }

    static Part findPart(Part part, int target, int[] counter) throws Exception {
        if (part.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) part.getContent();
            for (int i = 0; i < mp.getCount(); i++) {
                Part r = findPart(mp.getBodyPart(i), target, counter);
                if (r != null) return r;
            }
            return null;
        }
        if (!isAttachmentPart(part)) return null;
        int my = counter[0]++;
        if (my == target) return part;
        return null;
    }

    public static void setFlag(String email, String pw, String folderName, long uid,
                               String flagName, boolean value) throws Exception {
        Flags.Flag flag = "star".equals(flagName) ? Flags.Flag.FLAGGED : Flags.Flag.SEEN;
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder(folderName);
            f.open(Folder.READ_WRITE);
            Message m = ((UIDFolder) f).getMessageByUID(uid);
            if (m == null) throw new Exception("Message not found");
            m.setFlag(flag, value);
            f.close(false);
        } finally { st.close(); }
    }

    public static void setSeenBatch(String email, String pw, String folderName, List<Long> uids, boolean seen) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder(folderName);
            f.open(Folder.READ_WRITE);
            UIDFolder uf = (UIDFolder) f;
            for (Long uid : uids) {
                Message m = uf.getMessageByUID(uid);
                if (m != null) m.setFlag(Flags.Flag.SEEN, seen);
            }
            f.close(false);
        } finally { st.close(); }
    }

    /** Delete: move to Trash normally; permanently delete when already in Trash. Returns true if permanent. */
    public static boolean deleteMessage(String email, String pw, String folderName, long uid) throws Exception {
        List<Long> one = new ArrayList<Long>();
        one.add(uid);
        return deleteMessages(email, pw, folderName, one);
    }

    public static boolean deleteMessages(String email, String pw, String folderName, List<Long> uids) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder(folderName);
            f.open(Folder.READ_WRITE);
            UIDFolder uf = (UIDFolder) f;
            boolean permanent = folderName.equalsIgnoreCase("Trash") || folderName.equalsIgnoreCase("Deleted Messages");
            List<Message> msgs = new ArrayList<Message>();
            for (Long uid : uids) {
                Message m = uf.getMessageByUID(uid);
                if (m != null) msgs.add(m);
            }
            if (msgs.isEmpty()) throw new Exception("No messages to delete");
            if (!permanent) {
                Folder trash = st.getFolder("Trash");
                if (!trash.exists()) trash.create(Folder.HOLDS_MESSAGES);
                if (!trash.exists()) throw new Exception("Trash folder not found. Nothing deleted.");
                f.copyMessages(msgs.toArray(new Message[0]), trash);
            }
            for (Message m : msgs) m.setFlag(Flags.Flag.DELETED, true);
            // Expunge only the messages we deleted, never other flagged mail in the folder.
            // If selective expunge fails, never fall back to close(true): unflag these messages and report the error.
            try {
                ((com.sun.mail.imap.IMAPFolder) f).expunge(msgs.toArray(new Message[0]));
                f.close(false);
            } catch (Exception e) {
                try {
                    for (Message m : msgs) m.setFlag(Flags.Flag.DELETED, false);
                } catch (Exception ignored) { }
                f.close(false);
                throw new Exception("Deletion did not complete. Please try again.");
            }
            return permanent;
        } finally { st.close(); }
    }

    public static void send(String email, String pw, String to, String cc, String subject, String body) throws Exception {
        send(email, pw, to, cc, subject, body, null);
    }

    public static void send(String email, String pw, String to, String cc, String subject, String body,
                            List<AttachData> attachments) throws Exception {
        Session s = smtpSession(email, pw);
        MimeMessage msg = new MimeMessage(s);
        msg.setFrom(new InternetAddress(email));
        msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to));
        if (cc != null && cc.trim().length() > 0) {
            msg.setRecipients(Message.RecipientType.CC, InternetAddress.parse(cc));
        }
        msg.setSubject(subject == null ? "" : subject, "UTF-8");
        if (attachments == null || attachments.isEmpty()) {
            msg.setText(body == null ? "" : body, "UTF-8");
        } else {
            MimeMultipart mp = new MimeMultipart();
            MimeBodyPart text = new MimeBodyPart();
            text.setText(body == null ? "" : body, "UTF-8");
            mp.addBodyPart(text);
            for (AttachData a : attachments) {
                MimeBodyPart part = new MimeBodyPart();
                String mime = a.mime == null ? "application/octet-stream" : a.mime;
                part.setDataHandler(new DataHandler(new ByteArrayDataSource(a.data, mime)));
                part.setFileName(MimeUtility.encodeText(a.name == null ? "attachment" : a.name, "UTF-8", "B"));
                part.setDisposition(Part.ATTACHMENT);
                mp.addBodyPart(part);
            }
            msg.setContent(mp);
        }
        msg.setSentDate(new Date());
        Transport.send(msg);
        // Also save a copy to Sent (failure does not affect sending)
        try {
            appendToFolder(email, pw, "Sent", msg, false);
        } catch (Exception ignored) { }
    }

    public static void saveDraft(String email, String pw, String to, String subject, String body) throws Exception {
        Session s = smtpSession(email, pw);
        MimeMessage msg = new MimeMessage(s);
        msg.setFrom(new InternetAddress(email));
        if (to != null && to.trim().length() > 0) {
            msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to));
        }
        msg.setSubject(subject == null ? "" : subject, "UTF-8");
        msg.setText(body == null ? "" : body, "UTF-8");
        msg.setSentDate(new Date());
        appendToFolder(email, pw, "Drafts", msg, true);
    }

    /** Append a message to a folder. Failures propagate: draft failures must reach the UI, never fake success. */
    private static void appendToFolder(String email, String pw, String folderName, MimeMessage msg, boolean draft) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder folder = st.getFolder(folderName);
            if (!folder.exists()) folder.create(Folder.HOLDS_MESSAGES);
            folder.open(Folder.READ_WRITE);
            try {
                if (draft) msg.setFlag(Flags.Flag.DRAFT, true);
                msg.setFlag(Flags.Flag.SEEN, true);
                folder.appendMessages(new Message[]{msg});
            } finally { folder.close(false); }
        } finally { st.close(); }
    }

    /** Returns {total, unread} for new-mail notifications. */
    public static int[] inboxStatus(String email, String pw) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder("INBOX");
            int total = f.getMessageCount();
            int unread = f.getUnreadMessageCount();
            return new int[]{total, unread};
        } finally { st.close(); }
    }

    /** Largest inbox UID (more stable than total for new-mail checks: deletions never move it back). 0 when empty. */
    public static long inboxLatestUid(String email, String pw) throws Exception {
        Store st = connect(email, pw);
        try {
            Folder f = st.getFolder("INBOX");
            f.open(Folder.READ_ONLY);
            int total = f.getMessageCount();
            if (total == 0) { f.close(false); return 0; }
            Message last = f.getMessage(total);
            long uid = ((UIDFolder) f).getUID(last);
            f.close(false);
            return uid;
        } finally { st.close(); }
    }

    static String formatAddresses(Address[] addrs) {
        if (addrs == null || addrs.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < addrs.length; i++) {
            if (i > 0) sb.append(", ");
            if (addrs[i] instanceof InternetAddress) {
                sb.append(((InternetAddress) addrs[i]).toUnicodeString());
            } else {
                sb.append(addrs[i].toString());
            }
        }
        return sb.toString();
    }

    static String extractText(Part part) throws Exception {
        if (part.isMimeType("text/plain")) {
            Object c = part.getContent();
            return c == null ? "" : c.toString();
        }
        if (part.isMimeType("text/html")) {
            Object c = part.getContent();
            return stripHtml(c == null ? "" : c.toString());
        }
        if (part.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) part.getContent();
            String html = null;
            for (int i = 0; i < mp.getCount(); i++) {
                Part bp = mp.getBodyPart(i);
                if (bp.isMimeType("text/plain")) {
                    String t = extractText(bp);
                    if (t != null && t.trim().length() > 0) return t;
                } else if (bp.isMimeType("text/html")) {
                    html = extractText(bp);
                } else if (bp.isMimeType("multipart/*")) {
                    String t = extractText(bp);
                    if (t != null && t.trim().length() > 0) return t;
                }
            }
            return html == null ? "" : html;
        }
        if (part.getContent() instanceof InputStream) return "(Attachment content)";
        Object c = part.getContent();
        return c == null ? "" : c.toString();
    }

    public static String stripHtml(String html) {
        String t = html;
        t = t.replaceAll("(?i)<br[^>]*>", "\n");
        t = t.replaceAll("(?i)</p>", "\n\n");
        t = t.replaceAll("(?i)</div>", "\n");
        t = t.replaceAll("<[^>]+>", "");
        t = t.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
             .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'");
        return t.trim();
    }
}
