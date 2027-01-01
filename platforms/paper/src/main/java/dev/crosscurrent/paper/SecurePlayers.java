package dev.crosscurrent.paper;

import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.Handshake;
import dev.crosscurrent.secure.Packer;
import dev.crosscurrent.secure.Refusals;
import dev.crosscurrent.secure.Sealer;
import dev.crosscurrent.secure.SecureConnection;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.MessageToByteEncoder;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Only lets gateways with the cluster key into this Paper server, and encrypts what they say. It's SecureConnection
 * again, but in the way Paper handles connections. Minecraft doesn't notice any of it.
 */
final class SecurePlayers {
    private final ClusterKey key;
    private final Refusals refusals;

    SecurePlayers(ClusterKey key, Logger log) {
        this.key = key;
        this.refusals = new Refusals(log::warning);
    }

    /** For every new connection, before anything is read from it. */
    void protect(Channel channel) {
        channel.config().setOption(ChannelOption.SO_SNDBUF, SecureConnection.PLAYER_BUFFER);
        channel.config().setOption(ChannelOption.SO_RCVBUF, SecureConnection.PLAYER_BUFFER);
        Seal seal = new Seal();
        channel.pipeline().addFirst("crosscurrent-seal", seal).addFirst("crosscurrent-open", new Open(seal));
    }

    private final class Open extends ByteToMessageDecoder {
        private final Seal seal;
        /** Null until the handshake is done. */
        private Sealer sealer;
        private final Packer packer = new Packer(false);

        Open(Seal seal) {
            this.seal = seal;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext context) {
            context.executor().schedule(() -> {
                if (sealer == null) context.close();
            }, SecureConnection.HANDSHAKE_MILLIS, TimeUnit.MILLISECONDS);
        }

        @Override
        protected void decode(ChannelHandlerContext context, ByteBuf in, List<Object> out) throws GeneralSecurityException {
            if (sealer == null) {
                if (!(context.channel().remoteAddress() instanceof InetSocketAddress from) || !Address.isAllowed(from.getAddress())) throw new GeneralSecurityException("Not from here");
                if (in.readableBytes() < Handshake.MESSAGE) return;
                Handshake handshake = new Handshake(false, key, SecureConnection.PLAYERS);
                handshake.read(take(in, Handshake.MESSAGE));
                context.writeAndFlush(Unpooled.wrappedBuffer(handshake.write()));
                sealer = handshake.receiving();
                seal.sealer = handshake.sending();
                boolean here = from.getAddress().isLoopbackAddress() || context.channel().localAddress() instanceof InetSocketAddress me && from.getAddress().equals(me.getAddress());
                seal.packer = new Packer(!here);
                return;
            }
            if (in.readableBytes() < 2) return;
            int length = in.getUnsignedShort(in.readerIndex());
            if (in.readableBytes() < 2 + length) return;
            in.skipBytes(2);
            byte[] open = packer.unpack(sealer.open(take(in, length), 0, length));
            if (open.length > 0) out.add(Unpooled.wrappedBuffer(open));
        }

        private static byte[] take(ByteBuf in, int length) {
            byte[] bytes = new byte[length];
            in.readBytes(bytes);
            return bytes;
        }

        /** Minecraft would try to answer, but there's nobody to talk to. */
        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable error) {
            Throwable why = error.getCause() instanceof GeneralSecurityException ? error.getCause() : error;
            if (why instanceof GeneralSecurityException && context.channel().remoteAddress() instanceof InetSocketAddress from) {
                refusals.add(from.getAddress().getHostAddress(), sealer == null ? "doesn't have the same " + ClusterKey.FILE : "sent something that was changed on the way");
            }
            context.close();
        }
    }

    private static final class Seal extends MessageToByteEncoder<ByteBuf> {
        private Sealer sealer;
        private Packer packer;

        @Override
        protected void encode(ChannelHandlerContext context, ByteBuf message, ByteBuf out) throws GeneralSecurityException {
            byte[] data = new byte[message.readableBytes()];
            message.readBytes(data);
            for (int at = 0; at < data.length; at += Packer.BIGGEST) {
                byte[] packed = packer.pack(data, at, Math.min(Packer.BIGGEST, data.length - at));
                byte[] sealed = sealer.seal(packed, 0, packed.length);
                out.writeShort(sealed.length).writeBytes(sealed);
            }
        }
    }
}
