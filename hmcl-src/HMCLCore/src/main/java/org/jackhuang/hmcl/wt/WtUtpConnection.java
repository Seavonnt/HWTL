// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/// A minimal µTP (BEP-29) connection.
///
/// BitTorrent peers often accept µTP only, and those peers are unreachable over TCP. This class
/// implements just enough of the transport to carry a BitTorrent stream:
///
/// - the SYN / STATE handshake;
/// - data packets with a monotonic sequence number and cumulative acknowledgements;
/// - retransmission of unacknowledged packets.
///
/// Deliberately absent: LEDBAT congestion control, SACK extension, FIN teardown, MTU discovery.
/// The transfer is short-lived and request/response shaped, so a fixed window with
/// retransmission is sufficient for correctness; a real congestion controller would only change
/// throughput.
@NotNullByDefault
public final class WtUtpConnection implements Closeable {

    /// Payload size that keeps a packet inside a typical 1500-byte MTU.
    private static final int MAX_PAYLOAD = 1400;

    /// µTP protocol version.
    private static final byte VERSION = 1;

    private static final byte ST_DATA = 0;
    private static final byte ST_FIN = 1;
    private static final byte ST_STATE = 2;
    private static final byte ST_RESET = 3;
    private static final byte ST_SYN = 4;

    /// Header length of every µTP packet.
    private static final int HEADER = 20;

    /// How long to wait for an acknowledgement before resending.
    private static final int RETRANSMIT_MS = 1200;

    /// How many times a packet is resent before the connection is considered dead.
    private static final int MAX_RETRIES = 6;

    private final DatagramSocket socket;
    private final InetSocketAddress peer;
    private final int connectionId;

    /// Packets sent but not yet acknowledged, keyed by sequence number.
    private final Map<Integer, byte[]> inFlight = new LinkedHashMap<>();

    /// Received payloads waiting to be consumed by [#read], keyed by sequence number.
    private final Map<Integer, byte[]> pending = new LinkedHashMap<>();

    private int nextSequence = 2;
    private int lastAcked = 1;
    private int lastReceived;
    private final ByteArrayOutputStream stream = new ByteArrayOutputStream();

    private WtUtpConnection(DatagramSocket socket, InetSocketAddress peer, int connectionId) {
        this.socket = socket;
        this.peer = peer;
        this.connectionId = connectionId;
    }

    /// Opens a µTP connection to a peer.
    ///
    /// @param peer peer address, normally the port the tracker reported
    /// @param timeoutMs handshake timeout
    /// @return an established connection
    /// @throws IOException if the peer does not answer the handshake
    public static WtUtpConnection connect(InetSocketAddress peer, int timeoutMs) throws IOException {
        DatagramSocket socket = new DatagramSocket();
        socket.setSoTimeout(timeoutMs);
        int connectionId = (int) (Math.random() * 0xFFFF);

        WtUtpConnection connection = new WtUtpConnection(socket, peer, connectionId);
        connection.sendPacket(ST_SYN, 1, 0, new byte[0]);

        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            ByteBuffer packet = connection.receiveRaw(Math.min(timeoutMs, 500));
            if (packet == null) {
                continue;
            }
            byte type = packet.get(0);
            if (type == ST_STATE || type == ST_DATA) {
                int ackNumber = packet.getShort(18) & 0xFFFF;
                if (ackNumber >= 1) {
                    connection.lastAcked = 1;
                    // The responder's own sequence starts at 1; remember it so our ACKs are valid.
                    connection.lastReceived = Math.max(connection.lastReceived,
                            packet.getShort(16) & 0xFFFF);
                    connection.sendPacket(ST_STATE, connection.nextSequence++, connection.lastReceived,
                            new byte[0]);
                    return connection;
                }
            }
            if (type == ST_RESET) {
                throw new IOException("peer reset the µTP connection");
            }
        }

