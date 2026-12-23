package io.github.hapjava.server.impl.http.impl;

import io.github.hapjava.server.HomekitWebHandler;
import io.github.hapjava.server.impl.http.HomekitClientConnection;
import io.github.hapjava.server.impl.http.HomekitClientConnectionFactory;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drop-in HomekitWebHandler hardened for Apple Home + Control Center Remote on Android TV:
 * - Enables SO_KEEPALIVE, TCP_NODELAY, and SO_REUSEADDR
 * - Allows CONCURRENT connections from the same iPhone IP so Home.app (homed) and
 *   Control Center Remote (tvremoted) never kick each other off
 * - Uses a generous 5-minute (300s) ReadTimeoutHandler so idle HomeKit EVENT sockets stay alive
 * - Calls HomekitClientConnection.close() when a channel actually closes so HAP-Java's
 *   SubscriptionManager cleanly purges only that dead channel's subscriptions
 */
public class KeepAliveHomekitWebHandler implements HomekitWebHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(KeepAliveHomekitWebHandler.class);
    private static final int MAX_POST = 1_000_000;
    public static final int READ_TIMEOUT_SECONDS = 300;

    private final InetAddress localAddress;
    private final int port;
    private final int nThreads;

    private final ChannelGroup allChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final ConcurrentHashMap<Channel, HomekitClientConnection> activeConnections =
        new ConcurrentHashMap<>();

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private EventExecutorGroup blockingExecutorGroup;

    public KeepAliveHomekitWebHandler(InetAddress localAddress, int port, int nThreads) {
        this.localAddress = localAddress;
        this.port = port;
        this.nThreads = nThreads;
    }

    @Override
    public CompletableFuture<Integer> start(HomekitClientConnectionFactory connectionFactory) {
        if (bossGroup != null) {
            throw new RuntimeException("KeepAliveHomekitWebHandler can only be started once");
        }

        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        blockingExecutorGroup = new DefaultEventExecutorGroup(nThreads);

        CompletableFuture<Integer> portFuture = new CompletableFuture<>();
        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
            .channel(NioServerSocketChannel.class)
            .option(ChannelOption.SO_BACKLOG, 128)
            .option(ChannelOption.SO_REUSEADDR, true)
            .childOption(ChannelOption.SO_KEEPALIVE, true)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel ch) {
                    allChannels.add(ch);
                    LOGGER.debug(
                        "Accepted concurrent HAP TCP connection from {} (total active={})",
                        ch.remoteAddress(),
                        allChannels.size()
                    );

                    // Clean up ONLY this channel's subscriptions when it actually closes.
                    ch.closeFuture().addListener(f -> cleanupChannel(ch));

                    HomekitClientConnectionFactory trackingFactory = outOfBandCallback -> {
                        HomekitClientConnection conn = connectionFactory.createConnection(outOfBandCallback);
                        activeConnections.put(ch, conn);
                        return conn;
                    };

                    ChannelPipeline pipeline = ch.pipeline();
                    pipeline.addLast(
                        "readTimeout",
                        new ReadTimeoutHandler(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    );
                    pipeline.addLast("timeoutLogger", new TimeoutLogHandler());
                    pipeline.addLast(new LoggingHandler());
                    pipeline.addLast("http", new HttpResponseEncoderAggregate());
                    pipeline.addLast(new HttpRequestDecoder());
                    pipeline.addLast(new HttpObjectAggregator(MAX_POST));
                    pipeline.addLast(blockingExecutorGroup, new AccessoryHandler(trackingFactory));
                }
            });

        ChannelFuture bindFuture = (localAddress != null)
            ? bootstrap.bind(localAddress, port)
            : bootstrap.bind(new InetSocketAddress("0.0.0.0", port));
        bindFuture.addListener(future -> {
            try {
                future.get();
                Channel channel = bindFuture.channel();
                SocketAddress local = channel.localAddress();
                if (local instanceof InetSocketAddress) {
                    InetSocketAddress inet = (InetSocketAddress) local;
                    LOGGER.info(
                        "HAP Netty listener bound to {}:{} (SO_KEEPALIVE=true, TCP_NODELAY=true, readTimeout={}s)",
                        inet.getHostString(),
                        inet.getPort(),
                        READ_TIMEOUT_SECONDS
                    );
                    portFuture.complete(inet.getPort());
                } else {
                    portFuture.completeExceptionally(
                        new RuntimeException("Unknown socket address type: " + local)
                    );
                }
            } catch (Throwable t) {
                portFuture.completeExceptionally(t);
            }
        });

        return portFuture;
    }

    private void cleanupChannel(Channel ch) {
        HomekitClientConnection conn = activeConnections.remove(ch);
        if (conn != null) {
            try {
                conn.close();
                LOGGER.debug("Purged HAP EVENT subscriptions for closed socket {}", ch.remoteAddress());
            } catch (Throwable t) {
                LOGGER.warn("Failed closing HAP connection for {}", ch.remoteAddress(), t);
            }
        }
    }

    @Override
    public void resetConnections() {
        LOGGER.info("Resetting {} active HAP TCP connection(s)", allChannels.size());
        List<Channel> snapshot = new ArrayList<>(activeConnections.keySet());
        for (Channel ch : snapshot) {
            cleanupChannel(ch);
        }
        activeConnections.clear();
        allChannels.close();
    }

    @Override
    public void stop() {
        try {
            resetConnections();
        } catch (Throwable ignored) {
        }
        try {
            if (blockingExecutorGroup != null) {
                blockingExecutorGroup.shutdownGracefully();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (workerGroup != null) {
                workerGroup.shutdownGracefully();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (bossGroup != null) {
                bossGroup.shutdownGracefully();
            }
        } catch (Throwable ignored) {
        }
        blockingExecutorGroup = null;
        workerGroup = null;
        bossGroup = null;
    }

    private static final class TimeoutLogHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
            if (cause instanceof ReadTimeoutException) {
                LOGGER.info(
                    "HAP socket {} idle timeout after {}s — closing dead channel",
                    ctx.channel().remoteAddress(),
                    READ_TIMEOUT_SECONDS
                );
                ctx.close();
                return;
            }
            super.exceptionCaught(ctx, cause);
        }
    }
}
