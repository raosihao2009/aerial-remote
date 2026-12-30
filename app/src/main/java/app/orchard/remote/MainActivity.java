package app.orchard.remote;

import android.animation.ArgbEvaluator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.os.Vibrator;
import android.os.VibrationEffect;
import android.provider.MediaStore;
import android.provider.DocumentsContract;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Button;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    /** B 站手机客户端的包名。 */
    private static final String BILI = "tv.danmaku.bili";
    /** 状态栏底色: 平时与设备栏同款近白; 压暗取与设备栏遮罩结果对齐的中性灰。 */
    private static final int BAR_LIGHT = 0xFFF9F9F9;
    /** 压暗后状态栏纯色: 近白底叠黑 32% 后的结果灰, 与设备栏遮罩后同一色值。 */
    private static final int BAR_DARK = 0xFFA8A8A8;

    private FrameLayout root;
    private WebView contentWv;
    private WebView tabsWv;
    private WebView sheetWv;
    /** 盖在顶部设备栏上的压暗遮罩, 与网页遮罩同色; 弹窗打开时显示。 */
    private View dimMask;
    /** 电视 H5 当前是否有弹窗打开; 打开期间设备栏与顶部遮罩点击一律转为关闭弹窗, 不切换设备。 */
    private boolean h5SheetOpen = false;
    /** 状态栏底色插值动画。 */
    private ValueAnimator barColorAnim;
    /** 上一次原生长按触感的时间戳, 用于防抖, 避免同一长按窗口内连发反馈。 */
    private long lastHapticAt = 0L;
    /** 系统振动器: 直驱马达, 不走视图触感反馈(后者受系统触感开关/ROM 策略影响, 可能不触发)。 */
    private Vibrator vibrator;
    /** 状态栏/弹窗开合时序打点的环形缓冲, 供桥回传给诊断面板排查滞后根因。 */
    private final List<String> barTrace = new ArrayList<>();

    // —— 手机端直播: 壳只做无 CORS 限制的取流解析, 解码/显示全部放回网页内嵌 video + hls.js ——
    /** 后台解析取流(短链跳转 / playinfo)专用单线程, 不阻塞主线程。 */
    private final ExecutorService liveExecutor = Executors.newSingleThreadExecutor();
    /** 音频焦点管理器: 前台持有 MUSIC 焦点, 降低被其他音视频挤停的概率; 焦点回调不主动停 WebView, 由网页侧兜底恢复。 */
    private AudioManager audioManager;
    private AudioManager.OnAudioFocusChangeListener focusListener;
    /** 当前正在解析的源 id; 解析回包时比对, 丢弃切源期间的过期结果。 */
    private String pendingLiveId = "";
    /** 待确认下载的附件信息: 经应用内 H5 弹窗确认后再落盘, 取消则丢弃。 */
    private String pendingTarget, pendingName, pendingMime;
    /** 原生兜底确认框引用: 下载中置灰按钮, 结束后 dismiss; H5 链路为空。 */
    private AlertDialog nativeDlDialog;

    /** 记一条时序打点: 进内存缓冲(截断 60 条)并同时写 logcat。 */
    private void trace(String tag, String msg) {
        String line = SystemClock.uptimeMillis() + " [" + tag + "] " + msg;
        barTrace.add(line);
        if (barTrace.size() > 60) barTrace.remove(0);
        android.util.Log.i("AerialBar", line);
    }
    private SharedPreferences sp;
    private ValueCallback<Uri[]> fileCb;
    private String sheetMode = "add";
    private static final int FILE_REQ = 200;
    private static final int DIR_REQ = 201;
    /** 自定义下载目录: SAF 树 Uri + 展示名, 持久化到 SharedPreferences; 为空表示用系统下载目录。 */
    private Uri pendingDirUri;
    private String pendingDirLabel = "";
    private static final String PREF_DIR_URI = "dl_dir_uri";
    private static final String PREF_DIR_LABEL = "dl_dir_label";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 遥控器壳固定竖屏: 不跟随重力旋转, 系统才不会在界面上亮出自带的横竖屏切换悬浮球。
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        sp = getSharedPreferences("devices", MODE_PRIVATE);
        String savedDir = sp.getString(PREF_DIR_URI, "");
        if (!savedDir.isEmpty()) {
            try { pendingDirUri = Uri.parse(savedDir); pendingDirLabel = sp.getString(PREF_DIR_LABEL, ""); } catch (Exception e) { pendingDirUri = null; }
        }
        root = new FrameLayout(this);

        contentWv = new WebView(this) {
            // 触感由前端长按桥直驱 Vibrator 统一提供, 屏蔽 WebView 内部长按叠加的系统触感, 避免一次长按响两声。
            @Override
            public boolean performHapticFeedback(int feedbackType, int flags) {
                trace("HAPTIC-SYS", "type=" + feedbackType + " flags=" + flags);
                return false;
            }
        };
        contentWv.getSettings().setJavaScriptEnabled(true);
        contentWv.getSettings().setDomStorageEnabled(true);
        contentWv.getSettings().setDatabaseEnabled(true);
        contentWv.getSettings().setMediaPlaybackRequiresUserGesture(false);
        contentWv.setBackgroundColor(Color.WHITE);
        // 滑到底/顶再拖时, Android 12 会给 WebView 做一段拉伸回弹(overscroll stretch),
        // 整页跟着被拉长, 看着像页面坏了。这颗开关直接把那段效果关掉, 到边就停。
        contentWv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        // 网页 CSS 藏不住系统 WebView 的视口原生滚动条: 元素级滚轴听 CSS, 整页视口这条由原生 View 画,
        // 只能在原生侧把纵向/横向滚动条开关关掉, 页面右侧那条长条才会消失。
        contentWv.setVerticalScrollBarEnabled(false);
        contentWv.setHorizontalScrollBarEnabled(false);
        contentWv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                if (url == null || url.isEmpty()) return true;
                if (url.startsWith("file:///android_asset")) return false;
                // 这一页只管「这台电视」: 同一台电视的主机地址继续在页里走, 别的一律交给系统。
                // 以前把什么地址都塞回同一个 WebView, 于是 B 站的登录链接、bilibili:// 之类的
                // 自定义 scheme 都被当成设备地址, 一路掉到 error.html 的 -10(地址格式不对)。
                if (isSameDevice(url)) { v.loadUrl(url); return true; }
                return openExternally(url);
            }
            @Override
            public void onReceivedError(WebView v, android.webkit.WebResourceRequest req, android.webkit.WebResourceError err) {
                if (req != null && req.isForMainFrame()) {
                    int code = -1;
                    try { code = err.getErrorCode(); } catch (Exception e) { }
                    showError(code);
                }
            }
            @Override
            public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
                if (android.os.Build.VERSION.SDK_INT < 23) showError(code);
            }
            @Override
            public void onReceivedSslError(WebView v, android.webkit.SslErrorHandler handler, android.net.http.SslError e) {
                handler.proceed();
            }
        });
        contentWv.setWebChromeClient(new WebChromeClient() {
            // 页面里 window.open 出来的新窗口也交给系统, 不在这里再开一个 WebView。
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, android.os.Message msg) {
                String hit = null;
                try {
                    WebView.HitTestResult r = view.getHitTestResult();
                    if (r != null) hit = r.getExtra();
                } catch (Exception e) { }
                if (hit != null && !hit.isEmpty()) { openExternally(hit); return true; }
                final WebView tmp = new WebView(MainActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, String u) {
                        openExternally(u);
                        tmp.destroy();
                        return true;
                    }
                });
                WebView.WebViewTransport t = (WebView.WebViewTransport) msg.obj;
                t.setWebView(tmp);
                msg.sendToTarget();
                return true;
            }
            @Override
            public void onPermissionRequest(PermissionRequest req) {
                req.grant(req.getResources());
            }
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                cb.invoke(origin, true, false);
            }
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                fileCb = cb;
                try {
                    startActivityForResult(params.createIntent(), FILE_REQ);
                    return true;
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
            }
        });
        // 诊断/日志/备份附件: 先弹确认框, 确认后在应用进程内下载落公共下载目录, 不再跳浏览器;
        // 系统 DownloadManager 在本机 LAN 明文链路会卡住, 故不使用。
        contentWv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String disposition, String mime, long length) {
                downloadInApp(url, disposition, mime);
            }
        });
        contentWv.addJavascriptInterface(new ErrorBridge(), "Android");
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        clp.topMargin = dp(50);
        root.addView(contentWv, clp);

        tabsWv = new WebView(this);
        tabsWv.getSettings().setJavaScriptEnabled(true);
        tabsWv.setBackgroundColor(Color.TRANSPARENT);
        tabsWv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        tabsWv.setVerticalScrollBarEnabled(false);
        tabsWv.setHorizontalScrollBarEnabled(false);
        tabsWv.setWebViewClient(new WebViewClient());
        tabsWv.addJavascriptInterface(new TabsBridge(), "Android");
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        root.addView(tabsWv, tlp);
        tabsWv.loadUrl("file:///android_asset/tabs.html");

        // 浅色外壳: 状态栏默认与设备栏同款近白底、深图标; 设备栏压暗遮罩先隐藏, 弹窗开合由 setBarDim 控制。
        getWindow().setStatusBarColor(BAR_LIGHT);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        dimMask = new View(this);
        dimMask.setBackgroundColor(0x52000000); // 黑 32%, 与网页 .scrim 同色
        // 遮罩本身要消费触摸: 弹窗打开时点顶部设备栏/状态栏区域不穿透到下方标签, 而是关闭 H5 弹窗。
        dimMask.setClickable(true);
        dimMask.setFocusable(true);
        dimMask.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // 设备弹窗(SHEET)在上则先关它; 否则回退到电视 H5 弹窗关闭。
                if (sheetWv != null && sheetWv.getParent() != null) hideSheet();
                else closeH5Sheet();
            }
        });
        FrameLayout.LayoutParams mmp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        dimMask.setVisibility(View.GONE);
        root.addView(dimMask, mmp);

        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        setContentView(root);
    }

    /** 是不是这台电视自己的地址: 同主机就算(电视同时开着 8790 明文和 8791 自签证书两个口)。 */
    private boolean isSameDevice(String url) {
        Uri u = Uri.parse(url);
        String scheme = u.getScheme();
        if (scheme == null) return false;
        if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
        String host = u.getHost();
        String curHost = Uri.parse(currentUrl()).getHost();
        return host != null && curHost != null && host.equalsIgnoreCase(curHost);
    }

    /**
     * 把页面里点出来的外部地址交给系统: http/https 由用户挑浏览器或 App 打开, 其他 scheme
     * (bilibili://、intent://、market:// 之类) 直接丢给系统去解析。打不开就提示, 不能把整页
     * 顶成 error.html。
     */
    private boolean openExternally(String url) {
        if (url == null || url.isEmpty()) return true;
        Uri u = Uri.parse(url);
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        // B 站那条登录链接: 手机里装着 B 站 App 就直接点名交给它, 没装才走浏览器。
        // 以前一律弹选择器让用户自己挑, 装着 B 站也要多点一下。
        if (("http".equals(scheme) || "https".equals(scheme)) && isBiliHost(u.getHost()) && hasPackage(BILI)) {
            Intent direct = new Intent(Intent.ACTION_VIEW, u).setPackage(BILI);
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { startActivity(direct); return true; } catch (Exception ignored) {
                // B 站不收这条链接(版本差异): 下面照常交给系统, 不在这里顶成提示。
            }
        }
        try {
            Intent intent;
            if ("intent".equals(scheme)) {
                intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                if (intent.getPackage() != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { startActivity(intent); return true; } catch (Exception ignored) { }
                }
                // 点名的包没装: 按 intent:// 自己给的退路走。
                String fallback = intent.getStringExtra("browser_fallback_url");
                if (fallback != null && !fallback.isEmpty()) return openExternally(fallback);
            } else {
                intent = new Intent(Intent.ACTION_VIEW, u);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            // 默认浏览器(或唯一能处理的应用)直接开, 系统要用户挑的时候它自己会弹。
            try { startActivity(intent); }
            catch (Exception e) { startActivity(Intent.createChooser(intent, "选择打开方式").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        } catch (Exception e) {
            Toast.makeText(this, "没有能打开这个地址的应用", Toast.LENGTH_SHORT).show();
        }
        return true;
    }

    /** 手机里装没装这个包: 不查它能不能处理意图, 只按包名判断。 */
    private boolean hasPackage(String pkg) {
        try {
            getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** B 站的域名(含 b23 短链): 只有这些地址才优先交给 B 站 App。 */
    private boolean isBiliHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase();
        return h.equals("bilibili.com") || h.endsWith(".bilibili.com")
                || h.equals("b23.tv") || h.endsWith(".b23.tv")
                || h.equals("bili2233.cn") || h.endsWith(".bili2233.cn");
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /**
     * 弹窗开合时压暗/还原原生系统状态栏与顶部设备栏。电视 H5 经 Android.dim 桥通知:
     * 弹窗打开 → 状态栏底色插值到压暗灰、设备栏遮罩随网页灰罩一同淡入; 末层关闭 → 淡出后回白底。
     * 状态栏压暗灰取设备栏遮罩后的结果色, 两处压暗后是同一种灰; 时长对齐网页 .scrim (开 300ms/关 200ms)。
     */
    private void setBarDim(boolean on) { setBarDim(on, true); }

    /**
     * 弹窗开合时压暗/还原原生系统状态栏底色, 并按需压暗顶部设备栏遮罩。电视 H5 经 Android.dim 桥通知:
     * 弹窗打开 → 状态栏底色插值到压暗灰、设备栏遮罩随网页灰罩一同淡入; 末层关闭 → 淡出后回白底。
     * 状态栏压暗灰取设备栏遮罩后的结果色, 两处压暗后是同一种灰; 时长对齐网页 .scrim (开 300ms/关 200ms)。
     *
     * @param withMask 电视 H5 弹窗的网页灰罩只压内容页、盖不到设备栏, 需原生 mask 补压设备栏, 传 true;
     *                 原生设备编辑弹窗(sheet.html)自带全屏 scrim 已压暗设备栏, 不再叠原生 mask,
     *                 否则设备栏被 scrim + mask 双层压暗过度, 传 false。
     */
    private void setBarDim(boolean on, boolean withMask) {
        final long t0 = SystemClock.uptimeMillis();
        // 等待窗→确认窗是复用同一张弹窗的同窗切换, H5 会再通知一次 dim(true)。若已处于压暗态,
        // 这里再走一遍会把 dimMask 的 alpha 重置 0 重新 300ms 淡入、状态栏色动画从头跑, 顶部设备栏肉眼闪白一下。
        // 已压暗就直接保持当前 mask/状态栏状态, 不重复动画; 关闭(on=false)路径不受影响。
        if (on && h5SheetOpen) { return; }
        h5SheetOpen = on;
        if (barColorAnim != null) barColorAnim.cancel();
        int from = getWindow().getStatusBarColor();
        int to = on ? BAR_DARK : BAR_LIGHT;
        trace("BAR", "enter on=" + on + " mask=" + withMask + " from=#" + Integer.toHexString(from)
                + " to=#" + Integer.toHexString(to) + " dur=" + (on ? 300 : 200) + "ms");
        barColorAnim = ValueAnimator.ofObject(new ArgbEvaluator(), from, to);
        barColorAnim.setDuration(on ? 300 : 200);
        final boolean[] firstFrame = {true};
        barColorAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                getWindow().setStatusBarColor((Integer) a.getAnimatedValue());
                if (firstFrame[0]) {
                    firstFrame[0] = false;
                    trace("BAR", "first frame +" + (SystemClock.uptimeMillis() - t0) + "ms");
                }
            }
        });
        barColorAnim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                trace("BAR", "anim end +" + (SystemClock.uptimeMillis() - t0) + "ms");
            }
        });
        barColorAnim.start();
        root.post(new Runnable() {
            @Override public void run() {
                trace("BAR", "next frame posted +" + (SystemClock.uptimeMillis() - t0) + "ms");
            }
        });

        if (!withMask || dimMask == null) return;
        dimMask.animate().cancel();
        if (on) {
            dimMask.setVisibility(View.VISIBLE);
            dimMask.setAlpha(0f);
            dimMask.animate().alpha(1f).setDuration(300).start();
        } else {
            dimMask.animate().alpha(0f).setDuration(200).withEndAction(new Runnable() {
                @Override public void run() { dimMask.setVisibility(View.GONE); }
            }).start();
        }
    }

    /** 通知电视 H5 关闭最上层弹窗(回退一层); 由顶部遮罩或被拦截的设备栏点击触发。 */
    private void closeH5Sheet() {
        if (!h5SheetOpen) return;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                contentWv.evaluateJavascript("(window.__aerialBack && window.__aerialBack('mask'))", null);
            }
        });
    }

    /**
     * 附件链接交给系统浏览器下载。WebView 自己信任 TV 的自签证书, 但系统浏览器打开 8791 的
     * HTTPS 会弹证书警告, 所以把 8791 改走同一台 TV 的 8790 明文 HTTP, 令牌路径原样保留。
     */
    private void openInBrowser(String url) {
        Uri u = Uri.parse(url);
        int port = u.getPort();
        if ("https".equals(u.getScheme()) && port == 8791) port = 8790;
        String host = u.getHost();
        if (host == null) return;
        String target = u.buildUpon()
                .scheme("http")
                .encodedAuthority(host + (port == -1 ? "" : ":" + port))
                .build().toString();
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // 弹应用选择器, 让用户挑用哪个浏览器下载, 而不是直接丢给默认浏览器。
        Intent chooser = Intent.createChooser(intent, "选择浏览器");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(chooser);
            Toast.makeText(this, "选择浏览器后开始下载", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show();
        }
    }

    /** Content-Disposition 里的 filename 提取(可带引号也可不带)。 */
    private static final Pattern DISP_FILENAME = Pattern.compile("filename=\"?([^\"]+?)\"?\\s*(;|$)");

    /**
     * 壳内下载入口: 诊断/日志/备份附件先弹确认框, 确认后在应用进程内用 HttpURLConnection 拉取,
     * 写入公共下载目录。系统 DownloadManager 在本机对 LAN 明文链路会卡住不动, 故不再使用。
     * 归一到明文 8790 端口绕开电视端自签 HTTPS; 拉取/落盘失败打点并 Toast 原因。
     */
    private void downloadInApp(String url, String disposition, String mime) {
        final long t0 = SystemClock.uptimeMillis();
        trace("DL", "enter uptime=" + t0 + " " + url);
        final String target;
        try {
            Uri u = Uri.parse(url);
            int port = u.getPort();
            if ("https".equals(u.getScheme()) && port == 8791) port = 8790;
            String host = u.getHost();
            if (host == null) { openInBrowser(url); return; }
            target = u.buildUpon()
                    .scheme("http")
                    .encodedAuthority(host + (port == -1 ? "" : ":" + port))
                    .build().toString();
        } catch (Exception e) {
            openInBrowser(url);
            return;
        }
        final String name = fileNameFrom(disposition, target, mime);
        pendingTarget = target; pendingName = name; pendingMime = mime;
        runOnUiThread(() -> {
            trace("DL", "ui-thread +" + (SystemClock.uptimeMillis() - t0) + "ms");
            // 优先唤起应用内 H5 弹窗确认; 页面钩子尚未注入时兜底原生确认框。
            String js = "(function(){ if(window.__aerialConfirmDownload){"
                    + "window.__aerialConfirmDownload(" + jsLiteral(name) + "); return true; } return false; })()";
            contentWv.evaluateJavascript(js, v -> {
                trace("DL", "hook +" + (SystemClock.uptimeMillis() - t0) + "ms v=" + v);
                if (v == null || !"true".equals(v)) showNativeDownloadConfirm();
            });
        });
    }

    /** 原生兜底确认框: 仅在 H5 弹窗钩子不可用时出现。确认后不关框, 按钮置灰显示下载中, 结束后 dismiss。 */
    private void showNativeDownloadConfirm() {
        if (pendingTarget == null) return;
        final String target = pendingTarget, name = pendingName, type = pendingMime;
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle("下载文件");
        b.setMessage("将保存到下载目录：\n" + name);
        // listener 传 null 接管点击: 避免点一下自动 dismiss, 下载期间保持框在。
        b.setPositiveButton("下载", null);
        b.setNegativeButton("取消", null);
        nativeDlDialog = b.create();
        nativeDlDialog.show();
        final Button pos = nativeDlDialog.getButton(DialogInterface.BUTTON_POSITIVE);
        final Button neg = nativeDlDialog.getButton(DialogInterface.BUTTON_NEGATIVE);
        pos.setOnClickListener(v -> {
            pos.setEnabled(false); neg.setEnabled(false);
            pos.setText("下载中...");
            startDownload(target, name, type, null);
        });
        neg.setOnClickListener(v -> { nativeDlDialog.dismiss(); nativeDlDialog = null; });
        pendingTarget = pendingName = pendingMime = null;
    }

    /** 把普通字符串转成 JS 字符串字面量, 供 evaluateJavascript 拼脚本。 */
    private static String jsLiteral(String s) {
        if (s == null) return "''";
        StringBuilder sb = new StringBuilder("'");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\'': sb.append("\\'"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c);
            }
        }
        return sb.append("'").toString();
    }

    /** 后台线程拉取并落盘: 29+ 走 MediaStore.Downloads, 28 及以下写公共下载目录; 传了自定义目录则写 SAF 树。 */
    private void startDownload(final String target, final String name, final String mime, final Uri dirUri) {
        trace("DL", "start name=" + name + " url=" + target);
        liveExecutor.execute(() -> {
            HttpURLConnection conn = null;
            final long h0 = SystemClock.uptimeMillis();
            try {
                URL u = new URL(target);
                conn = (HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(20000);
                conn.setInstanceFollowRedirects(true);
                int code = conn.getResponseCode();
                trace("DL", "head +" + (SystemClock.uptimeMillis() - h0) + "ms code=" + code);
                if (code != HttpURLConnection.HTTP_OK) {
                    final String err = "HTTP " + code;
                    trace("DL", "fail " + err);
                    runOnUiThread(() -> Toast.makeText(this, "下载失败：" + err, Toast.LENGTH_LONG).show());
                    notifyDownloadDone(false);
                    return;
                }
                // 优先取自定义长度头; 标准 Content-Length 在个别连接复现下会被读成 -1, 取不到再兜底。
                long total = -1;
                String lenHdr = null;
                try { lenHdr = conn.getHeaderField("X-Content-Length"); } catch (Exception ignore) {}
                if (lenHdr != null && lenHdr.matches("\\d+")) total = Long.parseLong(lenHdr);
                if (total < 0) total = conn.getContentLength();
                if (total < 0) total = 0;
                trace("DL", "len total=" + total + " hdr=" + lenHdr);
                String type = (mime != null && !mime.isEmpty()) ? mime : conn.getContentType();
                // 先把总量推给弹窗: 不等首块攒满阈值, 避免总量一直卡在 0B。
                notifyDownloadProgress(0, total);
                long bytes = saveToDownloads(conn.getInputStream(), name, type, total, dirUri);
                trace("DL", "ok bytes=" + bytes + " name=" + name);
                String savedTo = dirUri != null ? ("已保存到：" + pendingDirLabel + "/" + name) : ("已保存到下载目录：" + name);
                runOnUiThread(() -> Toast.makeText(this, savedTo, Toast.LENGTH_LONG).show());
                notifyDownloadDone(true);
            } catch (Exception e) {
                trace("DL", "err " + e.getClass().getSimpleName() + " " + e.getMessage());
                for (StackTraceElement s : e.getStackTrace()) trace("DL", "  at " + s);
                String msg = e.getMessage() == null || e.getMessage().isEmpty() ? e.getClass().getSimpleName() : e.getMessage();
                runOnUiThread(() -> Toast.makeText(this, "下载失败：" + msg, Toast.LENGTH_SHORT).show());
                notifyDownloadDone(false);
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    /** 读取 SAF 目录树的展示名(文档显示名), 取不到退回路径末段; 用于弹窗副标题与 Toast。 */
    private String treeLabel(Uri tree) {
        try {
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            Cursor c = getContentResolver().query(doc, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try { if (c.moveToFirst()) return c.getString(0); } finally { c.close(); }
            }
        } catch (Exception e) { trace("DL", "label err=" + e); }
        String seg = tree.getLastPathSegment();
        return seg == null ? "自定义目录" : seg;
    }

    /** 把响应流写入下载目录, 返回写入字节数; 失败抛异常由上层兜底。total<=0 表示响应未给长度。
     *  目标逐级选: 用户 SAF 目录 → 系统下载集合(Q+)/公共下载目录(29-); SAF 失效可换系统目录,
     *  目录创建在读取流之前完成, 不会留下半截文件。 */
    private long saveToDownloads(InputStream input, String name, String mime, long total, Uri dirUri) throws Exception {
        String type = mime != null ? mime : "application/octet-stream";
        // 目标 1: 用户选的 SAF 目录。
        if (dirUri != null) {
            try {
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(dirUri, DocumentsContract.getTreeDocumentId(dirUri));
                Uri child = DocumentsContract.createDocument(getContentResolver(), doc, type, name);
                if (child == null) throw new IOException("saf create failed");
                try (OutputStream out = getContentResolver().openOutputStream(child);
                     InputStream in = new BufferedInputStream(input)) {
                    return copyStream(in, out, total);
                }
            } catch (Exception safErr) {
                trace("DL", "saf 不可用, 换系统目录: " + safErr.getClass().getSimpleName() + " " + safErr.getMessage());
            }
        }
        // 目标 2: 系统下载集合(Q+)/公共下载目录(29 及以下); 受限/权限失败抛错后回退目标 3。
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, type);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new IOException("media insert failed");
                try (OutputStream out = getContentResolver().openOutputStream(uri);
                     InputStream in = input) {
                    return copyStream(in, out, total);
                }
            }
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("dir unavailable");
            File f = new File(dir, name);
            try (OutputStream out = new FileOutputStream(f);
                 InputStream in = new BufferedInputStream(input)) {
                return copyStream(in, out, total);
            }
        } catch (Exception sysErr) {
            trace("DL", "系统目录不可用, 回退内部目录: " + sysErr.getClass().getSimpleName() + " " + sysErr.getMessage());
        }
        // 目标 3: 内部私有下载目录, 不依赖任何外部存储权限; 外部存储受限也能落盘。
        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) dir = getFilesDir();
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("internal dir unavailable");
        File f = new File(dir, name);
        try (OutputStream out = new FileOutputStream(f);
             InputStream in = new BufferedInputStream(input)) {
            return copyStream(in, out, total);
        }
    }

    /** 复制流并按阈值+时间节流回推进度: 已知长度每 64KB、未知长度每 128KB 推一次, 且间隔不短于 120ms, 避免高频刷 JS。 */
    private long copyStream(InputStream in, OutputStream out, long total) throws IOException {
        byte[] buf = new byte[8192];
        long done = 0;
        long lastNotify = 0;
        long lastNotifyAt = SystemClock.uptimeMillis();
        long threshold = total > 0 ? 64L * 1024 : 128L * 1024;
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            done += n;
            long now = SystemClock.uptimeMillis();
            if (done - lastNotify >= threshold && now - lastNotifyAt >= 120) {
                lastNotify = done;
                lastNotifyAt = now;
                notifyDownloadProgress(done, total);
            }
        }
        out.flush();
        // 收尾帧补齐到真实字节数, 结束前文本不滞后。
        notifyDownloadProgress(done, total);
        return done;
    }

    /** 主线程回推下载进度给 H5 弹窗; 钩子缺失或页面为空时静默忽略。 */
    private void notifyDownloadProgress(long done, long total) {
        runOnUiThread(() -> {
            if (contentWv == null) return;
            contentWv.evaluateJavascript(
                "(window.__aerialDownloadProgress && window.__aerialDownloadProgress(" + done + "," + total + "))", null);
        });
    }

    /** 下载结束: 关原生兜底框并通知 H5 弹窗关闭; 结果 Toast 已在 startDownload 发出。 */
    private void notifyDownloadDone(boolean ok) {
        runOnUiThread(() -> {
            if (nativeDlDialog != null) { nativeDlDialog.dismiss(); nativeDlDialog = null; }
            if (contentWv != null) {
                contentWv.evaluateJavascript("(window.__aerialDownloadDone && window.__aerialDownloadDone())", null);
            }
        });
    }

    /** 从响应头/路径/类型兜底拼出安全文件名, 去掉非法字符并限长。 */
    private String fileNameFrom(String disposition, String url, String mime) {
        String name = null;
        if (disposition != null && !disposition.isEmpty()) {
            Matcher m = DISP_FILENAME.matcher(disposition);
            if (m.find()) name = m.group(1);
        }
        if (name == null || name.isEmpty()) {
            String seg = Uri.parse(url).getLastPathSegment();
            if (seg != null && !seg.isEmpty()) name = seg;
        }
        if (name == null || name.isEmpty()) name = "aerial-" + System.currentTimeMillis();
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (name.length() > 80) name = name.substring(0, 80);
        if (name.contains(".")) return name;
        String ext = "application/zip".equals(mime) ? ".zip" : ".txt";
        return name + ext;
    }

    // —— 直播取流解析: 壳只做无 CORS 限制的解析, 解码/显示全部放回网页内嵌 video + hls.js ——

    /** 后台解析源为网页可播候选, 回主线程经 JS 回调把候选列表交给网页 hls.js / video。 */
    private void resolveLiveSource(final String id, final String url) {
        pendingLiveId = id;
        liveExecutor.execute(() -> {
            List<BiliLive.WebCand> cands = BiliLive.resolveWeb(url);
            runOnUiThread(() -> {
                if (!id.equals(pendingLiveId)) return; // 解析期间已切到别的源
                JSONArray arr = new JSONArray();
                for (BiliLive.WebCand c : cands) {
                    JSONObject o = new JSONObject();
                    try {
                        o.put("url", c.url);
                        o.put("kind", c.kind);
                        o.put("codec", c.codec);
                        arr.put(o);
                    } catch (Exception ignored) { }
                }
                trace("LIVE", "resolve id=" + id + " cands=" + arr.length());
                String js = "window.__onLiveCandidates && window.__onLiveCandidates("
                        + JSONObject.quote(id) + ", " + arr.toString() + ")";
                contentWv.evaluateJavascript(js, null);
            });
        });
    }

    /** H5 离开直播页 / 切源: 取消在途解析; 网页侧自行销毁 hls 实例与 video。 */
    private void stopLivePlayback() {
        pendingLiveId = "";
    }

    private int count() { return sp.getInt("count", 0); }

    private String urlAt(int i) { return sp.getString("url_" + i, ""); }

    private String nameAt(int i) { return sp.getString("name_" + i, "TV"); }

    private String currentUrl() { return sp.getString("current", ""); }

    private void setCurrent(String url) { sp.edit().putString("current", url).apply(); }

    private void refreshTabs() {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < count(); i++) {
            JSONObject o = new JSONObject();
            try {
                o.put("url", urlAt(i));
                o.put("name", nameAt(i));
            } catch (Exception e) {
            }
            arr.put(o);
        }
        final String js = "renderTabs(" + arr.toString() + "," + JSONObject.quote(currentUrl()) + ")";
        runOnUiThread(new Runnable() {
            public void run() { tabsWv.evaluateJavascript(js, null); }
        });
    }

    private void open(String url) {
        setCurrent(url);
        contentWv.loadUrl(url);
        refreshTabs();
    }

    private void showSheet(String mode, String url, String name) {
        final long t0 = SystemClock.uptimeMillis();
        trace("SHEET", "open enter mode=" + mode);
        sheetMode = mode;
        String q = "?mode=" + Uri.encode(mode) + "&url=" + Uri.encode(url == null ? "" : url)
                + "&name=" + Uri.encode(name == null ? "" : name);
        if (sheetWv == null) {
            sheetWv = new WebView(this);
            sheetWv.getSettings().setJavaScriptEnabled(true);
            sheetWv.setBackgroundColor(Color.TRANSPARENT);
            sheetWv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            sheetWv.setVerticalScrollBarEnabled(false);
            sheetWv.setHorizontalScrollBarEnabled(false);
            sheetWv.setWebViewClient(new WebViewClient());
            sheetWv.addJavascriptInterface(new SheetBridge(), "Android");
        }
        sheetWv.loadUrl("file:///android_asset/sheet.html" + q);
        trace("SHEET", "loadUrl done +" + (SystemClock.uptimeMillis() - t0) + "ms");
        if (sheetWv.getParent() == null) {
            root.addView(sheetWv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        trace("SHEET", "view attached +" + (SystemClock.uptimeMillis() - t0) + "ms");
        // 遮罩提到 sheetWv 之上: 设备栏压暗与点击关闭都由原生 mask 承担, 层级不被全屏弹窗盖住。
        dimMask.bringToFront();
        // 压暗不在原生这边立即起: 等 sheet.html 的 show() 加灰罩同一帧经 dim 桥通知, 与网页 scrim 同帧起、同时长,
        // 对齐电视 H5 详情弹窗的开合节奏(基准)。设备栏由原生 mask 压, 与状态栏同一条线性动画同速。
    }

    private void showError(int code) {
        String cur = currentUrl();
        if (cur == null || cur.isEmpty()) return;
        final String u = "file:///android_asset/error.html?code=" + code + "&url=" + Uri.encode(cur);
        contentWv.loadUrl(u);
    }

    private String nameOf(String url) {
        for (int i = 0; i < count(); i++) {
            if (url.equals(urlAt(i))) return nameAt(i);
        }
        return "TV";
    }

    private void updateDevice(String oldUrl, String newUrl, String newName) {
        int idx = -1;
        for (int i = 0; i < count(); i++) {
            if (oldUrl.equals(urlAt(i))) { idx = i; break; }
        }
        if (idx < 0) return;
        // Another device already on this address: swap it out instead of duplicating.
        for (int i = 0; i < count(); i++) {
            if (i != idx && newUrl.equals(urlAt(i))) {
                sp.edit().remove("url_" + i).remove("name_" + i).apply();
                break;
            }
        }
        sp.edit().putString("url_" + idx, newUrl).putString("name_" + idx, newName).apply();
        if (oldUrl.equals(currentUrl())) {
            sp.edit().putString("current", newUrl).apply();
            contentWv.loadUrl(newUrl);
        }
        refreshTabs();
    }

    private void hideSheet() {
        final long t0 = SystemClock.uptimeMillis();
        trace("SHEET", "close enter");
        if (sheetWv != null && sheetWv.getParent() != null) {
            root.removeView(sheetWv);
        }
        trace("SHEET", "view detached +" + (SystemClock.uptimeMillis() - t0) + "ms");
        setBarDim(false, true);
    }

    private void addDevice(String url, String name) {
        for (int i = 0; i < count(); i++) {
            if (url.equals(urlAt(i))) {
                sp.edit().putString("name_" + i, name).apply();
                open(url);
                return;
            }
        }
        int n = count();
        sp.edit().putString("url_" + n, url).putString("name_" + n, name).putInt("count", n + 1).apply();
        open(url);
    }

    private void renameDevice(String url, String name) {
        for (int i = 0; i < count(); i++) {
            if (url.equals(urlAt(i))) {
                sp.edit().putString("name_" + i, name).apply();
                break;
            }
        }
        refreshTabs();
    }

    private void removeDevice(String url) {
        int n = count();
        java.util.List<String> urls = new java.util.ArrayList<>();
        java.util.List<String> names = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (url.equals(urlAt(i))) continue;
            urls.add(urlAt(i));
            names.add(nameAt(i));
        }
        String cur = currentUrl();
        SharedPreferences.Editor ed = sp.edit();
        for (int i = 0; i < n; i++) {
            ed.remove("url_" + i);
            ed.remove("name_" + i);
        }
        for (int i = 0; i < urls.size(); i++) {
            ed.putString("url_" + i, urls.get(i));
            ed.putString("name_" + i, names.get(i));
        }
        ed.putInt("count", urls.size());
        String next = urls.isEmpty() ? "" : urls.get(0);
        if (url.equals(cur)) ed.putString("current", next);
        ed.apply();
        if (url.equals(cur)) {
            if (next.isEmpty()) contentWv.loadUrl("about:blank");
            else contentWv.loadUrl(next);
        }
        refreshTabs();
        final int cc = urls.size();
        if (cc == 0) {
            root.postDelayed(new Runnable() { public void run() { showSheet("add", "", ""); } }, 400);
        }
    }

    public class TabsBridge {
        @android.webkit.JavascriptInterface
        public void ready() {
            runOnUiThread(new Runnable() {
                public void run() {
                    refreshTabs();
                    if (!currentUrl().isEmpty()) contentWv.loadUrl(currentUrl());
                    else if (count() > 0) open(urlAt(0));
                    else showSheet("add", "", "");
                }
            });
        }

        @android.webkit.JavascriptInterface
        public void openUrl(final String url) {
            runOnUiThread(new Runnable() { public void run() { if (h5SheetOpen) { closeH5Sheet(); return; } open(url); } });
        }

        @android.webkit.JavascriptInterface
        public void add() {
            runOnUiThread(new Runnable() { public void run() { if (h5SheetOpen) { closeH5Sheet(); return; } showSheet("add", "", ""); } });
        }

        @android.webkit.JavascriptInterface
        public void rename(final String url, final String name) {
            runOnUiThread(new Runnable() {
                public void run() { if (h5SheetOpen) { closeH5Sheet(); return; } showSheet("edit", url, name); }
            });
        }
    }

    public class SheetBridge {
        @android.webkit.JavascriptInterface
        public void save(final String url, final String name) {
            runOnUiThread(new Runnable() { public void run() { addDevice(url, name); } });
        }

        @android.webkit.JavascriptInterface
        public void saveEdit(final String oldUrl, final String newUrl, final String name) {
            runOnUiThread(new Runnable() { public void run() { updateDevice(oldUrl, newUrl, name); } });
        }

        @android.webkit.JavascriptInterface
        public void remove(final String url) {
            runOnUiThread(new Runnable() { public void run() { removeDevice(url); } });
        }

        @android.webkit.JavascriptInterface
        public void close() {
            runOnUiThread(new Runnable() { public void run() { hideSheet(); } });
        }

        /** 网页开始淡出的同一刻先还原状态栏; 不等 220ms 后的 close() 移除视图, 避免状态栏晚亮。 */
        @android.webkit.JavascriptInterface
        public void prepareClose() {
            runOnUiThread(new Runnable() { public void run() { setBarDim(false, true); } });
        }

        /** 网页弹层打开的同一帧通知原生压暗状态栏与设备栏 mask(与电视 H5 的 dim 桥同一模型), 同帧起、同时长。 */
        @android.webkit.JavascriptInterface
        public void dim(final boolean on) {
            runOnUiThread(new Runnable() { public void run() { setBarDim(on, true); } });
        }
    }

    public class ErrorBridge {
        @android.webkit.JavascriptInterface
        public void retry(final String url) {
            runOnUiThread(new Runnable() { public void run() { contentWv.loadUrl(url); } });
        }

        @android.webkit.JavascriptInterface
        public void edit(final String url) {
            runOnUiThread(new Runnable() {
                public void run() { showSheet("edit", url, nameOf(url)); }
            });
        }

        /** 电视 H5 弹窗开合通知外壳压暗/还原状态栏与设备栏。 */
        @android.webkit.JavascriptInterface
        public void dim(final boolean on) {
            trace("H5", "dim bridge on=" + on + " thread=" + Thread.currentThread().getName());
            runOnUiThread(new Runnable() { public void run() { setBarDim(on); } });
        }

        /** 下载链路分段打点: H5 点下载按钮时刻回传, 与 onDownloadStart enter 同一 uptime 时钟对齐,
         *  量 WebView 等附件响应头那段延迟(h5-click → enter)。 */
        @android.webkit.JavascriptInterface
        public void dlMark(final String tag) {
            trace("DL", tag + " uptime=" + SystemClock.uptimeMillis());
        }

        /** 回传壳侧状态栏/弹窗开合时序打点, 供前端诊断面板收集排查滞后根因。 */
        @android.webkit.JavascriptInterface
        public String barDiag() {
            StringBuilder sb = new StringBuilder("--- shell bar trace ---\n");
            for (String line : barTrace) sb.append(line).append('\n');
            return sb.toString();
        }

        /** 回传外壳版本号, 供诊断面板核对壳原生是否为新版。 */
        @android.webkit.JavascriptInterface
        public String shellVer() {
            try {
                PackageInfo pi = MainActivity.this.getPackageManager()
                        .getPackageInfo(MainActivity.this.getPackageName(), 0);
                return pi.versionName + "(" + pi.versionCode + ")";
            } catch (PackageManager.NameNotFoundException e) {
                return "?";
            }
        }

        /** 网格卡片长按抬起时的振动反馈: 直驱系统振动器, 不走视图触感反馈(后者受系统触感开关/ROM 策略影响可能不触发)。 */
        @android.webkit.JavascriptInterface
        public void haptic(String src) {
            long now = SystemClock.uptimeMillis();
            long gap = now - lastHapticAt;
            boolean throttled = gap < 250;
            // 打点保留被防抖吞掉的调用, 便于定位连发来源与间隔。
            trace("HAPTIC", "src=" + (src == null ? "?" : src) + " gap=" + gap + "ms" + (throttled ? " throttled" : " fire"));
            if (throttled) return;
            lastHapticAt = now;
            runOnUiThread(new Runnable() {
                public void run() {
                    if (vibrator == null || !vibrator.hasVibrator()) return;
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            vibrator.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE));
                        } else {
                            vibrator.vibrate(30);
                        }
                    } catch (Exception ignored) { }
                }
            });
        }

        /** H5 通知壳解析某路直播: 传 {id, url}; 壳后台无 CORS 解析出可播候选, 经 __onLiveCandidates 回调交回网页播放。 */
        @android.webkit.JavascriptInterface
        public void resolveLive(String json) {
            String id = "";
            String url = "";
            try {
                JSONObject o = new JSONObject(json);
                id = o.optString("id", "");
                url = o.optString("url", "");
            } catch (Exception e) { }
            if (url.isEmpty()) {
                runOnUiThread(() -> MainActivity.this.stopLivePlayback());
                return;
            }
            MainActivity.this.resolveLiveSource(id, url);
        }

        /** H5 通知壳取消在途解析(电视已无在播源 / 离开直播页 / 切源)。 */
        @android.webkit.JavascriptInterface
        public void stopLive() {
            runOnUiThread(() -> MainActivity.this.stopLivePlayback());
        }

        /** H5 下载弹窗结果回传: 确认才落盘, 取消丢弃待下载附件。 */
        @android.webkit.JavascriptInterface
        public void onDownloadConfirm(boolean ok) { onDownloadConfirm(ok, ""); }

        /** H5 下载弹窗结果回传(带自定义目录 Uri; 空串表示用已持久化目录或系统下载目录)。 */
        @android.webkit.JavascriptInterface
        public void onDownloadConfirm(boolean ok, String dirUri) {
            runOnUiThread(() -> {
                Uri dir = pendingDirUri;
                if (dirUri != null && !dirUri.isEmpty()) {
                    try { dir = Uri.parse(dirUri); } catch (Exception e) { dir = pendingDirUri; }
                }
                if (ok && pendingTarget != null) startDownload(pendingTarget, pendingName, pendingMime, dir);
                pendingTarget = pendingName = pendingMime = null;
            });
        }

        /** H5 打开弹窗时取已持久化的自定义目录: "uri|label", 空表示系统下载目录。 */
        @android.webkit.JavascriptInterface
        public String getDownloadDir() {
            if (pendingDirUri == null) return "";
            return pendingDirUri.toString() + "|" + pendingDirLabel;
        }

        /** H5 触发系统文件管理选择下载目录(SAF 目录树); 选中后回推 __aerialDownloadDirPicked。 */
        @android.webkit.JavascriptInterface
        public void pickDownloadDir() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    startActivityForResult(i, DIR_REQ);
                } catch (Exception e) { trace("DL", "dir picker err=" + e); }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (contentWv != null) {
            contentWv.onResume();
            // 回前台兜底通知网页恢复后台暂停的直播预览(visibilitychange 在 WebView 偶发不触发)。
            contentWv.evaluateJavascript("(window.__onResumeLive && window.__onResumeLive())", null);
        }
        try {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                focusListener = new AudioManager.OnAudioFocusChangeListener() {
                    @Override public void onAudioFocusChange(int focusChange) {
                        // 焦点被抢(含瞬时)不主动停 WebView: 内核若已暂停, 由网页侧 onExternalPause 兜底恢复。
                        trace("AUDIO-FOCUS", "change=" + focusChange);
                    }
                };
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception e) { trace("AUDIO-FOCUS", "err=" + e); }
    }

    @Override
    protected void onPause() {
        if (contentWv != null) contentWv.onPause();
        try { if (audioManager != null && focusListener != null) audioManager.abandonAudioFocus(focusListener); } catch (Exception e) { }
        super.onPause();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == DIR_REQ) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                Uri tree = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(tree,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception e) { trace("DL", "persist perm err=" + e); }
                pendingDirUri = tree;
                pendingDirLabel = treeLabel(tree);
                sp.edit().putString(PREF_DIR_URI, tree.toString()).putString(PREF_DIR_LABEL, pendingDirLabel).apply();
                final String uri = tree.toString(), label = pendingDirLabel;
                runOnUiThread(() -> {
                    if (contentWv != null) {
                        contentWv.evaluateJavascript(
                            "(window.__aerialDownloadDirPicked && window.__aerialDownloadDirPicked("
                            + jsLiteral(uri) + ", " + jsLiteral(label) + "))", null);
                    }
                });
            }
            return;
        }
        if (req == FILE_REQ && fileCb != null) {
            Uri[] result = null;
            if (res == RESULT_OK && data != null) {
                if (data.getData() != null) result = new Uri[]{data.getData()};
                else if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int i = 0; i < n; i++) result[i] = data.getClipData().getItemAt(i).getUri();
                }
            }
            fileCb.onReceiveValue(result);
            fileCb = null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        liveExecutor.shutdown();
    }

    @Override
    public void onBackPressed() {
        // 原生设备弹窗还开着: 先关它, 不往下走页面回退。
        if (sheetWv != null && sheetWv.getParent() != null) {
            hideSheet();
            return;
        }
        // 先交给电视 H5 按自己的层级回退(关最上层弹层 → 退文件夹视图); 钩子返回 true 表示页面
        // 已经消费这次返回, 外壳不再动作; 返回 false 才退回 WebView 历史栈, 没历史就退出 App。
        contentWv.evaluateJavascript("(window.__aerialBack && window.__aerialBack('back-key'))", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if ("true".equalsIgnoreCase(value)) return;
                // H5 弹窗还开着时不退历史: 退 WebView 栈会派发 popstate, 把刚打开的详情误关掉。
                if (h5SheetOpen) return;
                if (contentWv.canGoBack()) contentWv.goBack();
                else finish();
            }
        });
    }
}