        socket.close();
        throw new IOException("µTP handshake timed out");
    }

    /// Queues bytes for delivery.
    ///
    /// Data is split into MTU-sized packets and transmitted immediately; unacknowledged packets
    /// are resent by [#flush].
    ///
    /// @param data payload
    /// @throws IOException if sending fails
    public void write(byte[] data) throws IOException {
        int offset = 0;
        while (offset < data.length) {
            int length = Math.min(MAX_PAYLOAD, data.length - offset);
            byte[] chunk = new byte[length];
            System.arraycopy(data, offset, chunk, 0, length);
            int sequence = nextSequence++;
            sendPacket(ST_DATA, sequence, lastReceived, chunk);
            inFlight.put(sequence, chunk);
            offset += length;
        }
    }

    /// Reads exactly [length] bytes, resending unacknowledged packets as needed.
    ///
    /// @param length number of bytes required
    /// @return the payload
    /// @throws IOException if the peer stalls for too long
    public byte[] readFully(int length) throws IOException {
        int stalls = 0;
        while (stream.size() < length) {
            ByteBuffer packet = receiveRaw(RETRANSMIT_MS);
            if (packet == null) {
                if (!retransmit()) {
                    stalls++;
                    if (stalls > MAX_RETRIES) {
                        throw new IOException("µTP peer stopped responding");
                    }
                }
                continue;
            }
            stalls = 0;
            handle(packet);
        }

        byte[] all = stream.toByteArray();
        byte[] result = new byte[length];
        System.arraycopy(all, 0, result, 0, length);
        stream.reset();
        if (all.length > length) {
            stream.write(all, length, all.length - length);
        }
        return result;
    }

    @Override
    public void close() {
        socket.close();
    }

    /// Processes one inbound packet.
    ///
    /// @param packet the raw packet
    /// @throws IOException if the peer reset the connection
    private void handle(ByteBuffer packet) throws IOException {
        byte type = packet.get(0);
        int sequence = packet.getShort(16) & 0xFFFF;
        int ackNumber = packet.getShort(18) & 0xFFFF;

        // Cumulative acknowledgement: everything up to ackNumber is done.
        if (ackNumber > lastAcked) {
            lastAcked = ackNumber;
            inFlight.keySet().removeIf(seq -> seq <= ackNumber);
        }

        if (type == ST_RESET) {
            throw new IOException("peer reset the µTP connection");
        }
        if (type != ST_DATA) {
            return;
        }

        int payloadLength = packet.remaining();
        if (payloadLength > 0) {
            byte[] payload = new byte[payloadLength];
            packet.get(payload);
            pending.put(sequence, payload);
        }

        // Deliver in order and acknowledge what was consumed.
        while (true) {
            byte[] next = pending.remove(lastReceived + 1);
            if (next == null) {
                break;
            }
            stream.write(next, 0, next.length);
            lastReceived++;
        }
        sendPacket(ST_STATE, nextSequence, lastReceived, new byte[0]);
    }

    /// Resends one unacknowledged packet.
    ///
    /// @return `true` when something was resent
    /// @throws IOException if sending fails
    private boolean retransmit() throws IOException {
        if (inFlight.isEmpty()) {
            return false;
        }
        Map.Entry<Integer, byte[]> first = inFlight.entrySet().iterator().next();
        sendPacket(ST_DATA, first.getKey(), lastReceived, first.getValue());
        return true;
    }

    private void sendPacket(byte type, int sequence, int ackNumber, byte[] payload) throws IOException {
        // BEP-29: type occupies the high nibble and version the low nibble of the first byte.
        ByteBuffer buffer = ByteBuffer.allocate(HEADER + payload.length);
        buffer.put((byte) ((type << 4) | VERSION));
        buffer.put((byte) 0);                              // no extension
        buffer.putShort((short) connectionId);
        buffer.putInt((int) (System.nanoTime() / 1000));   // timestamp
        buffer.putInt(0);                                  // timestamp difference
        buffer.putInt(1 << 20);                            // receive window
        buffer.putShort((short) sequence);
        buffer.putShort((short) ackNumber);
        buffer.put(payload);
        socket.send(new DatagramPacket(buffer.array(), buffer.capacity(), peer));
    }

    /// Receives one packet, or `null` on timeout.
    ///
    /// @param timeoutMs read timeout
    /// @return the packet positioned after the header, or `null`
    /// @throws IOException if the socket fails
    private @Nullable ByteBuffer receiveRaw(int timeoutMs) throws IOException {
        socket.setSoTimeout(Math.max(50, timeoutMs));
        byte[] buffer = new byte[2048];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        try {
            socket.receive(packet);
        } catch (SocketTimeoutException e) {
            return null;
        }
        if (packet.getLength() < HEADER) {
            return null;
        }
        ByteBuffer view = ByteBuffer.wrap(buffer, 0, packet.getLength());
        view.position(HEADER);
        return view;
    }
}
