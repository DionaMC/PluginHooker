package net.minecraft.server.test;

import io.netty.channel.Channel;

/**
 * Simulates the MC 1.20.2+ / Paper 26.3 NMS class hierarchy where {@code ServerPlayer.connection}
 * holds a subclass ({@code ServerGamePacketListenerImpl}) whose {@code Connection} field is declared
 * on its superclass ({@code ServerCommonPacketListenerImpl}).
 */
public final class ModernServerHierarchy {

    private ModernServerHierarchy() {
    }

    public static class SimulatedConnection {
        public Channel channel;

        public SimulatedConnection(Channel channel) {
            this.channel = channel;
        }
    }

    public abstract static class SuperPacketListener {
        public SimulatedConnection connection;

        protected SuperPacketListener(SimulatedConnection connection) {
            this.connection = connection;
        }
    }

    public static final class SubPacketListener extends SuperPacketListener {
        public SubPacketListener(SimulatedConnection connection) {
            super(connection);
        }
    }

    public static final class SimulatedServerPlayer {
        public SubPacketListener connection;

        public SimulatedServerPlayer(SubPacketListener connection) {
            this.connection = connection;
        }
    }

    public static final class SimulatedChannelLessEntity {
        public String label = "no-channel";
    }
}
