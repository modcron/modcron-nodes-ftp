# Glossary

Terms of this plugin. Modcron's own terms (message, node, service, alarm, simulate, working memory, stream, trigger)
mean what Modcron's glossary says. In Modcron a **connection** is a line between two nodes, so these texts always say
**FTP connection** in full for the network link to a server. The plugin kit's terms (saved place, outage, refused
sign-in, operator must change something, no resend once sent) mean what the [plugin kit's glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says.

**Data connection** — The short-lived connection one file or one listing travels on. Each is made for one transfer
and closed after it; the FTP connection stays.
_Avoid_: transfer connection

**FTP connection** — One signed-in connection to an FTP server (its control connection), used for one thing at a time
and kept in the pool while it is sound. Nodes whose services have the same settings share one pool of them.
_Avoid_: session (the library's word), connection (alone)

**FTP server** — The service type (`ftp-server`): where to connect, the account, the mode, the time limits, how many FTP connections at most, and an optional trusted certificate.
_Avoid_: host (alone), account

**Idle time limit** — How long the server may be silent (a reply, or the next bytes of a file) before the operation
fails in words; also how long a spare FTP connection is kept.
_Avoid_: timeout

**Mode** — How the FTP connection is protected: explicit FTPS (plain greeting, then TLS before the password), implicit
FTPS (TLS from the first byte) or plain FTP (no encryption at all).
_Avoid_: security, encryption

**Passive mode** — The only way data connections are made: Modcron connects to the address the server gives. A server that cannot do it is refused.
_Avoid_: PASV mode

**Pool** — The FTP connections of one service's settings, at most Most FTP connections, shared by every node that uses
those settings and closed when no node uses them.
_Avoid_: connection pool (say FTP connections), cache

**Saved place** — What FTP In keeps in node context between looks: a short hash for each file of the folder it has
seen, with what the place was made for (server, user, folder, pattern). It is written only after the messages of a
page were sent.

**Settled** — A file whose size and modified time were the same at two looks in a row, so it is no longer being
uploaded. FTP In sends only settled files unless told not to wait.
_Avoid_: stable, complete

**Temporary name** — The hidden name beside a file, `.name.modcron-xxxxxxxx.tmp`, that FTP Put writes to before it
renames the file into place. FTP In never sends such a file.
_Avoid_: partial file, scratch file

**Trusted certificate** — The SHA-256 fingerprint of the one FTPS certificate a service accepts whoever issued it and
whatever its name. Without it the certificate must be valid for the host name and issued by an authority the server trusts.
_Avoid_: pinned certificate, allowed certificate
