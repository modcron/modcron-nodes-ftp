// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static com.modcron.nodes.ftp.Nodes.cfg;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** The TLS of FTPS: the JDK's trust, one trusted certificate by fingerprint, and the words of each refusal. */
class TlsTest {
  static final Duration WAIT = Duration.ofSeconds(30);

  static String colons(String hex) {
    return HexFormat.ofDelimiter(":").withUpperCase().formatHex(HexFormat.of().parseHex(hex));
  }

  String listError(FtpService svc) {
    try (NodeHarness h = Nodes.of(FtpList.class, svc, cfg("path", "/"))) {
      h.send("{}");
      return h.nextError().error().what();
    }
  }

  void listWorks(FtpService svc) {
    try (NodeHarness h = Nodes.of(FtpList.class, svc, cfg("path", "/"))) {
      h.send("{}");
      h.next("out", WAIT);
    }
  }

  @Test
  void aCertificateNoAuthorityVouchesForIsRefusedAndItsFingerprintIsGiven() throws Exception {
    for (String mode : new String[] {Settings.EXPLICIT, Settings.IMPLICIT}) {
      try (TestServer s = new TestServer(mode)) {
        String what = listError(s.service());
        assertThat(what).contains("the server's certificate is not trusted").contains("SHA-256 fingerprint is " + colons(s.fingerprint)).contains("Trusted certificate");
        assertThat(what).doesNotContain(TestServer.PASSWORD);
      }
    }
  }

  @Test
  void theOneTrustedCertificateIsAcceptedWhateverWayItsFingerprintIsWritten() throws Exception {
    try (TestServer s = new TestServer(Settings.EXPLICIT)) {
      for (String spelled : new String[] {s.fingerprint, colons(s.fingerprint), colons(s.fingerprint).toLowerCase(), "SHA256:" + colons(s.fingerprint), " " + s.fingerprint + " "}) {
        listWorks(s.service(TestServer.PASSWORD, spelled));
      }
    }
  }

  @Test
  void aDifferentFingerprintIsRefusedAndSaysItIsNotTheOneTheServiceNames() throws Exception {
    try (TestServer s = new TestServer(Settings.EXPLICIT)) {
      String other = TestServer.Keys.other().fingerprint();
      String what = listError(s.service(TestServer.PASSWORD, other));
      assertThat(what).contains("is not the Trusted certificate the service names").contains(colons(s.fingerprint));
    }
  }

  @Test
  void theJdksTrustIsUsedWhenNoFingerprintIsGiven() throws Exception {
    try (TestServer s = new TestServer(Settings.EXPLICIT)) {
      String type = System.getProperty("javax.net.ssl.trustStoreType");
      System.setProperty("javax.net.ssl.trustStore", TestServer.Keys.server().file().toString());
      System.setProperty("javax.net.ssl.trustStorePassword", TestServer.Keys.PASSWORD);
      System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
      try {
        listWorks(s.service());
      } finally {
        System.clearProperty("javax.net.ssl.trustStore");
        System.clearProperty("javax.net.ssl.trustStorePassword");
        if (type == null) System.clearProperty("javax.net.ssl.trustStoreType");
        else System.setProperty("javax.net.ssl.trustStoreType", type);
      }
    }
  }

  @Test
  void aCertificateTheJdkTrustsButForAnotherNameIsRefused() throws Exception {
    TestServer.Keys.Store elsewhere = TestServer.Keys.other();
    try (TestServer s = new TestServer(Settings.EXPLICIT, TestServer.tempFolder("ftp-home"), elsewhere)) {
      System.setProperty("javax.net.ssl.trustStore", elsewhere.file().toString());
      System.setProperty("javax.net.ssl.trustStorePassword", TestServer.Keys.PASSWORD);
      System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
      try {
        String what = listError(s.service());
        assertThat(what).contains("not trusted").contains("127.0.0.1");
        // naming the certificate by its fingerprint is the way to accept it
        listWorks(s.service(TestServer.PASSWORD, elsewhere.fingerprint()));
      } finally {
        System.clearProperty("javax.net.ssl.trustStore");
        System.clearProperty("javax.net.ssl.trustStorePassword");
        System.clearProperty("javax.net.ssl.trustStoreType");
      }
    }
  }

  @Test
  void theWrongModeForThePortIsSaidInWords() throws Exception {
    try (TestServer s = new TestServer(Settings.IMPLICIT)) {
      String what = listError(new FtpService("127.0.0.1", s.port, "alice", "x", Settings.EXPLICIT, 5, 5, null, s.fingerprint));
      assertThat(what).contains("Could not connect to 127.0.0.1:" + s.port).contains("silent for 5 s").contains("set Mode to implicit FTPS");
    }
    try (Stub plain = new Stub()) {
      String what = listError(new FtpService("127.0.0.1", plain.port(), "u", "x", Settings.IMPLICIT, 5, 5, null, null));
      assertThat(what).contains("the TLS handshake failed").contains("Is Mode right for port " + plain.port());
    }
  }

  @Test
  void aBadFingerprintIsAnErrorAtStartInWords() throws Exception {
    try (TestServer s = new TestServer(Settings.EXPLICIT)) {
      String what = listError(s.service(TestServer.PASSWORD, "12:34"));
      assertThat(what).contains("Trusted certificate is not a SHA-256 fingerprint");
    }
  }

  @Test
  void plainFtpWarnsInTheNodeLogEveryTimeANodeStarts() throws Exception {
    try (TestServer s = new TestServer(Settings.PLAIN)) {
      Files.writeString(s.home.resolve("p.txt"), "plain");
      try (NodeHarness h = Nodes.of(FtpList.class, s.service(), cfg("path", "/"))) {
        h.send("{}");
        h.next("out", WAIT); // the node has started by now
        assertThat(h.logLines().toString()).contains("Plain FTP: the password and every file travel unencrypted").contains("127.0.0.1:" + s.port);
      }
    }
  }

  @Test
  void normalisingAFingerprint() {
    assertThat(Tls.normalise("AB:cd:EF")).isEqualTo("abcdef");
    assertThat(Tls.normalise(null)).isEmpty();
    assertThat(Tls.valid("")).isTrue();
    assertThat(Tls.valid("ab")).isFalse();
    assertThat(Tls.valid("a".repeat(64))).isTrue();
  }
}
