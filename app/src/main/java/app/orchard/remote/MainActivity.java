package app.orchard.remote;

import android.animation.ArgbEvaluator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.SystemClock;
import android.os.Vibrator;
import android.os.VibrationEffect;
import android.view.SurfaceView;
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
import android.widget.Toast;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    // —— 手机端直拉直播小窗: 原生 ExoPlayer 叠加在 H5 直播网格顶部占位区之上 ——
    /** 后台解析取流(短链跳转 / playinfo)专用单线程, 不阻塞主线程。 */
    private final ExecutorService liveExecutor = Executors.newSingleThreadExecutor();
    private ExoPlayer livePlayer;
    /** 承载播放器 Surface 的容器, 位置由 H5 上报的占位区坐标换算后对齐。 */
    private FrameLayout livePlayerContainer;
    /** 当前正在(准备)播放的源 id; 与 H5 跟随状态比对, 避免重复起播。 */
    private String currentLiveId = "";
    /** 当前源的候选直链(起播失败可换下一路), 仅后台解析后带回主线程使用。 */
    private List<String> liveCandidates = new ArrayList<>();
    /** 当前正在试的候选下标; 起流失败向后换下一路, 耗尽即隐藏小窗。 */
    private int liveCandidateIdx = 0;
    /** 弹窗(H5 详情 / 原生设备弹窗)打开期间临时遮住播放器, 关闭后按需恢复。 */
    private boolean liveDimmedBySheet = false;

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

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("devices", MODE_PRIVATE);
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
        // WebView 遇到附件响应默认什么都不做; 不挂这个监听器, 网页里点导出不会有任何反应。
        // 套壳 WebView 自己不下载, 直接把链接交给系统浏览器: 浏览器能正常下完整份, 也能显示大小。
        contentWv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String disposition, String mime, long length) {
                openInBrowser(url);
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

        // 直播小窗容器: 挂在承载电视端 H5 的 contentWv 内部, 与直播网格界面同层级,
        // H5 详情弹窗 / 原生设备弹窗 / 遮罩都能盖住它; 初始隐藏, 有在播源且上报坐标后再定位显示。
        livePlayerContainer = new FrameLayout(this);
        livePlayerContainer.setBackgroundColor(Color.BLACK);
        livePlayerContainer.setVisibility(View.GONE);
        SurfaceView liveSurface = new SurfaceView(this);
        // 嵌入 WebView 内部: surface 走媒体叠加层, 不被 WebView 背景盖掉; 仍低于 root 顶层弹窗/遮罩。
        liveSurface.setZOrderMediaOverlay(true);
        livePlayerContainer.addView(liveSurface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        contentWv.addView(livePlayerContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
        h5SheetOpen = on;
        // 弹窗打开时遮住直播小窗, 关闭后按是否仍有在播源恢复。
        setPlayerDimmed(on);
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
                contentWv.evaluateJavascript("(window.__aerialBack && window.__aerialBack())", null);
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

    // —— 直播小窗播放器管理 ——

    private void ensurePlayer() {
        if (livePlayer != null) return;
        livePlayer = new ExoPlayer.Builder(this).build();
        SurfaceView sv = (SurfaceView) livePlayerContainer.getChildAt(0);
        livePlayer.setVideoSurfaceView(sv);
        livePlayer.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                onLivePlaybackError(error);
            }
        });
    }

    /** 后台解析候选直链, 回主线程起第一路; 同源不重复起播。 */
    private void startLiveSource(final String id, final String url) {
        if (id.equals(currentLiveId) && livePlayer != null) return;
        currentLiveId = id;
        liveExecutor.execute(() -> {
            List<String> cands = BiliLive.resolve(url);
            runOnUiThread(() -> {
                if (!id.equals(currentLiveId)) return; // 解析期间已切到别的源
                liveCandidates = cands;
                liveCandidateIdx = 0;
                if (cands.isEmpty()) {
                    trace("LIVE", "resolve empty id=" + id);
                    stopLivePlayback();
                    return;
                }
                playCandidate(0);
            });
        });
    }

    private void playCandidate(int idx) {
        ensurePlayer();
        if (idx < 0 || idx >= liveCandidates.size()) { stopLivePlayback(); return; }
        liveCandidateIdx = idx;
        String url = liveCandidates.get(idx);
        trace("LIVE", "play idx=" + idx + "/" + liveCandidates.size() + " " + Uri.parse(url).getHost());
        DefaultHttpDataSource.Factory df = new DefaultHttpDataSource.Factory()
                .setUserAgent("Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                .setConnectTimeoutMs(5000).setReadTimeoutMs(5000);
        String ref = BiliLive.refererIfBili(url);
        String ck = BiliLive.cookieIfBili(url);
        if (ref != null || ck != null) {
            Map<String, String> props = new LinkedHashMap<>();
            if (ref != null) props.put("Referer", ref);
            if (ck != null) props.put("Cookie", ck);
            df.setDefaultRequestProperties(props);
        }
        MediaItem item = MediaItem.fromUri(url);
        livePlayer.setMediaSource(new DefaultMediaSourceFactory(df).createMediaSource(item));
        livePlayer.prepare();
        livePlayer.setPlayWhenReady(true);
        if (!liveDimmedBySheet) livePlayerContainer.setVisibility(View.VISIBLE);
    }

    /** 起流失败: 向后换下一路候选; 整池耗尽则隐藏小窗。错误码打点回传诊断面板。 */
    private void onLivePlaybackError(PlaybackException error) {
        if (livePlayer == null) return;
        trace("LIVE", "error idx=" + liveCandidateIdx + " code=" + error.errorCode
                + " name=" + error.getErrorCodeName() + " msg=" + error.getMessage());
        liveCandidateIdx++;
        if (liveCandidateIdx < liveCandidates.size()) {
            playCandidate(liveCandidateIdx);
        } else {
            trace("LIVE", "candidates exhausted, hide stage");
            stopLivePlayback();
        }
    }

    private void stopLivePlayback() {
        currentLiveId = "";
        liveCandidates = new ArrayList<>();
        liveCandidateIdx = 0;
        liveDimmedBySheet = false;
        if (livePlayer != null) livePlayer.stop();
        livePlayerContainer.setVisibility(View.GONE);
    }

    /** 弹窗(H5 详情 / 原生设备弹窗)开合时联动: 打开遮住播放器, 关闭后若仍有在播源再恢复。 */
    private void setPlayerDimmed(boolean dimmed) {
        liveDimmedBySheet = dimmed;
        if (livePlayerContainer == null) return;
        if (dimmed) {
            livePlayerContainer.setVisibility(View.GONE);
        } else if (!currentLiveId.isEmpty() && !liveCandidates.isEmpty()) {
            livePlayerContainer.setVisibility(View.VISIBLE);
        }
    }

    /** H5 上报占位区在 WebView 视口内的 CSS 像素坐标, 换算成内容区 px 对齐(容器已在 contentWv 内, 不再加设备栏偏移)。 */
    private void layoutPlayer(double x, double y, double w, double h) {
        float d = getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) livePlayerContainer.getLayoutParams();
        lp.leftMargin = (int) Math.round(x * d);
        lp.topMargin = (int) Math.round(y * d);
        lp.width = (int) Math.round(w * d);
        lp.height = (int) Math.round(h * d);
        livePlayerContainer.setLayoutParams(lp);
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

        /** H5 通知壳起播某路直播: 传 {id, url}; 壳后台解析直链后原生 ExoPlayer 直拉, 不经电视端解码。 */
        @android.webkit.JavascriptInterface
        public void playLive(String json) {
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
            MainActivity.this.startLiveSource(id, url);
        }

        /** H5 通知壳停止直播小窗(电视已无在播源 / 离开直播页)。 */
        @android.webkit.JavascriptInterface
        public void stopLive() {
            runOnUiThread(() -> MainActivity.this.stopLivePlayback());
        }

        /** H5 上报直播小窗占位区在 WebView 视口内的 CSS 像素坐标与尺寸。 */
        @android.webkit.JavascriptInterface
        public void placePlayer(double x, double y, double w, double h) {
            runOnUiThread(() -> MainActivity.this.layoutPlayer(x, y, w, h));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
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
    protected void onPause() {
        super.onPause();
        if (livePlayer != null) livePlayer.pause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (livePlayer != null) livePlayer.setPlayWhenReady(true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (livePlayer != null) {
            livePlayer.release();
            livePlayer = null;
        }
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
        contentWv.evaluateJavascript("(window.__aerialBack && window.__aerialBack())", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if ("true".equalsIgnoreCase(value)) return;
                if (contentWv.canGoBack()) contentWv.goBack();
                else finish();
            }
        });
    }
}
