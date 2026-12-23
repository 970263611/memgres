package com.memgres.pgwire;

import com.memgres.engine.Database;
import com.memgres.engine.DatabaseRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

/**
 * A Netty-based server that speaks the PostgreSQL wire protocol (v3).
 * This allows standard PostgreSQL JDBC drivers to connect.
 */
public class PgWireServer {

    private static final Logger LOG = LoggerFactory.getLogger(PgWireServer.class);

    /**
     * The address the outside world reaches; bound in every start, in addition to loopback.
     *
     * <p>The server has no authentication: the user name in a startup packet is the identity the
     * session runs as. That is the deployment contract the product makes -- remote clients are
     * wanted, so the wildcard is bound unconditionally and no option exists to turn it off.</p>
     */
    private static final String BIND_ALL_INTERFACES = "0.0.0.0";

    /**
     * The address a client on this machine reaches, held as its own socket rather than left to
     * the wildcard.
     *
     * <p>A wildcard bind does not keep loopback to itself. Both orders are accepted on this host:
     * a process can hold {@code 127.0.0.1:p} and the wildcard can still bind {@code 0.0.0.0:p},
     * or the wildcard can bind first and a process can then take {@code 127.0.0.1:p}. When both
     * exist the kernel delivers to the most specific match, so every on-host client -- which
     * connects to loopback -- reaches that other process and this engine never sees the
     * connection. What the client reports is "could not connect for SSL" or a five-second read
     * timeout: a failure that names neither the port nor the stranger, and reads as a defect in
     * the engine. Measured here on a loaded host, with a port handed out by binding the wildcard
     * alone: the stranger's loopback socket won the delivery every time it existed.</p>
     *
     * <p>Taking loopback explicitly closes the hole in both directions. The port is chosen by
     * binding loopback first, so the number handed out is one nothing on loopback holds; the
     * wildcard is then bound on the same number, so remote clients are served as well; and because
     * the specific address is already ours, a later bind of {@code 127.0.0.1:p} by anyone else is
     * refused instead of silently taking the traffic. A fixed port asked for by the caller is
     * bound the same way, so an occupied loopback port fails the start rather than half-serving.</p>
     */
    private static final String BIND_LOOPBACK = "127.0.0.1";

    private final DatabaseRegistry registry;
    private final CancelRegistry cancelRegistry = new CancelRegistry();
    /** Identity given to a connection whose startup packet names no user; never a credential. */
    private final String defaultUser;
    /** Max bytes a single COPY FROM STDIN may accumulate before the engine refuses it. */
    private final long copyBufferLimitBytes;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    /** Serves loopback specifically, so an on-host client cannot be answered by anyone else. */
    private Channel serverChannelLoopback;
    /** Serves every interface, bound in every start next to the loopback socket. */
    private Channel serverChannel;

    /** Default COPY input bound: 64 MB, matching the historical hard-coded limit. */
    public static final long DEFAULT_COPY_BUFFER_LIMIT_BYTES = 64L * 1024 * 1024;

    public PgWireServer(DatabaseRegistry registry) {
        this(registry, "memgres", DEFAULT_COPY_BUFFER_LIMIT_BYTES);
    }

    public PgWireServer(DatabaseRegistry registry, String defaultUser) {
        this(registry, defaultUser, DEFAULT_COPY_BUFFER_LIMIT_BYTES);
    }

    public PgWireServer(DatabaseRegistry registry, String defaultUser, long copyBufferLimitBytes) {
        this.registry = registry;
        this.defaultUser = defaultUser == null || defaultUser.isEmpty() ? "memgres" : defaultUser;
        this.copyBufferLimitBytes = copyBufferLimitBytes > 0
                ? copyBufferLimitBytes : DEFAULT_COPY_BUFFER_LIMIT_BYTES;
    }

    /** The identity a connection runs as when its startup packet names no user. */
    public String defaultUser() { return defaultUser; }

    public int start(int port) {
        return start(null, port);
    }

