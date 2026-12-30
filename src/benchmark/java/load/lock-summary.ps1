# PowerShell 7. Run from the repository root after trial-main.
$ErrorActionPreference = 'Stop'
$dir = 'build/order-load/trial-results'
$segments = Get-ChildItem build/order-load -Directory |
    Where-Object Name -Match '^trial-main(-[0-9]+)?$' |
    Sort-Object { if ($_.Name -eq 'trial-main') { 0 } else { [int]$_.Name.Split('-')[-1] } }
$runs = @()
$sql = @()
foreach ($segment in $segments) {
    $offset = if ($segment.Name -eq 'trial-main') { 0 } else { [int]$segment.Name.Split('-')[-1] }
    if ($offset -ne $runs.Count) { throw "Unexpected resume offset $offset" }
    $batch = @(Import-Csv (Join-Path $segment.FullName runs.csv) |
        Where-Object id -NotLike '*-warm' |
        Select-Object -Property *,@{Name='segment';Expression={$offset}} -ExcludeProperty candidate_rows,max_requests_per_row)
    $runs += $batch
    $sql += @(Import-Csv (Join-Path $segment.FullName sql.csv) | Where-Object { $_.id -in $batch.id })
}
if ($runs.Count -ne 90 -or ($runs.id | Select-Object -Unique).Count -ne 90) { throw "Incomplete matrix" }

function Get-TrialMedian($values) {
    $sorted = @($values | ForEach-Object { [double]$_ } | Sort-Object)
    if ($sorted.Count -ne 3) { throw "Missing repetition" }
    return [math]::Round($sorted[1],5)
}

foreach ($r in $runs) {
    $n = [int]$r.sent
    if ($r.audit -ne 'PASS' -or $r.auth -ne 'session' -or $r.auth_checks -ne '0' -or
        $r.pool_max -ne '10' -or $r.seconds -ne '30' -or $r.vus -ne '64' -or
        $n -ne [int]$r.customer_checks -or $n -ne [int]$r.orders -or $n -ne [int]$r.created -or
        $n -ne [int]$r.write_tx -or $n -ne [int]$r.http_responses -or $r.deadlocks -ne '0' -or
        $n -ne [int]$r.in_window_completions + [int]$r.late_completions -or
        $n -ne [int]$r.full + [int]$r.partial + [int]$r.empty -or
        [int]$r.write_attempts -ne $n + [int]$r.retries -or [int]$r.target_rows -ne [int]$r.locked_rows -or
        [int]$r.write_attempts -ne [int]$r.selective_attempts + [int]$r.full_attempts -or
        [int]$r.retries -gt 2 * [int]$r.retried_requests -or
        [int]$r.window_full -gt [int]$r.in_window_completions) { throw "Check $($r.id)" }
    $r | Add-Member window_goodput ([int]$r.window_full / [double]$r.seconds)
    foreach ($k in 'target_rows','locked_rows','sql_calls','distance_km','shipments') {
        $r | Add-Member ($k+'_per_request') ([double]$r.$k/$n)
    }
}
$groups = $runs | Group-Object shape,target,strategy
if ($groups.Count -ne 30) { throw "Unexpected condition count" }
$summary = foreach ($g in $groups) {
    $rows = $g.Group
    $first = $rows[0]
    $line = [ordered]@{shape=$first.shape; target=$first.target; strategy=$first.strategy}
    foreach ($k in 'sent','drops','orders','full','partial','empty','held','write_attempts','retries','retried_requests',
                   'selective_attempts','selective_success','full_attempts','fallback','budget_fallback',
                   'target_rows','locked_rows','sql_calls','split_orders','shipments','distance_km','samples',
                   'stock_wait_samples','blocked_samples','late_commits','late_completions') {
        $line[$k] = ($rows | Measure-Object $k -Sum).Sum
    }
    $line.retry_pct = [math]::Round(100*$line.retried_requests/$line.sent,4)
    $line.fallback_pct = [math]::Round(100*$line.fallback/$line.sent,4)
    $line.selective_pct = [math]::Round(100*$line.selective_success/$line.sent,4)
    $line.attempt_success_pct = if ($line.selective_attempts) {
        [math]::Round(100*$line.selective_success/$line.selective_attempts,4)
    } else { '' }
    foreach ($k in 'window_started_rps','window_completed_rps','window_goodput','p50_ms','p95_ms','p99_ms',
                   'app_cpu_pct','host_cpu_pct','k6_cpu_pct','acquire_ms','pending_mean','write_ms','pre_ms',
                   'lock_ms','verify_ms','tx_ms','drain_ms','target_rows_per_request','locked_rows_per_request',
                   'sql_calls_per_request','distance_km_per_request','shipments_per_request') {
        $line[$k] = Get-TrialMedian $rows.$k
        if ($k -in 'window_completed_rps','p95_ms') {
            $line[$k+'_min'] = ($rows | Measure-Object $k -Minimum).Minimum
            $line[$k+'_max'] = ($rows | Measure-Object $k -Maximum).Maximum
        }
    }
    [pscustomobject]$line
}
New-Item -ItemType Directory -Force -Path $dir | Out-Null
$runs | Export-Csv "$dir/runs.csv" -UseQuotes AsNeeded -NoTypeInformation
$sql | Export-Csv "$dir/sql.csv" -UseQuotes AsNeeded -NoTypeInformation
$summary | Export-Csv "$dir/summary.csv" -UseQuotes AsNeeded -NoTypeInformation
