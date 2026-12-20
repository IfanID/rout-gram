package tw.nekomimi.nekogram.streaming;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.Settings;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;

/**
 * Log diagnostik sementara untuk jalur streaming handoff (Rout Gram -> Rout-Harbor).
 *
 * Berkas utama ada di `Documents/Rout/.log/RoutGram/routgram-handoff.log` dan ditulis
 * lewat {@link File} mentah, sama seperti Rout-Harbor; jalur itu legal hanya setelah user
 * memberi izin "Akses semua berkas" (MANAGE_EXTERNAL_STORAGE), yang diminta lewat
 * {@link #requestAccess} saat handoff. Selama izin belum ada, log sementara masuk ke
 * Downloads lewat MediaStore supaya diagnostik tidak hilang.
 *
 * Berkasnya dipakai berulang. Saat melewati {@link #MAX_BYTES}, isinya dipindah ke
 * {@link #OLD_FILE_NAME} lalu berkas baru dimulai, jadi sesi sebelumnya tidak hilang.
 * Hapus kelas ini setelah masalahnya selesai.
 */
public final class HandoffDebugLog {
    private static final String DIR_PATH = "Rout/.log/RoutGram";
    private static final String FILE_NAME = "routgram-handoff.log";
    private static final String OLD_FILE_NAME = "routgram-handoff.old.log";

    private static final long MAX_BYTES = 512 * 1024;

    /** Kode permintaan layar izin "Akses semua berkas"; pemanggil harus menanganinya. */
    public static final int REQUEST_ACCESS = 30000;

    private static final Object LOCK = new Object();
    private static OutputStream stream;
    private static long written;
    // Jenis tujuan stream yang sedang terbuka, untuk mendeteksi izin yang baru berubah.
    private static boolean streamToDocuments;
    // Permintaan izin hanya sekali per proses supaya tidak muncul di tiap handoff.
    private static boolean accessAsked;
    // Waktu tulis terakhir per kunci, supaya pesan diagnostik berulang tidak membanjiri log.
    private static final HashMap<String, Long> throttleTimes = new HashMap<>();
    // Log ini sering disejajarkan dengan log Rout-Harbor; jam lokal HP dipakai supaya
    // dua berkas itu bisa dibandingkan langsung. Pemakaian hanya di dalam LOCK.
    private static final SimpleDateFormat TIME_FORMAT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private HandoffDebugLog() {
    }

    public static void log(String message) {
        synchronized (LOCK) {
            try {
                if (stream == null && !reopen(false)) {
                    return;
                }
                // Izin bisa dianugerahkan atau dicabut saat app berjalan: pindah tujuan log.
                if (streamToDocuments != hasDocumentsAccess() && !reopen(false)) {
                    return;
                }
                byte[] bytes = (TIME_FORMAT.format(new Date()) + " " + message + '\n').getBytes(StandardCharsets.UTF_8);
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

    /** Menulis pesan berulang paling sering sekali per {@code minIntervalMs} milidetik. */
    public static void logThrottled(String key, long minIntervalMs, String message) {
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            Long last = throttleTimes.get(key);
            if (last != null && now - last < minIntervalMs) {
                return;
            }
            throttleTimes.put(key, now);
        }
        log(message);
    }

    /** true bila izin "Akses semua berkas" sudah diberikan, jadi log masuk ke Documents. */
    public static boolean hasDocumentsAccess() {
        return Environment.isExternalStorageManager();
    }

    /** true bila izin belum diberikan dan belum pernah diminta pada proses ini. */
    public static boolean shouldAskForAccess() {
        return !accessAsked && !hasDocumentsAccess();
    }

    public static void markAccessAsked() {
        accessAsked = true;
    }

    /**
     * Membuka layar izin "Akses semua berkas" milik aplikasi ini. Selama izin belum
     * diberikan, log tetap jatuh ke Downloads dan izinnya bisa dicabut kapan saja.
     *
     * @return true bila layar berhasil dibuka, sehingga pemanggil bisa menunggu hasilnya.
     */
    public static boolean requestAccess(Activity activity) {
        var context = ApplicationLoader.applicationContext;
        if (activity == null || context == null) {
            return false;
        }
        try {
            activity.startActivityForResult(accessIntent(context), REQUEST_ACCESS);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
        }
        try {
            // Sebagian ROM tidak punya layar per-app; jatuh ke daftar umum.
            activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), REQUEST_ACCESS);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private static Intent accessIntent(Context context) {
        var intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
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
            if (recycle) {
                rotateFile(target);
                size = 0;
            }
            stream = new FileOutputStream(target, !recycle);
            streamToDocuments = true;
            written = size;
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            stream = null;
            return false;
        }
    }

    /**
     * Menggeser log berjalan ke {@link #OLD_FILE_NAME} supaya sesi lama masih bisa dibaca,
     * lalu berkas baru dibuat oleh pemanggil. Berkas .old sebelumnya ditimpa agar di
     * folder itu tetap hanya ada dua berkas log.
     */
    private static void rotateFile(File target) {
        File previous = new File(target.getParentFile(), OLD_FILE_NAME);
        //noinspection ResultOfMethodCallIgnored
        previous.delete();
        //noinspection ResultOfMethodCallIgnored
        target.renameTo(previous);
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
            if (recycle) {
                target = rotateInDownloads(context, target);
                if (target == null) {
                    stream = null;
                    return false;
                }
                size = 0;
            }
            stream = resolver.openOutputStream(target, recycle ? "w" : "wa");
            streamToDocuments = false;
            written = size;
            return stream != null;
        } catch (Exception e) {
            FileLog.e(e);
            stream = null;
            return false;
        }
    }

    /**
     * Versi MediaStore dari {@link #rotateFile}: entri berjalan dinamai ulang menjadi
     * {@link #OLD_FILE_NAME}, lalu entri baru dibuat untuk log berikutnya.
     *
     * @return URI entri baru, atau null bila penggeseran gagal.
     */
    private static Uri rotateInDownloads(Context context, Uri target) {
        var resolver = context.getContentResolver();
        var collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        // Buang entri .old sebelumnya supaya namanya bebas dipakai lagi.
        try (Cursor cursor = resolver.query(collection, new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + " = ?", new String[]{OLD_FILE_NAME}, null)) {
            while (cursor != null && cursor.moveToNext()) {
                resolver.delete(ContentUris.withAppendedId(collection, cursor.getLong(0)), null, null);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        var rename = new ContentValues();
        rename.put(MediaStore.MediaColumns.DISPLAY_NAME, OLD_FILE_NAME);
        try {
            if (resolver.update(target, rename, null, null) <= 0) {
                return null;
            }
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
        return insertInDownloads(context);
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
        return insertInDownloads(context);
    }

    private static Uri insertInDownloads(Context context) {
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        try {
            return context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }
}
