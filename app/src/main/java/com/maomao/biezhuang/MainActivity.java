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
 * 这是应用里唯一的 Activity：用 WebView 加载 APK 自带的 assets/index.html 当界面，
 * 通过 addJavascriptInterface 暴露的 NativeBridge 接收页面调用；真正的系统操作交给
 * Shizuku（借 ADB / shell 身份）执行 pm disable-user 与 pm enable，再用
 * pm list packages / pm list packages -d 读回真实状态。不申请联网、存储、媒体权限，
 * 只接受上面两个固定包名（索引 0 / 1），其他包名一律不碰。
 * 界面脚本与这里通过 installedMask / disabledMask 两个位掩码（第 i 位对应第 i 个包）交换状态。
 * 改包名、状态值或 Bridge 方法名时必须同步改 assets/index.html；构建方式见 build.ps1。
 */
public class MainActivity extends Activity {

    private static final String TAG = "BieZhuang";
    // 本地界面用的虚拟域名：地址栏里不会真的联网，所有请求都由 intercept() 从 assets 读取。
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + ASSET_HOST + "/index.html";
    // 与 index.html 的 --bg、colors.xml 的 app_bg 一致，避免启动时闪白或闪灰。
    private static final String BG = "#F2F6F4";
    // 向 Shizuku 申请权限时的请求码，回调里只认这个值。
    private static final int REQ_SHIZUKU_PERMISSION = 4301;
    // 自动刷新状态的最小间隔（毫秒）。界面每 300ms 读一次状态快照，但真正起 shell 读系统状态的刷新最多每 2 秒一次。
    private static final long AUTO_REFRESH_MS = 2000L;

    // 只允许这两个包；其他地方一律不碰。
    // 数组下标就是界面传过来的 index，位掩码里的第 i 位（1 << i）也对应这里第 i 个元素，顺序不能改。
    private static final String[] PACKAGES = new String[]{
            "com.oplus.appdetail",
            "com.coloros.phonemanager"
    };

    private WebView webView;
    // 所有 Shizuku 子进程调用都排在这条单线程队列里执行，保证同一时刻只有一个 shell 操作。
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    // 已提交但还没跑完的任务数；大于 0 时不再叠加新的自动刷新。
    private final AtomicInteger pendingOps = new AtomicInteger(0);

    // resumed: Activity 是否在前台；stateReady: 是否成功读到过一次状态。
    // installedMask / disabledMask: 第 i 位为 1 表示 PACKAGES[i] 已安装 / 已停用（位掩码，用整数的二进制位当开关）。
    // lastError: 最近一次给界面显示的错误文本。
    // lastRefreshAt: 上次发起刷新的时刻，取自 SystemClock.elapsedRealtime（开机后的毫秒数，包含休眠时间）。
    // permissionAsked: 本次进程内是否已经弹过授权请求，防止重复弹窗；toggling: 是否正在切换，用于挡住连点。
    private volatile boolean resumed = false;
    private volatile boolean stateReady = false;
    private volatile int installedMask = 0;
    private volatile int disabledMask = 0;
    private volatile String lastError = "";
    private volatile long lastRefreshAt = 0L;
    private volatile boolean permissionAsked = false;
    private volatile boolean toggling = false;

