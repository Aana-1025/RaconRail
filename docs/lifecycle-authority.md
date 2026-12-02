# Lifecycle authority and response gating

ReconRail treats account and case generations as part of authority identity. A request carrying an old generation cannot regain access merely because the same UUID exists. Case authority also includes the trusted workspace ID used for PostgreSQL row-level security.

## Local I/O gate

`IoGate` uses 64 fair account-hash read/write stripes. Hash collisions share scheduling, never authority state. Ordinary work acquires a timed, interruptible shared permit and checks the exact account and resource generation. Lifecycle denial marks the exact scope as draining before waiting for an exclusive permit, so a timeout or interruption leaves new admission closed. Existing work is never force-unlocked, and a shared permit cannot be upgraded to an exclusive permit.

The local gate is coordination, not durable truth. Durable state is rechecked through a database authority probe. Account denial applies to every resource in that account generation; case denial applies only to that case generation.

## Response boundary

`GatedServletOutputStream` splits writes into chunks of at most 64 KiB. On the actual writing thread, each chunk acquires a fresh shared permit, completes the database generation/state probe, and writes while the permit remains held. Explicit flush and close operations are gated because they can cause buffered data to reach the socket.

The one-second I/O budget can detect a blocking write that returned late, but Java blocking Servlet I/O cannot preempt that call or recall bytes already accepted by the container or peer. Later chunks are denied. Callers needing preemptible writes must use a separately verified asynchronous adapter.

The authenticated MVC chain wraps private API responses after Spring Security authorization. Direct case routes resolve current case generation using the account and workspace from the principal. Collections and command responses capture an account-wide stamp before retrieving data. Case denial invalidates prior stamps and keeps case-containing aggregate output closed until the pending case fence commits. An uncommitted response that loses authority is discarded, including its resource headers.

Intake creation and staged file writes share this process gate. A staging write emits at most 64 KiB with an authority check before the write. The multipart input stream can wait outside the gate. Case and run commands and worker persistence take the gate around their database transactions and still verify durable scope and execution identity. A committed denial and an eventual cleanup still require the journal, startup replay and verified quiescence.

## Denial order

The local protocol is:

1. Close exact-scope admission and drain existing bounded I/O.
2. Append the immutable intent outside local locks and database transactions.
3. Reacquire the exclusive local permit and execute the database fence callback.
4. Treat the committed database fence as t0.

An ambiguous journal acknowledgement stays denied. Retry uses the same command and canonical body; a different body is a conflict. A drain or fence timeout returns pending and never reopens the scope.

## Local intent journal

`LocalIntentJournal` is a single-writer, length-framed append file with monotonically increasing sequence numbers, previous-record digest chaining, HMAC-SHA-256 authentication, and `FileChannel.force(true)` after every append. Startup replays the complete file and fails closed on truncation, invalid framing, gaps, missing retained keys, MAC/digest/chain failure, or conflicting command reuse.

The resulting barrier is explicitly `LOCAL_ONLY`. A local force, hash, or HMAC does not prove external freshness, directory-entry durability, off-host survival, or disaster recovery.

New replayable records authenticate the approved canonical journal body, including the journal identity, sequence, key, command fingerprint and optional closure receipt digest. Startup rejects legacy frames which omit the exact command identity. The original fixture reader can still inspect them. Replay pages have a 100-record and 64-KiB ceiling.

## Runtime recovery boundary

`RecoveryAdmission` begins locked. It can become ready only after a trusted prior-exit verifier accepts the exact predecessor and a distinct independent-barrier port returns the same journal identity, sequence and head digest as the fully replayed local journal. The local journal cannot implement that independent port, and there is no force-ready API.

Protected startup reserves a single runtime and verifies the independent head before replay. Each PostgreSQL transaction applies the authenticated next intent, stages conservative denial and advances the cursor together. Restart verifies that the cursor matches a prefix of the authenticated journal. The runtime requires trusted reconciliation and a second independent head check before private HTTP and workers can start.

While still starting, the successor reconciles held intake reservations against the exact predecessor. It checks the bounded inventory and its counters before asking the recovery adapter to verify removal or retirement of the original staging bytes. Storage operations happen outside database transactions. The final transaction rechecks the inventory and releases exact charges. Unfinished uploads in current cases become `LOST`. A validated upload can become `ACCEPTED` when its complete, charged input already committed. Replayed denials remain in force. An unproven hold prevents protected startup. A failed startup candidate is recorded separately so the next attempt can still identify the last execution-bearing runtime.

Hosted authentication and explicitly required recovery fail closed without an installed proof adapter. Ordinary synthetic loopback authentication can still start on a database with no replay cursor. The replayed database phase is `JOURNALED`. Durable t0 acknowledgement, full lifecycle cleanup, and the physical hosted proof and reconciliation adapters remain separate work.

## Fenced output cleanup

The maintenance adapter can remove one run's output after the current case or account generation has been fenced and PostgreSQL confirms a matching suppression, a journal sequence and no held case work. Each transaction removes the publication marker, up to 64 ordered findings, or the remaining manifests. Its retries leave run and allocation records intact for later cleanup. Database guards retain sealed-data immutability for ordinary writes and distinguish worker cleanup of unsealed private output from lifecycle cleanup.

The caller must verify writer quiescence before releasing any execution or intake ownership. The adapter does not stop workers, set retention status, reclaim quota or implement a deletion endpoint.

## Account closure confirmation and receipts

Account closure starts a dedicated OIDC request with fresh authentication, PKCE, and the current account generation bound to the pending login. The callback verifies the issuer, subject, and authentication time before putting a short-lived confirmation in the protected session. The initial POST requires same-origin CSRF verification and an explicit confirmation. Browser navigation uses a fixed same-origin continuation URL so the app can reuse the pending redirect without putting the confirmation into a URL.

The final command consumes the confirmation through the durable operation key in PostgreSQL. Only a confirmed fence returns a first acknowledgement with the random receipt. The journal and database store its SHA-256 digest. Retries can reconcile the original operation while the requesting authority is current, and cannot mint another receipt. A lost acknowledgement can leave the user without a receipt.

The same-origin receipt endpoint uses the receipt alone and returns only lifecycle state and timestamps. Its per-source, per-receipt, and aggregate limits are local to the process and reset on restart. The 35-day receipt expiry applies once retirement is verified. While verification is outstanding, the receipt remains usable and shows the overdue status from the 31-day deadline. Reading status does not change the journal, verify retirement, or advance the cleanup phase. Closure controls stay unavailable without the independent deletion journal adapter.
