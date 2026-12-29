# Measuring view commands

Dump still defaults to the full tree. Find, wait and scroll with a query default
to flat results. For a smaller response try these MCP arguments on a text view.

```json
{"format":"compact","fields":"center,text,desc","filter":"text,visible","max_depth":-1}
```

Add a query for find or wait, and a direction and query for scroll. Plain
scroll still returns the action result. The same keys work in REST query
parameters or JSON bodies and as string extras on intents. Use an integer for
MCP max_depth. Zero selects only the root, and a negative value allows all
depths. A depth limit changes which matches can satisfy a poll. Visible filters
individual nodes, so traversal still checks descendants of invisible containers.
Choose label when a row needs a name from its children. Direct text and desc
avoid that extra label search.

## Debug trace

On an existing debug build, record an Android Studio System Trace with app
tracing enabled for com.sorydi3.phonemcp. Use a non-sensitive test screen and
keep the recording local. The added sections use fixed names only. They write
no log lines or payloads. Release builds skip the trace calls.

Run one request at a time on a stable screen with approvals already resolved.
Warm up first, then repeat each case at least ten times. Compare median and
p95 client elapsed time on the same device and transport. Record only timings,
counts and response byte sizes. Compare status, depth-zero dump, full dump,
compact text dump, no-match find, immediate wait and already-visible scroll.
Use the same filter and depth when isolating format costs.

Open the trace in Perfetto and inspect the app worker threads. For slice counts
and inclusive durations in milliseconds use the SQL query below.

```sql
SELECT s.name, count(*) AS calls, round(avg(s.dur)/1e6, 3) AS mean_ms,
       round(max(s.dur)/1e6, 3) AS max_ms
FROM slice s
JOIN thread_track t ON t.id = s.track_id
JOIN thread th ON th.utid = t.utid
JOIN process p ON p.upid = th.upid
WHERE p.name = 'com.sorydi3.phonemcp' AND s.dur >= 0
  AND s.name IN ('MCP_COMMAND','ACTIVE_ROOT','FIRST_MATCH','SELECT_ROWS',
                 'FORMAT_ROWS','TREE','SIGNATURE','MCP_DATA','MCP_RPC')
GROUP BY s.name;
```

- MCP_COMMAND covers tool execution including synchronous audit, polling,
  approval and result conversion. MCP_DATA measures inner JSON conversion
  when needed. MCP_RPC measures the separate successful JSON-RPC envelope.
- ACTIVE_ROOT counts fresh checked root reads in the command view paths.
  FIRST_MATCH measures target selection and unarmed skip_visible probes.
- SELECT_ROWS includes masked traversal for flat and compact. FORMAT_ROWS
  runs on hits only. TREE combines recursive selection and formatting.
  SIGNATURE contains the extra render for scroll change detection. Nested
  durations overlap. An immediate flat wait hit should show one SELECT_ROWS
  and one FORMAT_ROWS with no FIRST_MATCH.
- Mask classification, audit fsync and tap safety rescans have no individual
  probes. Poll sleeps, drag settling and final safety checks remain unchanged.

A poll uses one masked traversal for selection and output on the same root.
On changing screens this removes the interval where a separate render could
observe different nodes. Tree rendering allocates child arrays only for
surviving descendants, including when a poll finds no matches.

Screenshot encoding stays on the main callback. Moving the callback to a pool
would require bounding outstanding hardware buffers after timeouts and checking
event ordering with the before/after window guards. Verify those cases on a
device before changing the capture lifecycle.
