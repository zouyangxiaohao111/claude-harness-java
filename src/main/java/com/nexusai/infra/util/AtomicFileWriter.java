package com.nexusai.infra.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 原子文件落盘工具 · 对齐 Claude Code 2.1.334 {@code writeTextContent} 的
 * temp + fsync + rename + 落盘字节数校验语义（主区 abs=344,207,219 / 344,207,545 / 344,210,611）。
 *
 * <p>落盘流程：
 * <ol>
 *   <li>在目标同目录创建 {@code .tmp.<pid>.<12hex>} 临时文件（{@code CREATE_NEW}）；</li>
 *   <li>通过 {@link FileChannel} 写入全部字节并 {@code force(true)}（flush + fsync；文件系统不支持 fsync 时仅 warn 不阻断）；</li>
 *   <li>关闭句柄并校验临时文件字节数等于预期（<b>唯一保护点</b>，此时尚未替换目标）；</li>
 *   <li>{@link Files#move}（{@code ATOMIC_MOVE, REPLACE_EXISTING}；不支持原子移动时回落 {@code REPLACE_EXISTING}；
 *       Windows 下遇 {@code AccessDeniedException}/{@link FileSystemException} 最多重试 5 次）；</li>
 *   <li>替换后再次 {@link Files#size} 仅作断言/日志（此时原文件已被替换，不得因该检查抛错）；
 *       写入、替换前校验或移动失败均清理临时文件、保留原目标文件并抛出 {@link IOException}。</li>
 * </ol>
 *
 * <p><b>边界声明</b>：本工具仅保障字节级原子落盘与落盘字节数一致（防进程崩溃半文件、防网络盘/云同步静默截断），
 * 不承诺业务报告或内容语义的完整性。
 */
public final class AtomicFileWriter {

    private static final Logger log = LoggerFactory.getLogger(AtomicFileWriter.class);

    static final int WINDOWS_MOVE_MAX_RETRIES = 5;
    private static final long WINDOWS_RETRY_BASE_DELAY_MS = 20L;
    private static final int TEMP_CREATE_MAX_ATTEMPTS = 3;
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final long PID = ProcessHandle.current().pid();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private AtomicFileWriter() {}

    /**
     * 以 UTF-8 编码原子写入文本内容。
     *
     * @param target  目标文件路径（父目录须已存在）
     * @param content 文本内容（null 视为空串）
     * @throws IOException 写入、替换前字节数校验或移动失败（原文件保留）
     */
    public static void writeUtf8(Path target, String content) throws IOException {
        byte[] bytes = content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8);
        writeBytes(target, bytes);
    }

    /**
     * 原子写入字节数组：同目录临时文件 → 写入 → flush/fsync → 校验临时文件字节数 → move。
     *
     * @param target 目标文件路径（父目录须已存在）
     * @param bytes  待写入字节（null 视为空字节数组）
     * @throws IOException 写入、替换前字节数校验或移动失败（原文件保留）
     */
    public static void writeBytes(Path target, byte[] bytes) throws IOException {
        Objects.requireNonNull(target, "target must not be null");
        byte[] payload = bytes != null ? bytes : new byte[0];
        Path normalizedTarget = target.toAbsolutePath().normalize();
        Path parent = normalizedTarget.getParent();
        if (parent == null) {
            throw new IOException("Target path has no parent directory: " + target);
        }

        Set<PosixFilePermission> existingPerms = null;
        if (Files.exists(normalizedTarget)) {
            try {
                existingPerms = Files.getPosixFilePermissions(normalizedTarget);
            } catch (UnsupportedOperationException | IOException ignored) {
                // Windows / 非 POSIX 文件系统跳过权限保留
            }
        }

        Path tmpPath = null;
        boolean moved = false;
        try {
            FileChannel channel = null;
            for (int attempt = 0; attempt < TEMP_CREATE_MAX_ATTEMPTS; attempt++) {
                Path candidate = parent.resolve(buildTempFileName());
                try {
                    channel = FileChannel.open(candidate,
                            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                    tmpPath = candidate;
                    break;
                } catch (FileAlreadyExistsException collision) {
                    if (attempt + 1 >= TEMP_CREATE_MAX_ATTEMPTS) {
                        throw collision;
                    }
                }
            }
            if (tmpPath == null || channel == null) {
                throw new IOException("Failed to create temp file in " + parent);
            }

            try (FileChannel ch = channel) {
                ByteBuffer buf = ByteBuffer.wrap(payload);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                try {
                    ch.force(true);
                } catch (IOException | UnsupportedOperationException fsyncErr) {
                    // 对齐 CC 2.1.334 (abs=344,211,695)：不支持 fsync 的文件系统仅 warn 不阻断
                    log.warn("AtomicFileWriter: fsync unsupported or failed for {}: {}",
                            tmpPath, fsyncErr.getMessage());
                }
            }

            if (existingPerms != null) {
                try {
                    Files.setPosixFilePermissions(tmpPath, existingPerms);
                } catch (UnsupportedOperationException | IOException ignored) {
                    // 非 POSIX 或不可设置权限时跳过
                }
            }

            // 替换前先核验临时文件字节数，避免截断内容覆盖原文件
            verifyOnDiskSize(tmpPath, payload.length);

            moveWithRetry(tmpPath, normalizedTarget);
            moved = true;

            // 替换前的字节数校验（verifyOnDiskSize 上行）是唯一保护：临时文件大小不对则不会 move，
            //   原目标文件保持不变。替换后的 stat 只作断言/日志 —— 此时原文件已被替换，若再把它当失败抛出，
            //   调用方看到「失败」但目标文件其实已被覆盖，正是「先替换再校验」的错误形态。
            assertPostReplaceSize(normalizedTarget, payload.length);
        } finally {
            if (tmpPath != null && !moved) {
                try {
                    Files.deleteIfExists(tmpPath);
                } catch (IOException cleanupErr) {
                    log.warn("AtomicFileWriter: failed to delete temp file {}: {}",
                            tmpPath, cleanupErr.getMessage());
                }
            }
        }
    }

    /**
     * 校验磁盘文件字节数是否等于预期 · 对齐 CC 2.1.334 {@code writeTextContent} (abs=344,207,545)。
     */
    static void verifyOnDiskSize(Path path, long expectedBytes) throws IOException {
        long actualBytes = Files.size(path);
        if (actualBytes != expectedBytes) {
            throw new IOException(
                    "Write verification failed: " + path + " is " + actualBytes
                            + " bytes on disk, expected " + expectedBytes
                            + ". The filesystem may have silently truncated the write (network drive / cloud sync).");
        }
    }

    /**
     * 替换后的字节数核验 · 仅断言/日志，<b>不作为保护</b>。
     *
     * <p>move 之前已校验临时文件大小，正常路径下目标文件必然等于预期；且 move 成功后原文件
     * 已被替换、无法回滚。因此这里发现不一致只记录错误，不抛异常 —— 若抛异常，调用方会看到
     * 「写失败但文件已被覆盖」，正是先替换后校验的缺陷形态。
     */
    private static void assertPostReplaceSize(Path target, long expectedBytes) {
        try {
            long actualBytes = Files.size(target);
            if (actualBytes != expectedBytes) {
                log.error("AtomicFileWriter: post-replace size mismatch for {}: {} bytes on disk, expected {} "
                                + "(pre-move temp verification passed; original already replaced)",
                        target, actualBytes, expectedBytes);
            }
        } catch (IOException e) {
            log.warn("AtomicFileWriter: post-replace size check failed for {}: {}", target, e.getMessage());
        }
    }

    private static void moveWithRetry(Path tmpPath, Path target) throws IOException {
        boolean useAtomic = true;
        int retryCount = 0;
        while (true) {
            try {
                if (useAtomic) {
                    Files.move(tmpPath, target,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.move(tmpPath, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AtomicMoveNotSupportedException e) {
                if (!useAtomic) {
                    throw e;
                }
                useAtomic = false;
                if (log.isDebugEnabled()) {
                    log.debug("AtomicFileWriter: ATOMIC_MOVE unsupported for {}, falling back to REPLACE_EXISTING: {}",
                            target, e.getMessage());
                }
            } catch (FileSystemException e) {
                // AccessDeniedException 继承自 FileSystemException
                if (!isRetryableWindowsMoveFailure(e) || retryCount >= WINDOWS_MOVE_MAX_RETRIES) {
                    throw e;
                }
                retryCount++;
                long delayMs = WINDOWS_RETRY_BASE_DELAY_MS * (1L << (retryCount - 1));
                log.warn("AtomicFileWriter: Windows move failed ({}) for {}, retry {}/{} after {}ms",
                        e.getClass().getSimpleName(), target, retryCount, WINDOWS_MOVE_MAX_RETRIES, delayMs);
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    e.addSuppressed(ie);
                    throw e;
                }
            }
        }
    }

    private static boolean isRetryableWindowsMoveFailure(FileSystemException e) {
        if (!IS_WINDOWS) {
            return false;
        }
        return !(e instanceof NoSuchFileException) && !(e instanceof NotDirectoryException);
    }

    private static String buildTempFileName() {
        byte[] rand = new byte[6];
        ThreadLocalRandom.current().nextBytes(rand);
        StringBuilder sb = new StringBuilder(32);
        sb.append(".tmp.").append(PID).append('.');
        for (byte b : rand) {
            sb.append(HEX[(b >>> 4) & 0x0f]);
            sb.append(HEX[b & 0x0f]);
        }
        return sb.toString();
    }
}
