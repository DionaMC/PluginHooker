package testplugin;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;

public final class MockNettyPluginActor extends ChannelDuplexHandler {

    /**
     * Simulates Intave 15's non-tail encoder/sender writing directly to its saved {@link ChannelHandlerContext}
     * from an external timer/eventLoop task via silent ({@code send -> forward -> ctx.write}), non-silent
     * ({@code send -> this.write -> ctx.write}), and inherited adapter ({@code send -> super.write}) paths.
     */
    public static final class SimulatedIntaveSender extends ChannelOutboundHandlerAdapter {
        public ChannelFuture sendSilent(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) {
            return forward(ctx, buf, promise);
        }

        private ChannelFuture forward(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) {
            ChannelFuture future = ctx.write(buf, promise);
            ctx.flush();
            return future;
        }

        public void sendNonSilentDirect(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) {
            this.write(ctx, buf, promise);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            ctx.write(msg, promise);
            ctx.flush();
        }

        public void sendNonSilentViaSuperWrite(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) throws Exception {
            super.write(ctx, buf, promise);
            ctx.flush();
        }

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            ctx.close(promise);
        }

        @Override
        public void disconnect(ChannelHandlerContext ctx, ChannelPromise promise) {
            ctx.disconnect(promise);
        }

        public void closeViaSuper(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
            super.close(ctx, promise);
        }
    }

    public static final class SimulatedIntaveReceiver extends io.netty.channel.ChannelInboundHandlerAdapter {
        public void injectDirect(ChannelHandlerContext ctx, ByteBuf buf) {
            ctx.fireChannelRead(buf);
        }

        public void injectViaSuperChannelRead(ChannelHandlerContext ctx, ByteBuf buf) throws Exception {
            super.channelRead(ctx, buf);
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        throw new AssertionError("Disabled plugin channelRead should have been bypassed");
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        throw new AssertionError("Disabled plugin write should have been bypassed");
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
        forwardCloseViaHelper(ctx, promise);
    }

    private void forwardCloseViaHelper(ChannelHandlerContext ctx, ChannelPromise promise) {
        ctx.close(promise);
    }

    public static ChannelFuture writeOneArg(Channel ch, ByteBuf buf) {
        return ch.write(buf);
    }

    public static ChannelFuture writeTwoArgVoidPromise(Channel ch, ByteBuf buf) {
        return ch.write(buf, ch.voidPromise());
    }

    public static ChannelFuture writeAndFlushTwoArgPromise(Channel ch, ByteBuf buf, ChannelPromise promise) {
        return ch.writeAndFlush(buf, promise);
    }

    public static ChannelFuture writeOneArgToContext(ChannelHandlerContext ctx, ByteBuf buf) {
        ChannelFuture future = ctx.write(buf);
        ctx.flush();
        return future;
    }

    public static ChannelFuture forwardToContext(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) {
        return new SimulatedIntaveSender().sendSilent(ctx, buf, promise);
    }

    public static void sendViaOwnWriteMethod(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) {
        new SimulatedIntaveSender().sendNonSilentDirect(ctx, buf, promise);
    }

    public static void sendViaSuperWriteMethod(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) throws Exception {
        new SimulatedIntaveSender().sendNonSilentViaSuperWrite(ctx, buf, promise);
    }

    public static void closeViaHandlerCloseMethod(ChannelHandlerContext ctx, ChannelPromise promise) {
        new SimulatedIntaveSender().close(ctx, promise);
    }

    public static void disconnectViaHandlerDisconnectMethod(ChannelHandlerContext ctx, ChannelPromise promise) {
        new SimulatedIntaveSender().disconnect(ctx, promise);
    }

    public static void closeViaSuperCloseMethod(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
        new SimulatedIntaveSender().closeViaSuper(ctx, promise);
    }

    public static void fireChannelReadToContext(ChannelHandlerContext ctx, ByteBuf buf) {
        new SimulatedIntaveReceiver().injectDirect(ctx, buf);
    }

    public static void fireChannelReadViaAdapter(ChannelHandlerContext ctx, ByteBuf buf) throws Exception {
        new SimulatedIntaveReceiver().injectViaSuperChannelRead(ctx, buf);
    }

    public static Object fireChannelReadViaSharedPeOperator(
            Class<?> peOperatorClass,
            Channel ch,
            String handlerName,
            Object msg
    ) throws Exception {
        return peOperatorClass.getMethod("fireChannelReadInContext", Channel.class, String.class, Object.class)
                .invoke(null, ch, handlerName, msg);
    }

    public static ChannelFuture directClose(Channel ch) {
        return ch.close();
    }

    public static <T> T callViaAdventureWrapper(java.util.function.Supplier<T> apiCall) {
        return net.kyori.adventure.audience.SimulatedServerAudience.forwardFromAdventureDefault(apiCall);
    }

    public static void directNmsSend(net.minecraft.server.test.PlayerConnection conn, Object packet) {
        conn.sendPacket(packet);
    }

    public static void reflectiveNmsSend(net.minecraft.server.test.PlayerConnection conn, Object packet) throws Exception {
        net.minecraft.server.test.PlayerConnection.class.getMethod("sendPacket", Object.class).invoke(conn, packet);
    }

    public static void directNmsDisconnect(net.minecraft.server.test.PlayerConnection conn, String reason) {
        conn.disconnect(reason);
    }

    public static void directRawConnectionSend(net.minecraft.network.Connection conn, Object packet) {
        conn.send(packet);
    }

    public static void directRawConnectionSendThreeArg(net.minecraft.network.Connection conn, Object packet) {
        conn.send(packet, null, false);
    }

    public static void reflectiveRawConnectionSend(net.minecraft.network.Connection conn, Object packet) throws Exception {
        net.minecraft.network.Connection.class.getMethod("send", Object.class).invoke(conn, packet);
    }

    public static void directRawConnectionDisconnect(net.minecraft.network.Connection conn, Object reason) {
        conn.disconnect(reason);
    }

    public static ChannelFuture directWriteNmsPacket(Channel ch, Object nmsPacket) {
        return ch.writeAndFlush(nmsPacket);
    }

    public static Object writeViaSharedPeOperator(Class<?> peOperatorClass, Channel ch, Object msg) throws Exception {
        return peOperatorClass.getMethod("writeAndFlush", Channel.class, Object.class).invoke(null, ch, msg);
    }

    public static Object writeInContextViaSharedPeOperator(
            Class<?> peOperatorClass,
            Channel ch,
            String handlerName,
            Object msg
    ) throws Exception {
        return peOperatorClass.getMethod("writeAndFlushInContext", Channel.class, String.class, Object.class)
                .invoke(null, ch, handlerName, msg);
    }

    public static Object closeViaSharedPeOperator(Class<?> peOperatorClass, Channel ch) throws Exception {
        return peOperatorClass.getMethod("close", Channel.class).invoke(null, ch);
    }

    public static void triggerServerActionOnStack(Runnable serverAction) {
        serverAction.run();
    }

    public static boolean invokeGuard(int hookId, Object a0, Object a1, Object a2) {
        return dev.diona.pluginhooker.bridge.HookBridge.checkGuard(hookId, a0, a1, a2);
    }
}
