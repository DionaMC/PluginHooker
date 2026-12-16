package dev.diona.pluginhooker.util;

import dev.diona.pluginhooker.api.player.HookedPlayer;
import dev.diona.pluginhooker.config.HookConfig;
import dev.diona.pluginhooker.service.PlayerRegistryImpl;
import dev.diona.pluginhooker.service.PluginRegistryImpl;
import dev.diona.pluginhooker.support.SandboxTestFixtures;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import net.minecraft.server.test.ModernServerHierarchy.SimulatedChannelLessEntity;
import net.minecraft.server.test.ModernServerHierarchy.SimulatedConnection;
import net.minecraft.server.test.ModernServerHierarchy.SimulatedServerPlayer;
import net.minecraft.server.test.ModernServerHierarchy.SubPacketListener;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerChannelResolverTest {

    @Test
    void resolvesChannelAcrossSuperclassDeclaredFieldAndHandlesAllNullHops() throws Exception {
        NioSocketChannel realChannel = new NioSocketChannel();
        try {
            SimulatedConnection connection = new SimulatedConnection(realChannel);
            SubPacketListener packetListener = new SubPacketListener(connection);
            SimulatedServerPlayer serverPlayer = new SimulatedServerPlayer(packetListener);

            Player player = SandboxTestFixtures.createStubPlayerWithHandle(
                    UUID.randomUUID(),
                    "Paper26Player",
                    SimulatedServerPlayer.class,
                    serverPlayer
            );

            // Happy path: ServerPlayer.connection (SubPacketListener) -> SuperPacketListener.connection -> Connection.channel
            assertSame(realChannel, PlayerChannelResolver.getChannel(player));

            // End-to-end binding via PlayerRegistryImpl must bind HookedPlayer onto the real Netty Channel
            HookConfig config = new HookConfig();
            PluginRegistryImpl pluginRegistry = new PluginRegistryImpl(config);
            PlayerRegistryImpl playerRegistry = new PlayerRegistryImpl(pluginRegistry, config);
            HookedPlayer hookedPlayer = playerRegistry.registerPlayer(player);
            assertNotNull(hookedPlayer);
            assertSame(hookedPlayer, PlayerChannelResolver.getHookedPlayer(realChannel));
            playerRegistry.unregisterPlayer(player);
            assertNull(PlayerChannelResolver.getHookedPlayer(realChannel));

            // Hop 4 null: Connection.channel == null
            connection.channel = null;
            assertNull(PlayerChannelResolver.getChannel(player));
            connection.channel = realChannel;
            assertSame(realChannel, PlayerChannelResolver.getChannel(player));

            // Hop 3 null: SuperPacketListener.connection == null
            packetListener.connection = null;
            assertNull(PlayerChannelResolver.getChannel(player));
            packetListener.connection = connection;
            assertSame(realChannel, PlayerChannelResolver.getChannel(player));

            // Hop 2 null: ServerPlayer.connection == null
            serverPlayer.connection = null;
            assertNull(PlayerChannelResolver.getChannel(player));
            serverPlayer.connection = packetListener;
            assertSame(realChannel, PlayerChannelResolver.getChannel(player));

            // Hop 1 null: CraftPlayer#getHandle() == null
            Player nullHandlePlayer = SandboxTestFixtures.createStubPlayerWithHandle(
                    UUID.randomUUID(),
                    "NullHandlePlayer",
                    SimulatedServerPlayer.class,
                    null
            );
            assertNull(PlayerChannelResolver.getChannel(nullHandlePlayer));
        } finally {
            realChannel.unsafe().closeForcibly();
        }
    }

    @Test
    void unwrapsNettyChannelProxyAcrossSuperclassDeclaredFieldChain() throws Exception {
        NioSocketChannel realChannel = new NioSocketChannel();
        EmbeddedChannel dummyChannel = new EmbeddedChannel(new ChannelDuplexHandler());
        try {
            Channel realProxy = SandboxTestFixtures.createSimulatedNettyChannelProxy(realChannel);
            SimulatedConnection connection = new SimulatedConnection(realProxy);
            SubPacketListener packetListener = new SubPacketListener(connection);
            SimulatedServerPlayer serverPlayer = new SimulatedServerPlayer(packetListener);

            Player player = SandboxTestFixtures.createStubPlayerWithHandle(
                    UUID.randomUUID(),
                    "ProxiedPaperPlayer",
                    SimulatedServerPlayer.class,
                    serverPlayer
            );

            assertSame(realChannel, PlayerChannelResolver.getChannel(player));

            HookConfig config = new HookConfig();
            PluginRegistryImpl pluginRegistry = new PluginRegistryImpl(config);
            PlayerRegistryImpl playerRegistry = new PlayerRegistryImpl(pluginRegistry, config);
            HookedPlayer hookedPlayer = playerRegistry.registerPlayer(player);
            assertNotNull(hookedPlayer);
            assertSame(hookedPlayer, PlayerChannelResolver.getHookedPlayer(realChannel));
            assertSame(hookedPlayer, PlayerChannelResolver.getHookedPlayer(realProxy));
            playerRegistry.unregisterPlayer(player);
            assertNull(PlayerChannelResolver.getHookedPlayer(realChannel));

            // Proxy wrapping an EmbeddedChannel still unwraps and is recognized as non-real
            Channel dummyProxy = SandboxTestFixtures.createSimulatedNettyChannelProxy(dummyChannel);
            connection.channel = dummyProxy;
            assertSame(dummyChannel, PlayerChannelResolver.getChannel(player));
            assertNull(playerRegistry.registerPlayer(player));
        } finally {
            realChannel.unsafe().closeForcibly();
            dummyChannel.finish();
        }
    }

    @Test
    void logsErrorWithPlayerClassAndCauseWhenExtractorBuildFails() throws Exception {
        Logger logger = Logger.getLogger(PlayerChannelResolver.class.getName());
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(capture);
        try {
            Player noHandlePlayer = SandboxTestFixtures.createStubPlayerWithoutGetHandle(
                    UUID.randomUUID(), "BrokenNoHandle"
            );
            assertNull(PlayerChannelResolver.getChannel(noHandlePlayer));
            assertTrue(
                    records.stream().anyMatch(r ->
                            r.getLevel().intValue() >= Level.WARNING.intValue()
                                    && r.getMessage() != null
                                    && r.getMessage().contains(noHandlePlayer.getClass().getName())
                                    && r.getThrown() instanceof NoSuchMethodException
                    ),
                    "Expected logged warning/severe with player class name and NoSuchMethodException"
            );

            records.clear();
            Player noChannelPathPlayer = SandboxTestFixtures.createStubPlayerWithHandle(
                    UUID.randomUUID(),
                    "BrokenNoPath",
                    SimulatedChannelLessEntity.class,
                    new SimulatedChannelLessEntity()
            );
            assertNull(PlayerChannelResolver.getChannel(noChannelPathPlayer));
            assertTrue(
                    records.stream().anyMatch(r ->
                            r.getLevel().intValue() >= Level.WARNING.intValue()
                                    && r.getMessage() != null
                                    && r.getMessage().contains(noChannelPathPlayer.getClass().getName())
                                    && r.getThrown() instanceof IllegalStateException
                    ),
                    "Expected logged warning/severe with player class name and IllegalStateException"
            );
        } finally {
            logger.removeHandler(capture);
        }
    }

    public interface SuperFormattedReason {
        String getString();
    }

    public interface SubComponentReason extends SuperFormattedReason {
    }

    public record DisconnectionDetails(SubComponentReason reason) {
    }

    @Test
    void kickReasonSerializerHandlesSuperinterfaceDeclaredGetString() {
        DisconnectionDetails details = new DisconnectionDetails(() -> "Timed out");
        assertEquals("Timed out", KickReasonSerializer.serialize(details));
        assertInstanceOf(SubComponentReason.class, details.reason());
    }

    public abstract static class AbstractChannelProxyBase {
        protected final Channel delegate;

        protected AbstractChannelProxyBase(Channel delegate) {
            this.delegate = delegate;
        }
    }

    @Test
    void unwrapsNettyChannelProxyWithSuperclassDelegateAndWarnsWhenMissing() throws Exception {
        NioSocketChannel realChannel = new NioSocketChannel();
        Logger logger = Logger.getLogger(PlayerChannelResolver.class.getName());
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(capture);
        try {
            // 1. NettyChannelProxy subclass inheriting delegate from AbstractChannelProxyBase
            ClassDesc subProxyDesc = ClassDesc.of("dev.diona.pluginhooker.util.NettyChannelProxy");
            ClassDesc superBaseDesc = ClassDesc.of(AbstractChannelProxyBase.class.getName());
            ClassDesc channelDesc = ClassDesc.of(Channel.class.getName());
            byte[] subProxyBytes = ClassFile.of().build(subProxyDesc, clb -> {
                clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
                clb.withSuperclass(superBaseDesc);
                clb.withInterfaceSymbols(channelDesc);
                clb.withMethodBody(
                        ConstantDescs.INIT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_void, channelDesc),
                        ClassFile.ACC_PUBLIC,
                        cb -> {
                            cb.aload(0);
                            cb.aload(1);
                            cb.invokespecial(superBaseDesc, ConstantDescs.INIT_NAME,
                                    MethodTypeDesc.of(ConstantDescs.CD_void, channelDesc));
                            cb.return_();
                        }
                );
            });
            Class<?> subProxyClass = MethodHandles.lookup().defineClass(subProxyBytes);
            Channel inheritedProxy = (Channel) subProxyClass.getConstructor(Channel.class).newInstance(realChannel);

            SimulatedConnection connection = new SimulatedConnection(inheritedProxy);
            Player player = SandboxTestFixtures.createStubPlayerWithHandle(
                    UUID.randomUUID(),
                    "InheritedProxyPlayer",
                    SimulatedServerPlayer.class,
                    new SimulatedServerPlayer(new SubPacketListener(connection))
            );
            assertSame(realChannel, PlayerChannelResolver.getChannel(player));

            // 2. NettyChannelProxy missing delegate logs a WARNING instead of failing silently
            ClassDesc brokenProxyDesc = ClassDesc.of("dev.diona.pluginhooker.util.broken.NettyChannelProxy");
            byte[] brokenProxyBytes = ClassFile.of().build(brokenProxyDesc, clb -> {
                clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
                clb.withInterfaceSymbols(channelDesc);
                clb.withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, cb -> {
                    cb.aload(0);
                    cb.invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void);
                    cb.return_();
                });
            });
            Class<?> brokenProxyClass = new SandboxTestFixtures.InMemoryNoResourceLoader(getClass().getClassLoader())
                    .defineInMemoryClass("dev.diona.pluginhooker.util.broken.NettyChannelProxy", brokenProxyBytes);
            Channel brokenProxy = (Channel) brokenProxyClass.getConstructor().newInstance();
            assertFalse(PlayerChannelResolver.isRealNetworkChannel(brokenProxy));
            assertTrue(
                    records.stream().anyMatch(r ->
                            r.getLevel().intValue() >= Level.WARNING.intValue()
                                    && r.getMessage() != null
                                    && r.getMessage().contains(brokenProxyClass.getName())
                    ),
                    "Expected warning log when NettyChannelProxy has no delegate field"
            );
        } finally {
            logger.removeHandler(capture);
            realChannel.unsafe().closeForcibly();
        }
    }

    public abstract static class BaseEventManager {
        @SuppressWarnings("unused")
        private final Object[] listeners;

        protected BaseEventManager(Object[] listeners) {
            this.listeners = listeners;
        }
    }

    public static final class SubEventManager extends BaseEventManager {
        public SubEventManager(Object[] listeners) {
            super(listeners);
        }
    }

    public abstract static class BaseShadedListener {
        final AtomicInteger calls = new AtomicInteger();

        void onPacketSend(PacketSendEvent event) {
            calls.incrementAndGet();
            event.setCancelled(true);
        }
    }

    public static final class SubShadedListener extends BaseShadedListener {
    }

    public static class PacketSendEvent {
        private Object byteBuf;
        private boolean cancelled;

        public PacketSendEvent(Object byteBuf) {
            this.byteBuf = byteBuf;
        }

        public Object getByteBuf() {
            return byteBuf;
        }

        public void setByteBuf(Object byteBuf) {
            this.byteBuf = byteBuf;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public void setCancelled(boolean cancelled) {
            this.cancelled = cancelled;
        }

        public void call(SubShadedListener listener) {
            listener.onPacketSend(this);
        }
    }

    public static final class SubPacketSendEvent extends PacketSendEvent {
        public SubPacketSendEvent(Object byteBuf) {
            super(byteBuf);
        }

        @Override
        public void call(SubShadedListener listener) {
            super.call(listener);
        }
    }

    @Test
    void packetEventsReflectorHandlesInheritedListenersFieldAndOverriddenCallMethod() {
        Object[] expectedListeners = new Object[]{"L1", "L2"};
        assertArrayEquals(expectedListeners, PacketEventsReflector.extractListenersArray(new SubEventManager(expectedListeners)));

        ByteBuf buf = Unpooled.buffer(4).writeInt(1234);
        try {
            SubPacketSendEvent event = new SubPacketSendEvent(buf);
            SubShadedListener listener = new SubShadedListener();
            PacketEventsReflector.invokeReadOnlyListener(listener, event, true);
            assertEquals(1, listener.calls.get(), "Read-only invoker must locate inherited onPacketSend even when call() is overridden");
            assertFalse(event.isCancelled(), "Read-only execution must restore cancelled state");
            assertSame(buf, event.getByteBuf(), "Read-only execution must restore original ByteBuf");
        } finally {
            buf.release();
        }
    }

    public static final class FailingRestorePacketSendEvent extends PacketSendEvent {
        public FailingRestorePacketSendEvent(Object byteBuf) {
            super(byteBuf);
        }

        @Override
        public void setByteBuf(Object byteBuf) {
            throw new IllegalStateException("simulated setByteBuf failure");
        }
    }

    @Test
    void logsDeduplicatedWarningsForUnexpectedResolverAndReflectorFailures() {
        HookLog.clearDeduplicationForTesting();
        Logger nmsLogger = Logger.getLogger(NmsConnectionResolver.class.getName());
        Logger peLogger = Logger.getLogger(PacketEventsReflector.class.getName());
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        nmsLogger.addHandler(capture);
        peLogger.addHandler(capture);
        ByteBuf buf = Unpooled.buffer(4).writeInt(42);
        try {
            // 1. net.minecraft.* class with neither channel nor player accessor logs WARNING
            assertNull(NmsConnectionResolver.extractPlayer(new SimulatedChannelLessEntity()));
            assertTrue(records.stream().anyMatch(r ->
                    r.getLevel() == Level.WARNING
                            && r.getMessage() != null
                            && r.getMessage().contains(SimulatedChannelLessEntity.class.getName())
            ));

            // 2. PacketEventsReflector outer restore failure logs WARNING once (deduplicated across calls)
            FailingRestorePacketSendEvent failingEvent = new FailingRestorePacketSendEvent(buf);
            SubShadedListener listener = new SubShadedListener();
            PacketEventsReflector.invokeReadOnlyListener(listener, failingEvent, true);
            PacketEventsReflector.invokeReadOnlyListener(listener, failingEvent, true);
            long restoreErrors = records.stream().filter(r ->
                    r.getLevel() == Level.WARNING
                            && r.getMessage() != null
                            && r.getMessage().contains(FailingRestorePacketSendEvent.class.getName())
                            && r.getThrown() instanceof IllegalStateException
            ).count();
            assertEquals(1, restoreErrors, "Outer read-only restore failure must be logged once per key");
        } finally {
            nmsLogger.removeHandler(capture);
            peLogger.removeHandler(capture);
            buf.release();
        }
    }
}
