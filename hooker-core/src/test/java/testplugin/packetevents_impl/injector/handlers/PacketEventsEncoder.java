package testplugin.packetevents_impl.injector.handlers;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;

import java.util.ArrayDeque;
import java.util.Queue;

/**
 * Simulates GrimAC's relocated shaded {@code PacketEventsEncoder} freezing outbound PLAY packets
 * during Paper 1.21.9+ / 26.3 login and draining {@code queuedMessages} via {@code setHold(ch, false)}
 * directly through {@code this.write(ctx, msg, promise) -> ctx.write(msg, promise)} outside Netty's
 * {@code invokeWrite} dispatch.
 */
public final class PacketEventsEncoder extends ChannelOutboundHandlerAdapter {

    private record QueuedMessage(Object message, ChannelPromise promise) {
    }

    private final Queue<QueuedMessage> queuedMessages = new ArrayDeque<>();
    private boolean hold;

    public void setHold(Channel channel, boolean hold) throws Exception {
        if (this.hold == hold) {
            return;
        }
        this.hold = hold;
        if (!hold && !queuedMessages.isEmpty()) {
            ChannelHandlerContext ctx = channel.pipeline().context(this);
            QueuedMessage queued;
            while ((queued = queuedMessages.poll()) != null) {
                this.write(ctx, queued.message(), queued.promise());
            }
            ctx.flush();
        }
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (hold) {
            queuedMessages.add(new QueuedMessage(msg, promise));
            return;
        }
        ctx.write(msg, promise);
    }

    public void triggerExceptionClose(ChannelHandlerContext ctx) {
        ctx.close();
    }
}
