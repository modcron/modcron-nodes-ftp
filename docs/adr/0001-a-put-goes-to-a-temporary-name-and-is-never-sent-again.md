# 0001 A put goes to a temporary name, and a change whose answer is lost is never sent again
**Status:** Accepted
**Context:** FTP has no transaction. A store whose connection drops may have written everything, part, or nothing, and
nothing says which. Resending a store, rename or delete on a guess can overwrite newer data or delete the wrong file.
**Decision:** FTP Put (replace and create-new) stores to a hidden temporary name beside the file and renames it into
place, so a failed upload never touches the file. Once a store, a rename or a delete has been sent, a lost or broken
answer is an error that says it **may have been carried out**, names what to look at, and the node does not send it
again. A pooled FTP connection is checked with NOOP before it is used, so a connection that died while idle is replaced
before anything is sent. A clean "no" from the server is certain, so it may be followed by one further step (removing
the half-written temporary file, or, for replace, the old file when the server will not rename over it).
Rejected: resending after a lost answer (safe only for reads); one STOR straight to the final name (a failed upload
would leave half a file there).
**Consequences:** A visible temporary name exists briefly, and FTP In skips such names. Replace over an existing file on
a server that refuses rename-over removes the old file just before the rename, and says so if the rename then fails.
