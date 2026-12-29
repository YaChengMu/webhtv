package com.fongmi.android.tv.utils;

import com.fongmi.android.tv.App;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.google.common.net.HttpHeaders;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Request;
import okhttp3.Response;

public class Download {

    private static final AtomicLong TEMP_SEQ = new AtomicLong();

    private final File file;
    private final String url;
    private Callback callback;
    private Future<?> future;
    private Map<String, String> headers;
    private String tag;
    private boolean resume;
    private volatile boolean canceled;
    private volatile boolean paused;

    public static Download create(String url, File file) {
        return new Download(GithubProxy.apply(url), file);
    }

    public static Download create(String url, Map<String, String> headers, File file) {
        return new Download(GithubProxy.apply(url), file).headers(headers);
    }

    public Download(String url, File file) {
        this.tag = url;
        this.url = url;
        this.file = file;
    }

    public Download tag(String tag) {
        this.tag = tag;
        return this;
    }

    public Download headers(Map<String, String> headers) {
        this.headers = headers;
        return this;
    }

    /**
     * 开启斷點續傳，續傳時會帶上 Range 請求頭並以追加方式寫入。
     */
    public Download resume(boolean resume) {
        this.resume = resume;
        return this;
    }

    public File get() {
        doInBackground();
        return file;
    }

    public void start(Callback callback) {
        this.callback = callback;
        this.canceled = false;
        this.paused = false;
        future = Task.submit(this::doInBackground);
    }

    public Download cancel() {
        canceled = true;
        if (future != null) future.cancel(true);
        OkHttp.cancel(tag);
        future = null;
        return this;
    }

    /**
     * 暫停下載並保留已下載的檔案內容，後續可搭配 resume(true) 續傳。
     */
    public Download pause() {
        paused = true;
        if (future != null) future.cancel(true);
        OkHttp.cancel(tag);
        future = null;
        return this;
    }

    public boolean isPaused() {
        return paused;
    }

    private File tempFile() {
        File parent = file.getParentFile();
        String name = file.getName() + ".tmp." + Thread.currentThread().getId() + "." + TEMP_SEQ.incrementAndGet();
        return parent == null ? new File(name) : new File(parent, name);
    }

    public static void moveAtomically(File source, File target) throws IOException {
        moveAtomically(source, target, isWindowsOs());
    }

