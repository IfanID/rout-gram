/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;


import static androidx.media3.common.util.Assertions.checkNotNull;
import static androidx.media3.common.util.Util.castNonNull;

import android.net.Uri;

import androidx.annotation.Nullable;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import org.telegram.tgnet.TLRPC;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import tw.nekomimi.nekogram.streaming.HandoffDebugLog;

@OptIn(markerClass = UnstableApi.class)
public class FileStreamLoadOperation implements DataSource, FileLoadOperationStream {

    public static final ConcurrentHashMap<Long, FileStreamLoadOperation> allStreams = new ConcurrentHashMap<>();

    // Dokumen handoff (Rout-Harbor) yang sedang dijeda: pembacaan berikutnya harus gagal
    // cepat, karena Rout-Harbor memang sedang tidak menunggu byte.
    private static final ConcurrentHashMap<Long, Boolean> handoffPaused = new ConcurrentHashMap<>();

    private FileLoadOperation loadOperation;

    private Uri uri;
    private long bytesRemaining;
    private long bytesTransferred;
    private long requestedLength;
    private boolean opened;
    private long currentOffset;
    private volatile CountDownLatch countDownLatch;
    private RandomAccessFile file;
    private TLRPC.Document document;
    private Object parentObject;
    private int currentAccount;
    File currentFile;
    // Stream ini melayani aplikasi luar (Rout-Harbor), jadi tidak boleh memunculkan progress di chat.
    private boolean handoff;
    // Jumlah pemulihan operasi mati di sesi baca ini. Dibatasi supaya satu panggilan baca
    // tidak menggantung tanpa batas dan perintah pause/hapus dari Rout-Harbor tetap sempat
    // ditangani. Hitungannya direset begitu ada byte yang benar-benar terbaca, jadi
    // angkanya hanya menghitung kegagalan beruntun tanpa kemajuan.
    private int handoffRecoveryCount;
    private static final int MAX_HANDOFF_RECOVERIES = 15;
    // Offset yang sudah diminta prioritas selama menunggu. Menandai prioritas tiap 2 detik
    // membuat FileLoadOperation membatalkan lalu mengulang request di depan terus-menerus.
    private long priorityWaitOffset = -1;
    // Pemulihan permintaan handoff yang macet tanpa byte baru.
    private static final long HANDOFF_STALL_MS = 15000;
    private static final int MAX_HANDOFF_STALL_RETRIES = 3;
    private long handoffWaitOffset = -1;
    private long handoffWaitSince;
    private int handoffStallRetries;

    private static final ConcurrentHashMap<Long, Integer> priorityMap = new ConcurrentHashMap<>();

    public FileStreamLoadOperation() {
        this.isNetwork = true;
        this.listeners = new ArrayList<>(/* initialCapacity= */ 1);
    }

    @Deprecated
    public FileStreamLoadOperation(@Nullable TransferListener listener) {
        this();
        if (listener != null) {
            addTransferListener(listener);
        }
    }

    public static int getStreamPrioriy(TLRPC.Document document) {
        if (document == null) {
            return FileLoader.PRIORITY_HIGH;
        }
        Integer integer = priorityMap.get(document.id);
        if (integer == null) {
            return FileLoader.PRIORITY_HIGH;
        }
        return integer;
    }

    // Rout-Harbor mengabari pause/lanjut. Selagi dijeda, pembacaan berikutnya diputus
    // cepat supaya Rout-Harbor tak menunggu byte yang memang tidak akan dikirim.
    public static void setHandoffPaused(long documentId, boolean paused) {
        if (paused) {
            handoffPaused.put(documentId, Boolean.TRUE);
        } else {
            handoffPaused.remove(documentId);
        }
    }

    // Membangunkan pembacaan yang sedang menunggu byte. Tanpa ini, pembacaan
    // menggantung di await() dan Rout-Harbor tidak pernah selesai berhenti.
    public static void abortHandoffReads(long documentId) {
        FileStreamLoadOperation stream = allStreams.get(documentId);
        if (stream == null || !stream.handoff) {
            return;
        }
        CountDownLatch latch = stream.countDownLatch;
        stream.countDownLatch = null;
        if (latch != null) {
            latch.countDown();
        }
    }

