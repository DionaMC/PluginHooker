package dev.diona.pluginhooker.util;

import dev.diona.pluginhooker.api.player.HookedPlayer;
import dev.diona.pluginhooker.config.HookConfig;
import dev.diona.pluginhooker.service.PlayerRegistryImpl;
import dev.diona.pluginhooker.service.PluginRegistryImpl;
import dev.diona.pluginhooker.support.SandboxTestFixtures;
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

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
