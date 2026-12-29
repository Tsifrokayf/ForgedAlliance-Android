package dev.draiget.scfare;

import android.content.Context;
import android.os.StatFs;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Multi-threaded SteamPipe Downloader for Supreme Commander: Forged Alliance (AppID 9420):
 *  - Fetches PICS depots for base game (9421..9424) + chosen language depot (9433 Russian / 9425 English)
 *  - Decrypts Steam3 manifests and filenames (AES-256-ECB IV + AES-256-CBC PKCS#7)
 *  - Smart SHA-1 file & chunk resume (skips already-verified files and chunks on reconnect)
 *  - 8 parallel CDN worker threads with automatic CDN failover & retries
 *  - Decrypts & decompresses VZip (LZMA via libscfa_import.so), VZstd (Zstd via libscfa_import.so), ZIP, and raw chunks
 *  - Writes files directly into GameFiles.fa(context), marks FA ready, and repairs fa_path.lua
 */
final class SteamPipeDownloader {
    static final int APP_ID_SCFA = 9420;
    private static final String TAG = "scfa-steampipe";
    private static final int WORKER_THREADS = 8;
    private static final int CHUNK_RETRIES = 6;
    private static final int PROTOBUF_PAYLOAD_MAGIC = 0x71F617D0;
    private static final int PROTOBUF_METADATA_MAGIC = 0x1F4812BE;
    private static final int PROTOBUF_SIGNATURE_MAGIC = 0x1B81B817;
    private static final int PROTOBUF_ENDOFMANIFEST_MAGIC = 0x32C415AB;
    private static final int FLAG_DIRECTORY = 0x40;
    private static final int FLAG_SYMLINK = 0x20;

    interface Listener {
        void onStage(String stageText);
        void onProgress(long bytesDone, long bytesTotal, int filesDone, int filesTotal,
                        int filesSkipped, String currentFile);
    }

    static final class ChunkData {
        final byte[] sha;
        final String shaHex;
        final int crc;
        final long offset;
        final int cbOriginal;
        final int cbCompressed;

        ChunkData(byte[] sha, int crc, long offset, int cbOriginal, int cbCompressed) {
            this.sha = sha;
            this.shaHex = SteamProto.toHex(sha);
            this.crc = crc;
            this.offset = offset;
            this.cbOriginal = cbOriginal;
            this.cbCompressed = cbCompressed;
        }
    }

    static final class ManifestFile {
        String filename;
        long size;
        int flags;
        byte[] shaContent;
        final List<ChunkData> chunks = new ArrayList<>();
    }

    private static final class DepotPlan {
        final int depotId;
        final byte[] depotKey;
        final List<ManifestFile> files;

        DepotPlan(int depotId, byte[] depotKey, List<ManifestFile> files) {
            this.depotId = depotId;
            this.depotKey = depotKey;
            this.files = files;
        }
    }

    private static final class FileDownloadState {
        final File target;
        final ManifestFile manifest;
        final AtomicInteger remainingChunks;
        private RandomAccessFile raf;

        FileDownloadState(File target, ManifestFile manifest, int missingChunks) {
            this.target = target;
            this.manifest = manifest;
            this.remainingChunks = new AtomicInteger(missingChunks);
        }

        synchronized FileChannel channel() throws IOException {
            if (raf == null) {
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory()) {
                    parent.mkdirs();
                }
                raf = new RandomAccessFile(target, "rw");
                if (raf.length() != manifest.size) {
                    raf.setLength(manifest.size);
                }
            }
            return raf.getChannel();
        }

        synchronized void closeQuietly() {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
                raf = null;
            }
        }
    }

    private static final class ChunkTask {
        final int depotId;
        final byte[] depotKey;
        final FileDownloadState fileState;
        final ChunkData chunk;

        ChunkTask(int depotId, byte[] depotKey, FileDownloadState fileState, ChunkData chunk) {
            this.depotId = depotId;
            this.depotKey = depotKey;
            this.fileState = fileState;
            this.chunk = chunk;
        }
    }

    private SteamPipeDownloader() {}

    static void downloadGame(Context context, String accountName, String refreshToken, long steamId,
                             String gameLanguage, AtomicBoolean cancelled, Listener listener) throws IOException {
        if (!GameFiles.storageAccessible(context)) {
            throw new IOException(context.getString(R.string.storage_permission_needed));
        }
        SteamNative.ensureLoaded();

        File faDir = GameFiles.fa(context);
        GameFiles.makeFolder(faDir);

        String lang = "russian".equalsIgnoreCase(gameLanguage) ? "russian" : "english";
        listener.onStage(SteamAuth.tr("Подключение к Steam CM...", "Connecting to Steam CM..."));

        List<SteamCmClient.CdnServer> cdns;
        List<DepotPlan> plans = new ArrayList<>();

        try (SteamCmClient cm = new SteamCmClient()) {
            cm.connectAndLogin(accountName, refreshToken, steamId, lang);
            checkCancel(cancelled);

            listener.onStage(SteamAuth.tr("Запрос списка депо Supreme Commander: Forged Alliance...", "Querying Supreme Commander: Forged Alliance depots..."));
            List<SteamCmClient.DepotInfo> allDepots = cm.getAppDepots(APP_ID_SCFA);
            List<SteamCmClient.DepotInfo> selected = selectDepots(allDepots, lang);
            if (selected.isEmpty()) {
                throw new IOException(SteamAuth.tr("Не найдены депо игры AppID ", "No depots found for AppID ") + APP_ID_SCFA);
            }

            listener.onStage(SteamAuth.tr("Поиск быстрых серверов Steam CDN...", "Finding fast Steam CDN servers..."));
            cdns = cm.getContentServers(APP_ID_SCFA);
            if (cdns.isEmpty()) {
                throw new IOException(SteamAuth.tr("Steam не вернул список серверов CDN", "Steam returned no CDN servers"));
            }
            Log.i(TAG, "Got " + cdns.size() + " Steam CDN servers; top=" + cdns.get(0).host);

            for (int i = 0; i < selected.size(); i++) {
                checkCancel(cancelled);
                SteamCmClient.DepotInfo d = selected.get(i);
                listener.onStage(SteamAuth.tr(
                    "Получение манифеста депо " + d.depotId + " (" + (i + 1) + "/" + selected.size() + ")...",
                    "Fetching depot manifest " + d.depotId + " (" + (i + 1) + "/" + selected.size() + ")..."));
                byte[] depotKey;
                try {
                    depotKey = cm.getDepotDecryptionKey(APP_ID_SCFA, d.depotId);
                } catch (SteamCmClient.OwnershipException own) {
                    if (!d.language.isEmpty()) {
                        // Optional language depot not owned — continue with base depots
                        Log.w(TAG, "Language depot " + d.depotId + " not owned, skipping");
                        continue;
                    }
                    throw own;
                }
                long reqCode = cm.getManifestRequestCode(APP_ID_SCFA, d.depotId, d.manifestId);
                byte[] rawManifest = downloadManifestBytes(cdns, d.depotId, d.manifestId, reqCode, cancelled);
                List<ManifestFile> files = parseManifest(rawManifest, depotKey);
                plans.add(new DepotPlan(d.depotId, depotKey, files));
                Log.i(TAG, "Depot " + d.depotId + ": " + files.size() + " files");
            }
        }

        if (plans.isEmpty()) {
            throw new IOException(SteamAuth.tr("Ни одно депо не удалось подготовить к загрузке", "No depots could be prepared for download"));
        }

        // Compute totals and check existing files / chunks for instant SHA-1 resume!
        listener.onStage(SteamAuth.tr("Проверка уже скачанных файлов...", "Verifying existing files..."));
        long totalBytes = 0L;
        int totalFiles = 0;
        for (DepotPlan p : plans) {
            for (ManifestFile f : p.files) {
                totalBytes += f.size;
                totalFiles++;
            }
        }

        // Estimate remaining space needed
        long existingBytes = 0L;
        for (DepotPlan p : plans) {
            for (ManifestFile f : p.files) {
                File tf = safeChild(faDir, f.filename);
                if (tf != null && tf.isFile()) {
                    existingBytes += Math.min(tf.length(), f.size);
                }
            }
        }
        long needExtra = Math.max(0L, totalBytes - existingBytes);
        long avail = new StatFs(faDir.getPath()).getAvailableBytes() - 256L * 1024L * 1024L;
        if (needExtra > avail) {
            long deficitMb = Math.max(1L, (needExtra - Math.max(avail, 0L)) / (1024L * 1024L));
            throw new IOException(SteamAuth.tr(
                "Недостаточно свободного места на устройстве (не хватает ~" + deficitMb + " МБ)",
                "Not enough free storage space (~" + deficitMb + " MB more needed)"));
        }

        AtomicLong bytesDone = new AtomicLong(0L);
        AtomicInteger filesDone = new AtomicInteger(0);
        AtomicInteger filesSkipped = new AtomicInteger(0);
        ConcurrentLinkedQueue<ChunkTask> queue = new ConcurrentLinkedQueue<>();
        List<FileDownloadState> allStates = new ArrayList<>();

        for (DepotPlan p : plans) {
            for (ManifestFile f : p.files) {
                checkCancel(cancelled);
                File target = safeChild(faDir, f.filename);
                if (target == null) {
                    filesDone.incrementAndGet();
                    continue;
                }
                if (f.size == 0L) {
                    File parent = target.getParentFile();
                    if (parent != null) parent.mkdirs();
                    try (RandomAccessFile raf = new RandomAccessFile(target, "rw")) {
                        raf.setLength(0L);
                    }
                    filesDone.incrementAndGet();
                    continue;
                }
                // Fast full-file SHA-1 verification for already-complete files
                if (target.isFile() && target.length() == f.size && f.shaContent != null && f.shaContent.length == 20) {
                    if (Arrays.equals(sha1File(target, cancelled), f.shaContent)) {
                        bytesDone.addAndGet(f.size);
                        filesDone.incrementAndGet();
                        filesSkipped.incrementAndGet();
                        listener.onProgress(bytesDone.get(), totalBytes, filesDone.get(), totalFiles,
                            filesSkipped.get(), f.filename);
                        continue;
                    }
                }

                // Partial file? Check per-chunk SHA-1 so we never re-download valid chunks!
                List<ChunkData> missing = new ArrayList<>();
                boolean canCheckChunks = target.isFile() && target.length() == f.size;
                if (canCheckChunks) {
                    long validFileBytes = 0L;
                    try (RandomAccessFile raf = new RandomAccessFile(target, "r")) {
                        byte[] buf = null;
                        for (ChunkData c : f.chunks) {
                            checkCancel(cancelled);
                            if (c.cbOriginal <= 0) continue;
                            if (buf == null || buf.length < c.cbOriginal) {
                                buf = new byte[c.cbOriginal];
                            }
                            raf.seek(c.offset);
                            raf.readFully(buf, 0, c.cbOriginal);
                            if (Arrays.equals(sha1Bytes(buf, 0, c.cbOriginal), c.sha)) {
                                validFileBytes += c.cbOriginal;
                            } else {
                                missing.add(c);
                            }
                        }
                        bytesDone.addAndGet(validFileBytes);
                    } catch (IOException ignored) {
                        missing.clear();
                        missing.addAll(f.chunks);
                    }
                } else {
                    missing.addAll(f.chunks);
                }

                if (missing.isEmpty()) {
                    filesDone.incrementAndGet();
                    filesSkipped.incrementAndGet();
                    listener.onProgress(bytesDone.get(), totalBytes, filesDone.get(), totalFiles,
                        filesSkipped.get(), f.filename);
                    continue;
                }

                FileDownloadState state = new FileDownloadState(target, f, missing.size());
                allStates.add(state);
                for (ChunkData c : missing) {
                    queue.add(new ChunkTask(p.depotId, p.depotKey, state, c));
                }
            }
        }

        listener.onProgress(bytesDone.get(), totalBytes, filesDone.get(), totalFiles, filesSkipped.get(), "");

        if (!queue.isEmpty()) {
            listener.onStage(SteamAuth.tr("Загрузка файлов игры через SteamPipe...", "Downloading game files via SteamPipe..."));
            final int totalFilesFinal = totalFiles;
            final long totalBytesFinal = totalBytes;
            AtomicInteger cdnCursor = new AtomicInteger(0);
            AtomicReference<Throwable> fatalError = new AtomicReference<>(null);
            int poolSize = Math.min(WORKER_THREADS, Math.max(1, queue.size()));
            ExecutorService pool = Executors.newFixedThreadPool(poolSize);

            for (int w = 0; w < poolSize; w++) {
                pool.submit(() -> {
                    try {
                        while (!cancelled.get() && fatalError.get() == null) {
                            ChunkTask task = queue.poll();
                            if (task == null) break;
                            byte[] decoded = fetchAndDecodeChunk(cdns, cdnCursor, task, cancelled);
                            FileChannel ch = task.fileState.channel();
                            ByteBuffer bb = ByteBuffer.wrap(decoded);
                            long pos = task.chunk.offset;
                            while (bb.hasRemaining()) {
                                int n = ch.write(bb, pos);
                                if (n <= 0) throw new IOException("Zero-byte write to " + task.fileState.target);
                                pos += n;
                            }
                            long doneNow = bytesDone.addAndGet(decoded.length);
                            int rem = task.fileState.remainingChunks.decrementAndGet();
                            int fDone = filesDone.get();
                            if (rem == 0) {
                                task.fileState.closeQuietly();
                                fDone = filesDone.incrementAndGet();
                            }
                            listener.onProgress(doneNow, totalBytesFinal, fDone, totalFilesFinal,
                                filesSkipped.get(), task.fileState.manifest.filename);
                        }
                    } catch (Throwable t) {
                        fatalError.compareAndSet(null, t);
                    }
                });
            }

            pool.shutdown();
            try {
                while (!pool.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                    if (cancelled.get() || fatalError.get() != null) {
                        pool.shutdownNow();
                        break;
                    }
                }
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            } finally {
                for (FileDownloadState st : allStates) {
                    st.closeQuietly();
                }
            }

            checkCancel(cancelled);
            Throwable err = fatalError.get();
            if (err != null) {
                if (err instanceof IOException) throw (IOException) err;
                throw new IOException(SteamAuth.tr("Ошибка загрузки SteamPipe: ", "SteamPipe download error: ") + err.getMessage(), err);
            }
        }

        if (!GameFiles.ready(context, GameFiles.Kind.FA)) {
            throw new IOException(SteamAuth.tr(
                "После загрузки не найдена папка gamedata с файлами Forged Alliance",
                "Forged Alliance gamedata folder not found after download"));
        }
        GameFiles.imported(context, GameFiles.Kind.FA, List.of());
        GameFiles.repairFaPathIfNeeded(GameFiles.home(context));
    }

    private static List<SteamCmClient.DepotInfo> selectDepots(List<SteamCmClient.DepotInfo> all, String lang) {
        List<SteamCmClient.DepotInfo> out = new ArrayList<>();
        SteamCmClient.DepotInfo chosenLang = null;
        SteamCmClient.DepotInfo englishLang = null;
        for (SteamCmClient.DepotInfo d : all) {
            if (d.language.isEmpty()) {
                out.add(d);
            } else if (d.language.equalsIgnoreCase(lang)) {
                chosenLang = d;
            } else if ("english".equalsIgnoreCase(d.language)) {
                englishLang = d;
            }
        }
        if (chosenLang != null) {
            out.add(chosenLang);
        } else if (englishLang != null) {
            out.add(englishLang);
        }
        return out;
    }

    private static byte[] downloadManifestBytes(List<SteamCmClient.CdnServer> cdns, int depotId,
                                                long manifestId, long reqCode, AtomicBoolean cancelled) throws IOException {
        String path = "/depot/" + depotId + "/manifest/" + Long.toUnsignedString(manifestId)
            + "/5/" + Long.toUnsignedString(reqCode);
        IOException lastErr = null;
        int tries = Math.min(8, cdns.size());
        for (int i = 0; i < tries; i++) {
            checkCancel(cancelled);
            SteamCmClient.CdnServer srv = cdns.get(i);
            try {
                return httpGetCdn(srv, path, 20_000, cancelled);
            } catch (IOException e) {
                lastErr = e;
                Log.w(TAG, "Manifest fetch failed from " + srv.host + ": " + e.getMessage());
            }
        }
        throw lastErr != null ? lastErr : new IOException(SteamAuth.tr("Не удалось скачать манифест депо ", "Failed to download manifest for depot ") + depotId);
    }

    private static byte[] fetchAndDecodeChunk(List<SteamCmClient.CdnServer> cdns, AtomicInteger cursor,
                                              ChunkTask task, AtomicBoolean cancelled) throws IOException {
        String path = "/depot/" + task.depotId + "/chunk/" + task.chunk.shaHex;
        IOException lastErr = null;
        int count = Math.min(cdns.size(), 10);
        for (int attempt = 0; attempt < CHUNK_RETRIES; attempt++) {
            checkCancel(cancelled);
            SteamCmClient.CdnServer srv = cdns.get(Math.floorMod(cursor.getAndIncrement(), count));
            try {
                byte[] encrypted = httpGetCdn(srv, path, 25_000, cancelled);
                byte[] plain = symmetricDecrypt(encrypted, task.depotKey);
                byte[] decoded = decompressChunk(plain, task.chunk.cbOriginal);
                if (decoded.length != task.chunk.cbOriginal) {
                    throw new IOException("Chunk size mismatch: got " + decoded.length
                        + ", expected " + task.chunk.cbOriginal);
                }
                if (!Arrays.equals(sha1Bytes(decoded, 0, decoded.length), task.chunk.sha)) {
                    throw new IOException("Chunk SHA-1 mismatch for " + task.chunk.shaHex);
                }
                return decoded;
            } catch (IOException e) {
                lastErr = e;
                if (cancelled.get()) throw new CancelledException();
                try {
                    Thread.sleep(Math.min(4000L, 400L * (attempt + 1)));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException(SteamAuth.tr("Не удалось скачать чанк ", "Failed to download chunk ") + task.chunk.shaHex);
    }

    private static byte[] httpGetCdn(SteamCmClient.CdnServer srv, String path, int timeoutMs,
                                     AtomicBoolean cancelled) throws IOException {
        String scheme = srv.httpsSupported ? "https://" : "http://";
        HttpURLConnection conn = (HttpURLConnection) new URL(scheme + srv.host + path).openConnection();
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent", "Valve/Steam HTTP Client 1.0");
        if (!srv.vhost.equals(srv.host)) {
            conn.setRequestProperty("Host", srv.vhost);
        }
        try {
            int status = conn.getResponseCode();
            if (status != 200) {
                throw new IOException("CDN " + srv.host + " HTTP " + status);
            }
            int contentLen = conn.getContentLength();
            ByteArrayOutputStream out = new ByteArrayOutputStream(contentLen > 0 ? contentLen : 65536);
            try (InputStream is = conn.getInputStream()) {
                byte[] buf = new byte[32768];
                for (int n; (n = is.read(buf)) > 0; ) {
                    if (cancelled.get()) throw new CancelledException();
                    out.write(buf, 0, n);
                }
            }
            return out.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    static List<ManifestFile> parseManifest(byte[] raw, byte[] depotKey) throws IOException {
        // Manifests from Steam CDN are normally ZIP-wrapped around the binary payload
        byte[] data = raw;
        if (raw.length >= 4 && raw[0] == 'P' && raw[1] == 'K' && raw[2] == 3 && raw[3] == 4) {
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(raw))) {
                ZipEntry entry = zis.getNextEntry();
                if (entry == null) throw new IOException(SteamAuth.tr("Пустой ZIP-манифест", "Empty ZIP manifest"));
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[32768];
                for (int n; (n = zis.read(buf)) > 0; ) baos.write(buf, 0, n);
                data = baos.toByteArray();
            }
        }

        byte[] payloadBytes = null;
        boolean filenamesEncrypted = false;
        int pos = 0;
        while (pos + 4 <= data.length) {
            int magic = readInt32LE(data, pos);
            pos += 4;
            if (magic == PROTOBUF_ENDOFMANIFEST_MAGIC) {
                break;
            }
            if (pos + 4 > data.length) throw new IOException(SteamAuth.tr("Обрезанный заголовок манифеста", "Truncated manifest header"));
            int len = readInt32LE(data, pos);
            pos += 4;
            if (len < 0 || pos + len > data.length) throw new IOException(SteamAuth.tr("Неверная длина секции манифеста: ", "Invalid manifest section length: ") + len);
            if (magic == PROTOBUF_PAYLOAD_MAGIC) {
                payloadBytes = Arrays.copyOfRange(data, pos, pos + len);
            } else if (magic == PROTOBUF_METADATA_MAGIC) {
                SteamProto.Reader mr = new SteamProto.Reader(data, pos, len);
                while (mr.next()) {
                    if (mr.field == 4) filenamesEncrypted = mr.readBool();
                    else mr.skip();
                }
            } else if (magic != PROTOBUF_SIGNATURE_MAGIC) {
                throw new IOException(SteamAuth.tr("Неизвестный формат манифеста: 0x", "Unknown manifest magic: 0x") + Integer.toHexString(magic));
            }
            pos += len;
        }
        if (payloadBytes == null) {
            throw new IOException(SteamAuth.tr("В манифесте отсутствует ContentManifestPayload", "Manifest missing ContentManifestPayload"));
        }

        List<ManifestFile> files = new ArrayList<>();
        SteamProto.Reader pr = new SteamProto.Reader(payloadBytes);
        while (pr.next()) {
            if (pr.field == 1) {
                ManifestFile f = parseFileMapping(pr.readSubMessage());
                if ((f.flags & (FLAG_DIRECTORY | FLAG_SYMLINK)) != 0) {
                    continue;
                }
                if (filenamesEncrypted && f.filename != null && !f.filename.isEmpty()) {
                    f.filename = decryptFilename(f.filename, depotKey);
                }
                if (f.filename != null && !f.filename.isEmpty()) {
                    f.filename = f.filename.replace('\\', '/');
                    while (f.filename.startsWith("/")) f.filename = f.filename.substring(1);
                    files.add(f);
                }
            } else {
                pr.skip();
            }
        }
        return files;
    }

    private static ManifestFile parseFileMapping(SteamProto.Reader r) throws IOException {
        ManifestFile f = new ManifestFile();
        while (r.next()) {
            switch (r.field) {
                case 1: f.filename = r.readString(); break;
                case 2: f.size = r.readInt64(); break;
                case 3: f.flags = r.readInt32(); break;
                case 5: f.shaContent = r.readBytes(); break;
                case 6:
                    SteamProto.Reader cr = r.readSubMessage();
                    byte[] sha = null;
                    int crc = 0;
                    long off = 0L;
                    int cbOrig = 0;
                    int cbComp = 0;
                    while (cr.next()) {
                        switch (cr.field) {
                            case 1: sha = cr.readBytes(); break;
                            case 2: crc = cr.readFixed32(); break;
                            case 3: off = cr.readInt64(); break;
                            case 4: cbOrig = cr.readInt32(); break;
                            case 5: cbComp = cr.readInt32(); break;
                            default: cr.skip(); break;
                        }
                    }
                    if (sha != null && sha.length == 20) {
                        f.chunks.add(new ChunkData(sha, crc, off, cbOrig, cbComp));
                    }
                    break;
                default: r.skip(); break;
            }
        }
        Collections.sort(f.chunks, (a, b) -> Long.compare(a.offset, b.offset));
        return f;
    }

    static byte[] symmetricDecrypt(byte[] encrypted, byte[] key32) throws IOException {
        if (encrypted == null || encrypted.length < 32) {
            throw new IOException(SteamAuth.tr("Зашифрованный блок слишком короткий (", "Encrypted block too short (") + (encrypted == null ? 0 : encrypted.length) + ")");
        }
        try {
            SecretKeySpec keySpec = new SecretKeySpec(key32, "AES");
            Cipher ecb = Cipher.getInstance("AES/ECB/NoPadding");
            ecb.init(Cipher.DECRYPT_MODE, keySpec);
            byte[] iv = ecb.doFinal(encrypted, 0, 16);

            Cipher cbc = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cbc.init(Cipher.DECRYPT_MODE, keySpec, new IvParameterSpec(iv));
            return cbc.doFinal(encrypted, 16, encrypted.length - 16);
        } catch (Exception e) {
            throw new IOException(SteamAuth.tr("Ошибка расшифровки AES SteamPipe: ", "SteamPipe AES decrypt error: ") + e.getMessage(), e);
        }
    }

    private static String decryptFilename(String base64Name, byte[] key32) throws IOException {
        byte[] enc = Base64.decode(base64Name, Base64.DEFAULT);
        byte[] dec = symmetricDecrypt(enc, key32);
        int len = dec.length;
        while (len > 0 && dec[len - 1] == 0) len--;
        return new String(dec, 0, len, StandardCharsets.UTF_8);
    }

    static byte[] decompressChunk(byte[] plain, int expectedOutLen) throws IOException {
        // 1. VZip (LZMA): 'V','Z','a' + 4-byte ts/crc + 5-byte props + raw LZMA + 10-byte footer (... + 'z','v')
        if (plain.length >= 22 && plain[0] == 'V' && plain[1] == 'Z' && plain[2] == 'a') {
            int len = plain.length;
            if (plain[len - 2] != 'z' || plain[len - 1] != 'v') {
                throw new IOException("Invalid VZip footer");
            }
            int sizeDecomp = readInt32LE(plain, len - 6);
            byte[] props = Arrays.copyOfRange(plain, 7, 12);
            byte[] out = SteamNative.decompressLzmaSafe(props, plain, 12, len - 22, sizeDecomp);
            if (out == null) {
                throw new IOException("Native LZMA decompression failed (VZa)");
            }
            return out;
        }
        // 2. VZstd (Zstd): 'V','S','Z','a' + 4-byte crc + zstd payload + 15-byte footer (... + 'z','s','v')
        if (plain.length >= 23 && plain[0] == 'V' && plain[1] == 'S' && plain[2] == 'Z' && plain[3] == 'a') {
            int len = plain.length;
            if (plain[len - 3] != 'z' || plain[len - 2] != 's' || plain[len - 1] != 'v') {
                throw new IOException("Invalid VZstd footer");
            }
            int sizeDecomp = readInt32LE(plain, len - 11);
            byte[] out = SteamNative.decompressZstdSafe(plain, 8, len - 23, sizeDecomp);
            if (out == null) {
                throw new IOException("Native Zstd decompression failed (VSZa)");
            }
            return out;
        }
        // 3. ZIP-wrapped chunk: PK\x03\x04
        if (plain.length >= 4 && plain[0] == 'P' && plain[1] == 'K' && plain[2] == 3 && plain[3] == 4) {
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(plain))) {
                ZipEntry entry = zis.getNextEntry();
                if (entry == null) throw new IOException("Empty ZIP chunk");
                ByteArrayOutputStream out = new ByteArrayOutputStream(expectedOutLen > 0 ? expectedOutLen : 65536);
                byte[] buf = new byte[32768];
                for (int n; (n = zis.read(buf)) > 0; ) out.write(buf, 0, n);
                return out.toByteArray();
            }
        }
        // 4. Uncompressed raw chunk
        if (plain.length == expectedOutLen) {
            return plain;
        }
        throw new IOException(SteamAuth.tr("Неизвестный формат чанка SteamPipe (len=", "Unknown SteamPipe chunk format (len=") + plain.length
            + ", magic=" + SteamProto.toHex(Arrays.copyOf(plain, Math.min(4, plain.length))) + ")");
    }

    private static File safeChild(File root, String relPath) throws IOException {
        if (relPath == null || relPath.isEmpty()) return null;
        String clean = relPath.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.isEmpty() || clean.contains("..")) return null;
        File out = new File(root, clean);
        String rootCanon = root.getCanonicalPath();
        String outCanon = out.getCanonicalPath();
        if (!outCanon.startsWith(rootCanon + File.separator) && !outCanon.equals(rootCanon)) {
            return null;
        }
        return out;
    }

    private static byte[] sha1File(File f, AtomicBoolean cancelled) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            try (InputStream is = new FileInputStream(f)) {
                byte[] buf = new byte[256 * 1024];
                for (int n; (n = is.read(buf)) > 0; ) {
                    if (cancelled.get()) throw new CancelledException();
                    md.update(buf, 0, n);
                }
            }
            return md.digest();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static byte[] sha1Bytes(byte[] data, int off, int len) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(data, off, len);
            return md.digest();
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static int readInt32LE(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private static void checkCancel(AtomicBoolean cancelled) throws CancelledException {
        if (cancelled != null && cancelled.get()) {
            throw new CancelledException();
        }
    }

    static final class CancelledException extends IOException {
        CancelledException() {
            super(SteamAuth.tr("Загрузка отменена", "Download cancelled"));
        }
    }
}
