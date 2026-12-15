package id.bram.launcherduo;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.app.role.RoleManager;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ContentUris;
import android.database.Cursor;
import android.graphics.Outline;
import android.provider.CalendarContract;
import android.provider.ContactsContract;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.AlarmClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.provider.Telephony;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity implements SensorEventListener {
    private WebView web;
    private SensorManager sensors;
    private Sensor hinge;
    private long lastHinge;
    private float density;
    private int insetTop = 32, insetBottom = 0;
    private boolean pageReady;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, String> iconCache = new HashMap<>();
    private volatile String appsJson = "[]";
    private volatile String defaultsJson = "{}";
    private final Object loadLock = new Object();
    private ValueCallback<Uri[]> fileCallback;
    private static final int PICK_IMAGE = 77;
    private static final int REQ_BIND = 78, REQ_CONF = 79, REQ_HOME = 80, PERM_CAL = 5, PERM_CON = 6, PERM_LOC = 7, HOST_ID = 1024;
    private FrameLayout root;
    private AppWidgetManager awm;
    private Host host;
    private final Map<Integer, LHost> wviews = new HashMap<>();
    private int pendingWidget = -1;

    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            loadApps();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        w.setNavigationBarContrastEnforced(false);
        density = getResources().getDisplayMetrics().density;

        web = new WebView(this);
        web.setBackgroundColor(isNight() ? 0xFF15121A : 0xFFF3E9EF);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setLongClickable(false);
        web.setOnLongClickListener(v -> true);
        web.setHapticFeedbackEnabled(true);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                openExternal(request.getUrl());
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent pick = Build.VERSION.SDK_INT >= 33
                        ? new Intent(MediaStore.ACTION_PICK_IMAGES)
                        : new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
                try {
                    startActivityForResult(pick, PICK_IMAGE);
                } catch (Exception e) {
                    try {
                        startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), PICK_IMAGE);
                    } catch (Exception e2) {
                        fileCallback = null;
                        toast(tr("Galeri tidak bisa dibuka", "Could not open the gallery"));
                        return false;
                    }
                }
                return true;
            }
        });
        root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        awm = AppWidgetManager.getInstance(this);
        host = new Host(this, HOST_ID);
        BadgeService.activity = new WeakReference<>(this);

        web.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            insetTop = Math.round(i.top / density);
            insetBottom = Math.round(i.bottom / density);
            js("window.setInsets&&setInsets(" + insetTop + "," + insetBottom + ")");
            return insets;
        });

        sensors = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        hinge = sensors != null ? sensors.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) : null;

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addDataScheme("package");
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(packageReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(packageReceiver, f);
        }

        web.loadUrl("file:///android_asset/index.html");
        loadApps();
    }

    private void js(String code) {
        ui.post(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    static String tr(String id, String en) {
        String l = Locale.getDefault().getLanguage();
        return "in".equals(l) || "id".equals(l) ? id : en;
    }

    private void toast(String t) {
        ui.post(() -> Toast.makeText(this, t, Toast.LENGTH_SHORT).show());
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            toast(tr("Tidak ada aplikasi untuk membuka tautan", "No app can open this link"));
        }
    }

    private void loadApps() {
        new Thread(() -> {
            synchronized (loadLock) {
                try {
                    PackageManager pm = getPackageManager();
                    Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                    List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
                    JSONArray arr = new JSONArray();
                    Map<String, String> pkgToId = new HashMap<>();
                    for (ResolveInfo ri : list) {
                        if (ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (pkg.equals(getPackageName())) continue;
                        String id = pkg + "/" + ri.activityInfo.name;
                        long installed = 0, updated = 0;
                        try {
                            PackageInfo pi = pm.getPackageInfo(pkg, 0);
                            installed = pi.firstInstallTime;
                            updated = pi.lastUpdateTime;
                        } catch (Exception ignored) {
                        }
                        String key = id + ":" + updated;
                        String img = iconCache.get(key);
                        if (img == null) {
                            img = iconToDataUrl(ri.loadIcon(pm));
                            iconCache.put(key, img);
                        }
                        ApplicationInfo ai = ri.activityInfo.applicationInfo;
                        JSONObject o = new JSONObject();
                        o.put("id", id);
                        o.put("n", String.valueOf(ri.loadLabel(pm)));
                        o.put("c", ai != null ? ai.category : -1);
                        o.put("t", installed);
                        o.put("img", img);
                        arr.put(o);
                        if (!pkgToId.containsKey(pkg)) pkgToId.put(pkg, id);
                    }
                    JSONObject d = new JSONObject();
                    putDefault(d, "dial", pkgFor(pm, new Intent(Intent.ACTION_DIAL)), pkgToId);
                    putDefault(d, "sms", Telephony.Sms.getDefaultSmsPackage(this), pkgToId);
                    putDefault(d, "browser", pkgFor(pm, new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))), pkgToId);
                    putDefault(d, "camera", pkgFor(pm, new Intent(MediaStore.ACTION_IMAGE_CAPTURE)), pkgToId);
                    appsJson = arr.toString();
                    defaultsJson = d.toString();
                    if (pageReady) js("window.onAppsReady&&onAppsReady()");
                } catch (Exception e) {
                    toast(tr("Gagal membaca daftar aplikasi", "Could not read the app list"));
                }
            }
        }).start();
    }

    private static void putDefault(JSONObject d, String key, String pkg, Map<String, String> pkgToId) {
        try {
            if (pkg != null && pkgToId.containsKey(pkg)) d.put(key, pkgToId.get(pkg));
        } catch (Exception ignored) {
        }
    }

    private static String pkgFor(PackageManager pm, Intent intent) {
        try {
            ResolveInfo r = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (r == null || r.activityInfo == null) return null;
            String p = r.activityInfo.packageName;
            if ("android".equals(p)) return null;
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    private String iconToDataUrl(Drawable d) {
        final int size = 144;
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        if (d instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable a = (AdaptiveIconDrawable) d;
            int o = size / 4;
            Drawable bg = a.getBackground();
            Drawable fg = a.getForeground();
            if (bg != null) {
                bg.setBounds(-o, -o, size + o, size + o);
                bg.draw(c);
            } else {
                c.drawColor(Color.WHITE);
            }
            if (fg != null) {
                fg.setBounds(-o, -o, size + o, size + o);
                fg.draw(c);
            }
        } else if (d != null) {
            c.drawColor(Color.WHITE);
            int p = size / 8;
            d.setBounds(p, p, size - p, size - p);
            d.draw(c);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
        b.recycle();
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private boolean isNight() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private void startSafe(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast(tr("Tidak bisa dibuka di HP ini", "Cannot be opened on this phone"));
        }
    }

    void sendLoc(android.location.Location l) {
        if (l == null) {
            js("window.onLoc&&onLoc({})");
            return;
        }
        final double la = l.getLatitude(), lo = l.getLongitude();
        new Thread(() -> {
            String name = "";
            try {
                if (android.location.Geocoder.isPresent()) {
                    java.util.List<android.location.Address> as = new android.location.Geocoder(this, Locale.getDefault()).getFromLocation(la, lo, 1);
                    if (as != null && !as.isEmpty()) {
                        android.location.Address a = as.get(0);
                        name = a.getSubLocality() != null ? a.getSubLocality() : a.getLocality() != null ? a.getLocality() : a.getSubAdminArea() != null ? a.getSubAdminArea() : "";
                    }
                }
            } catch (Exception ignored) {
            }
            JSONObject o = new JSONObject();
            try {
                o.put("lat", la);
                o.put("lon", lo);
                o.put("name", name);
            } catch (Exception ignored) {
            }
            final String js = o.toString();
            ui.post(() -> js("window.onLoc&&onLoc(" + js + ")"));
        }).start();
    }

    void pushBadges(String json) {
        if (pageReady) js("window.onBadges&&onBadges(" + json + ")");
    }

    private Intent settingsIntent(String k) {
        switch (k == null ? "" : k) {
            case "wifi": return new Intent(Settings.ACTION_WIFI_SETTINGS);
            case "bt": return new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            case "tampilan": return new Intent(Settings.ACTION_DISPLAY_SETTINGS);
            case "suara": return new Intent(Settings.ACTION_SOUND_SETTINGS);
            case "baterai": return new Intent(Intent.ACTION_POWER_USAGE_SUMMARY);
            case "notif": return new Intent("android.settings.ALL_APPS_NOTIFICATION_SETTINGS");
            case "aplikasi": return new Intent(Settings.ACTION_APPLICATION_SETTINGS);
            case "penyimpanan": return new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS);
            case "lokasi": return new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
            case "keamanan": return new Intent(Settings.ACTION_SECURITY_SETTINGS);
            case "tanggal": return new Intent(Settings.ACTION_DATE_SETTINGS);
            case "bahasa": return new Intent(Settings.ACTION_LOCALE_SETTINGS);
            case "data": return new Intent(Settings.ACTION_DATA_USAGE_SETTINGS);
            case "pesawat": return new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS);
            case "hotspot": return new Intent(Settings.ACTION_WIRELESS_SETTINGS);
            case "nfc": return new Intent(Settings.ACTION_NFC_SETTINGS);
            case "akun": return new Intent(Settings.ACTION_SYNC_SETTINGS);
            case "aksesibilitas": return new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            case "tentang": return new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
            case "beranda": return new Intent(Settings.ACTION_HOME_SETTINGS);
            default: return new Intent(Settings.ACTION_SETTINGS);
        }
    }

    private String calendarJson() {
        try {
            if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED)
                return "{\"perm\":false,\"ev\":[]}";
            long now = System.currentTimeMillis();
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.set(java.util.Calendar.HOUR_OF_DAY, 23);
            c.set(java.util.Calendar.MINUTE, 59);
            c.set(java.util.Calendar.SECOND, 59);
            long end = c.getTimeInMillis();
            Uri.Builder b = CalendarContract.Instances.CONTENT_URI.buildUpon();
            ContentUris.appendId(b, now);
            ContentUris.appendId(b, end);
            String[] proj = {CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
                    CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.ALL_DAY};
            JSONArray ev = new JSONArray();
            SimpleDateFormat f = new SimpleDateFormat("HH.mm", Locale.getDefault());
            try (Cursor cur = getContentResolver().query(b.build(), proj, null, null, CalendarContract.Instances.BEGIN + " ASC")) {
                while (cur != null && cur.moveToNext() && ev.length() < 5) {
                    long be = cur.getLong(1), en = cur.getLong(2);
                    boolean all = cur.getInt(4) == 1;
                    if (!all && en <= now) continue;
                    JSONObject o = new JSONObject();
                    String t = cur.getString(0);
                    o.put("t", t == null || t.isEmpty() ? tr("(Tanpa judul)", "(No title)") : t);
                    o.put("s", all ? tr("Sepanjang hari", "All day") : f.format(new java.util.Date(be)));
                    o.put("e", all ? "" : f.format(new java.util.Date(en)));
                    String loc = cur.getString(3);
                    o.put("l", loc == null ? "" : loc);
                    ev.put(o);
                }
            }
            return "{\"perm\":true,\"ev\":" + ev + "}";
        } catch (Exception e) {
            return "{\"perm\":true,\"ev\":[]}";
        }
    }

    private String contactsJson(String q) {
        try {
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
                return "{\"perm\":false,\"list\":[]}";
            JSONArray a = new JSONArray();
            if (q == null || q.trim().isEmpty()) return "{\"perm\":true,\"list\":[]}";
            Uri u = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(q.trim()));
            String[] proj = {ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID, ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY};
            Set<Long> seen = new HashSet<>();
            try (Cursor c = getContentResolver().query(u, proj, null, null, null)) {
                while (c != null && c.moveToNext() && a.length() < 5) {
                    long cid = c.getLong(2);
                    if (!seen.add(cid)) continue;
                    JSONObject o = new JSONObject();
                    o.put("n", c.getString(0));
                    o.put("num", c.getString(1));
                    o.put("uri", ContactsContract.Contacts.getLookupUri(cid, c.getString(3)).toString());
                    a.put(o);
                }
            }
            return "{\"perm\":true,\"list\":" + a + "}";
        } catch (Exception e) {
            return "{\"perm\":true,\"list\":[]}";
        }
    }

    private void beginAddWidget(String flat) {
        ComponentName cn = ComponentName.unflattenFromString(flat);
        if (cn == null) return;
        int id = host.allocateAppWidgetId();
        pendingWidget = id;
        if (awm.bindAppWidgetIdIfAllowed(id, cn)) {
            configureWidget(id);
        } else {
            Intent i = new Intent(AppWidgetManager.ACTION_APPWIDGET_BIND);
            i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id);
            i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, cn);
            try {
                startActivityForResult(i, REQ_BIND);
            } catch (Exception e) {
                host.deleteAppWidgetId(id);
                pendingWidget = -1;
                toast(tr("Widget tidak bisa ditambahkan", "Widget could not be added"));
            }
        }
    }

    private void configureWidget(int id) {
        AppWidgetProviderInfo info = awm.getAppWidgetInfo(id);
        if (info == null) {
            host.deleteAppWidgetId(id);
            return;
        }
        if (info.configure != null) {
            try {
                host.startAppWidgetConfigureActivityForResult(this, id, 0, REQ_CONF, null);
                return;
            } catch (Exception ignored) {
            }
        }
        finishWidget(id);
    }

    private void finishWidget(int id) {
        pendingWidget = -1;
        AppWidgetProviderInfo info = awm.getAppWidgetInfo(id);
        if (info == null) return;
        String label = info.loadLabel(getPackageManager());
        float wdp = info.minWidth / density, hdp = info.minHeight / density;
        String size = hdp >= 170 ? "l" : wdp >= 170 ? "m" : "s";
        js("window.onWidgetAdded&&onWidgetAdded(" + id + "," + JSONObject.quote(label) + ",'" + size + "'," + JSONObject.quote(info.provider.getPackageName()) + ")");
    }

    @SuppressWarnings("deprecation")
    private void applyWidgetLayout(String json) {
        try {
            JSONArray a = new JSONArray(json);
            Set<Integer> seen = new HashSet<>();
            for (int k = 0; k < a.length(); k++) {
                JSONObject o = a.getJSONObject(k);
                int id = o.getInt("id");
                boolean v = o.getBoolean("v");
                seen.add(id);
                LHost hv = wviews.get(id);
                if (hv == null) {
                    if (!v) continue;
                    AppWidgetProviderInfo info = awm.getAppWidgetInfo(id);
                    if (info == null) continue;
                    hv = (LHost) host.createView(this, id, info);
                    root.addView(hv, new FrameLayout.LayoutParams(1, 1));
                    wviews.put(id, hv);
                }
                if (!v) {
                    hv.setVisibility(View.GONE);
                    continue;
                }
                double wd = o.getDouble("w"), hd = o.getDouble("h");
                int w = (int) Math.round(wd * density), h = (int) Math.round(hd * density);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) hv.getLayoutParams();
                if (lp == null || lp.width != w || lp.height != h) {
                    hv.setLayoutParams(new FrameLayout.LayoutParams(w, h));
                    hv.updateAppWidgetSize(null, (int) wd, (int) hd, (int) wd, (int) hd);
                }
                hv.setTranslationX((float) (o.getDouble("x") * density));
                hv.setTranslationY((float) (o.getDouble("y") * density));
                hv.setVisibility(View.VISIBLE);
            }
            for (Map.Entry<Integer, LHost> e : wviews.entrySet()) {
                if (!seen.contains(e.getKey())) e.getValue().setVisibility(View.GONE);
            }
        } catch (Exception ignored) {
        }
    }

    class Host extends AppWidgetHost {
        Host(Context c, int id) {
            super(c, id);
        }

        @Override
        protected AppWidgetHostView onCreateView(Context c, int id, AppWidgetProviderInfo info) {
            return new LHost(c);
        }
    }

    class LHost extends AppWidgetHostView {
        private float sx, sy;
        private boolean fired;
        private final int slop;
        private final Runnable longPress = () -> {
            fired = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            js("window.onWidgetLong&&onWidgetLong(" + getAppWidgetId() + ")");
        };

        LHost(Context c) {
            super(c);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
            setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View v, Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), 22 * density);
                }
            });
            setClipToOutline(true);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    fired = false;
                    sx = e.getX();
                    sy = e.getY();
                    postDelayed(longPress, 500);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (Math.hypot(e.getX() - sx, e.getY() - sy) > slop) removeCallbacks(longPress);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(longPress);
                    break;
                default:
                    break;
            }
            return fired;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (fired) return true;
            return super.onTouchEvent(e);
        }
    }

    public class Bridge {
        @JavascriptInterface
        public void ready() {
            pageReady = true;
            pushBadges(BadgeService.json);
            if (!"[]".equals(appsJson)) js("window.onAppsReady&&onAppsReady()");
        }

        @JavascriptInterface
        public boolean isDefaultHome() {
            try {
                RoleManager rm = getSystemService(RoleManager.class);
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)) return rm.isRoleHeld(RoleManager.ROLE_HOME);
            } catch (Exception ignored) {
            }
            ResolveInfo r = getPackageManager().resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
            return r != null && r.activityInfo != null && getPackageName().equals(r.activityInfo.packageName);
        }

        @JavascriptInterface
        public void requestHome() {
            ui.post(() -> {
                try {
                    RoleManager rm = getSystemService(RoleManager.class);
                    if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                        startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), REQ_HOME);
                        return;
                    }
                } catch (Exception ignored) {
                }
                startSafe(new Intent(Settings.ACTION_HOME_SETTINGS));
            });
        }

        java.io.File wpFile(String id) {
            java.io.File d = new java.io.File(getFilesDir(), "wp");
            d.mkdirs();
            return new java.io.File(d, id.replaceAll("[^A-Za-z0-9_-]", "") + ".jpg");
        }

        @JavascriptInterface
        public String wpSave(String id, String b64) {
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(wpFile(id))) {
                o.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
                return "ok";
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String wpGet(String id) {
            try {
                java.io.File f = wpFile(id);
                if (!f.exists()) return "";
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                return "data:image/jpeg;base64," + android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void wpDel(String id) {
            try {
                wpFile(id).delete();
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void locate() {
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                ui.post(() -> js("window.onLoc&&onLoc({perm:false})"));
                return;
            }
            ui.post(() -> {
                try {
                    android.location.LocationManager lm = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
                    android.location.Location best = null;
                    for (String pr : lm.getProviders(true)) {
                        try {
                            android.location.Location l = lm.getLastKnownLocation(pr);
                            if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                        } catch (SecurityException ignored) {
                        }
                    }
                    if (best != null && System.currentTimeMillis() - best.getTime() < 30 * 60 * 1000L) {
                        sendLoc(best);
                        return;
                    }
                    final android.location.Location fb = best;
                    String pr = lm.isProviderEnabled("fused") ? "fused" : lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) ? android.location.LocationManager.NETWORK_PROVIDER : null;
                    if (pr == null) {
                        sendLoc(fb);
                        return;
                    }
                    final boolean[] done = {false};
                    lm.getCurrentLocation(pr, null, getMainExecutor(), l -> {
                        if (done[0]) return;
                        done[0] = true;
                        sendLoc(l != null ? l : fb);
                    });
                    ui.postDelayed(() -> {
                        if (done[0]) return;
                        done[0] = true;
                        sendLoc(fb);
                    }, 15000);
                } catch (Exception e) {
                    js("window.onLoc&&onLoc({})");
                }
            });
        }

        @JavascriptInterface
        public String model() {
            return Build.MODEL == null ? "" : Build.MODEL;
        }

        @JavascriptInterface
        public String lang() {
            return Locale.getDefault().toLanguageTag();
        }

        @JavascriptInterface
        public String getApps() {
            return appsJson;
        }

        @JavascriptInterface
        public String getDefaults() {
            return defaultsJson;
        }

        @JavascriptInterface
        public void launch(String id, float x, float y, float w, float h) {
            ui.post(() -> {
                try {
                    String[] p = id.split("/", 2);
                    Intent it = new Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setComponent(new ComponentName(p[0], p[1]))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    Bundle opts = ActivityOptions.makeScaleUpAnimation(web,
                            Math.round(x * density), Math.round(y * density),
                            Math.max(1, Math.round(w * density)), Math.max(1, Math.round(h * density))).toBundle();
                    startActivity(it, opts);
                } catch (Exception e) {
                    toast(tr("Tidak bisa membuka aplikasi", "Could not open the app"));
                }
            });
        }

        @JavascriptInterface
        public void appInfo(String pkg) {
            ui.post(() -> startSafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg))));
        }

        @JavascriptInterface
        public void uninstall(String pkg) {
            ui.post(() -> startSafe(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg))));
        }

        @JavascriptInterface
        public void openAction(String action, String q) {
            ui.post(() -> {
                Intent i = null;
                try {
                    switch (action) {
                        case "wifi": i = new Intent(Settings.ACTION_WIFI_SETTINGS); break;
                        case "alarm": i = new Intent(AlarmClock.ACTION_SHOW_ALARMS); break;
                        case "kalender": i = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALENDAR); break;
                        case "baterai": i = new Intent(Intent.ACTION_POWER_USAGE_SUMMARY); break;
                        case "home": i = new Intent(Settings.ACTION_HOME_SETTINGS); break;
                        case "set": i = settingsIntent(q); break;
                        case "kontak": i = new Intent(Intent.ACTION_VIEW, Uri.parse(q)); break;
                        case "notifakses": i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS); break;
                        case "web": i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + URLEncoder.encode(q == null ? "" : q, "UTF-8"))); break;
                        default: break;
                    }
                } catch (Exception ignored) {
                }
                if (i != null) {
                    if ("set".equals(action)) {
                        try {
                            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        } catch (Exception e) {
                            startSafe(new Intent(Settings.ACTION_SETTINGS));
                        }
                    } else {
                        startSafe(i);
                    }
                }
            });
        }

        @JavascriptInterface
        public String calendar() {
            return calendarJson();
        }

        @JavascriptInterface
        public String contacts(String q) {
            return contactsJson(q);
        }

        @JavascriptInterface
        public void requestPerm(String k) {
            ui.post(() -> {
                if ("lok".equals(k)) {
                    requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION}, PERM_LOC);
                    return;
                }
                boolean cal = "cal".equals(k);
                requestPermissions(new String[]{cal ? Manifest.permission.READ_CALENDAR : Manifest.permission.READ_CONTACTS}, cal ? PERM_CAL : PERM_CON);
            });
        }

        @JavascriptInterface
        public boolean badgeAccess() {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                return nm.isNotificationListenerAccessGranted(new ComponentName(MainActivity.this, BadgeService.class));
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String widgetProviders() {
            JSONArray a = new JSONArray();
            try {
                PackageManager pm = getPackageManager();
                for (AppWidgetProviderInfo info : awm.getInstalledProviders()) {
                    JSONObject o = new JSONObject();
                    String pkg = info.provider.getPackageName();
                    o.put("p", info.provider.flattenToString());
                    o.put("pkg", pkg);
                    o.put("n", info.loadLabel(pm));
                    String app = pkg;
                    try {
                        app = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
                    } catch (Exception ignored) {
                    }
                    o.put("app", app);
                    o.put("w", Math.round(info.minWidth / density));
                    o.put("h", Math.round(info.minHeight / density));
                    a.put(o);
                }
            } catch (Exception ignored) {
            }
            return a.toString();
        }

        @JavascriptInterface
        public String widgetIds() {
            JSONArray a = new JSONArray();
            try {
                for (int id : host.getAppWidgetIds()) a.put(id);
            } catch (Exception ignored) {
            }
            return a.toString();
        }

        @JavascriptInterface
        public void addWidget(String flat) {
            ui.post(() -> beginAddWidget(flat));
        }

        @JavascriptInterface
        public void deleteWidget(int id) {
            ui.post(() -> {
                LHost v = wviews.remove(id);
                if (v != null) root.removeView(v);
                try {
                    host.deleteAppWidgetId(id);
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void layoutWidgets(String json) {
            ui.post(() -> applyWidgetLayout(json));
        }

        @JavascriptInterface
        public String battery() {
            try {
                BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
                int level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                return "{\"l\":" + level + ",\"c\":" + bm.isCharging() + "}";
            } catch (Exception e) {
                return "{\"l\":0,\"c\":false}";
            }
        }

        @JavascriptInterface
        public void haptic() {
            ui.post(() -> web.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS));
        }

        @JavascriptInterface
        public String insets() {
            return "{\"t\":" + insetTop + ",\"b\":" + insetBottom + "}";
        }

        @JavascriptInterface
        public boolean isNight() {
            return MainActivity.this.isNight();
        }

        @JavascriptInterface
        public boolean hasHinge() {
            return hinge != null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_HOME) {
            if (resultCode != RESULT_OK) startSafe(new Intent(Settings.ACTION_HOME_SETTINGS));
            js("window.onHomeResult&&onHomeResult()");
            return;
        }
        if (requestCode == REQ_BIND) {
            if (resultCode == RESULT_OK && pendingWidget != -1) configureWidget(pendingWidget);
            else if (pendingWidget != -1) {
                host.deleteAppWidgetId(pendingWidget);
                pendingWidget = -1;
            }
            return;
        }
        if (requestCode == REQ_CONF) {
            if (resultCode == RESULT_OK && pendingWidget != -1) finishWidget(pendingWidget);
            else if (pendingWidget != -1) {
                host.deleteAppWidgetId(pendingWidget);
                pendingWidget = -1;
            }
            return;
        }
        if (requestCode == PICK_IMAGE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) result = new Uri[]{data.getData()};
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        String k = requestCode == PERM_CAL ? "cal" : requestCode == PERM_LOC ? "lok" : "kontak";
        if (!ok && permissions.length > 0 && !shouldShowRequestPermissionRationale(permissions[0])) {
            toast(tr("Izinkan lewat Info Aplikasi > Izin", "Allow it in App info > Permissions"));
            startSafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        }
        js("window.onPerm&&onPerm('" + k + "'," + ok + ")");
    }

    @Override
    protected void onStart() {
        super.onStart();
        try {
            host.startListening();
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        try {
            host.stopListening();
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hinge != null) sensors.registerListener(this, hinge, SensorManager.SENSOR_DELAY_GAME);
        js("window.onResume&&onResume()");
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (hinge != null) sensors.unregisterListener(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (hasWindowFocus()) js("window.goHome&&goHome()");
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        js("window.onBack&&onBack()");
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        density = getResources().getDisplayMetrics().density;
        js("window.setNight&&setNight(" + isNight() + ")");
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        long now = SystemClock.uptimeMillis();
        if (now - lastHinge < 16) return;
        lastHinge = now;
        if (web != null) web.evaluateJavascript("window.onHinge&&onHinge(" + event.values[0] + ")", null);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(packageReceiver);
        } catch (Exception ignored) {
        }
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
