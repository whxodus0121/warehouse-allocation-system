# PowerShell 7. Keep raw logs and session output under build.
$ErrorActionPreference = 'Stop'
$root = Join-Path 'build/order-load' 'diagnosis'
New-Item -ItemType Directory -Path $root -Force | Out-Null
$plans = 'vu','capacity','pools','control','plain','locks','distinct'
$timeline = [System.Collections.Generic.List[object]]::new()
$results = foreach ($plan in $plans) {
    $runs = Import-Csv "build/order-load/$plan/runs.csv" | Where-Object { $_.id -notlike '*-warm' }
    $samples = Import-Csv "build/order-load/$plan/samples.csv" | Group-Object id -AsHashTable -AsString
    foreach ($row in $runs) {
        $series = $samples[$row.id]
        if ($row.audit -ne 'PASS' -or $series.Count -ne [int]$row.samples -or
            [int]$row.sent -ne [int]$row.http_responses + [int]$row.network_errors + [int]$row.unfinished -or
            [int]$row.sent -ne [int]$row.in_window_completions + [int]$row.late_completions -or
            [int]$row.orders -ne [int]$row.created + [int]$row.committed_after_timeout -or
            [int]$row.orders -ne [int]$row.write_tx -or $row.auth_checks -ne $row.sent) {
            throw "Invalid counters: $plan $($row.id)"
        }
        # Rebuild each five-second interval from POST timestamps, independently of the Java rollup.
        $starts = [int[]]::new(7)
        $ends = [int[]]::new(7)
        $origin = 0L
        foreach ($line in [IO.File]::ReadLines((Resolve-Path "build/order-load/$plan/$($row.id).log").Path)) {
            if (!$origin -and $line.StartsWith('S,')) { $origin = [long]$line.Split(',')[2] }
            if (!$line.StartsWith('R,')) { continue }
            $fields = $line.Split(',')
            $starts[[Math]::Min(6.0,[Math]::Floor(([long]$fields[3]-$origin)/5000))]++
            $ends[[Math]::Min(6.0,[Math]::Floor(([long]$fields[4]-$origin)/5000))]++
        }
        $pending = 0
        for ($i=0; $i -lt 7; $i++) {
            $pending += $starts[$i]-$ends[$i]
            $timeline.Add([pscustomobject]@{
                plan=$plan; id=$row.id; from_s=$i*5; started=$starts[$i]; completed=$ends[$i]; outstanding=$pending
            })
        }
        if (!$origin -or $pending -ne 0 -or $ends[6] -ne [int]$row.late_completions -or
            ($starts | Measure-Object -Sum).Sum -ne [int]$row.sent -or
            $starts[6] -ne ([int]$row.sent - [int]$row.in_window_starts)) {
            throw "Invalid timeline: $plan $($row.id)"
        }
        $row | Add-Member plan $plan
        $row | Add-Member min_free_mb ($series | Measure-Object free_mb -Minimum).Minimum
        $row | Add-Member pg_active_mean ([Math]::Round(($series | Measure-Object executing -Average).Average,3))
        $row | Add-Member pool_active_mean ([Math]::Round(($series | Measure-Object active -Average).Average,3))
        $row
    }
}

$columns = $results | ForEach-Object { $_.PSObject.Properties.Name } | Select-Object -Unique
$timeline | Export-Csv "$root/timeline.csv" -UseQuotes AsNeeded -NoTypeInformation
$results | Select-Object -Property $columns | Export-Csv "$root/runs.csv" -UseQuotes AsNeeded -NoTypeInformation
$statements = foreach ($plan in $plans) {
    Import-Csv "build/order-load/$plan/sql.csv" | Where-Object { $_.id -notlike '*-warm' } |
        Select-Object @{n='plan';e={$plan}},*
}
$statements | Export-Csv "$root/sql.csv" -UseQuotes AsNeeded -NoTypeInformation
Import-Csv 'build/order-load/locks/stages.csv','build/order-load/distinct/stages.csv' | Where-Object { $_.id -notlike '*-warm' } |
    Export-Csv "$root/stages.csv" -UseQuotes AsNeeded -NoTypeInformation

$groups = $results | Group-Object plan,auth,pool_max,shape,target,vus
if ($groups.Count -ne 26) { throw 'Incomplete comparison matrix' }
$summary = foreach ($g in $groups) {
    $rows=$g.Group
    if($rows.Count -ne 3) { throw $g.Name }
    $first=$rows[0]
    $record=[ordered]@{}
    foreach($key in 'plan','auth','pool_max','shape','target','vus') { $record[$key]=$first.$key }
    foreach($key in 'sent','drops','orders','http_responses','late_completions','late_commits','samples','blocked_samples',
                    'stock_wait_samples','concurrent_pairs','candidate_pairs','reservation_pairs') {
        $record[$key]=($rows | Measure-Object -Property $key -Sum).Sum
    }
    foreach($key in 'window_started_rps','window_completed_rps','drain_ms','http_mean_active','http_peak','iteration_ms',
                    'mean_ms','p50_ms','p95_ms','p99_ms','app_cpu_pct','k6_cpu_pct','host_cpu_pct','auth_ms','gc_ms',
                    'acquire_ms','pending_mean','pool_active_mean','idle_mean','pg_active_mean','write_ms') {
        $values=@($rows | Where-Object { ![string]::IsNullOrEmpty($_.$key) } | ForEach-Object { [double]$_.$key } | Sort-Object)
        $record[$key]=if($values.Count -eq 3) { $values[1] } else { '' }
        if($key -in 'window_completed_rps','p95_ms') {
            $record[$key+'_min']=$values[0]
            $record[$key+'_max']=$values[2]
        }
    }
    [pscustomobject]$record
}
$summary | Export-Csv "$root/summary.csv" -UseQuotes AsNeeded -NoTypeInformation
