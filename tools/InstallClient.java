import org.jackhuang.hmcl.wt.*;

import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;

/**
 * Installs a War Thunder client using the same code path the launcher will use.
 *
 * Usage: java -cp HMCLCore/build/classes/java/main InstallClient.java \
 *            <manifest.yup> <minimal|hd|uhd_all|dev> <gameDir>
 *
 * The platform is detected from the host, so the same command installs the macOS client on
 * macOS and the Windows client on Windows.
 */
public final class InstallClient {
    public static void main(String[] args) throws Exception {
        YupManifest manifest = YupManifest.parse(Path.of(args[0]));
        WtClientType type = WtClientType.valueOf(args[1].toUpperCase(Locale.ROOT));
        Path root = Path.of(args[2]);
        Files.createDirectories(root);

        WtInstaller installer = new WtInstaller(manifest, root);
        System.out.println("游戏版本  : " + manifest.version());
        System.out.println("circuit   : " + type.circuitTag());
        System.out.println("目标平台  : " + installer.platform() + "（按本机系统自动选择）");
        System.out.println("安装目录  : " + root.toAbsolutePath());

        // 先用计划模式看看现状：已完整 / 缺多少
        var plan = installer.plan(type);
        System.out.printf("客户端    : %d 文件 / %.2f GiB%n", plan.selected().size(),
                plan.selected().stream().mapToLong(YupManifest.Entry::length).sum() / 1073741824.0);
        System.out.printf("已就位    : %d 文件%n", plan.present().size());
        System.out.printf("待下载    : %d 文件 / %.2f GiB%n%n", plan.missing().size(),
                plan.bytesToFetch() / 1073741824.0);

        if (plan.isComplete()) {
            System.out.println("客户端已完整，无需下载");
            return;
        }

        var result = installer.install(type, 32, new WtDownloader.Listener() {
            private long last = 0;

            @Override
            public void onLog(String message) {
                System.out.println("[log] " + message);
            }

            @Override
            public void onProgress(int completed, int total, long bytes) {
                long now = System.currentTimeMillis();
                if (now - last > 3000 || completed == total) {
                    last = now;
                    System.out.printf("  进度 %d/%d 块  %.2f MiB%n", completed, total, bytes / 1048576.0);
                }
            }
        });

        System.out.printf("%n下载结束  : %d/%d 块, %.2f MiB, %.1f 秒%n",
                result.pieces(), result.totalPieces(), result.bytes() / 1048576.0,
                result.elapsedMillis() / 1000.0);

        var after = installer.plan(type);
        System.out.printf("复查结果  : 已就位 %d / 待下载 %d%n", after.present().size(), after.missing().size());
    }
}
