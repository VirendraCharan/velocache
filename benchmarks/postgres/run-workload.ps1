param(
    [Parameter(Mandatory = $true)][string]$ContainerName,
    [Parameter(Mandatory = $true)][string]$DatabasePrefix,
    [Parameter(Mandatory = $true)][string]$EvidenceDirectory,
    [Parameter(Mandatory = $true)][ValidateSet('baseline', 'indexed')][string]$Phase
)

$ErrorActionPreference = 'Stop'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$rawDirectory = Join-Path $EvidenceDirectory "$Phase\raw-plans"
New-Item -ItemType Directory -Path $rawDirectory -Force | Out-Null

$datasets = @(
    @{ Name = "${DatabasePrefix}_uniform_030k"; Profile = 'uniform'; Rows = 30000 },
    @{ Name = "${DatabasePrefix}_uniform_100k"; Profile = 'uniform'; Rows = 100000 },
    @{ Name = "${DatabasePrefix}_uniform_500k"; Profile = 'uniform'; Rows = 500000 },
    @{ Name = "${DatabasePrefix}_skewed_030k"; Profile = 'skewed'; Rows = 30000 },
    @{ Name = "${DatabasePrefix}_skewed_100k"; Profile = 'skewed'; Rows = 100000 },
    @{ Name = "${DatabasePrefix}_skewed_500k"; Profile = 'skewed'; Rows = 500000 }
)
$queries = @(
    @{ Name = 'rare'; Tenant = 'tenant-053'; Endpoint = 'endpoint-053' },
    @{ Name = 'moderate'; Tenant = 'tenant-001'; Endpoint = 'endpoint-002' },
    @{ Name = 'frequent'; Tenant = 'tenant-000'; Endpoint = 'endpoint-000' },
    @{ Name = 'nonexistent'; Tenant = 'tenant-999'; Endpoint = 'endpoint-999' }
)

$workloadFile = Join-Path $PSScriptRoot 'traffic_log_workload.sql'
& docker cp $workloadFile "${ContainerName}:/tmp/traffic_log_workload.sql"
if ($LASTEXITCODE -ne 0) { throw 'Could not copy the workload SQL into the benchmark container' }

$runs = [System.Collections.Generic.List[object]]::new()
$nodes = [System.Collections.Generic.List[object]]::new()
$order = [System.Collections.Generic.List[object]]::new()
$sequence = 0

function Invoke-ExplainPlan([string]$Database, $Query, [string]$PhaseName, [int]$Repetition) {
    $arguments = @(
        'exec', $ContainerName, 'psql', '-X', '-q', '-A', '-t', '-v', 'ON_ERROR_STOP=1',
        '-v', "tenant=$($Query.Tenant)", '-v', "endpoint=$($Query.Endpoint)",
        '-U', 'postgres', '-d', $Database, '-f', '/tmp/traffic_log_workload.sql'
    )
    $output = & docker @arguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "EXPLAIN failed for $Database/$($Query.Name)/$PhaseName/$Repetition"
    }
    $json = ($output -join "`n").Trim()
    if ([string]::IsNullOrWhiteSpace($json)) {
        throw "EXPLAIN returned no JSON for $Database/$($Query.Name)/$PhaseName/$Repetition"
    }
    return $json
}

function Add-PlanNodes($Plan, [string]$Database, [string]$QueryName, [int]$Repetition, [string]$ParentPath) {
    $path = if ([string]::IsNullOrEmpty($ParentPath)) { $Plan.'Node Type' } else { "$ParentPath>$($Plan.'Node Type')" }
    $nodes.Add([pscustomobject]@{
        Database = $Database
        Query = $QueryName
        Repetition = $Repetition
        NodePath = $path
        NodeType = $Plan.'Node Type'
        EstimatedRowsPerLoop = $Plan.'Plan Rows'
        ActualRowsPerLoop = $Plan.'Actual Rows'
        ActualLoops = $Plan.'Actual Loops'
        RowsRemovedByFilterPerLoop = $Plan.'Rows Removed by Filter'
        NodeInclusiveSharedHitBlocks = $Plan.'Shared Hit Blocks'
        NodeInclusiveSharedReadBlocks = $Plan.'Shared Read Blocks'
        WorkersPlanned = $Plan.'Workers Planned'
        WorkersLaunched = $Plan.'Workers Launched'
        WorkerDetailCount = if ($null -eq $Plan.Workers) { 0 } else { @($Plan.Workers).Count }
    })
    foreach ($child in @($Plan.Plans)) {
        if ($null -ne $child) {
            Add-PlanNodes $child $Database $QueryName $Repetition $path
        }
    }
}

