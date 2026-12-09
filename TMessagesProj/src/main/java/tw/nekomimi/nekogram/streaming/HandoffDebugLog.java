package tw.nekomimi.nekogram.streaming;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.telegram.messenger.ApplicationLoader;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Log diagnostik sementara untuk jalur streaming handoff (Rout Gram -> Rout-DM).
 *
 * Ditulis ke Downloads publik lewat MediaStore supaya bisa dibaca dari luar aplikasi
 * tanpa adb (adb di mesin ini tidak bisa jalan). Hapus kelas ini setelah masalahnya selesai.
 */
public final class HandoffDebugLog {
    private static final Object LOCK = new Object();
    private static final int MAX_CHARS = 256 * 1024;

    private static final StringBuilder buffer = new StringBuilder();
    private static OutputStream stream;

    private HandoffDebugLog() {
    }

    public static void log(String message) {
        synchronized (LOCK) {
            try {
                if (stream == null) {
                    open();
                }
                if (stream == null) {
                    return;
                }
                String line = message + '\n';
                buffer.append(line);
                if (buffer.length() > MAX_CHARS) {
                    buffer.delete(0, buffer.length() - MAX_CHARS);
                }
                stream.write(line.getBytes(StandardCharsets.UTF_8));
                stream.flush();
            } catch (Exception ignored) {
            }
        }
    }

    private static void open() {
        var context = ApplicationLoader.applicationContext;
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        try {
            var resolver = context.getContentResolver();
            var values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "routgram-handoff.log");
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target != null) {
                stream = resolver.openOutputStream(target, "w");
            }
        } catch (Exception ignored) {
            stream = null;
        }
    }
}
