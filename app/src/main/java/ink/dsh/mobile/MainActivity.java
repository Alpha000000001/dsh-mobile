package ink.dsh.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class MainActivity extends Activity {
    static final int INK = 0xff151c31;
    static final int GRAY = 0xff68748d;
    static final int BLUE = 0xff305bed;
    static final int PACK = 93;
    static final int MIGRATE = 94;
    static final int FILES = 95;
    static final int REQ_STORAGE = 20;
    static final int REQ_MIC = 21;

    final Handler ui = new Handler(Looper.getMainLooper());
    Engine.Status last;
    FrameLayout body;
    LinearLayout loading;
    TextView title, detail, again, setup, badge;
    ProgressBar progress;
    WebView web;
    final Set<WebView> popups = new HashSet<>();
    String loaded;
    ValueCallback<Uri[]> uploadCallback;
    PermissionRequest pendingPermission;
    boolean downloadAfterStorage;

    int dp(int v) { return Math.round(getResources().getDisplayMetrics().density * v); }

    TextView label(String value, int size, int color) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        return t;
    }

    GradientDrawable pill(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    void start(String action) {
        Intent command = new Intent(this, Engine.class);
        if (action != null) command.setAction(action);
        if (Engine.ACTION_STOP.equals(action)) startService(command);
        else startForegroundService(command);
    }

    @Override
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, i) -> {
                Insets b = i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), 0, dp(4), 0);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.logo);
        bar.addView(mark, dp(31), dp(24));
        TextView app = label("DSH-Mobile", 16, INK);
        app.setTypeface(Typeface.DEFAULT_BOLD);
        app.setPadding(dp(9), 0, 0, 0);
        app.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        bar.addView(app, new LinearLayout.LayoutParams(0, -2, 1));
        badge = label("首次设置", 12, GRAY);
        badge.setPadding(dp(10), dp(5), dp(10), dp(5));
        badge.setBackground(pill(0xfff3f5fa, 16));
        badge.setOnClickListener(v -> {
            if (!Engine.installed(this)) ensureDownload();
            else showMenu();
        });
        bar.addView(badge);
        ImageButton more = new ImageButton(this);
        more.setImageResource(R.drawable.ic_menu);
        more.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x25152233), null, pill(Color.WHITE, 22)));
        more.setContentDescription("更多");
        more.setOnClickListener(v -> showMenu());
        bar.addView(more, dp(52), dp(48));
        root.addView(bar, -1, dp(50));
        View line = new View(this);
        line.setBackgroundColor(0xffeef0f5);
        root.addView(line, -1, dp(1));
        body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));

        loading = new LinearLayout(this);
        loading.setOrientation(LinearLayout.VERTICAL);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(dp(24), 0, dp(24), dp(52));
        loading.setBackgroundColor(Color.WHITE);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.logo);
        loading.addView(icon, dp(72), dp(72));
        title = label("", 22, INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(23), 0, dp(10));
        loading.addView(title);
        detail = label("", 14, GRAY);
        detail.setLineSpacing(dp(4), 1);
        detail.setPadding(0, 0, 0, dp(22));
        loading.addView(detail);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loading.addView(progress, dp(220), dp(9));
        again = label("重新启动", 16, Color.WHITE);
        again.setBackground(pill(BLUE, 16));
        again.setVisibility(View.GONE);
        again.setOnClickListener(v -> start(Engine.ACTION_RESTART));
        loading.addView(again, dp(210), dp(48));
        setup = label("下载运行环境", 16, Color.WHITE);
        setup.setBackground(pill(BLUE, 16));
        setup.setVisibility(View.GONE);
        setup.setOnClickListener(v -> ensureDownload());
        LinearLayout.LayoutParams setupParams = new LinearLayout.LayoutParams(dp(240), dp(48));
        setupParams.topMargin = dp(12);
        loading.addView(setup, setupParams);
        body.addView(loading);
        setContentView(root);

        if (Engine.installed(this)) start(Engine.ACTION_START);
        else Engine.markNeedsEnv();

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 10);
        }
    }

    final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Engine.Status s = Engine.state;
            if (s != last) {
                last = s;
                if (s.url == null) {
                    dispose();
                    showStatus(s);
                } else if (!s.url.equals(loaded)) {
                    open(s.url);
                }
            }
            updateBadge(s);
            ui.postDelayed(this, 350);
        }
    };

    void showStatus(Engine.Status s) {
        loading.setVisibility(View.VISIBLE);
        title.setText(s.title);
        detail.setText(s.detail == null ? "" : s.detail);
        progress.setVisibility(s.progress >= 0 ? View.VISIBLE : View.GONE);
        if (s.progress >= 0) {
            progress.setIndeterminate(s.progress == 0 || s.progress >= 96);
            progress.setProgress(s.progress);
        }
        again.setVisibility(!s.needsEnv && s.progress < 0 ? View.VISIBLE : View.GONE);
        setup.setVisibility(s.needsEnv ? View.VISIBLE : View.GONE);
    }

    void showProgress(String message, String info, int percent) {
        loading.setVisibility(View.VISIBLE);
        title.setText(message);
        detail.setText(info == null ? "" : info);
        progress.setVisibility(percent >= 0 ? View.VISIBLE : View.GONE);
        progress.setIndeterminate(percent <= 0 || percent >= 96);
        progress.setProgress(Math.max(0, percent));
        again.setVisibility(View.GONE);
        setup.setVisibility(View.GONE);
    }

    void updateBadge(Engine.Status s) {
        if (s == null) return;
        if (s.needsEnv) {
            badge.setText("首次设置");
            badge.setTextColor(GRAY);
            badge.setBackground(pill(0xfff3f5fa, 16));
        } else if (s.url != null) {
            badge.setText("●  本机运行");
            badge.setTextColor(0xff167356);
            badge.setBackground(pill(0xffe6f8f0, 16));
        } else if (s.progress < 0) {
            badge.setText("需要处理");
            badge.setTextColor(0xffb9322e);
            badge.setBackground(pill(0xfffff1ef, 16));
        } else {
            badge.setText("启动中");
            badge.setTextColor(GRAY);
            badge.setBackground(pill(0xfff3f5fa, 16));
        }
    }

    void dispose() {
        for (WebView w : new HashSet<>(popups)) closePopup(w);
        if (pendingPermission != null) {
            try { pendingPermission.deny(); } catch (Throwable ignored) {}
            pendingPermission = null;
        }
        if (web != null) {
            WebView old = web;
            web = null;
            body.removeView(old);
            old.destroy();
        }
        loaded = null;
    }

    static boolean local(Uri u, String url) {
        return url != null && "http".equals(u.getScheme()) && u.getUserInfo() == null
                && "127.0.0.1".equals(u.getHost()) && u.getPort() == Uri.parse(url).getPort();
    }

    void external(Uri u) {
        if (!"https".equals(u.getScheme()) || u.getHost() == null || u.getUserInfo() != null) {
            toast("已阻止不受支持的外部地址");
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException e) {
            toast("未找到浏览器，请先启用系统浏览器");
        }
    }

    void closePopup(WebView popup) {
        if (popups.remove(popup)) {
            body.removeView(popup);
            popup.destroy();
        }
    }

    void open(String url) {
        dispose();
        loaded = url;
        showProgress("正在打开 DSH", "本机服务已就绪", 99);
        try {
            web = new WebView(this);
        } catch (RuntimeException e) {
            showError("无法打开页面", "请更新或启用 Android System WebView 后重试");
            return;
        }
        body.addView(web, 0, new FrameLayout.LayoutParams(-1, -1));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptCookie(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String scheme = u.getScheme();
                // Only network schemes can leave the device; allow in-page data/blob URLs.
                if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
                if (local(u, loaded)) return null;
                return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                if (!req.isForMainFrame() || local(req.getUrl(), loaded)) return false;
                external(req.getUrl());
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String page) {
                if (web != v || !local(Uri.parse(page), loaded)) return;
                loading.setVisibility(View.GONE);
                updateBadge(Engine.state);
                if (!page.contains("token=")) v.clearHistory();
            }

            @Override
            public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse resp) {
                if (v == web && r.isForMainFrame()) {
                    showError("本机页面未能加载", "HTTP " + resp.getStatusCode() + " · 请从菜单重启 DSH");
                }
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (v == web && r.isForMainFrame()) {
                    showError("页面连接中断", "请从菜单重启 DSH 后重新打开");
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                if (v == web) showError("页面已关闭", "可从菜单重新加载页面");
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView v, boolean dialog, boolean gesture, android.os.Message result) {
                if (!gesture || popups.size() >= 3) return false;
                WebView popup = new WebView(MainActivity.this);
                popups.add(popup);
                popup.getSettings().setAllowFileAccess(false);
                popup.getSettings().setAllowContentAccess(false);
                body.addView(popup, 0, new FrameLayout.LayoutParams(1, 1));
                popup.setWebViewClient(new WebViewClient() {
                    boolean sent;

                    boolean dispatch(Uri u) {
                        if ("about:blank".equals(u.toString())) return false;
                        if (!sent) {
                            sent = true;
                            if (local(u, loaded) && web != null) web.loadUrl(u.toString());
                            else external(u);
                            ui.post(() -> closePopup(popup));
                        }
                        return true;
                    }

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView p, WebResourceRequest r) {
                        return dispatch(r.getUrl());
                    }

                    @Override
                    public void onPageStarted(WebView p, String u, android.graphics.Bitmap icon) {
                        if (dispatch(Uri.parse(u))) p.stopLoading();
                    }
                });
                popup.setWebChromeClient(new WebChromeClient() {
                    @Override
                    public void onCloseWindow(WebView w) {
                        ui.post(() -> closePopup(w));
                    }
                });
                ((WebView.WebViewTransport) result.obj).setWebView(popup);
                result.sendToTarget();
                ui.postDelayed(() -> closePopup(popup), 120000);
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (uploadCallback != null) uploadCallback.onReceiveValue(null);
                uploadCallback = callback;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(i, FILES);
                } catch (ActivityNotFoundException e) {
                    uploadCallback = null;
                    callback.onReceiveValue(null);
                    toast("请启用系统文件选择器");
                }
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                boolean audio = false;
                for (String resource : request.getResources()) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) audio = true;
                }
                if (!audio || !local(request.getOrigin(), loaded)) {
                    request.deny();
                    return;
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    return;
                }
                if (pendingPermission != null) {
                    try { pendingPermission.deny(); } catch (Throwable ignored) {}
                }
                pendingPermission = request;
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            }
        });
        web.loadUrl(url);
    }

    void showError(String message, String info) {
        dispose();
        showProgress(message, info, -1);
        again.setVisibility(View.VISIBLE);
        updateBadge(Engine.state);
    }

    void ensureDownload() {
        if (Engine.installed(this)) {
            start(Engine.ACTION_START);
            return;
        }
        if (Engine.storageGranted(this)) {
            start(Engine.ACTION_DOWNLOAD);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("需要存储权限")
                .setMessage("用于把手机上的 DSH-Workspace 挂载为 /workspace，并自动导入迁移包。\n\n" +
                        "拒绝后仍可下载运行环境，但共享目录和迁移数据将暂不可用；之后可在菜单里授予。")
                .setNegativeButton("仍然下载", (d, w) -> start(Engine.ACTION_DOWNLOAD))
                .setPositiveButton("授权", (d, w) -> requestStorage(true))
                .show();
    }

    void requestStorage(boolean thenDownload) {
        downloadAfterStorage = thenDownload;
        requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
    }

    void choosePack() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, PACK);
        } catch (ActivityNotFoundException e) {
            toast("请启用系统文件选择器");
        }
    }

    void chooseMigration() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, MIGRATE);
        } catch (ActivityNotFoundException e) {
            toast("请启用系统文件选择器");
        }
    }

    void sendUri(String action, Uri uri) {
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) {}
        Intent command = new Intent(this, Engine.class)
                .setAction(action)
                .setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startForegroundService(command);
    }

    void confirmRestart() {
        new AlertDialog.Builder(this)
                .setTitle("重启 DSH？")
                .setMessage("正在执行的任务会中断，未发送的内容可能丢失。")
                .setNegativeButton("取消", null)
                .setPositiveButton("重启", (d, w) -> start(Engine.ACTION_RESTART))
                .show();
    }

    void confirmStop() {
        new AlertDialog.Builder(this)
                .setTitle("停止 DSH？")
                .setMessage("本机服务会停止；私有环境和已保存的会话仍保留在 App 里。")
                .setNegativeButton("取消", null)
                .setPositiveButton("停止", (d, w) -> start(Engine.ACTION_STOP))
                .show();
    }

    void confirmOffice() {
        if (Engine.officeInstalled(this)) {
            toast("Office 支持已安装");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("安装 Office 支持？")
                .setMessage("将从 GitHub 下载约 93 MB 的 Office 平台组件并解压。安装会重启 DSH，正在执行的任务会中断。")
                .setNegativeButton("取消", null)
                .setPositiveButton("安装", (d, w) -> start(Engine.ACTION_OFFICE))
                .show();
    }

    void confirmMigration() {
        new AlertDialog.Builder(this)
                .setTitle("导入迁移包？")
                .setMessage("迁移包会覆盖 App 内现有的会话、配置、AGENTS 规则和登录状态。导入后会重启 DSH。")
                .setNegativeButton("取消", null)
                .setPositiveButton("选择文件", (d, w) -> chooseMigration())
                .show();
    }

    void showMenu() {
        List<String> items = new ArrayList<>();
        if (!Engine.installed(this)) {
            items.add("下载运行环境");
            items.add("导入离线环境包（文件）");
        } else {
            items.add("重启 DSH");
            items.add("停止服务");
            items.add(Engine.officeInstalled(this) ? "Office 支持已安装" : "安装 Office 支持");
            items.add("导入迁移包（覆盖当前会话）");
        }
        if (!Engine.storageGranted(this)) items.add("授予存储权限");
        items.add("运行自检");
        items.add("帮助");
        new AlertDialog.Builder(this)
                .setTitle("DSH-Mobile")
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    String name = items.get(which);
                    if ("下载运行环境".equals(name)) ensureDownload();
                    else if ("导入离线环境包（文件）".equals(name)) choosePack();
                    else if ("重启 DSH".equals(name)) confirmRestart();
                    else if ("停止服务".equals(name)) confirmStop();
                    else if ("安装 Office 支持".equals(name)) confirmOffice();
                    else if ("Office 支持已安装".equals(name)) confirmOffice();
                    else if ("导入迁移包（覆盖当前会话）".equals(name)) confirmMigration();
                    else if ("授予存储权限".equals(name)) requestStorage(false);
                    else if ("运行自检".equals(name)) selfTest();
                    else if ("帮助".equals(name)) help();
                })
                .show();
    }

    void selfTest() {
        String node = new File(Engine.rootfs(this), "usr/bin/node").isFile() ? "有" : "缺";
        String profile = new File(Engine.rootfs(this), "root/.dsh/profiles/web/package.json").isFile() ? "有" : "缺";
        String proot = new File(Engine.prootDir(this), "proot").isFile() ? "有" : "缺";
        String storage = Engine.storageGranted(this) ? "已授权" : "未授权";
        String workspace = Engine.workspaceReady(this) ? "可读写" : "不可用";
        String migration = Engine.migrationImported(this) ? "已导入"
                : (Engine.migrationPack().isFile() ? "存在但未导入" : "无");
        String office = Engine.officeInstalled(this) ? "已安装" : "未安装";
        String service = Engine.state.title + (Engine.state.url != null ? "（已就绪）" : "");
        String text = "环境标记：" + (Engine.installed(this) ? "已安装" : "未安装")
                + "\nNode：" + node
                + "\nDSH 配置：" + profile
                + "\nproot 组件：" + proot
                + "\n存储权限：" + storage
                + "\n/workspace：" + workspace
                + "\n迁移：" + migration
                + "\nOffice：" + office
                + "\n服务：" + service
                + "\n应用版本：" + version()
                + "\ntargetSdk：28（仅侧载）";
        new AlertDialog.Builder(this).setTitle("运行自检").setMessage(text).setPositiveButton("知道了", null).show();
    }

    String version() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    void help() {
        new AlertDialog.Builder(this)
                .setTitle("DSH-Mobile " + version())
                .setMessage("个人自用的本机 DSH 客户端，不是 DeepSeek 官方客户端。\n\n" +
                        "运行环境：DSH 0.3.0-rc.4、Node.js 24、Debian 13（aarch64），用 proot 在 App 私有目录中运行，不依赖 Termux。\n\n" +
                        "首次使用：点“下载运行环境”，从 GitHub 下载约 535 MB 的精简环境（支持断点续传），解压后约 1.6 GB。以后打开会自动启动。\n\n" +
                        "共享目录：需要存储权限。App 只把“内部存储/DSH-Workspace”挂载为 /workspace；其他手机目录不挂载。产出文件写入 /workspace。卸载 App 会删除 App 内的环境、会话和私有文件，共享目录不受影响。\n\n" +
                        "迁移：首次安装环境后会检查 DSH-Workspace/DSH-Mobile/migration/dsh-state.tar.gz 并自动导入旧会话、配置、AGENTS 规则和登录状态。也可以从菜单手动选择迁移包，手动导入会覆盖 App 内现有会话和配置。迁移包内含登录凭据，导入成功后建议自行删除。\n\n" +
                        "登录：在 DSH 页面登录 DeepSeek（跳到系统浏览器完成），或在设置里填 DeepSeek API Key。\n\n" +
                        "Office：精简核心不含 Office 平台组件；菜单里“安装 Office 支持”可下载（约 93 MB），安装会重启 DSH。\n\n" +
                        "语音：朗读和语音输入已启用；首次语音输入会请求麦克风权限。\n\n" +
                        "不可用：浏览器自动化、电脑操作、控制手机其他 App。模型推理需要联网，仍需 DSH 运行在后台时才可用。\n\n" +
                        "targetSdk 28 是为了让 App 能执行私有目录里的 proot/Debian 程序，只能侧载使用。DSH 可以修改它自己的私有环境和 /workspace。")
                .setPositiveButton("知道了", null)
                .show();
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == PACK) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                sendUri(Engine.ACTION_INSTALL, data.getData());
            }
            return;
        }
        if (code == MIGRATE) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                sendUri(Engine.ACTION_MIGRATE, data.getData());
            }
            return;
        }
        if (code == FILES) {
            if (uploadCallback == null) return;
            Uri[] results = null;
            if (result == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    List<Uri> uris = new ArrayList<>();
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        Uri uri = clip.getItemAt(i).getUri();
                        if (uri != null) uris.add(uri);
                    }
                    if (!uris.isEmpty()) results = uris.toArray(new Uri[0]);
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            uploadCallback.onReceiveValue(results);
            uploadCallback = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code == REQ_STORAGE) {
            boolean granted = grants.length > 0;
            for (int g : grants) if (g != PackageManager.PERMISSION_GRANTED) granted = false;
            if (granted) {
                toast("已授予存储权限");
                if (downloadAfterStorage) start(Engine.ACTION_DOWNLOAD);
            } else {
                toast("未授予存储权限；可在菜单中重新授权");
            }
            downloadAfterStorage = false;
        } else if (code == REQ_MIC) {
            PermissionRequest request = pendingPermission;
            pendingPermission = null;
            if (request != null) {
                if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                } else {
                    request.deny();
                }
            }
        }
    }

    void toast(String text) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ui.post(tick);
    }

    @Override
    protected void onStop() {
        ui.removeCallbacks(tick);
        CookieManager.getInstance().flush();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        dispose();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        goBack();
    }

    private void goBack() {
        if (web != null && web.canGoBack()) web.goBack();
        else moveTaskToBack(true);
    }
}