    private void throwIfHandoffPaused() throws IOException {
        if (handoff && handoffPaused.containsKey(document.id)) {
            throw new IOException("handoff paused");
        }
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        uri = dataSpec.uri;
        transferInitializing(dataSpec);
        currentAccount = Utilities.parseInt(uri.getQueryParameter("account"));
        handoff = "1".equals(uri.getQueryParameter("handoff"));
        String handoffParent = handoff ? uri.getQueryParameter("parent") : null;
        if (handoffParent != null) {
            // Induk dibawa sebagai data di URI, jadi tetap ada walau proses Rout Gram
            // sudah mati dan pemetaan rid-nya ikut hilang; FileRefController mengenali
            // format "sent_..." dan bisa meminta ulang pesannya untuk reference baru.
            parentObject = handoffParent;
        } else {
            parentObject = FileLoader.getInstance(currentAccount).getParentObject(Utilities.parseInt(uri.getQueryParameter("rid")));
        }
        document = new TLRPC.TL_document();
        document.access_hash = Utilities.parseLong(uri.getQueryParameter("hash"));
        document.id = Utilities.parseLong(uri.getQueryParameter("id"));
        document.size = Utilities.parseLong(uri.getQueryParameter("size"));
        document.dc_id = Utilities.parseInt(uri.getQueryParameter("dc"));
        document.mime_type = uri.getQueryParameter("mime");
        document.file_reference = Utilities.hexToBytes(uri.getQueryParameter("reference"));
        TLRPC.TL_documentAttributeFilename filename = new TLRPC.TL_documentAttributeFilename();
        filename.file_name = uri.getQueryParameter("name");
        document.attributes.add(filename);
        if (document.mime_type.startsWith("video")) {
            document.attributes.add(new TLRPC.TL_documentAttributeVideo());
        } else if (document.mime_type.startsWith("audio")) {
            document.attributes.add(new TLRPC.TL_documentAttributeAudio());
        }
        if (handoff && parentObject == null) {
            // URI lama (tanpa parameter parent) masih bisa datang dari Rout-Harbor: tanpa
            // induk, file_reference yang kedaluwarsa tidak bisa disegarkan. Catat saja.
            HandoffDebugLog.log("induk pesan tidak ditemukan, offset=" + dataSpec.position + " id=" + document.id);
        }
        if (handoff && handoffPaused.containsKey(document.id)) {
            throw new IOException("handoff paused");
        }
        allStreams.put(document.id, this);
        currentOffset = dataSpec.position;
        requestedLength = dataSpec.length;
        priorityWaitOffset = -1;
        loadOperation = startStreamLoad(currentOffset, false);
        bytesTransferred = 0;
        bytesRemaining = document.size - dataSpec.position;
        if (requestedLength != C.LENGTH_UNSET) {
            bytesRemaining = Math.min(bytesRemaining, requestedLength - bytesTransferred);
        }
        opened = true;
        transferStarted(dataSpec);
        if (loadOperation != null) {
            currentFile = loadOperation.getCurrentFile();
            if (currentFile != null) {
                try {
                    file = new RandomAccessFile(currentFile, "r");
                    file.seek(currentOffset);
                    if (loadOperation.isFinished()) {
                        isNetwork = false;
                        bytesRemaining = currentFile.length() - currentOffset;
                        if (requestedLength != C.LENGTH_UNSET) {
                            bytesRemaining = Math.min(bytesRemaining, requestedLength - bytesTransferred);
                        }
                    }
                } catch (Throwable e) {
                }
            }
        }
        FileLog.e("FileStreamLoadOperation " + document.id + " open operation=" + loadOperation + " currentFile=" + currentFile + " file=" + file + " bytesRemaining=" + bytesRemaining + " me=" + this);
        FileLog.e("FileStreamLoadOperation " + document.id + " " + MessageObject.getVideoWidth(document) + "x" + MessageObject.getVideoWidth(document) + " mime_type="+document.mime_type+" codec="+MessageObject.getVideoCodec(document)+" size="+ document.size);
        return bytesRemaining;
    }

