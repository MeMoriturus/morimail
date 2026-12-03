package io.github.memoriturus.morimail;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class SettingsActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ServerConfig.init(this);
        final SharedPreferences sp = getSharedPreferences("settings", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        int pad = Ui.dp(this, 22);
        root.setPadding(pad, pad, pad, pad);

        TextView title = Ui.label(this, "⚙ Settings", 24, Ui.ACCENT_DARK, true);
        root.addView(title);

        TextView srvLabel = Ui.label(this, "Server (your mail server)", 15, Ui.TEXT, true);
        LinearLayout.LayoutParams s0 = new LinearLayout.LayoutParams(-1, -2);
        s0.topMargin = Ui.dp(this, 24);
        root.addView(srvLabel, s0);

        final EditText hostField = new EditText(this);
        hostField.setText(ServerConfig.host(this));
        hostField.setHint("Server address, e.g. mail.example.com");
        hostField.setSingleLine(true);
        hostField.setTextSize(16);
        root.addView(hostField);

        final EditText imapField = new EditText(this);
        imapField.setText(String.valueOf(ServerConfig.imapPort(this)));
        imapField.setHint("IMAP port (SSL)");
        imapField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        imapField.setSingleLine(true);
        imapField.setTextSize(16);
        root.addView(imapField);

        final EditText smtpField = new EditText(this);
        smtpField.setText(String.valueOf(ServerConfig.smtpPort(this)));
        smtpField.setHint("SMTP port (STARTTLS)");
        smtpField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        smtpField.setSingleLine(true);
        smtpField.setTextSize(16);
        root.addView(smtpField);

        final EditText adminField = new EditText(this);
        adminField.setText(ServerConfig.adminUrl(this));
        adminField.setHint("Admin URL (optional, https://…)");
        adminField.setSingleLine(true);
        adminField.setTextSize(16);
        root.addView(adminField);

        Button srvBtn = Ui.accentButton(this, "Save server settings");
        LinearLayout.LayoutParams sbP = new LinearLayout.LayoutParams(-1, -2);
        sbP.topMargin = Ui.dp(this, 12);
        root.addView(srvBtn, sbP);
        srvBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String err = ServerConfig.save(SettingsActivity.this,
                        hostField.getText().toString(),
                        parsePort(imapField.getText().toString()),
                        parsePort(smtpField.getText().toString()),
                        adminField.getText().toString());
                Toast.makeText(SettingsActivity.this,
                        err == null ? "Server settings saved" : err, Toast.LENGTH_LONG).show();
            }
        });

        TextView sigLabel = Ui.label(this, "Signature (added to new messages)", 15, Ui.TEXT, true);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(-1, -2);
        l1.topMargin = Ui.dp(this, 24);
        root.addView(sigLabel, l1);

        final EditText sigField = new EditText(this);
        sigField.setText(sp.getString("signature", ""));
        sigField.setHint("e.g. Your Name");
        sigField.setTextSize(16);
        sigField.setMinLines(2);
        root.addView(sigField);

        TextView nLabel = Ui.label(this, "New mail notifications (checks inbox every 15 minutes)", 15, Ui.TEXT, true);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(-1, -2);
        l2.topMargin = Ui.dp(this, 24);
        root.addView(nLabel, l2);

        final Switch notifySwitch = new Switch(this);
        notifySwitch.setText("Notify me about new mail");
        notifySwitch.setTextSize(16);
        notifySwitch.setChecked(sp.getBoolean("notify", true));
        root.addView(notifySwitch);
        notifySwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                sp.edit().putBoolean("notify", checked).apply();
                if (checked) {
                    NotifyScheduler.schedule(SettingsActivity.this);
                    Toast.makeText(SettingsActivity.this, "Notifications on", Toast.LENGTH_SHORT).show();
                } else {
                    NotifyScheduler.cancel(SettingsActivity.this);
                    Toast.makeText(SettingsActivity.this, "Notifications off", Toast.LENGTH_SHORT).show();
                }
            }
        });

        Button saveBtn = Ui.accentButton(this, "Save signature");
        LinearLayout.LayoutParams bP = new LinearLayout.LayoutParams(-1, -2);
        bP.topMargin = Ui.dp(this, 28);
        root.addView(saveBtn, bP);
        saveBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sp.edit().putString("signature", sigField.getText().toString()).apply();
                Toast.makeText(SettingsActivity.this, "Saved", Toast.LENGTH_SHORT).show();
                finish();
            }
        });

        TextView about = Ui.label(this, "MoriMail v2.5.1 · io.github.memoriturus.morimail\nServer: " + ServerConfig.host(this) + " (IMAP " + ServerConfig.imapPort(this) + " / SMTP " + ServerConfig.smtpPort(this) + ")\nPassword is encrypted on this device only.", 13, Ui.MUTED, false);
        LinearLayout.LayoutParams aP = new LinearLayout.LayoutParams(-1, -2);
        aP.topMargin = Ui.dp(this, 30);
        root.addView(about, aP);

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }
    private static int parsePort(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return -1; }
    }

}
