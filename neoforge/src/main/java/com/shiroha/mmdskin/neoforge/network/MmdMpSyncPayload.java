/* 文件职责：定义 NeoForge 独立多人联机同步 Payload（上限 1536 字节，与旧 256 字节通道隔离）。 */
package com.shiroha.mmdskin.neoforge.network;

import com.shiroha.mmdskin.player.sync.mp.MpSyncProtocol;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public record MmdMpSyncPayload(UUID senderUUID, byte[] data) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<MmdMpSyncPayload> TYPE =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("mmdskin", "mp_sync"));

    public static final StreamCodec<FriendlyByteBuf, MmdMpSyncPayload> CODEC = StreamCodec.of(
            MmdMpSyncPayload::write,
            MmdMpSyncPayload::read
    );

    private static MmdMpSyncPayload read(FriendlyByteBuf buf) {
        UUID senderUUID = buf.readUUID();
        byte[] data = buf.readByteArray(MpSyncProtocol.MAX_PACKET_BYTES);
        return new MmdMpSyncPayload(senderUUID, data);
    }

    private static void write(FriendlyByteBuf buf, MmdMpSyncPayload payload) {
        buf.writeUUID(payload.senderUUID);
        buf.writeByteArray(payload.data);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
