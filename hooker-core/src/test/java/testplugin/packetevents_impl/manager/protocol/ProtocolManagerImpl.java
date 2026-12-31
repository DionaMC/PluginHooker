package testplugin.packetevents_impl.manager.protocol;

import testplugin.packetevents_impl.netty.channel.ChannelOperatorModernImpl;

/**
 * Simulates GrimAC's relocated shaded {@code ProtocolManagerImpl} (e.g. {@code packetevents-impl} /
 * {@code packetevents_impl}) instrumented live by {@code PacketEventsPatch}.
 */
public final class ProtocolManagerImpl {

    public void sendPacketSilently(Object channel, Object byteBuf) {
        ChannelOperatorModernImpl.writeAndFlushInContext(channel, "pe-encoder-grim", byteBuf);
    }
}
