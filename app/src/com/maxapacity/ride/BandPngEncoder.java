package com.maxapacity.ride;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Pure-Java 32-color Median-Cut adaptive quantizer + indexed PNG (colorType=3)
 * encoder. Compresses 212x520 dark map frames down to ~5-12 KB for fast SPP v2
 * transfer to the Xiaomi Smart Band 11.
 */
final class BandPngEncoder {

    private static final int MAX_PALETTE_COLORS = 32;
    private static final int HIST_SIZE = 32768; // 5-bit RGB555
    private static final byte[] PNG_SIGNATURE = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private BandPngEncoder() {
    }

    /** Encodes an Android {@link Bitmap} to a 32-color indexed PNG byte array. */
    static byte[] encode(Bitmap bitmap) {
        if (bitmap == null) {
            throw new IllegalArgumentException("bitmap == null");
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        return encodeArgb(pixels, w, h);
    }

    /**
     * Encodes raw ARGB_8888 pixels ({@code 0xAARRGGBB}) to a valid 32-color
     * indexed PNG. Usable directly on plain JVM unit tests without native Bitmap.
     */
    static byte[] encodeArgb(int[] pixels, int w, int h) {
        if (pixels == null || w <= 0 || h <= 0 || pixels.length < w * h) {
            throw new IllegalArgumentException("Invalid pixel buffer or dimensions");
        }

        int totalPixels = w * h;

        // 1. Accumulate RGB555 histogram with exact 8-bit channel sums.
        int[] counts = new int[HIST_SIZE];
        int[] sumR = new int[HIST_SIZE];
        int[] sumG = new int[HIST_SIZE];
        int[] sumB = new int[HIST_SIZE];
        int uniqueBins = 0;

        for (int i = 0; i < totalPixels; i++) {
            int argb = pixels[i];
            int r = (argb >>> 16) & 0xFF;
            int g = (argb >>> 8) & 0xFF;
            int b = argb & 0xFF;
            int key = ((r >>> 3) << 10) | ((g >>> 3) << 5) | (b >>> 3);
            if (counts[key] == 0) {
                uniqueBins++;
            }
            counts[key]++;
            sumR[key] += r;
            sumG[key] += g;
            sumB[key] += b;
        }

        // Compact non-empty bins.
        int[] binKeys = new int[uniqueBins];
        int[] binR = new int[uniqueBins];
        int[] binG = new int[uniqueBins];
        int[] binB = new int[uniqueBins];
        int[] binCnt = new int[uniqueBins];
        int[] order = new int[uniqueBins];

        int idx = 0;
        for (int k = 0; k < HIST_SIZE; k++) {
            int c = counts[k];
            if (c > 0) {
                binKeys[idx] = k;
                binR[idx] = (sumR[k] + (c >>> 1)) / c;
                binG[idx] = (sumG[k] + (c >>> 1)) / c;
                binB[idx] = (sumB[k] + (c >>> 1)) / c;
                binCnt[idx] = c;
                order[idx] = idx;
                idx++;
            }
        }

        // 2. Median-Cut subdivision up to 32 palette boxes.
        List<ColorBox> boxes = new ArrayList<>(MAX_PALETTE_COLORS);
        boxes.add(new ColorBox(0, uniqueBins, order, binR, binG, binB, binCnt));

        while (boxes.size() < MAX_PALETTE_COLORS) {
            int bestIdx = -1;
            long bestScore = -1L;
            for (int i = 0; i < boxes.size(); i++) {
                ColorBox box = boxes.get(i);
                if (box.canSplit() && box.score > bestScore) {
                    bestScore = box.score;
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) {
                break;
            }

            ColorBox target = boxes.get(bestIdx);
            int[] channelVals = target.widestChannel == 0 ? binR
                    : (target.widestChannel == 1 ? binG : binB);
            quickSort(order, target.start, target.end - 1, channelVals);

            int half = target.pixelCount / 2;
            int acc = 0;
            int split = target.start + 1;
            for (int i = target.start; i < target.end - 1; i++) {
                acc += binCnt[order[i]];
                if (acc >= half) {
                    split = i + 1;
                    break;
                }
            }

            boxes.set(bestIdx, new ColorBox(target.start, split, order, binR, binG, binB, binCnt));
            boxes.add(new ColorBox(split, target.end, order, binR, binG, binB, binCnt));
        }

        // 3. Compute palette entries (sorted by luminance for optimal deflate runs).
        int palSize = Math.max(1, boxes.size());
        int[] palR = new int[palSize];
        int[] palG = new int[palSize];
        int[] palB = new int[palSize];

        for (int i = 0; i < palSize; i++) {
            ColorBox box = boxes.get(i);
            long sr = 0;
            long sg = 0;
            long sb = 0;
            long sc = 0;
            for (int j = box.start; j < box.end; j++) {
                int bIdx = order[j];
                int k = binKeys[bIdx];
                sr += sumR[k];
                sg += sumG[k];
                sb += sumB[k];
                sc += counts[k];
            }
            if (sc > 0) {
                palR[i] = clampByte((int) ((sr + (sc >>> 1)) / sc));
                palG[i] = clampByte((int) ((sg + (sc >>> 1)) / sc));
                palB[i] = clampByte((int) ((sb + (sc >>> 1)) / sc));
            }
        }

        // Simple insertion sort of palette by luminance (palSize <= 32).
        for (int i = 1; i < palSize; i++) {
            int r = palR[i];
            int g = palG[i];
            int b = palB[i];
            int lum = 30 * r + 59 * g + 11 * b;
            int j = i - 1;
            while (j >= 0 && (30 * palR[j] + 59 * palG[j] + 11 * palB[j]) > lum) {
                palR[j + 1] = palR[j];
                palG[j + 1] = palG[j];
                palB[j + 1] = palB[j];
                j--;
            }
            palR[j + 1] = r;
            palG[j + 1] = g;
            palB[j + 1] = b;
        }

        // 4. Build fast RGB555 -> palette index LUT for every occupied bin.
        byte[] lut = new byte[HIST_SIZE];
        for (int i = 0; i < uniqueBins; i++) {
            int r = binR[i];
            int g = binG[i];
            int b = binB[i];
            int bestP = 0;
            int bestDist = Integer.MAX_VALUE;
            for (int p = 0; p < palSize; p++) {
                int dr = r - palR[p];
                int dg = g - palG[p];
                int db = b - palB[p];
                int dist = dr * dr + dg * dg + db * db;
                if (dist < bestDist) {
                    bestDist = dist;
                    bestP = p;
                    if (dist == 0) {
                        break;
                    }
                }
            }
            lut[binKeys[i]] = (byte) bestP;
        }

        // 5. Assemble unfiltered indexed PNG scanlines (filter byte 0 + w palette indices).
        byte[] scanlines = new byte[h * (1 + w)];
        int src = 0;
        int dst = 0;
        for (int y = 0; y < h; y++) {
            scanlines[dst++] = 0; // Filter type 0 (None)
            for (int x = 0; x < w; x++) {
                int argb = pixels[src++];
                int key = (((argb >>> 16) & 0xF8) << 7)
                        | (((argb >>> 8) & 0xF8) << 2)
                        | ((argb & 0xF8) >>> 3);
                scanlines[dst++] = lut[key];
            }
        }

        // 6. Compress scanlines with zlib BEST_COMPRESSION.
        byte[] idat = zlibCompress(scanlines);

        // 7. Write PNG file: signature + IHDR + PLTE + IDAT + IEND.
        ByteArrayOutputStream out = new ByteArrayOutputStream(idat.length + palSize * 3 + 128);
        out.write(PNG_SIGNATURE, 0, PNG_SIGNATURE.length);

        byte[] ihdr = new byte[13];
        putIntBE(ihdr, 0, w);
        putIntBE(ihdr, 4, h);
        ihdr[8] = 8; // bit depth = 8
        ihdr[9] = 3; // color type = 3 (indexed-color)
        ihdr[10] = 0; // compression = deflate
        ihdr[11] = 0; // filter = adaptive
        ihdr[12] = 0; // interlace = none
        writeChunk(out, 'I', 'H', 'D', 'R', ihdr);

        byte[] plte = new byte[palSize * 3];
        for (int i = 0; i < palSize; i++) {
            plte[i * 3] = (byte) palR[i];
            plte[i * 3 + 1] = (byte) palG[i];
            plte[i * 3 + 2] = (byte) palB[i];
        }
        writeChunk(out, 'P', 'L', 'T', 'E', plte);

        writeChunk(out, 'I', 'D', 'A', 'T', idat);
        writeChunk(out, 'I', 'E', 'N', 'D', new byte[0]);

        return out.toByteArray();
    }

    private static final class ColorBox {
        final int start;
        final int end;
        final int pixelCount;
        final int widestChannel;
        final int maxRange;
        final long score;

        ColorBox(int start, int end, int[] order, int[] binR, int[] binG, int[] binB, int[] binCnt) {
            this.start = start;
            this.end = end;

            int minR = 255, maxR = 0;
            int minG = 255, maxG = 0;
            int minB = 255, maxB = 0;
            int total = 0;

            for (int i = start; i < end; i++) {
                int bIdx = order[i];
                int r = binR[bIdx];
                int g = binG[bIdx];
                int b = binB[bIdx];
                if (r < minR) minR = r;
                if (r > maxR) maxR = r;
                if (g < minG) minG = g;
                if (g > maxG) maxG = g;
                if (b < minB) minB = b;
                if (b > maxB) maxB = b;
                total += binCnt[bIdx];
            }

            this.pixelCount = total;
            int rRange = maxR - minR;
            int gRange = maxG - minG;
            int bRange = maxB - minB;

            if (gRange >= rRange && gRange >= bRange) {
                this.widestChannel = 1;
                this.maxRange = gRange;
            } else if (rRange >= bRange) {
                this.widestChannel = 0;
                this.maxRange = rRange;
            } else {
                this.widestChannel = 2;
                this.maxRange = bRange;
            }

            // Favor wide color spread (preserves bright Voltage Yellow / Tron Cyan
            // accents on dark maps) weighted mildly by log2(pixelCount).
            int logWeight = 1 + (31 - Integer.numberOfLeadingZeros(Math.max(1, total)));
            this.score = (long) this.maxRange * (long) this.maxRange * logWeight;
        }

        boolean canSplit() {
            return (end - start) > 1 && maxRange > 0;
        }
    }

    private static void quickSort(int[] order, int lo, int hi, int[] keys) {
        if (lo >= hi) {
            return;
        }
        int pivot = keys[order[(lo + hi) >>> 1]];
        int i = lo;
        int j = hi;
        while (i <= j) {
            while (keys[order[i]] < pivot) i++;
            while (keys[order[j]] > pivot) j--;
            if (i <= j) {
                int tmp = order[i];
                order[i] = order[j];
                order[j] = tmp;
                i++;
                j--;
            }
        }
        if (lo < j) quickSort(order, lo, j, keys);
        if (i < hi) quickSort(order, i, hi, keys);
    }

    private static byte[] zlibCompress(byte[] raw) {
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, raw.length / 8));
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n > 0) {
                    out.write(buf, 0, n);
                } else if (deflater.needsInput()) {
                    break;
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static void writeChunk(ByteArrayOutputStream out, char c0, char c1, char c2, char c3,
                                   byte[] data) {
        byte[] header = new byte[8];
        putIntBE(header, 0, data.length);
        header[4] = (byte) c0;
        header[5] = (byte) c1;
        header[6] = (byte) c2;
        header[7] = (byte) c3;

        CRC32 crc = new CRC32();
        crc.update(header, 4, 4);
        if (data.length > 0) {
            crc.update(data);
        }

        byte[] crcBytes = new byte[4];
        putIntBE(crcBytes, 0, (int) crc.getValue());

        out.write(header, 0, 8);
        if (data.length > 0) {
            out.write(data, 0, data.length);
        }
        out.write(crcBytes, 0, 4);
    }

    private static void putIntBE(byte[] b, int off, int val) {
        b[off] = (byte) (val >>> 24);
        b[off + 1] = (byte) (val >>> 16);
        b[off + 2] = (byte) (val >>> 8);
        b[off + 3] = (byte) val;
    }

    private static int clampByte(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
