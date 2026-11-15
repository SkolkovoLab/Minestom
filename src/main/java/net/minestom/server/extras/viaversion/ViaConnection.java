package net.minestom.server.extras.viaversion;

import com.viaversion.viaversion.api.Via;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import com.viaversion.viaversion.connection.UserConnectionImpl;
import com.viaversion.viaversion.exception.CancelCodecException;
import com.viaversion.viaversion.exception.CancelDecoderException;
import com.viaversion.viaversion.exception.CancelEncoderException;
import com.viaversion.viaversion.platform.ViaDecodeHandler;
import com.viaversion.viaversion.platform.ViaEncodeHandler;
import com.viaversion.viaversion.protocol.ProtocolPipelineImpl;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minestom.server.network.NetworkBuffer;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-connection ViaVersion state. The transform itself is a buffer operation - Via rewrites a packet's
 * {@code [packet id][payload]} between protocol versions - so the only bridging is copying the relevant
 * region of a {@link NetworkBuffer} into Via's {@link ByteBuf} and back.
 * <p>
 * Some protocols also inject extra packets (e.g. ViaBackwards bridging the pre-1.20.2 login flow). Via emits
 * those through the connection's channel, so we give it an in-memory {@link EmbeddedChannel} (no sockets or
 * event loops) and hand whatever it injects to the {@link ViaPacketSink}. Read and write run on separate
 * threads, while Via assumes a single channel thread, so transforms are serialized under {@link #lock}.
 */
@ApiStatus.Internal
public final class ViaConnection {
    private final UserConnection user;
    private final EmbeddedChannel channel;
    private final ViaPacketSink sink;
    private final Object lock = new Object();
    private static final int INITIAL_CAPACITY = 1024;
    private static final int MAX_KEPT_CAPACITY = 1 << 16;
    // Heap scratch reused by every transform; guarded by lock.
    private ByteBuf work = Unpooled.buffer(INITIAL_CAPACITY);
    private boolean closed; // guarded by lock
    private boolean failed; // guarded by lock

    ViaConnection(ViaPacketSink sink) {
        this.sink = sink;
        this.channel = new EmbeddedChannel();
        this.user = new UserConnectionImpl(this.channel, false);
        new ProtocolPipelineImpl(this.user); // installs the base protocol that reads the handshake
        // Via routes injected packets through these handlers, looked up by the injector's default names.
        this.channel.pipeline().addLast(ViaEncodeHandler.NAME, new ViaEncodeHandler(this.user));
        this.channel.pipeline().addLast(ViaDecodeHandler.NAME, new ViaDecodeHandler(this.user));
    }

    /**
     * Whether packets should be transformed; Via sets this to {@code false} for native clients.
     */
    public boolean active() {
        return this.user.shouldTransformPacket();
    }

    /**
     * The client protocol version negotiated from the handshake, or {@code unknown} before it is read.
     */
    public ProtocolVersion clientVersion() {
        return this.user.getProtocolInfo().protocolVersion();
    }

    /**
     * The result of a clientbound transform: packets Via injected while handling the source packet
     * (to be written to the client first, in order) and the transformed source packet itself
     * ({@code null} if Via dropped it).
     */
    public record ClientboundResult(List<byte[]> injectedBefore, byte @Nullable [] output) {
    }

    /**
     * Transforms a serverbound {@code [packet id][payload]} in {@code [from, to)} from the client's version
     * to the server's, returning the new bytes or {@code null} if Via dropped the packet.
     */
    public byte @Nullable [] transformServerbound(NetworkBuffer source, long from, long to) {
        final Injected injected = new Injected();
        final byte[] output = this.transform(source, from, to, true, injected);
        // Clientbound packets Via emits while handling a serverbound packet have no clientbound packet they
        // must precede, so they ride the normal write queue.
        for (byte[] packet : injected.clientbound) this.sink.sendInjectedClientbound(packet);
        for (byte[] packet : injected.serverbound) this.sink.dispatchInjectedServerbound(packet);
        return output;
    }

    /**
     * Transforms a clientbound {@code [packet id][payload]} in {@code [from, to)} from the server's version
     * to the client's. Returns the transformed packet plus any packets Via injected while handling it (e.g.
     * the {@code world_clock} registry Via sends during {@code finish_configuration}); those must be written
     * to the client <i>before</i> the transformed packet, exactly as Via emits them on a real pipeline.
     */
    public ClientboundResult transformClientbound(NetworkBuffer source, long from, long to) {
        final Injected injected = new Injected();
        final byte[] output = this.transform(source, from, to, false, injected);
        // Serverbound packets injected while translating a clientbound packet (e.g. ViaBackwards' login
        // acknowledgement) are dispatched as if received from the client.
        for (byte[] packet : injected.serverbound) this.sink.dispatchInjectedServerbound(packet);
        return new ClientboundResult(injected.clientbound, output);
    }

    // Lists stay the shared empty one until Via actually injects something.
    private static final class Injected {
        List<byte[]> clientbound = List.of();
        List<byte[]> serverbound = List.of();

        static List<byte[]> add(List<byte[]> list, byte[] packet) {
            if (list.isEmpty()) list = new ArrayList<>(2);
            list.add(packet);
            return list;
        }
    }

    private byte @Nullable [] transform(NetworkBuffer source, long from, long to, boolean serverbound,
                                        Injected injected) {
        final int length = (int) (to - from);
        synchronized (this.lock) {
            // close() wiped Via's per-connection state (entity trackers etc.), so transforms would NPE.
            if (this.closed) return null;
            final ByteBuf buffer = this.work;
            buffer.clear();
            buffer.ensureWritable(length);
            source.copyTo(from, buffer.array(), buffer.arrayOffset(), length);
            buffer.writerIndex(length);
            try {
                if (serverbound) {
                    this.user.transformIncoming(buffer, CancelDecoderException::generate);
                } else {
                    this.user.transformOutgoing(buffer, CancelEncoderException::generate);
                }
                return readBytes(buffer);
            } catch (RuntimeException exception) {
                if (exception instanceof CancelCodecException) return null; // Via fully handled or dropped it.
                // Via's per-connection state is now inconsistent with what the client has seen, so the
                // connection cannot continue; drop this packet and let the sink end it with a reason.
                if (!this.failed) {
                    this.failed = true;
                    this.sink.transformFailed(exception);
                }
                return null;
            } finally {
                this.drainInjected(injected);
                // Don't keep a one-off huge packet's capacity for the connection's lifetime.
                if (buffer.capacity() > MAX_KEPT_CAPACITY) this.work = Unpooled.buffer(INITIAL_CAPACITY);
            }
        }
    }

    // Runs Via's pending channel tasks and collects what it injected: outbound packets are clientbound,
    // inbound are serverbound. Called under the lock.
    private void drainInjected(Injected injected) {
        boolean progressed = true;

        while (progressed) {
            progressed = false;
            this.channel.runPendingTasks();
            ByteBuf out;

            while ((out = this.channel.readOutbound()) != null) {
                progressed = true;
                injected.clientbound = Injected.add(injected.clientbound, readBytes(out));
                out.release();
            }

            ByteBuf in;
            while ((in = this.channel.readInbound()) != null) {
                progressed = true;
                injected.serverbound = Injected.add(injected.serverbound, readBytes(in));
                in.release();
            }
        }
    }

    private static byte[] readBytes(ByteBuf buffer) {
        final byte[] bytes = new byte[buffer.readableBytes()];
        buffer.readBytes(bytes);
        return bytes;
    }

    public UserConnection user() {
        return this.user;
    }

    /**
     * Releases the Via state held for this connection.
     * <p>
     * Via registers every server-side {@link UserConnection} in its global connection manager on login
     * success and normally drops it again through the close listener of a real Netty pipeline. The
     * {@link EmbeddedChannel} used here is never closed by Via itself, so without this call each connection
     * leaks its whole protocol pipeline, and every reconnect of the same player logs a duplicate-UUID
     * warning because the stale entry is still registered.
     */
    public void close() {
        synchronized (this.lock) {
            if (this.closed) return;
            this.closed = true;
            // Without a UUID (closed before login success) the connection was never registered,
            // and onDisconnect would NPE on the null key.
            if (this.user.getProtocolInfo().getUuid() != null) {
                Via.getManager().getConnectionManager().onDisconnect(this.user);
            }
            this.channel.finishAndReleaseAll();
        }
    }
}
