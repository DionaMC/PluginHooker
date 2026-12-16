package dev.diona.pluginhooker.util;

import com.github.retrooper.packetevents.event.ProtocolPacketEvent;
import com.github.retrooper.packetevents.protocol.player.User;
import dev.diona.pluginhooker.api.player.HookedPlayer;
import dev.diona.pluginhooker.service.PlayerRegistryImpl;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.util.ReferenceCountUtil;
import org.bukkit.entity.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;

/**
 * Lock-free {@link ClassValue} and {@link MethodHandle} reflection helper for standalone and shaded PacketEvents.
 */
public final class PacketEventsReflector {

    private record ShadedEventAccessors(
            MethodHandle getPlayer,
            MethodHandle getChannel,
            MethodHandle getUser,
            MethodHandle getByteBuf,
            MethodHandle setByteBuf,
            MethodHandle isCancelled,
            MethodHandle setCancelled,
            MethodHandle needsReEncode,
            MethodHandle markForReEncode,
            MethodHandle getLastUsedWrapper,
            MethodHandle setLastUsedWrapper,
            MethodHandle hasPostTasks,
            MethodHandle getPostTasks,
            MethodHandle hasTasksAfterSend,
            MethodHandle getTasksAfterSend,
            MethodHandle invokeListener
    ) {
    }

