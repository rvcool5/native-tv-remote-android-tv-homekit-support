package io.github.hapjava.server.impl;

import io.github.hapjava.accessories.HomekitAccessory;
import io.github.hapjava.server.HomekitAuthInfo;
import io.github.hapjava.server.impl.connections.SubscriptionManager;
import io.github.hapjava.server.impl.http.impl.KeepAliveHomekitWebHandler;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import javax.jmdns.impl.DNSOutgoing;
import javax.jmdns.impl.DNSRecord;
import javax.jmdns.impl.HostInfo;
import javax.jmdns.impl.JmDNSImpl;
import javax.jmdns.impl.ServiceInfoImpl;
import javax.jmdns.impl.constants.DNSConstants;
import javax.jmdns.impl.constants.DNSRecordClass;
import javax.jmdns.impl.constants.DNSRecordType;

/**
 * Package-level helper for HAP-Java 2.0.7 that exposes a standalone Television accessory
 * with aid=1 and HAP category 31 (TELEVISION), configures SO_KEEPALIVE + TCP_NODELAY +
 * 15s ReadTimeoutHandler on Netty, purges stale HAP EVENT subscriptions, and supports
 * active JmDNS TXT / c# refreshes without unregister/goodbye flaps.
 */
public final class StandaloneTvServerFactory {

    public static final int CATEGORY_TELEVISION = 31;
    private static final int INITIAL_CONFIG_INDEX = 2;
    private static final int MAX_CONFIG_INDEX = 65534;
    private static final int ANNOUNCE_TTL_SECONDS = 120;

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
        root.setConfigurationIndex(INITIAL_CONFIG_INDEX);
        root.addAccessorySkipRangeCheck(accessory);
        root.start();
        return new Handle(root, http, jmdns, INITIAL_CONFIG_INDEX);
    }

    public static final class Handle {
        private final HomekitRoot root;
        private final KeepAliveHomekitWebHandler http;
        private final JmDNS jmdns;
        private final AtomicInteger configIndex;

        Handle(HomekitRoot root, KeepAliveHomekitWebHandler http, JmDNS jmdns, int initialConfigIndex) {
            this.root = root;
            this.http = http;
            this.jmdns = jmdns;
            this.configIndex = new AtomicInteger(initialConfigIndex);
        }

        /**
         * Refreshes the JmDNS TXT record (optionally bumping HAP c#) and sends an unsolicited
         * IPv4-only Bonjour mDNS response packet containing host A and all registered
         * _hap._tcp.local. PTR/SRV/TXT records without sending a goodbye packet.
         *
         * @param bumpConfigIndex true on Wi-Fi reconnect / recovery to force iOS cache refresh
         * @return true if the announcement packet was transmitted, false if JmDNS must be recreated
         */
        public boolean reannounceMdns(boolean bumpConfigIndex) {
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

                int currentC = bumpConfigIndex
                    ? nextConfigIndex()
                    : configIndex.get();

                // Update TXT records (including c#) in-place without unregistering / goodbye flap.
                for (ServiceInfo info : services) {
                    if (info instanceof ServiceInfoImpl) {
                        ServiceInfoImpl svc = (ServiceInfoImpl) info;
                        Map<String, String> props = copyTxtProperties(svc);
                        if (!props.isEmpty()) {
                            props.put("c#", Integer.toString(currentC));
                            svc.setText(props);
                        }
                    }
                }

                DNSOutgoing out = new DNSOutgoing(
                    DNSConstants.FLAGS_QR_RESPONSE | DNSConstants.FLAGS_AA
                );
                // Strictly announce IPv4 host A records only (skip IPv6 / link-local AAAA).
                for (DNSRecord answer : localHost.answers(DNSRecordClass.CLASS_ANY, true, ANNOUNCE_TTL_SECONDS)) {
                    if (answer.getRecordType() != DNSRecordType.TYPE_AAAA) {
                        out.addAnswer(answer, 0);
                    }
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
                            if (answer.getRecordType() != DNSRecordType.TYPE_AAAA) {
                                out.addAnswer(answer, 0);
                            }
                        }
                    }
                }
                impl.send(out);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        private int nextConfigIndex() {
            return configIndex.updateAndGet(prev -> prev >= MAX_CONFIG_INDEX ? INITIAL_CONFIG_INDEX : prev + 1);
        }

        private Map<String, String> copyTxtProperties(ServiceInfoImpl svc) {
            Map<String, String> props = new HashMap<>();
            Enumeration<String> names = svc.getPropertyNames();
            if (names != null) {
                while (names.hasMoreElements()) {
                    String key = names.nextElement();
                    String val = svc.getPropertyString(key);
                    if (key != null && val != null) {
                        props.put(key, val);
                    }
                }
            }
            return props;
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