foreach ($dataset in $datasets) {
    foreach ($query in $queries) {
        for ($warmup = 1; $warmup -le 3; $warmup++) {
            $sequence++
            $order.Add([pscustomobject]@{
                Sequence = $sequence; Database = $dataset.Name; Query = $query.Name
                Phase = 'warmup'; Repetition = $warmup
            })
            $null = Invoke-ExplainPlan $dataset.Name $query 'warmup' $warmup
        }
    }
    foreach ($query in $queries) {
        for ($repetition = 1; $repetition -le 10; $repetition++) {
            $sequence++
            $order.Add([pscustomobject]@{
                Sequence = $sequence; Database = $dataset.Name; Query = $query.Name
                Phase = 'measured'; Repetition = $repetition
            })
            $json = Invoke-ExplainPlan $dataset.Name $query 'measured' $repetition
            $filename = '{0}_{1}_r{2:D2}.json' -f $dataset.Name, $query.Name, $repetition
            [System.IO.File]::WriteAllText((Join-Path $rawDirectory $filename), $json + "`n", $utf8NoBom)
            $document = ConvertFrom-Json -InputObject $json
            if ($document.Count -ne 1 -or $null -eq $document[0].Plan) {
                throw "Unexpected EXPLAIN JSON shape for $filename"
            }
            $runs.Add([pscustomobject]@{
                Database = $dataset.Name
                Profile = $dataset.Profile
                Rows = $dataset.Rows
                Query = $query.Name
                Repetition = $repetition
                RootPlanNode = $document[0].Plan.'Node Type'
                RootEstimatedRowsPerLoop = $document[0].Plan.'Plan Rows'
                RootActualRowsPerLoop = $document[0].Plan.'Actual Rows'
                RootActualLoops = $document[0].Plan.'Actual Loops'
                RootRowsRemovedByFilterPerLoop = $document[0].Plan.'Rows Removed by Filter'
                WorkersPlanned = $document[0].Plan.'Workers Planned'
                WorkersLaunched = $document[0].Plan.'Workers Launched'
                PlanningTimeMs = $document[0].'Planning Time'
                ExecutionTimeMs = $document[0].'Execution Time'
                RootInclusiveSharedHitBlocks = $document[0].Plan.'Shared Hit Blocks'
                RootInclusiveSharedReadBlocks = $document[0].Plan.'Shared Read Blocks'
                RawPlan = $filename
            })
            Add-PlanNodes $document[0].Plan $dataset.Name $query.Name $repetition ''
        }
    }
}

if ($runs.Count -ne 240) {
    throw "Expected 240 measured plans; got $($runs.Count)"
}

function Get-Median([double[]]$Values) {
    $sorted = @($Values | Sort-Object)
    $middle = [int][Math]::Floor($sorted.Count / 2)
    if (($sorted.Count % 2) -eq 0) {
        return ($sorted[$middle - 1] + $sorted[$middle]) / 2
    }
    return $sorted[$middle]
}

