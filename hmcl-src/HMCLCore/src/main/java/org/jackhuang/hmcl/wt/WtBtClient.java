// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/// A minimal BitTorrent client for the War Thunder swarm.
///
/// War Thunder distributes its payloads over BitTorrent: the manifest *is* the metainfo, so
/// piece hashes come straight from [YupManifest#pieces()]. This client implements only what is
/// needed to fetch known pieces from known peers:
///
/// - BEP-15 UDP tracker announce
/// - BEP-3 handshake and piece messages, 16 KiB blocks assembled by offset
///
/// Deliberately absent: DHT, peer exchange, uTP, seeding and choking algorithms. Those matter
/// for throughput, not for correctness, and the official launcher does the same work natively.
///
/// Peer reachability in this swarm is low (single digits out of fifty), so callers should expect
/// to try many peers per piece.
@NotNullByDefault
public final class WtBtClient {

    /// BitTorrent protocol identifier used in the handshake.
    private static final byte[] PROTOCOL = "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);

    /// Block size peers must accept, per BEP-3.
    private static final int BLOCK_SIZE = 16 * 1024;

    /// Connect timeout in milliseconds.
    private static final int CONNECT_TIMEOUT_MS = 3_000;

    /// Read timeout in milliseconds.
    private static final int READ_TIMEOUT_MS = 30_000;

    private static final Random RANDOM = new SecureRandom();

    private final byte[] infoHash;
    private final byte[] peerId;

    /// Creates a client for one swarm.
    ///
    /// @param infoHash the 20-byte info hash identifying the torrent
    public WtBtClient(byte[] infoHash) {
        if (infoHash.length != 20) {
            throw new IllegalArgumentException("info hash must be 20 bytes");
        }
        this.infoHash = infoHash.clone();
        this.peerId = buildPeerId();
    }

    /// Returns this client's peer id, used for tracker announces and handshakes.
    ///
    /// @return a 20-byte array
    public byte[] peerId() {
        return peerId.clone();
    }

