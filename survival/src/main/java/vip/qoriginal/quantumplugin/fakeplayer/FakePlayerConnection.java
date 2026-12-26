package vip.qoriginal.quantumplugin.fakeplayer;

import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

final class FakePlayerConnection extends ServerGamePacketListenerImpl {
    FakePlayerConnection(MinecraftServer server, ServerPlayer player, GameProfile profile) {
        super(server, new Connection(PacketFlow.SERVERBOUND), player, CommonListenerCookie.createInitial(profile, false));
        new EmbeddedChannel(connection);
    }

    @Override
    public void send(Packet<?> packet) {
        if (packet instanceof ClientboundPlayerPositionPacket position && isAcceptingMessages()) {
            handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(
                    position.id(), player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot()
            ));
        }
    }

    @Override
    public void send(Packet<?> packet, io.netty.channel.ChannelFutureListener listener) {
        send(packet);
    }

    @Override
    public boolean isAcceptingMessages() {
        return connection.isConnected();
    }

    @Override
    protected void keepConnectionAlive() {
    }

    @Override
    public void disconnect(DisconnectionDetails disconnectionInfo) {
        connection.disconnect(disconnectionInfo);
    }

    @Override
    public void disconnectAsync(DisconnectionDetails disconnectionInfo) {
        connection.disconnectNonBlocking(disconnectionInfo);
    }
}
