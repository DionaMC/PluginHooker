package dev.diona.pluginhooker;

import dev.diona.pluginhooker.agent.PatchManager;
import dev.diona.pluginhooker.config.HookConfig;
import dev.diona.pluginhooker.service.PlayerRegistryImpl;
import dev.diona.pluginhooker.service.PluginRegistryImpl;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentAndBridgeTest {

    @Test
    void multiClassLoaderShadedInstrumentationAndUnboundFallback() throws Exception {
        Logger logger = Logger.getLogger("AgentAndBridgeTest");
        HookConfig config = new HookConfig();
        PluginRegistryImpl pluginRegistry = new PluginRegistryImpl(config);
        PlayerRegistryImpl playerRegistry = new PlayerRegistryImpl(pluginRegistry, config);
        ClassLoader cl = getClass().getClassLoader();

        PatchManager patchManager = new PatchManager(logger, config, pluginRegistry, playerRegistry, cl);
        patchManager.initialize();

        Class<?> bootstrapBridge = Class.forName("dev.diona.pluginhooker.bridge.HookBridge", true, null);
        assertNull(bootstrapBridge.getClassLoader(), "HookBridge must reside in Bootstrap ClassLoader");

        URL peJarUrl = Class.forName("com.github.retrooper.packetevents.event.EventManager", false, cl)
                .getProtectionDomain()
                .getCodeSource()
                .getLocation();

        try (URLClassLoader isolatedA = new URLClassLoader(new URL[]{peJarUrl}, null);
             URLClassLoader isolatedB = new URLClassLoader(new URL[]{peJarUrl}, null)) {
            Class<?> emA = Class.forName("com.github.retrooper.packetevents.event.EventManager", true, isolatedA);
            Class<?> emB = Class.forName("com.github.retrooper.packetevents.event.EventManager", true, isolatedB);
            assertNotSame(emA, emB);
            assertTrue(patchManager.isClassTransformed(emA));
            assertTrue(patchManager.isClassTransformed(emB));

            patchManager.shutdown();

            assertFalse(patchManager.isClassTransformed(emA));
            assertFalse(patchManager.isClassTransformed(emB));
        }

        // Verify HookBridge unbound fallback forwards Netty read/write losslessly when unbound
        assertFalse((Boolean) bootstrapBridge.getMethod("isBound").invoke(null));
        AtomicReference<Object> readMsg = new AtomicReference<>();
        AtomicReference<Object> writtenMsg = new AtomicReference<>();
        ChannelDuplexHandler probe = new ChannelDuplexHandler() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                readMsg.set(msg);
            }

            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                writtenMsg.set(msg);
                promise.trySuccess();
            }
        };
        EmbeddedChannel ch = new EmbeddedChannel(probe);
        ChannelHandlerContext ctx = ch.pipeline().context(probe);
        ChannelPromise promise = ch.newPromise();

        bootstrapBridge.getMethod("dispatchNettyRead", Object.class, Object.class, Object.class)
                .invoke(null, probe, ctx, "inbound_ok");
        bootstrapBridge.getMethod("dispatchNettyWrite", Object.class, Object.class, Object.class, Object.class)
                .invoke(null, probe, ctx, "outbound_ok", promise);

        assertEquals("inbound_ok", readMsg.get());
        assertEquals("outbound_ok", writtenMsg.get());
        assertTrue(promise.isSuccess());
        ch.finish();
    }

    @Test
    void bootstrapHookBridgeLogsDeduplicatedDispatcherErrors() throws Exception {
        HookConfig config = new HookConfig();
        PluginRegistryImpl pluginRegistry = new PluginRegistryImpl(config);
        PlayerRegistryImpl playerRegistry = new PlayerRegistryImpl(pluginRegistry, config);
        PatchManager patchManager = new PatchManager(
                Logger.getLogger("AgentAndBridgeTest"), config, pluginRegistry, playerRegistry, getClass().getClassLoader()
        );
        patchManager.initialize();

        Class<?> bootstrapBridge = Class.forName("dev.diona.pluginhooker.bridge.HookBridge", true, null);
        assertNull(bootstrapBridge.getClassLoader());

        Logger pluginHookerLogger = Logger.getLogger("PluginHooker");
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
        pluginHookerLogger.addHandler(capture);
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodHandle throwingGuard = lookup.findStatic(
                    AgentAndBridgeTest.class,
                    "throwingGuard",
                    MethodType.methodType(boolean.class, int.class, Object.class, Object.class, Object.class)
            );
            MethodHandle throwingFilter = lookup.findStatic(
                    AgentAndBridgeTest.class,
                    "throwingFilter",
                    MethodType.methodType(Object.class, Object.class, int.class, Object.class)
            );
            MethodHandle throwingNotify = lookup.findStatic(
                    AgentAndBridgeTest.class,
                    "throwingNotify",
                    MethodType.methodType(void.class, int.class, Object.class, Object.class)
            );

            bootstrapBridge.getMethod(
                    "bindDispatchers",
                    MethodHandle.class,
                    MethodHandle.class,
                    MethodHandle.class,
                    MethodHandle.class
            ).invoke(null, throwingGuard, throwingFilter, throwingNotify, null);

            var checkGuard = bootstrapBridge.getMethod("checkGuard", int.class, Object.class, Object.class, Object.class);
            var filterReturn = bootstrapBridge.getMethod("filterReturn", Object.class, int.class, Object.class);
            var onNotify = bootstrapBridge.getMethod("onNotify", int.class, Object.class, Object.class);

            Object sentinel = new Object();
            // Invoke each twice to verify both safe fallback and per-site deduplication
            assertFalse((Boolean) checkGuard.invoke(null, 99, null, null, null));
            assertFalse((Boolean) checkGuard.invoke(null, 99, null, null, null));

            assertSame(sentinel, filterReturn.invoke(null, sentinel, 98, null));
            assertSame(sentinel, filterReturn.invoke(null, sentinel, 98, null));

            onNotify.invoke(null, 97, null, null);
            onNotify.invoke(null, 97, null, null);

            long guardErrors = records.stream().filter(r -> r.getLevel() == Level.SEVERE
                    && r.getMessage() != null && r.getMessage().contains("HookBridge.checkGuard (hookId=99)")
                    && r.getThrown() instanceof IllegalStateException).count();
            long filterErrors = records.stream().filter(r -> r.getLevel() == Level.SEVERE
                    && r.getMessage() != null && r.getMessage().contains("HookBridge.filterReturn (hookId=98)")
                    && r.getThrown() instanceof IllegalStateException).count();
            long notifyErrors = records.stream().filter(r -> r.getLevel() == Level.SEVERE
                    && r.getMessage() != null && r.getMessage().contains("HookBridge.onNotify (hookId=97)")
                    && r.getThrown() instanceof IllegalStateException).count();

            assertEquals(1, guardErrors, "checkGuard error must be logged exactly once per (site, hookId, exception)");
            assertEquals(1, filterErrors, "filterReturn error must be logged exactly once per (site, hookId, exception)");
            assertEquals(1, notifyErrors, "onNotify error must be logged exactly once per (site, hookId, exception)");
        } finally {
            pluginHookerLogger.removeHandler(capture);
            patchManager.shutdown();
        }
    }

    @SuppressWarnings("unused")
    private static boolean throwingGuard(int hookId, Object a0, Object a1, Object a2) {
        throw new IllegalStateException("guard boom");
    }

    @SuppressWarnings("unused")
    private static Object throwingFilter(Object ret, int hookId, Object receiver) {
        throw new IllegalStateException("filter boom");
    }

    @SuppressWarnings("unused")
    private static void throwingNotify(int hookId, Object a0, Object a1) {
        throw new IllegalStateException("notify boom");
    }
}