    /// Asks a UDP tracker for peers.
    ///
    /// @param tracker tracker address such as `yuptracker.gaijinent.com:27022`
    /// @param wanted  maximum number of peers to request
    /// @return reachable candidates in the tracker's order, possibly empty
    /// @throws IOException if the tracker cannot be reached or answers with an error
    public List<InetSocketAddress> announce(InetSocketAddress tracker, int wanted) throws IOException {
        long connectionId;
        int transactionId = RANDOM.nextInt();

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(8_000);

            ByteBuffer connect = ByteBuffer.allocate(16);
            connect.putLong(0x41727101980L);
            connect.putInt(0);
            connect.putInt(transactionId);
            send(socket, tracker, connect.array());

            byte[] response = receive(socket, 2048);
            ByteBuffer in = ByteBuffer.wrap(response);
            if (in.getInt() != 0 || in.getInt() != transactionId) {
                throw new IOException("malformed tracker connect response");
            }
            connectionId = in.getLong();

            transactionId = RANDOM.nextInt();
            ByteBuffer announce = ByteBuffer.allocate(98);
            announce.putLong(connectionId);
            announce.putInt(1);              // action: announce
            announce.putInt(transactionId);
            announce.put(infoHash);
            announce.put(peerId);
            announce.putLong(0);             // downloaded
            announce.putLong(0);             // left
            announce.putLong(0);             // uploaded
            announce.putInt(0);              // event: none
            announce.putInt(0);              // ip: default
            announce.putInt(RANDOM.nextInt()); // key
            announce.putInt(-1);             // num_want: default
            announce.putShort((short) 6881);
            send(socket, tracker, announce.array());

            byte[] peers = receive(socket, 8192);
            ByteBuffer reply = ByteBuffer.wrap(peers);
            int action = reply.getInt();
            reply.getInt(); // transaction id, already matched by the tracker
            if (action != 1) {
                throw new IOException("tracker returned an error");
            }
            reply.getInt(); // interval
            reply.getInt(); // leechers
            reply.getInt(); // seeders

            List<InetSocketAddress> result = new ArrayList<>();
            while (reply.remaining() >= 6 && result.size() < wanted) {
                byte[] address = new byte[4];
                reply.get(address);
                int port = reply.getShort() & 0xFFFF;
                if (port == 0) {
                    continue;
                }
                result.add(new InetSocketAddress(InetAddress.getByAddress(address), port));
            }
            return List.copyOf(result);
        }
    }

    /// Opens a reusable connection to one peer.
    ///
    /// Keeping a connection alive matters here: peer reachability in this swarm is low, so
    /// paying a handshake per piece would dominate the transfer time.
    ///
    /// @param peer peer address
    /// @return an open session that must be closed by the caller
    /// @throws IOException if the peer cannot be reached or rejects the torrent
    public Session open(InetSocketAddress peer) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(peer, CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            writeHandshake(socket);
            readHandshake(socket);
            sendMessage(socket, new byte[]{2}); // interested
            awaitUnchoke(socket);
            return new Session(socket);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /// Downloads and verifies one piece from one peer, closing the connection afterwards.
    ///
    /// @param peer      peer address
    /// @param index     zero-based piece index
    /// @param pieceSize expected piece length, 1 MiB except for the final piece
    /// @param expected  the 20-byte expected SHA-1
    /// @return the verified payload, or `null` when the payload failed the hash
    /// @throws IOException if the connection fails or the peer misbehaves
    public byte @Nullable [] fetchPiece(InetSocketAddress peer,
                                        int index,
                                        int pieceSize,
                                        byte[] expected) throws IOException {
        try (Session session = open(peer)) {
            return session.fetch(index, pieceSize, expected);
        }
    }

    /// A live, unchoked connection to one peer.
    ///
    /// Sessions are not thread-safe; use one per worker thread.
    @NotNullByDefault
    public final class Session implements AutoCloseable {

        private final Socket socket;

        private Session(Socket socket) {
            this.socket = socket;
        }

        /// Fetches and verifies one piece over this connection.
        ///
        /// @param index     zero-based piece index
        /// @param pieceSize expected piece length
        /// @param expected  expected SHA-1
        /// @return the verified payload, or `null` when the peer's data failed the hash
        /// @throws IOException if the connection broke
        public byte @Nullable [] fetch(int index, int pieceSize, byte[] expected) throws IOException {
            return requestPiece(socket, index, pieceSize, expected);
        }

        /// Closes the connection.
        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing is best-effort
            }
        }
    }

    /// Downloads a set of pieces from a pool of peers.
    ///
    /// Each piece is attempted against successive peers until one produces a payload whose
    /// SHA-1 matches. Failures are expected and are reported through [Progress].
    ///
    /// @param pieces  piece indices to fetch
    /// @param sizes   per-piece size lookup
    /// @param hashes  per-piece expected hash lookup
    /// @param peers   candidate peers
    /// @param progress callback for reporting, or `null`
    /// @return verified pieces keyed by index, possibly missing the ones nobody served
    public java.util.Map<Integer, byte[]> download(List<Integer> pieces,
                                                   java.util.function.IntUnaryOperator sizes,
                                                   java.util.function.IntFunction<byte[]> hashes,
                                                   List<InetSocketAddress> peers,
                                                   @Nullable Progress progress) {
        java.util.Map<Integer, byte[]> done = new java.util.LinkedHashMap<>();
        if (peers.isEmpty()) {
            return done;
        }

        for (int i = 0; i < pieces.size(); i++) {
            int index = pieces.get(i);
            byte[] expected = hashes.apply(index);
            boolean fetched = false;

            for (InetSocketAddress peer : peers) {
                try {
                    byte[] data = fetchPiece(peer, index, sizes.applyAsInt(index), expected);
                    if (data != null) {
                        done.put(index, data);
                        fetched = true;
                        if (progress != null) {
                            progress.onPiece(index, i + 1, pieces.size());
                        }
                        break;
                    }
                } catch (IOException e) {
                    if (progress != null) {
                        progress.onPeerFailure(peer, index, e);
                    }
                }
            }

            if (!fetched && progress != null) {
                progress.onPieceFailed(index);
            }
        }
        return done;
    }

    /// Reports download progress.
    @NotNullByDefault
    public interface Progress {

        /// Called after one piece was fetched and verified.
        ///
        /// @param pieceIndex zero-based piece index
        /// @param completed  pieces finished so far
        /// @param total      pieces requested in this run
        void onPiece(int pieceIndex, int completed, int total);

        /// Called when a peer failed to serve a piece.
        ///
        /// @param peer       the peer
        /// @param pieceIndex the piece that was requested
        /// @param error      the failure
        void onPeerFailure(InetSocketAddress peer, int pieceIndex, IOException error);

        /// Called when no peer could serve a piece.
        ///
        /// @param pieceIndex the piece that remains missing
        void onPieceFailed(int pieceIndex);
    }

    // ------------------------------------------------------------------------------------
    // Peer protocol
    // ------------------------------------------------------------------------------------

    private void writeHandshake(Socket socket) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(68);
        buffer.put((byte) PROTOCOL.length);
        buffer.put(PROTOCOL);
        buffer.put(new byte[8]);
        buffer.put(infoHash);
        buffer.put(peerId);
        socket.getOutputStream().write(buffer.array());
        socket.getOutputStream().flush();
    }

    private void readHandshake(Socket socket) throws IOException {
        byte[] handshake = readFully(socket, 68);
        if ((handshake[0] & 0xFF) != PROTOCOL.length) {
            throw new IOException("peer rejected the protocol");
        }
        for (int i = 0; i < 20; i++) {
            if (handshake[28 + i] != infoHash[i]) {
                throw new IOException("peer served a different torrent");
            }
        }
    }

    private void awaitUnchoke(Socket socket) throws IOException {
        while (true) {
            byte[] message = readMessage(socket);
            if (message.length == 0) {
                continue;
            }
            if (message[0] == 1) { // unchoke
                return;
            }
            if (message[0] == 0) { // choke
                throw new IOException("peer choked before serving data");
            }
        }
    }

    private byte[] requestPiece(Socket socket, int index, int pieceSize, byte[] expected) throws IOException {
        int blocks = (pieceSize + BLOCK_SIZE - 1) / BLOCK_SIZE;
        for (int block = 0; block < blocks; block++) {
            int offset = block * BLOCK_SIZE;
            int length = Math.min(BLOCK_SIZE, pieceSize - offset);
            ByteBuffer request = ByteBuffer.allocate(17);
            request.putInt(13);
            request.put((byte) 6); // request
            request.putInt(index);
            request.putInt(offset);
            request.putInt(length);
            socket.getOutputStream().write(request.array());
        }
        socket.getOutputStream().flush();

        // Blocks may arrive in any order, so they are placed by their advertised offset.
        byte[] buffer = new byte[pieceSize];
        int received = 0;
        while (received < pieceSize) {
            byte[] message = readMessage(socket);
            if (message.length == 0 || message[0] != 7) { // piece
                continue;
            }
            ByteBuffer payload = ByteBuffer.wrap(message, 1, message.length - 1);
            int pieceIndex = payload.getInt();
            int offset = payload.getInt();
            int length = message.length - 9;
            if (pieceIndex != index || offset < 0 || offset + length > pieceSize) {
                throw new IOException("peer sent an out-of-range block");
            }
            System.arraycopy(message, 9, buffer, offset, length);
            received += length;
        }

        byte[] actual = sha1(buffer);
        if (!MessageDigest.isEqual(actual, expected)) {
            return null;
        }
        return buffer;
    }

    private static byte[] readMessage(Socket socket) throws IOException {
        byte[] lengthBytes = readFully(socket, 4);
        int length = ByteBuffer.wrap(lengthBytes).getInt();
        if (length == 0) {
            return new byte[0]; // keep-alive
        }
        if (length < 0 || length > 1 << 20) {
            throw new IOException("peer sent an implausible message length: " + length);
        }
        return readFully(socket, length);
    }

    private static void sendMessage(Socket socket, byte[] message) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(4 + message.length);
        buffer.putInt(message.length);
        buffer.put(message);
        socket.getOutputStream().write(buffer.array());
        socket.getOutputStream().flush();
    }

    private static byte[] readFully(Socket socket, int length) throws IOException {
        byte[] buffer = new byte[length];
        int read = 0;
        while (read < length) {
            int n = socket.getInputStream().read(buffer, read, length - read);
            if (n < 0) {
                throw new EOFException("peer closed the connection");
            }
            read += n;
        }
        return buffer;
    }

    private static void send(DatagramSocket socket, InetSocketAddress target, byte[] payload) throws IOException {
        socket.send(new DatagramPacket(payload, payload.length, target));
    }

    private static byte[] receive(DatagramSocket socket, int maxLength) throws IOException {
        DatagramPacket packet = new DatagramPacket(new byte[maxLength], maxLength);
        socket.receive(packet);
        byte[] data = new byte[packet.getLength()];
        System.arraycopy(packet.getData(), 0, data, 0, packet.getLength());
        return data;
    }

    private static byte[] sha1(byte[] data) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-1 unavailable", e);
        }
    }

    private static byte[] buildPeerId() {
        byte[] id = new byte[20];
        byte[] prefix = "-TL0001-".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, id, 0, prefix.length);
        byte[] random = new byte[20 - prefix.length];
        RANDOM.nextBytes(random);
        System.arraycopy(random, 0, id, prefix.length, random.length);
        return id;
    }
}
