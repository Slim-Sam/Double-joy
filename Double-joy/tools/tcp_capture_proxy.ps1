# tcp_capture_proxy.ps1
# TCP proxy-capture for the game gateway (Windows, NO Python needed).
# Listens on a local port, forwards packets to the real server,
# and saves raw bytes in both directions:
#   capture/cap_XXX_c2s.bin  - client(game) -> server
#   capture/cap_XXX_s2c.bin  - server -> client(game)
#   capture/cap_XXX.log      - hexdump with time/direction markers
#
# Run: double-click launcher_proxy.bat (or manually):
#   powershell -NoProfile -ExecutionPolicy Bypass -File tcp_capture_proxy.ps1
# With parameters:
#   -Listen "0.0.0.0:8085" -Target "puzzles-gate-glb.37games.com:8085" -Out capture

param(
    [string]$Listen = "0.0.0.0:8085",
    [string]$Target = "puzzles-gate-glb.37games.com:8085",
    [string]$Out = "capture"
)

$ErrorActionPreference = "Continue"

# --- parse parameters ---
$listenHost = $Listen.Split(":")[0]
$listenPort = [int]$Listen.Split(":")[1]
$targetHost = $Target.Split(":")[0]
$targetPort = [int]$Target.Split(":")[1]

if (-not (Test-Path $Out)) {
    New-Item -ItemType Directory -Path $Out | Out-Null
}

$script:connCounter = 0

# --- one direction of traffic ---
function Copy-Direction {
    param(
        [System.Net.Sockets.TcpClient]$Src,
        [System.Net.Sockets.TcpClient]$Dst,
        [string]$FilePath,
        [string]$LogPath,
        [string]$Direction
    )
    try {
        $srcStream = $Src.GetStream()
        $dstStream = $Dst.GetStream()
        $out = [System.IO.File]::Open($FilePath, [System.IO.FileMode]::OpenOrCreate,
                                      [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
        $logOut = New-Object System.IO.StreamWriter($LogPath, $true, [System.Text.Encoding]::UTF8)
        $buf = New-Object byte[] 65536
        while ($true) {
            $n = $srcStream.Read($buf, 0, $buf.Length)
            if ($n -le 0) { break }
            $out.Write($buf, 0, $n)
            $out.Flush()
            $dstStream.Write($buf, 0, $n)
            $hex = -join ($buf[0..($n-1)] | ForEach-Object { $_.ToString("x2") })
            $asc = -join ($buf[0..($n-1)] | ForEach-Object { if ($_ -ge 32 -and $_ -lt 127) { [char]$_ } else { "." } })
            $line = "{0} [{1}] {2} | {3}" -f (Get-Date -Format "HH:mm:ss"), $Direction, $hex, $asc
            $logOut.WriteLine($line)
            $logOut.Flush()
        }
    } catch {
        # connection broken - direction finished
    } finally {
        try { $out.Close() } catch {}
        try { $logOut.Close() } catch {}
    }
}

Write-Host "[proxy] listening $Listen -> $Target"
Write-Host "[proxy] capture dir: $Out/"
Write-Host "[proxy] waiting for connection from BlueStacks..."

$listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Parse($listenHost), $listenPort)
$listener.Start()

try {
    while ($true) {
        $client = $listener.AcceptTcpClient()
        $script:connCounter++
        $id = $script:connCounter

        $c2sFile = Join-Path $Out ("cap_{0:d3}_c2s.bin" -f $id)
        $s2cFile = Join-Path $Out ("cap_{0:d3}_s2c.bin" -f $id)
        $logFile = Join-Path $Out ("cap_{0:d3}.log" -f $id)

        [System.IO.File]::WriteAllText($logFile, "=== conn {0} {1} -> {2}`n" -f $id, (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $Target)

        try {
            $upstream = New-Object System.Net.Sockets.TcpClient($targetHost, $targetPort)
        } catch {
            Write-Host ("[{0}] WARN: cannot connect to {1}: {2}" -f $id, $Target, $_.Exception.Message)
            try { $client.Close() } catch {}
            continue
        }

        Write-Host ("[{0}] OK connection {1} -> {2}" -f $id, $client.Client.RemoteEndPoint, $Target)

        $t1 = [System.Threading.Thread]::new({
            Copy-Direction -Src $client -Dst $upstream -FilePath $c2sFile -LogPath $logFile -Direction "c2s"
        })
        $t2 = [System.Threading.Thread]::new({
            Copy-Direction -Src $upstream -Dst $client -FilePath $s2cFile -LogPath $logFile -Direction "s2c"
        })
        $t1.Start()
        $t2.Start()

        $t1.Join()
        $t2.Join()

        Write-Host ("[{0}] connection closed" -f $id)
        try { $client.Close() } catch {}
        try { $upstream.Close() } catch {}
    }
}
finally {
    $listener.Stop()
}
