# 0003 One pool of FTP connections for equal settings, in every namespace
**Status:** Accepted
**Context:** FTP does one thing at a time on a connection, and servers allow few connections per account. Opening one for
each message is slow and trips those limits; one per node multiplies them.
**Decision:** Services with equal settings (host, port, user, password, mode, time limits, Most FTP
connections, trusted certificate) share one pool, whichever namespace or node asks. The pool opens FTP connections as
needed up to Most FTP connections (default 3, at most 8); a node waits for a free one within its time limit, then says
all are busy. A spare one is kept for the idle time limit and closed when unused. A connection that was cut short is
never put back. The server's connections share is charged once for the pool, as Most FTP connections times 192 KiB (an
estimate: a control connection, its TLS and a transfer in flight).
Rejected: one connection per node (multiplies connections); one per message (slow, trips server limits).
**Consequences:** Two namespaces with equal settings share FTP connections, and so can take turns on one. The size of the
charge is to be measured against a real server.