    private int getCurrentPriority() {
        Integer priority = priorityMap.getOrDefault(document.id, null);
        if (priority != null) {
            return priority;
        }
        return FileLoader.PRIORITY_HIGH;
    }

    // Handoff (Rout-Harbor) memakai jalur senyap supaya tidak ada progress unduhan di chat.
    private FileLoadOperation startStreamLoad(long offset, boolean streamPriority) {
        var fileLoader = FileLoader.getInstance(currentAccount);
        if (handoff) {
            return fileLoader.loadStreamFileSilent(this, document, parentObject, offset, getCurrentPriority(), streamPriority);
        }
        return fileLoader.loadStreamFile(this, document, null, parentObject, offset, false, getCurrentPriority());
    }

    private boolean shouldPrioritizeWait() {
        if (!handoff || priorityWaitOffset == currentOffset) {
            return false;
        }
        priorityWaitOffset = currentOffset;
        return true;
    }

    @Override
    public int read(byte[] buffer, int offset, int readLength) throws IOException {
        if (readLength == 0) {
//            FileLog.e("FileStreamLoadOperation " + document.id + " read 0 return");
            return 0;
        } else if (bytesRemaining == 0) {
//            FileLog.e("FileStreamLoadOperation " + document.id + " read RESULT_END_OF_INPUT");
            return C.RESULT_END_OF_INPUT;
        } else {
            int availableLength = 0;
            int bytesRead;
            try {
                while (true) {
                if (bytesRemaining < readLength) {
                    readLength = (int) bytesRemaining;
                }
                while ((availableLength == 0 && opened) || file == null) {
                    throwIfHandoffPaused();
                    if (loadOperation == null) {
                        throw new IOException("handoff: operasi unduhan tidak tersedia");
                    }
                    if (handoff && loadOperation.isFailedOrCanceled()) {
                        // Operasi sumber bisa mati karena galat jaringan sesaat. Untuk handoff,
                        // jangan langsung menggagalkan pembacaan: buang operasi mati lalu mulai
                        // ulang dari posisi sekarang. Progress di temp file tetap dipakai.
                        // Kalau gagal terus (bukan sesaat), baru lapor galat ke Rout-Harbor.
                        if (handoffRecoveryCount >= MAX_HANDOFF_RECOVERIES) {
                            HandoffDebugLog.log("operasi mati berulang, menyerah di offset=" + currentOffset);
                            throw new IOException("handoff: operasi unduhan gagal");
                        }
                        handoffRecoveryCount++;
                        HandoffDebugLog.log("operasi mati, mulai ulang offset=" + currentOffset + " percobaan=" + handoffRecoveryCount);
                        if (this.loadOperation != null) {
                            this.loadOperation.removeStreamListener(this);
                        }
                        FileLoader.getInstance(currentAccount).cancelLoadFile(document, false);
                        countDownLatch = new CountDownLatch(1);
                        loadOperation = startStreamLoad(currentOffset, shouldPrioritizeWait());
                        if (loadOperation == null) {
                            countDownLatch = null;
                            throw new IOException("handoff: gagal memulai operasi unduhan");
                        }
                        if (countDownLatch != null) {
                            // Tunggu singkat supaya operasi yang baru dibuat sempat memberi
                            // byte pertama; kalau tidak, jangan tahan baca terlalu lama.
                            // Jedanya bertambah seiring percobaan supaya kegagalan sesaat
                            // tidak membakar seluruh jatah percobaan dalam sekejap.
                            countDownLatch.await(Math.min(1000L * handoffRecoveryCount, 5000L), TimeUnit.MILLISECONDS);
                            countDownLatch = null;
                        }
                        continue;
                    }
                    availableLength = (int) loadOperation.getDownloadedLengthFromOffset(currentOffset, readLength)[0];
                    if (availableLength == 0) {
                        if (handoff) {
                            HandoffDebugLog.logThrottled("menunggu " + loadOperation.getFileName(), 1000, "menunggu data berkas=" + loadOperation.getFileName()
                                    + " offset=" + currentOffset + ' ' + loadOperation.getHandoffStateSummary());
                            long now = System.currentTimeMillis();
                            if (handoffWaitOffset != currentOffset) {
                                handoffWaitOffset = currentOffset;
                                handoffWaitSince = now;
                                handoffStallRetries = 0;
                            } else if (now - handoffWaitSince >= HANDOFF_STALL_MS && handoffStallRetries < MAX_HANDOFF_STALL_RETRIES) {
                                handoffWaitSince = now;
                                handoffStallRetries++;
                                loadOperation.retryStalledHandoffRequests();
                            }
                        }
                        countDownLatch = new CountDownLatch(1);
                        FileLoadOperation loadOperation = startStreamLoad(currentOffset, shouldPrioritizeWait());
                        if (loadOperation == null) {
                            countDownLatch = null;
                            throw new IOException("handoff: gagal memulai operasi unduhan");
                        }
                        if (this.loadOperation != loadOperation) {
//                            FileLog.e("FileStreamLoadOperation " + document.id + " read: changed operation!");
                            if (this.loadOperation != null) {
                                this.loadOperation.removeStreamListener(this);
                            }
                            this.loadOperation = loadOperation;
                        }
//                        FileLog.e("FileStreamLoadOperation " + document.id + " read sleeping.... Zzz");
                        if (countDownLatch != null) {
                            if (handoff) {
                                // Jaring pengaman: kalau sinyal pause Rout-Harbor tidak sampai,
                                // jangan biarkan pread menunggu selamanya. Bangun tiap 2 detik
                                // lalu periksa ulang tanda jeda.
                                countDownLatch.await(2, TimeUnit.SECONDS);
                            } else {
                                countDownLatch.await();
                            }
                            countDownLatch = null;
                        }
                        throwIfHandoffPaused();
                    }
//                    FileLog.e("FileStreamLoadOperation " + document.id + " read availableLength=" + availableLength);
                    File currentFileFast = loadOperation.getCurrentFileFast();
                    if (file == null || !Objects.equals(currentFile, currentFileFast)) {
                        if (BuildVars.LOGS_ENABLED) {
                            FileLog.d("check stream file " + currentFileFast);
                        }
                        if (file != null) {
                            try {
                                file.close();
                            } catch (Exception ignore) {

                            }
                        }
//                        FileLog.e("FileStreamLoadOperation " + document.id + " read update file from " + currentFile + " to " + currentFileFast + " me=" + this);
                        currentFile = currentFileFast;
                        if (currentFile != null) {
                            try {
                                file = new RandomAccessFile(currentFile, "r");
                                file.seek(currentOffset);
                                if (loadOperation.isFinished()) {
                                    isNetwork = false;
                                    bytesRemaining = currentFile.length() - currentOffset;
                                    if (requestedLength != C.LENGTH_UNSET) {
                                        bytesRemaining = Math.min(bytesRemaining, requestedLength - bytesTransferred);
                                    }
                                }
                            } catch (Throwable e) {
                                if (loadOperation.isFinished() && !currentFile.exists()) {
                                    FileLoader.getInstance(currentAccount).cancelLoadFile(loadOperation.getFileName());
                                    FileLoadOperation newLoadOperation = startStreamLoad(currentOffset, false);
                                    if (this.loadOperation != newLoadOperation) {
                                        if (this.loadOperation != null) {
                                            this.loadOperation.removeStreamListener(this);
                                        }
                                        this.loadOperation = newLoadOperation;
                                    }
                                }
                            }
                        }
                    } else {
//                        FileLog.e("FileStreamLoadOperation " + document.id + " read have exact same file");
                    }
                    // Rentang yang ditandai selesai belum tentu sudah tertulis ke berkas
                    // cache. Kalau berkasnya belum sepanjang offset ini, pembacaan
                    // menghasilkan -1 dan pembaca menganggap berkas habis (Rout-Harbor melihat
                    // pread kosong lalu menyambung ulang terus). Selama offset masih di
                    // dalam ukuran berkas, perlakukan sebagai "belum ada data": batasi byte
                    // tersedia pada yang benar-benar ada di disk.
                    if (availableLength > 0 && currentFile != null) {
                        long onDisk = currentFile.length() - currentOffset;
                        if (onDisk <= 0) {
                            if (handoff) {
                                HandoffDebugLog.logThrottled("tunggufile " + loadOperation.getFileName(), 1000,
                                        "berkas cache belum sampai offset=" + currentOffset + " panjangBerkas=" + currentFile.length());
                            }
                            availableLength = 0;
                            countDownLatch = new CountDownLatch(1);
                            if (countDownLatch != null) {
                                if (handoff) {
                                    countDownLatch.await(2, TimeUnit.SECONDS);
                                } else {
                                    countDownLatch.await(5, TimeUnit.SECONDS);
                                }
                                countDownLatch = null;
                            }
                            throwIfHandoffPaused();
                            continue;
                        }
                        if (onDisk < availableLength) {
                            availableLength = (int) onDisk;
                        }
                    }
                }
                if (!opened) {
//                    FileLog.e("FileStreamLoadOperation " + document.id + " read return, not opened");
                    return 0;
                }
                throwIfHandoffPaused();
                bytesRead = file.read(buffer, offset, availableLength);
                if (bytesRead <= 0 && document != null && document.size > 0 && currentOffset < document.size) {
                    // Penulis berkas dan pembaca ini berlomba: berkas bisa menyusut
                    // relatif terhadap offset karena byte yang tadi dianggap ada belum
                    // benar-benar tertulis. Jangan laporkan akhir berkas di tengah
                    // unduhan; handoff menunggu lalu mengulang di sini, jalur lain
                    // menyerahkan NOTHING_READ supaya pemanggil meminta ulang.
                    if (handoff) {
                        HandoffDebugLog.logThrottled("tunggufile " + loadOperation.getFileName(), 1000,
                                "berkas cache belum sampai offset=" + currentOffset + " panjangBerkas=" + file.length());
                    }
                    countDownLatch = new CountDownLatch(1);
                    if (handoff) {
                        // Jangan serahkan 0 ke pemanggil: tunggu notifikasi byte berikutnya
                        // lalu ulangi pembacaan dari offset yang sama tanpa menutup sumber.
                        availableLength = 0;
                        countDownLatch.await(2, TimeUnit.SECONDS);
                        countDownLatch = null;
                        throwIfHandoffPaused();
                        continue;
                    }
                    countDownLatch.await(5, TimeUnit.SECONDS);
                    countDownLatch = null;
                    throwIfHandoffPaused();
                    return C.RESULT_NOTHING_READ;
                }
                if (bytesRead > 0) {
                    currentOffset += bytesRead;
                    bytesRemaining -= bytesRead;
                    bytesTransferred += bytesRead;
                    bytesTransferred(bytesRead);
                    // Pembacaan lancar lagi: percobaan ulang boleh direset.
                    handoffRecoveryCount = 0;
                    priorityWaitOffset = -1;
                    handoffWaitOffset = -1;
                    handoffStallRetries = 0;
                    if (handoff && loadOperation != null) {
                        loadOperation.setHandoffReadOffset(currentOffset);
                    }
                }
                break;
                }
            } catch (InterruptedException e) {
                FileLog.e(e);
                return C.RESULT_NOTHING_READ;
            } catch (Exception e) {
                throw new IOException(e);
            }
            return bytesRead;
        }
    }

