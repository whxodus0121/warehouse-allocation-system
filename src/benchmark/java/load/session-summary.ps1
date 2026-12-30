# Run from the repository root with PowerShell 7 after the comparison blocks.
$ErrorActionPreference = 'Stop'
$root = 'build/order-load'
$dest = New-Item -ItemType Directory -Force -Path "$root/session-auth"
$plans = 'auth-basic','auth-session','auth-scale','auth-mixed'
$sql = foreach ($plan in $plans) {
    Import-Csv "$root/$plan/sql.csv" | Where-Object { $_.id -notlike '*-warm' }
}
$sql | Export-Csv "$dest/sql.csv" -UseQuotes AsNeeded -NoTypeInformation
$rows = foreach ($plan in $plans) {
    $samples = Import-Csv "$root/$plan/samples.csv" | Group-Object id -AsHashTable -AsString
    foreach ($row in (Import-Csv "$root/$plan/runs.csv")) {
        if ($row.id -like '*-warm') { continue }
        $observed = $samples[$row.id]
        $n = [int]$row.sent
        $logins = switch ($row.auth) {
            'bcrypt' { 0 }
            'session' { 0 }
            'mixed' { [Math]::Ceiling($n / 10) }
            'fresh' { $n }
            default { throw "Unknown mode $($row.auth)" }
        }
        $expected = if ($row.auth -eq 'bcrypt') { $n } else { $logins }
        if ($row.audit -ne 'PASS' -or $row.seconds -ne '30' -or $row.pool_max -ne '10' -or
            $row.vus -ne '64' -or $observed.Count -ne [int]$row.samples -or
            [int]$row.auth_checks -ne $expected -or [int]$row.customer_checks -ne ($n+2*$logins) -or
            [int]$row.sessions_end -ne 64 -or $n -ne [int]$row.http_responses + [int]$row.network_errors -or
            $n -ne [int]$row.in_window_completions + [int]$row.late_completions -or
            [int]$row.orders -ne [int]$row.write_tx -or [int]$row.orders -ne [int]$row.held) {
            throw "Counter mismatch $($row.id)"
        }
        # Only report window completion as full Goodput after proving all POSTs committed in full.
        if ($n -ne [int]$row.created -or $n -ne [int]$row.full) {
            throw "Inspect failed or partial orders before aggregating $($row.id)"
        }
        $row | Add-Member logins $logins
        $row | Add-Member window_full_rps $row.window_completed_rps
        $row | Add-Member active_mean ([math]::Round(($observed | Measure-Object active -Average).Average,3))
        $row | Add-Member min_free_mb ($observed | Measure-Object free_mb -Minimum).Minimum
        $row
    }
}
$columns = $rows | ForEach-Object { $_.PSObject.Properties.Name } | Select-Object -Unique
$rows | Select-Object -Property $columns | Export-Csv "$dest/runs.csv" -UseQuotes AsNeeded -NoTypeInformation
$groups = $rows | Group-Object auth,target
if ($groups.Count -ne 17) { throw 'Incomplete set of load tests' }
$summary = foreach ($group in $groups) {
    $r = $group.Group
    if ($r.Count -ne 3) { throw "Missing repetition $($group.Name)" }
    $line = [ordered]@{auth=$r[0].auth; target=$r[0].target}
    foreach ($k in 'sent','drops','orders','full','auth_checks','customer_checks','logins','late_commits',
                   'late_completions','network_errors','timeouts','samples','stock_wait_samples','blocked_samples') {
        $line[$k] = ($r | Measure-Object $k -Sum).Sum
    }
    foreach ($k in 'window_started_rps','window_completed_rps','window_full_rps','mean_ms','p50_ms','p95_ms',
                   'p99_ms','max_ms','login_p95_ms','flow_p95_ms','iteration_ms','drain_ms','auth_ms',
                   'app_cpu_pct','host_cpu_pct','k6_cpu_pct','heap_peak_mb','gc_count','gc_ms','sessions_peak',
                   'busy_peak','active_mean','active_peak','pending_mean','pending_peak','acquire_ms',
                   'db_active_peak','db_lock_peak','write_ms') {
        $v = @($r | Where-Object { ![string]::IsNullOrEmpty($_.$k) } | ForEach-Object { [double]$_.$k } | Sort-Object)
        $line[$k] = if ($v.Count -eq 3) { $v[1] } else { '' }
        if ($k -in 'window_completed_rps','p95_ms') {
            $line[$k+'_min'] = $v[0]
            $line[$k+'_max'] = $v[2]
        }
    }
    [pscustomobject]$line
}
$summary | Export-Csv "$dest/summary.csv" -UseQuotes AsNeeded -NoTypeInformation
