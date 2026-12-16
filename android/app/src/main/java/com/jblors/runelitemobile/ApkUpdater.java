package com.jblors.runelitemobile;

import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Downloads an update APK directly into app cache (handling GitHub Release cross-host redirects)
 * and builds the native Android package-installer Intent.
 */
final class ApkUpdater {
    private static final String USER_AGENT = "RuneLite-Mobile-Launcher";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final int MAX_REDIRECTS = 8;

    private ApkUpdater() {}

    interface Listener {
        void onProgress(long downloadedBytes, long totalBytes);
        void onComplete(File apkFile);
        void onError(String message);
        void onCancelled();
    }

    static final class DownloadTask {
        private volatile boolean cancelled = false;

        void cancel() {
            cancelled = true;
        }

        boolean isCancelled() {
            return cancelled;
        }
    }

    static Intent installIntent() {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(ApkProvider.uri(), ApkProvider.MIME_APK);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    static DownloadTask download(Context ctx, String urlStr, long expectedSize, Listener listener) {
        Context appCtx = ctx.getApplicationContext();
        DownloadTask task = new DownloadTask();
        Thread t = new Thread(() -> runDownload(appCtx, urlStr, expectedSize, task, listener), "rlm-apk-download");
        t.setDaemon(true);
        t.start();
        return task;
    }

    private static void runDownload(Context ctx, String urlStr, long expectedSize,
                                    DownloadTask task, Listener listener) {
        File dest = ApkProvider.apkFile(ctx);
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        boolean completed = false;
        HttpURLConnection conn = null;
        try {
            if (task.isCancelled()) {
                listener.onCancelled();
                return;
            }
            conn = openFollowingRedirects(urlStr, task);
            if (conn == null) {
                listener.onCancelled();
                return;
            }

            long total = conn.getContentLengthLong();
            if (total <= 0L) total = expectedSize;

            long downloaded = 0L;
            long lastEmit = 0L;
            listener.onProgress(0L, total);

            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (task.isCancelled()) {
                        listener.onCancelled();
                        return;
                    }
                    out.write(buf, 0, n);
                    downloaded += n;
                    long now = System.currentTimeMillis();
                    if (now - lastEmit >= 120L) {
                        lastEmit = now;
                        listener.onProgress(downloaded, total);
                    }
                }
            }

            if (task.isCancelled()) {
                listener.onCancelled();
                return;
            }
            listener.onProgress(downloaded, total > 0L ? total : downloaded);

            if (!isValidApk(part)) {
                throw new IOException("Downloaded file is not a valid APK package.");
            }
            if (dest.exists() && !dest.delete()) {
                throw new IOException("Could not replace previous cached APK.");
            }
            if (!part.renameTo(dest)) {
                throw new IOException("Could not finalize downloaded APK.");
            }
            completed = true;
            listener.onComplete(dest);
        } catch (IOException e) {
            if (task.isCancelled()) {
                listener.onCancelled();
            } else {
                String msg = e.getMessage();
                listener.onError(msg != null && !msg.isEmpty() ? msg : e.getClass().getSimpleName());
            }
        } finally {
            if (conn != null) conn.disconnect();
            if (!completed && part.exists()) part.delete();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String initialUrl, DownloadTask task)
            throws IOException {
        URL current = new URL(initialUrl);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (task.isCancelled()) return null;
            HttpURLConnection conn = (HttpURLConnection) current.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "application/octet-stream");

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location header (HTTP " + code + ")");
                }
                current = new URL(current, loc);
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("Download failed (HTTP " + code + ")");
            }
            return conn;
        }
        throw new IOException("Too many redirects while downloading APK.");
    }

    private static boolean isValidApk(File file) {
        if (file == null || !file.isFile() || file.length() < 1024L) return false;
        byte[] head = new byte[4];
        try (InputStream in = new FileInputStream(file)) {
            int n = in.read(head);
            return n == 4 && head[0] == 0x50 && head[1] == 0x4B && head[2] == 0x03 && head[3] == 0x04;
        } catch (IOException e) {
            return false;
        }
    }
}
