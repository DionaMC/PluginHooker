package dev.diona.pluginhooker;

import dev.diona.pluginhooker.agent.PatchManager;
import dev.diona.pluginhooker.api.player.HookedPlayer;
import dev.diona.pluginhooker.api.plugin.HookMode;
import dev.diona.pluginhooker.config.HookConfig;
import dev.diona.pluginhooker.service.PlayerRegistryImpl;
import dev.diona.pluginhooker.service.PluginRegistryImpl;
import dev.diona.pluginhooker.support.SandboxTestFixtures;
import dev.diona.pluginhooker.support.SandboxTestFixtures.ChildFirstActorLoader;
import dev.diona.pluginhooker.util.PlayerChannelResolver;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyAndNmsSandboxTest {

    private HookConfig config;
    private PluginRegistryImpl pluginRegistry;
    private PlayerRegistryImpl playerRegistry;
    private PatchManager patchManager;
    private ClassLoader parentLoader;

    @BeforeEach
    void setUp() {
        config = new HookConfig();
        pluginRegistry = new PluginRegistryImpl(config);
        playerRegistry = new PlayerRegistryImpl(pluginRegistry, config);
        pluginRegistry.setPlayerRegistry(playerRegistry);
        parentLoader = getClass().getClassLoader();
        patchManager = new PatchManager(Logger.getLogger("NettyAndNmsSandboxTest"), config, pluginRegistry, playerRegistry, parentLoader);
        patchManager.initialize();
    }

    @AfterEach
    void tearDown() {
        patchManager.shutdown();
    }

    @Test
    void nettyBypassEmptyBufferTwoArgWritesAndClosePropagation() throws Exception {
        try (ChildFirstActorLoader pluginLoader = new ChildFirstActorLoader(parentLoader)) {
            Plugin mockPlugin = SandboxTestFixtures.createMockPlugin(pluginLoader, "DisabledNettyAnticheat");
            pluginRegistry.registerPlugin(mockPlugin, HookMode.WHITELIST);

            HookedPlayer mockHookedPlayer = SandboxTestFixtures.createDisabledHookedPlayerProxy(parentLoader, "TestPlayer");
            Class<?> actorClass = Class.forName("testplugin.MockNettyPluginActor", true, pluginLoader);
            ChannelDuplexHandler disabledHandler = (ChannelDuplexHandler) actorClass.getDeclaredConstructor().newInstance();

            AtomicReference<Object> headReceivedWrite = new AtomicReference<>();
            ChannelDuplexHandler captureDownstream = new ChannelDuplexHandler() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    headReceivedWrite.set(msg);
                    super.write(ctx, msg, promise);
                }
            };

            EmbeddedChannel ch = new EmbeddedChannel(captureDownstream);
            ch.attr(PlayerChannelResolver.HOOKED_PLAYER_KEY).set(mockHookedPlayer);
            ch.pipeline().addLast("disabled_ac", disabledHandler);

            try {
                // 1. Bypassing disabled handler must preserve Unpooled.EMPTY_BUFFER flush markers
                ChannelFuture emptyFuture = ch.writeAndFlush(Unpooled.EMPTY_BUFFER);
                ch.runPendingTasks();
                assertSame(Unpooled.EMPTY_BUFFER, headReceivedWrite.get());
                assertTrue(emptyFuture.isSuccess());
                headReceivedWrite.set(null);
                ch.readOutbound();

                // 2. 1-arg write(buf), 2-arg write(buf, voidPromise) & writeAndFlush(buf, promise) from disabled plugin are blocked
                ByteBuf raw0 = Unpooled.buffer(4).writeInt(21);
                actorClass.getMethod("writeOneArg", Channel.class, ByteBuf.class).invoke(null, ch, raw0);
                ch.runPendingTasks();
                assertNull(headReceivedWrite.get());
                assertEquals(0, raw0.refCnt());

                ByteBuf raw1 = Unpooled.buffer(4).writeInt(42);
                actorClass.getMethod("writeTwoArgVoidPromise", Channel.class, ByteBuf.class).invoke(null, ch, raw1);
                ch.runPendingTasks();
                assertNull(headReceivedWrite.get());
                assertEquals(0, raw1.refCnt());

                ByteBuf raw2 = Unpooled.buffer(4).writeInt(99);
                ChannelPromise customPromise = ch.newPromise();
                Object retFuture = actorClass.getMethod("writeAndFlushTwoArgPromise", Channel.class, ByteBuf.class, ChannelPromise.class)
                        .invoke(null, ch, raw2, customPromise);
                ch.runPendingTasks();
                assertSame(customPromise, retFuture);
                assertTrue(customPromise.isSuccess());
                assertNull(headReceivedWrite.get());
                assertEquals(0, raw2.refCnt());

                // 3. Direct channel.close() from disabled plugin is blocked
                actorClass.getMethod("directClose", Channel.class).invoke(null, ch);
                ch.runPendingTasks();
                assertTrue(ch.isOpen());

                // 4. Server-initiated channel.close() propagating through disabled handler helper succeeds
                ch.close();
                ch.runPendingTasks();
                assertFalse(ch.isOpen());
            } finally {
                pluginRegistry.handlePluginDisable(mockPlugin);
            }
        }
    }

    @Test
    void nmsConnectionInitSendPacketAndDisconnectGuards() throws Exception {
        try (ChildFirstActorLoader pluginLoader = new ChildFirstActorLoader(parentLoader)) {
            Plugin mockPlugin = SandboxTestFixtures.createMockPlugin(pluginLoader, "DisabledNmsAnticheat");
            pluginRegistry.registerPlugin(mockPlugin, HookMode.WHITELIST);
            Class<?> actorClass = Class.forName("testplugin.MockNettyPluginActor", true, pluginLoader);

            UUID mockUuid = UUID.randomUUID();
            Player mockBukkitPlayer = SandboxTestFixtures.createStubPlayer(mockUuid, "NmsTestPlayer");
            net.minecraft.server.test.PlayerConnection nmsConn = new net.minecraft.server.test.PlayerConnection(mockBukkitPlayer);

            try {
                assertNotNull(playerRegistry.getPlayer(mockUuid), "PlayerConnection.<init> must auto-register player");

                nmsConn.sendPacket("server_pkt");
                assertEquals(1, nmsConn.sentPackets);

                actorClass.getMethod("directNmsSend", net.minecraft.server.test.PlayerConnection.class, Object.class)
                        .invoke(null, nmsConn, "plugin_pkt");
                actorClass.getMethod("reflectiveNmsSend", net.minecraft.server.test.PlayerConnection.class, Object.class)
                        .invoke(null, nmsConn, "reflective_pkt");
                assertEquals(1, nmsConn.sentPackets, "Direct and reflective NMS sendPacket from disabled plugin must be blocked");

                actorClass.getMethod("directNmsDisconnect", net.minecraft.server.test.PlayerConnection.class, String.class)
                        .invoke(null, nmsConn, "false kick");
                assertFalse(nmsConn.disconnected);

                nmsConn.disconnect("server shutdown");
                assertTrue(nmsConn.disconnected);
            } finally {
                playerRegistry.unregisterPlayer(mockBukkitPlayer);
                pluginRegistry.handlePluginDisable(mockPlugin);
            }
        }
    }

    @Test
    void compositeChannelExtractorResolvesAndGuardsNullHops() throws Exception {
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelDuplexHandler());
        net.minecraft.server.test.PlayerConnection conn = new net.minecraft.server.test.PlayerConnection(null);
        conn.networkManager = new net.minecraft.server.test.PlayerConnection.SimulatedNetworkManager(ch);
        var ep = new net.minecraft.server.test.PlayerConnection.SimulatedEntityPlayer(conn);
        Player connectedPlayer = SandboxTestFixtures.createStubPlayerWithEntity(
                UUID.randomUUID(), "ChannelTestPlayer", ep
        );

        assertSame(ch, PlayerChannelResolver.getChannel(connectedPlayer));

        // Null intermediate hop (connection == null) must return null safely without NPE
        ep.connection = null;
        assertNull(PlayerChannelResolver.getChannel(connectedPlayer));
        ch.finish();
    }

    @Test
    void rawNmsConnectionSharedPeChannelOperatorAndDirectPacketWriteGuards() throws Exception {
        try (ChildFirstActorLoader peLoader = new ChildFirstActorLoader(parentLoader, "testpe.");
             ChildFirstActorLoader disabledLoader = new ChildFirstActorLoader(peLoader, "testplugin.");
             ChildFirstActorLoader enabledLoader = new ChildFirstActorLoader(peLoader, "testplugin.")) {
            Plugin sharedPe = SandboxTestFixtures.createMockPlugin(peLoader, "packetevents");
            peLoader.setPlugin(sharedPe);
            Plugin disabledPlugin = SandboxTestFixtures.createMockPlugin(disabledLoader, "DisabledDiona");
            disabledLoader.setPlugin(disabledPlugin);
            Plugin enabledPlugin = SandboxTestFixtures.createMockPlugin(enabledLoader, "EnabledVulcan");
            enabledLoader.setPlugin(enabledPlugin);

            pluginRegistry.registerPlugin(disabledPlugin, HookMode.WHITELIST);
            pluginRegistry.registerPlugin(enabledPlugin, HookMode.WHITELIST);

            Class<?> peOperatorClass = Class.forName("testpe.ChannelOperatorModernImpl", true, peLoader);
            Class<?> disabledActor = Class.forName("testplugin.MockNettyPluginActor", true, disabledLoader);
            Class<?> enabledActor = Class.forName("testplugin.MockNettyPluginActor", true, enabledLoader);

            UUID playerUuid = UUID.randomUUID();
            Player bukkitPlayer = SandboxTestFixtures.createStubPlayer(playerUuid, "Loyisa");
            HookedPlayer hookedPlayer = playerRegistry.registerPlayer(bukkitPlayer);
            hookedPlayer.enablePlugin(enabledPlugin);

            AtomicReference<Object> headReceivedWrite = new AtomicReference<>();
            ChannelDuplexHandler captureDownstream = new ChannelDuplexHandler() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    headReceivedWrite.set(msg);
                    super.write(ctx, msg, promise);
                }
            };
            io.netty.handler.codec.MessageToMessageEncoder<String> multiOutputEncoder =
                    new io.netty.handler.codec.MessageToMessageEncoder<>(String.class) {
                        @Override
                        protected void encode(ChannelHandlerContext ctx, String msg, java.util.List<Object> out) {
                            out.add(Unpooled.copiedBuffer(msg.getBytes()));
                            out.add(Unpooled.copiedBuffer(msg.getBytes()));
                        }
                    };

            EmbeddedChannel ch = new EmbeddedChannel(captureDownstream);
            ch.pipeline().addLast("pe-encoder-packetevents", new ChannelDuplexHandler());
            ch.pipeline().addLast("multi_encoder", multiOutputEncoder);
            ch.attr(PlayerChannelResolver.HOOKED_PLAYER_KEY).set(hookedPlayer);

            // 1. Handshake/login Connection (null channel attr & null ServerPlayer) never NPEs
            net.minecraft.network.Connection loginConn = new net.minecraft.network.Connection(null, null);
            disabledActor.getMethod("directRawConnectionSend", net.minecraft.network.Connection.class, Object.class)
                    .invoke(null, loginConn, "login_pkt");
            assertEquals(1, loginConn.sentPackets);

            // 2. PLAY Connection resolved via channel fast-path, NettyChannelProxy unwrap, AND entity fallback
            Channel channelProxy = SandboxTestFixtures.createSimulatedNettyChannelProxy(ch);
            net.minecraft.network.Connection channelBoundConn = new net.minecraft.network.Connection(ch, null);
            net.minecraft.network.Connection proxyBoundConn = new net.minecraft.network.Connection(channelProxy, null);
            net.minecraft.network.Connection entityBoundConn = new net.minecraft.network.Connection(null, bukkitPlayer);

            try {
                // Disabled plugin blocked on 1-arg send, reflective send, 3-arg send, proxy-channel send, and disconnect
                disabledActor.getMethod("directRawConnectionSend", net.minecraft.network.Connection.class, Object.class)
                        .invoke(null, channelBoundConn, "diona_ping");
                disabledActor.getMethod("reflectiveRawConnectionSend", net.minecraft.network.Connection.class, Object.class)
                        .invoke(null, channelBoundConn, "diona_reflective_ping");
                disabledActor.getMethod("directRawConnectionSend", net.minecraft.network.Connection.class, Object.class)
                        .invoke(null, proxyBoundConn, "diona_proxy_ping");
                disabledActor.getMethod("directRawConnectionSendThreeArg", net.minecraft.network.Connection.class, Object.class)
                        .invoke(null, entityBoundConn, "diona_ping_noflush");
                assertEquals(0, channelBoundConn.sentPackets);
                assertEquals(0, proxyBoundConn.sentPackets);
                assertEquals(0, entityBoundConn.sentPackets);

                disabledActor.getMethod("directRawConnectionDisconnect", net.minecraft.network.Connection.class, Object.class)
                        .invoke(null, channelBoundConn, "false disconnect");
                assertFalse(channelBoundConn.disconnected);

                // Enabled plugin & server itself are allowed on raw Connection
                enabledActor.getMethod("directRawConnectionSend", net.minecraft.network.Connection.class, Object.class)
                        .invoke(null, channelBoundConn, "vulcan_ping");
                channelBoundConn.send("server_bundle");
                assertEquals(2, channelBoundConn.sentPackets);

                // 3. Direct Netty channel.writeAndFlush(NMS Packet) blocked for disabled plugin, allowed for server/enabled,
                // and one-shot internalNmsWrite token does NOT leak into re-entrant writes inside downstream handlers
                var pingPacket = new net.minecraft.network.Connection.SimulatedPingPayload(-31662);
                var leakedNestedPacket = new net.minecraft.network.Connection.SimulatedPingPayload(-31661);
                disabledActor.getMethod("directWriteNmsPacket", Channel.class, Object.class)
                        .invoke(null, ch, pingPacket);
                ch.runPendingTasks();
                assertNull(headReceivedWrite.get());

                ch.pipeline().addAfter("pe-encoder-packetevents", "reentrant_probe", new ChannelDuplexHandler() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        if (msg == pingPacket) {
                            disabledActor.getMethod("directWriteNmsPacket", Channel.class, Object.class)
                                    .invoke(null, ch, leakedNestedPacket);
                        }
                        super.write(ctx, msg, promise);
                    }
                });
                channelBoundConn.send(pingPacket);
                ch.runPendingTasks();
                assertSame(pingPacket, ch.readOutbound());
                assertNull(ch.readOutbound(), "Re-entrant disabled plugin write during server doSendPacket must still be blocked");
                ch.pipeline().remove("reentrant_probe");
                headReceivedWrite.set(null);

                enabledActor.getMethod("directWriteNmsPacket", Channel.class, Object.class)
                        .invoke(null, ch, pingPacket);
                ch.runPendingTasks();
                assertSame(pingPacket, headReceivedWrite.get());
                headReceivedWrite.set(null);
                ch.readOutbound();

                // 4. Standalone packetevents ChannelOperatorModernImpl writeAndFlush / writeAndFlushInContext / close
                ByteBuf blockedBuf1 = Unpooled.buffer(4).writeInt(-31662);
                disabledActor.getMethod("writeViaSharedPeOperator", Class.class, Channel.class, Object.class)
                        .invoke(null, peOperatorClass, ch, blockedBuf1);
                ch.runPendingTasks();
                assertNull(headReceivedWrite.get());
                assertEquals(0, blockedBuf1.refCnt());

                ByteBuf blockedBuf2 = Unpooled.buffer(4).writeInt(-31661);
                disabledActor.getMethod(
                        "writeInContextViaSharedPeOperator", Class.class, Channel.class, String.class, Object.class
                ).invoke(null, peOperatorClass, ch, "pe-encoder-packetevents", blockedBuf2);
                ch.runPendingTasks();
                assertNull(headReceivedWrite.get());
                assertEquals(0, blockedBuf2.refCnt());

                disabledActor.getMethod("closeViaSharedPeOperator", Class.class, Channel.class)
                        .invoke(null, peOperatorClass, ch);
                ch.runPendingTasks();
                assertTrue(ch.isOpen(), "ChannelOperatorModernImpl.close from disabled plugin must be blocked");

                ByteBuf allowedBuf = Unpooled.buffer(4).writeInt(-31662);
                enabledActor.getMethod("writeViaSharedPeOperator", Class.class, Channel.class, Object.class)
                        .invoke(null, peOperatorClass, ch, allowedBuf);
                ch.runPendingTasks();
                assertSame(allowedBuf, headReceivedWrite.get());
                headReceivedWrite.set(null);
                ReferenceCountUtil.safeRelease(ch.readOutbound());

                // 5. MessageToMessageEncoder writePromiseCombiner (non-void promise, >1 output) never false-blocks
                // even when a disabled plugin frame sits deeper on the call stack
                ChannelPromise bundlePromise = ch.newPromise();
                Runnable serverBundleWrite = () -> ch.writeAndFlush("bundle", bundlePromise);
                disabledActor.getMethod("triggerServerActionOnStack", Runnable.class)
                        .invoke(null, serverBundleWrite);
                ch.runPendingTasks();
                assertTrue(bundlePromise.isSuccess());
                assertNotNull(headReceivedWrite.get());
                while (true) {
                    Object out = ch.readOutbound();
                    if (out == null) {
                        break;
                    }
                    ReferenceCountUtil.safeRelease(out);
                }
            } finally {
                ch.finish();
                playerRegistry.unregisterPlayer(bukkitPlayer);
                pluginRegistry.handlePluginDisable(disabledPlugin);
                pluginRegistry.handlePluginDisable(enabledPlugin);
                pluginRegistry.handlePluginDisable(sharedPe);
            }
        }
    }

    @Test
    void nonTailTwoArgContextWritesAndActiveOutboundFastPath() throws Exception {
        try (ChildFirstActorLoader disabledLoader = new ChildFirstActorLoader(parentLoader, "testplugin.");
             ChildFirstActorLoader enabledLoader = new ChildFirstActorLoader(parentLoader, "testplugin.")) {
            Plugin disabledPlugin = SandboxTestFixtures.createMockPlugin(disabledLoader, "DisabledIntave");
            disabledLoader.setPlugin(disabledPlugin);
            Plugin enabledPlugin = SandboxTestFixtures.createMockPlugin(enabledLoader, "EnabledIntave");
            enabledLoader.setPlugin(enabledPlugin);

            pluginRegistry.registerPlugin(disabledPlugin, HookMode.WHITELIST);
            pluginRegistry.registerPlugin(enabledPlugin, HookMode.WHITELIST);

            Class<?> disabledActor = Class.forName("testplugin.MockNettyPluginActor", true, disabledLoader);
            Class<?> enabledActor = Class.forName("testplugin.MockNettyPluginActor", true, enabledLoader);
            ChannelDuplexHandler disabledEncoder = (ChannelDuplexHandler) disabledActor.getDeclaredConstructor().newInstance();

            UUID playerUuid = UUID.randomUUID();
            Player bukkitPlayer = SandboxTestFixtures.createStubPlayer(playerUuid, "IntaveTestPlayer");
            HookedPlayer hookedPlayer = playerRegistry.registerPlayer(bukkitPlayer);
            hookedPlayer.enablePlugin(enabledPlugin);

            java.util.List<Object> downstreamWrites = new java.util.ArrayList<>();
            ChannelDuplexHandler captureDownstream = new ChannelDuplexHandler() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    downstreamWrites.add(msg);
                    super.write(ctx, msg, promise);
                }
            };
            io.netty.handler.codec.MessageToMessageEncoder<String> multiOutputEncoder =
                    new io.netty.handler.codec.MessageToMessageEncoder<>(String.class) {
                        @Override
                        protected void encode(ChannelHandlerContext ctx, String msg, java.util.List<Object> out) {
                            out.add(Unpooled.copiedBuffer((msg + "-1").getBytes()));
                            out.add(Unpooled.copiedBuffer((msg + "-2").getBytes()));
                        }
                    };

            EmbeddedChannel ch = new EmbeddedChannel(captureDownstream);
            ch.attr(PlayerChannelResolver.HOOKED_PLAYER_KEY).set(hookedPlayer);
            ch.pipeline().addLast("intave-encoder", disabledEncoder);
            ch.pipeline().addLast("multi_encoder", multiOutputEncoder);

            ChannelHandlerContext intaveCtx = ch.pipeline().context("intave-encoder");
            assertNotNull(intaveCtx);

            var forwardDisabled = disabledActor.getMethod(
                    "forwardToContext", ChannelHandlerContext.class, ByteBuf.class, ChannelPromise.class
            );
            var ownWriteDisabled = disabledActor.getMethod(
                    "sendViaOwnWriteMethod", ChannelHandlerContext.class, ByteBuf.class, ChannelPromise.class
            );
            var superWriteDisabled = disabledActor.getMethod(
                    "sendViaSuperWriteMethod", ChannelHandlerContext.class, ByteBuf.class, ChannelPromise.class
            );
            var oneArgDisabled = disabledActor.getMethod(
                    "writeOneArgToContext", ChannelHandlerContext.class, ByteBuf.class
            );
            var forwardEnabled = enabledActor.getMethod(
                    "forwardToContext", ChannelHandlerContext.class, ByteBuf.class, ChannelPromise.class
            );
            var ownWriteEnabled = enabledActor.getMethod(
                    "sendViaOwnWriteMethod", ChannelHandlerContext.class, ByteBuf.class, ChannelPromise.class
            );
            var superWriteEnabled = enabledActor.getMethod(
                    "sendViaSuperWriteMethod", ChannelHandlerContext.class, ByteBuf.class, ChannelPromise.class
            );

            try {
                // 1. Disabled plugin non-tail 2-arg ctx.write(buf, promise) via Sender.send -> Sender.forward
                ByteBuf silentNewPromiseBuf = Unpooled.buffer(4).writeInt(1001);
                ChannelPromise silentPromise = intaveCtx.newPromise();
                Object silentRet = forwardDisabled.invoke(null, intaveCtx, silentNewPromiseBuf, silentPromise);
                ch.runPendingTasks();
                assertSame(silentPromise, silentRet);
                assertTrue(silentPromise.isSuccess());
                assertEquals(0, silentNewPromiseBuf.refCnt());
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                ByteBuf silentVoidPromiseBuf = Unpooled.buffer(4).writeInt(1002);
                Object silentVoidRet = forwardDisabled.invoke(null, intaveCtx, silentVoidPromiseBuf, intaveCtx.voidPromise());
                ch.runPendingTasks();
                assertSame(intaveCtx.voidPromise(), silentVoidRet);
                assertEquals(0, silentVoidPromiseBuf.refCnt());
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                ByteBuf oneArgBuf = Unpooled.buffer(4).writeInt(1003);
                oneArgDisabled.invoke(null, intaveCtx, oneArgBuf);
                ch.runPendingTasks();
                assertEquals(0, oneArgBuf.refCnt());
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                // 2. Disabled plugin non-tail 2-arg ctx.write(buf, promise) via Sender.send -> this.write -> ctx.write
                // (top non-Netty frame method name is "write", must still be blocked when outside activeOutboundCtx)
                ByteBuf nonSilentNewPromiseBuf = Unpooled.buffer(4).writeInt(2001);
                ChannelPromise nonSilentPromise = intaveCtx.newPromise();
                ownWriteDisabled.invoke(null, intaveCtx, nonSilentNewPromiseBuf, nonSilentPromise);
                ch.runPendingTasks();
                assertTrue(nonSilentPromise.isSuccess());
                assertEquals(0, nonSilentNewPromiseBuf.refCnt());
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                ByteBuf nonSilentVoidPromiseBuf = Unpooled.buffer(4).writeInt(2002);
                ownWriteDisabled.invoke(null, intaveCtx, nonSilentVoidPromiseBuf, intaveCtx.voidPromise());
                ch.runPendingTasks();
                assertEquals(0, nonSilentVoidPromiseBuf.refCnt());
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                // 3. Disabled plugin non-tail 2-arg ctx.write(buf, promise) via Sender.send -> super.write (ChannelOutboundHandlerAdapter)
                ByteBuf superWriteBuf = Unpooled.buffer(4).writeInt(2003);
                ChannelPromise superPromise = intaveCtx.newPromise();
                superWriteDisabled.invoke(null, intaveCtx, superWriteBuf, superPromise);
                ch.runPendingTasks();
                assertTrue(superPromise.isSuccess());
                assertEquals(0, superWriteBuf.refCnt());
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                // 4. Enabled plugin using the exact same non-tail 2-arg call paths is allowed
                ByteBuf enabledSilentBuf = Unpooled.buffer(4).writeInt(3001);
                ChannelPromise enabledSilentPromise = intaveCtx.newPromise();
                forwardEnabled.invoke(null, intaveCtx, enabledSilentBuf, enabledSilentPromise);
                ch.runPendingTasks();
                assertTrue(enabledSilentPromise.isSuccess());
                assertEquals(1, downstreamWrites.size());
                assertSame(enabledSilentBuf, downstreamWrites.getFirst());
                ReferenceCountUtil.safeRelease(ch.readOutbound());
                downstreamWrites.clear();

                ByteBuf enabledOwnWriteBuf = Unpooled.buffer(4).writeInt(3002);
                ChannelPromise enabledOwnWritePromise = intaveCtx.newPromise();
                ownWriteEnabled.invoke(null, intaveCtx, enabledOwnWriteBuf, enabledOwnWritePromise);
                ch.runPendingTasks();
                assertTrue(enabledOwnWritePromise.isSuccess());
                assertEquals(1, downstreamWrites.size());
                assertSame(enabledOwnWriteBuf, downstreamWrites.getFirst());
                ReferenceCountUtil.safeRelease(ch.readOutbound());
                downstreamWrites.clear();

                ByteBuf enabledSuperWriteBuf = Unpooled.buffer(4).writeInt(3003);
                superWriteEnabled.invoke(null, intaveCtx, enabledSuperWriteBuf, intaveCtx.voidPromise());
                ch.runPendingTasks();
                assertEquals(1, downstreamWrites.size());
                assertSame(enabledSuperWriteBuf, downstreamWrites.getFirst());
                ReferenceCountUtil.safeRelease(ch.readOutbound());
                downstreamWrites.clear();

                // 5. Normal pipeline forwarding through MessageToMessageEncoder (writePromiseCombiner multi-output)
                // and bypassed disabled handler passes cleanly without false-blocking
                ChannelPromise bundlePromise = ch.newPromise();
                Runnable serverBundleWrite = () -> ch.writeAndFlush("bundle", bundlePromise);
                disabledActor.getMethod("triggerServerActionOnStack", Runnable.class)
                        .invoke(null, serverBundleWrite);
                ch.runPendingTasks();
                assertTrue(bundlePromise.isSuccess());
                assertEquals(2, downstreamWrites.size());
                downstreamWrites.clear();
                while (true) {
                    Object out = ch.readOutbound();
                    if (out == null) {
                        break;
                    }
                    ReferenceCountUtil.safeRelease(out);
                }

                // 6. Behavioral proof of O(1) activeOutboundCtx fast-path:
                // - Forwarding on the handler's OWN active ctx skips StackWalker (allowed even if helper is in disabledLoader)
                // - Writing on a DIFFERENT ctx (intaveCtx != activeOutboundCtx) during the same dispatch is STILL blocked
                ByteBuf crossCtxLeakBuf = Unpooled.buffer(4).writeInt(4002);
                ChannelPromise crossCtxLeakPromise = intaveCtx.newPromise();
                ch.pipeline().addLast("active_ctx_probe", new ChannelDuplexHandler() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        if (msg instanceof ByteBuf buf) {
                            // Cross-context leak by disabled plugin must still be blocked
                            forwardDisabled.invoke(null, intaveCtx, crossCtxLeakBuf, crossCtxLeakPromise);
                            // Same-context forwarding hits O(1) activeOutboundCtx fast-path without StackWalker
                            forwardDisabled.invoke(null, ctx, buf, promise);
                            return;
                        }
                        super.write(ctx, msg, promise);
                    }
                });
                ByteBuf normalOutboundBuf = Unpooled.buffer(4).writeInt(4001);
                ChannelFuture normalFuture = ch.writeAndFlush(normalOutboundBuf);
                ch.runPendingTasks();
                assertTrue(normalFuture.isSuccess());
                assertTrue(crossCtxLeakPromise.isSuccess());
                assertEquals(0, crossCtxLeakBuf.refCnt(), "Cross-context write by disabled plugin must be blocked");
                assertEquals(1, downstreamWrites.size());
                assertSame(normalOutboundBuf, downstreamWrites.getFirst());
                ReferenceCountUtil.safeRelease(ch.readOutbound());
                downstreamWrites.clear();
                ch.pipeline().remove("active_ctx_probe");

                // 7. activeOutboundCtx is restored cleanly even when a handler throws during write()
                ch.pipeline().addLast("throwing_probe", new ChannelDuplexHandler() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                        throw new IllegalStateException("simulated encoder failure");
                    }
                });
                ChannelHandlerContext throwingCtx = ch.pipeline().context("throwing_probe");
                ByteBuf failBuf = Unpooled.buffer(4).writeInt(5001);
                ChannelFuture failedFuture = ch.writeAndFlush(failBuf);
                ch.runPendingTasks();
                assertFalse(failedFuture.isSuccess());
                ReferenceCountUtil.safeRelease(failBuf);
                downstreamWrites.clear();

                // After throwing_probe fails, activeOutboundCtx must be null so direct writes on throwingCtx are blocked
                ByteBuf postThrowBuf = Unpooled.buffer(4).writeInt(5002);
                ChannelPromise postThrowPromise = throwingCtx.newPromise();
                forwardDisabled.invoke(null, throwingCtx, postThrowBuf, postThrowPromise);
                ch.runPendingTasks();
                assertTrue(postThrowPromise.isSuccess());
                assertEquals(0, postThrowBuf.refCnt());
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());
            } finally {
                ch.finish();
                playerRegistry.unregisterPlayer(bukkitPlayer);
                pluginRegistry.handlePluginDisable(disabledPlugin);
                pluginRegistry.handlePluginDisable(enabledPlugin);
            }
        }
    }

    @Test
    void nonHeadInboundFireReadHandlerCloseBypassAndNmsWriteExceptionCleanup() throws Exception {
        try (ChildFirstActorLoader peLoader = new ChildFirstActorLoader(parentLoader, "testpe.");
             ChildFirstActorLoader disabledLoader = new ChildFirstActorLoader(peLoader, "testplugin.");
             ChildFirstActorLoader enabledLoader = new ChildFirstActorLoader(peLoader, "testplugin.")) {
            Plugin sharedPe = SandboxTestFixtures.createMockPlugin(peLoader, "packetevents");
            peLoader.setPlugin(sharedPe);
            Plugin disabledPlugin = SandboxTestFixtures.createMockPlugin(disabledLoader, "DisabledIntave");
            disabledLoader.setPlugin(disabledPlugin);
            Plugin enabledPlugin = SandboxTestFixtures.createMockPlugin(enabledLoader, "EnabledIntave");
            enabledLoader.setPlugin(enabledPlugin);

            pluginRegistry.registerPlugin(disabledPlugin, HookMode.WHITELIST);
            pluginRegistry.registerPlugin(enabledPlugin, HookMode.WHITELIST);

            Class<?> peOperatorClass = Class.forName("testpe.ChannelOperatorModernImpl", true, peLoader);
            Class<?> disabledActor = Class.forName("testplugin.MockNettyPluginActor", true, disabledLoader);
            Class<?> enabledActor = Class.forName("testplugin.MockNettyPluginActor", true, enabledLoader);
            ChannelDuplexHandler disabledHandler = (ChannelDuplexHandler) disabledActor.getDeclaredConstructor().newInstance();

            UUID playerUuid = UUID.randomUUID();
            Player bukkitPlayer = SandboxTestFixtures.createStubPlayer(playerUuid, "InboundCloseTestPlayer");
            HookedPlayer hookedPlayer = playerRegistry.registerPlayer(bukkitPlayer);
            hookedPlayer.enablePlugin(enabledPlugin);

            java.util.List<Object> receivedInbound = new java.util.ArrayList<>();
            io.netty.handler.codec.MessageToMessageDecoder<String> multiInboundDecoder =
                    new io.netty.handler.codec.MessageToMessageDecoder<>(String.class) {
                        @Override
                        protected void decode(ChannelHandlerContext ctx, String msg, java.util.List<Object> out) {
                            out.add(Unpooled.copiedBuffer((msg + "-in1").getBytes()));
                            out.add(Unpooled.copiedBuffer((msg + "-in2").getBytes()));
                        }
                    };
            ChannelDuplexHandler captureInboundTail = new ChannelDuplexHandler() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    receivedInbound.add(msg);
                    ReferenceCountUtil.safeRelease(msg);
                }
            };

            EmbeddedChannel ch = new EmbeddedChannel(captureInboundTail);
            ch.attr(PlayerChannelResolver.HOOKED_PLAYER_KEY).set(hookedPlayer);
            ch.pipeline().addFirst("intave-decoder", disabledHandler);
            ch.pipeline().addFirst("multi_decoder", multiInboundDecoder);

            ChannelHandlerContext intaveCtx = ch.pipeline().context("intave-decoder");
            assertNotNull(intaveCtx);

            var fireDisabled = disabledActor.getMethod("fireChannelReadToContext", ChannelHandlerContext.class, ByteBuf.class);
            var fireAdapterDisabled = disabledActor.getMethod("fireChannelReadViaAdapter", ChannelHandlerContext.class, ByteBuf.class);
            var firePeDisabled = disabledActor.getMethod(
                    "fireChannelReadViaSharedPeOperator", Class.class, Channel.class, String.class, Object.class
            );
            var fireEnabled = enabledActor.getMethod("fireChannelReadToContext", ChannelHandlerContext.class, ByteBuf.class);
            var firePeEnabled = enabledActor.getMethod(
                    "fireChannelReadViaSharedPeOperator", Class.class, Channel.class, String.class, Object.class
            );

            try {
                // 1. Direct non-head ctx.fireChannelRead from disabled plugin (direct, ChannelInboundHandlerAdapter.super,
                // and standalone PacketEvents ChannelOperatorModernImpl.fireChannelReadInContext) is blocked & released
                ByteBuf injected1 = Unpooled.buffer(4).writeInt(11);
                fireDisabled.invoke(null, intaveCtx, injected1);
                ch.runPendingTasks();
                assertEquals(0, injected1.refCnt());
                assertTrue(receivedInbound.isEmpty());

                ByteBuf injected2 = Unpooled.buffer(4).writeInt(12);
                fireAdapterDisabled.invoke(null, intaveCtx, injected2);
                ch.runPendingTasks();
                assertEquals(0, injected2.refCnt());
                assertTrue(receivedInbound.isEmpty());

                ByteBuf injected3 = Unpooled.buffer(4).writeInt(13);
                firePeDisabled.invoke(null, peOperatorClass, ch, "intave-decoder", injected3);
                ch.runPendingTasks();
                assertEquals(0, injected3.refCnt());
                assertTrue(receivedInbound.isEmpty());

                // 2. Enabled plugin injecting via the exact same paths is allowed
                ByteBuf enabledIn1 = Unpooled.buffer(4).writeInt(21);
                fireEnabled.invoke(null, intaveCtx, enabledIn1);
                ch.runPendingTasks();
                assertEquals(1, receivedInbound.size());
                assertSame(enabledIn1, receivedInbound.getFirst());
                receivedInbound.clear();

                ByteBuf enabledIn2 = Unpooled.buffer(4).writeInt(22);
                firePeEnabled.invoke(null, peOperatorClass, ch, "intave-decoder", enabledIn2);
                ch.runPendingTasks();
                assertEquals(1, receivedInbound.size());
                assertSame(enabledIn2, receivedInbound.getFirst());
                receivedInbound.clear();

                // 3. Normal inbound traffic (HeadContext + multi-output MessageToMessageDecoder + bypassed disabled handler)
                // passes cleanly even with a disabled plugin frame deeper on the call stack
                Runnable inboundPacket = () -> ch.writeInbound("inbound-bundle");
                disabledActor.getMethod("triggerServerActionOnStack", Runnable.class).invoke(null, inboundPacket);
                ch.runPendingTasks();
                assertEquals(2, receivedInbound.size());
                receivedInbound.clear();

                // 4. Behavioral proof of O(1) activeInboundCtx fast-path + cross-context block + throw recovery
                ByteBuf crossCtxInboundLeak = Unpooled.buffer(4).writeInt(31);
                ch.pipeline().addBefore("intave-decoder", "active_inbound_probe", new ChannelDuplexHandler() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                        if (msg instanceof ByteBuf buf) {
                            // Injecting into a DIFFERENT ctx (intaveCtx != activeInboundCtx) must still be blocked
                            fireDisabled.invoke(null, intaveCtx, crossCtxInboundLeak);
                            // Forwarding on OWN active ctx hits O(1) activeInboundCtx fast-path without StackWalker
                            fireDisabled.invoke(null, ctx, buf);
                            return;
                        }
                        super.channelRead(ctx, msg);
                    }
                });
                ByteBuf legitInbound = Unpooled.buffer(4).writeInt(30);
                ch.writeInbound(legitInbound);
                ch.runPendingTasks();
                assertEquals(0, crossCtxInboundLeak.refCnt());
                assertEquals(1, receivedInbound.size());
                assertSame(legitInbound, receivedInbound.getFirst());
                receivedInbound.clear();
                ch.pipeline().remove("active_inbound_probe");

                ch.pipeline().addBefore("intave-decoder", "throwing_inbound_probe", new ChannelDuplexHandler() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ReferenceCountUtil.safeRelease(msg);
                        throw new IllegalStateException("simulated decoder failure");
                    }
                });
                ChannelHandlerContext throwingInCtx = ch.pipeline().context("throwing_inbound_probe");
                try {
                    ch.writeInbound(Unpooled.buffer(4).writeInt(32));
                } catch (IllegalStateException ignored) {
                }
                ByteBuf postThrowInbound = Unpooled.buffer(4).writeInt(33);
                fireDisabled.invoke(null, throwingInCtx, postThrowInbound);
                ch.runPendingTasks();
                assertEquals(0, postThrowInbound.refCnt());
                assertTrue(receivedInbound.isEmpty());
                ch.pipeline().remove("throwing_inbound_probe");

                // 5. Disabled plugin ChannelHandler calling its own close()/disconnect()/super.close() directly
                // (outside Netty pipeline close propagation) must be BLOCKED
                ChannelPromise closePromise1 = intaveCtx.newPromise();
                disabledActor.getMethod("closeViaHandlerCloseMethod", ChannelHandlerContext.class, ChannelPromise.class)
                        .invoke(null, intaveCtx, closePromise1);
                ch.runPendingTasks();
                assertTrue(closePromise1.isSuccess());
                assertTrue(ch.isOpen(), "Direct ChannelHandler#close() from disabled plugin must be blocked");

                ChannelPromise disconnectPromise = intaveCtx.newPromise();
                disabledActor.getMethod("disconnectViaHandlerDisconnectMethod", ChannelHandlerContext.class, ChannelPromise.class)
                        .invoke(null, intaveCtx, disconnectPromise);
                ch.runPendingTasks();
                assertTrue(disconnectPromise.isSuccess());
                assertTrue(ch.isOpen(), "Direct ChannelHandler#disconnect() from disabled plugin must be blocked");

                ChannelPromise superClosePromise = intaveCtx.newPromise();
                disabledActor.getMethod("closeViaSuperCloseMethod", ChannelHandlerContext.class, ChannelPromise.class)
                        .invoke(null, intaveCtx, superClosePromise);
                ch.runPendingTasks();
                assertTrue(superClosePromise.isSuccess());
                assertTrue(ch.isOpen(), "Direct super.close() from disabled plugin must be blocked");

                // 6. Exception inside NMS Connection channel.writeAndFlush before entering TailContext must still clear
                // internalNmsWrite (even when Connection itself catches the RuntimeException)
                Channel throwingChannel = (Channel) java.lang.reflect.Proxy.newProxyInstance(
                        parentLoader,
                        new Class<?>[]{Channel.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("writeAndFlush")) {
                                throw new IllegalStateException("simulated proxy channel failure");
                            }
                            return null;
                        }
                );
                net.minecraft.network.Connection failingConn = new net.minecraft.network.Connection(throwingChannel, bukkitPlayer);
                failingConn.sendSwallowingChannelError(new net.minecraft.network.Connection.SimulatedPingPayload(-1));

                var leakedPacketAfterThrow = new net.minecraft.network.Connection.SimulatedPingPayload(-2);
                disabledActor.getMethod("directWriteNmsPacket", Channel.class, Object.class)
                        .invoke(null, ch, leakedPacketAfterThrow);
                ch.runPendingTasks();
                assertNull(ch.readOutbound(), "internalNmsWrite must not leak across a throwing NMS channel.writeAndFlush");

                // 7. Server-initiated ch.close() propagating through disabled handler still closes the channel
                ch.close();
                ch.runPendingTasks();
                assertFalse(ch.isOpen());
            } finally {
                ch.finish();
                playerRegistry.unregisterPlayer(bukkitPlayer);
                pluginRegistry.handlePluginDisable(disabledPlugin);
                pluginRegistry.handlePluginDisable(enabledPlugin);
                pluginRegistry.handlePluginDisable(sharedPe);
            }
        }
    }

    @Test
    void shadedPacketEventsEncoderSetHoldDrainsWhileDirectPluginSendsRemainBlocked() throws Exception {
        // 1. Verify relocated package matching (including hyphenated GrimAC 2.3.76 packetevents-impl / packetevents-api)
        var pePatch = patchManager.getPatches().stream()
                .filter(p -> p instanceof dev.diona.pluginhooker.patch.impl.PacketEventsPatch)
                .findFirst()
                .orElseThrow();
        assertTrue(pePatch.matchesClass("ac/grim/grimac/shaded/packetevents-impl/manager/protocol/ProtocolManagerImpl"));
        assertTrue(pePatch.matchesClass("ac/grim/grimac/shaded/packetevents-impl/impl/netty/manager/protocol/ProtocolManagerAbstract"));
        assertTrue(pePatch.matchesClass("ac/grim/grimac/shaded/packetevents-api/event/EventManager"));
        assertTrue(pePatch.matchesClass("ac/grim/grimac/shaded/packetevents-api/event/PacketReceiveEvent"));
        assertTrue(pePatch.matchesClass("ac/grim/grimac/shaded/packetevents-api/event/PacketSendEvent"));
        assertFalse(pePatch.matchesClass("com/example/other/manager/protocol/ProtocolManagerImpl"));
        assertTrue(dev.diona.pluginhooker.util.PluginCallerResolver.hasPacketEventsSubpackage(
                "ac.grim.grimac.shaded.packetevents-impl.injector.handlers.PacketEventsEncoder", ".injector."
        ));
        assertFalse(dev.diona.pluginhooker.util.PluginCallerResolver.hasPacketEventsSubpackage(
                "com.example.anticheat.manager.packetevents.CustomListener", ".manager."
        ));

        try (ChildFirstActorLoader grimLoader = new ChildFirstActorLoader(parentLoader, "testplugin.")) {
            Plugin disabledGrim = SandboxTestFixtures.createMockPlugin(grimLoader, "DisabledGrimAC");
            grimLoader.setPlugin(disabledGrim);
            pluginRegistry.registerPlugin(disabledGrim, HookMode.WHITELIST);

            Class<?> encoderClass = Class.forName(
                    "testplugin.packetevents_impl.injector.handlers.PacketEventsEncoder", true, grimLoader
            );
            Class<?> protocolManagerClass = Class.forName(
                    "testplugin.packetevents_impl.manager.protocol.ProtocolManagerImpl", true, grimLoader
            );
            Class<?> channelOperatorClass = Class.forName(
                    "testplugin.packetevents_impl.netty.channel.ChannelOperatorModernImpl", true, grimLoader
            );
            Class<?> grimActor = Class.forName("testplugin.MockNettyPluginActor", true, grimLoader);

            // Also define a literal hyphenated-package class (testplugin/packetevents-impl/injector/handlers/HyphenatedEncoder)
            // inside grimLoader whose class name does NOT start with "PacketEvents", verifying FLAG_PE_INJECTOR matches
            // hyphenated packetevents-impl packages by package path alone.
            byte[] hyphenatedEncoderBytes = buildHyphenatedPeEncoderBytes(
                    "testplugin/packetevents-impl/injector/handlers/HyphenatedEncoder"
            );
            Class<?> hyphenatedEncoderClass = grimLoader.defineChildClass(
                    "testplugin.packetevents-impl.injector.handlers.HyphenatedEncoder",
                    hyphenatedEncoderBytes
            );

            io.netty.channel.ChannelOutboundHandlerAdapter shadedEncoder =
                    (io.netty.channel.ChannelOutboundHandlerAdapter) encoderClass.getDeclaredConstructor().newInstance();
            io.netty.channel.ChannelOutboundHandlerAdapter hyphenatedEncoder =
                    (io.netty.channel.ChannelOutboundHandlerAdapter) hyphenatedEncoderClass.getDeclaredConstructor().newInstance();
            Object shadedProtocolManager = protocolManagerClass.getDeclaredConstructor().newInstance();

            UUID playerUuid = UUID.randomUUID();
            Player bukkitPlayer = SandboxTestFixtures.createStubPlayer(playerUuid, "GrimJoinTestPlayer");
            HookedPlayer hookedPlayer = playerRegistry.registerPlayer(bukkitPlayer);

            java.util.List<Object> downstreamWrites = new java.util.ArrayList<>();
            ChannelDuplexHandler captureDownstream = new ChannelDuplexHandler() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    downstreamWrites.add(msg);
                    super.write(ctx, msg, promise);
                }
            };

            EmbeddedChannel ch = new EmbeddedChannel(captureDownstream);
            ch.attr(PlayerChannelResolver.HOOKED_PLAYER_KEY).set(hookedPlayer);
            ch.pipeline().addLast("pe-encoder-grim", shadedEncoder);
            ch.pipeline().addLast("pe-encoder-hyphen", hyphenatedEncoder);

            ChannelHandlerContext grimPeCtx = ch.pipeline().context("pe-encoder-grim");
            ChannelHandlerContext hyphenCtx = ch.pipeline().context("pe-encoder-hyphen");
            assertNotNull(grimPeCtx);
            assertNotNull(hyphenCtx);

            try {
                // 2. PacketEventsEncoder#setHold(true) buffers JOIN_GAME, then external setHold(false) drains it via
                // this.write(ctx, msg, promise) -> ctx.write(msg, promise) with activeOutboundCtx == null -> MUST PASS
                encoderClass.getMethod("setHold", Channel.class, boolean.class).invoke(shadedEncoder, ch, true);
                ByteBuf joinGameBuf = Unpooled.buffer(8).writeLong(0x4A4F494EL);
                ChannelPromise joinPromise = ch.newPromise();
                ch.writeAndFlush(joinGameBuf, joinPromise);
                ch.runPendingTasks();
                assertTrue(downstreamWrites.isEmpty(), "Packet should remain queued while hold=true");
                assertFalse(joinPromise.isDone());

                encoderClass.getMethod("setHold", Channel.class, boolean.class).invoke(shadedEncoder, ch, false);
                ch.runPendingTasks();
                assertTrue(joinPromise.isSuccess(), "Queued JOIN_GAME promise must succeed on setHold(false)");
                assertEquals(1, downstreamWrites.size(), "Queued JOIN_GAME packet must reach downstream on setHold(false)");
                assertSame(joinGameBuf, downstreamWrites.getFirst());
                ReferenceCountUtil.safeRelease(ch.readOutbound());
                downstreamWrites.clear();

                // 3. Literal hyphenated testplugin/packetevents-impl/injector/handlers/HyphenatedEncoder draining outside
                // activeOutboundCtx also passes via FLAG_PE_INJECTOR
                ByteBuf hyphenBuf = Unpooled.buffer(4).writeInt(777);
                ChannelPromise hyphenPromise = hyphenCtx.newPromise();
                hyphenatedEncoderClass.getMethod("drainOne", ChannelHandlerContext.class, Object.class, ChannelPromise.class)
                        .invoke(hyphenatedEncoder, hyphenCtx, hyphenBuf, hyphenPromise);
                ch.runPendingTasks();
                assertTrue(hyphenPromise.isSuccess());
                assertEquals(1, downstreamWrites.size());
                assertSame(hyphenBuf, downstreamWrites.getFirst());
                ReferenceCountUtil.safeRelease(ch.readOutbound());
                downstreamWrites.clear();

                // 4. Same disabled plugin actively sending via shaded ProtocolManagerImpl, ChannelOperatorModernImpl,
                // or Sender.forward MUST STILL BE BLOCKED
                ByteBuf blockedPmBuf = Unpooled.buffer(4).writeInt(801);
                protocolManagerClass.getMethod("sendPacketSilently", Object.class, Object.class)
                        .invoke(shadedProtocolManager, ch, blockedPmBuf);
                ch.runPendingTasks();
                assertEquals(0, blockedPmBuf.refCnt(), "Relocated shaded ProtocolManagerImpl send must be blocked");
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                ByteBuf blockedOpBuf = Unpooled.buffer(4).writeInt(802);
                channelOperatorClass.getMethod("writeInContext", Object.class, String.class, Object.class)
                        .invoke(null, ch, "pe-encoder-grim", blockedOpBuf);
                ch.runPendingTasks();
                assertEquals(0, blockedOpBuf.refCnt(), "Relocated shaded ChannelOperatorModernImpl writeInContext must be blocked");
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                ByteBuf blockedSenderBuf = Unpooled.buffer(4).writeInt(803);
                ChannelPromise senderPromise = grimPeCtx.newPromise();
                grimActor.getMethod("forwardToContext", ChannelHandlerContext.class, ByteBuf.class, ChannelPromise.class)
                        .invoke(null, grimPeCtx, blockedSenderBuf, senderPromise);
                ch.runPendingTasks();
                assertTrue(senderPromise.isSuccess());
                assertEquals(0, blockedSenderBuf.refCnt(), "Disabled plugin Sender.forward on PE ctx must be blocked");
                assertTrue(downstreamWrites.isEmpty());
                assertNull(ch.readOutbound());

                // 5. Disabled plugin's PacketEventsEncoder#exceptionCaught calling ctx.close() must STILL BE BLOCKED
                // (resolveDirectChannelCloseCaller must NOT stop at FLAG_PE_INJECTOR)
                encoderClass.getMethod("triggerExceptionClose", ChannelHandlerContext.class)
                        .invoke(shadedEncoder, grimPeCtx);
                ch.runPendingTasks();
                assertTrue(ch.isOpen(), "Disabled plugin's shaded PacketEventsEncoder must not close channel");
            } finally {
                ch.finish();
                playerRegistry.unregisterPlayer(bukkitPlayer);
                pluginRegistry.handlePluginDisable(disabledGrim);
            }
        }
    }

    private static byte[] buildHyphenatedPeEncoderBytes(String internalName) {
        var selfDesc = java.lang.constant.ClassDesc.ofInternalName(internalName);
        var superDesc = java.lang.constant.ClassDesc.of("io.netty.channel.ChannelOutboundHandlerAdapter");
        var ctxDesc = java.lang.constant.ClassDesc.of("io.netty.channel.ChannelHandlerContext");
        var promiseDesc = java.lang.constant.ClassDesc.of("io.netty.channel.ChannelPromise");
        var futureDesc = java.lang.constant.ClassDesc.of("io.netty.channel.ChannelFuture");
        return java.lang.classfile.ClassFile.of().build(selfDesc, clb -> {
            clb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL);
            clb.withSuperclass(superDesc);
            clb.withMethodBody(
                    java.lang.constant.ConstantDescs.INIT_NAME,
                    java.lang.constant.ConstantDescs.MTD_void,
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    cb -> {
                        cb.aload(0);
                        cb.invokespecial(superDesc, java.lang.constant.ConstantDescs.INIT_NAME, java.lang.constant.ConstantDescs.MTD_void);
                        cb.return_();
                    }
            );
            clb.withMethodBody(
                    "drainOne",
                    java.lang.constant.MethodTypeDesc.of(
                            java.lang.constant.ConstantDescs.CD_void, ctxDesc, java.lang.constant.ConstantDescs.CD_Object, promiseDesc
                    ),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    cb -> {
                        cb.aload(1);
                        cb.aload(2);
                        cb.aload(3);
                        cb.invokeinterface(
                                ctxDesc,
                                "write",
                                java.lang.constant.MethodTypeDesc.of(futureDesc, java.lang.constant.ConstantDescs.CD_Object, promiseDesc)
                        );
                        cb.pop();
                        cb.aload(1);
                        cb.invokeinterface(ctxDesc, "flush", java.lang.constant.MethodTypeDesc.of(ctxDesc));
                        cb.pop();
                        cb.return_();
                    }
            );
        });
    }
}
