# dns_intercept.ps1
# DNS server (no root) to redirect the game host to the capture proxy.
# puzzles-gate-glb.37games.com -> 10.0.2.2 (proxy on the host).
# All other queries are forwarded to a real DNS server (upstream).
#
# Run (administrator rights needed for port 53):
#   powershell -NoProfile -ExecutionPolicy Bypass -File dns_intercept.ps1
# With parameters:
#   -ListenPort 53 -Target "puzzles-gate-glb.37games.com" -AnswerIp "10.0.2.2" -Upstream "8.8.8.8"

param(
    [int]$ListenPort = 53,
    [string]$Target = "puzzles-gate-glb.37games.com",
    [string]$AnswerIp = "10.0.2.2",
    [string]$Upstream = "8.8.8.8"
)

$ErrorActionPreference = "Continue"

$upEnd = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Parse($Upstream), 53)
$targetLower = $Target.ToLower()

Write-Host "[dns] listening UDP $ListenPort : $Target -> $AnswerIp (upstream $Upstream)"

$udp = $null
try {
    # Bind the listen port in the constructor (avoids Bind() overload issues)
    $udp = New-Object System.Net.Sockets.UdpClient([int]$ListenPort)
} catch {
    Write-Host "[dns] ERROR bind $ListenPort : $($_.Exception.Message)"
    Write-Host "[dns] Run as administrator, or check that port 53 is free."
    Write-Host "[dns] Press any key to close..."
    $null = $Host.UI.RawUI.ReadKey("NoEcho,IncludeKeyDown")
    exit 1
}

# Upstream UdpClient for forwarding (connected to the real DNS)
$up = New-Object System.Net.Sockets.UdpClient
$up.Connect($upEnd)

$ipBytes = [System.Net.IPAddress]::Parse($AnswerIp).GetAddressBytes()

while ($true) {
    $ep = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0)

    # KEY: Receive(IPEndPoint) is a ref parameter -> must pass [ref]
    $data = $udp.Receive([ref]$ep)
    if ($null -eq $data) { continue }

    # --- parse QNAME from the query ---
    $off = 12
    $name = ""
    if ($data.Length -gt 12) {
        while ($off -lt $data.Length) {
            $len = $data[$off]
            if ($len -eq 0) { $off++; break }
            if ($off + $len -ge $data.Length) { break }
            $label = -join ($data[($off+1)..($off+$len)] | ForEach-Object { [char]$_ })
            $name += $label + "."
            $off += $len + 1
        }
    }
    $qname = $name.TrimEnd(".").ToLower()

    if ($qname -eq $targetLower) {
        # --- build answer: A -> AnswerIp ---
        $m = New-Object System.IO.MemoryStream
        $m.Write($data, 0, 2)                 # ID
        $m.Write([byte[]]@(0x81,0x80),0,2)   # flags: QR, RD, RA, no error
        $m.Write([byte[]]@(0x00,0x01),0,2)   # QDCOUNT
        $m.Write([byte[]]@(0x00,0x01),0,2)   # ANCOUNT
        $m.Write([byte[]]@(0x00,0x00),0,2)   # NSCOUNT
        $m.Write([byte[]]@(0x00,0x00),0,2)   # ARCOUNT
        # question - copy as is (bytes 12..end)
        if ($data.Length -gt 12) { $m.Write($data, 12, $data.Length - 12) }
        # answer
        $m.Write([byte[]]@(0xC0,0x0C),0,2)               # NAME pointer -> QNAME
        $m.Write([byte[]]@(0x00,0x00,0x00,0x01),0,4)     # TYPE A
        $m.Write([byte[]]@(0x00,0x00,0x00,0x01),0,4)     # CLASS IN
        $m.Write([byte[]]@(0x00,0x00,0x00,0x3C),0,4)     # TTL 60
        $m.Write([byte[]]@(0x00,0x04),0,2)               # RDLENGTH
        $m.Write($ipBytes,0,4)                            # RDATA = AnswerIp
        $payload = $m.ToArray()
        # Send: 3rd arg (IPEndPoint) is NOT ref -> no [ref]
        $udp.Send($payload, $payload.Length, $ep)
        Write-Host "[dns] intercept $qname -> $AnswerIp"
    } else {
        # --- forward to a real DNS ---
        try {
            $up.Send($data, $data.Length)
            $resp = $up.Receive($upEnd)
            $udp.Send($resp, $resp.Length, $ep)
        } catch {
            Write-Host "[dns] forward error for $qname : $($_.Exception.Message)"
        }
    }
}
