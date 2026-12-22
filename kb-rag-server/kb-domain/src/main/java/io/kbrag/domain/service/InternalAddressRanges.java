package io.kbrag.domain.service;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;

/**
 * 不应由用户提交的地址触达的网段。
 *
 * <p>{@link InetAddress} 自带的判断只覆盖回环、RFC1918、链路本地和组播，缺少运营商级 NAT、IPv6 唯一本地
 * 地址等同样属于内网的网段，因此在它之上补一张表。
 *
 * @author owlzhangfq@gmail.com
 */
final class InternalAddressRanges {

    private static final int BITS_PER_BYTE = 8;
    private static final int IPV4_LENGTH = 4;

    private static final List<Range> INTERNAL = List.of(
            Range.of("0.0.0.0", 8),
            // 运营商级 NAT，云厂商也用它承载内部服务。
            Range.of("100.64.0.0", 10),
            Range.of("192.0.0.0", 24),
            Range.of("198.18.0.0", 15),
            // 保留地址与广播地址。
            Range.of("240.0.0.0", 4),
            // IPv6 唯一本地地址，相当于 IPv6 的 RFC1918。
            Range.of("fc00::", 7));

    /** 链路本地网段整体按元数据处理：多家云厂商的元数据端点都在这个网段里。 */
    private static final List<Range> CLOUD_METADATA = List.of(
            Range.of("169.254.0.0", 16),
            Range.of("100.100.100.200", 32),
            Range.of("fd00:ec2::254", 128));

    /** 内嵌 IPv4 地址的 IPv6 网段，以及 IPv4 部分的起始字节。 */
    private static final List<Embedding> IPV4_EMBEDDINGS = List.of(
            new Embedding(Range.of("64:ff9b::", 96), 12),
            new Embedding(Range.of("2002::", 16), 2),
            new Embedding(Range.of("::", 96), 12));

    private InternalAddressRanges() {
    }

    static boolean isInternal(InetAddress address) {
        InetAddress effective = unwrap(address);
        return effective.isLoopbackAddress()
                || effective.isSiteLocalAddress()
                || effective.isLinkLocalAddress()
                || effective.isMulticastAddress()
                || effective.isAnyLocalAddress()
                || INTERNAL.stream().anyMatch(range -> range.contains(effective));
    }

    static boolean isCloudMetadata(InetAddress address) {
        InetAddress effective = unwrap(address);
        return CLOUD_METADATA.stream().anyMatch(range -> range.contains(effective));
    }

    /**
     * 取出 IPv6 地址里内嵌的 IPv4 地址。
     *
     * <p>NAT64 和 6to4 会把 {@code 64:ff9b::7f00:1} 这样的地址最终送到 127.0.0.1。这里解包后再判断，而不是
     * 整段拒绝，因为纯 IPv6 网络访问普通公网站点也会得到 NAT64 地址。
     */
    private static InetAddress unwrap(InetAddress address) {
        if (!(address instanceof Inet6Address) || address.isLoopbackAddress() || address.isAnyLocalAddress()) {
            return address;
        }
        for (Embedding embedding : IPV4_EMBEDDINGS) {
            if (embedding.range().contains(address)) {
                byte[] bytes = address.getAddress();
                return fromBytes(Arrays.copyOfRange(bytes, embedding.offset(), embedding.offset() + IPV4_LENGTH));
            }
        }
        return address;
    }

    private static InetAddress fromBytes(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("illegal address length: " + bytes.length, e);
        }
    }

    private record Embedding(Range range, int offset) {
    }

    private record Range(byte[] network, int prefixLength) {

        /** 只接受地址字面量，因此不会触发 DNS 查询。 */
        static Range of(String literal, int prefixLength) {
            try {
                return new Range(InetAddress.getByName(literal).getAddress(), prefixLength);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("illegal address literal: " + literal, e);
            }
        }

        boolean contains(InetAddress address) {
            byte[] candidate = address.getAddress();
            if (candidate.length != network.length) {
                return false;
            }
            int fullBytes = prefixLength / BITS_PER_BYTE;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            int remainingBits = prefixLength % BITS_PER_BYTE;
            if (remainingBits == 0) {
                return true;
            }
            int mask = 0xFF << (BITS_PER_BYTE - remainingBits);
            return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
