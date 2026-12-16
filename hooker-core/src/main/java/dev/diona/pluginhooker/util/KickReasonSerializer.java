package dev.diona.pluginhooker.util;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Lock-free {@link ClassValue}-backed serializer that extracts human-readable kick/disconnect reasons
 * from {@link String}, Adventure {@code Component}, Mojang {@code Component}, legacy {@code IChatBaseComponent},
 * and 1.21+ {@code DisconnectionDetails}.
 */
public final class KickReasonSerializer {

    private static final ClassValue<MethodHandle> REASON_STRING_EXTRACTOR = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> reasonClass) {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            // 1. Adventure Component -> LegacyComponentSerializer.legacySection().serialize(component)
            try {
                ClassLoader loader = reasonClass.getClassLoader();
                Class<?> componentClass = Class.forName("net.kyori.adventure.text.Component", false, loader);
                if (componentClass.isAssignableFrom(reasonClass)) {
                    Class<?> serializerClass = Class.forName(
                            "net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer",
                            true,
                            loader
                    );
                    Object legacySectionInstance = serializerClass.getMethod("legacySection").invoke(null);
                    Method serializeMethod = serializerClass.getMethod("serialize", componentClass);
                    return lookup.unreflect(serializeMethod)
                            .bindTo(legacySectionInstance)
                            .asType(MethodType.methodType(String.class, Object.class));
                }
            } catch (ClassNotFoundException | NoClassDefFoundError | NoSuchMethodException ignored) {
            } catch (Throwable t) {
                HookLog.warnOnce(
                        KickReasonSerializer.class,
                        "adventure:" + reasonClass.getName() + ":" + t.getClass().getName(),
                        "Failed to bind Adventure Component serializer for " + reasonClass.getName(),
                        t
                );
            }

            // 2. Mojang 1.21+ DisconnectionDetails -> details.reason().getString()
            if (reasonClass.getSimpleName().equals("DisconnectionDetails")) {
                try {
                    Method reasonMethod = reasonClass.getMethod("reason");
                    Class<?> reasonReturnType = reasonMethod.getReturnType();
                    Method getStringMethod = reasonReturnType.getMethod("getString");
                    MethodHandle reasonMh = lookup.unreflect(reasonMethod);
                    MethodHandle strMh = lookup.unreflect(getStringMethod)
                            .asType(MethodType.methodType(String.class, reasonReturnType));
                    return MethodHandles.filterReturnValue(reasonMh, strMh)
                            .asType(MethodType.methodType(String.class, Object.class));
                } catch (Throwable t) {
                    HookLog.warnOnce(
                            KickReasonSerializer.class,
                            "disconnectionDetails:" + reasonClass.getName() + ":" + t.getClass().getName(),
                            "Failed to bind DisconnectionDetails reason serializer for " + reasonClass.getName(),
                            t
                    );
                }
            }

            // 3. Mojang Component#getString() or Legacy IChatBaseComponent#getText()
            for (String methodName : List.of("getString", "getText")) {
                try {
                    Method m = reasonClass.getMethod(methodName);
                    if (m.getReturnType() == String.class) {
                        return lookup.unreflect(m).asType(MethodType.methodType(String.class, Object.class));
                    }
                } catch (NoSuchMethodException ignored) {
                } catch (Throwable t) {
                    HookLog.warnOnce(
                            KickReasonSerializer.class,
                            "componentMethod:" + reasonClass.getName() + ":" + methodName,
                            "Failed to bind kick reason method " + reasonClass.getName() + "#" + methodName,
                            t
                    );
                }
            }
            return null;
        }
    };

    private KickReasonSerializer() {
    }

    public static String serialize(Object reasonObj) {
        if (reasonObj == null) {
            return "";
        }
        if (reasonObj instanceof String str) {
            return str;
        }
        MethodHandle extractor = REASON_STRING_EXTRACTOR.get(reasonObj.getClass());
        if (extractor != null) {
            try {
                return (String) extractor.invokeExact(reasonObj);
            } catch (Throwable t) {
                HookLog.warnOnce(
                        KickReasonSerializer.class,
                        "invoke:" + reasonObj.getClass().getName() + ":" + t.getClass().getName(),
                        "Failed to serialize kick reason of type " + reasonObj.getClass().getName(),
                        t
                );
            }
        }
        return reasonObj.toString();
    }
}
