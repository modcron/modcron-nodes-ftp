# 0004 FTPS trusts the JDK's authorities, or one certificate by its fingerprint
**Status:** Accepted
**Context:** Many FTPS servers, especially on private networks, use a self-signed certificate. Turning certificate checks off
would let anyone on the way read the password and the files.
**Decision:** The certificate is checked against the JDK's trust (which the Modcron server extends with its extra
certificates) and the host name. A service may name one **Trusted certificate** by its SHA-256 fingerprint: that exact
certificate is then accepted whatever its issuer or name, and no other. There is no "don't check" switch. A refused
certificate's error gives its fingerprint to paste into the service. Plain FTP is allowed, with a warning in the log of every
node that starts on it, and in the help of the Mode field.
Rejected: a "don't check the certificate" switch (any certificate would do); trusting on first use (a first connection
can already be redirected).
**Consequences:** The fingerprint must be changed when the server's certificate is renewed. The plain-FTP warning is in
the log because a draft check cannot see a service's settings yet.
