import org.jackhuang.hmcl.wt.*;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Measures how many announced peers accept a µTP handshake plus a BitTorrent handshake.
 *
 * Usage: java -cp HMCLCore/build/classes/java/main UtpProbe.java <manifest.yup> [count]
 */
public final class UtpProbe {
    public static void main(String[] args) throws Exception {
        YupManifest manifest = YupManifest.parse(Path.of(args[0]));
        int limit = args.length > 1 ? Integer.parseInt(args[1]) : 60;

        WtBtClient client = new WtBtClient(manifest.infoHash());
        Set<InetSocketAddress> collected = new LinkedHashSet<>();
        for (int i = 0; i < 6 && collected.size() < limit; i++) {
            try {
                collected.addAll(client.announce(
                        new InetSocketAddress("yuptracker.gaijinent.com", 27022), limit));
            } catch (java.io.IOException e) {
                System.out.println("announce 第 " + (i + 1) + " 次失败: " + e.getMessage());
            }
        }
        List<InetSocketAddress> peers = new ArrayList<>(collected);
        System.out.println("tracker 返回 " + peers.size() + " 个 peer");

        ExecutorService pool = Executors.newFixedThreadPool(32);
        List<Future<String>> futures = new ArrayList<>();
        for (InetSocketAddress peer : peers) {
            futures.add(pool.submit(() -> probe(manifest.infoHash(), peer)));
        }

        int ok = 0, failed = 0;
        for (Future<String> future : futures) {
            String result = future.get();
            if (result.startsWith("OK")) {
                ok++;
                System.out.println("  ✅ " + result);
            } else {
                failed++;
                if (failed <= 5) {
                    System.out.println("  ✗ " + result);
                }
            }
        }
        pool.shutdownNow();
        System.out.printf("%nµTP 可连: %d / %d%n", ok, peers.size());
    }

    private static String probe(byte[] infoHash, InetSocketAddress peer) {
        try (WtUtpConnection connection = WtUtpConnection.connect(peer, 3000)) {
            byte[] handshake = new byte[68];
            handshake[0] = 19;
            System.arraycopy("BitTorrent protocol".getBytes(), 0, handshake, 1, 19);
            System.arraycopy(infoHash, 0, handshake, 28, 20);
            byte[] peerId = "-TL0001-utpProbe0000".getBytes();
            System.arraycopy(peerId, 0, handshake, 48, 20);
            connection.write(handshake);

            byte[] reply = connection.readFully(68);
            if (reply[0] != 19) {
                return "BAD " + peer;
            }
            for (int i = 0; i < 20; i++) {
                if (reply[28 + i] != infoHash[i]) {
                    return "WRONG-TORRENT " + peer;
                }
            }
            return "OK " + peer.getAddress().getHostAddress() + ":" + peer.getPort();
        } catch (Exception e) {
            return "FAIL " + peer + " " + e.getMessage();
        }
    }
}
