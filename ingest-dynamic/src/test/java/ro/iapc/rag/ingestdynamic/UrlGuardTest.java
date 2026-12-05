package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Story 2 Task 4: address, scheme and allowlist controls. No test here asks real DNS. */
class UrlGuardTest {

    private static UrlGuard guard(Map<String, String> dns) {
        return new UrlGuard(
                TestProperties.defaults()
                        .domains(dns.keySet().toArray(String[]::new))
                        .build(),
                host -> {
                    String ip = dns.get(host.toLowerCase());
                    if (ip == null) {
                        throw new UnknownHostException(host);
                    }
                    String[] ips = ip.split(",");
                    InetAddress[] out = new InetAddress[ips.length];
                    for (int i = 0; i < ips.length; i++) {
                        out[i] = InetAddress.getByName(ips[i]);
                    }
                    return out;
                });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "127.0.0.1",
                "127.8.9.10",
                "0.0.0.0",
                "10.0.0.5",
                "172.16.0.1",
                "172.31.255.254",
                "192.168.1.1",
                "169.254.169.254",
                "169.254.0.1",
                "100.64.0.1",
                "224.0.0.1",
                "255.255.255.255",
                "::",
                "::1",
                "fe80::1",
                "fc00::1",
                "fd00:ec2::254",
                "ff02::1",
                "::ffff:127.0.0.1",
                "::ffff:169.254.169.254",
                "::ffff:10.0.0.1",
                "64:ff9b::a9fe:a9fe"
            })
    void blocksLoopbackPrivateLinkLocalAndMetadataAddresses(String ip) throws Exception {
        assertThat(UrlGuard.isBlocked(InetAddress.getByName(ip))).as(ip).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"93.184.216.34", "140.82.112.3", "172.32.0.1", "100.128.0.1", "2606:4700::6810:84e5"})
    void allowsPublicAddresses(String ip) throws Exception {
        assertThat(UrlGuard.isBlocked(InetAddress.getByName(ip))).as(ip).isFalse();
    }

    @Test
    void allowsAnHttpsUrlOnTheAllowlist() {
        URI url = URI.create("https://docs.example.org/page");
        assertThat(guard(Map.of("docs.example.org", "93.184.216.34")).checkUrl(url))
                .isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://docs.example.org/page",
                "ftp://docs.example.org/file",
                "file:///etc/passwd",
                "gopher://docs.example.org/",
                "https://evil.example.com/",
                "https://docs.example.org.evil.com/",
                "https://127.0.0.1/",
                "https://169.254.169.254/latest/meta-data/",
                "https://[::1]/",
                "https://2130706433/",
                "https://0x7f.1/",
                "https://localhost/",
                "https://user:pass@docs.example.org/",
                "/relative/path"
            })
    void refusesUrlsOutsideTheRules(String url) {
        UrlGuard guard = guard(Map.of("docs.example.org", "93.184.216.34"));
        assertThatThrownBy(() -> guard.checkUrl(URI.create(url))).isInstanceOf(BlockedUrlException.class);
    }

    @Test
    void httpIsAllowedOnlyWhenHttpsOnlyIsOff() {
        UrlGuard relaxed = new UrlGuard(
                TestProperties.defaults()
                        .httpsOnly(false)
                        .domains("docs.example.org")
                        .build(),
                host -> new InetAddress[0]);
        assertThat(relaxed.checkUrl(URI.create("http://docs.example.org/"))).isNotNull();
    }

    @Test
    void refusesAnAllowedHostThatResolvesToAPrivateAddress() {
        UrlGuard guard = guard(Map.of("docs.example.org", "10.1.2.3"));
        assertThatThrownBy(() -> guard.resolve("docs.example.org"))
                .isInstanceOf(BlockedUrlException.class)
                .hasMessageContaining("10.1.2.3");
    }

    @Test
    void refusesTheWholeHostWhenOneOfItsAddressesIsBlocked() {
        UrlGuard guard = guard(Map.of("docs.example.org", "93.184.216.34,169.254.169.254"));
        assertThatThrownBy(() -> guard.resolve("docs.example.org")).isInstanceOf(BlockedUrlException.class);
    }

    @Test
    void returnsTheCheckedAddressesForTheConnection() throws Exception {
        UrlGuard guard = guard(Map.of("docs.example.org", "93.184.216.34"));
        assertThat(guard.resolve("docs.example.org")).containsExactly(InetAddress.getByName("93.184.216.34"));
    }

    @Test
    void refusesToResolveAHostOffTheAllowlist() {
        UrlGuard guard = guard(Map.of("docs.example.org", "93.184.216.34"));
        assertThatThrownBy(() -> guard.resolve("metadata.google.internal")).isInstanceOf(BlockedUrlException.class);
    }

    @Test
    void privateAddressesPassOnlyWhenBlockingIsOff() throws Exception {
        UrlGuard open = new UrlGuard(
                TestProperties.defaults()
                        .blockPrivate(false)
                        .domains("docs.example.org")
                        .build(),
                host -> new InetAddress[] {InetAddress.getByName("10.1.2.3")});
        assertThat(open.resolve("docs.example.org")).hasSize(1);
    }
}