    // Shizuku 服务连上（binder 收到）时回调：补问一次权限或刷新状态。
    private final Shizuku.OnBinderReceivedListener binderReceivedListener =
            new Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    Log.i(TAG, "Shizuku binder received");
                    maybeAskPermission();
                }
            };

    // Shizuku 服务断开（binder 死亡）时回调：只记日志，界面靠下一次轮询把状态显示成离线。
    private final Shizuku.OnBinderDeadListener binderDeadListener =
            new Shizuku.OnBinderDeadListener() {
                @Override
                public void onBinderDead() {
                    Log.i(TAG, "Shizuku binder dead");
                }
            };

    // Shizuku 授权弹窗返回结果：只处理自己发出的请求码；授权成功后立刻强制刷新一次状态。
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

    /**
     * Activity 入口：设置状态栏/导航栏颜色，创建 WebView，注册 JS 桥与 Shizuku 监听。
     * 没有布局文件，界面内容全部来自 assets/index.html；页面由 loadUrl(START_URL) 触发加载。
     * 参数 savedInstanceState：系统重建 Activity 时传入的旧状态，这里没有需要恢复的界面状态。
     * 副作用：创建并持有 WebView、工作线程和 Shizuku 静态监听器，对应清理在 onDestroy()。
     */
    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window win = getWindow();
        win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        win.setStatusBarColor(Color.parseColor(BG));
        win.setNavigationBarColor(Color.parseColor(BG));
        // API 23 起可以单独把状态栏图标改成深色；背景是浅色，不设的话图标会看不清。
        if (Build.VERSION.SDK_INT >= 23) {
            win.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        // API 26 起导航栏也能用深色图标，这里把两个标志一起设置。
        if (Build.VERSION.SDK_INT >= 26) {
            win.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor(BG));
        // 界面是一屏固定布局，不需要滚动条和边缘回弹。
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);

        // 把系统栏（状态栏、导航栏、刘海/挖孔区域）占用的边距让出来，页面内容不要被挡住。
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
        // 界面完全由本地 JS 驱动，必须开启；页面只来自 assets，不会加载外部网站。
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        // 关掉双指缩放和系统字号缩放，保持界面按设计尺寸排版。
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(false);
        s.setTextZoom(100);
        // 页面和资源都在 APK 的 assets 里，禁用缓存，升级后不会继续用旧界面。
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        // 不允许 HTTPS 页面混入 HTTP 资源，防止以后误引入外部明文内容。
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            // 所有页面资源请求都先经过这里；只有虚拟域名的地址会从 assets 读，其他地址返回 null 交给默认处理。
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return intercept(request.getUrl());
            }

            @Override
            @SuppressWarnings("deprecation")
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                return intercept(Uri.parse(url));
            }

            // 返回 true 表示 WebView 自己不要跳转：页面里的外链、重定向全部拦住，避免跳出本地界面。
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

        // 把 Bridge 实例以 window.NativeBridge 的名字注入页面；页面脚本靠它读取状态和发起切换。
        webView.addJavascriptInterface(new Bridge(), "NativeBridge");
        webView.loadUrl(START_URL);

        // 登记三个 Shizuku 回调；个别机型或 Shizuku 版本上类初始化会抛错，这里吞掉并记日志，状态仍会显示离线。
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
            Shizuku.addBinderDeadListener(binderDeadListener);
            Shizuku.addRequestPermissionResultListener(permissionResultListener);
        } catch (Throwable t) {
            Log.w(TAG, "register Shizuku listener failed", t);
        }
    }

    /**
     * 把虚拟域名的资源请求映射到 APK 的 assets 目录。
     * 参数 uri：WebView 请求的地址；host 不是 ASSET_HOST 时返回 null，交给 WebView 默认处理（应用没有联网权限）。
     * 返回：按 UTF-8 读取的资源响应；找不到文件时返回 404 的纯文本响应。目前只区分 .html 与其他文件两种 MIME。
     * 副作用：打开 assets 里的文件流，由 WebView 读取并关闭。
     */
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

    /**
     * 读取 Shizuku 当前状态，供界面显示和操作前判断。
     * 返回："offline"（binder 不在、版本过旧或调用异常）、"online"（已授权，可执行 shell）、
     * "denied"（被拒绝过，系统要求再次申请前先解释原因）、"waiting"（可以直接申请授权）。
     * 只查询，不弹窗、不主动启动 Shizuku 服务。
     */
    private String shellState() {
        try {
            if (!Shizuku.pingBinder()) return "offline";
            // Shizuku 服务版本低于 v11 时按离线处理：旧版的权限模型不同，后面的权限检查与申请流程不适用。
            if (Shizuku.isPreV11()) return "offline";
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return "online";
            // 系统认为需要向用户解释原因，说明已经拒绝过，界面应引导去 Shizuku 里手动授权。
            if (Shizuku.shouldShowRequestPermissionRationale()) return "denied";
            return "waiting";
        } catch (Throwable t) {
            return "offline";
        }
    }

    /**
     * 在 Activity 位于前台时检查 Shizuku：已授权就刷新状态；处于 waiting 且本次进程还没问过，
     * 就弹一次授权请求。denied 状态不重复弹窗，避免每次回到前台都打扰用户。
     * 只由 onResume() 和 binder 到达回调调用，没有返回值。
     */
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

    /**
     * 把一次原生操作排进单线程队列。
     * 参数 r：要执行的任务，内部会自己处理异常并更新 lastError。
     * 副作用：pendingOps 先加 1，任务结束时（包括抛异常）再减 1；队列已关闭（Activity 正在退出）时
     * 回滚计数并记录错误文本，不抛异常。调用方不等待结果，界面通过后续轮询看到状态变化。
     */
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

    /**
     * 请求刷新两个包的状态。非在线状态直接返回；force=false 时如果还有任务在跑，
     * 或者距离上次刷新不足 AUTO_REFRESH_MS，就跳过这一次（界面 300ms 的轮询主要靠这个节流）。
     * 参数 force：手动刷新、授权成功后传 true，可绕过间隔限制。
     * 副作用：更新时间戳并向 worker 提交 doRefresh()。
     */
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

    /**
     * 真正执行刷新的任务（在 worker 线程里）：分别跑 pm list packages 和 pm list packages -d，
     * 用位掩码记录每个包是否安装、是否停用；任一命令失败时保留旧掩码并写入 lastError。
     * 副作用：修改 installedMask、disabledMask、stateReady、lastError。
     */
    private void doRefresh() {
        try {
            // 不带 -d 列出全部已安装包；带 -d 只列出当前用户下被停用的包。每条命令最多等 30 秒，超时按失败处理。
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
                // 第 i 个包的结果写进掩码的第 i 位，界面再按位还原。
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

    /**
     * 判断命令输出里是否有 "package:包名" 这一整行。
     * 参数 out：pm 命令的标准输出；pkg：完整包名。返回是否出现。
     * 比较前先去掉行首尾空白，并且整行相等，避免前缀相同的包名被误认。
     */
    private static boolean isListed(String out, String pkg) {
        if (out == null) return false;
        String needle = "package:" + pkg;
        for (String line : out.split("\n")) {
            if (line.trim().equals(needle)) return true;
        }
        return false;
    }

    /**
     * 界面点卡片后进入这里：检查参数与前置条件，再把切换任务提交到 worker。
     * 参数 idx：PACKAGES 的下标（0 或 1），越界直接忽略。
     * 约束：toggling 为 true 时忽略新请求，防止连点把同一个包停用又启用；完成后清掉 toggling，
     * 并把 lastRefreshAt 设为当前时间，避免紧接着的轮询立刻再发起一次刷新。
     */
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

    /**
     * 切换一个包：先重新读取系统状态（不依赖界面缓存），已停用就 pm enable，否则 pm disable-user；
     * 执行后再刷新一遍，用重新读到的掩码判断命令是否真的生效。
     * 参数 idx：PACKAGES 的下标，调用前已检查范围。
     * 副作用：执行 shell 命令，更新 installedMask、disabledMask、stateReady、lastError。
     * 这两个命令只改变组件在 --user 0（机主本人）下的启用状态：不卸载、不删数据，也不需要 root。
     */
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
            // 停用中的用 pm enable 恢复；启用中的用 pm disable-user 停用。包名只来自上面的常量数组，不拼接外部输入。
            String cmd = currentlyDisabled
                    ? "pm enable --user 0 " + pkg
                    : "pm disable-user --user 0 " + pkg;
            Log.i(TAG, "toggle: " + cmd);
            ShellResult r = runShellCommand(new String[]{"sh", "-c", cmd}, 30000);
            String err = r.exit == 0 ? "" : (r.error.isEmpty() ? "操作失败" : r.error);
            doRefresh();
            if (stateReady) {
                // 以刷新后的掩码为准：原来停用的现在应为启用，原来启用的现在应为停用；不动就说明命令没生效。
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

    /** 一次 shell 命令的结果：exit 退出码（-1 表示超时或异常），out 标准输出，error 标准错误或异常文本。 */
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

    /**
     * 把子进程的输入流复制到内存缓冲区。缓冲区最多收集约 1MB，超出后不再追加，但会继续把流读完，
     * 防止子进程写管道时因为没人读而卡住。
     * 参数 in：待读取的流；out：收集输出的缓冲区。读完或出错都会关闭 in，异常不再向外抛。
     */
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

    /**
     * 通过反射调用 Shizuku 的 newProcess(String[] cmd, String[] env, String cwd) 启动由 Shizuku 托管的子进程。
     * 这个方法在 Shizuku API 里不是公开接口，所以走反射；升级 libs/ 里的 Shizuku jar 后要确认方法签名仍然存在。
     * 返回 ShizukuRemoteProcess。目标方法抛出的异常原样抛出，其他反射包装异常转成 RuntimeException。
     */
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

    /**
     * 执行一条 shell 命令并收集结果，带超时保护。
     * 参数 cmd：命令数组（这里都写成 {"sh", "-c", 脚本}）；timeoutMs：最长等待毫秒数。
     * 返回：退出码、标准输出、去掉首尾空白的错误文本；超时或异常时 exit=-1，error 写原因或异常消息。
     * 副作用：启动子进程和两个读流线程；无论成功与否，finally 里都会 destroy 子进程。
     * 超时后先 destroy，再最多各等两个读线程 1.5 秒，避免输出管道没关导致工作线程一直阻塞。
     */
    private ShellResult runShellCommand(String[] cmd, int timeoutMs) {
        ShizukuRemoteProcess p = null;
        try {
            p = newShizukuProcess(cmd);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            final InputStream in = p.getInputStream();
            final InputStream es = p.getErrorStream();
            // stdout 和 stderr 必须各开一个线程同时读，否则任一管道写满都会卡住子进程。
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

    /**
     * 把异常转成适合显示给界面的短文本：没有消息时用简单类名，最长截到 160 个字符。
     * 参数 t：任意 Throwable，可以为 null（返回「未知错误」）。返回非空字符串。
     */
    private static String messageOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.length() == 0) m = t.getClass().getSimpleName();
        return m.length() > 160 ? m.substring(0, 160) : m;
    }

    /**
     * 暴露给 index.html 的 JS 接口（window.NativeBridge）。
     * 方法都在 WebView 的 JS 线程里被调用，不能在这里做耗时操作；真正的 shell 工作交给 worker。
     * 只有带 @JavascriptInterface 注解的 public 方法能被页面调用。改方法名或返回字段要同步改 index.html。
     */
    public class Bridge {
        /**
         * 给界面读取当前快照。返回 JSON 字符串，字段：shell（Shizuku 状态）、busy（是否正在切换）、
         * ready（是否读到过状态）、installed 与 disabled（位掩码）、error（最近错误文本）。
         * 副作用：前台、在线且队列空闲时会顺带请求一次非强制刷新。
         * JSON 生成失败时返回固定的离线 JSON，不让异常穿过 JS 桥。
         */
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

        /** 页面卡片点击后调用；index 只允许 0 或 1，越界在 toggleByIndex() 里被忽略，返回值无。 */
        @JavascriptInterface
        public void toggle(int index) {
            toggleByIndex(index);
        }

        /** 页面发现状态还没就绪时调用，强制刷新一次（不受 2 秒间隔限制）。 */
        @JavascriptInterface
        public void requestRefreshNow() {
            requestRefresh(true);
        }

        /**
         * 页面在 shell 为 waiting 或 denied 时调用：已在线就强制刷新，否则主动向 Shizuku 申请一次权限。
         * 不在前台时直接返回，避免后台弹出授权框；申请失败只记日志。
         */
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

        /**
         * 打开手机管家首页，给界面底部的「手机管家图标没了」恢复提示用。
         * 找不到启动入口或启动失败时只写 lastError 并记日志，不向页面抛异常。
         */
        @JavascriptInterface
        public void openPhoneManager() {
            try {
                Intent i = getPackageManager().getLaunchIntentForPackage("com.coloros.phonemanager");
                if (i == null) {
                    lastError = "找不到手机管家";
                    return;
                }
                // 加 NEW_TASK 标志，让手机管家在独立的任务栈里打开，不依赖当前 Activity 的返回栈。
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable t) {
                lastError = "打开手机管家失败：" + messageOf(t);
                Log.w(TAG, "open phone manager failed", t);
            }
        }
    }

    /**
     * 回到前台：置 resumed 标志、恢复 WebView，并补问权限或刷新状态。
     * 后台期间不弹授权框、不做自动刷新。
     */
    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (webView != null) webView.onResume();
        maybeAskPermission();
    }

    /**
     * 离开前台：清掉 resumed 标志并暂停 WebView。
     * maybeAskPermission() 和 getState() 里的自动刷新会随之停止。
     */
    @Override
    protected void onPause() {
        resumed = false;
        if (webView != null) webView.onPause();
        super.onPause();
    }

    /**
     * 销毁 Activity：注销三个 Shizuku 监听、停掉工作线程、把 WebView 导航到空白页后销毁。
     * Shizuku 的监听器是静态的，不注销会一直持有 Activity 引用造成内存泄漏；
     * shutdownNow 会中断排队中的任务，submit() 此时会进入「正在退出」分支。
     */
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
