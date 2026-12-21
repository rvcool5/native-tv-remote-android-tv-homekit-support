package io.github.hapjava.server.impl;

import io.github.hapjava.accessories.HomekitAccessory;
import io.github.hapjava.server.HomekitAuthInfo;
import io.github.hapjava.server.impl.http.impl.HomekitHttpServer;
import java.io.IOException;
import java.util.concurrent.ExecutionException;
import javax.jmdns.JmDNS;

/**
 * Package-level helper for HAP-Java 2.0.7 that exposes a standalone Television accessory
 * with aid=1 and HAP category 31 (TELEVISION) while avoiding HomekitRoot.addAccessory()'s
 * bridge-only id > 1 check and exposing a clean stop() method.
 */
public final class StandaloneTvServerFactory {

    public static final int CATEGORY_TELEVISION = 31;

    private StandaloneTvServerFactory() {
    }

    public static Handle createAndStart(
        JmDNS jmdns,
        int port,
        HomekitAuthInfo authInfo,
        HomekitAccessory accessory,
        int category
    ) throws IOException, ExecutionException, InterruptedException {
        String name = accessory.getName().get();
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());
        HomekitHttpServer http = new HomekitHttpServer(jmdns.getInetAddress(), port, threads);
        HomekitRoot root = new HomekitRoot(name, category, http, jmdns, authInfo);
        root.setConfigurationIndex(2);
        root.addAccessorySkipRangeCheck(accessory);
        root.start();
        return new Handle(root, http);
    }

    public static final class Handle {
        private final HomekitRoot root;
        private final HomekitHttpServer http;

        Handle(HomekitRoot root, HomekitHttpServer http) {
            this.root = root;
            this.http = http;
        }

        public void stop() {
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
