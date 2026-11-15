package net.minestom.server.network.socket;

import net.minestom.server.MinecraftServer;
import net.minestom.server.ServerFlag;
import net.minestom.server.network.haproxy.HaProxyParser;
import net.minestom.server.network.packet.PacketParser;
import net.minestom.server.network.packet.PacketVanilla;
import net.minestom.server.network.packet.client.ClientPacket;
import net.minestom.server.network.player.PlayerSocketConnection;
import net.minestom.server.utils.validate.Check;
import org.jetbrains.annotations.ApiStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.net.*;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicReference;

import static net.minestom.server.ServerFlag.HAPROXY_ENABLED;

public final class Server {
    private static final Logger log = LoggerFactory.getLogger(Server.class);
    private volatile boolean stop;

    private final PacketParser.Client packetParser;

    private ServerSocketChannel serverSocket;
    private SocketAddress socketAddress;
    private String address;
    private int port;

    public Server(PacketParser.Client packetParser) {
        this.packetParser = packetParser;
    }

    public Server() {
        this(PacketVanilla.CLIENT_PACKET_PARSER);
    }

    @ApiStatus.Internal
    public void init(SocketAddress address) throws IOException {
        ProtocolFamily family;
        switch (address) {
            case InetSocketAddress inetSocketAddress -> {
                this.address = inetSocketAddress.getHostString();
                this.port = inetSocketAddress.getPort();
                family = inetSocketAddress.getAddress().getAddress().length == 4 ? StandardProtocolFamily.INET : StandardProtocolFamily.INET6;
            }
            case UnixDomainSocketAddress unixDomainSocketAddress -> {
                this.address = "unix://" + unixDomainSocketAddress.getPath();
                this.port = 0;
                family = StandardProtocolFamily.UNIX;
            }
            default ->
                    throw new IllegalArgumentException("Address must be an InetSocketAddress or a UnixDomainSocketAddress");
        }

        ServerSocketChannel server = ServerSocketChannel.open(family);
        server.bind(address);
        this.serverSocket = server;
        this.socketAddress = address;

        if (address instanceof InetSocketAddress && port == 0) {
            port = server.socket().getLocalPort();
        }
    }

