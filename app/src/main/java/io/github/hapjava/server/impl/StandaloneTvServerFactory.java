package io.github.hapjava.server.impl;

import io.github.hapjava.accessories.HomekitAccessory;
import io.github.hapjava.server.HomekitAuthInfo;
import io.github.hapjava.server.impl.http.impl.KeepAliveHomekitWebHandler;
import java.io.IOException;
import java.util.Collection;
import java.util.concurrent.ExecutionException;
import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import javax.jmdns.impl.DNSOutgoing;
import javax.jmdns.impl.DNSRecord;
import javax.jmdns.impl.HostInfo;
import javax.jmdns.impl.JmDNSImpl;
import javax.jmdns.impl.ServiceInfoImpl;
import javax.jmdns.impl.constants.DNSConstants;
import javax.jmdns.impl.constants.DNSRecordClass;

/**
 * Package-level helper for HAP-Java 2.0.7 that exposes a standalone Television accessory
 * with aid=1 and HAP category 31 (TELEVISION), configures SO_KEEPALIVE + 60s idle cleanup
 * on Netty, and supports unsolicited mDNS heartbeat re-announcements without unregister flaps.
 */
public final class StandaloneTvServerFactory {

    public static final int CATEGORY_TELEVISION = 31;
    private static final int ANNOUNCE_TTL_SECONDS = 3600;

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
        KeepAliveHomekitWebHandler http = new KeepAliveHomekitWebHandler(
            jmdns.getInetAddress(),
            port,
            threads
        );
        HomekitRoot root = new HomekitRoot(name, category, http, jmdns, authInfo);
        root.setConfigurationIndex(2);
        root.addAccessorySkipRangeCheck(accessory);
        root.start();
        return new Handle(root, http, jmdns);
    }

    public static final class Handle {
        private final HomekitRoot root;
        private final KeepAliveHomekitWebHandler http;
        private final JmDNS jmdns;

        Handle(HomekitRoot root, KeepAliveHomekitWebHandler http, JmDNS jmdns) {
            this.root = root;
            this.http = http;
            this.jmdns = jmdns;
        }

        /**
         * Sends an unsolicited Bonjour mDNS response packet containing host A/AAAA and
         * all registered _hap._tcp.local. PTR/SRV/TXT records without sending a goodbye packet.
         *
         * @return true if the announcement packet was transmitted, false if JmDNS must be recreated.
         */
        public boolean reannounceMdns() {
            if (!(jmdns instanceof JmDNSImpl)) {
                return false;
            }
            JmDNSImpl impl = (JmDNSImpl) jmdns;
            if (impl.isClosed()) {
                return false;
            }

            try {
                HostInfo localHost = impl.getLocalHost();
                Collection<ServiceInfo> services = impl.getServices().values();
                if (services.isEmpty()) {
                    return false;
                }

                DNSOutgoing out = new DNSOutgoing(
                    DNSConstants.FLAGS_QR_RESPONSE | DNSConstants.FLAGS_AA
                );
                for (DNSRecord answer : localHost.answers(DNSRecordClass.CLASS_ANY, true, ANNOUNCE_TTL_SECONDS)) {
                    out.addAnswer(answer, 0);
                }
                for (ServiceInfo info : services) {
                    if (info instanceof ServiceInfoImpl) {
                        ServiceInfoImpl svc = (ServiceInfoImpl) info;
                        for (DNSRecord answer : svc.answers(
                            DNSRecordClass.CLASS_ANY,
                            true,
                            ANNOUNCE_TTL_SECONDS,
                            localHost
                        )) {
                            out.addAnswer(answer, 0);
                        }
                    }
                }
                impl.send(out);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        public void resetConnections() {
            try {
                http.resetConnections();
            } catch (Throwable ignored) {
            }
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
