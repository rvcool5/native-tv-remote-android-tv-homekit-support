package io.github.hapjava.server.impl.http.impl;

import io.github.hapjava.server.HomekitWebHandler;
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
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drop-in HomekitWebHandler hardening Netty TCP sockets for Android TV:
 * - Enables SO_KEEPALIVE, TCP_NODELAY, and SO_REUSEADDR
 * - Closes stale/half-open iOS TCP connections after 60 seconds of read silence
 *   so waking iOS devices reconnect instantly instead of hanging on dead sockets
 */
public class KeepAliveHomekitWebHandler implements HomekitWebHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(KeepAliveHomekitWebHandler.class);
    private static final int MAX_POST = 1_000_000;
    public static final int IDLE_READ_TIMEOUT_SECONDS = 60;

    private final InetAddress localAddress;
    private final int port;
    private final int nThreads;

    private final ChannelGroup allChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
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
                    ChannelPipeline pipeline = ch.pipeline();
                    pipeline.addLast("idleState", new IdleStateHandler(IDLE_READ_TIMEOUT_SECONDS, 0, 0, TimeUnit.SECONDS));
                    pipeline.addLast("idleClose", new IdleCloseHandler());
                    pipeline.addLast(new LoggingHandler());
                    pipeline.addLast("http", new HttpResponseEncoderAggregate());
                    pipeline.addLast(new HttpRequestDecoder());
                    pipeline.addLast(new HttpObjectAggregator(MAX_POST));
                    pipeline.addLast(blockingExecutorGroup, new AccessoryHandler(connectionFactory));
                }
            });

        ChannelFuture bindFuture = bootstrap.bind(localAddress, port);
        bindFuture.addListener(future -> {
            try {
                future.get();
                Channel channel = bindFuture.channel();
                SocketAddress local = channel.localAddress();
                if (local instanceof InetSocketAddress) {
                    InetSocketAddress inet = (InetSocketAddress) local;
                    LOGGER.info(
                        "HAP Netty listener bound to {}:{} (SO_KEEPALIVE=true, idleTimeout={}s)",
                        inet.getHostString(),
                        inet.getPort(),
                        IDLE_READ_TIMEOUT_SECONDS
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

    @Override
    public void resetConnections() {
        LOGGER.info("Resetting {} active HAP TCP connection(s)", allChannels.size());
        allChannels.close();
    }

    @Override
    public void stop() {
        try {
            allChannels.close();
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

    private static final class IdleCloseHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof IdleStateEvent) {
                IdleStateEvent idle = (IdleStateEvent) evt;
                if (idle.state() == IdleState.READER_IDLE) {
                    LOGGER.info(
                        "Closing idle/stale HAP TCP connection from {} after {}s of silence",
                        ctx.channel().remoteAddress(),
                        IDLE_READ_TIMEOUT_SECONDS
                    );
                    ctx.close();
                    return;
                }
            }
            super.userEventTriggered(ctx, evt);
        }
    }
}
