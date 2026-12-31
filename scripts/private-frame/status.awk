# Raw am instrument -w -r, one method. Only numeric values may leave this filter.
# The collector, workload and per-frame receipts are verified independently.
BEGIN { split(target, id, "#"); if (!id[1] || !id[2]) exit 51 }
{ sub(/\r$/, "") }
pending && $0 != "INSTRUMENTATION_STATUS_CODE: 2" { bad = 1; pending = 0 }
/^INSTRUMENTATION_STATUS: dy_frame=/ {
    if (state != 1 || pending || footer || $0 !~ /^INSTRUMENTATION_STATUS: dy_frame=[a-z][a-z0-9_]*=-?[0-9]+( [a-z][a-z0-9_]*=-?[0-9]+)*$/) { bad = 1; next }
    sub(/^INSTRUMENTATION_STATUS: dy_frame=/, "")
    if ($0 ~ /^dy_rows=/) footer = 1
    pending = 1; print; next
}
$0 == "INSTRUMENTATION_STATUS_CODE: 2" { if (!pending) bad = 1; pending = 0; next }
/^INSTRUMENTATION_STATUS: class=/ { if ($0 != "INSTRUMENTATION_STATUS: class=" id[1]) bad = 1; classes++ }
/^INSTRUMENTATION_STATUS: test=/ { if ($0 != "INSTRUMENTATION_STATUS: test=" id[2]) bad = 1; methods++ }
/^INSTRUMENTATION_STATUS: (numtests|current)=/ { if ($0 !~ /=1$/) bad = 1 }
/^INSTRUMENTATION_STATUS_CODE:/ {
    if (classes != 1 || methods != 1) bad = 1
    classes = methods = 0
    if (state == 0 && $0 == "INSTRUMENTATION_STATUS_CODE: 1") state = 1
    else if (state == 1 && footer && $0 == "INSTRUMENTATION_STATUS_CODE: 0") state = 2
    else bad = 1
}
/^OK \(/ { if ($0 != "OK (1 test)" || state != 2) bad = 1; state = 3 }
/^INSTRUMENTATION_CODE:/ { if ($0 != "INSTRUMENTATION_CODE: -1" || state != 3) bad = 1; state = 4 }
/OutOfMemoryError|FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed|shortMsg=/ { bad = 1 }
{
    if (receipt != "") print > receipt
    if (stats != "") {
        if ($0 ~ /^INSTRUMENTATION_(STATUS_)?CODE: -?[0-9]+$/) print "runner=" $2 > stats
        if ($0 == "OK (1 test)") print "test_ok=1" > stats
        if ($0 ~ /OutOfMemoryError/) print "oom=1" > stats
        if (bad && !reported) { print "test_fail=1" > stats; reported = 1 }
    }
}
END { if (state != 4 || classes || methods || pending || bad) exit 52 }
