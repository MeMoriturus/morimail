import io.github.memoriturus.morimail.MailClient;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

public class TestMail {
    public static void main(String[] args) throws Exception {
        String email = args[0];
        String pw = args[1];
        String stamp = String.valueOf(System.currentTimeMillis());
        String subject = "MoriMail E2E " + stamp;

        MailClient.testConnection(email, pw);
        System.out.println("PASS login");

        List<MailClient.FolderInfo> folders = MailClient.listFolders(email, pw);
        StringBuilder sb = new StringBuilder();
        for (MailClient.FolderInfo f : folders) sb.append(f.name).append(" ");
        System.out.println("FOLDERS: " + sb.toString().trim());
        System.out.println("PASS folders");

        // Send to self with an attachment
        List<MailClient.AttachData> atts = new ArrayList<MailClient.AttachData>();
        MailClient.AttachData a = new MailClient.AttachData();
        a.name = "hello-attachment.txt";
        a.mime = "text/plain";
        a.data = ("attachment-body-" + stamp).getBytes(Charset.forName("UTF-8"));
        atts.add(a);
        MailClient.send(email, pw, email, "", subject, "hello morimail\nEnd-to-end test body " + stamp, atts);
        System.out.println("PASS send-with-attachment");

        long uid = -1;
        MailClient.MsgSummary foundMs = null;
        for (int i = 0; i < 12 && uid < 0; i++) {
            Thread.sleep(5000);
            List<MailClient.MsgSummary> list = MailClient.listMessages(email, pw, "INBOX", 10);
            for (MailClient.MsgSummary ms : list) {
                if (subject.equals(ms.subject)) { uid = ms.uid; foundMs = ms; break; }
            }
        }
        if (uid < 0) throw new Exception("test mail did not arrive in INBOX");
        System.out.println("PASS receive uid=" + uid);
        if (foundMs.snippet == null || !foundMs.snippet.contains("End-to-end")) throw new Exception("snippet missing: " + foundMs.snippet);
        System.out.println("PASS snippet");
        if (!foundMs.hasAttach) throw new Exception("hasAttach flag false");
        System.out.println("PASS hasAttach-flag");

        MailClient.MsgDetail d = MailClient.getMessage(email, pw, "INBOX", uid);
        if (d.body == null || !d.body.contains(stamp)) throw new Exception("body mismatch: " + d.body);
        System.out.println("PASS read body");
        if (d.attachments.size() != 1) throw new Exception("attachments=" + d.attachments.size());
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        MailClient.downloadAttachment(email, pw, "INBOX", uid, d.attachments.get(0).index, bos);
        String got = new String(bos.toByteArray(), Charset.forName("UTF-8"));
        if (!got.contains(stamp)) throw new Exception("attachment content mismatch: " + got);
        System.out.println("PASS attachment-download (" + d.attachments.get(0).name + ")");

        // Star toggle
        MailClient.setFlag(email, pw, "INBOX", uid, "star", true);
        MailClient.MsgDetail d2 = MailClient.getMessage(email, pw, "INBOX", uid);
        if (!d2.starred) throw new Exception("star not set");
        MailClient.setFlag(email, pw, "INBOX", uid, "star", false);
        System.out.println("PASS star-toggle");

        // Search
        List<MailClient.MsgSummary> hits = MailClient.search(email, pw, "INBOX", stamp, 10);
        boolean hitOk = false;
        for (MailClient.MsgSummary ms : hits) if (ms.uid == uid) hitOk = true;
        if (!hitOk) throw new Exception("search did not find test mail");
        System.out.println("PASS search");

        // Sent copy
        List<MailClient.MsgSummary> sent = MailClient.listMessages(email, pw, "Sent", 10);
        boolean inSent = false;
        for (MailClient.MsgSummary ms : sent) if (subject.equals(ms.subject)) inSent = true;
        System.out.println(inSent ? "PASS sent-copy" : "WARN no sent copy");

        // Draft
        MailClient.saveDraft(email, pw, email, "draft-" + stamp, "Draft body");
        List<MailClient.MsgSummary> drafts = MailClient.listMessages(email, pw, "Drafts", 10);
        boolean inDrafts = false;
        long draftUid = -1;
        for (MailClient.MsgSummary ms : drafts) if (("draft-" + stamp).equals(ms.subject)) { inDrafts = true; draftUid = ms.uid; }
        if (!inDrafts) throw new Exception("draft not saved");
        System.out.println("PASS draft");
        MailClient.deleteMessage(email, pw, "Drafts", draftUid);

        // Inbox status (for notifications)
        int[] st = MailClient.inboxStatus(email, pw);
        System.out.println("PASS inboxStatus total=" + st[0] + " unread=" + st[1]);
        long latest = MailClient.inboxLatestUid(email, pw);
        if (latest != uid) throw new Exception("latestUid " + latest + " != " + uid);
        System.out.println("PASS latestUid");

        // Delete flow
        MailClient.deleteMessage(email, pw, "INBOX", uid);
        List<MailClient.MsgSummary> trash = MailClient.listMessages(email, pw, "Trash", 10);
        boolean inTrash = false;
        long trashUid = -1;
        for (MailClient.MsgSummary ms : trash) if (subject.equals(ms.subject)) { inTrash = true; trashUid = ms.uid; }
        if (!inTrash) throw new Exception("deleted mail not in Trash");
        System.out.println("PASS delete-to-trash");
        MailClient.deleteMessage(email, pw, "Trash", trashUid);
        System.out.println("PASS permanent-delete");
        System.out.println("ALL E2E PASS");
    }
}