    @Override
    public Uri getUri() {
        return uri;
    }

    @Override
    public void close() {
        FileLog.e("FileStreamLoadOperation " + document.id + " close me=" + this);
        if (loadOperation != null) {
            loadOperation.removeStreamListener(this);
        }
        if (file != null) {
            try {
                file.close();
            } catch (Exception e) {
                FileLog.e(e);
            }
            file = null;
        }
        uri = null;
        allStreams.remove(document.id);
        if (opened) {
            opened = false;
            transferEnded();
        }
        if (countDownLatch != null) {
         //   FileLog.d("FileStreamLoadOperation count down");
            countDownLatch.countDown();
            countDownLatch = null;
        }
    }

    @Override
    public void newDataAvailable() {
//        FileLog.e("FileStreamLoadOperation " + document.id + " newDataAvailable me=" + this);
        CountDownLatch latch = countDownLatch;
        countDownLatch = null;
        if (latch != null) {
            latch.countDown();
        }
    }

    public static void setPriorityForDocument(TLRPC.Document document, int priority) {
        if (document != null) {
            priorityMap.put(document.id, priority);
        }
    }

    @Nullable
    public static Uri prepareUri(int currentAccount, TLRPC.Document document, Object parent) {
        String attachFileName = FileLoader.getAttachFileName(document);
        File file = FileLoader.getInstance(currentAccount).getPathToAttach(document);

        if (file != null && file.exists()) {
            return Uri.fromFile(file);
        }
        try {
            String params =
                "?account=" + currentAccount +
                "&id=" + document.id +
                "&hash=" + document.access_hash +
                "&dc=" + document.dc_id +
                "&size=" + document.size +
                "&mime=" + URLEncoder.encode(document.mime_type, "UTF-8") +
                "&rid=" + FileLoader.getInstance(currentAccount).getFileReference(parent) +
                "&name=" + URLEncoder.encode(FileLoader.getDocumentFileName(document), "UTF-8") +
                "&reference=" + Utilities.bytesToHex(document.file_reference != null ? document.file_reference : new byte[0]);
            return Uri.parse("tg://" + attachFileName + params);
        } catch (UnsupportedEncodingException e) {
            FileLog.e(e);
        }
        return null;
    }




