import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * War Thunder .yup manifest tool (standalone prototype).
 *
 * warthunder.yup is a bencoded structure:
 *   d 10:created by ... 4:info d 5:files l d 6:length i..e 4:path l .. e 4:sha1 20:.. e e e
 *
 * Usage:
 *   java YupTool.java <manifest.yup>                 -> summary
 *   java YupTool.java <manifest.yup> --dump N        -> first N entries
 *   java YupTool.java <manifest.yup> --verify <dir>  -> checksum comparison
 */
public class YupTool {

    static final class Bencode {
        private final byte[] d;
        private int p;

        Bencode(byte[] d) { this.d = d; }

        Object parse() {
            int c = d[p];
            if (c == 'd') {
                p++;
                var m = new LinkedHashMap<String, Object>();
                while (p < d.length && d[p] != 'e') {
                    String k = str(parse());
                    m.put(k, parse());
                }
                p++;
                return m;
            }
            if (c == 'l') {
                p++;
                var l = new ArrayList<Object>();
                while (p < d.length && d[p] != 'e') l.add(parse());
                p++;
                return l;
            }
            if (c == 'i') {
                p++;
                int s = p;
                while (d[p] != 'e') p++;
                long v = Long.parseLong(new String(d, s, p - s, StandardCharsets.US_ASCII));
                p++;
                return v;
            }
            int s = p;
            while (d[p] != ':') p++;
            int n = Integer.parseInt(new String(d, s, p - s, StandardCharsets.US_ASCII));
            p++;
            byte[] b = Arrays.copyOfRange(d, p, p + n);
            p += n;
            return b;
        }
    }

    static String str(Object o) {
        if (o instanceof byte[] b) return new String(b, StandardCharsets.UTF_8);
        return String.valueOf(o);
    }

    static byte[] bytes(Object o) {
        if (o instanceof byte[] b) return b;
        throw new IllegalStateException("expected string, got " + o.getClass());
    }

    static long num(Object o) {
        if (o instanceof Long l) return l;
        throw new IllegalStateException("expected int, got " + o.getClass());
    }