    @ApiStatus.Internal
    public void start() {
        // Use named thread builders for logging
        var readBuilder = Thread.ofVirtual().name("Ms-Socket-Reader-", 0);
        var writeBuilder = Thread.ofVirtual().name("Ms-Socket-Writer-", 0);
        var initBuilder = Thread.ofVirtual().name("Ms-Socket-Parser", 0);
        Thread.ofVirtual().name("Ms-Socket-Server").start(() -> {
            while (!stop) {
                SocketChannel client = null;
                try {
                    client = serverSocket.accept();
                    final SocketChannel accepted = client;
                    configureSocket(accepted);
                    initBuilder.start(() -> initConnection(accepted, readBuilder, writeBuilder));
                } catch (ClosedChannelException e) {
                    if (stop || !serverSocket.isOpen()) break; // We are exiting, bye bye!
                    closeQuietly(client);
                } catch (Throwable e) {
                    // One bad client (reset before configuration, fd exhaustion, ...) must not stop the
                    // accept loop: nobody could connect afterwards.
                    closeQuietly(client);
                    if (stop || !serverSocket.isOpen()) break;
                    log.warn("Failed to accept connection", e);
                    try {
                        Thread.sleep(100); // do not spin on a persistent failure such as EMFILE
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        });
    }

    private void initConnection(SocketChannel client, Thread.Builder readBuilder, Thread.Builder writeBuilder) {
        try {
            boolean haproxy = false;
            SocketAddress remoteAddress = client.getRemoteAddress();
            if (HAPROXY_ENABLED) {
                remoteAddress = HaProxyParser.parseProxyProtocol(client);
                if (remoteAddress == null) {
                    client.close();
                    return;
                }
                haproxy = true;
            }
            AtomicReference<PlayerSocketConnection> reference = new AtomicReference<>(null);
            Thread readThread = readBuilder.unstarted(() -> playerReadLoop(reference.get()));
            Thread writeThread = writeBuilder.unstarted(() -> playerWriteLoop(reference.get()));
            PlayerSocketConnection connection = new PlayerSocketConnection(client, remoteAddress, readThread, writeThread, haproxy);
            reference.set(connection);
            readThread.start();
            writeThread.start();
        } catch (ClosedChannelException ignored) {
            // Client left (or we are exiting) before the connection was set up.
        } catch (Throwable e) {
            log.warn("Error while init player", e);
            closeQuietly(client);
        }
    }

    private static void closeQuietly(SocketChannel client) {
        if (client == null) return;
        try {
            client.close();
        } catch (IOException ignored) {
        }
    }

    private void configureSocket(SocketChannel channel) throws IOException {
        if (channel.getLocalAddress() instanceof InetSocketAddress) {
            Socket socket = channel.socket();
            socket.setSendBufferSize(ServerFlag.SOCKET_SEND_BUFFER_SIZE);
            socket.setReceiveBufferSize(ServerFlag.SOCKET_RECEIVE_BUFFER_SIZE);
            socket.setTcpNoDelay(ServerFlag.SOCKET_NO_DELAY);
            socket.setSoTimeout(ServerFlag.SOCKET_TIMEOUT);
        }
    }

    private void playerReadLoop(PlayerSocketConnection connection) {
        Check.notNull(connection, "connection cannot be null");
        try {
            while (!stop) {
                try {
                    // Read & process packets
                    connection.read(packetParser);
                } catch (ClosedChannelException ignored) {
                    connection.setCloseReason("channel closed locally");
                    break; // We closed the socket during read, just exit.
                } catch (EOFException e) {
                    connection.setCloseReason("client EOF");
                    connection.disconnect();
                    break;
                } catch (Throwable e) {
                    // Reset, timeout, broken pipe: the client is gone, nothing to kick.
                    boolean isExpected = e instanceof IOException;
                    if (isExpected) {
                        connection.setCloseReason("client io error: " + e.getMessage());
                        connection.disconnect();
                    } else {
                        MinecraftServer.getExceptionManager().handleException(e);
                        connection.setCloseReason("read error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                        connection.kickOnError("Internal server error: " + e.getClass().getSimpleName());
                        // Keep draining until the client closes after our FIN, so close() does not turn into RST.
                        connection.drainInput();
                    }
                    break;
                }
            }
            if (stop) connection.setCloseReason("server stop");
        } finally {
            // The reader is the only thread that drains the receive queue, so it is the only one that can
            // close without leaving unread bytes behind. Closing with bytes still queued makes the kernel
            // answer with RST instead of FIN, which also discards the send buffer holding the disconnect
            // packet - the client then reports a bare connection reset with no reason.
            connection.closeChannel();
        }
    }

    private void playerWriteLoop(PlayerSocketConnection connection) {
        Check.notNull(connection, "connection cannot be null");
        while (!stop) {
            boolean failed = false;
            try {
                connection.flushSync();
            } catch (ClosedChannelException ignored) {
                break; // We closed the socket during write, just exit.
            } catch (EOFException e) {
                connection.setCloseReason("write error: EOFException");
                connection.disconnect();
                break;
            } catch (Throwable e) {
                boolean isExpected = e instanceof IOException;
                if (!isExpected) MinecraftServer.getExceptionManager().handleException(e);

                connection.setCloseReason("write error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                connection.disconnect();
                failed = true;
            }
            if (failed || !connection.isOnline()) {
                try {
                    // The disconnect packet may sit behind more than one buffer of queued packets.
                    if (!failed) connection.flushRemaining();
                    // Half-close only: FIN lets the client read everything we just flushed, including the
                    // disconnect reason. The reader closes for real once the client answers, or the
                    // watchdog armed by PlayerSocketConnection#disconnect does.
                    connection.finishOutput();
                    break;
                } catch (IOException e) {
                    connection.closeChannel();
                    break;
                }
            }
        }
        connection.clearPacketQueue();
    }

    public boolean isOpen() {
        return !stop;
    }

    public void stop() {
        this.stop = true;
        try {
            if (serverSocket != null) {
                this.serverSocket.close();
            }

            if (socketAddress instanceof UnixDomainSocketAddress unixDomainSocketAddress) {
                Files.deleteIfExists(unixDomainSocketAddress.getPath());
            }
        } catch (IOException e) {
            MinecraftServer.getExceptionManager().handleException(e);
        }
    }

    @ApiStatus.Internal
    public PacketParser.Client packetParser() {
        return packetParser;
    }

    public SocketAddress socketAddress() {
        return socketAddress;
    }

    public String getAddress() {
        return address;
    }

    public int getPort() {
        return port;
    }
}
