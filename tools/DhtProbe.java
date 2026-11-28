import org.jackhuang.hmcl.wt.*;
import java.nio.file.Path;

/** Measures how many peers a DHT lookup finds, compared with the tracker. */
public final class DhtProbe {
    public static void main(String[] args) throws Exception {
        YupManifest m = YupManifest.parse(Path.of(args[0]));
        long t = System.currentTimeMillis();
        var peers = new WtDht(0).findPeers(m.infoHash(), 60000);
        System.out.printf("DHT 找到 %d 个 peer，耗时 %.1f 秒%n",
                peers.size(), (System.currentTimeMillis() - t) / 1000.0);
        peers.stream().limit(5).forEach(p -> System.out.println("  " + p.getAddress().getHostAddress() + ":" + p.getPort()));
    }
}
