package id.bram.launcherduo;

import android.app.Notification;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

public class BadgeService extends NotificationListenerService {
    static volatile String json = "{}";
    static WeakReference<MainActivity> activity;

    @Override
    public void onListenerConnected() {
        recount();
    }

    @Override
    public void onListenerDisconnected() {
        json = "{}";
        push();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        recount();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        recount();
    }

    private void recount() {
        try {
            StatusBarNotification[] all = getActiveNotifications();
            Map<String, Integer> m = new HashMap<>();
            if (all != null) {
                for (StatusBarNotification s : all) {
                    Notification n = s.getNotification();
                    if (n == null || !s.isClearable() || s.isOngoing()) continue;
                    if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                    String pkg = s.getPackageName();
                    Integer c = m.get(pkg);
                    m.put(pkg, c == null ? 1 : c + 1);
                }
            }
            json = new JSONObject(m).toString();
        } catch (Exception e) {
            json = "{}";
        }
        push();
    }

    private void push() {
        MainActivity a = activity != null ? activity.get() : null;
        if (a != null) a.pushBadges(json);
    }
}
