# PowerShell 7. Run from the repository root after orderLoad -PorderPlan=main.
$ErrorActionPreference = 'Stop'
$dir = 'build/order-load/main'
$all = Import-Csv "$dir/runs.csv" | Where-Object { $_.id -notlike '*-warm' }
$sql = Import-Csv "$dir/sql.csv"
if ($all.Count -ne 45) { throw 'Incomplete main experiment' }

function Get-Total($Rows, $Column) {
    ($Rows | Measure-Object -Property $Column -Sum).Sum
}
function Get-WeightedMean($Rows, $Column, $Weight) {
    $sum = 0.0
    foreach ($row in $Rows) { $sum += [double]$row.$Column * [double]$row.$Weight }
    [math]::Round($sum / (Get-Total $Rows $Weight), 4)
}
function Get-Percentile($Sorted, $P) {
    $Sorted[[int][math]::Ceiling($Sorted.Count * $P / 100) - 1]
}

$summary = foreach ($group in ($all | Group-Object auth,pool_max,shape,target)) {
    $runs = $group.Group
    if ($runs.Count -ne 3) { throw "Wrong repeat count: $($group.Name)" }
    $first = $runs[0]
    $ms = [Collections.Generic.List[double]]::new()
    foreach ($run in $runs) {
        if ($run.audit -ne 'PASS' -or $run.sent -ne $run.auth_checks -or $run.orders -ne $run.write_tx) {
            throw "Invalid counters: $($run.id)"
        }
        $samples = [Collections.Generic.List[double]]::new()
        foreach ($line in [IO.File]::ReadLines((Resolve-Path "$dir/$($run.id).log").Path)) {
            if ($line.StartsWith('R,')) { $samples.Add([double]$line.Split(',')[10]) }
        }
        $samples.Sort()
        if ($samples.Count -ne [int]$run.sent -or
            [math]::Abs((Get-Percentile $samples 95) - [double]$run.p95_ms) -gt 0.00001) {
            throw "k6 log mismatch: $($run.id)"
        }
        $ms.AddRange($samples)
    }
    $ms.Sort()
    $locks = $sql | Where-Object { $_.id -in $runs.id -and $_.operation -eq 'lock' }
    if ($locks.Count -ne 3) { throw 'Missing inventory lock statement' }
    $span = Get-Total $runs elapsed_s
    $issued = Get-Total $runs sent
    [pscustomobject][ordered]@{
        auth = $first.auth
        pool = $first.pool_max
        shape = $first.shape
        target = $first.target
        sent = $issued
        drops = Get-Total $runs drops
        issued_rps = [math]::Round($issued / (Get-Total $runs seconds), 2)
        completed_rps = [math]::Round($issued / $span, 2)
        min_rps = ($runs | Measure-Object completed_rps -Minimum).Minimum
        max_rps = ($runs | Measure-Object completed_rps -Maximum).Maximum
        created = Get-Total $runs created
        full = Get-Total $runs full
        partial = Get-Total $runs partial
        empty = Get-Total $runs empty
        goodput = Get-WeightedMean $runs goodput elapsed_s
        mean_ms = [math]::Round(($ms | Measure-Object -Average).Average, 2)
        p50_ms = Get-Percentile $ms 50
        p95_ms = Get-Percentile $ms 95
        p99_ms = Get-Percentile $ms 99
        max_ms = $ms[$ms.Count - 1]
        app_cpu_pct = Get-WeightedMean $runs app_cpu_pct elapsed_s
        k6_cpu_pct = Get-WeightedMean $runs k6_cpu_pct elapsed_s
        auth_ms = Get-WeightedMean $runs auth_ms auth_checks
        acquire_ms = Get-WeightedMean $runs acquire_ms acquires
        pending_mean = Get-WeightedMean $runs pending_mean samples
        write_ms = Get-WeightedMean $runs write_ms write_tx
        lock_sql_ms = Get-WeightedMean $locks mean_ms calls
        db_commit_tps = [math]::Round((Get-Total $runs db_commits) / $span, 2)
        samples = Get-Total $runs samples
        blocked_samples = Get-Total $runs blocked_samples
        stock_wait_samples = Get-Total $runs stock_wait_samples
    }
}
$summary | Export-Csv "$dir/summary.csv" -UseQuotes AsNeeded -NoTypeInformation -Encoding utf8
