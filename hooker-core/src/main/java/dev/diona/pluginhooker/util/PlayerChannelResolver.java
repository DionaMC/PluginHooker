package dev.diona.pluginhooker.util;

import dev.diona.pluginhooker.api.player.HookedPlayer;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import org.bukkit.entity.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;

/**
 * Version-independent resolver for extracting a player's Netty {@link Channel} across Spigot 1.8.8 ~ 26.3.
 * Uses bounded BFS over NMS fields to locate {@link Channel} and compiles the access path into a {@link MethodHandle} chain.
 */
public final class PlayerChannelResolver {

    public static final AttributeKey<HookedPlayer> HOOKED_PLAYER_KEY =
            AttributeKey.valueOf("pluginhooker_hooked_player");

    private static final ClassValue<Boolean> REAL_CHANNEL_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> channelClass) {
            String className = channelClass.getName();
            return className.startsWith("io.netty.") && !className.startsWith("io.netty.channel.embedded.");
        }
    };

    private static final ClassValue<Boolean> TEMPORARY_PLAYER_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> playerClass) {
            return playerClass.getName().startsWith("com.comphenix.protocol.injector.");
        }
    };

    private static final ClassValue<MethodHandle> CHANNEL_PROXY_UNWRAPPER = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> channelClass) {
            if (!channelClass.getSimpleName().equals("NettyChannelProxy")) {
                return null;
            }
            for (Class<?> c = channelClass; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Field delegateField = c.getDeclaredField("delegate");
                    if (!Channel.class.isAssignableFrom(delegateField.getType())) {
                        continue;
                    }
                    delegateField.setAccessible(true);
                    return MethodHandles.lookup()
                            .unreflectGetter(delegateField)
                            .asType(MethodType.methodType(Channel.class, Object.class));
                } catch (NoSuchFieldException ignored) {
                } catch (ReflectiveOperationException e) {
                    HookLog.warn(
                            PlayerChannelResolver.class,
                            "Failed to build NettyChannelProxy unwrapper for " + channelClass.getName(),
                            e
                    );
                    return null;
                }
            }
            HookLog.warn(
                    PlayerChannelResolver.class,
                    "Unable to locate Channel delegate field on " + channelClass.getName()
            );
            return null;
        }
    };

    private static final MethodHandle NULL_CHANNEL_EXTRACTOR = MethodHandles.dropArguments(
            MethodHandles.constant(Channel.class, null),
            0,
            Player.class
    );

    private static final ClassValue<MethodHandle> CHANNEL_EXTRACTOR_CACHE = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> playerClass) {
            try {
                return buildCompositeExtractor(playerClass);
            } catch (Exception e) {
                HookLog.severe(
                        PlayerChannelResolver.class,
                        "Failed to build Netty channel extractor for " + playerClass.getName()
                                + "; Netty sandbox channel binding will be disabled for this player class",
                        e
                );
                return NULL_CHANNEL_EXTRACTOR;
            }
        }
    };

    private PlayerChannelResolver() {
    }

    /**
     * Returns true if the given player is null or a ProtocolLib temporary player proxy.
     */
    public static boolean isInvalidOrTemporaryPlayer(Player player) {
        return player == null || TEMPORARY_PLAYER_CACHE.get(player.getClass());
    }

    /**
     * Returns true if the given channel is a real Netty network channel
     * (not null and not a plugin dummy/embedded channel such as {@code EmptyChannel}).
     * Automatically unwraps ProtocolLib {@code NettyChannelProxy} instances.
     */
    public static boolean isRealNetworkChannel(Channel channel) {
        Channel unwrapped = unwrapChannelProxy(channel);
        return unwrapped != null && REAL_CHANNEL_CACHE.get(unwrapped.getClass());
    }

    /**
     * Binds a {@link HookedPlayer} directly onto the player's Netty {@link Channel} attributes for O(1) lookup.
     */
    public static void bindPlayerToChannel(Channel channel, HookedPlayer hookedPlayer) {
        Channel target = unwrapChannelProxy(channel);
        if (target != null && REAL_CHANNEL_CACHE.get(target.getClass())) {
            target.attr(HOOKED_PLAYER_KEY).set(hookedPlayer);
        }
    }

    /**
     * Unbinds any {@link HookedPlayer} on {@code channel} whose {@link HookedPlayer#getBukkitPlayer()}
     * matches {@code bukkitPlayer}.
     */
    public static void unbindChannelForPlayer(Channel channel, Player bukkitPlayer) {
        Channel target = unwrapChannelProxy(channel);
        if (target == null || bukkitPlayer == null) {
            return;
        }
        HookedPlayer bound = target.attr(HOOKED_PLAYER_KEY).get();
        if (bound != null && bound.getBukkitPlayer() == bukkitPlayer) {
            target.attr(HOOKED_PLAYER_KEY).compareAndSet(bound, null);
        }
    }

    /**
     * Retrieves the {@link HookedPlayer} bound to the given Netty {@link Channel} in O(1) time
     * (automatically unwrapping ProtocolLib {@code NettyChannelProxy} instances).
     */
    public static HookedPlayer getHookedPlayer(Channel channel) {
        Channel target = unwrapChannelProxy(channel);
        return target != null ? target.attr(HOOKED_PLAYER_KEY).get() : null;
    }

    /**
     * Extracts the Netty {@link Channel} for the given Bukkit {@link Player} via a lock-free
     * {@link ClassValue}-cached composite {@link MethodHandle}.
     */
    public static Channel getChannel(Player player) {
        if (isInvalidOrTemporaryPlayer(player)) {
            return null;
        }
        try {
            return (Channel) CHANNEL_EXTRACTOR_CACHE.get(player.getClass()).invokeExact(player);
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PlayerChannelResolver.class,
                    "getChannel:" + player.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to invoke Netty channel extractor for " + player.getClass().getName(),
                    t
            );
            return null;
        }
    }

    /**
     * Unwraps ProtocolLib's {@code NettyChannelProxy} (if present) so we always inspect the underlying
     * Netty {@link Channel} instance.
     */
    private static Channel unwrapChannelProxy(Channel channel) {
        if (channel == null) {
            return null;
        }
        MethodHandle getter = CHANNEL_PROXY_UNWRAPPER.get(channel.getClass());
        if (getter == null) {
            return channel;
        }
        try {
            Channel unwrapped = (Channel) getter.invokeExact((Object) channel);
            return unwrapped != null ? unwrapped : channel;
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PlayerChannelResolver.class,
                    "unwrapProxy:" + channel.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to unwrap NettyChannelProxy " + channel.getClass().getName(),
                    t
            );
            return channel;
        }
    }

    static MethodHandle buildCompositeExtractor(Class<?> craftPlayerClass) throws Exception {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        Method getHandle = craftPlayerClass.getMethod("getHandle");
        getHandle.setAccessible(true);

        Class<?> entityPlayerClass = getHandle.getReturnType();
        List<Field> fieldPath = findChannelFieldPath(entityPlayerClass, 4);
        if (fieldPath == null) {
            throw new IllegalStateException("Unable to locate io.netty.channel.Channel path from " + entityPlayerClass.getName());
        }

        List<MethodHandle> steps = new ArrayList<>(1 + fieldPath.size());
        steps.add(lookup.unreflect(getHandle));
        for (Field field : fieldPath) {
            field.setAccessible(true);
            steps.add(lookup.unreflectGetter(field));
        }

        MethodHandle nonNullTest = lookup.findStatic(
                Objects.class,
                "nonNull",
                MethodType.methodType(boolean.class, Object.class)
        );
        MethodHandle tail = lookup.findStatic(
                PlayerChannelResolver.class,
                "unwrapChannelProxy",
                MethodType.methodType(Channel.class, Channel.class)
        );

        // Fold right-to-left into a single null-safe MethodHandle chain.
        // Adapt tail to stepOut before guardWithTest because a downstream field may be declared on a
        // superclass of stepOut (e.g. MC 1.20.2+ ServerCommonPacketListenerImpl.connection accessed via ServerGamePacketListenerImpl).
        for (int i = steps.size() - 1; i >= 0; i--) {
            MethodHandle step = steps.get(i);
            Class<?> stepOut = step.type().returnType();
            MethodHandle test = nonNullTest.asType(MethodType.methodType(boolean.class, stepOut));
            MethodHandle nullBranch = MethodHandles.dropArguments(
                    MethodHandles.constant(Channel.class, null),
                    0,
                    stepOut
            );
            MethodHandle adaptedTail = tail.asType(MethodType.methodType(Channel.class, stepOut));
            MethodHandle safeTail = MethodHandles.guardWithTest(test, adaptedTail, nullBranch);
            tail = MethodHandles.filterReturnValue(step, safeTail);
        }

        return tail.asType(MethodType.methodType(Channel.class, Player.class));
    }

    private static List<Field> findChannelFieldPath(Class<?> rootClass, int maxDepth) {
        record SearchNode(Class<?> clazz, List<Field> path) {
        }

        Queue<SearchNode> queue = new ArrayDeque<>();
        Set<Class<?>> visited = new HashSet<>();
        queue.add(new SearchNode(rootClass, List.of()));
        visited.add(rootClass);

        while (!queue.isEmpty()) {
            SearchNode current = queue.poll();
            if (current.path().size() >= maxDepth) {
                continue;
            }

            for (Class<?> c = current.clazz(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> fieldType = field.getType();
                    if (Channel.class.isAssignableFrom(fieldType)) {
                        List<Field> foundPath = new ArrayList<>(current.path());
                        foundPath.add(field);
                        return foundPath;
                    }
                    String typeName = fieldType.getName();
                    if ((typeName.startsWith("net.minecraft.") || typeName.contains(".server."))
                            && visited.add(fieldType)) {
                        List<Field> nextPath = new ArrayList<>(current.path());
                        nextPath.add(field);
                        queue.add(new SearchNode(fieldType, nextPath));
                    }
                }
            }
        }
        return null;
    }
}
