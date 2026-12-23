package ink.dsh.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.system.Os;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.io.input.CountingInputStream;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Owns the private Debian rootfs, proot, the DSH process, the first-run
 * download of the runtime environment, and the import of the migration pack.
 */
public final class Engine extends Service {
    static final String ACTION_START = "ink.dsh.mobile.START";
    static final String ACTION_STOP = "ink.dsh.mobile.STOP";
    static final String ACTION_RESTART = "ink.dsh.mobile.RESTART";
    static final String ACTION_INSTALL = "ink.dsh.mobile.INSTALL";
    static final String ACTION_DOWNLOAD = "ink.dsh.mobile.DOWNLOAD";
    static final String ACTION_OFFICE = "ink.dsh.mobile.OFFICE";
    static final String ACTION_MIGRATE = "ink.dsh.mobile.MIGRATE";
    static final String CHANNEL = "dsh-engine";
    static final int NOTIFY = 11;

    static final String RELEASE_BASE =
            "https://github.com/Alpha000000001/dsh-mobile/releases/latest/download/";
    static final String MANIFEST_NAME = "dsh-mobile-manifest.json";
    static final String SHARED_NAME = "DSH-Workspace";
    static final String WORKSPACE_PATH = "DSH-Mobile/migration/dsh-state.tar.gz";
    static final String OFFICE_DIR =
            "usr/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/libreoffice-kit-linux-arm64-glibc";

    static final class Status {
        final String title;
        final String detail;
        final String url;
        final int progress;
        final boolean needsEnv;

        Status(String title, String detail, String url, int progress, boolean needsEnv) {
            this.title = title;
            this.detail = detail;
            this.url = url;
            this.progress = progress;
            this.needsEnv = needsEnv;
        }

        Status(String title, String detail, int progress, boolean needsEnv) {
            this(title, detail, null, progress, needsEnv);
        }
    }

    static volatile Status state = new Status("准备启动", "正在准备本机环境", null, 0, false);

    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private volatile Process child;
    private volatile int epoch;
    private volatile boolean live;
    private PowerManager.WakeLock wake;
    private NotificationManager notifications;

    static File rootfs(Context c) {
        return new File(c.getFilesDir(), "rootfs");
    }

    static File prootDir(Context c) {
        return new File(c.getFilesDir(), "proot");
    }

    static File readyFile(Context c) {
        return new File(c.getFilesDir(), ".dsh-env-ready");
    }

    static File migrationMarker(Context c) {
        return new File(c.getFilesDir(), ".dsh-migration-imported");
    }

    static File sharedWorkspace() {
        return new File(Environment.getExternalStorageDirectory(), SHARED_NAME);
    }

    static File migrationPack() {
        return new File(sharedWorkspace(), WORKSPACE_PATH);
    }

