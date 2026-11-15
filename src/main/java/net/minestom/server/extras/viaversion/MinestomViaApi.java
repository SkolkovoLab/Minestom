package net.minestom.server.extras.viaversion;

import com.viaversion.viaversion.ViaAPIBase;
import com.viaversion.viaversion.api.legacy.LegacyViaAPI;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import io.netty.buffer.ByteBuf;
import net.minestom.server.entity.Player;
import net.minestom.server.network.player.PlayerConnection;

import java.util.UUID;

// Lookups by UUID come from ViaAPIBase via Via's connection manager, which registers each connection on login.
final class MinestomViaApi extends ViaAPIBase<PlayerConnection> {
    @Override
    public ProtocolVersion getPlayerProtocolVersion(PlayerConnection connection) {
        final Player player = connection.getPlayer();
        return player != null ? this.getPlayerProtocolVersion(player.getUuid()) : ProtocolVersion.unknown;
    }

    @Override
    public void sendRawPacket(PlayerConnection player, ByteBuf packet) {
        throw new UnsupportedOperationException("Raw packet sending is not supported by the Minestom Via platform");
    }

    @Override
    public void sendRawPacket(UUID uuid, ByteBuf packet) {
        throw new UnsupportedOperationException("Raw packet sending is not supported by the Minestom Via platform");
    }

    @Override
    public LegacyViaAPI<PlayerConnection> legacyAPI() {
        return (title, health, color, style) -> {
            throw new UnsupportedOperationException("Legacy boss bars are not supported by the Minestom Via platform");
        };
    }
}