    static String hex(byte[] b) {
        var sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** One file record out of the manifest. */
    record Entry(String path, long length, long mtime, String sha1, String attr, Long zipLength, List<String> zipPath) {}

    @SuppressWarnings("unchecked")
    static List<Entry> readEntries(Path yup) throws IOException {
        byte[] raw = Files.readAllBytes(yup);
        var root = (Map<String, Object>) new Bencode(raw).parse();
        var info = (Map<String, Object>) root.get("info");
        var files = (List<Object>) info.get("files");

        var out = new ArrayList<Entry>(files.size());
        for (int idx = 0; idx < files.size(); idx++) {
            Object o = files.get(idx);
            if (!(o instanceof Map)) {
                System.out.println("DEBUG: element " + idx + " of " + files.size()
                        + " is " + o.getClass().getSimpleName() + " -> " + o);
                continue;
            }
            var f = (Map<String, Object>) o;
            var pathParts = (List<Object>) f.get("path");
            var sb = new StringBuilder();
            for (Object part : pathParts) {
                if (sb.length() > 0) sb.append('/');
                sb.append(str(part));
            }
            String sha1 = f.containsKey("sha1") ? hex(bytes(f.get("sha1"))) : null;
            String attr = f.containsKey("attr") ? str(f.get("attr")) : null;
            Long zipLen = null;
            List<String> zipPath = null;
            if (f.containsKey("zip")) zipLen = num(f.get("zip"));
            if (f.containsKey("zipp")) {
                zipPath = new ArrayList<>();
                for (Object part : (List<Object>) f.get("zipp")) zipPath.add(str(part));
            }
            out.add(new Entry(sb.toString(), num(f.get("length")),
                    f.containsKey("mtime") ? num(f.get("mtime")) : 0L,
                    sha1, attr, zipLen, zipPath));
        }
        return out;
    }

    static String human(long n) {
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        double v = n;
        int i = 0;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format("%.2f %s", v, u[i]);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: YupTool.java <manifest.yup> [--dump N | --verify <gameDir>]");
            return;
        }
        Path yup = Path.of(args[0]);
        long t0 = System.nanoTime();
        List<Entry> entries = readEntries(yup);
        long ms = (System.nanoTime() - t0) / 1_000_000;

        long total = 0, withSha = 0;
        var attrs = new TreeMap<String, Integer>();
        long zipCount = 0;
        for (Entry e : entries) {
            total += e.length();
            if (e.sha1() != null) withSha++;
            attrs.merge(e.attr() == null ? "<none>" : e.attr(), 1, Integer::sum);
            if (e.zipPath() != null) zipCount++;
        }

        System.out.println("manifest : " + yup);
        System.out.println("parsed in: " + ms + " ms");
        System.out.println("entries  : " + entries.size());
        System.out.println("total    : " + human(total) + "  (" + total + " bytes)");
        System.out.println("w/ sha1  : " + withSha + "   w/o sha1: " + (entries.size() - withSha));
        System.out.println("zip inner: " + zipCount);
        System.out.println("attr     : " + attrs);

        entries.stream()
                .sorted(Comparator.comparingLong(Entry::length).reversed())
                .limit(15)
                .forEach(e -> System.out.printf("  %-45s %12s  %s%n",
                        e.path(), human(e.length()), e.sha1() == null ? "-" : e.sha1().substring(0, 12) + ".."));

        if (args.length >= 3 && args[1].equals("--dump")) {
            int n = Integer.parseInt(args[2]);
            System.out.println("--- first " + n + " entries ---");
            for (int i = 0; i < Math.min(n, entries.size()); i++) {
                Entry e = entries.get(i);
                System.out.printf("%3d %-50s %10d %s%n", i, e.path(), e.length(), e.sha1());
            }
        }

        if (args.length >= 3 && args[1].equals("--verify")) {
            verify(entries, Path.of(args[2]));
        }
    }

    static void verify(List<Entry> entries, Path gameDir) throws Exception {
        System.out.println("--- verify against " + gameDir + " ---");
        int missing = 0, badSize = 0, badHash = 0, ok = 0, skipped = 0, markers = 0;
        var md = MessageDigest.getInstance("SHA-1");
        long t0 = System.nanoTime();
        int shown = 0;

        for (Entry e : entries) {
            if ("p".equals(e.attr())) { markers++; continue; }
            if (e.sha1() == null) { skipped++; continue; }
            Path f = gameDir.resolve(e.path());
            if (!Files.isRegularFile(f)) {
                missing++;
                if (shown++ < 25) System.out.println("MISSING  " + e.path());
                continue;
            }
            long len = Files.size(f);
            if (len != e.length()) {
                badSize++;
                if (shown++ < 25) System.out.printf("SIZE     %-55s local=%d manifest=%d%n", e.path(), len, e.length());
                continue;
            }
            md.reset();
            try (InputStream in = Files.newInputStream(f)) {
                byte[] buf = new byte[1 << 20];
                int r;
                while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
            }
            String got = hex(md.digest());
            if (got.equals(e.sha1())) ok++;
            else {
                badHash++;
                if (shown++ < 25) System.out.printf("HASH     %-55s local=%s manifest=%s%n",
                        e.path(), got.substring(0, 12) + "..", e.sha1().substring(0, 12) + "..");
            }
        }

        System.out.println();
        System.out.println("ok       : " + ok);
        System.out.println("missing  : " + missing);
        System.out.println("bad size : " + badSize);
        System.out.println("bad hash : " + badHash);
        System.out.println("no sha1  : " + skipped);
        System.out.println("markers  : " + markers);
        System.out.println("elapsed  : " + (System.nanoTime() - t0) / 1_000_000_000 + " s");
    }
}
