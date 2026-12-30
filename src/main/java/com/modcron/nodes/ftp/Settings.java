// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.node.ConnectionNeed;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * What a pool of connections is made from: a service's settings, resolved (defaults filled in) and
 * so equal settings share one pool, in any namespace, and nothing else does. No secret is ever
 * printed from it.
 */
record Settings(
    String host,
    int port,
    String user,
    String password,
    String mode,
    int connectSeconds,
    int idleSeconds,
    int mostConnections,
    String trusted) {

  static final String PLAIN = "plain FTP";
  static final String EXPLICIT = "explicit FTPS";
  static final String IMPLICIT = "implicit FTPS";

  static final int DEFAULT_CONNECT = 15;
  static final int DEFAULT_IDLE = 60;
  static final int DEFAULT_MOST = 3;
  static final int MAX_MOST = 8;

  /** What one connection (a control connection, with its TLS and a transfer) is charged. */
  static final long BYTES_PER_CONNECTION = 192 * 1024;

  static Settings of(FtpService s) {
    String mode = s.mode() == null || s.mode().isBlank() ? EXPLICIT : s.mode().strip();
    int port = s.port() != null ? s.port() : mode.equals(IMPLICIT) ? 990 : 21;
    return new Settings(
        s.host() == null ? "" : s.host().strip(),
        port,
        s.user() == null ? "" : s.user().strip(),
        s.password() == null ? "" : s.password(),
        mode,
        s.connectSeconds() == null ? DEFAULT_CONNECT : s.connectSeconds(),
        s.idleSeconds() == null ? DEFAULT_IDLE : s.idleSeconds(),
        s.mostConnections() == null ? DEFAULT_MOST : Math.max(1, Math.min(MAX_MOST, s.mostConnections())),
        Tls.normalise(s.trustedCertificate()));
  }

  /**
   * No password, and not one of the two users that anonymous FTP signs in without one: an empty
   * password may then be one that somebody has still to set.
   */
  boolean passwordMayBeMissing() {
    return password.isEmpty() && !user.equalsIgnoreCase("anonymous") && !user.equalsIgnoreCase("ftp");
  }

  boolean plain() {
    return PLAIN.equals(mode);
  }

  boolean implicit() {
    return IMPLICIT.equals(mode);
  }

  /** Where it connects to, as people write it: {@code host:port}. */
  String address() {
    return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
  }

  /** What makes two services one pool: a hash, never the password itself. */
  String key() {
    String all =
        String.join(
            "\0",
            host.toLowerCase(Locale.ROOT),
            "" + port,
            user,
            password,
            mode,
            "" + connectSeconds,
            "" + idleSeconds,
            "" + mostConnections,
            trusted == null ? "" : trusted);
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(all.getBytes(StandardCharsets.UTF_8));
      return "ftp:" + HexFormat.of().formatHex(d, 0, 12);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The connections these settings may hold, declared for the deploy's estimate. */
  ConnectionNeed need() {
    return new ConnectionNeed(key(), "ftp", BYTES_PER_CONNECTION * mostConnections, 0);
  }

  @Override
  public String toString() {
    return "Settings[" + user + "@" + address() + ", " + mode + "]";
  }
}