    static boolean installed(Context c) {
        File marker = readyFile(c);
        if (!marker.isFile()) return false;
        try {
            String version = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8).trim();
            if (!"v2".equals(version)) return false;
        } catch (Throwable ignored) {
            return false;
        }
        return new File(rootfs(c), "usr/bin/node").isFile()
                && new File(rootfs(c), "root/.dsh/profiles/web/package.json").isFile();
    }

    static boolean officeInstalled(Context c) {
        return new File(rootfs(c), OFFICE_DIR).isDirectory();
    }

    static boolean migrationImported(Context c) {
        return migrationMarker(c).isFile();
    }

    static boolean storageGranted(Context c) {
        return c.checkSelfPermission("android.permission.READ_EXTERNAL_STORAGE")
                == PackageManager.PERMISSION_GRANTED
                && c.checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE")
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean workspaceReady(Context c) {
        File dir = sharedWorkspace();
        return dir.isDirectory() && dir.canRead() && dir.canWrite();
    }

    static void markNeedsEnv() {
        state = new Status("准备首次使用",
                "首次启动会从 GitHub 下载约 535 MB 的精简运行环境（DSH 0.3.0-rc.4、Node.js 24、Debian 13），"
                        + "解压后约 1.6 GB。点击“下载运行环境”开始；可断点续传。",
                null, -1, true);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "DSH-Mobile 本机服务",
                NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        notifications.createNotificationChannel(channel);
        PowerManager pm = getSystemService(PowerManager.class);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DSH:engine");
        wake.setReferenceCounted(false);
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, Engine.class).setAction(ACTION_STOP);
        PendingIntent end = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.mark)
                .setContentTitle("DSH-Mobile")
                .setContentText(state.title)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pending)
                .addAction(new Notification.Action.Builder((Icon) null, "停止", end).build())
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void beginForeground(String title, String detail, int progress) {
        halt();
        live = true;
        acquireWake();
        state = new Status(title, detail, null, progress, false);
        startForeground(NOTIFY, notification());
    }

    @Override
    public synchronized int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            halt();
            releaseWake();
            state = new Status("服务已停止", "私有环境、运行环境和已保存的会话仍保留在本机", null, -1, false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (ACTION_DOWNLOAD.equals(action)) {
            if (installed(this)) {
                state = new Status("运行环境已安装", "如需重新下载，请先清除 App 数据", null, -1, false);
                try { notifications.notify(NOTIFY, notification()); } catch (Throwable ignored) {}
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (live) return START_NOT_STICKY;
            beginForeground("下载运行环境", "正在连接 GitHub…", 1);
            final int gen = epoch;
            work.execute(() -> {
                try {
                    installEnvFromNetwork(gen);
                    if (gen != epoch) return;
                    ensureProot();
                    maybeImportMigration(gen, false);
                    if (gen != epoch) return;
                    runServer(gen);
                } catch (Throwable t) {
                    fail(gen, "下载或安装环境失败", readable(t));
                }
            });
            return START_NOT_STICKY;
        }

        if (ACTION_OFFICE.equals(action)) {
            if (!installed(this)) {
                markNeedsEnv();
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (officeInstalled(this)) {
                state = new Status("Office 支持已安装", "无需重复安装", null, -1, false);
                try { notifications.notify(NOTIFY, notification()); } catch (Throwable ignored) {}
                return START_NOT_STICKY;
            }
            beginForeground("安装 Office 支持", "正在连接 GitHub…", 1);
            final int gen = epoch;
            work.execute(() -> {
                try {
                    installOffice(gen);
                    if (gen != epoch) return;
                    ensureProot();
                    runServer(gen);
                } catch (Throwable t) {
                    fail(gen, "安装 Office 支持失败", readable(t));
                }
            });
            return START_NOT_STICKY;
        }

        if (ACTION_MIGRATE.equals(action)) {
            Uri uri = intent == null ? null : intent.getData();
            if (!installed(this)) {
                markNeedsEnv();
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (uri == null) {
                fail(epoch, "导入迁移包失败", "没有选择迁移包文件");
                return START_NOT_STICKY;
            }
            beginForeground("导入迁移数据", "正在读取迁移包…", 1);
            final int gen = epoch;
            work.execute(() -> {
                try {
                    importMigrationUri(uri, gen);
                    if (gen != epoch) return;
                    ensureProot();
                    runServer(gen);
                } catch (Throwable t) {
                    fail(gen, "导入迁移包失败", readable(t));
                }
            });
            return START_NOT_STICKY;
        }

        if (ACTION_INSTALL.equals(action)) {
            Uri uri = intent == null ? null : intent.getData();
            if (uri == null) {
                markNeedsEnv();
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (installed(this)) {
                state = new Status("运行环境已安装", "如需重新安装，请先清除 App 数据", null, -1, false);
                try { notifications.notify(NOTIFY, notification()); } catch (Throwable ignored) {}
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (live) return START_NOT_STICKY;
            beginForeground("安装本机环境", "正在读取环境包…", 1);
            final int gen = epoch;
            work.execute(() -> {
                try {
                    installEnvFromUri(uri, gen);
                    if (gen != epoch) return;
                    ensureProot();
                    maybeImportMigration(gen, false);
                    if (gen != epoch) return;
                    runServer(gen);
                } catch (Throwable t) {
                    fail(gen, "安装环境失败", readable(t));
                }
            });
            return START_NOT_STICKY;
        }

        if (!installed(this)) {
            markNeedsEnv();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (live && !ACTION_RESTART.equals(action)) return START_STICKY;

        beginForeground("启动 DSH", "正在准备私有 Debian 环境", 0);
        final int gen = epoch;
        work.execute(() -> {
            try {
                ensureProot();
                maybeImportMigration(gen, true);
                if (gen != epoch) return;
                runServer(gen);
            } catch (Throwable t) {
                fail(gen, "启动失败", readable(t));
            }
        });
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        halt();
        releaseWake();
        work.shutdownNow();
        super.onDestroy();
    }

    private synchronized void halt() {
        epoch++;
        live = false;
        Process p = child;
        child = null;
        if (p != null && p.isAlive()) {
            p.destroy();
            Thread killer = new Thread(() -> {
                try { Thread.sleep(2500); } catch (InterruptedException e) { return; }
                if (p.isAlive()) p.destroyForcibly();
            }, "dsh-kill");
            killer.setDaemon(true);
            killer.start();
        }
        releaseWake();
    }

    private void acquireWake() {
        if (wake != null && !wake.isHeld()) wake.acquire();
    }

    private void releaseWake() {
        if (wake != null && wake.isHeld()) wake.release();
    }

    private void report(int gen, Status next) {
        if (gen != epoch) return;
        state = next;
        try { notifications.notify(NOTIFY, notification()); } catch (Throwable ignored) {}
    }

    private void fail(int gen, String title, String detail) {
        if (gen != epoch) return;
        state = new Status(title, detail, null, -1, !installed(this));
        live = false;
        halt();
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
        stopSelf();
    }

    private static String readable(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    private static String readText(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void deleteTree(File file) throws IOException {
        if (file == null || !file.exists() && !Files.isSymbolicLink(file.toPath())) return;
        Path path = file.toPath();
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path);
            return;
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            List<Path> paths = new ArrayList<>();
            try (java.util.stream.Stream<Path> stream = Files.walk(path)) {
                stream.forEach(paths::add);
            }
            paths.sort(Comparator.reverseOrder());
            for (Path p : paths) Files.deleteIfExists(p);
        } else {
            Files.deleteIfExists(path);
        }
    }

    private static long sizeOf(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int index = c.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !c.isNull(index)) return c.getLong(index);
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    // ------------------------------------------------------------------
    // Manifest + downloads
    // ------------------------------------------------------------------

    private static final class Asset {
        String file;
        String sha256;
        long size;
    }

    private Asset fetchAsset(String key, int gen) throws Exception {
        report(gen, new Status("连接 GitHub", "正在读取环境清单…", 1, false));
        String text = httpGetString(RELEASE_BASE + MANIFEST_NAME);
        JSONObject o = new JSONObject(text).getJSONObject(key);
        Asset a = new Asset();
        a.file = o.getString("file");
        a.sha256 = o.getString("sha256");
        a.size = o.optLong("size", -1);
        if (a.file.isEmpty() || a.file.contains("/") || a.file.contains("..")) {
            throw new IOException("环境清单中的文件名无效");
        }
        if (a.sha256.isEmpty()) throw new IOException("环境清单缺少 SHA-256");
        return a;
    }

    private static String httpGetString(String url) throws Exception {
        HttpURLConnection c = open(url, null);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > 1024 * 1024) throw new IOException("环境清单过大");
                }
                return out.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String range) throws IOException {
        String current = url;
        for (int i = 0; i < 10; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "DSH-Mobile/1.0");
            if (range != null) c.setRequestProperty("Range", "bytes=" + range);
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = c.getHeaderField("Location");
                c.disconnect();
                if (location == null) throw new IOException("GitHub 重定向缺少地址");
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return c;
        }
        throw new IOException("重定向次数过多");
    }

    private static String mb(long bytes, long total) {
        if (total > 0) {
            return String.format(Locale.ROOT, "%.0f / %.0f MB", bytes / 1048576.0, total / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0);
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 131072)) {
            byte[] buf = new byte[131072];
            int n;
            while ((n = in.read(buf)) != -1) digest.update(buf, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    private File download(Asset asset, String title, int p0, int p1, int gen) throws Exception {
        File part = new File(getFilesDir(), asset.file + ".part");
        File meta = new File(getFilesDir(), asset.file + ".meta");
        File out = new File(getFilesDir(), asset.file);
        long existing = 0;
        try {
            if (part.isFile() && meta.isFile()) {
                String saved = new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8).trim();
                if (saved.equalsIgnoreCase(asset.sha256)) existing = part.length();
                else Files.deleteIfExists(part.toPath());
            }
        } catch (Throwable ignored) {}
        if (existing <= 0) {
            Files.deleteIfExists(part.toPath());
            Files.write(meta.toPath(), asset.sha256.getBytes(StandardCharsets.UTF_8));
        }

        HttpURLConnection c = open(RELEASE_BASE + asset.file, existing > 0 ? existing + "-" : null);
        try {
            int code = c.getResponseCode();
            boolean append;
            if (code == 206) {
                append = true;
            } else if (code == 200) {
                append = false;
                existing = 0;
            } else if (code == 416) {
                Files.deleteIfExists(part.toPath());
                Files.deleteIfExists(meta.toPath());
                throw new IOException("续传已失效，请重试");
            } else {
                throw new IOException("下载失败（HTTP " + code + "）");
            }
            long remaining = c.getContentLengthLong();
            long total = asset.size > 0 ? asset.size : (remaining > 0 ? existing + remaining : -1);
            report(gen, new Status(title, "已下载 " + mb(existing, total), p0, false));
            long done = existing;
            long lastReport = 0;
            try (InputStream in = new BufferedInputStream(c.getInputStream(), 131072);
                 FileOutputStream os = new FileOutputStream(part, append)) {
                byte[] buf = new byte[131072];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (gen != epoch) throw new InterruptedException();
                    os.write(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (total > 0 && now - lastReport > 400) {
                        lastReport = now;
                        int p = p0 + (int) ((p1 - p0) * Math.min(1.0, (double) done / total));
                        report(gen, new Status(title, "已下载 " + mb(done, total), p, false));
                    }
                }
            }
            if (total > 0 && done != total) {
                throw new IOException("下载不完整，已保留断点，请重试");
            }
            report(gen, new Status(title, "正在校验文件…", p1, false));
            String actual = sha256(part);
            if (!actual.equalsIgnoreCase(asset.sha256)) {
                Files.deleteIfExists(part.toPath());
                throw new IOException("文件校验失败（SHA-256 不匹配）");
            }
            Files.move(part.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(meta.toPath());
            return out;
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------
    // Installation / extraction
    // ------------------------------------------------------------------

    private void installEnvFromNetwork(int gen) throws Exception {
        Asset env = fetchAsset("env", gen);
        File out = new File(getFilesDir(), env.file);
        File tar = null;
        try {
            if (out.isFile() && sha256(out).equalsIgnoreCase(env.sha256)) tar = out;
        } catch (Throwable ignored) {}
        if (tar == null) tar = download(env, "下载运行环境", 1, 80, gen);
        installEnvFile(tar, gen);
        try { Files.deleteIfExists(tar.toPath()); } catch (Throwable ignored) {
        }
    }

    private void installEnvFromUri(Uri uri, int gen) throws Exception {
        ContentResolver resolver = getContentResolver();
        long total = sizeOf(resolver, uri);
        File root = prepareRootfsForInstall();
        try (InputStream raw = resolver.openInputStream(uri)) {
            if (raw == null) throw new IOException("无法打开环境包");
            extractArchive(raw, total, root, gen, "安装本机环境", 1, 95);
        } catch (Throwable t) {
            try { deleteTree(root); } catch (Throwable ignored) {}
            throw t;
        }
        finishEnvInstall(gen);
    }

    private void installEnvFile(File tar, int gen) throws Exception {
        long total = tar.length();
        File root = prepareRootfsForInstall();
        try (InputStream raw = new FileInputStream(tar)) {
            extractArchive(raw, total, root, gen, "安装本机环境", 80, 95);
        } catch (Throwable t) {
            try { deleteTree(root); } catch (Throwable ignored) {}
            throw t;
        }
        finishEnvInstall(gen);
    }

    private File prepareRootfsForInstall() throws IOException {
        File root = rootfs(this);
        File marker = readyFile(this);
        //noinspection ResultOfMethodCallIgnored
        marker.delete();
        if (root.exists()) deleteTree(root);
        if (getFilesDir().getUsableSpace() < 2600L * 1024 * 1024) {
            throw new IOException("可用空间不足，请至少预留 2.6 GB");
        }
        if (!root.mkdirs()) throw new IOException("无法创建私有环境目录");
        return root;
    }

    private void finishEnvInstall(int gen) throws IOException {
        File root = rootfs(this);
        File tmp = new File(root, "tmp");
        File l2s = new File(root, ".l2s");
        File workspace = new File(root, "workspace");
        if (!tmp.isDirectory() && !tmp.mkdirs()) throw new IOException("无法创建临时目录");
        if (!l2s.isDirectory() && !l2s.mkdirs()) throw new IOException("无法创建链接映射目录");
        if (!workspace.isDirectory() && !workspace.mkdirs()) throw new IOException("无法创建 /workspace 挂载点");
        try {
            Os.chmod(new File(root, "root/.dsh").getPath(), 0700);
            Os.chmod(tmp.getPath(), 01777);
        } catch (Throwable ignored) {}
        if (!new File(root, "usr/bin/node").isFile()) throw new IOException("环境包缺少 Node 运行时");
        if (!new File(root, "root/.dsh/profiles/web/package.json").isFile()) throw new IOException("环境包缺少 DSH 配置");
        try (FileOutputStream markerOut = new FileOutputStream(readyFile(this))) {
            markerOut.write("v2\n".getBytes(StandardCharsets.UTF_8));
        }
        report(gen, new Status("启动 DSH", "运行环境已就绪", null, 96, false));
    }

    private void installOffice(int gen) throws Exception {
        Asset office = fetchAsset("office", gen);
        File tar = download(office, "下载 Office 支持", 1, 70, gen);
        try {
            File root = rootfs(this);
            try (InputStream raw = new FileInputStream(tar)) {
                extractArchive(raw, tar.length(), root, gen, "安装 Office 支持", 70, 95);
            }
            if (!new File(root, OFFICE_DIR).isDirectory()) {
                throw new IOException("Office 包内容不完整");
            }
            report(gen, new Status("启动 DSH", "Office 支持已安装，正在重启 DSH", null, 96, false));
        } finally {
            try { Files.deleteIfExists(tar.toPath()); } catch (Throwable ignored) {}
        }
    }

    private boolean hasSessions() {
        File dir = new File(rootfs(this), "root/.dsh/sessions");
        File[] files = dir.listFiles();
        return files != null && files.length > 0;
    }

    private boolean maybeImportMigration(int gen, boolean onlyIfFresh) throws Exception {
        if (migrationImported(this)) return false;
        File pack = migrationPack();
        if (!pack.isFile()) return false;
        if (onlyIfFresh && hasSessions()) return false;
        report(gen, new Status("导入迁移数据", "正在恢复历史会话、配置与登录状态…", 20, false));
        try (InputStream raw = new FileInputStream(pack)) {
            extractArchive(raw, pack.length(), rootfs(this), gen, "导入迁移数据", 20, 92);
        }
        try { Os.chmod(new File(rootfs(this), "root/.dsh").getPath(), 0700); } catch (Throwable ignored) {}
        //noinspection ResultOfMethodCallIgnored
        migrationMarker(this).createNewFile();
        report(gen, new Status("启动 DSH", "迁移数据已导入", null, 96, false));
        return true;
    }

    private void importMigrationUri(Uri uri, int gen) throws Exception {
        ContentResolver resolver = getContentResolver();
        long total = sizeOf(resolver, uri);
        report(gen, new Status("导入迁移数据", "正在读取迁移包…", 1, false));
        try (InputStream raw = resolver.openInputStream(uri)) {
            if (raw == null) throw new IOException("无法打开迁移包");
            extractArchive(raw, total, rootfs(this), gen, "导入迁移数据", 1, 92);
        }
        try { Os.chmod(new File(rootfs(this), "root/.dsh").getPath(), 0700); } catch (Throwable ignored) {}
        //noinspection ResultOfMethodCallIgnored
        migrationMarker(this).createNewFile();
        report(gen, new Status("启动 DSH", "迁移数据已导入", null, 96, false));
    }

    private void extractArchive(InputStream raw, long total, File root, int gen, String title,
                               int p0, int p1) throws Exception {
        long lastTime = 0;
        long lastBytes = -1;
        boolean reachedEnd = false;
        try (CountingInputStream count = new CountingInputStream(new BufferedInputStream(raw, 131072));
             GzipCompressorInputStream gzip = new GzipCompressorInputStream(count);
             TarArchiveInputStream tar = new TarArchiveInputStream(gzip)) {
            List<File> dirs = new ArrayList<>();
            List<Integer> modes = new ArrayList<>();
            TarArchiveEntry entry;
            while ((entry = tar.getNextTarEntry()) != null) {
                if (gen != epoch) throw new InterruptedException();
                String name = entry.getName().replace('\\', '/');
                while (name.startsWith("./")) name = name.substring(2);
                if (name.isEmpty() || name.equals(".")) continue;
                if (name.startsWith("/") || name.contains("../")) throw new IOException("压缩包包含非法路径");
                File target = new File(root, name);
                String base = root.getCanonicalPath() + File.separator;
                if (!target.getCanonicalPath().startsWith(base)) throw new IOException("压缩包路径越界");
                int mode = entry.getMode() & 0777;

                if (entry.isDirectory()) {
                    if (!target.isDirectory() && !target.mkdirs()) throw new IOException("无法创建目录");
                    dirs.add(target);
                    modes.add(mode == 0 ? 0755 : mode);
                } else if (entry.isSymbolicLink()) {
                    File parent = target.getParentFile();
                    if (parent != null) parent.mkdirs();
                    Files.deleteIfExists(target.toPath());
                    Files.createSymbolicLink(target.toPath(), Paths.get(entry.getLinkName()));
                } else if (entry.isLink()) {
                    File parent = target.getParentFile();
                    if (parent != null) parent.mkdirs();
                    File link = new File(root, entry.getLinkName());
                    if (!link.getCanonicalPath().startsWith(base)) throw new IOException("压缩包硬链接越界");
                    try {
                        Files.deleteIfExists(target.toPath());
                        Files.createLink(target.toPath(), link.toPath());
                    } catch (Throwable linkError) {
                        if (link.isFile()) Files.copy(link.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                } else if (entry.isFile()) {
                    File parent = target.getParentFile();
                    if (parent != null) parent.mkdirs();
                    Files.copy(tar, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    if (mode != 0) Os.chmod(target.getPath(), mode);
                } else {
                    continue;
                }

                long now = System.currentTimeMillis();
                if (total > 0 && (now - lastTime > 400 || count.getByteCount() - lastBytes > total / 100)) {
                    lastTime = now;
                    lastBytes = count.getByteCount();
                    int progress = p0 + (int) ((p1 - p0) * Math.min(1.0, (double) count.getByteCount() / total));
                    report(gen, new Status(title, "正在解压…", progress, false));
                }
                reachedEnd = true;
            }
            reachedEnd = true;
            for (int i = dirs.size() - 1; i >= 0; i--) {
                try { Os.chmod(dirs.get(i).getPath(), modes.get(i)); } catch (Throwable ignored) {}
            }
        }
        if (!reachedEnd) throw new IOException("压缩包为空或无法解压");
    }

    // ------------------------------------------------------------------
    // proot + DSH
    // ------------------------------------------------------------------

    private void ensureProot() throws IOException {
        File dir = prootDir(this);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建 proot 目录");
        String[] assets = {"proot", "loader", "libtalloc.so.2", "libandroid-shmem.so"};
        for (String name : assets) {
            File out = new File(dir, name);
            try (InputStream in = getAssets().open("proot/" + name);
                 OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
            }
            try { Os.chmod(out.getPath(), 0755); } catch (Throwable ignored) {}
        }
        File root = rootfs(this);
        new File(root, ".l2s").mkdirs();
        new File(root, "dev/shm").mkdirs();
        new File(root, "workspace").mkdirs();
        new File(getFilesDir(), "shm").mkdirs();
        new File(getCacheDir(), "proot-tmp").mkdirs();
    }

    private void runServer(int gen) throws Exception {
        File root = rootfs(this);
        File pd = prootDir(this);
        File tmp = new File(getCacheDir(), "proot-tmp");
        File shm = new File(getFilesDir(), "shm");
        tmp.mkdirs();
        shm.mkdirs();
        new File(root, ".l2s").mkdirs();
        new File(root, "workspace").mkdirs();
        new File(root, "root/DSH WEB版").mkdirs();

        File shared = sharedWorkspace();
        if (!shared.isDirectory()) {
            try { shared.mkdirs(); } catch (Throwable ignored) {}
        }
        boolean bindShared = shared.isDirectory();

        String proot = new File(pd, "proot").getAbsolutePath();
        String loader = new File(pd, "loader").getAbsolutePath();
        List<String> cmd = new ArrayList<>();
        cmd.add(proot);
        cmd.add("--kill-on-exit");
        cmd.add("--link2symlink");
        cmd.add("--sysvipc");
        cmd.add("-L");
        cmd.add("--change-id=0:0");
        cmd.add("--rootfs=" + root.getAbsolutePath());
        cmd.add("--cwd=/root/DSH WEB版");
        cmd.add("--bind=/proc");
        cmd.add("--bind=/dev");
        cmd.add("--bind=/sys");
        cmd.add("--bind=/dev/urandom:/dev/random");
        cmd.add("--bind=" + shm.getAbsolutePath() + ":/dev/shm");
        if (bindShared) cmd.add("--bind=" + shared.getAbsolutePath() + ":/workspace");
        cmd.add("/usr/bin/env");
        cmd.add("-u"); cmd.add("LD_LIBRARY_PATH");
        cmd.add("-u"); cmd.add("PROOT_LOADER");
        cmd.add("-u"); cmd.add("PROOT_TMP_DIR");
        cmd.add("-u"); cmd.add("PROOT_L2S_DIR");
        cmd.add("HOME=/root");
        cmd.add("USER=root");
        cmd.add("LOGNAME=root");
        cmd.add("DSH_HOME=/root/.dsh");
        cmd.add("DSH_PROFILE=web");
        cmd.add("DSH_PROFILE_DIR=/root/.dsh/profiles/web");
        cmd.add("SHELL=/bin/bash");
        cmd.add("LANG=C.UTF-8");
        cmd.add("LC_ALL=C.UTF-8");
        cmd.add("TERM=xterm-256color");
        cmd.add("TMPDIR=/tmp");
        cmd.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        cmd.add("/usr/bin/node");
        cmd.add("--expose-internals");
        cmd.add("/usr/lib/node_modules/@deepseek-ai/dsh/lib/bin.js");
        cmd.add("web");
        cmd.add("--no-open");
        cmd.add("--port");
        cmd.add("0");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        env.put("LD_LIBRARY_PATH", pd.getAbsolutePath() + ":/system/lib64:/system/lib:/vendor/lib64:/vendor/lib");
        env.put("PROOT_LOADER", loader);
        env.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
        env.put("PROOT_L2S_DIR", new File(root, ".l2s").getAbsolutePath());
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("HOME", getFilesDir().getAbsolutePath());
        pb.redirectErrorStream(true);
        pb.directory(root);

        Process p = pb.start();
        synchronized (this) {
            if (gen != epoch) {
                p.destroyForcibly();
                return;
            }
            child = p;
        }

        AtomicBoolean ready = new AtomicBoolean(false);
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(180000); } catch (InterruptedException e) { return; }
            if (!ready.get() && gen == epoch && p.isAlive()) p.destroyForcibly();
        }, "dsh-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        Pattern endpoint = Pattern.compile("dsh web: (http://127\\.0\\.0\\.1:\\d+/\\?token=[A-Za-z0-9_\\-]+)");
        boolean reached = false;
        String tail = "";
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (gen != epoch) break;
                if (!reached) {
                    Matcher match = endpoint.matcher(line);
                    if (match.find()) {
                        reached = true;
                        ready.set(true);
                        report(gen, new Status("本机运行中", "", match.group(1), 100, false));
                    } else if (!line.isEmpty()) {
                        tail = line.length() > 600 ? line.substring(0, 600) : line;
                    }
                }
            }
        }
        watchdog.interrupt();
        if (gen != epoch) return;

        synchronized (this) {
            if (child == p) child = null;
        }
        if (!live) return;
        live = false;
        releaseWake();
        String title = reached ? "服务已中断" : "启动失败";
        String detail = reached
                ? "DSH 进程已退出，可从菜单重新启动"
                : ("DSH 未能启动" + (tail.isEmpty() ? "" : " · " + tail));
        report(gen, new Status(title, detail, null, -1, !installed(this)));
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
        stopSelf();
    }
}
