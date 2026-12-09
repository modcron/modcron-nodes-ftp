# 0002 FTP In remembers the files it has seen, not a point in time
**Status:** Accepted
**Context:** FTP lists a whole folder and gives each file a name, a size and a modified time, with the precision and time
zone the server chooses. A "newer than the last one sent" mark loses a file that arrives with an older time (a copy that
keeps its date) and repeats files when clocks differ.
**Decision:** A file is new or changed when its name, size and modified time are not among those already sent. The saved
place holds a 64-bit hash of that signature for each file now in the folder (at most 10,000), made for one server, user,
folder and pattern (another one starts again as on a first run). It is written only after the messages of a page were
sent, so a restart or an upgrade neither sends a file twice nor skips one. The hash and the place's format are fixed by
tests: a later version must read what this one saved.
Rejected: a time mark (loses and repeats files); keeping every name ever seen (grows without bound).
**Consequences:** A file removed from the folder is forgotten, so putting the same file back (same name, size and time) is
sent again. A server that lists only to the minute cannot show a change within the minute. A file still being uploaded is
held back until two looks agree (Wait until a file stops changing, on by default).
