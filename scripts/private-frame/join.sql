-- Device-local reduction only. Supply a TEMP table pf(i, t, a, b, z) beforehand:
-- i=pf_i, t=privateClockSeconds*1e9+pf_tn (BOOTTIME ns), a=t+pf_in, b=t+pf_en,
-- z=t+pf_ttl. Reject unsynced/invalid frames. No nearest-neighbour fallback. All
-- emitted durations in ns. Fields for unmatched frames, uncovered times, unobserved
-- threads and ambiguous windows remain NULL. A timeline token never leaves the device.
CREATE TEMP TABLE own AS
SELECT DISTINCT p.upid FROM process p
WHERE p.name='app.daiyu.android.synthetic' OR p.cmdline='app.daiyu.android.synthetic';
CREATE TEMP TABLE workers AS
SELECT t.utid, t.upid, CASE WHEN t.tid=p.pid THEN 0 ELSE 1 END AS role
FROM thread t JOIN process p USING(upid) JOIN own USING(upid)
WHERE t.tid=p.pid OR t.name='RenderThread';
CREATE TEMP TABLE pieces AS
SELECT i,t AS lo,a AS hi,0 AS phase FROM pf WHERE a>t UNION ALL
SELECT i,a,b,1 FROM pf WHERE b>a UNION ALL SELECT i,b,z,2 FROM pf WHERE z>b;
CREATE TEMP TABLE cpu AS
SELECT ts,ts+dur AS stop,role,state FROM thread_state JOIN workers USING(utid)
WHERE dur>0 AND ts < (SELECT MAX(z) FROM pf) AND ts+dur>(SELECT MIN(t) FROM pf);
CREATE INDEX cpu_start ON cpu(ts);
CREATE INDEX cpu_end ON cpu(stop);
CREATE TEMP TABLE spans AS
SELECT i,phase,role,state,MIN(stop,hi)-MAX(ts,lo) AS n FROM pieces JOIN cpu ON ts<hi AND stop>lo;
CREATE TEMP TABLE usage AS
SELECT i,phase,role,SUM(n) AS observed,
 SUM(CASE WHEN state='Running' THEN n ELSE 0 END) AS running,
 SUM(CASE WHEN state IN ('R','R+') THEN n ELSE 0 END) AS ready,
 SUM(CASE WHEN state='S' THEN n ELSE 0 END) AS sleeping,
 SUM(CASE WHEN state GLOB 'D*' THEN n ELSE 0 END) AS io
FROM spans GROUP BY i,phase,role;
CREATE TEMP TABLE expected AS
SELECT DISTINCT upid,surface_frame_token,ts,dur FROM expected_frame_timeline_slice JOIN own USING(upid)
WHERE surface_frame_token IS NOT NULL AND dur>0;
CREATE TEMP TABLE actual AS
SELECT upid,surface_frame_token,ts,dur,present_type,jank_type,on_time_finish,gpu_composition
FROM actual_frame_timeline_slice JOIN own USING(upid) WHERE surface_frame_token IS NOT NULL;
CREATE TEMP TABLE candidates AS
SELECT f.i,e.ts-f.t AS delta,e.dur AS budget,x.ts-f.t AS start_ns,
 CASE WHEN x.dur>0 THEN x.ts+x.dur-f.t END AS finish_ns,x.present_type,x.jank_type,
 x.on_time_finish,x.gpu_composition,x.ts AS witness
FROM pf f JOIN expected e ON e.ts BETWEEN f.t-100000 AND f.t+100000
LEFT JOIN actual x USING(upid,surface_frame_token);
CREATE TEMP TABLE matched AS
SELECT i,COUNT(*) AS hits,COUNT(witness) AS actuals,
 CASE WHEN COUNT(*)=1 THEN delta END AS skew,
 CASE WHEN COUNT(*)=1 THEN budget END AS deadline,
 CASE WHEN COUNT(*)=1 THEN start_ns END AS app_start,
 CASE WHEN COUNT(*)=1 THEN finish_ns END AS app_finish,
 CASE WHEN COUNT(*)=1 THEN (CASE WHEN present_type GLOB '*Dropped*' THEN 3
   WHEN present_type GLOB '*Late*' THEN 2 WHEN present_type GLOB '*On-time*' THEN 1
   WHEN present_type GLOB '*Early*' THEN 4 ELSE NULL END) END AS present,
 CASE WHEN COUNT(*)=1 AND jank_type IS NOT NULL THEN jank_type GLOB '*App Deadline Missed*' END AS miss,
 CASE WHEN COUNT(*)=1 AND jank_type IS NOT NULL THEN jank_type GLOB '*SurfaceFlinger*' END AS sf,
 CASE WHEN COUNT(*)=1 THEN on_time_finish END AS ontime,
 CASE WHEN COUNT(*)=1 THEN gpu_composition END AS gpu
FROM candidates GROUP BY i;
SELECT (SELECT COUNT(*) FROM own) AS procs,(SELECT COUNT(*) FROM workers WHERE role=0) AS mains,
 (SELECT COUNT(*) FROM workers WHERE role=1) AS renders,(SELECT COUNT(*) FROM expected) AS expected,
 (SELECT COUNT(*) FROM actual) AS actual,(SELECT COUNT(*) FROM pf) AS submitted,
 (SELECT COUNT(*) FROM pf WHERE t<trace_start() OR z>trace_end()) AS outside,
 (SELECT COUNT(*) FROM stats WHERE severity IN ('data_loss','error') AND value>0) AS alerts,
 (SELECT COALESCE(SUM(value),0) FROM stats WHERE name GLOB '*overrun*' AND name NOT GLOB '*begin*' AND value>0) AS overruns,
 (SELECT COALESCE(SUM(value),0) FROM stats WHERE name GLOB '*chunks_overwritten*') AS overwritten;
SELECT f.i,COALESCE(hits,0) AS candidates,COALESCE(actuals,0) AS found,skew,deadline,app_start,app_finish,
 present,miss,sf,ontime,gpu,
 d.observed AS dobs,d.running AS drun,d.ready AS dready,d.sleeping AS dsleep,d.io AS dio,
 u.observed AS uobs,u.running AS urun,u.ready AS uready,u.sleeping AS usleep,u.io AS uio,
 r.observed AS robs,r.running AS rrun,r.ready AS rready,
 s.observed AS sobs,s.running AS srun,s.ready AS sready
FROM pf f LEFT JOIN matched USING(i)
LEFT JOIN usage d ON d.i=f.i AND d.phase=0 AND d.role=0
LEFT JOIN usage u ON u.i=f.i AND u.phase=1 AND u.role=0
LEFT JOIN usage r ON r.i=f.i AND r.phase=1 AND r.role=1
LEFT JOIN usage s ON s.i=f.i AND s.phase=2 AND s.role=1 ORDER BY f.i;
