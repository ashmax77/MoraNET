package campusnet.server.discovery;

import campusnet.api.ServerContext;
import campusnet.api.Service;
import campusnet.common.Protocol;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.MembershipKey;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * UDP LAN discovery service (Member 3).
 *
 * <p>Binds a {@link DatagramChannel} to {@code discovery.port} (default 8888) and
 * answers the exact discovery request {@code DISCOVER campusnet/1} with
 * {@code SERVER <chatPort> <filePort>} unicast back to the sender.
 *
 * <p>IPv4 clients use broadcast/unicast to the primary channel. When the platform
 * supports it, an IPv6 channel also binds the same port, joins
 * {@link Protocol#DISCOVERY_IPV6_MULTICAST}, and answers the same protocol.
 *
 * <p>Constructor signature is FROZEN — do not change.
 */
public class DiscoveryService implements Service {

    private static final System.Logger LOG =
            System.getLogger(DiscoveryService.class.getName());

    /** Maximum UDP discovery datagram size as per Section 5.3. */
    private static final int MAX_DATAGRAM_BYTES = 512;

    /** Buffer is one byte larger so we can detect oversized datagrams. */
    private static final int RECEIVE_BUFFER_SIZE = MAX_DATAGRAM_BYTES + 1;

    /** Exact discovery request text that must match. */
    private static final String DISCOVER_REQUEST = "DISCOVER " + Protocol.VERSION;

    /** Maximum replies allowed per source address per second. */
    private static final int MAX_REPLIES_PER_SECOND = 10;

    private final ServerContext ctx;
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    /** Guarded by rateLimiterLock. */
    private final Map<InetAddress, RateBucket> rateLimiter = new LinkedHashMap<>(64, 0.75f, true);
    private final Object rateLimiterLock = new Object();

    private volatile DatagramChannel channel;
    private volatile DatagramChannel ipv6Channel;
    private volatile Thread discoveryThread;
    private volatile Thread ipv6Thread;
    /** Guarded by {@link #membershipLock}. */
    private final List<MembershipKey> membershipKeys = new ArrayList<>();
    private final Object membershipLock = new Object();
    /**
     * Serializes IPv6 publish vs {@link #stop()} so a side-channel thread is never
     * left running without being stored for join, or stored after stop already finished.
     */
    private final Object lifecycleLock = new Object();
    private volatile int boundPort;

    /**
     * Creates a new DiscoveryService backed by the given server context.
     *
     * @param ctx the shared server context (config, registry, auth, tokens)
     */
    public DiscoveryService(ServerContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public String name() {
        return "discovery";
    }

    /**
     * Binds the UDP channels and starts receive threads.
     * Blocks until the primary receive loop has entered its first {@code receive()} call.
     *
     * @throws IOException if the primary channel cannot be opened/bound or the thread fails to start
     */
    @Override
    public void start() throws IOException {
        int configuredPort = ctx.config().getInt("discovery.port", Protocol.DEFAULT_DISCOVERY_PORT);

        DatagramChannel ch = DatagramChannel.open();
        ch.setOption(StandardSocketOptions.SO_REUSEADDR, true);
        ch.bind(new InetSocketAddress(configuredPort));

        this.channel = ch;
        this.boundPort = ((InetSocketAddress) ch.getLocalAddress()).getPort();

        CountDownLatch ready = new CountDownLatch(1);

        Thread t = new Thread(() -> receiveLoop(ch, ready, "discovery-service"), "discovery-service");
        t.setDaemon(true);
        this.discoveryThread = t;
        t.start();

        try {
            if (!ready.await(2, TimeUnit.SECONDS)) {
                throw new IOException("DiscoveryService: receive loop did not start within 2 seconds");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("DiscoveryService: interrupted while waiting for receive loop", ie);
        }

        startIpv6SideChannel(this.boundPort);

        LOG.log(System.Logger.Level.INFO,
                "DiscoveryService started on UDP port {0}", boundPort);
    }

    /**
     * Best-effort IPv6 multicast listener on the same UDP port.
     * Failures are logged and ignored so IPv4 discovery keeps working.
     * Any channel or membership created before a failed publish is released in {@code finally}.
     */
    private void startIpv6SideChannel(int port) {
        DatagramChannel v6 = null;
        List<MembershipKey> joined = new ArrayList<>();
        Thread t = null;
        boolean published = false;
        try {
            v6 = DatagramChannel.open(StandardProtocolFamily.INET6);
            v6.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            v6.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
            v6.bind(new InetSocketAddress(InetAddress.getByName("::"), port));

            InetAddress group = InetAddress.getByName(Protocol.DISCOVERY_IPV6_MULTICAST);
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            if (nics != null) {
                while (nics.hasMoreElements()) {
                    NetworkInterface nic = nics.nextElement();
                    try {
                        if (!nic.isUp() || !nic.supportsMulticast()) {
                            continue;
                        }
                        if (!hasIpv6Address(nic)) {
                            continue;
                        }
                        MembershipKey key = v6.join(group, nic);
                        joined.add(key);
                        LOG.log(System.Logger.Level.DEBUG,
                                "DiscoveryService: joined {0} on {1}", group, nic.getName());
                    } catch (IOException e) {
                        LOG.log(System.Logger.Level.DEBUG,
                                "DiscoveryService: could not join IPv6 multicast on {0}: {1}",
                                nic.getName(), e.getMessage());
                    }
                }
            }

            CountDownLatch ready = new CountDownLatch(1);
            DatagramChannel receiveChannel = v6;
            t = new Thread(
                    () -> receiveLoop(receiveChannel, ready, "discovery-service-ipv6"),
                    "discovery-service-ipv6");
            t.setDaemon(true);
            t.start();

            if (!ready.await(2, TimeUnit.SECONDS)) {
                throw new IOException(
                        "DiscoveryService: IPv6 receive loop did not start within 2 seconds");
            }

            synchronized (lifecycleLock) {
                if (stopped.get()) {
                    // stop() already ran (or is running after the CAS); do not publish.
                    // finally releases local channel/memberships and joins this thread.
                    return;
                }
                synchronized (membershipLock) {
                    membershipKeys.addAll(joined);
                }
                this.ipv6Channel = v6;
                this.ipv6Thread = t;
                published = true;
            }
            LOG.log(System.Logger.Level.INFO,
                    "DiscoveryService IPv6 multicast listening on {0} port {1}",
                    Protocol.DISCOVERY_IPV6_MULTICAST, port);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            LOG.log(System.Logger.Level.WARNING,
                    "DiscoveryService: interrupted while starting IPv6 side channel");
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "DiscoveryService: IPv6 discovery unavailable: {0}", e.getMessage());
        } finally {
            if (!published) {
                if (t != null) {
                    t.interrupt();
                }
                dropMembershipKeys(joined);
                closeQuietly(v6);
                joinQuietly(t);
            }
        }
    }

    private static boolean hasIpv6Address(NetworkInterface nic) throws SocketException {
        Enumeration<InetAddress> addrs = nic.getInetAddresses();
        while (addrs.hasMoreElements()) {
            if (addrs.nextElement() instanceof Inet6Address) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void stop() {
        List<MembershipKey> keysToDrop;
        DatagramChannel v4;
        DatagramChannel v6;
        Thread t4;
        Thread t6;
        synchronized (lifecycleLock) {
            if (!stopped.compareAndSet(false, true)) {
                return;
            }
            synchronized (membershipLock) {
                keysToDrop = new ArrayList<>(membershipKeys);
                membershipKeys.clear();
            }
            v4 = channel;
            v6 = ipv6Channel;
            t4 = discoveryThread;
            t6 = ipv6Thread;
        }
        dropMembershipKeys(keysToDrop);
        closeQuietly(v4);
        closeQuietly(v6);
        joinQuietly(t4);
        joinQuietly(t6);
        LOG.log(System.Logger.Level.INFO, "DiscoveryService stopped.");
    }

    private static void dropMembershipKeys(List<MembershipKey> keys) {
        for (MembershipKey key : keys) {
            try {
                key.drop();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
    }

    private static void closeQuietly(DatagramChannel ch) {
        if (ch == null) {
            return;
        }
        try {
            ch.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "DiscoveryService: error closing channel during stop: {0}", e.getMessage());
        }
    }

    private static void joinQuietly(Thread t) {
        if (t == null) {
            return;
        }
        t.interrupt();
        try {
            t.join(1_000);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public int localPort() {
        return boundPort;
    }

    private void receiveLoop(DatagramChannel ch, CountDownLatch ready, String label) {
        ByteBuffer buf = ByteBuffer.allocate(RECEIVE_BUFFER_SIZE);

        boolean signalled = false;
        while (!stopped.get()) {
            buf.clear();

            if (!signalled) {
                ready.countDown();
                signalled = true;
            }

            SocketAddress sender;
            try {
                sender = ch.receive(buf);
            } catch (ClosedChannelException e) {
                break;
            } catch (IOException e) {
                if (!stopped.get()) {
                    LOG.log(System.Logger.Level.WARNING,
                            "{0}: I/O error in receive loop: {1}", label, e.getMessage());
                }
                break;
            }

            if (sender == null) {
                continue;
            }

            handleDatagram(ch, buf, sender);
        }

        LOG.log(System.Logger.Level.INFO, "{0} receive loop exited.", label);
    }

    private void handleDatagram(DatagramChannel replyChannel, ByteBuffer buf, SocketAddress sender) {
        buf.flip();
        int received = buf.limit();

        if (received > MAX_DATAGRAM_BYTES) {
            return;
        }

        byte[] bytes = new byte[received];
        buf.get(bytes);
        String text = new String(bytes, StandardCharsets.UTF_8).trim();

        if (!DISCOVER_REQUEST.equals(text)) {
            return;
        }

        if (!(sender instanceof InetSocketAddress inetSender)) {
            return;
        }
        InetAddress sourceIp = inetSender.getAddress();

        if (!allowReply(sourceIp)) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryService: rate limit exceeded for {0}, dropping reply", sourceIp);
            return;
        }

        int chatPort = ctx.config().getInt("chat.port", Protocol.DEFAULT_CHAT_PORT);
        int filePort = ctx.config().getInt("file.port", Protocol.DEFAULT_FILE_PORT);

        String response = "SERVER " + chatPort + " " + filePort;
        byte[] responseBytes = response.getBytes(StandardCharsets.UTF_8);

        try {
            replyChannel.send(ByteBuffer.wrap(responseBytes), sender);
            LOG.log(System.Logger.Level.INFO,
                    "DiscoveryService: answered {0} -> {1}", sender, response);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "DiscoveryService: failed to send reply to {0}: {1}", sender, e.getMessage());
        }
    }

    private boolean allowReply(InetAddress source) {
        long nowNs = System.nanoTime();
        long windowNs = 1_000_000_000L;
        int maxTracked = 1024;

        synchronized (rateLimiterLock) {
            Iterator<Map.Entry<InetAddress, RateBucket>> it = rateLimiter.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<InetAddress, RateBucket> entry = it.next();
                if (nowNs - entry.getValue().windowStartNs > windowNs) {
                    it.remove();
                }
            }

            if (!rateLimiter.containsKey(source) && rateLimiter.size() >= maxTracked) {
                rateLimiter.remove(rateLimiter.keySet().iterator().next());
            }

            RateBucket bucket = rateLimiter.get(source);
            if (bucket == null || nowNs - bucket.windowStartNs > windowNs) {
                rateLimiter.put(source, new RateBucket(nowNs, 1));
                return true;
            }
            if (bucket.count < MAX_REPLIES_PER_SECOND) {
                bucket.count++;
                return true;
            }
            return false;
        }
    }

    private static final class RateBucket {
        long windowStartNs;
        int count;

        RateBucket(long windowStartNs, int count) {
            this.windowStartNs = windowStartNs;
            this.count = count;
        }
    }
}
