// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;

/**
 * An FTP server and the account to sign in with: the settings every FTP node shares. Nodes whose
 * services have the same settings share the same pool of connections.
 */
@ServiceType(
    id = "ftp-server",
    name = "FTP server",
    description =
        "An FTP server (plain FTP, or FTPS: FTP inside TLS) and the account to sign in with. The FTP"
            + " nodes get, put, list, delete and rename files on it, and FTP In picks up new files."
            + " Nodes with the same settings share a pool of FTP connections. Data connections are passive only.",
    icon = "server")
public record FtpService(
    @Field(
            label = "Host",
            required = true,
            help = "The FTP server's name or address, such as files.example.com or 10.0.0.5.")
        String host,
    @Field(
            label = "Port",
            kind = FieldKind.NUMBER,
            help = "The control port. Empty: 21 for plain FTP and explicit FTPS, 990 for implicit FTPS.")
        Integer port,
    @Field(label = "User", required = true, help = "The account to sign in as.") String user,
    @Field(
            label = "Password",
            kind = FieldKind.SECRET,
            help = "The account's password. Without one the nodes sign in with an empty password, for servers that need"
                + " none. A changed password is used from the next sign-in on, without a reset. Kept in the server's encrypted secrets file;"
                + " not shown again and not written to a log line, an error or a message.")
        String password,
    @Field(
            label = "Mode",
            kind = FieldKind.SELECT,
            options = {Settings.EXPLICIT, Settings.IMPLICIT, Settings.PLAIN},
            defaultValue = "\"" + Settings.EXPLICIT + "\"",
            help =
                "explicit FTPS: connects in the clear, then switches to TLS before the password is"
                    + " sent (port 21). implicit FTPS: TLS from the first byte (port 990)."
                    + " plain FTP: no encryption at all, so the password and every file travel"
                    + " readable by anyone on the way: use it only on a network you trust. Every"
                    + " node using a plain FTP service writes that warning to its log when it"
                    + " starts.")
        String mode,
    @Field(
            label = "Connect time limit (seconds)",
            kind = FieldKind.NUMBER,
            defaultValue = "15",
            help = "How long to wait for the server to accept an FTP connection, 1 to 300 seconds.")
        Integer connectSeconds,
    @Field(
            label = "Idle time limit (seconds)",
            kind = FieldKind.NUMBER,
            defaultValue = "60",
            help =
                "How long the server may stay silent: a reply, or the next bytes of a file, not"
                    + " arriving within this fails the operation in words (1 to 3600 seconds). A"
                    + " FTP connection nobody has used for this long is also closed, and made again"
                    + " when it is next needed.")
        Integer idleSeconds,
    @Field(
            label = "Most FTP connections",
            kind = FieldKind.NUMBER,
            defaultValue = "3",
            help =
                "How many FTP connections the nodes using these settings may hold open at once, 1 to"
                    + " 8. FTP does one thing at a time on an FTP connection, so this is how many"
                    + " transfers run together; the others wait their turn. Many servers allow"
                    + " only a few FTP connections for one account.")
        Integer mostConnections,
    @Field(
            label = "Trusted certificate",
            showWhen = "mode=" + Settings.EXPLICIT + "|" + Settings.IMPLICIT,
            help =
                "Optional, FTPS only. The SHA-256 fingerprint of the server's certificate (64 hex"
                    + " digits, colons allowed), for a server whose certificate no authority"
                    + " vouches for, such as a self-signed one. That one certificate is then"
                    + " trusted whatever its name or issuer. Without it the certificate must be"
                    + " valid for the host name and issued by an authority the Modcron server"
                    + " trusts (Java's own, and any added in modcron.tls.extra-certificates). A"
                    + " refused certificate's error gives its fingerprint, to paste here.")
        String trustedCertificate) {

  /** Without the password: for anything printed. */
  @Override
  public String toString() {
    return "FtpService[host="
        + host
        + ", port="
        + port
        + ", user="
        + user
        + ", password="
        + (password == null || password.isBlank() ? "none" : "set")
        + ", mode="
        + mode
        + "]";
  }
}
