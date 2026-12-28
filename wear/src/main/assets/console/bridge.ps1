param(
    [int]$Port = 18765,
    [string]$Root = "",
    [string]$Token = "",
    [string]$Origin = ""
)

$ErrorActionPreference = "Stop"

$BridgeId = "krono-ephemeral-v1"
$MaxFileBytes = 262144
$MaxPutBodyBytes = 524288
$MaxExecBodyBytes = 65536
$MaxExecCmdChars = 8192
$MaxExecOutputBytes = 65536
$MaxDirEntries = 1000
$DefaultTimeoutSec = 15.0
$MaxTimeoutSec = 60.0
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$Utf8Strict = New-Object System.Text.UTF8Encoding($false, $true)

function Normalize-Origin([string]$Raw) {
    if ([string]::IsNullOrWhiteSpace($Raw)) { return "" }
    $v = $Raw.Trim()
    if ($v -eq "*" -or $v.Equals("null", [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "wildcard or null origin is forbidden"
    }
    $uri = $null
    if (-not [System.Uri]::TryCreate($v, [System.UriKind]::Absolute, [ref]$uri)) {
        throw "origin is not a valid absolute URI"
    }
    $scheme = $uri.Scheme.ToLowerInvariant()
    if ($scheme -ne "http" -and $scheme -ne "https") {
        throw "origin scheme must be http or https"
    }
    if (-not [string]::IsNullOrEmpty($uri.UserInfo) -or -not [string]::IsNullOrEmpty($uri.Query) -or -not [string]::IsNullOrEmpty($uri.Fragment)) {
        throw "origin must not contain userinfo, query, or fragment"
    }
    if (-not [string]::IsNullOrEmpty($uri.AbsolutePath) -and $uri.AbsolutePath -ne "/") {
        throw "origin must not contain a path"
    }
    $hostName = $uri.Host.ToLowerInvariant()
    if ([string]::IsNullOrWhiteSpace($hostName)) {
        throw "origin host is missing"
    }
    if ($uri.IsDefaultPort) {
        return "${scheme}://${hostName}"
    }
    return "${scheme}://${hostName}:$($uri.Port)"
}

function Test-TokenEquals([string]$Provided, [string]$Expected) {
    if ([string]::IsNullOrEmpty($Provided) -or [string]::IsNullOrEmpty($Expected)) {
        return $false
    }
    $a = $Utf8NoBom.GetBytes($Provided)
    $b = $Utf8NoBom.GetBytes($Expected)
    $maxLen = [Math]::Max($a.Length, $b.Length)
    $diff = $a.Length -bxor $b.Length
    for ($i = 0; $i -lt $maxLen; $i++) {
        $ba = if ($i -lt $a.Length) { [int]$a[$i] } else { 0 }
        $bb = if ($i -lt $b.Length) { [int]$b[$i] } else { 0 }
        $diff = $diff -bor ($ba -bxor $bb)
    }
    return ($diff -eq 0)
}

function Compare-DirectoryEntryKey($Left, $Right) {
    $leftRank = [int]$Left.SortType
    $rightRank = [int]$Right.SortType
    $comparison = $leftRank.CompareTo($rightRank)
    if ($comparison -eq 0) {
        $comparison = [string]::Compare([string]$Left.SortName, [string]$Right.SortName, [System.StringComparison]::CurrentCulture)
    }
    if ($comparison -eq 0) {
        $leftOrdinal = [long]$Left.Ordinal
        $rightOrdinal = [long]$Right.Ordinal
        $comparison = $leftOrdinal.CompareTo($rightOrdinal)
    }
    return $comparison
}

function Add-DirectoryEntryToHeap([System.Collections.Generic.List[object]]$Heap, [object]$Entry, [int]$Limit) {
    if ($Heap.Count -lt $Limit) {
        [void]$Heap.Add($Entry)
        $index = $Heap.Count - 1
        while ($index -gt 0) {
            $parent = [int][Math]::Floor(($index - 1) / 2)
            if ((Compare-DirectoryEntryKey $Heap[$index] $Heap[$parent]) -le 0) { break }
            $temp = $Heap[$parent]
            $Heap[$parent] = $Heap[$index]
            $Heap[$index] = $temp
            $index = $parent
        }
        return
    }

    if ((Compare-DirectoryEntryKey $Entry $Heap[0]) -ge 0) { return }
    $Heap[0] = $Entry
    $index = 0
    while ($true) {
        $left = 2 * $index + 1
        if ($left -ge $Heap.Count) { break }
        $right = $left + 1
        $largest = $left
        if ($right -lt $Heap.Count -and (Compare-DirectoryEntryKey $Heap[$right] $Heap[$left]) -gt 0) {
            $largest = $right
        }
        if ((Compare-DirectoryEntryKey $Heap[$largest] $Heap[$index]) -le 0) { break }
        $temp = $Heap[$index]
        $Heap[$index] = $Heap[$largest]
        $Heap[$largest] = $temp
        $index = $largest
    }
}

function Resolve-SafePath([string]$RootFull, [string]$RawPath, [bool]$AllowRoot) {
    if ($null -eq $RawPath) { return @{ Error = 400; Code = "bad_path" } }
    if ($RawPath.IndexOf([char]0) -ge 0) { return @{ Error = 403; Code = "path_outside_root" } }
    $text = $RawPath.Trim()
    if ($text -eq "" -or $text -eq ".") {
        if ($AllowRoot) { return @{ Full = $RootFull; Rel = "" } }
        return @{ Error = 400; Code = "bad_path" }
    }
    if ($text.StartsWith("/") -or $text.StartsWith("\") -or [System.IO.Path]::IsPathRooted($text)) {
        return @{ Error = 403; Code = "path_outside_root" }
    }
    $unified = $text -replace "\\", "/"
    $parts = New-Object System.Collections.Generic.List[string]
    foreach ($seg in $unified.Split("/")) {
        if ($seg -eq "" -or $seg -eq ".") { continue }
        if ($seg -eq ".." -or $seg.Contains(":")) {
            return @{ Error = 403; Code = "path_outside_root" }
        }
        $parts.Add($seg)
    }
    if ($parts.Count -eq 0) {
        if ($AllowRoot) { return @{ Full = $RootFull; Rel = "" } }
        return @{ Error = 400; Code = "bad_path" }
    }
    $combined = $RootFull
    foreach ($seg in $parts) {
        $combined = [System.IO.Path]::Combine($combined, $seg)
    }
    $full = [System.IO.Path]::GetFullPath($combined)
    $rootPrefix = $RootFull.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar) + [System.IO.Path]::DirectorySeparatorChar
    $inside = $full.Equals($RootFull, [System.StringComparison]::OrdinalIgnoreCase) -or $full.StartsWith($rootPrefix, [System.StringComparison]::OrdinalIgnoreCase)
    if (-not $inside) {
        return @{ Error = 403; Code = "path_outside_root" }
    }
    # Reject symlinks/junctions on target or intermediate path segments inside root.
    $probe = $RootFull
    foreach ($seg in $parts) {
        $probe = [System.IO.Path]::Combine($probe, $seg)
        if (Test-Path -LiteralPath $probe) {
            $attr = [System.IO.File]::GetAttributes($probe)
            if (($attr -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                return @{ Error = 403; Code = "path_outside_root" }
            }
        }
    }
    return @{ Full = $full; Rel = ($parts -join "/") }
}

function Parse-QueryString([string]$Query) {
    $map = @{}
    if ([string]::IsNullOrEmpty($Query)) { return $map }
    $q = if ($Query.StartsWith("?")) { $Query.Substring(1) } else { $Query }
    if ([string]::IsNullOrEmpty($q)) { return $map }
    foreach ($pair in $q.Split("&")) {
        if ([string]::IsNullOrEmpty($pair)) { continue }
        $idx = $pair.IndexOf("=")
        if ($idx -lt 0) {
            $k = [System.Uri]::UnescapeDataString(($pair -replace "\+", " "))
            $map[$k] = ""
        } else {
            $k = [System.Uri]::UnescapeDataString(($pair.Substring(0, $idx) -replace "\+", " "))
            $v = [System.Uri]::UnescapeDataString(($pair.Substring($idx + 1) -replace "\+", " "))
            $map[$k] = $v
        }
    }
    return $map
}

function Send-HttpResponse($Stream, [int]$Status, [string]$Reason, [byte[]]$Body, [string]$ContentType, [hashtable]$ExtraHeaders) {
    $sb = New-Object System.Text.StringBuilder
    [void]$sb.Append("HTTP/1.1 $Status $Reason`r`n")
    if (-not [string]::IsNullOrEmpty($ContentType)) {
        [void]$sb.Append("Content-Type: $ContentType`r`n")
    }
    $len = if ($null -ne $Body) { $Body.Length } else { 0 }
    [void]$sb.Append("Content-Length: $len`r`n")
    [void]$sb.Append("Cache-Control: no-store`r`n")
    [void]$sb.Append("X-Content-Type-Options: nosniff`r`n")
    [void]$sb.Append("Connection: close`r`n")
    if ($null -ne $ExtraHeaders) {
        foreach ($k in $ExtraHeaders.Keys) {
            [void]$sb.Append("${k}: $($ExtraHeaders[$k])`r`n")
        }
    }
    [void]$sb.Append("`r`n")
    $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($sb.ToString())
    $Stream.Write($headerBytes, 0, $headerBytes.Length)
    if ($len -gt 0) {
        $Stream.Write($Body, 0, $len)
    }
    $Stream.Flush()
}

function Send-Json($Stream, [int]$Status, [string]$Reason, $Payload, [string]$MatchedOrigin) {
    $json = ConvertTo-Json -InputObject $Payload -Depth 8 -Compress
    $bytes = $Utf8NoBom.GetBytes($json)
    $extra = @{}
    if (-not [string]::IsNullOrEmpty($MatchedOrigin) -and $MatchedOrigin -ne "__invalid__") {
        $extra["Access-Control-Allow-Origin"] = $MatchedOrigin
        $extra["Vary"] = "Origin"
    }
    Send-HttpResponse $Stream $Status $Reason $bytes "application/json; charset=utf-8" $extra
}

function Read-HttpRequest($Stream) {
    $mem = New-Object System.IO.MemoryStream
    $buf = New-Object byte[] 1
    $tail = New-Object System.Collections.Generic.List[byte]
    $found = $false
    while ($mem.Length -lt 16384) {
        $n = $Stream.Read($buf, 0, 1)
        if ($n -le 0) { break }
        $b = $buf[0]
        $mem.WriteByte($b)
        $tail.Add($b)
        if ($tail.Count -gt 4) { $tail.RemoveAt(0) }
        if ($tail.Count -eq 4 -and $tail[0] -eq 13 -and $tail[1] -eq 10 -and $tail[2] -eq 13 -and $tail[3] -eq 10) {
            $found = $true
            break
        }
    }
    if (-not $found) { return $null }
    $headerText = [System.Text.Encoding]::ASCII.GetString($mem.ToArray())
    $lines = $headerText -split "`r`n"
    if ($lines.Count -lt 1) { return $null }
    $reqParts = $lines[0] -split " "
    if ($reqParts.Count -lt 2) { return $null }
    $method = $reqParts[0].ToUpperInvariant()
    $target = $reqParts[1]
    $headers = @{}
    for ($i = 1; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        if ([string]::IsNullOrEmpty($line)) { continue }
        $colon = $line.IndexOf(":")
        if ($colon -gt 0) {
            $name = $line.Substring(0, $colon).Trim().ToLowerInvariant()
            $val = $line.Substring($colon + 1).Trim()
            $headers[$name] = $val
        }
    }
    return @{ Method = $method; Target = $target; Headers = $headers }
}

function Read-ExactBytes($Stream, [int]$Count) {
    $data = New-Object byte[] $Count
    $offset = 0
    while ($offset -lt $Count) {
        $n = $Stream.Read($data, $offset, $Count - $offset)
        if ($n -le 0) { throw "unexpected EOF" }
        $offset += $n
    }
    return $data
}

function Invoke-BoundedExec([string]$RootFull, [string]$Cmd, [double]$TimeoutSec) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $env:ComSpec
    $psi.Arguments = "/d /c " + $Cmd
    $psi.WorkingDirectory = $RootFull
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    [void]$proc.Start()

    $outBuf = New-Object byte[] 4096
    $errBuf = New-Object byte[] 4096
    $outMs = New-Object System.IO.MemoryStream
    $errMs = New-Object System.IO.MemoryStream
    $truncated = $false
    $timedOut = $false
    $outTask = $proc.StandardOutput.BaseStream.ReadAsync($outBuf, 0, $outBuf.Length)
    $errTask = $proc.StandardError.BaseStream.ReadAsync($errBuf, 0, $errBuf.Length)
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSec)

    while ($null -ne $outTask -or $null -ne $errTask) {
        if ($null -ne $outTask -and $outTask.IsCompleted) {
            $n = $outTask.GetAwaiter().GetResult()
            if ($n -gt 0) {
                $rem = $MaxExecOutputBytes - [int]$outMs.Length
                if ($rem -gt 0) {
                    $take = [Math]::Min($n, $rem)
                    $outMs.Write($outBuf, 0, $take)
                    if ($take -lt $n) { $truncated = $true }
                } else {
                    $truncated = $true
                }
                $outTask = $proc.StandardOutput.BaseStream.ReadAsync($outBuf, 0, $outBuf.Length)
            } else {
                $outTask = $null
            }
            continue
        }
        if ($null -ne $errTask -and $errTask.IsCompleted) {
            $n = $errTask.GetAwaiter().GetResult()
            if ($n -gt 0) {
                $rem = $MaxExecOutputBytes - [int]$errMs.Length
                if ($rem -gt 0) {
                    $take = [Math]::Min($n, $rem)
                    $errMs.Write($errBuf, 0, $take)
                    if ($take -lt $n) { $truncated = $true }
                } else {
                    $truncated = $true
                }
                $errTask = $proc.StandardError.BaseStream.ReadAsync($errBuf, 0, $errBuf.Length)
            } else {
                $errTask = $null
            }
            continue
        }
        if ([DateTime]::UtcNow -ge $deadline) {
            $timedOut = $true
            try {
                & taskkill /T /F /PID $proc.Id 2>$null | Out-Null
            } catch {}
            try { $proc.Kill() } catch {}
            break
        }
        $tasks = New-Object System.Collections.Generic.List[System.Threading.Tasks.Task]
        if ($null -ne $outTask) { $tasks.Add($outTask) }
        if ($null -ne $errTask) { $tasks.Add($errTask) }
        if ($tasks.Count -gt 0) {
            $waitMs = [int][Math]::Max(1, [Math]::Min(50, ($deadline - [DateTime]::UtcNow).TotalMilliseconds))
            [void][System.Threading.Tasks.Task]::WaitAny($tasks.ToArray(), $waitMs)
        }
    }

    if (-not $proc.HasExited) {
        [void]$proc.WaitForExit(1500)
    }
    $exitCode = if ($proc.HasExited) { [int]$proc.ExitCode } else { -1 }
    $stdoutText = $Utf8NoBom.GetString($outMs.ToArray())
    $stderrText = $Utf8NoBom.GetString($errMs.ToArray())
    $outMs.Dispose()
    $errMs.Dispose()
    $proc.Dispose()

    return @{
        ok = $true
        exitCode = $exitCode
        stdout = $stdoutText
        stderr = $stderrText
        timedOut = $timedOut
        truncated = $truncated
    }
}

if ($Port -lt 1 -or $Port -gt 65535) {
    [Console]::Error.WriteLine("Error: -Port must be between 1 and 65535")
    exit 2
}
$TokenClean = if ($null -ne $Token) { $Token.Trim() } else { "" }
if ([string]::IsNullOrEmpty($TokenClean) -or $TokenClean -match "\s") {
    [Console]::Error.WriteLine("Error: -Token is required and must not contain whitespace")
    exit 2
}
if ([string]::IsNullOrWhiteSpace($Root) -or -not (Test-Path -LiteralPath $Root -PathType Container)) {
    [Console]::Error.WriteLine("Error: -Root must point to an existing directory")
    exit 2
}
$RootFull = [System.IO.Path]::GetFullPath($Root)
if ($RootFull.Length -gt 3) {
    $RootFull = $RootFull.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
}
$RootName = [System.IO.Path]::GetFileName($RootFull)
if ([string]::IsNullOrEmpty($RootName)) { $RootName = $RootFull }

try {
    $AllowedOrigin = Normalize-Origin $Origin
} catch {
    [Console]::Error.WriteLine("Error: invalid -Origin: $($_.Exception.Message)")
    exit 2
}

$Listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, $Port)
try {
    $Listener.Start()
} catch {
    [Console]::Error.WriteLine("Error: cannot bind 127.0.0.1:${Port}: $($_.Exception.Message)")
    exit 1
}

