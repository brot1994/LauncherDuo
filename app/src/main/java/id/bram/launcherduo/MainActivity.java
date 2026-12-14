package id.bram.launcherduo;

import android.app.Activity;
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
                        toast("Galeri tidak bisa dibuka");
                        return false;
                    }
                }
                return true;
            }
        });
        setContentView(web);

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

    private void toast(String t) {
        ui.post(() -> Toast.makeText(this, t, Toast.LENGTH_SHORT).show());
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            toast("Tidak ada aplikasi untuk membuka tautan");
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
                    toast("Gagal membaca daftar aplikasi");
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
            toast("Tidak bisa dibuka di HP ini");
        }
    }

    public class Bridge {
        @JavascriptInterface
        public void ready() {
            pageReady = true;
            if (!"[]".equals(appsJson)) js("window.onAppsReady&&onAppsReady()");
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
                    toast("Tidak bisa membuka aplikasi");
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
                        case "web": i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + URLEncoder.encode(q == null ? "" : q, "UTF-8"))); break;
                        default: break;
                    }
                } catch (Exception ignored) {
                }
                if (i != null) startSafe(i);
            });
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
        if (requestCode == PICK_IMAGE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) result = new Uri[]{data.getData()};
            fileCallback.onReceiveValue(result);
            fileCallback = null;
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