    static void moveAtomically(File source, File target, boolean allowReadOnlyTargetFallback) throws IOException {
        if (source == null || !source.exists()) throw new IOException("Source file missing: " + source);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Failed to create parent directory: " + parent);
        }
        try {
            moveOnce(source, target);
        } catch (AccessDeniedException e) {
            if (!allowReadOnlyTargetFallback) throw e;
            // Windows NTFS refuses replacing a read-only target; Android/Linux POSIX rename(2)
            // replaces the directory entry without ever mutating an open read-only DEX inode.
            if (target.exists()) target.setWritable(true);
            moveOnce(source, target);
        }
    }

    static boolean isWindowsOs() {
        return isWindowsOs(System.getProperty("os.name"));
    }

    static boolean isWindowsOs(String osName) {
        return osName != null && osName.trim().toLowerCase(Locale.ROOT).startsWith("win");
    }

    private static void moveOnce(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void doInBackground() {
        // 续传模式直接写入目标文件，暂停时保留已下载的进度供下次续传；
        // 普通下载写入临时文件，成功后再原子替换，避免失败/取消破坏已有文件。
        File temp = resume ? file : tempFile();
        long start = resume && file.exists() ? file.length() : 0;
        SpiderDebug.log("download", "doInBackground url=%s fileLen=%s resume=%s", url, start, resume);
        try (Response res = newCall(start).execute()) {
            if (!res.isSuccessful()) throw new IOException("Download failed: HTTP " + res.code());
            if (res.body() == null) throw new IOException("Download failed: empty response");
            boolean append = start > 0 && res.code() == 206;
            long length = getLength(res);
            if (append && length > 0) length += start;
            long offset = append ? start : 0;
            SpiderDebug.log("download", "response code=%s append=%s length=%s offset=%s", res.code(), append, length, offset);
            boolean completed = download(res.body().byteStream(), length, offset, temp);
            if (paused) return;
            if (!completed || canceled || Thread.currentThread().isInterrupted()) {
                Path.clear(temp);
                if (callback == null) throw new InterruptedIOException("Download canceled");
                return;
            }
            if (temp != file) moveAtomically(temp, file);
            if (callback != null) App.post(() -> {
                if (!canceled) callback.success(file);
            });
        } catch (Exception e) {
            if (paused) return;
            Path.clear(temp);
            if (canceled || isCanceled(e)) {
                if (callback == null) throw new RuntimeException("Download canceled", e instanceof InterruptedIOException ? e : new InterruptedIOException("Download canceled"));
                return;
            }
            if (callback != null) App.post(() -> callback.error(e.getMessage()));
            else throw new RuntimeException(e.getMessage(), e);
        }
    }

    private okhttp3.Call newCall(long start) {
        Request.Builder builder = new Request.Builder().url(url).tag(tag);
        if (headers != null) for (Map.Entry<String, String> entry : headers.entrySet()) builder.addHeader(entry.getKey(), entry.getValue());
        if (start > 0) builder.addHeader(HttpHeaders.RANGE, "bytes=" + start + "-");
        return OkHttp.client().newCall(builder.build());
    }

    private boolean download(InputStream is, long length, long offset, File target) throws IOException {
        // 續傳（offset>0 且檔案已存在）時絕對不能清空已下載內容：Path.create 會刪除已存在的檔案，
        // 導致 seek(offset) 寫入後檔案前 offset 位元組變成 0 空洞 → 檔案損壞無法播放。
        // 因此續傳直接以 "rw" 模式開啟（不截斷）；僅首次（offset==0）或檔案不存在時清空重建。
        if (offset == 0 || !target.exists()) {
            Path.clear(target);
            Path.create(target);
        }
        SpiderDebug.log("download", "download() file=%s offset=%s fileLenBefore=%s", target.getName(), offset, target.length());
        try (BufferedInputStream input = new BufferedInputStream(is); RandomAccessFile os = new RandomAccessFile(target, "rw")) {
            if (offset > 0) os.seek(offset);
            else os.setLength(0);
            byte[] buffer = new byte[16384];
            int readBytes;
            int lastProgress = -1;
            long totalBytes = offset;
            long startTime = System.currentTimeMillis();
            long lastNotifyTime = startTime;
            long lastNotifyBytes = offset;
            long begin = offset;
            if (callback != null) App.post(() -> callback.progress(length > 0 ? (int) (begin * 100.0 / length) : -1, begin, length, 0, 0));
            while ((readBytes = input.read(buffer)) != -1) {
                if (canceled || paused || Thread.currentThread().isInterrupted()) return false;
                totalBytes += readBytes;
                os.write(buffer, 0, readBytes);
                if (callback == null) continue;
                long now = System.currentTimeMillis();
                int progress = length > 0 ? (int) (totalBytes * 100.0 / length) : -1;
                boolean shouldNotify = progress != lastProgress || now - lastNotifyTime >= 1000;
                if (!shouldNotify) continue;
                long deltaTime = Math.max(1, now - lastNotifyTime);
                long speed = (totalBytes - lastNotifyBytes) * 1000 / deltaTime;
                long elapsed = now - startTime;
                lastProgress = progress;
                lastNotifyTime = now;
                lastNotifyBytes = totalBytes;
                long bytes = totalBytes;
                long total = length;
                App.post(() -> callback.progress(progress, bytes, total, speed, elapsed));
            }
            if (canceled || paused) return false;
            if (length > 0 && totalBytes != length) throw new IOException("Download incomplete");
            return true;
        }
    }

    private boolean isCanceled(Exception e) {
        if (Thread.currentThread().isInterrupted()) return true;
        if (e instanceof SocketTimeoutException || e.getCause() instanceof SocketTimeoutException) return false;
        if (e instanceof InterruptedIOException || e.getCause() instanceof InterruptedIOException) return true;
        String message = e.getMessage();
        return "Canceled".equals(message) || "Socket closed".equals(message);
    }

    private long getLength(Response res) {
        try {
            String header = res.header(HttpHeaders.CONTENT_LENGTH);
            return header != null ? Long.parseLong(header) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    public interface Callback {

        void progress(int progress);

        default void progress(int progress, long bytes, long total, long speed, long elapsed) {
            progress(progress);
        }

        void error(String msg);

        void success(File file);
    }
}
