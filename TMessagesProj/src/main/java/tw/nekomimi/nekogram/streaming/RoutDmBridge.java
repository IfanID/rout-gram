package tw.nekomimi.nekogram.streaming;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;

import org.telegram.messenger.FileLog;

/**
 * Jembatan mengirim unduhan ke aplikasi Rout-DM (AB Download Manager).
 * Berkas Telegram diserahkan sebagai content:// dari MediaStreamingProvider,
 * sehingga Rout-DM membaca byte-nya lewat MTProto tanpa unduh ulang.
 */
public class RoutDmBridge {

    public static final String PACKAGE = "com.rout.dm";
    public static final String DEBUG_PACKAGE = "com.rout.dm.dev";
    private static final String ADD_DOWNLOAD_ACTIVITY = "com.abdownloadmanager.android.pages.add.AddDownloadActivity";

    // Paket Rout-DM yang terpasang (release atau debug), atau null bila tidak ada.
    public static String getInstalledPackage(Context context) {
        if (isPackageInstalled(context, PACKAGE)) {
            return PACKAGE;
        }
        if (isPackageInstalled(context, DEBUG_PACKAGE)) {
            return DEBUG_PACKAGE;
        }
        return null;
    }

    public static boolean isInstalled(Context context) {
        return getInstalledPackage(context) != null;
    }

    private static boolean isPackageInstalled(Context context, String packageName) {
        try {
            context.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public static boolean send(Context context, Uri contentUri, String mimeType) {
        var packageName = getInstalledPackage(context);
        if (packageName == null || contentUri == null) {
            return false;
        }
        try {
            var intent = new Intent(Intent.ACTION_VIEW);
            intent.setComponent(new ComponentName(packageName, ADD_DOWNLOAD_ACTIVITY));
            intent.setDataAndType(contentUri, mimeType);
            // Izin per-URI hanya berlaku untuk data, jadi berkas dikirim lewat setData.
            // Unduhan diselesaikan Rout-DM di service setelah activity penerima selesai,
            // maka izin harus bisa dipersistensi agar byte masih terbaca saat itu.
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }
}
