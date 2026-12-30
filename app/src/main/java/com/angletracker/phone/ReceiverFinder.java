package com.angletracker.phone;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Finds the RotGS receiver by probing every host on the phone's Wi-Fi /24 subnet. */
final class ReceiverFinder {
    private static final int PORT = 8000;
    private static final int TIMEOUT_MS = 500;
    private static final int THREADS = 64;
    private static final byte[] IDENTITY = "rotgs-receiver".getBytes(StandardCharsets.US_ASCII);

    private ReceiverFinder() {}

    /** Blocks for a few seconds at most; returns the receiver's base URL, or null if none replied. */
    static String find(String lastHost) throws SocketException, InterruptedException {
        Set<String> hosts = candidates(lastHost);
        if (hosts.isEmpty()) return null;
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            ExecutorCompletionService<String> probes = new ExecutorCompletionService<>(pool);
            for (String host : hosts) probes.submit(() -> probe("http://" + host + ":" + PORT));
            for (int i = 0; i < hosts.size(); i++) {
                try {
                    String url = probes.take().get();
                    if (url != null) return url;
                } catch (ExecutionException ignored) {
                    // Nothing usable is listening on this host.
                }
            }
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    private static Set<String> candidates(String lastHost) throws SocketException {
        Set<String> hosts = new LinkedHashSet<>();
        if (lastHost != null) hosts.add(lastHost);
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            // Wi-Fi and hotspot only: never scan the mobile carrier's network.
            String name = network.getName();
            if (!name.startsWith("wlan") && !name.startsWith("swlan") && !name.startsWith("ap")) continue;
            for (InetAddress address : Collections.list(network.getInetAddresses())) {
                if (!(address instanceof Inet4Address)) continue;
                String ip = address.getHostAddress();
                String prefix = ip.substring(0, ip.lastIndexOf('.') + 1);
                for (int i = 1; i <= 254; i++) hosts.add(prefix + i);
            }
        }
        return hosts;
    }

    /** Port 8000 is common, so only an exact identity reply counts as a match. */
    private static String probe(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            if (connection.getResponseCode() != 200) return null;
            try (InputStream body = connection.getInputStream()) {
                for (byte expected : IDENTITY) if (body.read() != expected) return null;
                return body.read() == -1 ? url : null;
            }
        } finally {
            connection.disconnect();
        }
    }
}
