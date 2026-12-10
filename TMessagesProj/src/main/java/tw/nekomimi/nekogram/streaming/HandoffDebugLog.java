package tw.nekomimi.nekogram.streaming;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Log diagnostik sementara untuk jalur streaming handoff (Rout Gram -> Rout-DM).
 *
 * Berkas utama ada di `Documents/Rout/.log/RoutGram/routgram-handoff.log` dan ditulis
 * lewat {@link File} mentah, sama seperti Rout-DM; jalur itu legal hanya setelah user
 * memberi izin "Akses semua berkas" (MANAGE_EXTERNAL_STORAGE). Selama izin belum ada,
 * log sementara masuk ke Downloads lewat MediaStore supaya diagnostik tidak hilang.
 *
 * Berkasnya dipakai berulang dan dipotong saat melewati {@link #MAX_BYTES}, jadi tidak
 * pernah menumpuk berkas baru. Hapus kelas ini setelah masalahnya selesai.
 */
public final class HandoffDebugLog {
    private static final String DIR_PATH = "Rout/.log/RoutGram";
    private static final String FILE_NAME = "routgram-handoff.log";
    private static final String PATH_LABEL = Environment.DIRECTORY_DOCUMENTS + "/" + DIR_PATH + "/" + FILE_NAME;

    private static final long MAX_BYTES = 512 * 1024;

    private static final Object LOCK = new Object();
    private static OutputStream stream;
    private static long written;

    private HandoffDebugLog() {
    }

    public static void log(String message) {
        synchronized (LOCK) {
            try {
                if (stream == null && !reopen(false)) {
                    return;
                }
                byte[] bytes = (message + '\n').getBytes(StandardCharsets.UTF_8);
                if (written + bytes.length > MAX_BYTES && !reopen(true)) {
                    return;
                }
                stream.write(bytes);
                stream.flush();
                written += bytes.length;
            } catch (Exception e) {
                // Biarkan percobaan berikutnya membuka ulang; izin bisa saja dicabut user.
                close();
            }
        }
    }

    /** true bila izin "Akses semua berkas" sudah diberikan, jadi log masuk ke Documents. */
    public static boolean hasDocumentsAccess() {
        return Environment.isExternalStorageManager();
    }

    /** Path log yang benar-benar dipakai, dalam bentuk yang bisa dibaca manusia. */
    public static String describeTarget() {
        return hasDocumentsAccess() ? PATH_LABEL : null;
    }

    private static boolean reopen(boolean truncate) {
        close();
        var context = ApplicationLoader.applicationContext;
        if (context == null) {
            return false;
        }
        File target = documentsTarget();
        if (target != null) {
            return openFile(target, truncate);
        }
        return openDownloads(context, truncate);
    }

    private static void close() {
        if (stream != null) {
            try {
                stream.close();
            } catch (Exception ignored) {
            }
            stream = null;
        }
    }

    private static File documentsTarget() {
        if (!hasDocumentsAccess()) {
            return null;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), DIR_PATH);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return null;
        }
        return new File(dir, FILE_NAME);
    }

    private static boolean openFile(File target, boolean truncate) {
        try {
            long size = truncate ? -1 : target.length();
            // Ukuran tak terbaca diperlakukan seperti berkas penuh, supaya tidak membengkak.
            boolean recycle = size < 0 || size >= MAX_BYTES;
            stream = new FileOutputStream(target, !recycle);
            written = recycle ? 0 : size;
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            stream = null;
            return false;
        }
    }

    private static boolean openDownloads(Context context, boolean truncate) {
        Uri target = resolveInDownloads(context);
        if (target == null) {
            return false;
        }
        var resolver = context.getContentResolver();
        try {
            long size = truncate ? -1 : sizeOf(resolver, target);
            boolean recycle = size < 0 || size >= MAX_BYTES;
            stream = resolver.openOutputStream(target, recycle ? "w" : "wa");
            written = recycle ? 0 : size;
            return stream != null;
        } catch (Exception e) {
            FileLog.e(e);
            stream = null;
            return false;
        }
    }

    private static long sizeOf(ContentResolver resolver, Uri target) {
        try (ParcelFileDescriptor descriptor = resolver.openFileDescriptor(target, "r")) {
            return descriptor == null ? -1 : descriptor.getStatSize();
        } catch (Exception e) {
            return -1;
        }
    }

    private static Uri resolveInDownloads(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return null;
        }
        var resolver = context.getContentResolver();
        var collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        // Pakai ulang entri lama supaya tiap sesi tidak menumpuk berkas baru di Downloads.
        try (Cursor cursor = resolver.query(collection, new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                new String[]{FILE_NAME + "%"},
                MediaStore.MediaColumns._ID + " DESC")) {
            if (cursor != null && cursor.moveToFirst()) {
                return ContentUris.withAppendedId(collection, cursor.getLong(0));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        try {
            return resolver.insert(collection, values);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }
}
