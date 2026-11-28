import org.jackhuang.hmcl.wt.*;

import java.net.InetSocketAddress;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * Downloads a single file out of the War Thunder swarm and verifies it.
 *
 * Usage: java -cp HMCLCore/build/classes/java/main FetchFile.java <manifest.yup> <entry.path> <outDir>
 */
public final class FetchFile {
    public static void main(String[] args) throws Exception {
        Path manifestPath = Path.of(args[0]);
        String target = args[1];
        Path outDir = Path.of(args[2]);

        YupManifest manifest = YupManifest.parse(manifestPath);
        WtTorrentLayout layout = WtTorrentLayout.of(manifest);

        YupManifest.Entry entry = manifest.entries().stream()
                .filter(e -> e.path().equals(target))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no such entry: " + target));

        System.out.println("目标      : " + entry.path());
        System.out.println("大小      : " + entry.length() + " 字节");
        System.out.println("sha1      : " + entry.sha1());
        System.out.println("info_hash : " + hex(manifest.infoHash()));

        List<Integer> pieces = layout.piecesCovering(List.of(entry));
        System.out.println("涉及分块  : " + pieces + "（共 " + pieces.size() + " 块）");

        WtBtClient client = new WtBtClient(manifest.infoHash());
        InetSocketAddress tracker = new InetSocketAddress("yuptracker.gaijinent.com", 27022);
        List<InetSocketAddress> peers = client.announce(tracker, 50);
        System.out.println("tracker   : 返回 " + peers.size() + " 个 peer");

        Map<Integer, byte[]> data = client.download(
                pieces,
                layout::pieceSize,
                layout::pieceHash,
                peers,
                new WtBtClient.Progress() {
                    @Override
                    public void onPiece(int pieceIndex, int completed, int total) {
                        System.out.println("  ✅ 分块 " + pieceIndex + " 校验通过 (" + completed + "/" + total + ")");
                    }

                    @Override
                    public void onPeerFailure(InetSocketAddress peer, int pieceIndex, java.io.IOException error) {
                        System.out.println("  ✗ " + peer.getAddress().getHostAddress() + ":" + peer.getPort()
                                + " -> " + error.getMessage());
                    }

                    @Override
                    public void onPieceFailed(int pieceIndex) {
                        System.out.println("  ❌ 分块 " + pieceIndex + " 没有 peer 能提供");
                    }
                });

        if (!data.keySet().containsAll(pieces)) {
            System.out.println("\n失败：只拿到 " + data.size() + "/" + pieces.size() + " 块");
            System.exit(1);
        }

        layout.writePiece(pieces.get(0), data.get(pieces.get(0)), outDir, Set.of(entry));
        // 多块文件需要逐块写入
        for (int i = 1; i < pieces.size(); i++) {
            layout.writePiece(pieces.get(i), data.get(pieces.get(i)), outDir, Set.of(entry));
        }

        Path file = outDir.resolve(entry.path());
        byte[] actual = sha1(Files.readAllBytes(file));
        System.out.println("\n写入      : " + file);
        System.out.println("实际 sha1 : " + hex(actual));
        System.out.println("期望 sha1 : " + entry.sha1());
        System.out.println(hex(actual).equals(entry.sha1()) ? "✅ 文件校验通过" : "❌ 文件校验失败");
        if (!hex(actual).equals(entry.sha1())) {
            System.exit(1);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static byte[] sha1(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-1").digest(data);
    }
}
