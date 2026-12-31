package com.sainaw.mm.board;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;

final class ShanVoiceDns {
    private static final long DNS_TIMEOUT_SECONDS = 5L;

    private ShanVoiceDns() { }

    static Dns create() {
        OkHttpClient dnsClient = new OkHttpClient.Builder()
                .connectTimeout(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build();

        List<Dns> resolvers = new ArrayList<>(3);
        addResolver(resolvers, dnsClient,
                "https://cloudflare-dns.com/dns-query",
                ipv4(1, 1, 1, 1), ipv4(1, 0, 0, 1));
        addResolver(resolvers, dnsClient,
                "https://dns.google/dns-query",
                ipv4(8, 8, 8, 8), ipv4(8, 8, 4, 4));
        addResolver(resolvers, dnsClient,
                "https://dns.quad9.net/dns-query",
                ipv4(9, 9, 9, 9), ipv4(149, 112, 112, 112));

        return hostname -> {
            UnknownHostException lastError = null;
            for (Dns resolver : resolvers) {
                try {
                    List<InetAddress> ipv4Only = filterIpv4(resolver.lookup(hostname));
                    if (!ipv4Only.isEmpty()) {
                        return ipv4Only;
                    }
                } catch (UnknownHostException e) {
                    lastError = e;
                } catch (RuntimeException e) {
                    UnknownHostException wrapped = new UnknownHostException(hostname);
                    wrapped.initCause(e);
                    lastError = wrapped;
                }
            }

            try {
                List<InetAddress> systemResult = Dns.SYSTEM.lookup(hostname);
                List<InetAddress> systemIpv4 = filterIpv4(systemResult);
                if (!systemIpv4.isEmpty()) {
                    return systemIpv4;
                }
                if (!systemResult.isEmpty()) {
                    return systemResult;
                }
            } catch (UnknownHostException e) {
                lastError = e;
            }

            if (lastError != null) {
                throw lastError;
            }
            throw new UnknownHostException("Unable to resolve host: " + hostname);
        };
    }

    private static void addResolver(List<Dns> target, OkHttpClient dnsClient,
                                    String url, InetAddress... bootstrapHosts) {
        List<InetAddress> validHosts = new ArrayList<>();
        if (bootstrapHosts != null) {
            for (InetAddress host : bootstrapHosts) {
                if (host != null) validHosts.add(host);
            }
        }
        DnsOverHttps.Builder builder = new DnsOverHttps.Builder()
                .client(dnsClient)
                .url(HttpUrl.get(url))
                .includeIPv6(false);
        if (!validHosts.isEmpty()) {
            builder.bootstrapDnsHosts(validHosts);
        }
        target.add(builder.build());
    }

    private static InetAddress ipv4(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static List<InetAddress> filterIpv4(List<InetAddress> addresses) {
        List<InetAddress> result = new ArrayList<>();
        if (addresses == null) return result;
        for (InetAddress addr : addresses) {
            if (addr instanceof Inet4Address) {
                result.add(addr);
            }
        }
        return result;
    }
}