    /**
     * 在指定地址上启动；{@code bindHost} 为空时保持"回环 + 通配"的原有行为。
     *
     * <p><b>为什么需要限定绑定地址：</b>本引擎没有任何形式的凭据，启动包里的用户名就是身份。
     * 作为独立服务使用时"远程客户端是部署契约的一部分"，但被 proxy 内嵌时（PG 转发代理的缓存库）
     * 客户完全没有理由把它暴露到局域网：实测从同网段任意机器可以直接 {@code select}、
     * {@code update}、甚至建表，等于把业务缓存库的读写权限开放给所有人。因此 proxy 装配时把
     * {@code cache.host} 一并传进来（出厂配置是 {@code 127.0.0.1}），只绑定该地址。</p>
     *
     * @param bindHost 绑定地址；null/空/通配表示沿用"回环 + 通配"双绑定
     * @param port     监听端口，0 表示随机
     * @return 实际监听端口
     */
    public int start(String bindHost, int port) {
        String host = (bindHost == null) ? "" : bindHost.trim();
        boolean wildcard = host.isEmpty() || BIND_ALL_INTERFACES.equals(host) || "::".equals(host);
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(0, new DeepStackThreadFactory());

        try {
            ServerBootstrap b = new ServerBootstrap();
            b.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(
                                    new PgWireDecoder(cancelRegistry),
                                    new PgWireHandler(registry, cancelRegistry, defaultUser,
                                            copyBufferLimitBytes)
                            );
                        }
                    })
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .option(ChannelOption.SO_BACKLOG, 1024)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    // PostgreSQL's wire traffic is many small messages (Parse/Bind/Execute,
                    // DataRow per row). Nagle's algorithm would hold a small packet until an
                    // ACK arrived, adding up to 40ms to each round trip on a LAN.
                    .childOption(ChannelOption.TCP_NODELAY, true);

            if (wildcard) {
                serverChannelLoopback = b.bind(BIND_LOOPBACK, port).sync().channel();
                int boundPort = ((InetSocketAddress) serverChannelLoopback.localAddress()).getPort();

                // The wildcard goes on the number loopback just proved free, in every start: remote
                // clients are part of the deployment contract. Binding it after the specific address
                // is what makes the pair airtight: the reverse order leaves the specific address open
                // for a stranger to take between the two binds.
                try {
                    serverChannel = b.bind(BIND_ALL_INTERFACES, boundPort).sync().channel();
                } catch (InterruptedException e) {
                    serverChannelLoopback.close().syncUninterruptibly();
                    serverChannelLoopback = null;
                    Thread.currentThread().interrupt();
                    throw e;
                } catch (Exception wildcardTaken) {
                    serverChannelLoopback.close().syncUninterruptibly();
                    serverChannelLoopback = null;
                    throw new RuntimeException("Failed to bind " + BIND_ALL_INTERFACES + ":" + boundPort
                            + " after loopback was taken; the port is held by another process", wildcardTaken);
                }

                LOG.info("PgWire server listening on {}:{} and {}:{}",
                        BIND_ALL_INTERFACES, boundPort, BIND_LOOPBACK, boundPort);
                return boundPort;
            }

            // 指定地址：只绑这一个套接字，不做通配。缓存库与 proxy 同机，不需要对外。
            try {
                serverChannel = b.bind(host, port).sync().channel();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception bindFailed) {
                // 必须把地址与端口写进消息：底层只给 "Address already in use"，没有端口号时
                // 运维无法判断是被谁占了、该改哪个配置项。
                throw new RuntimeException("缓存引擎无法监听 " + host + ":" + port
                        + "（端口已被占用或地址不可用）: " + bindFailed.getMessage(), bindFailed);
            }
            int boundPort = ((InetSocketAddress) serverChannel.localAddress()).getPort();
            LOG.info("PgWire server listening on {}:{} (bind restricted, remote clients refused)", host, boundPort);
            return boundPort;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Failed to start PgWire server", e);
        }
    }

    /**
     * Statements run on the worker thread that read them, so a worker's stack is the ceiling on
     * how deep a recursive PL/pgSQL call, view expansion or trigger chain can go. The platform
     * default is around a megabyte, which runs out after a couple of hundred PL/pgSQL frames —
     * far short of what PostgreSQL manages. Reserving a larger stack (address space, committed
     * only as it is used) puts the engine's own depth limits in charge instead.
     */
    private static final class DeepStackThreadFactory implements java.util.concurrent.ThreadFactory {
        private static final long STACK_BYTES = 32L * 1024 * 1024;
        private final java.util.concurrent.atomic.AtomicInteger seq =
                new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            // FastThreadLocalThread so Netty's thread-local fast path still applies.
            Thread t = new io.netty.util.concurrent.FastThreadLocalThread(
                    null, r, "memgres-pgwire-" + seq.incrementAndGet(), STACK_BYTES);
            t.setDaemon(false);
            return t;
        }
    }

    /**
     * Shuts the server down and waits for it to be down.
     *
     * <p>The wait is the point. Closing the listening channel and asking the event loops to
     * shut down returns immediately, leaving the port and the threads alive for a while; a
     * caller that starts another server right afterwards -- a test that runs one script per
     * server, for instance -- can then find the old socket still answering, or accumulate
     * thread pools faster than they retire. Closing synchronously makes {@code stop} mean
     * stopped.</p>
     */
    public void stop() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        if (serverChannelLoopback != null) {
            serverChannelLoopback.close().syncUninterruptibly();
            serverChannelLoopback = null;
        }
        if (workerGroup != null) {
            // Quiet period 0: every channel is already closed, so there is nothing left to wait
            // out; the timeout bounds how long an interrupted task may hold the shutdown up.
            workerGroup.shutdownGracefully(0, 2, java.util.concurrent.TimeUnit.SECONDS)
                    .syncUninterruptibly();
            workerGroup = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 2, java.util.concurrent.TimeUnit.SECONDS)
                    .syncUninterruptibly();
            bossGroup = null;
        }
    }
}
