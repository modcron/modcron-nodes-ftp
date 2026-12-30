# Modcron FTP nodes

FTP and FTPS for [Modcron](https://github.com/modcron): get, put, list, delete and rename files on an FTP server, and
start a flow for each new or changed file in a folder. It is a plugin jar (`modcron-nodes-ftp`) for a Modcron server
with Node API 0.7 or newer.

The files go in two ways: **into an attachment** (up to a size limit, held in reserved working memory) or **as a stream**
(any size, never held whole, at the pace of the slowest node on it).

Contains Apache Commons Net and Apache Commons IO (both Apache License 2.0), shaded in and relocated. See `NOTICE`.

## Nodes

| Node | What it does |
|---|---|
| **FTP Get** | A file into an attachment (*Size limit*, 16 MB by default, at most 256 MB), or on the `stream` output as it is read. A file that changes while it is read fails. |
| **FTP Put** | The message's attachment, its text, or a stream on the `body` input, into a file. *Mode*: **replace** (written to a temporary name beside the file, then renamed over it), **create-new** (refused if the file exists) or **append**. |
| **FTP List** | A folder's entries as `[{name, size, modified, kind}]`, optionally with a glob *Pattern*; at most 10,000 entries. |
| **FTP Delete/Rename** | Deletes a file or an empty folder, or renames (moves) one. A missing path is an error unless *Missing is fine* is on; a rename onto an existing path is refused. |
| **FTP In** (trigger) | A message `{path, name, size, modified}` (and the file as an attachment with *Download*) for each new or changed file directly in a folder, found by listing it every so often. |

Every `Path` may use `{{path}}` to take a value from the message; the draft check warns when a trigger that takes
messages from outside the server decides the path that way. A value from the message may choose a name there, not another place: one that brings a `..` into the path, or that, after other text, starts the path again from another place (a drive such as `C:/`, or `//host`), is refused and the message goes to the error output. One leading slash is fine: `/backup/{{payload.path}}` stays in `/backup`. A setting that begins with the value (`{{payload.path}}`) lets the message name any place; the draft check warns if a trigger before the node takes messages from outside the server. A `..` typed in the setting itself works, and `{{vars.…}}` and `{{secrets.…}}` are not checked.

## The service: FTP server

*Host*, *Port*, *User* and *Password* (kept in the server's encrypted secrets file, never in a log line, an error or a message), and:

- **No password set:** the nodes sign in with an empty password, for servers that need none. If the server refuses it,
  the error, or FTP In's alarm, says that the service has no password.
- **A changed password** is used from the next message or look on, without a reset.
- **Mode:** `explicit FTPS` (default; TLS before the password is sent, port 21), `implicit FTPS` (TLS from the first
  byte, port 990) or `plain FTP`. **Plain FTP sends the password and every file readable by anyone on the way.** Every
  node on a plain FTP service writes that warning to its log when it starts.
- **TLS:** the certificate is checked against the JDK's trust (the Modcron server adds `modcron.tls.extra-certificates`)
  and the host name. For a self-signed certificate, put its SHA-256 fingerprint in *Trusted certificate*: that one
  certificate is then accepted, and no other. An untrusted certificate's error gives its fingerprint to paste. There is
  no switch to skip the check.
- **Passive mode only.** Data connections are made in passive mode (Modcron connects to the server), which works through
  firewalls and NAT. A server that cannot do passive mode is refused in words. Active mode may come later, through the engine.
- **Connect time limit** (15 s) and **Idle time limit** (60 s): how long the server may be silent before an operation
  fails in words, and how long a spare FTP connection is kept.
- **Most FTP connections** (3, at most 8): see below.

## What it promises

- **A change whose answer is lost is never sent again.** Once a store, rename or delete has been sent, a broken or
  lost answer is an error that says it **may have been carried out** and what to look at. Only a clear "no" from the
  server is followed by another step (removing a half-written temporary file; for *replace*, removing the old file when
  the server will not rename over it, said in the error if the rename then fails).
- **A failed put leaves the old file.** *Replace* and *create-new* write to a hidden temporary name
  (`.name.modcron-xxxxxxxx.tmp`) and rename it into place; a failed upload or a failed stream removes the temporary file.
  FTP has no atomic create: *create-new* checks before and after the upload.
- **FTP connections are pooled per service.** Nodes with the same settings share one pool; each FTP connection does one
  thing at a time. A node waits its turn within its time limit and then says all are busy. A connection that was cut
  short is never reused, and one that died while idle is replaced before anything is sent.
- **Sizes are bounded.** Streams carry large files in 32 KB steps. Whole-file reads reserve working memory first and
  say in words when the server cannot give it; they are tested two at once on a 512 MB heap.
- **Simulate:** List and Get read (Get reads the details and the first 200 bytes and delivers nothing); Put, Delete and
  Rename change nothing and say what they would do.
- **FTP In sends each file once and loses none**, also across a restart or an upgrade. It remembers the files it has
  seen (a hash of name, size and modified time), writes that only after the messages were sent, and holds back a file
  until two looks in a row see the same size and time (*Wait until a file stops changing*, on by default). On the first
  start it sends nothing that is already there (or, if asked, every file first). When the server cannot be reached, or answers "try later",
  it raises the node's alarm and keeps trying. It also keeps trying, more slowly, when the server refuses what it asks
  or a setting needs a change. When the server refuses the sign-in, it raises the alarm and tries 5 times in all, over
  about 22 minutes when it looks every 60 seconds (about 7 minutes with 5 seconds), then makes no more sign-in tries
  until the service's user or password is changed. With a changed password it goes on by itself from the saved place;
  with a changed user it looks as on its first start. If they were right all along, reset the node. If it looks every 150
  seconds or less often, it keeps trying at every look.

## Limits and notes

- **Two writers on one path race.** FTP cannot replace a file atomically. If several puts replace the same file at once,
  one may fail with the old file already removed; the error says so, the new data stays in its temporary file, and the
  error names it.
- The plain-FTP warning is a line in the log of every node that starts on such a service, and the Mode help; the draft
  check does not show it yet.
- FTP In reads the whole folder at each look (at most 10,000 entries) and looks only at files directly in it.
- A server that lists with `LIST` and not `MLSD` shows modified times to the minute, so a change within the same
  minute (with the same size) is not seen.
- A server that requires TLS session reuse on data connections is not supported.
- There is no proxy support for FTP connections.
- Tested against Apache FtpServer (plain, explicit and implicit FTPS, passive mode) and against stand-in servers
  that go silent or drop the connection. Not yet tried against a real vsftpd, ProFTPD, FileZilla Server or a hosting
  provider's server.

## Build and test

```
mvn verify
```

The tests start Apache FtpServer (a test tool only, never in the jar) on the loopback address. Nothing outside the
test machine is contacted.

More: [GLOSSARY.md](GLOSSARY.md), [docs/adr](docs/adr).
