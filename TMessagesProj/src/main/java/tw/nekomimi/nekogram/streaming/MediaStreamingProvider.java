package tw.nekomimi.nekogram.streaming;

import android.app.Activity;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FileStreamLoadOperation;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

import tw.nekomimi.nekogram.NekoConfig;

public class MediaStreamingProvider extends ContentProvider {

    private HandlerThread callbackThread;
    private Handler callbackHandler;
    private StorageManager storageManager;

    @Override
    public boolean onCreate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return true;
        }
        var context = getContext();
        if (context == null) {
            return false;
        }
        storageManager = context.getSystemService(StorageManager.class);
        callbackThread = new HandlerThread("MediaStreamingProvider");
        callbackThread.start();
        callbackHandler = new Handler(callbackThread.getLooper());
        return true;
    }

    @Override
    public void shutdown() {
        if (callbackThread != null) {
            callbackThread.quit();
            callbackThread = null;
            callbackHandler = null;
        }
    }

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        String[] columns;
        if (projection == null || projection.length == 0) {
            columns = new String[]{
                    OpenableColumns.DISPLAY_NAME,
                    OpenableColumns.SIZE,
            };
        } else {
            columns = projection;
        }

        var row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            switch (columns[i]) {
                case OpenableColumns.DISPLAY_NAME:
                    row[i] = uri.getQueryParameter("name");
                    break;
                case OpenableColumns.SIZE:
                    var size = uri.getQueryParameter("size");
                    row[i] = size == null ? null : Long.parseLong(size);
                    break;
                default:
                    row[i] = null;
            }
        }

        var cursor = new MatrixCursor(columns, 1);
        cursor.addRow(row);
        return cursor;
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        return getMimeFromUri(uri);
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        return null;
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }

    @Nullable
    @Override
    public String[] getStreamTypes(@NonNull Uri uri, @NonNull String mimeTypeFilter) {
        if (mimeTypeFilter.startsWith("*/") || mimeTypeFilter.startsWith("video/")) {
            return new String[]{getMimeFromUri(uri)};
        }
        return null;
    }

    private static String getMimeFromUri(Uri uri) {
        var mime = uri.getQueryParameter("mime");
        return mime == null ? "video/mp4" : mime;
    }

    // Android bisa menghidupkan proses hanya untuk melayani provider ini, dan provider
    // bisa menerima panggilan sebelum ApplicationLoader.onCreate selesai. Tunggu latch
    // itu lalu jalankan init penuh, sama seperti NotificationImageProvider; tanpa ini
    // FileLoader bisa memanggil native sebelum library-nya dimuat.
    private static void ensureAppInitialized() {
        try {
            // Jangan menunggu selamanya: kalau init gagal, lebih baik gagal cepat
            // supaya Rout-Harbor menampilkan galat daripada menggantung di "menghubungkan".
            if (!ApplicationLoader.countDownLatch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Aplikasi belum siap untuk streaming");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Menunggu init aplikasi terputus", e);
        }
        ApplicationLoader.postInitApplication();
    }

    // Rout-Harbor mengabari keadaan unduhan supaya pengambilan byte di sini ikut berhenti/lanjut.
    @Nullable
    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        if (arg != null) {
            ensureAppInitialized();
            var uri = Uri.parse(arg);
            var accountParam = uri.getQueryParameter("account");
            if (accountParam != null) {
                var document = buildDocumentFromUri(uri);
                if (document != null) {
                    var fileLoader = FileLoader.getInstance(Utilities.parseInt(accountParam));
                    switch (method) {
                        case "pause": {
                            // Kabari stream supaya pembacaan yang menunggu byte berhenti dulu,
                            // baru operasi prefetch-nya dijeda.
                            FileStreamLoadOperation.setHandoffPaused(document.id, true);
                            FileStreamLoadOperation.abortHandoffReads(document.id);
                            var operation = fileLoader.getLoadOperation(document);
                            if (operation != null) {
                                operation.pause();
                            }
                            break;
                        }
                        case "resume": {
                            FileStreamLoadOperation.setHandoffPaused(document.id, false);
                            var operation = fileLoader.getLoadOperation(document);
                            if (operation != null && operation.isFailedOrCanceled()) {
                                // Operasi lama sudah mati; buang agar Rout-Harbor yang menyambung
                                // ulang membuat operasi baru, bukan menunggu operasi mati.
                                fileLoader.cancelLoadFile(document, true);
                                operation = null;
                            }
                            if (operation != null) {
                                operation.start();
                            }
                            break;
                        }
                        case "cancel": {
                            // Unduhan Rout-Harbor dibatalkan: hentikan prefetch lalu buang salinan cache di sini.
                            FileStreamLoadOperation.setHandoffPaused(document.id, false);
                            FileStreamLoadOperation.abortHandoffReads(document.id);
                            fileLoader.cancelLoadFile(document, true);
                            fileLoader.deleteHandoffCache(document);
                            break;
                        }
                        case "completed": {
                            // Unduhan Rout-Harbor selesai: tidak perlu prefetch lagi, buang salinan cache.
                            FileStreamLoadOperation.setHandoffPaused(document.id, false);
                            fileLoader.deleteHandoffCache(document);
                            break;
                        }
                    }
                }
            }
        }
        return Bundle.EMPTY;
    }

    // Rekonstruksi dokumen dari parameter URI, sama seperti FileStreamLoadOperation.open().
    private static TLRPC.Document buildDocumentFromUri(Uri uri) {
        try {
            var document = new TLRPC.TL_document();
            document.access_hash = Utilities.parseLong(uri.getQueryParameter("hash"));
            document.id = Utilities.parseLong(uri.getQueryParameter("id"));
            document.size = Utilities.parseLong(uri.getQueryParameter("size"));
            document.dc_id = Utilities.parseInt(uri.getQueryParameter("dc"));
            document.mime_type = uri.getQueryParameter("mime");
            document.file_reference = Utilities.hexToBytes(uri.getQueryParameter("reference"));
            var filename = new TLRPC.TL_documentAttributeFilename();
            filename.file_name = uri.getQueryParameter("name");
            document.attributes.add(filename);
            return document;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    // Penanda build jalur handoff. versionCode APK debug selalu sama (7407), jadi log
    // tidak bisa membedakan APK lama dan baru dari situ. Tanda ini dicatat sekali per
    // proses, saat handoff pertama dibuka, supaya jelas build mana yang melayani Rout-Harbor.
    private static final String TANDA_BUILD = "handoff-baca-tunggu+rotasi-1+baca-penuh+prioritas-tunggu+lookahead-1+ulang-macet-10s";
    private static boolean tandaBuildDicatat;

    @Nullable
    @Override
    public ParcelFileDescriptor openFile(@NonNull Uri uri, @NonNull String mode) throws FileNotFoundException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return null;
        }
        if (!"r".equals(mode)) {
            throw new SecurityException("Can only open files for read");
        }
        if (!tandaBuildDicatat) {
            tandaBuildDicatat = true;
            HandoffDebugLog.log("penanda build=" + TANDA_BUILD + " paket=" + uri.getAuthority());
        }
        var localPath = uri.getQueryParameter("local");
        if (localPath != null) {
            // Berkas sudah ada di perangkat, jadi dibaca langsung tanpa MTProto.
            return ParcelFileDescriptor.open(new File(localPath), ParcelFileDescriptor.MODE_READ_ONLY);
        }
        // Android bisa menyalakan ulang proses hanya untuk melayani permintaan content:// ini,
        // tanpa pernah membuka UI. Karena itu ImageLoader (pemilik folder media FileLoader) bisa
        // belum dibuat dan streaming gagal dengan NPE. Pastikan init penuh sebelum stream dibuka.
        ensureAppInitialized();
        ImageLoader.getInstance();
        var callback = new StreamingProxyFileDescriptorCallback(uri);
        try {
            return storageManager.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, callbackHandler);
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to open file");
        }
    }

    // Publik agar Rout-Harbor bisa membaca berkas Telegram yang sama lewat grant izin per-URI.
    @Nullable
    @RequiresApi(api = Build.VERSION_CODES.O)
    public static Uri getStreamingUri(int currentAccount, TLRPC.Document document, Object parent) {
        return getStreamingUri(currentAccount, document, parent, false);
    }

    // handoff=true menandai stream yang diserahkan ke aplikasi luar (Rout-Harbor): tanpa progress di chat.
    @Nullable
    @RequiresApi(api = Build.VERSION_CODES.O)
    public static Uri getStreamingUri(int currentAccount, TLRPC.Document document, Object parent, boolean handoff) {
        var uri = FileStreamLoadOperation.prepareUri(currentAccount, document, parent);
        if (uri == null) {
            return null;
        }

        var filename = FileLoader.getDocumentFileName(document);
        var builder = uri.buildUpon();
        builder.scheme("content");
        builder.authority(ApplicationLoader.getApplicationId() + ".streaming");
        builder.path(filename);

        if ("file".equals(uri.getScheme())) {
            // Berkas sudah ada di perangkat: sajikan dari disk, bukan lewat MTProto.
            var path = uri.getPath();
            var file = path == null ? null : new File(path);
            if (file == null || !file.exists()) {
                return null;
            }
            builder.appendQueryParameter("local", file.getAbsolutePath());
            builder.appendQueryParameter("size", Long.toString(file.length()));
            builder.appendQueryParameter("name", filename);
            builder.appendQueryParameter("mime", document.mime_type != null ? document.mime_type : "application/octet-stream");
            return builder.build();
        }
        if (!"tg".equals(uri.getScheme())) {
            return null;
        }
        if (handoff) {
            builder.appendQueryParameter("handoff", "1");
            String handoffParent = handoffParentOf(currentAccount, parent);
            if (handoffParent != null) {
                // Identitas pesan ikut di URI: pemetaan rid hanya hidup di memori, jadi
                // setelah proses Rout Gram mati induknya hilang dan file_reference yang
                // kedaluwarsa tidak bisa disegarkan. Rout-Harbor menyimpan URI ini lama.
                builder.appendQueryParameter("parent", handoffParent);
            }
        }

        return builder.build();
    }

    // Format "sent_<channel>_<messageId>_<accessHash>" sudah dipahami FileRefController:
    // ia meminta ulang pesan itu lalu mengambil file_reference baru untuk lokasi berkas
    // yang sama. access_hash ikut disimpan supaya permintaan ulang tetap bisa dilakukan
    // setelah proses Rout Gram dimulai ulang, ketika kanal belum termuat ke memori.
    // Sengaja tidak memakai bentuk 5 medan milik FileLoader supaya metadata pesan tidak
    // tercatat untuk berkas cache handoff di basis data jalur unduhan.
    private static String handoffParentOf(int currentAccount, Object parent) {
        if (!(parent instanceof MessageObject)) {
            return null;
        }
        MessageObject message = (MessageObject) parent;
        long channelId = message.getChannelId();
        long accessHash = 0;
        if (channelId != 0) {
            var chat = MessagesController.getInstance(currentAccount).getChat(channelId);
            if (chat != null) {
                accessHash = chat.access_hash;
            }
        }
        return "sent_" + channelId + "_" + message.getRealId() + "_" + accessHash;
    }

    public static boolean openForStreaming(Activity activity, int currentAccount, TLRPC.Document document, Object parent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || NekoConfig.forceHttpStreaming) {
            return MediaStreamingServer.openForStreaming(activity, currentAccount, document, parent);
        }
        var uri = getStreamingUri(currentAccount, document, parent);
        if (uri == null) {
            return false;
        }
        var intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, document.mime_type);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        activity.startActivityForResult(intent, 500);
        return true;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @OptIn(markerClass = UnstableApi.class)
    private static class StreamingProxyFileDescriptorCallback extends ProxyFileDescriptorCallback {
        private long size;
        private final DataSource dataSource;
        private final DataSpec.Builder dataSpecBuilder;
        // Pembacaan Rout-Harbor hampir selalu berurutan, jadi sumber dibiarkan terbuka dan
        // hanya dibuka ulang saat posisinya melompat. Tanpa ini setiap 8 KB melakukan
        // open/close yang menunggu antrean FileLoader, dan unduhan jadi sangat lambat.
        private boolean sourceOpened;
        private long nextReadOffset;
        // Byte yang benar-benar disalurkan ke Rout-Harbor, dicatat sekali per detik per
        // koneksi. Pembaca Rout-Harbor bisa berhenti meminta tanpa jejak di sisinya,
        // sedangkan di sini byte yang keluar selalu terlihat.
        private final String berkas;
        private long terakhirLogSalur;
        private long totalDisalur;
        // Batas satu panggilan baca menunggu byte sebelum menyerah ke Rout-Harbor. Cukup panjang
        // supaya sinyal jelek tidak berubah jadi galat, tapi tetap berbatas supaya pembacaan
        // tidak menggantung selamanya kalau sumbernya benar-benar macet.
        private static final long TUNGGU_BACA_MAKS_MS = 20_000L;

        public StreamingProxyFileDescriptorCallback(Uri uri) {
            berkas = uri.getPath();
            var tgUri = uri.buildUpon().scheme("tg").build();
            dataSource = new FileStreamLoadOperation();
            dataSpecBuilder = new DataSpec.Builder().setUri(tgUri);
            // Ukuran sudah dikirim di parameter URI, jadi tidak perlu membuka stream
            // (dan menunggu byte pertama MTProto) hanya untuk mengetahui panjang berkas.
            // Tanpa ini openFileDescriptor di Rout-Harbor menggantung di status "menghubungkan".
            long parsedSize;
            try {
                parsedSize = Long.parseLong(uri.getQueryParameter("size"));
            } catch (Exception e) {
                parsedSize = 0;
            }
            size = parsedSize;
        }

        private void openSourceAt(long offset) throws IOException {
            // Panjang dibiarkan tak terbatas supaya satu pembukaan sumber bisa melayani
            // banyak pembacaan berurutan.
            dataSpecBuilder.setPosition(offset);
            dataSpecBuilder.setLength(C.LENGTH_UNSET);
            dataSource.open(dataSpecBuilder.build());
            sourceOpened = true;
            nextReadOffset = offset;
            HandoffDebugLog.log("buka sumber offset=" + offset);
        }

        private void closeSource() {
            if (!sourceOpened) {
                return;
            }
            sourceOpened = false;
            try {
                dataSource.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public int onRead(long offset, int size, byte[] data) throws ErrnoException {
            try {
                if (!sourceOpened) {
                    openSourceAt(offset);
                } else if (offset != nextReadOffset) {
                    // Rout-Harbor melanjutkan dari posisi lain: sumber lama tidak cocok lagi.
                    closeSource();
                    openSourceAt(offset);
                }
                // Pembaca meminta byte di offset tertentu. Sumber bisa belum punya byte itu
                // (unduhan Telegram menyusul). Daripada melempar galat yang memaksa Rout-Harbor
                // membongkar sambungan, tunggu di sini; sumber dibiarkan terbuka supaya
                // FileStreamLoadOperation tetap menerima notifikasi byte baru.
                //
                // Balasan wajib tepat sebesar yang diminta, kecuali benar-benar sudah di ujung
                // berkas (kontrak ProxyFileDescriptorCallback). Balasan pendek di tengah berkas
                // dibaca kernel sebagai akhir berkas lalu memotong ukuran inode penyedia; setelah
                // itu pembacaan di offset tersebut balik kosong dan Rout-Harbor melapor
                // "unexpected end of file" padahal unduhannya belum selesai. Karena itu sisa
                // permintaan dibaca ulang di sini sampai penuh, bukan dikembalikan pendek.
                int terkumpul = 0;
                long batasTunggu = System.currentTimeMillis() + TUNGGU_BACA_MAKS_MS;
                while (true) {
                    var bytesRead = dataSource.read(data, terkumpul, size - terkumpul);
                    if (bytesRead > 0) {
                        terkumpul += bytesRead;
                        nextReadOffset = offset + terkumpul;
                        totalDisalur += bytesRead;
                        var sekarang = System.currentTimeMillis();
                        if (sekarang - terakhirLogSalur >= 1000) {
                            terakhirLogSalur = sekarang;
                            HandoffDebugLog.log("salur berkas=" + berkas + " offset=" + offset
                                    + " hasil=" + bytesRead + " terkumpul=" + terkumpul
                                    + " minta=" + size + " total=" + totalDisalur);
                        }
                        if (terkumpul == size) {
                            // Penuh sesuai permintaan: inilah balasan yang benar untuk pembaca.
                            return terkumpul;
                        }
                        if (this.size > 0 && offset + terkumpul >= this.size) {
                            // Ujung berkas yang sebenarnya; balasan pendek di sini sah.
                            HandoffDebugLog.logThrottled("onReadAkhir " + berkas, 1000,
                                    "onRead berhenti di ujung berkas offset=" + offset
                                            + " terkumpul=" + terkumpul + " minta=" + size);
                            closeSource();
                            return terkumpul;
                        }
                        continue;
                    }
                    boolean ujungNyata = this.size > 0
                            ? offset + terkumpul >= this.size
                            : bytesRead == C.RESULT_END_OF_INPUT;
                    if (ujungNyata) {
                        if (terkumpul > 0) {
                            closeSource();
                            return terkumpul;
                        }
                        // Berkas benar-benar habis di ujungnya; beri tahu pembaca supaya berhenti.
                        HandoffDebugLog.logThrottled("onReadAkhir " + berkas, 1000,
                                "onRead habis di ujung berkas offset=" + offset);
                        closeSource();
                        return 0;
                    }
                    if (System.currentTimeMillis() >= batasTunggu) {
                        // Jaring pengaman: jangan menggantung satu pembacaan tanpa batas. Setelah
                        // batas ini, serahkan ke Rout-Harbor supaya jadwal ulangnya yang bekerja.
                        // Balasan galat tidak memotong inode, beda dengan balasan pendek.
                        HandoffDebugLog.logThrottled("onReadSibuk " + berkas, 1000,
                                "onRead belum penuh offset=" + offset + " terkumpul=" + terkumpul
                                        + " minta=" + size + " hasil=" + bytesRead);
                        closeSource();
                        throw new ErrnoException("onRead", OsConstants.EAGAIN);
                    }
                    HandoffDebugLog.logThrottled("onReadTunggu " + berkas, 1000,
                            "onRead tunggu byte offset=" + offset + " terkumpul=" + terkumpul
                                    + " minta=" + size + " hasil=" + bytesRead);
                    try {
                        // Sumber tetap terbuka: membuka ulang tiap jeda membuang status stream
                        // dan memicu buka-tutup descriptor berulang.
                        Thread.sleep(100L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new ErrnoException("onRead", OsConstants.EINTR);
                    }
                }
            } catch (IOException e) {
                // Pembacaan bisa sengaja diputus (pause) atau gagal; tutup dulu agar
                // berkas cache dan file descriptor tidak bocor, lalu lapor galat.
                closeSource();
                // Pause bersifat rutin dan bisa terpanggil sangat sering; jangan
                // membanjiri log (internal maupun diagnostik) dengan pesan yang sama.
                if (!"handoff paused".equals(e.getMessage())) {
                    FileLog.e(e);
                    HandoffDebugLog.log("onRead IOException offset=" + offset + " pesan=" + e.getMessage());
                }
                // Kode errno dibedakan per penyebab supaya Rout-Harbor bisa membedakan
                // "operasi mati", "pause", dan galat lain tanpa perlu logcat.
                throw new ErrnoException("onRead", errnoFor(e));
            }
        }

        private static int errnoFor(IOException e) {
            var message = e.getMessage();
            if (message == null) {
                return OsConstants.EIO;
            }
            if (message.contains("paused")) {
                return OsConstants.EINTR;
            }
            if (message.contains("gagal") || message.contains("tidak tersedia")) {
                return OsConstants.EIO;
            }
            return OsConstants.ECONNRESET;
        }

        @Override
        public int onWrite(long offset, int size, byte[] data) throws ErrnoException {
            throw new ErrnoException("onWrite", OsConstants.EOPNOTSUPP);
        }

        @Override
        public void onFsync() {

        }

        @Override
        public long onGetSize() {
            return size;
        }

        @Override
        public void onRelease() {
            closeSource();
        }
    }
}