    private static final ClassValue<MethodHandle> UNWRAP_LISTENER_HANDLE = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> listenerClass) {
            try {
                Field f = listenerClass.getDeclaredField("this$0");
                f.setAccessible(true);
                return MethodHandles.lookup()
                        .unreflectGetter(f)
                        .asType(MethodType.methodType(Object.class, Object.class));
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
    };

    private static final ClassValue<MethodHandle> EVENT_MANAGER_LISTENERS_GETTER = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> emClass) {
            for (Class<?> c = emClass; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField("listeners");
                    if (Object[].class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        return MethodHandles.lookup()
                                .unreflectGetter(f)
                                .asType(MethodType.methodType(Object[].class, Object.class));
                    }
                } catch (NoSuchFieldException ignored) {
                } catch (ReflectiveOperationException e) {
                    HookLog.warn(
                            PacketEventsReflector.class,
                            "Failed to access PacketEvents EventManager.listeners on " + emClass.getName(),
                            e
                    );
                    return null;
                }
            }
            return null;
        }
    };

    private static final ClassValue<ShadedEventAccessors> SHADED_EVENT_ACCESSORS = new ClassValue<>() {
        @Override
        protected ShadedEventAccessors computeValue(Class<?> eventClass) {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodHandle getPlayer = findNoArgGetter(lookup, eventClass, "getPlayer");
            MethodHandle getChannel = findNoArgGetter(lookup, eventClass, "getChannel");
            MethodHandle getUser = findNoArgGetter(lookup, eventClass, "getUser");
            if (getPlayer == null && getChannel == null && getUser == null
                    && resolveCanonicalPacketEventClass(eventClass) != null) {
                HookLog.warn(
                        PacketEventsReflector.class,
                        "Unable to resolve player/channel/user accessors for PacketEvents class " + eventClass.getName()
                );
            }
            return new ShadedEventAccessors(
                    getPlayer,
                    getChannel,
                    getUser,
                    findNoArgGetter(lookup, eventClass, "getByteBuf"),
                    findOneArgSetter(lookup, eventClass, "setByteBuf"),
                    findBooleanGetter(lookup, eventClass, "isCancelled"),
                    findBooleanSetter(lookup, eventClass, "setCancelled"),
                    findBooleanGetter(lookup, eventClass, "needsReEncode"),
                    findBooleanSetter(lookup, eventClass, "markForReEncode"),
                    findNoArgGetter(lookup, eventClass, "getLastUsedWrapper"),
                    findOneArgSetter(lookup, eventClass, "setLastUsedWrapper"),
                    findBooleanGetter(lookup, eventClass, "hasPostTasks"),
                    findListGetter(lookup, eventClass, "getPostTasks"),
                    findBooleanGetter(lookup, eventClass, "hasTasksAfterSend"),
                    findListGetter(lookup, eventClass, "getTasksAfterSend"),
                    findListenerInvoker(lookup, eventClass)
            );
        }
    };

    private static final ClassValue<MethodHandle> SHADED_USER_UUID_GETTER = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> userClass) {
            return findNoArgGetter(MethodHandles.lookup(), userClass, "getUUID");
        }
    };

    private PacketEventsReflector() {
    }

    /**
     * Unwraps {@code PacketListener$1.this$0} when a plugin registers via {@code PacketListener#asAbstract}.
     */
    public static Object unwrapListener(Object listener) {
        MethodHandle unwrap = UNWRAP_LISTENER_HANDLE.get(listener.getClass());
        if (unwrap == null) {
            return null;
        }
        try {
            return unwrap.invokeExact(listener);
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "unwrapListener:" + listener.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to unwrap PacketEvents listener " + listener.getClass().getName(),
                    t
            );
            return null;
        }
    }

    /**
     * Extracts the snapshot {@code listeners} array from a standalone or shaded PacketEvents {@code EventManager}.
     */
    public static Object[] extractListenersArray(Object eventManager) {
        MethodHandle getter = EVENT_MANAGER_LISTENERS_GETTER.get(eventManager.getClass());
        if (getter == null) {
            return null;
        }
        try {
            return (Object[]) getter.invokeExact(eventManager);
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "extractListeners:" + eventManager.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to extract PacketEvents listeners array from " + eventManager.getClass().getName(),
                    t
            );
            return null;
        }
    }

    /**
     * Resolves the {@link HookedPlayer} associated with a standalone or shaded PacketEvents packet event.
     */
    public static HookedPlayer resolveEventPlayer(Object event, PlayerRegistryImpl playerRegistry) {
        if (event instanceof ProtocolPacketEvent ppe) {
            Object channelObj = ppe.getChannel();
            Object playerObj = ppe.getPlayer();
            HookedPlayer direct = resolveChannelOrBukkitPlayer(channelObj, playerObj, playerRegistry);
            if (direct != null
                    || playerObj instanceof Player
                    || (channelObj instanceof Channel ch && !PlayerChannelResolver.isRealNetworkChannel(ch))) {
                return direct;
            }
            User user = ppe.getUser();
            return user != null ? playerRegistry.getPlayer(user.getUUID()) : null;
        }

        ShadedEventAccessors accessors = SHADED_EVENT_ACCESSORS.get(event.getClass());
        try {
            Object channelObj = accessors.getChannel() != null ? accessors.getChannel().invokeExact(event) : null;
            Object playerObj = accessors.getPlayer() != null ? accessors.getPlayer().invokeExact(event) : null;
            HookedPlayer direct = resolveChannelOrBukkitPlayer(channelObj, playerObj, playerRegistry);
            if (direct != null
                    || playerObj instanceof Player
                    || (channelObj instanceof Channel ch && !PlayerChannelResolver.isRealNetworkChannel(ch))) {
                return direct;
            }
            if (accessors.getUser() != null) {
                return playerRegistry.getPlayer(extractShadedUserUuid(accessors.getUser().invokeExact(event)));
            }
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "resolveEventPlayer:" + event.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to resolve player from shaded PacketEvents event " + event.getClass().getName(),
                    t
            );
        }
        return null;
    }

    private static HookedPlayer resolveChannelOrBukkitPlayer(
            Object channelObj,
            Object playerObj,
            PlayerRegistryImpl playerRegistry
    ) {
        if (channelObj instanceof Channel ch) {
            HookedPlayer hp = PlayerChannelResolver.getHookedPlayer(ch);
            if (hp != null) {
                return hp;
            }
        }
        return playerObj instanceof Player p ? playerRegistry.getPlayer(p) : null;
    }

    /**
     * Extracts the raw Bukkit {@link Player} (if any) from a standalone or shaded PacketEvents packet event.
     */
    public static Player extractEventBukkitPlayer(Object event) {
        if (event instanceof ProtocolPacketEvent ppe) {
            return ppe.getPlayer() instanceof Player p ? p : null;
        }
        ShadedEventAccessors accessors = SHADED_EVENT_ACCESSORS.get(event.getClass());
        if (accessors.getPlayer() == null) {
            return null;
        }
        try {
            Object playerObj = accessors.getPlayer().invokeExact(event);
            return playerObj instanceof Player p ? p : null;
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "extractEventBukkitPlayer:" + event.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to extract Bukkit Player from shaded PacketEvents event " + event.getClass().getName(),
                    t
            );
            return null;
        }
    }

    private static UUID extractShadedUserUuid(Object userObj) {
        if (userObj == null) {
            return null;
        }
        MethodHandle uuidGetter = SHADED_USER_UUID_GETTER.get(userObj.getClass());
        if (uuidGetter == null) {
            return null;
        }
        try {
            Object uuidObj = uuidGetter.invokeExact(userObj);
            return uuidObj instanceof UUID uuid ? uuid : null;
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "extractShadedUserUuid:" + userObj.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to extract UUID from shaded PacketEvents User " + userObj.getClass().getName(),
                    t
            );
            return null;
        }
    }

    /**
     * Executes a disabled plugin's PacketEvents listener (standalone or shaded) in read-only mode during
     * the join grace period so it can observe join initialization packets without cancelling, mutating
     * the buffer, polluting wrappers, re-encoding, or queuing post-send tasks.
     */
    @SuppressWarnings("rawtypes")
    public static void invokeReadOnlyListener(Object listener, Object event, boolean outbound) {
        ShadedEventAccessors acc = SHADED_EVENT_ACCESSORS.get(event.getClass());
        if (acc.invokeListener() == null) {
            return;
        }
        try {
            boolean wasCancelled = acc.isCancelled() != null && (boolean) acc.isCancelled().invokeExact(event);
            boolean wasNeedsReEncode = acc.needsReEncode() != null && (boolean) acc.needsReEncode().invokeExact(event);
            Object prevWrapper = acc.getLastUsedWrapper() != null ? acc.getLastUsedWrapper().invokeExact(event) : null;
            Object prevBufObj = acc.getByteBuf() != null ? acc.getByteBuf().invokeExact(event) : null;
            ByteBuf prevBuf = prevBufObj instanceof ByteBuf b ? b : null;
            int prevReaderIndex = prevBuf != null ? prevBuf.readerIndex() : 0;
            int prevWriterIndex = prevBuf != null ? prevBuf.writerIndex() : 0;
            ByteBuf readOnlyView = prevBuf != null && acc.setByteBuf() != null
                    ? Unpooled.unmodifiableBuffer(prevBuf.duplicate())
                    : null;

            int prevPostTasksSize = acc.hasPostTasks() != null
                    && acc.getPostTasks() != null
                    && (boolean) acc.hasPostTasks().invokeExact(event)
                    ? ((List) acc.getPostTasks().invokeExact(event)).size()
                    : 0;
            int prevAfterSendSize = outbound
                    && acc.hasTasksAfterSend() != null
                    && acc.getTasksAfterSend() != null
                    && (boolean) acc.hasTasksAfterSend().invokeExact(event)
                    ? ((List) acc.getTasksAfterSend().invokeExact(event)).size()
                    : 0;

            if (readOnlyView != null) {
                acc.setByteBuf().invokeExact(event, (Object) readOnlyView);
            }
            if (prevWrapper != null && acc.setLastUsedWrapper() != null) {
                acc.setLastUsedWrapper().invokeExact(event, (Object) null);
            }
            try {
                acc.invokeListener().invokeExact(listener, event);
            } catch (Throwable ignored) {
            } finally {
                if (acc.getByteBuf() != null && acc.setByteBuf() != null) {
                    Object currentBufObj = acc.getByteBuf().invokeExact(event);
                    if (currentBufObj != prevBufObj) {
                        if (currentBufObj != readOnlyView) {
                            ReferenceCountUtil.safeRelease(currentBufObj);
                        }
                        acc.setByteBuf().invokeExact(event, prevBufObj);
                    }
                }
                if (prevBuf != null && prevBuf.refCnt() > 0) {
                    prevBuf.setIndex(prevReaderIndex, prevWriterIndex);
                }
                if (acc.isCancelled() != null && acc.setCancelled() != null) {
                    boolean nowCancelled = (boolean) acc.isCancelled().invokeExact(event);
                    if (nowCancelled != wasCancelled) {
                        acc.setCancelled().invokeExact(event, wasCancelled);
                    }
                }
                if (acc.setLastUsedWrapper() != null) {
                    acc.setLastUsedWrapper().invokeExact(event, prevWrapper);
                }
                if (acc.markForReEncode() != null) {
                    acc.markForReEncode().invokeExact(event, wasNeedsReEncode);
                }
                if (acc.hasPostTasks() != null
                        && acc.getPostTasks() != null
                        && (boolean) acc.hasPostTasks().invokeExact(event)) {
                    trimList((List) acc.getPostTasks().invokeExact(event), prevPostTasksSize);
                }
                if (outbound
                        && acc.hasTasksAfterSend() != null
                        && acc.getTasksAfterSend() != null
                        && (boolean) acc.hasTasksAfterSend().invokeExact(event)) {
                    trimList((List) acc.getTasksAfterSend().invokeExact(event), prevAfterSendSize);
                }
            }
        } catch (Throwable t) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "invokeReadOnly:" + event.getClass().getName() + ":" + t.getClass().getName(),
                    "Failed to isolate/restore PacketEvents read-only listener state for " + event.getClass().getName(),
                    t
            );
        }
    }

    private static void trimList(List<?> list, int targetSize) {
        if (list == null) {
            return;
        }
        while (list.size() > targetSize) {
            list.remove(list.size() - 1);
        }
    }

    private static MethodHandle findNoArgGetter(MethodHandles.Lookup lookup, Class<?> clazz, String name) {
        try {
            Method m = clazz.getMethod(name);
            m.setAccessible(true);
            return lookup.unreflect(m).asType(MethodType.methodType(Object.class, Object.class));
        } catch (NoSuchMethodException ignored) {
            return null;
        } catch (ReflectiveOperationException e) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "bindGetter:" + clazz.getName() + ":" + name,
                    "Failed to bind PacketEvents getter " + clazz.getName() + "#" + name,
                    e
            );
            return null;
        }
    }

    private static MethodHandle findBooleanGetter(MethodHandles.Lookup lookup, Class<?> clazz, String name) {
        try {
            Method m = clazz.getMethod(name);
            m.setAccessible(true);
            return lookup.unreflect(m).asType(MethodType.methodType(boolean.class, Object.class));
        } catch (NoSuchMethodException ignored) {
            return null;
        } catch (ReflectiveOperationException e) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "bindBoolGetter:" + clazz.getName() + ":" + name,
                    "Failed to bind PacketEvents boolean getter " + clazz.getName() + "#" + name,
                    e
            );
            return null;
        }
    }

    private static MethodHandle findBooleanSetter(MethodHandles.Lookup lookup, Class<?> clazz, String name) {
        try {
            Method m = clazz.getMethod(name, boolean.class);
            m.setAccessible(true);
            return lookup.unreflect(m).asType(MethodType.methodType(void.class, Object.class, boolean.class));
        } catch (NoSuchMethodException ignored) {
            return null;
        } catch (ReflectiveOperationException e) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "bindBoolSetter:" + clazz.getName() + ":" + name,
                    "Failed to bind PacketEvents boolean setter " + clazz.getName() + "#" + name,
                    e
            );
            return null;
        }
    }

    private static MethodHandle findOneArgSetter(MethodHandles.Lookup lookup, Class<?> clazz, String name) {
        for (Method m : clazz.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 1) {
                try {
                    m.setAccessible(true);
                    return lookup.unreflect(m).asType(MethodType.methodType(void.class, Object.class, Object.class));
                } catch (ReflectiveOperationException e) {
                    HookLog.warnOnce(
                            PacketEventsReflector.class,
                            "bindSetter:" + clazz.getName() + ":" + name,
                            "Failed to bind PacketEvents setter " + clazz.getName() + "#" + name,
                            e
                    );
                }
            }
        }
        return null;
    }

    @SuppressWarnings("rawtypes")
    private static MethodHandle findListGetter(MethodHandles.Lookup lookup, Class<?> clazz, String name) {
        try {
            Method m = clazz.getMethod(name);
            if (List.class.isAssignableFrom(m.getReturnType())) {
                m.setAccessible(true);
                return lookup.unreflect(m).asType(MethodType.methodType(List.class, Object.class));
            }
        } catch (NoSuchMethodException ignored) {
        } catch (ReflectiveOperationException e) {
            HookLog.warnOnce(
                    PacketEventsReflector.class,
                    "bindListGetter:" + clazz.getName() + ":" + name,
                    "Failed to bind PacketEvents list getter " + clazz.getName() + "#" + name,
                    e
            );
        }
        return null;
    }

    private static MethodHandle findListenerInvoker(MethodHandles.Lookup lookup, Class<?> eventClass) {
        Class<?> canonicalEventClass = resolveCanonicalPacketEventClass(eventClass);
        for (Method callMethod : eventClass.getMethods()) {
            if (callMethod.getName().equals("call") && callMethod.getParameterCount() == 1) {
                Class<?> baseEventClass = canonicalEventClass != null ? canonicalEventClass : callMethod.getDeclaringClass();
                String methodName = baseEventClass.getSimpleName().equals("PacketSendEvent")
                        ? "onPacketSend"
                        : "onPacketReceive";
                Class<?> listenerClass = callMethod.getParameterTypes()[0];
                Method invoker = findDeclaredMethodInHierarchy(listenerClass, methodName, baseEventClass);
                if (invoker == null && baseEventClass != callMethod.getDeclaringClass()) {
                    invoker = findDeclaredMethodInHierarchy(listenerClass, methodName, callMethod.getDeclaringClass());
                }
                if (invoker != null) {
                    try {
                        invoker.setAccessible(true);
                        return lookup.unreflect(invoker)
                                .asType(MethodType.methodType(void.class, Object.class, Object.class));
                    } catch (ReflectiveOperationException e) {
                        HookLog.warn(
                                PacketEventsReflector.class,
                                "Failed to bind read-only PacketEvents listener invoker for " + eventClass.getName(),
                                e
                        );
                    }
                }
            }
        }
        if (canonicalEventClass != null) {
            HookLog.warn(
                    PacketEventsReflector.class,
                    "Unable to resolve read-only PacketEvents listener invoker for " + eventClass.getName()
            );
        }
        return null;
    }

    private static Class<?> resolveCanonicalPacketEventClass(Class<?> eventClass) {
        for (Class<?> c = eventClass; c != null && c != Object.class; c = c.getSuperclass()) {
            String simpleName = c.getSimpleName();
            if (simpleName.equals("PacketSendEvent") || simpleName.equals("PacketReceiveEvent")) {
                return c;
            }
        }
        return null;
    }

    private static Method findDeclaredMethodInHierarchy(Class<?> startClass, String name, Class<?> paramType) {
        for (Class<?> c = startClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, paramType);
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> iface : c.getInterfaces()) {
                Method fromInterface = findDeclaredMethodInHierarchy(iface, name, paramType);
                if (fromInterface != null) {
                    return fromInterface;
                }
            }
        }
        return null;
    }
}
