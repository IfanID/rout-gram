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
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Log diagnostik sementara untuk jalur streaming handoff (Rout Gram -> Rout-DM).
 *
 * Folder tujuan dipilih user sekali lewat pemilih folder (SAF) dan izinnya dipersistensi;
 * di dalamnya dibuat subfolder {@link #DIR_NAME} dengan satu berkas tetap. Berkas itu
 * dipakai berulang dan dipotong saat melewati {@link #MAX_BYTES}, jadi tidak pernah
 * menumpuk berkas baru. Sebelum folder dipilih, log sementara masuk ke Downloads.
 *
 * Ditulis lewat MediaStore/SAF supaya bisa dibaca dari luar aplikasi tanpa adb
 * (adb di mesin ini tidak bisa jalan). Hapus kelas ini setelah masalahnya selesai.
 */
public final class HandoffDebugLog {
    private static final String PREFS = "routgram_handoff_log";
    private static final String KEY_TREE = "treeUri";

    // Dua-duanya dipakai sebagai nama folder/berkas di dalam folder pilihan user.
    private static final String DIR_NAME = "RoutGram";
    private static final String FILE_NAME = "routgram-handoff.log";

    private static final long MAX_BYTES = 512 * 1024;

    private static final Object LOCK = new Object();
    private static OutputStream stream;
    private static long written;
    private static Uri document;

    private HandoffDebugLog() {
    }

    public static void log(String message) {
        synchronized (LOCK) {
            try {
                if (stream == null && !open(false)) {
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
                // Biarkan percobaan berikutnya membuka ulang; lokasi bisa saja dicabut user.
                close();
                document = null;
            }
        }
    }

    // Dipanggil aktivitas pengaturan setelah user memilih folder lewat ACTION_OPEN_DOCUMENT_TREE.
    public static void setTreeUri(Uri uri) {
        synchronized (LOCK) {
            close();
            document = null;
            var context = ApplicationLoader.applicationContext;
            if (context == null || uri == null) {
                return;
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_TREE, uri.toString())
                    .apply();
        }
    }

    // Path tujuan dalam bentuk yang bisa dibaca manusia, atau null bila folder belum dipilih.
    public static String describeTarget() {
        var context = ApplicationLoader.applicationContext;
        if (context == null) {
            return null;
        }
        Uri tree = treeUri(context);
        if (tree == null) {
            return null;
        }
        try {
            String id = DocumentsContract.getTreeDocumentId(tree);
            int separator = id.indexOf(':');
            String path = separator < 0 ? id : id.substring(separator + 1);
            return path + "/" + DIR_NAME + "/" + FILE_NAME;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean reopen(boolean truncate) {
        close();
        return open(truncate);
    }

    private static boolean open(boolean truncate) {
        var context = ApplicationLoader.applicationContext;
        if (context == null) {
            return false;
        }
        for (Uri target : candidates(context)) {
            if (writeTo(context, target, truncate)) {
                document = target;
                return true;
            }
        }
        document = null;
        return false;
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

    private static boolean writeTo(Context context, Uri target, boolean truncate) {
        var resolver = context.getContentResolver();
        try {
            long size = truncate ? -1 : sizeOf(resolver, target);
            // Ukuran tak diketahui diperlakukan seperti berkas penuh, supaya tidak membengkak.
            boolean recycle = size < 0 || size >= MAX_BYTES;
            stream = resolver.openOutputStream(target, recycle ? "w" : "wa");
            written = recycle ? 0 : size;
            return stream != null;
        } catch (Exception e) {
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

    // Lokasi utama (folder pilihan user), lalu Downloads sebagai cadangan.
    private static List<Uri> candidates(Context context) {
        if (document != null) {
            return List.of(document);
        }
        var result = new ArrayList<Uri>(2);
        Uri tree = treeUri(context);
        if (tree != null) {
            Uri inTree = resolveInTree(context.getContentResolver(), tree);
            if (inTree != null) {
                result.add(inTree);
            } else {
                FileLog.e("HandoffDebugLog: folder pilihan tidak bisa dipakai, memakai Downloads");
            }
        }
        Uri downloads = resolveInDownloads(context);
        if (downloads != null) {
            result.add(downloads);
        }
        return result;
    }

    private static Uri treeUri(Context context) {
        try {
            String value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TREE, null);
            return value == null ? null : Uri.parse(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static Uri resolveInTree(ContentResolver resolver, Uri tree) {
        try {
            Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            Uri dir = child(resolver, root, DIR_NAME);
            if (dir == null) {
                dir = DocumentsContract.createDocument(resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, DIR_NAME);
            }
            if (dir == null) {
                return null;
            }
            Uri file = child(resolver, dir, FILE_NAME);
            if (file == null) {
                file = DocumentsContract.createDocument(resolver, dir, "text/plain", FILE_NAME);
            }
            return file;
        } catch (Exception e) {
            return null;
        }
    }

    private static Uri child(ContentResolver resolver, Uri parent, String name) {
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
            try (Cursor cursor = resolver.query(children, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                // Provider boleh mengabaikan selection, jadi nama dicocokkan sendiri.
                while (cursor != null && cursor.moveToNext()) {
                    if (name.equals(cursor.getString(1))) {
                        return DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(0));
                    }
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return null;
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
