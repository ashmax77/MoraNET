package campusnet.client.discovery;

import campusnet.api.ServerInfo;
import campusnet.api.ServerLocator;
import campusnet.common.Protocol;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * UDP discovery client (Member 3).
 *
 * <p>Implements {@link ServerLocator} by sending {@code DISCOVER campusnet/1}
 * over UDP and listening for a unicast reply of the form {@code SERVER <chatPort> <filePort>}.
 *
 * <p>Targets:
 * <ol>
 *   <li>IPv4 global and directed broadcasts, plus {@code 127.0.0.1}</li>
 *   <li>IPv6 link-local multicast {@link Protocol#DISCOVERY_IPV6_MULTICAST}, plus {@code ::1}</li>
 * </ol>
 *
 * <p>Constructor signature is FROZEN — do not change.
 */
public class DiscoveryClient implements ServerLocator {

    private static final System.Logger LOG =
            System.getLogger(DiscoveryClient.class.getName());

    private static final String DISCOVER_REQUEST = "DISCOVER " + Protocol.VERSION;
    private static final String SERVER_PREFIX = "SERVER ";
    private static final int MAX_DATAGRAM_BYTES = 512;
    private static final int RECEIVE_BUFFER_SIZE = MAX_DATAGRAM_BYTES + 1;
    private static final int MAX_ATTEMPTS = 3;
    private static final long ATTEMPT_TIMEOUT_NS = 1_000_000_000L;

    private final int port;

    public DiscoveryClient(int port) {
        this.port = port;
    }

    @Override
    public Optional<ServerInfo> locate(Duration timeout) throws IOException {
        long deadlineNs = System.nanoTime() + timeout.toNanos();

        List<InetSocketAddress> ipv4Targets = collectIpv4Targets();
        List<InetSocketAddress> ipv6Targets = collectIpv6Targets();

        try (DatagramChannel ipv4 = DatagramChannel.open();
             DatagramChannel ipv6 = openIpv6Channel();
             Selector sel = Selector.open()) {

            ipv4.setOption(StandardSocketOptions.SO_BROADCAST, true);
            ipv4.configureBlocking(false);
            ipv4.bind(null);
            ipv4.register(sel, SelectionKey.OP_READ);

            if (ipv6 != null) {
                ipv6.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
                ipv6.configureBlocking(false);
                ipv6.bind(null);
                ipv6.register(sel, SelectionKey.OP_READ);
            }

            byte[] requestBytes = DISCOVER_REQUEST.getBytes(StandardCharsets.UTF_8);
            ByteBuffer recvBuf = ByteBuffer.allocate(RECEIVE_BUFFER_SIZE);

            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0) {
                    break;
                }

                long attemptTimeoutNs = Math.min(ATTEMPT_TIMEOUT_NS, remainingNs);
                LOG.log(System.Logger.Level.DEBUG,
                        "DiscoveryClient: attempt {0}/{1}, timeout {2} ms",
                        attempt, MAX_ATTEMPTS, attemptTimeoutNs / 1_000_000);

                sendToAllTargets(ipv4, requestBytes, ipv4Targets);
                if (ipv6 != null) {
                    sendToAllTargets(ipv6, requestBytes, ipv6Targets);
                }

                Optional<ServerInfo> result = waitForReply(sel, recvBuf, attemptTimeoutNs);
                if (result.isPresent()) {
                    return result;
                }
            }
        }

        LOG.log(System.Logger.Level.INFO,
                "DiscoveryClient: no server found after {0} attempts on port {1}",
                MAX_ATTEMPTS, port);
        return Optional.empty();
    }

    private static DatagramChannel openIpv6Channel() {
        try {
            return DatagramChannel.open(StandardProtocolFamily.INET6);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: IPv6 channel unavailable: {0}", e.getMessage());
            return null;
        }
    }

    private void sendToAllTargets(DatagramChannel ch,
                                  byte[] requestBytes,
                                  List<InetSocketAddress> targets) {
        for (InetSocketAddress target : targets) {
            try {
                ByteBuffer buf = ByteBuffer.wrap(requestBytes);
                ch.send(buf, target);
                LOG.log(System.Logger.Level.DEBUG,
                        "DiscoveryClient: sent DISCOVER to {0}", target);
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG,
                        "DiscoveryClient: could not send to {0}: {1}", target, e.getMessage());
            }
        }
    }

    private Optional<ServerInfo> waitForReply(Selector sel,
                                              ByteBuffer recvBuf,
                                              long attemptTimeoutNs) throws IOException {
        long attemptDeadlineNs = System.nanoTime() + attemptTimeoutNs;

        while (true) {
            long remainingNs = attemptDeadlineNs - System.nanoTime();
            if (remainingNs <= 0) {
                return Optional.empty();
            }

            long selectMs = Math.max(1L, remainingNs / 1_000_000);
            int ready = sel.select(selectMs);

            if (ready == 0) {
                if (System.nanoTime() >= attemptDeadlineNs) {
                    return Optional.empty();
                }
                continue;
            }

            Optional<ServerInfo> found = Optional.empty();
            // Remove each key via Iterator — never clear() while for-each is active.
            Iterator<SelectionKey> it = sel.selectedKeys().iterator();
            while (it.hasNext()) {
                SelectionKey key = it.next();
                it.remove();
                if (!key.isReadable()) {
                    continue;
                }
                DatagramChannel ch = (DatagramChannel) key.channel();
                recvBuf.clear();
                SocketAddress srcAddr = ch.receive(recvBuf);
                if (srcAddr == null) {
                    continue;
                }

                recvBuf.flip();
                int received = recvBuf.limit();
                if (received > MAX_DATAGRAM_BYTES) {
                    LOG.log(System.Logger.Level.DEBUG,
                            "DiscoveryClient: oversized datagram ({0} bytes) from {1}, ignored",
                            received, srcAddr);
                    continue;
                }

                byte[] bytes = new byte[received];
                recvBuf.get(bytes);
                String text = new String(bytes, StandardCharsets.UTF_8).trim();

                Optional<ServerInfo> parsed = parseReply(text, srcAddr);
                if (parsed.isPresent()) {
                    found = parsed;
                    break;
                }
            }
            sel.selectedKeys().clear();
            if (found.isPresent()) {
                return found;
            }
        }
    }

    private Optional<ServerInfo> parseReply(String text, SocketAddress srcAddr) {
        if (!text.startsWith(SERVER_PREFIX)) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: unexpected reply text: '{0}', ignored", text);
            return Optional.empty();
        }

        String[] parts = text.substring(SERVER_PREFIX.length()).trim().split("\\s+");
        if (parts.length != 2) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: malformed reply (wrong token count): '{0}'", text);
            return Optional.empty();
        }

        int chatPort;
        int filePort;
        try {
            chatPort = Integer.parseInt(parts[0]);
            filePort = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: non-numeric port in reply: '{0}'", text);
            return Optional.empty();
        }

        if (!isValidPort(chatPort) || !isValidPort(filePort)) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: out-of-range port in reply: '{0}'", text);
            return Optional.empty();
        }

        if (!(srcAddr instanceof InetSocketAddress inetSrc)) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: non-InetSocketAddress source: {0}", srcAddr);
            return Optional.empty();
        }

        InetAddress address = inetSrc.getAddress();
        if (address == null) {
            return Optional.empty();
        }

        // Keep zone id for link-local IPv6 so TCP connect can use the same scope.
        String host = address.getHostAddress();

        LOG.log(System.Logger.Level.INFO,
                "DiscoveryClient: discovered server at {0} chatPort={1} filePort={2}",
                host, chatPort, filePort);

        return Optional.of(new ServerInfo(host, chatPort, filePort));
    }

    private List<InetSocketAddress> collectIpv4Targets() {
        List<InetSocketAddress> targets = new ArrayList<>();

        try {
            targets.add(new InetSocketAddress(
                    InetAddress.getByName("255.255.255.255"), port));
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: could not resolve 255.255.255.255: {0}", e.getMessage());
        }

        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            if (nics != null) {
                while (nics.hasMoreElements()) {
                    NetworkInterface nic = nics.nextElement();
                    try {
                        if (!nic.isUp() || nic.isLoopback()) {
                            continue;
                        }
                        for (InterfaceAddress ia : nic.getInterfaceAddresses()) {
                            InetAddress broadcast = ia.getBroadcast();
                            if (broadcast instanceof Inet4Address) {
                                targets.add(new InetSocketAddress(broadcast, port));
                                LOG.log(System.Logger.Level.DEBUG,
                                        "DiscoveryClient: added directed broadcast {0} from {1}",
                                        broadcast, nic.getName());
                            }
                        }
                    } catch (IOException e) {
                        LOG.log(System.Logger.Level.DEBUG,
                                "DiscoveryClient: error inspecting NIC {0}: {1}",
                                nic.getName(), e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "DiscoveryClient: could not enumerate network interfaces: {0}",
                    e.getMessage());
        }

        try {
            targets.add(new InetSocketAddress(
                    InetAddress.getByName("127.0.0.1"), port));
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: could not resolve 127.0.0.1: {0}", e.getMessage());
        }

        return targets;
    }

    private List<InetSocketAddress> collectIpv6Targets() {
        List<InetSocketAddress> targets = new ArrayList<>();

        try {
            InetAddress group = InetAddress.getByName(Protocol.DISCOVERY_IPV6_MULTICAST);
            targets.add(new InetSocketAddress(group, port));
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: could not resolve IPv6 multicast group: {0}", e.getMessage());
        }

        try {
            targets.add(new InetSocketAddress(InetAddress.getByName("::1"), port));
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: could not resolve ::1: {0}", e.getMessage());
        }

        // Also probe scoped link-local multicast via each IPv6-capable NIC name where useful.
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            if (nics != null) {
                while (nics.hasMoreElements()) {
                    NetworkInterface nic = nics.nextElement();
                    try {
                        if (!nic.isUp() || !nic.supportsMulticast()) {
                            continue;
                        }
                        boolean hasV6 = false;
                        Enumeration<InetAddress> addrs = nic.getInetAddresses();
                        while (addrs.hasMoreElements()) {
                            if (addrs.nextElement() instanceof Inet6Address) {
                                hasV6 = true;
                                break;
                            }
                        }
                        if (hasV6) {
                            InetAddress scoped = Inet6Address.getByAddress(
                                    Protocol.DISCOVERY_IPV6_MULTICAST,
                                    InetAddress.getByName(Protocol.DISCOVERY_IPV6_MULTICAST).getAddress(),
                                    nic);
                            targets.add(new InetSocketAddress(scoped, port));
                        }
                    } catch (IOException e) {
                        LOG.log(System.Logger.Level.DEBUG,
                                "DiscoveryClient: IPv6 NIC {0} skipped: {1}",
                                nic.getName(), e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    "DiscoveryClient: IPv6 interface scan failed: {0}", e.getMessage());
        }

        return targets;
    }

    private static boolean isValidPort(int p) {
        return p >= 1 && p <= 65535;
    }
}
