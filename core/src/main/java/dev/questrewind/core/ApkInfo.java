package dev.questrewind.core;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;

/** Reads the package name and version straight from an APK's binary manifest, so files are checked before anything is uninstalled. */
public class ApkInfo {
    public String packageName = "";
    public String versionName = "";
    public String split = "";
    public long versionCode;

    public static ApkInfo read(File apk) throws IOException {
        try (ZipFile z = new ZipFile(apk)) {
            ZipEntry e = z.getEntry("AndroidManifest.xml");
            if (e == null) throw new UserError("This file is not an Android app: it has no manifest.");
            byte[] b;
            try (InputStream in = z.getInputStream(e)) { b = Util.readAll(in, 32 << 20); }
            ApkInfo a = parse(b);
            if (!Util.isPackage(a.packageName)) throw new UserError("This app has no valid package name.");
            return a;
        } catch (ZipException e) { throw new UserError("This file is damaged or is not an APK."); }
        catch (BufferUnderflowException | IndexOutOfBoundsException | IllegalArgumentException | NegativeArraySizeException e) { throw new UserError("This app's manifest could not be read."); }
    }

    static ApkInfo parse(byte[] data) {
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if ((b.getShort(0) & 0xffff) != 0x0003) throw new IllegalArgumentException("not binary XML");
        String[] strings = new String[0];
        int[] ids = new int[0];
        int pos = b.getShort(2) & 0xffff;
        ApkInfo a = new ApkInfo();
        while (pos + 8 <= data.length) {
            int type = b.getShort(pos) & 0xffff, head = b.getShort(pos + 2) & 0xffff, size = b.getInt(pos + 4);
            if (size < 8) throw new IllegalArgumentException("bad chunk");
            if (type == 0x0001) strings = pool(b, pos, head);
            else if (type == 0x0180) {
                ids = new int[(size - head) / 4];
                for (int i = 0; i < ids.length; i++) ids[i] = b.getInt(pos + head + i * 4);
            } else if (type == 0x0102) {
                int ext = pos + head;
                if (!"manifest".equals(strings[b.getInt(ext + 4)])) throw new IllegalArgumentException("no manifest element");
                int start = b.getShort(ext + 8) & 0xffff, each = b.getShort(ext + 10) & 0xffff, count = b.getShort(ext + 12) & 0xffff;
                long major = 0;
                for (int i = 0; i < count; i++) {
                    int at = ext + start + i * each;
                    int nameIdx = b.getInt(at + 4), raw = b.getInt(at + 8), val = b.getInt(at + 16);
                    int valType = b.get(at + 15) & 0xff;
                    int res = nameIdx < ids.length ? ids[nameIdx] : 0;
                    String name = strings[nameIdx];
                    String text = raw >= 0 ? strings[raw] : valType == 3 ? strings[val] : "";
                    if (res == 0x0101021b) a.versionCode = val & 0xffffffffL;
                    else if (res == 0x01010576) major = val & 0xffffffffL;
                    else if (res == 0x0101021c) a.versionName = text;
                    else if (res == 0 && "package".equals(name)) a.packageName = text;
                    else if (res == 0 && "split".equals(name)) a.split = text;
                }
                a.versionCode |= major << 32;
                return a;
            }
            pos += size;
        }
        throw new IllegalArgumentException("no manifest element");
    }

    private static String[] pool(ByteBuffer b, int pos, int head) {
        int count = b.getInt(pos + 8), flags = b.getInt(pos + 16), start = b.getInt(pos + 20);
        if (count < 0 || count > b.capacity() / 4) throw new IllegalArgumentException("bad string pool");
        boolean utf8 = (flags & 0x100) != 0;
        String[] out = new String[count];
        for (int i = 0; i < count; i++) {
            int p = pos + start + b.getInt(pos + head + i * 4);
            if (utf8) {
                p += (b.get(p) & 0x80) != 0 ? 2 : 1;
                int n = b.get(p++) & 0xff;
                if ((n & 0x80) != 0) n = (n & 0x7f) << 8 | b.get(p++) & 0xff;
                out[i] = new String(b.array(), p, n, StandardCharsets.UTF_8);
            } else {
                int n = b.getShort(p) & 0xffff;
                p += 2;
                if ((n & 0x8000) != 0) { n = (n & 0x7fff) << 16 | b.getShort(p) & 0xffff; p += 2; }
                out[i] = new String(b.array(), p, n * 2, StandardCharsets.UTF_16LE);
            }
        }
        return out;
    }
}
