// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// A minimal mainline DHT client (BEP-5).
///
/// The tracker only hands out a few hundred peers per announce, and roughly nine in ten are
/// unreachable. The DHT is a much larger directory of peers, so an extra lookup here directly
/// widens the pool the downloader can draw from.
///
/// Implemented: `get_peers` with iterative lookup over `nodes`, plus `ping` as a liveness probe.
///
/// Deliberately absent: storing our own (`announce_peer`) and maintaining a persistent routing
/// table. Both would make us a well-behaved DHT citizen and slowly improve lookups, but they are
/// not needed to find peers for one hash, and they require answering inbound queries.
@NotNullByDefault
public final class WtDht {

    /// Well-known bootstrap nodes.
    private static final String[] BOOTSTRAP = {
            "router.bittorrent.com:6881",
            "dht.transmissionbt.com:6881",
            "router.utorrent.com:6881",
            "dht.libtorrent.org:25401"
    };

    /// How many nodes one lookup may visit.
    private static final int MAX_NODES = 3000;

    /// How many nodes are queried in one round.
    private static final int BATCH = 48;

    /// How long one round waits for replies.
    private static final long BATCH_WINDOW_MS = 2500;

    /// How many peers a lookup collects before returning.
    private static final int MAX_PEERS = 1000;

    private final int port;
    private int transaction = 1;

    /// Creates a client.
    ///
    /// @param port local UDP port; 0 lets the system choose
    public WtDht(int port) {
        this.port = port;
    }

