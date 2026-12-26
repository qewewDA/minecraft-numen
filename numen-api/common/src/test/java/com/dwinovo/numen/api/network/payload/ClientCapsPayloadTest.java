package com.dwinovo.numen.api.network.payload;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Tag("mc")
class ClientCapsPayloadTest {

    @Test
    void roundTripsValidNamespaces() {
        ClientCapsPayload sent = new ClientCapsPayload(List.of("litematica", "create"));
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        sent.write(buf);
        ClientCapsPayload read = ClientCapsPayload.read(buf);

        assertEquals(sent, read);
        assertEquals(0, buf.readableBytes());
    }

    @Test
    void rejectsNegativeListCount() {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeVarInt(-1);
        assertThrows(DecoderException.class, () -> ClientCapsPayload.read(buf));
    }

    @Test
    void rejectsTooManyNamespaces() {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeVarInt(ClientCapsPayload.MAX_PROVIDED + 1);
        assertThrows(DecoderException.class, () -> ClientCapsPayload.read(buf));
    }

    @Test
    void rejectsOverlongNamespace() {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeVarInt(1);
        buf.writeUtf("a".repeat(ClientCapsPayload.MAX_NAMESPACE_LEN + 1));
        assertThrows(DecoderException.class, () -> ClientCapsPayload.read(buf));
    }
}
