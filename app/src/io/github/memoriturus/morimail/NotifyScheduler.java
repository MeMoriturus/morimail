package io.github.memoriturus.morimail;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/** New-mail notifications: JobScheduler checks the inbox every 15 minutes (battery-friendly and Doze-safe). */
public class NotifyScheduler {
    public static final String CHANNEL = "newmail";
    private static final int JOB_ID = 4242;
    public static final long INTERVAL_MS = 15 * 60 * 1000L;

    public static boolean enabled(Context c) {
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("notify", true);
    }

    public static void schedule(Context c) {
        if (!enabled(c) || !SecureStore.hasAccount(c)) return;
        if (Build.VERSION.SDK_INT >= 33
                && c.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return; // No notification permission yet; MainActivity reschedules after the user grants it
        }
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, MailSyncJobService.class))
                .setPeriodic(INTERVAL_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build();
        js.schedule(job);
    }

    public static void cancel(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) js.cancel(JOB_ID);
    }

    /** Check the inbox once and notify on new mail. Returns whether new mail was found. */
    public static boolean checkAndNotify(Context context) {
        try {
            ServerConfig.init(context);
            if (!enabled(context) || !SecureStore.hasAccount(context)) return false;
            String email = SecureStore.getEmail(context);
            String pw = SecureStore.getPassword(context, email);
            int[] st = MailClient.inboxStatus(email, pw);
            long latestUid = MailClient.inboxLatestUid(email, pw);
            SharedPreferences sp = context.getSharedPreferences("notify_state", Context.MODE_PRIVATE);
            long lastUid = sp.getLong("uid_" + email, -1);
            sp.edit().putLong("uid_" + email, latestUid).apply();
            if (lastUid >= 0 && latestUid > lastUid && st[1] > 0) {
                postNotification(context, st[1]);
                return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private static void postNotification(Context context, int unread) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "New mail",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("Alerts when new mail arrives");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(context, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(context, 7, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL)
                : new Notification.Builder(context);
        b.setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("MoriMail")
                .setContentText("You have " + unread + (unread == 1 ? " unread message" : " unread messages") + " in your inbox")
                .setContentIntent(pi)
                .setAutoCancel(true);
        nm.notify(1001, b.build());
    }

    public static class MailSyncJobService extends JobService {
        private volatile Thread worker;
        private volatile boolean stopped;

        @Override
        public boolean onStartJob(final JobParameters params) {
            stopped = false;
            worker = new Thread(new Runnable() {
                public void run() {
                    checkAndNotify(MailSyncJobService.this);
                    if (!stopped) jobFinished(params, false);
                }
            });
            worker.start();
            return true;
        }

        @Override
        public boolean onStopJob(JobParameters params) {
            stopped = true;
            if (worker != null) worker.interrupt();
            return false;
        }
    }
}
