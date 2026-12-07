package com.haodaone.attendance.passkey;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;

/** Matches a client IP against "1.2.3.4, 10.0.0.0/8, 2001:db8::/32" style lists (office network check). */
public final class NetworkMatcher {

    private NetworkMatcher() { }

    public static boolean isBlank(String networks) {
        return networks == null || networks.isBlank();
    }

    public static boolean matches(String clientIp, String networks) {
        if (isBlank(networks)) return true;
        if (clientIp == null || clientIp.isBlank()) return false;
        InetAddress client = parse(clientIp.trim());
        if (client == null) return false;
        for (String raw : networks.split("[,\\s]+")) {
            String entry = raw.trim();
            if (entry.isEmpty()) continue;
            if (inRange(client, entry)) return true;
        }
        return false;
    }

    /** Rejects values that are not an IP or a CIDR range, so a typo does not silently lock everyone out. */
    public static String normalize(String networks) {
        if (isBlank(networks)) return null;
        StringBuilder out = new StringBuilder();
        for (String raw : networks.split("[,\\s]+")) {
            String entry = raw.trim();
            if (entry.isEmpty()) continue;
            String[] parts = entry.split("/", 2);
            InetAddress address = parse(parts[0]);
            if (address == null) throw new IllegalArgumentException(entry);
            if (parts.length == 2) {
                int bits;
                try { bits = Integer.parseInt(parts[1]); } catch (NumberFormatException ex) { throw new IllegalArgumentException(entry); }
                if (bits < 0 || bits > address.getAddress().length * 8) throw new IllegalArgumentException(entry);
            }
            if (out.length() > 0) out.append(", ");
            out.append(entry);
        }
        return out.length() == 0 ? null : out.toString();
    }

    private static boolean inRange(InetAddress client, String entry) {
        String[] parts = entry.split("/", 2);
        InetAddress network = parse(parts[0]);
        if (network == null || network.getAddress().length != client.getAddress().length) return false;
        int totalBits = client.getAddress().length * 8;
        int bits = totalBits;
        if (parts.length == 2) {
            try { bits = Integer.parseInt(parts[1]); } catch (NumberFormatException ex) { return false; }
            if (bits < 0 || bits > totalBits) return false;
        }
        if (bits == 0) return true;
        BigInteger mask = BigInteger.ONE.shiftLeft(totalBits).subtract(BigInteger.ONE)
                .shiftRight(totalBits - bits).shiftLeft(totalBits - bits);
        BigInteger a = new BigInteger(1, client.getAddress()).and(mask);
        BigInteger b = new BigInteger(1, network.getAddress()).and(mask);
        return a.equals(b);
    }

    /** Literal IPs only: never resolves host names (no DNS lookups). */
    private static InetAddress parse(String value) {
        if (value == null || value.isBlank() || !value.matches("[0-9a-fA-F:.]+")) return null;
        try {
            return InetAddress.getByName(value);
        } catch (UnknownHostException ex) {
            return null;
        }
    }
}