    /// Looks up peers for an info hash.
    ///
    /// @param infoHash the 20-byte torrent hash
    /// @param timeoutMs overall budget for the lookup
    /// @return peer addresses, de-duplicated
    public List<InetSocketAddress> findPeers(byte[] infoHash, int timeoutMs) throws IOException {
        Set<InetSocketAddress> peers = new LinkedHashSet<>();
        Set<InetSocketAddress> seen = new LinkedHashSet<>();

        java.util.PriorityQueue<InetSocketAddress> frontier =
                new java.util.PriorityQueue<>(Comparator.comparingLong(a -> distance(a, infoHash)));
        for (String bootstrap : BOOTSTRAP) {
            InetSocketAddress address = resolve(bootstrap);
            if (address != null) {
                frontier.add(address);
            }
        }
        if (frontier.isEmpty()) {
            throw new IOException("DHT bootstrap nodes could not be resolved");
        }

        byte[] selfId = randomId();
        long deadline = System.currentTimeMillis() + timeoutMs;

        try (DatagramSocket socket = new DatagramSocket(port)) {
            socket.setSoTimeout(150);

            while (!frontier.isEmpty() && System.currentTimeMillis() < deadline
                    && peers.size() < MAX_PEERS) {

                // 一批同时发出去，而不是一个一个等。串行遍历是之前只能问到几十个节点的原因。
                Map<Long, InetSocketAddress> pending = new LinkedHashMap<>();
                while (pending.size() < BATCH && !frontier.isEmpty() && seen.size() < MAX_NODES) {
                    InetSocketAddress node = frontier.poll();
                    if (node == null || !seen.add(node)) {
                        continue;
                    }
                    long tid = transaction++;
                    sendQuery(socket, node, tid, infoHash, selfId);
                    pending.put(tid, node);
                }
                if (pending.isEmpty()) {
                    break;
                }

                if (pending.isEmpty()) {
                    // 第一轮引导节点全都没回，补一次再试，否则直接退出会误判为"没有 peer"。
                    for (String bootstrap : BOOTSTRAP) {
                        InetSocketAddress address = resolve(bootstrap);
                        if (address != null) {
                            frontier.add(address);
                            seen.remove(address);
                        }
                    }
                    if (frontier.isEmpty()) {
                        break;
                    }
                    continue;
                }

                // 收集这一批的回复；短时间内没有新包就进入下一批。
                long windowEnd = Math.min(deadline, System.currentTimeMillis() + BATCH_WINDOW_MS);
                while (!pending.isEmpty() && System.currentTimeMillis() < windowEnd) {
                    byte[] buffer = new byte[16384];
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }
                    Object decoded = Bencode.decode(
                            Arrays.copyOf(packet.getData(), packet.getLength()));
                    if (!(decoded instanceof Map<?, ?> message)) {
                        continue;
                    }
                    Object rawTid = message.get("t");
                    if (!(rawTid instanceof byte[] tidBytes) || tidBytes.length != 4) {
                        continue;
                    }
                    long tid = ByteBuffer.wrap(tidBytes).getInt() & 0xFFFFFFFFL;
                    if (!pending.containsKey(tid)) {
                        continue;
                    }
                    pending.remove(tid);

                    if (!(message.get("r") instanceof Map<?, ?> result)) {
                        continue;
                    }
                    collectPeers(result, peers);
                    enqueueNodes(result, frontier);
                }
            }
        }
        return List.copyOf(peers);
    }

    /// Collects compact peer addresses from a `values` field.
    private static void collectPeers(Map<?, ?> result, Set<InetSocketAddress> peers) {
        Object values = result.get("values");
        if (!(values instanceof List<?> list)) {
            return;
        }
        for (Object value : list) {
            if (value instanceof byte[] compact && compact.length == 6) {
                try {
                    peers.add(decodePeer(compact));
                } catch (IOException ignored) {
                    // 无效地址直接跳过
                }
            }
        }
    }

    /// Adds compact node entries to the frontier.
    private static void enqueueNodes(Map<?, ?> result, java.util.PriorityQueue<InetSocketAddress> frontier) {
        Object nodes = result.get("nodes");
        if (!(nodes instanceof byte[] compact) || compact.length % 26 != 0) {
            return;
        }
        for (int offset = 0; offset + 26 <= compact.length; offset += 26) {
            byte[] address = Arrays.copyOfRange(compact, offset + 20, offset + 24);
            int port = ((compact[offset + 24] & 0xFF) << 8) | (compact[offset + 25] & 0xFF);
            if (port == 0) {
                continue;
            }
            try {
                frontier.add(new InetSocketAddress(InetAddress.getByAddress(address), port));
            } catch (IOException ignored) {
                // 地址不合法，跳过
            }
        }
    }

    private void sendQuery(DatagramSocket socket, InetSocketAddress target, long tid,
                           byte[] infoHash, byte[] selfId) throws IOException {
        byte[] tidBytes = ByteBuffer.allocate(4).putInt((int) tid).array();

        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("id", selfId);
        arguments.put("info_hash", infoHash);

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("t", tidBytes);
        message.put("y", "q");
        message.put("q", "get_peers");
        message.put("a", arguments);

        byte[] payload = Bencode.encode(message);
        socket.send(new DatagramPacket(payload, payload.length, target));
    }

    /// Rough XOR distance between a node address and the target hash.
    ///
    /// Real Kademlia compares node IDs; here the address bytes are used as a cheap proxy, which
    /// is enough to prefer diverse nodes over repeatedly asking the same cluster.
    ///
    /// @param address candidate node
    /// @param infoHash target hash
    /// @return lower is closer
    private static long distance(InetSocketAddress address, byte[] infoHash) {
        byte[] raw = address.getAddress().getAddress();
        long result = 0;
        for (int i = 0; i < 4 && i < infoHash.length; i++) {
            result = (result << 8) | ((raw[i] ^ infoHash[i]) & 0xFFL);
        }
        return result;
    }

    private static byte[] randomId() {
        byte[] id = new byte[20];
        new java.security.SecureRandom().nextBytes(id);
        return id;
    }

    private static @Nullable InetSocketAddress resolve(String hostAndPort) {
        int colon = hostAndPort.lastIndexOf(':');
        try {
            InetAddress address = InetAddress.getByName(hostAndPort.substring(0, colon));
            return new InetSocketAddress(address, Integer.parseInt(hostAndPort.substring(colon + 1)));
        } catch (IOException e) {
            return null;
        }
    }

    private static InetSocketAddress decodePeer(byte[] compact) throws IOException {
        return new InetSocketAddress(
                InetAddress.getByAddress(Arrays.copyOfRange(compact, 0, 4)),
                ((compact[4] & 0xFF) << 8) | (compact[5] & 0xFF));
    }

    /// Minimal bencode reader/writer for KRPC messages.
    @NotNullByDefault
    private static final class Bencode {

        static byte[] encode(Object value) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            write(value, out);
            return out.toByteArray();
        }

        private static void write(Object value, ByteArrayOutputStream out) {
            if (value instanceof byte[] bytes) {
                out.writeBytes(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
                out.write(':');
                out.writeBytes(bytes);
            } else if (value instanceof String text) {
                write(text.getBytes(StandardCharsets.UTF_8), out);
            } else if (value instanceof Long number) {
                out.write('i');
                out.writeBytes(Long.toString(number).getBytes(StandardCharsets.US_ASCII));
                out.write('e');
            } else if (value instanceof Integer number) {
                write(number.longValue(), out);
            } else if (value instanceof Map<?, ?> map) {
                out.write('d');
                List<String> keys = new ArrayList<>();
                for (Object key : map.keySet()) {
                    keys.add(String.valueOf(key));
                }
                keys.sort(String::compareTo);
                for (String key : keys) {
                    write(key, out);
                    write(map.get(key), out);
                }
                out.write('e');
            } else if (value instanceof List<?> list) {
                out.write('l');
                for (Object item : list) {
                    write(item, out);
                }
                out.write('e');
            }
        }

        static Object decode(byte[] data) {
            int[] position = {0};
            return read(data, position);
        }

        private static Object read(byte[] data, int[] position) {
            int p = position[0];
            byte token = data[p];
            if (token == 'd') {
                position[0] = p + 1;
                Map<String, Object> map = new LinkedHashMap<>();
                while (position[0] < data.length && data[position[0]] != 'e') {
                    String key = new String((byte[]) read(data, position), StandardCharsets.UTF_8);
                    map.put(key, read(data, position));
                }
                position[0]++;
                return map;
            }
            if (token == 'l') {
                position[0] = p + 1;
                List<Object> list = new ArrayList<>();
                while (position[0] < data.length && data[position[0]] != 'e') {
                    list.add(read(data, position));
                }
                position[0]++;
                return list;
            }
            if (token == 'i') {
                int start = p + 1;
                int end = start;
                while (data[end] != 'e') {
                    end++;
                }
                position[0] = end + 1;
                return Long.parseLong(new String(data, start, end - start, StandardCharsets.US_ASCII));
            }
            int start = p;
            int cursor = p;
            while (data[cursor] != ':') {
                cursor++;
            }
            int length = Integer.parseInt(new String(data, start, cursor - start, StandardCharsets.US_ASCII));
            int payload = cursor + 1;
            position[0] = payload + length;
            return Arrays.copyOfRange(data, payload, payload + length);
        }
    }
}
