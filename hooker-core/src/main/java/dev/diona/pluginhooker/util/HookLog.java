package dev.diona.pluginhooker.util;

import dev.diona.pluginhooker.PluginHookerPlugin;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared logger utility with bounded per-key deduplication so unexpected runtime reflection or
 * bridge failures are always surfaced without flooding server logs on hot paths.
 */
public final class HookLog {

    private static final int MAX_DEDUP_KEYS = 256;
    private static final Logger DEFAULT_LOGGER = Logger.getLogger("PluginHooker");
    private static final Set<String> REPORTED_KEYS = ConcurrentHashMap.newKeySet();

    private HookLog() {
    }

    public static Logger resolveLogger(Class<?> fallbackOwner) {
        PluginHookerPlugin plugin = PluginHookerPlugin.getInstance();
        if (plugin != null) {
            Logger pluginLogger = plugin.getLogger();
            if (pluginLogger != null) {
                return pluginLogger;
            }
        }
        return fallbackOwner != null ? Logger.getLogger(fallbackOwner.getName()) : DEFAULT_LOGGER;
    }

    public static void warn(Class<?> owner, String message) {
        resolveLogger(owner).warning(message);
    }

    public static void warn(Class<?> owner, String message, Throwable cause) {
        resolveLogger(owner).log(Level.WARNING, message, cause);
    }

    public static void severe(Class<?> owner, String message, Throwable cause) {
        resolveLogger(owner).log(Level.SEVERE, message, cause);
    }

    public static void warnOnce(Class<?> owner, String key, String message, Throwable cause) {
        logOnce(owner, Level.WARNING, key, message, cause);
    }

    public static void severeOnce(Class<?> owner, String key, String message, Throwable cause) {
        logOnce(owner, Level.SEVERE, key, message, cause);
    }

    private static void logOnce(Class<?> owner, Level level, String key, String message, Throwable cause) {
        if (REPORTED_KEYS.size() >= MAX_DEDUP_KEYS) {
            return;
        }
        if (REPORTED_KEYS.add(key)) {
            if (cause != null) {
                resolveLogger(owner).log(level, message, cause);
            } else {
                resolveLogger(owner).log(level, message);
            }
        }
    }

    static void clearDeduplicationForTesting() {
        REPORTED_KEYS.clear();
    }
}
