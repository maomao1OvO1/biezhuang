package com.maomao.biezhuang;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * 别装 —— 只控制两个 OPPO 组件的双开关。
 *
 * 0: com.oplus.appdetail       （OPPO 应用安装器 / 安全安装拦截）
 * 1: com.coloros.phonemanager  （OPPO 手机管家）
 *
 * 通过 Shizuku 的 shell 身份执行 pm disable-user / pm enable。
 * 不申请联网、存储、媒体权限。只接受这两个固定包名。
 */
public class MainActivity extends Activity {

    private static final String TAG = "BieZhuang";
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + ASSET_HOST + "/index.html";
    private static final String BG = "#F2F6F4";
    private static final int REQ_SHIZUKU_PERMISSION = 4301;
    private static final long AUTO_REFRESH_MS = 2000L;

    // 只允许这两个包；其他地方一律不碰。
    private static final String[] PACKAGES = new String[]{
            "com.oplus.appdetail",
            "com.coloros.phonemanager"
    };

    private WebView webView;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger pendingOps = new AtomicInteger(0);

    private volatile boolean resumed = false;
    private volatile boolean stateReady = false;
    private volatile int installedMask = 0;
    private volatile int disabledMask = 0;
    private volatile String lastError = "";
    private volatile long lastRefreshAt = 0L;
    private volatile boolean permissionAsked = false;
    private volatile boolean toggling = false;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener =
            new Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    Log.i(TAG, "Shizuku binder received");
                    maybeAskPermission();
                }
            };

    private final Shizuku.OnBinderDeadListener binderDeadListener =
            new Shizuku.OnBinderDeadListener() {
                @Override
                public void onBinderDead() {
                    Log.i(TAG, "Shizuku binder dead");
                }
            };

    private final Shizuku.OnRequestPermissionResultListener permissionResultListener =
            new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (requestCode != REQ_SHIZUKU_PERMISSION) return;
                    Log.i(TAG, "Shizuku permission result: " + grantResult);
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        requestRefresh(true);
                    }
                }
            };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window win = getWindow();
        win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        win.setStatusBarColor(Color.parseColor(BG));
        win.setNavigationBarColor(Color.parseColor(BG));
        if (Build.VERSION.SDK_INT >= 23) {
            win.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            win.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor(BG));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);

        webView.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            @SuppressWarnings("deprecation")
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = insets.getSystemWindowInsetTop();
                int left = insets.getSystemWindowInsetLeft();
                int right = insets.getSystemWindowInsetRight();
                int bottom = insets.getSystemWindowInsetBottom();
                v.setPadding(left, top, right, bottom);
                return insets;
            }
        });

        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return intercept(request.getUrl());
            }

            @Override
            @SuppressWarnings("deprecation")
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                return intercept(Uri.parse(url));
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true;
            }
        });

        webView.addJavascriptInterface(new Bridge(), "NativeBridge");
        webView.loadUrl(START_URL);

        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
            Shizuku.addBinderDeadListener(binderDeadListener);
            Shizuku.addRequestPermissionResultListener(permissionResultListener);
        } catch (Throwable t) {
            Log.w(TAG, "register Shizuku listener failed", t);
        }
    }

    private WebResourceResponse intercept(Uri uri) {
        if (uri == null || !ASSET_HOST.equals(uri.getHost())) return null;
        String path = uri.getPath();
        if (path == null || path.length() == 0 || "/".equals(path)) path = "/index.html";
        String name = path.startsWith("/") ? path.substring(1) : path;
        try {
            InputStream is = getAssets().open(name);
            String mime = name.endsWith(".html") ? "text/html" : "application/octet-stream";
            return new WebResourceResponse(mime, "UTF-8", is);
        } catch (IOException e) {
            byte[] body = "not found".getBytes(StandardCharsets.UTF_8);
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    null, new ByteArrayInputStream(body));
        }
    }

    private String shellState() {
        try {
            if (!Shizuku.pingBinder()) return "offline";
            if (Shizuku.isPreV11()) return "offline";
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return "online";
            if (Shizuku.shouldShowRequestPermissionRationale()) return "denied";
            return "waiting";
        } catch (Throwable t) {
            return "offline";
        }
    }

    private void maybeAskPermission() {
        if (!resumed) return;
        String st = shellState();
        if ("online".equals(st)) {
            requestRefresh(false);
        } else if ("waiting".equals(st) && !permissionAsked) {
            permissionAsked = true;
            try {
                Shizuku.requestPermission(REQ_SHIZUKU_PERMISSION);
            } catch (Throwable t) {
                Log.w(TAG, "requestPermission failed", t);
            }
        }
    }

    private void submit(final Runnable r) {
        pendingOps.incrementAndGet();
        try {
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } finally {
                        pendingOps.decrementAndGet();
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            pendingOps.decrementAndGet();
            lastError = "正在退出";
        }
    }

    private void requestRefresh(boolean force) {
        if (!"online".equals(shellState())) return;
        long now = SystemClock.elapsedRealtime();
        if (!force) {
            if (pendingOps.get() > 0) return;
            if (lastRefreshAt != 0L && (now - lastRefreshAt) < AUTO_REFRESH_MS) return;
        }
        lastRefreshAt = now;
        submit(new Runnable() {
            @Override
            public void run() {
                doRefresh();
            }
        });
    }

    private void doRefresh() {
        try {
            ShellResult all = runShellCommand(new String[]{"sh", "-c", "pm list packages"}, 30000);
            ShellResult dis = runShellCommand(new String[]{"sh", "-c", "pm list packages -d"}, 30000);
            if (all.exit != 0 || dis.exit != 0) {
                String err = !all.error.isEmpty() ? all.error : dis.error;
                lastError = err.isEmpty() ? "查看状态失败" : err;
                return;
            }
            int im = 0;
            int dm = 0;
            for (int i = 0; i < PACKAGES.length; i++) {
                if (isListed(all.out, PACKAGES[i])) im |= (1 << i);
                if (isListed(dis.out, PACKAGES[i])) dm |= (1 << i);
            }
            installedMask = im;
            disabledMask = dm;
            stateReady = true;
            lastError = "";
        } catch (Throwable e) {
            lastError = messageOf(e);
        }
    }

    private static boolean isListed(String out, String pkg) {
        if (out == null) return false;
        String needle = "package:" + pkg;
        for (String line : out.split("\n")) {
            if (line.trim().equals(needle)) return true;
        }
        return false;
    }

    private void toggleByIndex(int idx) {
        if (idx < 0 || idx >= PACKAGES.length) return;
        if (toggling) return;
        if (!"online".equals(shellState())) {
            lastError = "Shell 不在线，无法操作";
            return;
        }
        final int index = idx;
        toggling = true;
        submit(new Runnable() {
            @Override
            public void run() {
                try {
                    doToggle(index);
                } finally {
                    toggling = false;
                    lastRefreshAt = SystemClock.elapsedRealtime();
                }
            }
        });
    }

    private void doToggle(int idx) {
        String pkg = PACKAGES[idx];
        try {
            ShellResult all = runShellCommand(new String[]{"sh", "-c", "pm list packages"}, 30000);
            ShellResult dis = runShellCommand(new String[]{"sh", "-c", "pm list packages -d"}, 30000);
            if (all.exit != 0 || dis.exit != 0) {
                lastError = "查看状态失败";
                return;
            }
            boolean installed = isListed(all.out, pkg);
            if (!installed) {
                lastError = "找不到 " + pkg;
                doRefresh();
                return;
            }
            boolean currentlyDisabled = isListed(dis.out, pkg);
            String cmd = currentlyDisabled
                    ? "pm enable --user 0 " + pkg
                    : "pm disable-user --user 0 " + pkg;
            Log.i(TAG, "toggle: " + cmd);
            ShellResult r = runShellCommand(new String[]{"sh", "-c", cmd}, 30000);
            String err = r.exit == 0 ? "" : (r.error.isEmpty() ? "操作失败" : r.error);
            doRefresh();
            if (stateReady) {
                boolean nowDisabled = (disabledMask & (1 << idx)) != 0;
                boolean applied = currentlyDisabled ? !nowDisabled : nowDisabled;
                lastError = applied ? "" : (err.isEmpty() ? "操作未生效" : err);
            } else if (!err.isEmpty()) {
                lastError = err;
            }
        } catch (Throwable e) {
            lastError = messageOf(e);
        }
    }

    private static final class ShellResult {
        final int exit;
        final String out;
        final String error;

        ShellResult(int exit, String out, String error) {
            this.exit = exit;
            this.out = out;
            this.error = error;
        }
    }

    private static void copyStream(final InputStream in, final ByteArrayOutputStream out) {
        byte[] buf = new byte[8192];
        int n;
        try {
            while ((n = in.read(buf)) != -1) {
                if (out.size() < 1024 * 1024) out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private static ShizukuRemoteProcess newShizukuProcess(String[] cmd) throws Exception {
        Method m = Shizuku.class.getDeclaredMethod("newProcess",
                String[].class, String[].class, String.class);
        m.setAccessible(true);
        try {
            return (ShizukuRemoteProcess) m.invoke(null, cmd, null, null);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new RuntimeException(cause);
        }
    }

    private ShellResult runShellCommand(String[] cmd, int timeoutMs) {
        ShizukuRemoteProcess p = null;
        try {
            p = newShizukuProcess(cmd);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            final InputStream in = p.getInputStream();
            final InputStream es = p.getErrorStream();
            Thread tOut = new Thread(new Runnable() {
                @Override public void run() { copyStream(in, out); }
            });
            Thread tErr = new Thread(new Runnable() {
                @Override public void run() { copyStream(es, err); }
            });
            tOut.start();
            tErr.start();
            boolean done = p.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS);
            int exit;
            if (!done) {
                try { p.destroy(); } catch (Throwable ignored) {}
                exit = -1;
            } else {
                exit = p.exitValue();
            }
            try { tOut.join(1500); tErr.join(1500); } catch (InterruptedException ignored) {}
            return new ShellResult(exit, out.toString("UTF-8"), err.toString("UTF-8").trim());
        } catch (Throwable e) {
            return new ShellResult(-1, "", messageOf(e));
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String messageOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.length() == 0) m = t.getClass().getSimpleName();
        return m.length() > 160 ? m.substring(0, 160) : m;
    }

    public class Bridge {
        @JavascriptInterface
        public String getState() {
            String sh = shellState();
            if (resumed && "online".equals(sh) && pendingOps.get() == 0) {
                requestRefresh(false);
            }
            try {
                JSONObject o = new JSONObject();
                o.put("shell", sh);
                o.put("busy", toggling);
                o.put("ready", stateReady);
                o.put("installed", installedMask);
                o.put("disabled", disabledMask);
                o.put("error", lastError == null ? "" : lastError);
                return o.toString();
            } catch (Throwable t) {
                return "{\"shell\":\"offline\",\"error\":\"state\"}";
            }
        }

        @JavascriptInterface
        public void toggle(int index) {
            toggleByIndex(index);
        }

        @JavascriptInterface
        public void requestRefreshNow() {
            requestRefresh(true);
        }

        @JavascriptInterface
        public void askPermission() {
            if (!resumed) return;
            if ("online".equals(shellState())) {
                requestRefresh(true);
                return;
            }
            permissionAsked = true;
            try {
                Shizuku.requestPermission(REQ_SHIZUKU_PERMISSION);
            } catch (Throwable t) {
                Log.w(TAG, "askPermission failed", t);
            }
        }

        @JavascriptInterface
        public void openPhoneManager() {
            try {
                Intent i = getPackageManager().getLaunchIntentForPackage("com.coloros.phonemanager");
                if (i == null) {
                    lastError = "找不到手机管家";
                    return;
                }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable t) {
                lastError = "打开手机管家失败：" + messageOf(t);
                Log.w(TAG, "open phone manager failed", t);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (webView != null) webView.onResume();
        maybeAskPermission();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener);
            Shizuku.removeBinderDeadListener(binderDeadListener);
            Shizuku.removeRequestPermissionResultListener(permissionResultListener);
        } catch (Throwable ignored) {}
        try { worker.shutdownNow(); } catch (Throwable ignored) {}
        if (webView != null) {
            try {
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        super.onDestroy();
    }
}
