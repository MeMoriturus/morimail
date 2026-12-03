import io.github.memoriturus.morimail.MailClient;

import java.util.Base64;
import java.util.Properties;

import javax.activation.DataHandler;
import javax.mail.Session;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;
import javax.mail.util.ByteArrayDataSource;

/** 桌面单测：不连服务器，本地拼一封带内嵌图的 HTML 信，验证解析/清洗/内嵌。 */
public class TestHtml {
    static void check(boolean cond, String name) {
        if (!cond) throw new RuntimeException("FAIL: " + name);
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) throws Exception {
        Session s = Session.getInstance(new Properties());

        // ---- 信 1：alternative(plain + related(html + 内嵌图))，HTML 里混了危险东西 ----
        String html = "<html><head><title>x</title><script>alert(1)</script></head>"
                + "<body onload=\"evil()\">"
                + "<h1>标题一</h1><p>正文段落，看看排版。</p>"
                + "<p><img src=\"cid:img1\" alt=\"内嵌图\"></p>"
                + "<p><img src=\"https://tracker.example/pixel.png\"></p>"
                + "<a href=\"javascript:evil()\">坏链接</a>"
                + "<form action=\"https://evil.example/\"><input type=\"text\"></form>"
                + "<iframe src=\"https://evil.example/\"></iframe>"
                + "</body></html>";

        MimeBodyPart plainPart = new MimeBodyPart();
        plainPart.setText("纯文字版本的一行", "UTF-8");

        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setContent(html, "text/html; charset=UTF-8");

        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8Xw8AAwMCAO+ip1sAAAAASUVORK5CYII=");
        MimeBodyPart imgPart = new MimeBodyPart();
        imgPart.setDataHandler(new DataHandler(new ByteArrayDataSource(png, "image/png")));
        imgPart.setHeader("Content-ID", "<img1>");
        imgPart.setDisposition(MimeBodyPart.INLINE);

        MimeMultipart related = new MimeMultipart("related");
        related.addBodyPart(htmlPart);
        related.addBodyPart(imgPart);
        MimeBodyPart relatedPart = new MimeBodyPart();
        relatedPart.setContent(related);

        MimeMultipart alt = new MimeMultipart("alternative");
        alt.addBodyPart(plainPart);
        alt.addBodyPart(relatedPart);

        MimeMessage msg = new MimeMessage(s);
        msg.setSubject("html-test");
        msg.setContent(alt);
        msg.saveChanges();

        MailClient.HtmlParts hp = MailClient.collectHtmlParts(msg);
        check(hp.plain != null && hp.plain.contains("纯文字版本"), "plain-part-kept");
        check(hp.html != null && hp.html.contains("标题一"), "html-part-found");
        check(hp.inlineData.containsKey("img1"), "inline-image-collected");

        String display = MailClient.buildDisplayHtml(hp);
        check(display != null && display.contains("data:image/png;base64,"), "inline-image-embedded");
        check(!display.contains("cid:img1"), "cid-replaced");
        String low = display.toLowerCase();
        check(!low.contains("<script"), "script-removed");
        check(!low.contains("onload"), "event-handler-removed");
        check(!low.contains("javascript:"), "javascript-url-removed");
        check(!low.contains("<form"), "form-removed");
        check(!low.contains("<iframe"), "iframe-removed");
        check(display.contains("tracker.example"), "remote-image-kept-for-webview-blocking");
        check(display.contains("正文段落"), "html-body-text-kept");

        // ---- 信 2：只有纯文字 ----
        MimeMessage msg2 = new MimeMessage(s);
        msg2.setText("只有纯文字", "UTF-8");
        msg2.saveChanges();
        MailClient.HtmlParts hp2 = MailClient.collectHtmlParts(msg2);
        check(hp2.html == null, "plain-only-no-html");
        check(hp2.plain != null && hp2.plain.contains("只有纯文字"), "plain-only-plain-kept");
        check(MailClient.buildDisplayHtml(hp2) == null, "plain-only-display-null");

        // ---- 信 3：只有 HTML（无 plain），stripHtml 还能给回复引用兜底 ----
        MimeMessage msg3 = new MimeMessage(s);
        msg3.setContent("<p>只有网页版<br>第二行</p>", "text/html; charset=UTF-8");
        msg3.saveChanges();
        MailClient.HtmlParts hp3 = MailClient.collectHtmlParts(msg3);
        check(hp3.html != null && hp3.plain == null, "html-only-parts");
        String stripped = MailClient.stripHtml(hp3.html);
        check(stripped.contains("只有网页版") && stripped.contains("第二行"), "html-only-strip");

        System.out.println("ALL HTML TESTS PASS");
    }
}
