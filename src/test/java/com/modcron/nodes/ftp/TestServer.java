// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.List;
import org.apache.ftpserver.ConnectionConfigFactory;
import org.apache.ftpserver.DataConnectionConfigurationFactory;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.ssl.SslConfigurationFactory;
import org.apache.ftpserver.ftplet.UserManager;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.listener.nio.NioListener;
import org.apache.ftpserver.usermanager.PropertiesUserManagerFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;

/**
 * A stand-in FTP server (Apache FtpServer) started on the loopback address with an account whose
 * home folder is a temporary folder: plain, explicit FTPS or implicit FTPS. Nothing outside the
 * test machine is ever contacted.
 */
final class TestServer implements AutoCloseable {
  static final String USER = "alice";
  static final String PASSWORD = "s3cret-pw";

  final FtpServer server;
  final int port;
  final Path home;
  final String mode;

  /** The SHA-256 fingerprint of the server's certificate, 64 lower-case hex digits (FTPS only). */
  final String fingerprint;

  TestServer(String mode) throws Exception {
    this(mode, tempFolder("ftp-home"), Keys.server());
  }

  TestServer(String mode, Path home, Keys.Store keys) throws Exception {
    this.mode = mode;
    this.home = home;
    FtpServerFactory f = new FtpServerFactory();
    ListenerFactory lf = new ListenerFactory();
    lf.setPort(0);
    lf.setServerAddress("127.0.0.1");
    lf.setIdleTimeout(300);
    DataConnectionConfigurationFactory dc = new DataConnectionConfigurationFactory();
    dc.setPassiveAddress("127.0.0.1");
    dc.setPassiveExternalAddress("127.0.0.1");
    dc.setIdleTime(300);
    lf.setDataConnectionConfiguration(dc.createDataConnectionConfiguration());
    if (!mode.equals(Settings.PLAIN)) {
      SslConfigurationFactory ssl = new SslConfigurationFactory();
      ssl.setKeystoreFile(keys.file().toFile());
      ssl.setKeystorePassword(Keys.PASSWORD);
      ssl.setKeystoreType("PKCS12");
      ssl.setKeyAlias(keys.alias());
      ssl.setKeyPassword(Keys.PASSWORD);
      ssl.setSslProtocol("TLSv1.3");
      lf.setSslConfiguration(ssl.createSslConfiguration());
      lf.setImplicitSsl(mode.equals(Settings.IMPLICIT));
    }
    f.addListener("default", lf.createListener());
    ConnectionConfigFactory cc = new ConnectionConfigFactory();
    cc.setAnonymousLoginEnabled(false);
    cc.setMaxLoginFailures(100);
    cc.setLoginFailureDelay(0);
    f.setConnectionConfig(cc.createConnectionConfig());
    UserManager um = new PropertiesUserManagerFactory().createUserManager();
    BaseUser u = new BaseUser();
    u.setName(USER);
    u.setPassword(PASSWORD);
    u.setHomeDirectory(home.toString());
    u.setAuthorities(List.of(new WritePermission()));
    u.setMaxIdleTime(300);
    um.save(u);
    f.setUserManager(um);
    server = f.createServer();
    server.start();
    port = ((NioListener) f.getListeners().get("default")).getPort();
    fingerprint = mode.equals(Settings.PLAIN) ? "" : keys.fingerprint();
  }

  /** A service record for this server. */
  FtpService service() {
    return service(PASSWORD, null);
  }

  FtpService service(String password, String trusted) {
    return new FtpService(
        "127.0.0.1", port, USER, password, mode, 5, 20, null, mode.equals(Settings.PLAIN) ? null : trusted);
  }

  /** A service that trusts this server's own certificate by fingerprint (FTPS). */
  FtpService trusting() {
    return service(PASSWORD, fingerprint);
  }

  FtpService with(java.util.function.UnaryOperator<FtpService> change) {
    return change.apply(trusting());
  }

  @Override
  public void close() {
    server.stop();
  }

  static Path tempFolder(String name) throws IOException {
    Path p = Files.createTempDirectory(name);
    p.toFile().deleteOnExit();
    return p;
  }

  /** Test keys: made with the JDK's keytool, once per JVM. */
  static final class Keys {
    static final String PASSWORD = "changeit";

    record Store(Path file, String fingerprint, String alias) {}

    private static Store server;
    private static Store other;

    static synchronized Store server() throws Exception {
      if (server == null) server = make("server", "CN=localhost", "SAN=dns:localhost,ip:127.0.0.1");
      return server;
    }

    /** Another certificate, with another name: never the server's. */
    static synchronized Store other() throws Exception {
      if (other == null) other = make("other", "CN=elsewhere.example", "SAN=dns:elsewhere.example");
      return other;
    }

    private static Store make(String alias, String dn, String san) throws Exception {
      Path dir = tempFolder("ftp-keys");
      File ks = dir.resolve(alias + ".p12").toFile();
      String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
      Process p =
          new ProcessBuilder(
                  keytool, "-genkeypair", "-alias", alias, "-keyalg", "RSA", "-keysize", "2048", "-validity", "30",
                  "-dname", dn, "-ext", san, "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", PASSWORD,
                  "-keypass", PASSWORD)
              .redirectErrorStream(true)
              .start();
      String out = new String(p.getInputStream().readAllBytes());
      if (p.waitFor() != 0) throw new IllegalStateException("keytool failed: " + out);
      KeyStore store = KeyStore.getInstance("PKCS12");
      try (var in = Files.newInputStream(ks.toPath())) {
        store.load(in, PASSWORD.toCharArray());
      }
      X509Certificate cert = (X509Certificate) store.getCertificate(alias);
      String print = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
      return new Store(ks.toPath(), print, alias);
    }
  }
}
