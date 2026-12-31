package testplugin.packetevents_impl.netty.channel;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;

/**
 * Simulates GrimAC's relocated shaded {@code ChannelOperatorModernImpl}.
 */
public final class ChannelOperatorModernImpl {

    private ChannelOperatorModernImpl() {
    }

    public static Object writeInContext(Object channelObj, String handlerName, Object byteBuf) {
        Channel channel = (Channel) channelObj;
        ChannelHandlerContext ctx = channel.pipeline().context(handlerName);
        Object future = ctx.write(byteBuf, ctx.newPromise());
        ctx.flush();
        return future;
    }

    public static Object writeAndFlushInContext(Object channelObj, String handlerName, Object byteBuf) {
        Channel channel = (Channel) channelObj;
        ChannelHandlerContext ctx = channel.pipeline().context(handlerName);
        return ctx.writeAndFlush(byteBuf);
    }
}