Write-Host "KRONO ephemeral bridge listening on http://127.0.0.1:$Port (root=$RootName, origin=$(if ($AllowedOrigin) { $AllowedOrigin } else { 'none' }), token=in-memory)"

try {
    while ($true) {
        $client = $Listener.AcceptTcpClient()
        try {
            $client.ReceiveTimeout = 10000
            $client.SendTimeout = 10000
            $stream = $client.GetStream()
            $req = Read-HttpRequest $stream
            if ($null -eq $req) { continue }

            $originState = ""
            if ($req.Headers.ContainsKey("origin") -and -not [string]::IsNullOrWhiteSpace($req.Headers["origin"])) {
                try {
                    $norm = Normalize-Origin $req.Headers["origin"]
                    if (-not [string]::IsNullOrEmpty($AllowedOrigin) -and $norm -eq $AllowedOrigin) {
                        $originState = $AllowedOrigin
                    } else {
                        $originState = "__invalid__"
                    }
                } catch {
                    $originState = "__invalid__"
                }
            }

            if ($req.Method -eq "OPTIONS") {
                if ([string]::IsNullOrEmpty($originState) -or $originState -eq "__invalid__") {
                    Send-Json $stream 403 "Forbidden" @{ ok = $false; error = "forbidden_origin" } ""
                    continue
                }
                $cors = @{
                    "Access-Control-Allow-Origin" = $originState
                    "Vary" = "Origin"
                    "Access-Control-Allow-Methods" = "GET, PUT, POST, OPTIONS"
                    "Access-Control-Allow-Headers" = "X-Bridge-Token, Content-Type"
                    "Access-Control-Max-Age" = "600"
                }
                if ($req.Headers.ContainsKey("access-control-request-private-network") -and $req.Headers["access-control-request-private-network"].Equals("true", [System.StringComparison]::OrdinalIgnoreCase)) {
                    $cors["Access-Control-Allow-Private-Network"] = "true"
                }
                Send-HttpResponse $stream 204 "No Content" ([byte[]]@()) "" $cors
                continue
            }

            if ($originState -eq "__invalid__") {
                Send-Json $stream 403 "Forbidden" @{ ok = $false; error = "forbidden_origin" } ""
                continue
            }

            $providedToken = if ($req.Headers.ContainsKey("x-bridge-token")) { $req.Headers["x-bridge-token"] } else { "" }
            if (-not (Test-TokenEquals $providedToken $TokenClean)) {
                Send-Json $stream 401 "Unauthorized" @{ ok = $false; error = "unauthorized" } $originState
                continue
            }

            $qIdx = $req.Target.IndexOf("?")
            $path = if ($qIdx -ge 0) { $req.Target.Substring(0, $qIdx) } else { $req.Target }
            $query = if ($qIdx -ge 0) { Parse-QueryString $req.Target.Substring($qIdx) } else { @{} }

            if ($req.Method -eq "GET" -and $path -eq "/health") {
                Send-Json $stream 200 "OK" @{ ok = $true; bridge = $BridgeId; rootName = $RootName } $originState
                continue
            }

            if ($req.Method -eq "GET" -and $path -eq "/files") {
                $rel = if ($query.ContainsKey("path")) { [string]$query["path"] } else { "" }
                $resolved = Resolve-SafePath $RootFull $rel $true
                if ($resolved.ContainsKey("Error")) {
                    Send-Json $stream $resolved.Error "Forbidden" @{ ok = $false; error = $resolved.Code } $originState
                    continue
                }
                if (-not (Test-Path -LiteralPath $resolved.Full -PathType Container)) {
                    Send-Json $stream 404 "Not Found" @{ ok = $false; error = "not_a_directory" } $originState
                    continue
                }
                $entryCount = [int[]]::new(1)
                $heap = New-Object System.Collections.Generic.List[object]
                Get-ChildItem -LiteralPath $resolved.Full -Force | ForEach-Object {
                    $item = $_
                    $entryCount[0]++
                    $isLink = (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)
                    if ($isLink) {
                        $entryType = "symlink"
                        $entrySize = 0
                    } elseif ($item.PSIsContainer) {
                        $entryType = "dir"
                        $entrySize = 0
                    } else {
                        $entryType = "file"
                        $entrySize = [int64]$item.Length
                    }
                    $entry = @{
                        name = $item.Name
                        type = $entryType
                        size = $entrySize
                        SortType = if ($entryType -eq "dir") { 0 } else { 1 }
                        SortName = $item.Name.ToLowerInvariant()
                        Ordinal = $entryCount[0]
                    }
                    Add-DirectoryEntryToHeap $heap $entry $MaxDirEntries
                }
                $sorted = @(
                    $heap |
                        Sort-Object -Property @{ Expression = { $_.SortType } }, @{ Expression = { $_.SortName } }, @{ Expression = { $_.Ordinal } } |
                        ForEach-Object { @{ name = $_.name; type = $_.type; size = $_.size } }
                )
                $truncated = $entryCount[0] -gt $MaxDirEntries
                Send-Json $stream 200 "OK" @{ ok = $true; path = $resolved.Rel; entries = $sorted; truncated = $truncated } $originState
                continue
            }

            if ($req.Method -eq "GET" -and $path -eq "/file") {
                $rel = if ($query.ContainsKey("path")) { [string]$query["path"] } else { "" }
                $resolved = Resolve-SafePath $RootFull $rel $false
                if ($resolved.ContainsKey("Error")) {
                    Send-Json $stream $resolved.Error "Error" @{ ok = $false; error = $resolved.Code } $originState
                    continue
                }
                if (-not (Test-Path -LiteralPath $resolved.Full)) {
                    Send-Json $stream 404 "Not Found" @{ ok = $false; error = "not_found" } $originState
                    continue
                }
                if (Test-Path -LiteralPath $resolved.Full -PathType Container) {
                    Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "is_directory" } $originState
                    continue
                }
                $info = Get-Item -LiteralPath $resolved.Full -Force
                if ($info.Length -gt $MaxFileBytes) {
                    Send-Json $stream 413 "Payload Too Large" @{ ok = $false; error = "file_too_large" } $originState
                    continue
                }
                $rawBytes = [System.IO.File]::ReadAllBytes($resolved.Full)
                if ($rawBytes.Length -gt $MaxFileBytes) {
                    Send-Json $stream 413 "Payload Too Large" @{ ok = $false; error = "file_too_large" } $originState
                    continue
                }
                try {
                    $text = $Utf8Strict.GetString($rawBytes)
                } catch {
                    Send-Json $stream 415 "Unsupported Media Type" @{ ok = $false; error = "not_utf8" } $originState
                    continue
                }
                Send-Json $stream 200 "OK" @{ ok = $true; path = $resolved.Rel; content = $text; bytes = $rawBytes.Length } $originState
                continue
            }

            if (($req.Method -eq "PUT" -and $path -eq "/file") -or ($req.Method -eq "POST" -and $path -eq "/exec")) {
                if ($req.Headers.ContainsKey("transfer-encoding") -and $req.Headers["transfer-encoding"].ToLowerInvariant().Contains("chunked")) {
                    Send-Json $stream 411 "Length Required" @{ ok = $false; error = "length_required" } $originState
                    continue
                }
                if (-not $req.Headers.ContainsKey("content-length")) {
                    Send-Json $stream 411 "Length Required" @{ ok = $false; error = "length_required" } $originState
                    continue
                }
                $contentLength = 0
                if (-not [int]::TryParse($req.Headers["content-length"], [ref]$contentLength) -or $contentLength -lt 0) {
                    Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "bad_content_length" } $originState
                    continue
                }
                $cap = if ($path -eq "/file") { $MaxPutBodyBytes } else { $MaxExecBodyBytes }
                if ($contentLength -gt $cap) {
                    Send-Json $stream 413 "Payload Too Large" @{ ok = $false; error = "body_too_large" } $originState
                    continue
                }
                $bodyBytes = if ($contentLength -gt 0) { Read-ExactBytes $stream $contentLength } else { [byte[]]@() }
                try {
                    $payload = $Utf8Strict.GetString($bodyBytes) | ConvertFrom-Json
                } catch {
                    Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "bad_json" } $originState
                    continue
                }

                if ($path -eq "/file") {
                    if ($null -eq $payload -or -not ($payload.path -is [string]) -or -not ($payload.content -is [string])) {
                        Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "bad_request" } $originState
                        continue
                    }
                    $encoded = $Utf8NoBom.GetBytes($payload.content)
                    if ($encoded.Length -gt $MaxFileBytes) {
                        Send-Json $stream 413 "Payload Too Large" @{ ok = $false; error = "file_too_large" } $originState
                        continue
                    }
                    $resolved = Resolve-SafePath $RootFull $payload.path $false
                    if ($resolved.ContainsKey("Error")) {
                        Send-Json $stream $resolved.Error "Error" @{ ok = $false; error = $resolved.Code } $originState
                        continue
                    }
                    $parent = [System.IO.Path]::GetDirectoryName($resolved.Full)
                    if (-not (Test-Path -LiteralPath $parent -PathType Container)) {
                        Send-Json $stream 404 "Not Found" @{ ok = $false; error = "parent_not_found" } $originState
                        continue
                    }
                    if (Test-Path -LiteralPath $resolved.Full -PathType Container) {
                        Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "is_directory" } $originState
                        continue
                    }
                    [System.IO.File]::WriteAllBytes($resolved.Full, $encoded)
                    Send-Json $stream 200 "OK" @{ ok = $true; path = $resolved.Rel; bytes = $encoded.Length } $originState
                    continue
                }

                if ($null -eq $payload -or -not ($payload.cmd -is [string]) -or [string]::IsNullOrWhiteSpace($payload.cmd) -or $payload.cmd.Length -gt $MaxExecCmdChars) {
                    Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "bad_cmd" } $originState
                    continue
                }
                $timeoutSec = $DefaultTimeoutSec
                if ($null -ne $payload.PSObject.Properties["timeoutSec"]) {
                    $rawTo = $payload.timeoutSec
                    if ($rawTo -is [bool]) {
                        Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "bad_timeout" } $originState
                        continue
                    }
                    $parsedTo = 0.0
                    if (-not [double]::TryParse([string]$rawTo, [ref]$parsedTo) -or [double]::IsNaN($parsedTo) -or [double]::IsInfinity($parsedTo) -or $parsedTo -le 0) {
                        Send-Json $stream 400 "Bad Request" @{ ok = $false; error = "bad_timeout" } $originState
                        continue
                    }
                    $timeoutSec = [Math]::Min($parsedTo, $MaxTimeoutSec)
                }
                $execResult = Invoke-BoundedExec $RootFull $payload.cmd $timeoutSec
                Send-Json $stream 200 "OK" $execResult $originState
                continue
            }

            Send-Json $stream 404 "Not Found" @{ ok = $false; error = "not_found" } $originState
        } catch {
            try {
                Send-Json $client.GetStream() 500 "Internal Server Error" @{ ok = $false; error = "internal" } ""
            } catch {}
        } finally {
            $client.Close()
        }
    }
} finally {
    $Listener.Stop()
}
