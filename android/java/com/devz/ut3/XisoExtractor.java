package com.devz.ut3;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads an Xbox 360 disc image (XDVDFS, with or without the game partition's
 * offset) and unpacks its files. The player's own disc: nothing is bundled.
 */
final class XisoExtractor {
    interface Progress {
        void update(long done, long total);
    }

    static final class Entry {
        final String path;
        final long position;
        final long size;

        Entry(String path, long position, long size) {
            this.path = path;
            this.position = position;
            this.size = size;
        }
    }

    private static final int SECTOR = 2048;
    // Offsets of the game partition in the usual image layouts (raw dump, XGD2, XGD1/3...).
    private static final long[] BASES = {0L, 0xFD90000L, 0x2080000L, 0x18300000L};
    private static final byte[] MAGIC = "MICROSOFT*XBOX*MEDIA".getBytes();

    private final FileChannel channel;
    private final long base;
    private final long rootSector;
    private final long rootSize;
    private volatile boolean cancelled;

    /** Offset of the game partition in the image, or -1 when it is not an Xbox 360 disc. */
    static long findBase(FileChannel channel) {
        for (long base : BASES) {
            try {
                ByteBuffer buffer = ByteBuffer.allocate(MAGIC.length);
                if (channel.read(buffer, base + 32L * SECTOR) == MAGIC.length
                        && java.util.Arrays.equals(buffer.array(), MAGIC)) {
                    return base;
                }
            } catch (IOException e) {
                // Try the next layout.
            }
        }
        return -1;
    }

    XisoExtractor(FileChannel channel) throws IOException {
        this.channel = channel;
        base = findBase(channel);
        if (base < 0) {
            throw new IOException("not an Xbox 360 disc image");
        }
        ByteBuffer volume = read(base + 32L * SECTOR, 32);
        rootSector = volume.getInt(20) & 0xFFFFFFFFL;
        rootSize = volume.getInt(24) & 0xFFFFFFFFL;
    }

    void cancel() {
        cancelled = true;
    }

    private ByteBuffer read(long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, position + buffer.position());
            if (n <= 0) {
                throw new IOException("unexpected end of the disc image");
            }
        }
        buffer.flip();
        return buffer;
    }

    /** Every file of the disc, with its position in the image. */
    List<Entry> list() throws IOException {
        List<Entry> files = new ArrayList<>();
        walkDirectory(rootSector, rootSize, "", files, 0);
        return files;
    }

    static long totalSize(List<Entry> files) {
        long total = 0;
        for (Entry entry : files) {
            total += entry.size;
        }
        return total;
    }

    private void walkDirectory(long sector, long size, String prefix, List<Entry> out, int depth)
            throws IOException {
        if (size == 0 || size > (64L << 20) || depth > 32) {
            return;
        }
        ByteBuffer table = read(base + sector * SECTOR, (int) size);
        walkEntry(table, 0, prefix, out, depth, new int[]{0});
    }

    private void walkEntry(ByteBuffer table, int offset, String prefix, List<Entry> out, int depth,
                           int[] visited) throws IOException {
        if (offset + 14 > table.limit() || ++visited[0] > 200000) {
            return;
        }
        int left = table.getShort(offset) & 0xFFFF;
        int right = table.getShort(offset + 2) & 0xFFFF;
        if (left == 0xFFFF) {
            return; // padding: an empty directory
        }
        long sector = table.getInt(offset + 4) & 0xFFFFFFFFL;
        long size = table.getInt(offset + 8) & 0xFFFFFFFFL;
        int attributes = table.get(offset + 12) & 0xFF;
        int length = table.get(offset + 13) & 0xFF;
        if (offset + 14 + length > table.limit()) {
            return;
        }
        byte[] raw = new byte[length];
        for (int i = 0; i < length; i++) {
            raw[i] = table.get(offset + 14 + i);
        }
        String name = new String(raw, java.nio.charset.StandardCharsets.ISO_8859_1);

        if (left != 0) {
            walkEntry(table, left * 4, prefix, out, depth, visited);
        }
        boolean safe = !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0;
        if (safe) {
            if ((attributes & 0x10) != 0) {
                walkDirectory(sector, size, prefix + name + "/", out, depth + 1);
            } else {
                out.add(new Entry(prefix + name, base + sector * SECTOR, size));
            }
        }
        if (right != 0) {
            walkEntry(table, right * 4, prefix, out, depth, visited);
        }
    }

    /** Writes the files under {@code target}; returns false when cancelled. */
    boolean extract(List<Entry> files, File target, Progress progress) throws IOException {
        long total = totalSize(files);
        long done = 0;
        ByteBuffer buffer = ByteBuffer.allocateDirect(4 << 20);
        long lastReport = 0;
        for (Entry entry : files) {
            File out = new File(target, entry.path);
            File parent = out.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("cannot create " + parent);
            }
            try (FileOutputStream stream = new FileOutputStream(out)) {
                FileChannel to = stream.getChannel();
                long position = entry.position;
                long remaining = entry.size;
                while (remaining > 0) {
                    if (cancelled) {
                        return false;
                    }
                    buffer.clear();
                    buffer.limit((int) Math.min(buffer.capacity(), remaining));
                    int n = channel.read(buffer, position);
                    if (n <= 0) {
                        throw new IOException("unexpected end of the disc image in " + entry.path);
                    }
                    buffer.flip();
                    while (buffer.hasRemaining()) {
                        to.write(buffer);
                    }
                    position += n;
                    remaining -= n;
                    done += n;
                    long now = System.nanoTime();
                    if (progress != null && now - lastReport > 250_000_000L) {
                        lastReport = now;
                        progress.update(done, total);
                    }
                }
            }
        }
        if (progress != null) {
            progress.update(total, total);
        }
        return true;
    }
}
