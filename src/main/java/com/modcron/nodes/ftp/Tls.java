// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import java.net.Socket;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * How the TLS of an FTPS connection checks the server's certificate: against the JDK's trust (which
 * the Modcron server extends with {@code modcron.tls.extra-certificates}) and the host name, and,
 * when the service names a trusted certificate, also by that one certificate's SHA-256 fingerprint.
 */
final class Tls {
  private Tls() {}

  /** A refused certificate, with the fingerprint to paste into the service. */
  static final class Untrusted extends CertificateException {
    private static final long serialVersionUID = 1L;
    final String fingerprint;

    Untrusted(String why, String fingerprint, Throwable cause) {
      super(why, cause);
      this.fingerprint = fingerprint;
    }
  }

  /** A fingerprint as 64 lower-case hex digits, or "" for none; anything else is kept as typed (and refused by {@link #valid}). */
  static String normalise(String s) {
    if (s == null || s.isBlank()) return "";
    String t = s.strip().replace(":", "").replace(" ", "").replace("-", "");
    if (t.regionMatches(true, 0, "sha256", 0, 6)) t = t.substring(6);
    return t.toLowerCase(Locale.ROOT);
  }

  static boolean valid(String normalised) {
    return normalised.isEmpty() || normalised.matches("[0-9a-f]{64}");
  }

  /** The fingerprint of a certificate as people write it: AB:CD:… */
  static String fingerprint(X509Certificate c) {
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(c.getEncoded());
      return HexFormat.ofDelimiter(":").withUpperCase().formatHex(d);
    } catch (NoSuchAlgorithmException | CertificateException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The context FTPS connections of these settings use. */
  static SSLContext context(Settings s) throws Exception {
    SSLContext c = SSLContext.getInstance("TLS");
    c.init(null, new TrustManager[] {new Checking(defaultManager(), s.trusted())}, null);
    return c;
  }

  private static X509ExtendedTrustManager defaultManager() throws Exception {
    TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    f.init((KeyStore) null); // the JDK's trust
    for (TrustManager m : f.getTrustManagers()) {
      if (m instanceof X509ExtendedTrustManager x) return x;
    }
    throw new IllegalStateException("The JDK has no trust manager.");
  }

  /** The JDK's checks, or the one trusted certificate; refusals carry the fingerprint. */
  static final class Checking extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager jdk;
    private final String trusted; // 64 hex digits or ""

    Checking(X509ExtendedTrustManager jdk, String trusted) {
      this.jdk = jdk;
      this.trusted = trusted == null ? "" : trusted;
    }

    private interface Check {
      void run() throws CertificateException;
    }

    private void server(X509Certificate[] chain, Check jdkCheck) throws CertificateException {
      try {
        jdkCheck.run();
      } catch (CertificateException e) {
        if (chain == null || chain.length == 0) throw e;
        String print = fingerprint(chain[0]);
        if (!trusted.isEmpty() && print.replace(":", "").equalsIgnoreCase(trusted)) return;
        throw new Untrusted(
            "the server's certificate is not trusted ("
                + Words.cut(String.valueOf(e.getMessage()), 160)
                + "); its SHA-256 fingerprint is "
                + print
                + (trusted.isEmpty()
                    ? ": to trust exactly this certificate, put that fingerprint in the service's Trusted certificate"
                    : ", which is not the Trusted certificate the service names"),
            print,
            e);
      }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      server(chain, () -> jdk.checkServerTrusted(chain, authType, socket));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      server(chain, () -> jdk.checkServerTrusted(chain, authType, engine));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      server(chain, () -> jdk.checkServerTrusted(chain, authType));
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      throw new CertificateException("not a server");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      throw new CertificateException("not a server");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      throw new CertificateException("not a server");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return ((X509TrustManager) jdk).getAcceptedIssuers();
    }
  }
}
