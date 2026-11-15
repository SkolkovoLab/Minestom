package net.minestom.server.extras.viaversion;

import org.jetbrains.annotations.ApiStatus;

@ApiStatus.Internal
public interface ViaPacketSink {
    void sendInjectedClientbound(byte[] idAndData);

    void dispatchInjectedServerbound(byte[] idAndData);

    /**
     * Via threw while transforming a packet (called once, under the transform lock). The packet is dropped;
     * the implementation must end the connection.
     */
    void transformFailed(RuntimeException cause);
}