    protected boolean isNetwork;
    private final ArrayList<TransferListener> listeners;

    private int listenerCount;
    @Nullable private DataSpec dataSpec;

    @Override
    public final void addTransferListener(TransferListener transferListener) {
        checkNotNull(transferListener);
        if (!listeners.contains(transferListener)) {
            listeners.add(transferListener);
            listenerCount++;
        }
    }

    /**
     * Notifies listeners that data transfer for the specified {@link DataSpec} is being initialized.
     *
     * @param dataSpec {@link DataSpec} describing the data for initializing transfer.
     */
    protected final void transferInitializing(DataSpec dataSpec) {
        for (int i = 0; i < listenerCount; i++) {
            listeners.get(i).onTransferInitializing(/* source= */ this, dataSpec, isNetwork);
        }
    }

    /**
     * Notifies listeners that data transfer for the specified {@link DataSpec} started.
     *
     * @param dataSpec {@link DataSpec} describing the data being transferred.
     */
    protected final void transferStarted(DataSpec dataSpec) {
        this.dataSpec = dataSpec;
        for (int i = 0; i < listenerCount; i++) {
            listeners.get(i).onTransferStart(/* source= */ this, dataSpec, isNetwork);
        }
    }

    /**
     * Notifies listeners that bytes were transferred.
     *
     * @param bytesTransferred The number of bytes transferred since the previous call to this method
     *     (or if the first call, since the transfer was started).
     */
    protected final void bytesTransferred(int bytesTransferred) {
        DataSpec dataSpec = castNonNull(this.dataSpec);
        for (int i = 0; i < listenerCount; i++) {
            listeners
                    .get(i)
                    .onBytesTransferred(/* source= */ this, dataSpec, isNetwork, bytesTransferred);
        }
    }

    /** Notifies listeners that a transfer ended. */
    protected final void transferEnded() {
        DataSpec dataSpec = castNonNull(this.dataSpec);
        for (int i = 0; i < listenerCount; i++) {
            listeners.get(i).onTransferEnd(/* source= */ this, dataSpec, isNetwork);
        }
        this.dataSpec = null;
    }
}