$summary = foreach ($group in ($runs | Group-Object Database, Query)) {
    $items = @($group.Group)
    $planning = @($items | ForEach-Object { [double]$_.PlanningTimeMs })
    $execution = @($items | ForEach-Object { [double]$_.ExecutionTimeMs })
    [pscustomobject]@{
        Database = $items[0].Database
        Profile = $items[0].Profile
        Rows = $items[0].Rows
        Query = $items[0].Query
        PlanNodeTypes = (@($nodes | Where-Object { $_.Database -eq $items[0].Database -and $_.Query -eq $items[0].Query } | Select-Object -ExpandProperty NodeType -Unique) -join ';')
        RootEstimatedRowsPerLoop = $items[0].RootEstimatedRowsPerLoop
        RootActualRowsPerLoop = $items[0].RootActualRowsPerLoop
        RootActualLoops = $items[0].RootActualLoops
        RootRowsRemovedByFilterPerLoop = $items[0].RootRowsRemovedByFilterPerLoop
        WorkersPlanned = (@($items | Select-Object -ExpandProperty WorkersPlanned -Unique) -join ';')
        WorkersLaunched = (@($items | Select-Object -ExpandProperty WorkersLaunched -Unique) -join ';')
        MedianPlanningTimeMs = Get-Median $planning
        MinPlanningTimeMs = ($planning | Measure-Object -Minimum).Minimum
        MaxPlanningTimeMs = ($planning | Measure-Object -Maximum).Maximum
        MedianExecutionTimeMs = Get-Median $execution
        MinExecutionTimeMs = ($execution | Measure-Object -Minimum).Minimum
        MaxExecutionTimeMs = ($execution | Measure-Object -Maximum).Maximum
        MedianRootInclusiveSharedHitBlocks = Get-Median (@($items | ForEach-Object { [double]$_.RootInclusiveSharedHitBlocks }))
        MedianRootInclusiveSharedReadBlocks = Get-Median (@($items | ForEach-Object { [double]$_.RootInclusiveSharedReadBlocks }))
    }
}

$nodeSummary = foreach ($group in ($nodes | Group-Object Database, Query, NodePath, NodeType)) {
    $items = @($group.Group)
    $removed = @($items | Where-Object { $null -ne $_.RowsRemovedByFilterPerLoop -and $_.RowsRemovedByFilterPerLoop -ne '' } | ForEach-Object { [double]$_.RowsRemovedByFilterPerLoop })
    [pscustomobject]@{
        Database = $items[0].Database
        Query = $items[0].Query
        NodePath = $items[0].NodePath
        NodeType = $items[0].NodeType
        EstimatedRowsPerLoop = $items[0].EstimatedRowsPerLoop
        MedianActualRowsPerLoop = Get-Median (@($items | ForEach-Object { [double]$_.ActualRowsPerLoop }))
        MedianActualLoops = Get-Median (@($items | ForEach-Object { [double]$_.ActualLoops }))
        MedianRowsRemovedByFilterPerLoop = if ($removed.Count -gt 0) { Get-Median $removed } else { '' }
        MinRowsRemovedByFilterPerLoop = if ($removed.Count -gt 0) { ($removed | Measure-Object -Minimum).Minimum } else { '' }
        MaxRowsRemovedByFilterPerLoop = if ($removed.Count -gt 0) { ($removed | Measure-Object -Maximum).Maximum } else { '' }
        MedianNodeInclusiveSharedHitBlocks = Get-Median (@($items | ForEach-Object { [double]$_.NodeInclusiveSharedHitBlocks }))
        MedianNodeInclusiveSharedReadBlocks = Get-Median (@($items | ForEach-Object { [double]$_.NodeInclusiveSharedReadBlocks }))
        WorkersPlanned = $items[0].WorkersPlanned
        WorkersLaunched = $items[0].WorkersLaunched
        WorkerDetailCount = $items[0].WorkerDetailCount
    }
}

$runs | Export-Csv -LiteralPath (Join-Path $EvidenceDirectory "$Phase\measured-runs.csv") -NoTypeInformation -Encoding UTF8
$nodes | Export-Csv -LiteralPath (Join-Path $EvidenceDirectory "$Phase\plan-nodes.csv") -NoTypeInformation -Encoding UTF8
$summary | Export-Csv -LiteralPath (Join-Path $EvidenceDirectory "$Phase\summary.csv") -NoTypeInformation -Encoding UTF8
$summary | Export-Csv -LiteralPath (Join-Path $EvidenceDirectory "$Phase\timing-summary.csv") -NoTypeInformation -Encoding UTF8
$nodeSummary | Export-Csv -LiteralPath (Join-Path $EvidenceDirectory "$Phase\plan-node-summary.csv") -NoTypeInformation -Encoding UTF8
$order | Export-Csv -LiteralPath (Join-Path $EvidenceDirectory "$Phase\workload-order.csv") -NoTypeInformation -Encoding UTF8

Write-Output "Phase=$Phase MeasuredPlans=$($runs.Count) SummaryRows=$(@($summary).Count) RawPlans=$($runs.Count)"
