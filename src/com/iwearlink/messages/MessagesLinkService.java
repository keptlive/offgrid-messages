package com.iwearlink.messages;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Android 14/15 crash-safe `connectedDevice` foreground service for OffGrid Messages.
 *
 * Keeps the local BLE Heltec V4 radio link alive while the watch display sleeps,
 * suppresses alerts when the user is already viewing that exact conversation thread,
 * and posts crisp Wear OS message notifications that open straight into the sender's thread.
 */
public final class MessagesLinkService extends Service implements MessagesRadioEngine.Listener {

    public static final String CH_SERVICE  = "offgrid_messages_link";
    public static final String CH_MESSAGES = "offgrid_messages_incoming";

    public static final String ACTION_START = "com.iwearlink.messages.SERVICE_START";
    public static final String ACTION_STOP  = "com.iwearlink.messages.SERVICE_STOP";

    private static final int SERVICE_NOTIF_ID = 4101;
    private static final int MSG_NOTIF_BASE   = 4200;

    private MessagesRadioEngine engine;
    private NotificationManager nm;
    private Vibrator vibrator;
    private int msgSeq = 0;

    public static boolean hasForegroundBtPermission(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    public static boolean start(Context ctx) {
        if (!hasForegroundBtPermission(ctx)) return false;
        Intent i = new Intent(ctx, MessagesLinkService.class);
        i.setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
            return true;
        } catch (SecurityException | IllegalStateException e) {
            return false;
        }
    }

    public static void stop(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.stopService(new Intent(ctx, MessagesLinkService.class));
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        engine = MessagesRadioEngine.get(this);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        ensureChannels();
        engine.addListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = (intent.getAction() != null) ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Exception ignored) {}
            engine.setBackgroundServiceActive(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!hasForegroundBtPermission(this)) {
            engine.setBackgroundServiceActive(false);
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification ongoing = buildOngoingNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(SERVICE_NOTIF_ID, ongoing, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(SERVICE_NOTIF_ID, ongoing);
            }
        } catch (SecurityException | IllegalStateException e) {
            engine.setBackgroundServiceActive(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        engine.setBackgroundServiceActive(true);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Exception ignored) {}
        if (engine != null) {
            engine.removeListener(this);
            engine.setBackgroundServiceActive(false);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onStateChanged() {
        if (nm != null && engine != null && engine.backgroundServiceActive) {
            try { nm.notify(SERVICE_NOTIF_ID, buildOngoingNotification()); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onIncomingMessage(MessageStore.ChatMessage msg) {
        if (msg == null || msg.outgoing) return;
        // Suppress buzz & notification when user is already viewing this exact conversation thread
        if (engine != null && engine.isViewingThreadInForeground(msg.threadId)) return;
        vibrateCrisp();
        postIncomingMessageNotification(msg);
    }

    private void ensureChannels() {
        if (nm == null || Build.VERSION.SDK_INT < 26) return;
        NotificationChannel svc = new NotificationChannel(
                CH_SERVICE, "Messages Radio Link", NotificationManager.IMPORTANCE_MIN);
        svc.setShowBadge(false);
        nm.createNotificationChannel(svc);

        NotificationChannel msgs = new NotificationChannel(
                CH_MESSAGES, "New Messages", NotificationManager.IMPORTANCE_HIGH);
        msgs.enableVibration(false);
        nm.createNotificationChannel(msgs);
    }

    private Notification buildOngoingNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        int unread = engine.getStore().getTotalUnreadCount();
        String title = "OffGrid Messages · " + engine.mode.label;
        String detail;
        if (unread > 0) {
            detail = unread + (unread == 1 ? " unread message" : " unread messages");
        } else if (engine.isConnected()) {
            detail = "Listening via " + engine.getFriendlyRadioLabel();
        } else {
            detail = engine.statusText;
        }

        return new Notification.Builder(this, CH_SERVICE)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(detail)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void postIncomingMessageNotification(MessageStore.ChatMessage msg) {
        if (nm == null) return;
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        open.putExtra(MainActivity.EXTRA_OPEN_THREAD, msg.threadId);
        int reqCode = 100 + Math.abs(msg.threadId.hashCode() % 900);
        PendingIntent pi = PendingIntent.getActivity(
                this, reqCode, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String contactName = engine.getStore().resolveDisplayName(msg.senderCallsign);
        String title = MessageStore.GROUP_THREAD_ID.equals(msg.threadId)
                ? ("#" + engine.channel + " · " + contactName)
                : contactName;

        Notification n = new Notification.Builder(this, CH_MESSAGES)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(msg.text)
                .setStyle(new Notification.BigTextStyle().bigText(msg.text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();

        // Coalesce notifications per thread so a conversation updates neatly instead of spamming
        int notifId = MSG_NOTIF_BASE + Math.abs(msg.threadId.hashCode() % 64);
        try {
            nm.notify(notifId, n);
            msgSeq++;
        } catch (Exception ignored) {}
    }

    private void vibrateCrisp() {
        if (vibrator == null || !vibrator.hasVibrator()) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 40, 50, 65}, -1));
            } else {
                vibrator.vibrate(new long[]{0, 40, 50, 65}, -1);
            }
        } catch (Exception ignored) {}
    }
}
