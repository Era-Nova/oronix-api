package today.honkai.oronix.apibridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiBridgeProtocol;
import today.honkai.oronix.api.ApiPolicyStateLogic;

/**
 * Non-exported read-only {@link ContentProvider} backing {@code ui.share} staged files inside
 * {@code <cacheDir>/share/<32hex>} ({@code 0600}, max 64 MiB, TTL cleanup).
 *
 * Security invariants enforced on every {@link #openFile}:
 * - Read-only mode ({@code "r"}) strictly required.
 * - Strict 32-char lowercase hex token validation.
 * - Canonical root containment inside {@code <cacheDir>/share}.
 * - {@link Os#lstat} non-symlink + {@code S_ISREG} check, {@code O_RDONLY | O_NOFOLLOW} open,
 *   and {@link Os#fstat} inode/device equality check against TOCTOU.
 */
public final class ApiShareProvider extends ContentProvider {
    private static final String SHARE_DIR_NAME = "share";
    private static final int MAX_STAGED_FILES = 16;
    private static final int COPY_BUF_BYTES = 32 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ConcurrentHashMap<String, ShareMeta> METADATA = new ConcurrentHashMap<>();

    static final class ShareMeta {
        final String token;
        final String mime;
        final String displayName;
        final long sizeBytes;
        final long createdAtMs;

        ShareMeta(String token, String mime, String displayName, long sizeBytes, long createdAtMs) {
            this.token = token;
            this.mime = mime;
            this.displayName = displayName;
            this.sizeBytes = sizeBytes;
            this.createdAtMs = createdAtMs;
        }
    }

    static final class StagedShare {
        final Uri uri;
        final String token;
        final String mime;
        final String displayName;
        final long sizeBytes;

        StagedShare(Uri uri, String token, String mime, String displayName, long sizeBytes) {
            this.uri = uri;
            this.token = token;
            this.mime = mime;
            this.displayName = displayName;
            this.sizeBytes = sizeBytes;
        }
    }

    /**
     * Copies {@code inPfd} into a private {@code 0600} file under {@code <cacheDir>/share/<32hex>}
     * (max 64 MiB), closing {@code inPfd} unconditionally in {@code finally}.
     */
    static StagedShare stageInputFd(
            Context ctx,
            ParcelFileDescriptor inPfd,
            String rawMime,
            String rawFilename) throws IOException {
        ParcelFileDescriptor ownedInPfd = inPfd;
        try {
            if (ctx == null || ownedInPfd == null) {
                throw new IOException("Missing context or input FD");
            }
            cleanupStaleFiles(ctx);
            File shareDir = ensureShareDir(ctx);

            byte[] rand = new byte[16];
            RANDOM.nextBytes(rand);
            String token = ApiPolicyStateLogic.formatHexToken(rand);
            String mime = ApiPolicyStateLogic.normalizeMimeType(rawMime, "application/octet-stream");
            String displayName = ApiPolicyStateLogic.sanitizeShareFilename(rawFilename, "shared.bin");
            File target = new File(shareDir, token);

            FileDescriptor outFd = null;
            boolean ok = false;
            long total = 0L;
            try {
                outFd = Os.open(
                    target.getPath(),
                    OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_WRONLY | OsConstants.O_NOFOLLOW,
                    0600);
                try {
                    Os.chmod(target.getPath(), 0600);
                } catch (ErrnoException ignored) {
                }

                byte[] buf = new byte[COPY_BUF_BYTES];
                ParcelFileDescriptor streamPfd = ownedInPfd;
                ownedInPfd = null;
                try (ParcelFileDescriptor.AutoCloseInputStream fis =
                        new ParcelFileDescriptor.AutoCloseInputStream(streamPfd)) {
                    int n;
                    while ((n = fis.read(buf)) >= 0) {
                        if (n == 0) continue;
                        total += n;
                        if (total > ApiPolicyStateLogic.MAX_SHARE_FILE_BYTES) {
                            throw new IOException("Shared payload exceeds 64 MiB limit");
                        }
                        int written = 0;
                        while (written < n) {
                            int w = Os.write(outFd, buf, written, n - written);
                            if (w <= 0) {
                                throw new IOException("Short write staging shared file");
                            }
                            written += w;
                        }
                    }
                }
                ok = true;
            } catch (ErrnoException ee) {
                throw new IOException("Failed to create staged share file: " + ee.getMessage(), ee);
            } finally {
                if (outFd != null) {
                    try {
                        Os.close(outFd);
                    } catch (ErrnoException ignored) {
                    }
                }
                if (!ok) {
                    target.delete();
                }
            }

            long now = System.currentTimeMillis();
            METADATA.put(token, new ShareMeta(token, mime, displayName, total, now));
            Uri uri = new Uri.Builder()
                .scheme("content")
                .authority(ApiBridgeLogic.SHARE_PROVIDER_AUTHORITY)
                .appendPath(token)
                .appendPath(displayName)
                .build();
            return new StagedShare(uri, token, mime, displayName, total);
        } finally {
            ApiBridgeProtocol.closeQuietly(ownedInPfd);
        }
    }

