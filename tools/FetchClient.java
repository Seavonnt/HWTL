import org.jackhuang.hmcl.wt.*;

import java.net.InetSocketAddress;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * Downloads a bounded slice of a War Thunder client and verifies every file.
 *
 * Usage: java -cp HMCLCore/build/classes/java/main FetchClient.java \
 *            <manifest.yup> <minimal|hd|uhd_all|dev> <outDir> [maxBytes]
 */
public final class FetchClient {
    public static void main(String[] args) throws Exception {
        YupManifest manifest = YupManifest.parse(Path.of(args[0]));
        WtClientType type = WtClientType.valueOf(args[1].toUpperCase(Locale.ROOT));
        Path root = Path.of(args[2]);
        long maxBytes = args.length > 3 ? Long.parseLong(args[3]) : Long.MAX_VALUE;

        System.out.println("版本      : " + manifest.version() + "  circuit=" + type.circuitTag());
        String platform = WtPackFilter.currentPlatform();
        System.out.println("运行平台  : " + platform + "（按本机系统自动选择对应客户端）");
        var filter = WtPackFilter.of(manifest, type, platform);
        List<YupManifest.Entry> all = filter.select(manifest);
        long full = 0;
        for (var e : all) full += e.length();
        System.out.printf("该类型    : %d 文件 / %.2f GiB%n", all.size(), full / 1073741824.0);

        // 从小文件开始，让有限的时间覆盖尽量多的文件
        List<YupManifest.Entry> targets = new ArrayList<>(all);
        targets.sort(Comparator.comparingLong(YupManifest.Entry::length));

        // 可选的第 5 个参数：只下载路径里包含该子串的文件
        String pathFilter = args.length > 4 ? args[4] : null;

        List<YupManifest.Entry> picked = new ArrayList<>();
        long acc = 0;
        for (var e : targets) {
            if (pathFilter != null && !e.path().contains(pathFilter)) continue;
            if (acc + e.length() > maxBytes) break;
            picked.add(e);
            acc += e.length();
        }
        System.out.printf("本次目标  : %d 文件 / %.2f MiB%n%n", picked.size(), acc / 1048576.0);

        var downloader = new WtDownloader(manifest, picked, root,
                new InetSocketAddress("yuptracker.gaijinent.com", 27022));

        var start = System.currentTimeMillis();
        var result = downloader.run(48, new WtDownloader.Listener() {
            private long lastPrint = 0;

            @Override
            public void onLog(String message) {
                System.out.println("[log] " + message);
            }

            @Override
            public void onProgress(int completed, int total, long bytes) {
                long now = System.currentTimeMillis();
                if (now - lastPrint > 3000 || completed == total) {
                    lastPrint = now;
                    double seconds = Math.max(0.001, (now - start) / 1000.0);
                    System.out.printf("  进度 %d/%d 块  %.2f MiB  %.2f MiB/s%n",
                            completed, total, bytes / 1048576.0, bytes / 1048576.0 / seconds);
                }
            }
        });

        System.out.printf("%n下载结束  : %d/%d 块, %.2f MiB, %.1f 秒%n",
                result.pieces(), result.totalPieces(), result.bytes() / 1048576.0, result.elapsedMillis() / 1000.0);

        // 逐文件校验
        int ok = 0, missing = 0, bad = 0;
        for (var e : picked) {
            Path file = root.resolve(e.path());
            if (!Files.isRegularFile(file)) {
                missing++;
                continue;
            }
            if (Files.size(file) != e.length()) {
                bad++;
                System.out.println("  大小不符: " + e.path());
                continue;
            }
            if (e.sha1() == null) {
                continue;
            }
            String actual = sha1(Files.readAllBytes(file));
            if (actual.equals(e.sha1())) {
                ok++;
            } else {
                bad++;
                System.out.println("  哈希不符: " + e.path());
            }
        }
        System.out.printf("文件校验  : %d 通过 / %d 缺失 / %d 损坏 (共 %d)%n", ok, missing, bad, picked.size());
        if (missing > 0 || bad > 0) {
            System.exit(1);
        }
    }

    private static String sha1(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-1").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
