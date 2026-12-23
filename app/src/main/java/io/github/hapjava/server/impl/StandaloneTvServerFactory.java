package io.github.hapjava.server.impl;

import io.github.hapjava.accessories.HomekitAccessory;
import io.github.hapjava.server.HomekitAuthInfo;
import io.github.hapjava.server.impl.connections.SubscriptionManager;
import io.github.hapjava.server.impl.http.impl.KeepAliveHomekitWebHandler;
import io.github.hapjava.server.impl.jmdns.JmdnsHomekitAdvertiser;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.util.concurrent.ExecutionException;

/**
 * Package-level helper for HAP-Java 2.0.7 that hosts a standalone Television accessory
 * (aid=1, ci=31) using a single caller-provided advertiser (Android's native NsdManager/mdnsd)
 * with JmDNS completely disabled, and Netty bound to 0.0.0.0:port.
 */
public final class StandaloneTvServerFactory {

    public static final int CATEGORY_TELEVISION = 31;

    private StandaloneTvServerFactory() {
    }

    public static Handle createAndStart(
        int port,
        HomekitAuthInfo authInfo,
        HomekitAccessory tvAccessory,
        int category,
        int configurationIndex,
        JmdnsHomekitAdvertiser advertiser
    ) throws IOException, ExecutionException, InterruptedException {
        String name = tvAccessory.getName().get();
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());
        // Bind Netty HAP server to 0.0.0.0:port (all IPv4 interfaces, never 127.0.0.1 loopback).
        InetAddress wildcard = InetAddress.getByName("0.0.0.0");
        KeepAliveHomekitWebHandler http = new KeepAliveHomekitWebHandler(
            wildcard,
            port,
            threads
        );
        HomekitRoot root = new HomekitRoot(name, category, http, authInfo, advertiser);
        root.setConfigurationIndex(Math.max(1, configurationIndex));
        // Pure single standalone Television accessory at aid=1 (ci=31).
        root.addAccessorySkipRangeCheck(tvAccessory);
        root.start();
        return new Handle(root, http);
    }

    public static final class Handle {
        private final HomekitRoot root;
        private final KeepAliveHomekitWebHandler http;

        Handle(HomekitRoot root, KeepAliveHomekitWebHandler http) {
            this.root = root;
            this.http = http;
        }

        public void resetConnections() {
            try {
                http.resetConnections();
            } catch (Throwable ignored) {
            }
            purgeAllSubscriptions();
        }

        public void purgeAllSubscriptions() {
            try {
                Field field = HomekitRoot.class.getDeclaredField("subscriptions");
                field.setAccessible(true);
                Object mgr = field.get(root);
                if (mgr instanceof SubscriptionManager) {
                    ((SubscriptionManager) mgr).removeAll();
                }
            } catch (Throwable ignored) {
            }
        }

        public void stop() {
            try {
                purgeAllSubscriptions();
            } catch (Throwable ignored) {
            }
            try {
                root.stop();
            } catch (Throwable ignored) {
            }
            try {
                http.stop();
            } catch (Throwable ignored) {
            }
        }
    }
}