    static void cleanupStaleFiles(Context ctx) {
        if (ctx == null) return;
        try {
            File dir = new File(ctx.getCacheDir(), SHARE_DIR_NAME);
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) return;
            long now = System.currentTimeMillis();
            long cutoff = now - ApiPolicyStateLogic.SHARE_FILE_TTL_MS;
            for (File f : files) {
                if (!f.isFile() || !ApiPolicyStateLogic.isValidShareToken(f.getName())
                        || f.lastModified() < cutoff) {
                    METADATA.remove(f.getName());
                    f.delete();
                }
            }
            /* Enforce bounded file count (drop oldest if above cap). */
            files = dir.listFiles();
            if (files != null && files.length > MAX_STAGED_FILES) {
                Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                int toDelete = files.length - MAX_STAGED_FILES;
                for (int i = 0; i < toDelete; i++) {
                    METADATA.remove(files[i].getName());
                    files[i].delete();
                }
            }
            for (Map.Entry<String, ShareMeta> e : METADATA.entrySet()) {
                if (e.getValue().createdAtMs < cutoff) {
                    METADATA.remove(e.getKey(), e.getValue());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static File ensureShareDir(Context ctx) throws IOException {
        File dir = new File(ctx.getCacheDir(), SHARE_DIR_NAME);
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Failed to create share cache directory");
        }
        try {
            Os.chmod(dir.getPath(), 0700);
        } catch (ErrnoException ignored) {
        }
        return dir.getCanonicalFile();
    }

    private String extractValidatedToken(Uri uri) {
        if (uri == null) return null;
        if (!ApiBridgeLogic.SHARE_PROVIDER_AUTHORITY.equals(uri.getAuthority())) {
            return null;
        }
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.isEmpty() || segments.size() > 2) {
            return null;
        }
        String token = segments.get(0);
        return ApiPolicyStateLogic.isValidShareToken(token) ? token : null;
    }

    private File resolveContainedFile(Context ctx, String token) throws FileNotFoundException {
        try {
            File shareDir = new File(ctx.getCacheDir(), SHARE_DIR_NAME);
            File canonRoot = shareDir.getCanonicalFile();
            File target = new File(canonRoot, token);
            File canonTarget = target.getCanonicalFile();
            File parent = canonTarget.getParentFile();
            if (parent == null || !canonRoot.equals(parent) || !token.equals(canonTarget.getName())) {
                throw new FileNotFoundException("Path escaped share root");
            }
            return canonTarget;
        } catch (FileNotFoundException fnf) {
            throw fnf;
        } catch (IOException ioe) {
            throw new FileNotFoundException("Failed to resolve share file");
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(
            Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        Context ctx = getContext();
        String token = extractValidatedToken(uri);
        if (ctx == null || token == null) {
            return null;
        }
        File target;
        long fileSize;
        try {
            target = resolveContainedFile(ctx, token);
            StructStat st = Os.lstat(target.getPath());
            if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISREG(st.st_mode)) {
                return null;
            }
            fileSize = st.st_size;
        } catch (Throwable ignored) {
            return null;
        }

        ShareMeta meta = METADATA.get(token);
        String displayName = (meta != null) ? meta.displayName : token;
        String[] cols = (projection != null && projection.length > 0)
            ? projection
            : new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = displayName;
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = Long.valueOf(fileSize);
            } else {
                row[i] = null;
            }
        }
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        String token = extractValidatedToken(uri);
        if (token == null) {
            return "application/octet-stream";
        }
        ShareMeta meta = METADATA.get(token);
        return meta != null ? meta.mime : "application/octet-stream";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("ApiShareProvider is read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("ApiShareProvider is read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("ApiShareProvider is read-only");
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new SecurityException("ApiShareProvider only permits read-only mode");
        }
        Context ctx = getContext();
        if (ctx == null) {
            throw new FileNotFoundException("Provider context unavailable");
        }
        String token = extractValidatedToken(uri);
        if (token == null) {
            throw new FileNotFoundException("Invalid share token");
        }

        File target = resolveContainedFile(ctx, token);
        StructStat lstat;
        try {
            lstat = Os.lstat(target.getPath());
        } catch (ErrnoException ee) {
            throw new FileNotFoundException("Shared file missing");
        }
        if (OsConstants.S_ISLNK(lstat.st_mode) || !OsConstants.S_ISREG(lstat.st_mode)) {
            throw new FileNotFoundException("Shared path is not a regular file");
        }
        long ageMs = System.currentTimeMillis() - (lstat.st_mtime * 1000L);
        if (ageMs > ApiPolicyStateLogic.SHARE_FILE_TTL_MS) {
            METADATA.remove(token);
            target.delete();
            throw new FileNotFoundException("Shared file expired");
        }

        FileDescriptor rawFd = null;
        try {
            rawFd = Os.open(target.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
            StructStat fstat = Os.fstat(rawFd);
            if (!OsConstants.S_ISREG(fstat.st_mode)
                    || fstat.st_ino != lstat.st_ino
                    || fstat.st_dev != lstat.st_dev) {
                throw new FileNotFoundException("Shared file changed during open");
            }
            return ParcelFileDescriptor.dup(rawFd);
        } catch (FileNotFoundException fnf) {
            throw fnf;
        } catch (ErrnoException | IOException err) {
            throw new FileNotFoundException("Failed to open shared file");
        } finally {
            if (rawFd != null) {
                try {
                    Os.close(rawFd);
                } catch (ErrnoException ignored) {
                }
            }
        }
    }
}
