# Veyra Quest Stream - servidor local (sin dependencias: solo Windows PowerShell 5.1+)
# - Sirve la carpeta www/ por HTTP (localhost / adb reverse) y HTTPS (red local, necesario para WebXR en el Quest)
# - Hace de canal de senalizacion WebRTC (buzones con sondeo corto)
# - Sustituye los candidatos ICE mDNS (*.local) por la IP real del equipo que los envia
param(
    [int]$HttpsPort = 8443,
    [int]$HttpPort = 8080
)
$ErrorActionPreference = 'Stop'
$Root = (Resolve-Path (Join-Path $PSScriptRoot 'www')).Path

function Get-LanIPs {
    $list = @()
    foreach ($ni in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
        if ($ni.OperationalStatus -ne 'Up') { continue }
        if ($ni.NetworkInterfaceType -eq 'Loopback' -or $ni.NetworkInterfaceType -eq 'Tunnel') { continue }
        $props = $ni.GetIPProperties()
        $hasGw = @($props.GatewayAddresses | Where-Object {
                $_.Address.AddressFamily -eq 'InterNetwork' -and $_.Address.ToString() -ne '0.0.0.0' }).Count -gt 0
        foreach ($ua in $props.UnicastAddresses) {
            if ($ua.Address.AddressFamily -ne 'InterNetwork') { continue }
            $ip = $ua.Address.ToString()
            if ($ip.StartsWith('169.254.')) { continue }
            $list += [pscustomobject]@{ ip = $ip; gw = [int]$hasGw }
        }
    }
    return @($list | Sort-Object -Property gw -Descending | ForEach-Object { $_.ip })
}

$ips = @(Get-LanIPs)
$primary = if ($ips.Count) { $ips[0] } else { '127.0.0.1' }

# --- Certificado autofirmado (almacen del usuario, sin admin) -------------------------------
$friendly = 'Veyra Quest Stream'
$cert = Get-ChildItem Cert:\CurrentUser\My | Where-Object {
    $_.FriendlyName -eq $friendly -and $_.NotAfter -gt (Get-Date).AddDays(7) -and $_.HasPrivateKey } |
    Sort-Object NotAfter -Descending | Select-Object -First 1
if ($cert) {
    $sanExt = $cert.Extensions | Where-Object { $_.Oid.Value -eq '2.5.29.17' }
    $san = if ($sanExt) { $sanExt.Format($false) } else { '' }
    foreach ($ip in $ips) {
        if ($san -notmatch ('(^|[^0-9])' + [regex]::Escape($ip) + '($|[^0-9])')) { $cert = $null; break }
    }
}
if (-not $cert) {
    Get-ChildItem Cert:\CurrentUser\My | Where-Object { $_.FriendlyName -eq $friendly } | Remove-Item -ErrorAction SilentlyContinue
    $sanText = '2.5.29.17={text}DNS=localhost&IPAddress=127.0.0.1' + (($ips | ForEach-Object { "&IPAddress=$_" }) -join '')
    $cert = New-SelfSignedCertificate -Subject 'CN=Veyra Quest Stream' -FriendlyName $friendly `
        -CertStoreLocation Cert:\CurrentUser\My -TextExtension @($sanText) `
        -KeyAlgorithm RSA -KeyLength 2048 -NotAfter (Get-Date).AddYears(2)
    Write-Host "Certificado autofirmado creado para: localhost, $($ips -join ', ')" -ForegroundColor DarkGray
}

# --- Estado compartido entre hilos --------------------------------------------------------
$types = @{
    '.html' = 'text/html; charset=utf-8'; '.js' = 'text/javascript; charset=utf-8'; '.css' = 'text/css; charset=utf-8'
    '.json' = 'application/json; charset=utf-8'; '.svg' = 'image/svg+xml'; '.png' = 'image/png'; '.ico' = 'image/x-icon'
    '.webmanifest' = 'application/manifest+json'; '.txt' = 'text/plain; charset=utf-8'
}
$state = [hashtable]::Synchronized(@{
        Cert = $cert; Root = $Root; LanIP = $primary; IPs = [string[]]$ips
        HttpsPort = $HttpsPort; HttpPort = $HttpPort; Types = $types
        Boxes = @{}; Seen = @{}
        Log = New-Object 'System.Collections.Concurrent.ConcurrentQueue[string]'
    })

# --- Atencion de una conexion (se ejecuta en el pool de hilos) ----------------------------
$Handler = {
    param($client, $state, [bool]$tls)
    $ErrorActionPreference = 'Stop'

    function Send-Bytes($stream, [int]$code, [string]$ctype, [byte[]]$body) {
        $reasons = @{ 200 = 'OK'; 400 = 'Bad Request'; 404 = 'Not Found'; 405 = 'Method Not Allowed'; 500 = 'Internal Server Error' }
        $hdr = "HTTP/1.1 $code $($reasons[$code])`r`nContent-Type: $ctype`r`nContent-Length: $($body.Length)`r`n" +
        "Cache-Control: no-store`r`nX-Content-Type-Options: nosniff`r`nConnection: close`r`n`r`n"
        $hb = [Text.Encoding]::ASCII.GetBytes($hdr)
        $stream.Write($hb, 0, $hb.Length)
        if ($body.Length) { $stream.Write($body, 0, $body.Length) }
        $stream.Flush()
    }
    function Send-Text($stream, [int]$code, [string]$ctype, [string]$text) {
        Send-Bytes $stream $code $ctype ([Text.Encoding]::UTF8.GetBytes($text))
    }

    $stream = $null
    try {
        $client.ReceiveTimeout = 15000; $client.SendTimeout = 15000; $client.NoDelay = $true
        $stream = $client.GetStream()
        if ($tls) {
            $ssl = New-Object System.Net.Security.SslStream($stream, $false)
            $ssl.AuthenticateAsServer($state.Cert, $false, [System.Security.Authentication.SslProtocols]::Tls12, $false)
            $stream = $ssl
        }

        # Cabeceras
        $buf = New-Object byte[] 16384
        $ms = New-Object System.IO.MemoryStream
        $headEnd = -1
        while ($headEnd -lt 0) {
            $n = $stream.Read($buf, 0, $buf.Length)
            if ($n -le 0) { return }
            $ms.Write($buf, 0, $n)
            if ($ms.Length -gt 65536) { return }
            $headEnd = [Text.Encoding]::ASCII.GetString($ms.GetBuffer(), 0, [int]$ms.Length).IndexOf("`r`n`r`n")
        }
        $all = $ms.ToArray()
        $lines = [Text.Encoding]::ASCII.GetString($all, 0, $headEnd) -split "`r`n"
        $reqLine = $lines[0] -split ' '
        if ($reqLine.Count -lt 2) { return }
        $method = $reqLine[0]; $target = $reqLine[1]
        $headers = @{}
        for ($i = 1; $i -lt $lines.Count; $i++) {
            $c = $lines[$i].IndexOf(':')
            if ($c -gt 0) { $headers[$lines[$i].Substring(0, $c).Trim().ToLower()] = $lines[$i].Substring($c + 1).Trim() }
        }

        # Cuerpo
        $len = 0
        if ($headers['content-length']) { $len = [int]$headers['content-length'] }
        if ($len -gt 262144) { Send-Text $stream 400 'text/plain' 'too large'; return }
        $bodyMs = New-Object System.IO.MemoryStream
        $start = $headEnd + 4
        if ($all.Length -gt $start) { $bodyMs.Write($all, $start, $all.Length - $start) }
        while ($bodyMs.Length -lt $len) {
            $n = $stream.Read($buf, 0, $buf.Length)
            if ($n -le 0) { break }
            $bodyMs.Write($buf, 0, $n)
        }
        $body = [Text.Encoding]::UTF8.GetString($bodyMs.ToArray())

        $path = $target; $query = ''
        $q = $target.IndexOf('?')
        if ($q -ge 0) { $path = $target.Substring(0, $q); $query = $target.Substring($q + 1) }

        $remote = $client.Client.RemoteEndPoint.Address
        if ($remote.IsIPv4MappedToIPv6) { $remote = $remote.MapToIPv4() }
        $remoteIp = if ([System.Net.IPAddress]::IsLoopback($remote)) { $state.LanIP } else { $remote.ToString() }

        # --- API de senalizacion ---
        if ($path -eq '/api/poll') {
            $id = $null
            foreach ($kv in ($query -split '&')) {
                $p = $kv -split '=', 2
                if ($p[0] -eq 'id' -and $p.Count -eq 2) { $id = [Uri]::UnescapeDataString($p[1]) }
            }
            if (-not $id -or $id.Length -gt 64) { Send-Text $stream 400 'text/plain' 'bad id'; return }
            $out = '[]'
            [Threading.Monitor]::Enter($state.SyncRoot)
            try {
                if (-not $state.Seen.ContainsKey($id)) { $state.Log.Enqueue("+ $id ($remoteIp)") }
                $state.Seen[$id] = [DateTime]::UtcNow
                $box = $state.Boxes[$id]
                if ($box -and $box.Count) { $out = '[' + (($box.ToArray()) -join ',') + ']'; $box.Clear() }
                $cut = [DateTime]::UtcNow.AddSeconds(-30)
                foreach ($k in @($state.Seen.Keys)) {
                    if ($state.Seen[$k] -lt $cut) { $state.Seen.Remove($k); $state.Boxes.Remove($k); $state.Log.Enqueue("- $k") }
                }
            }
            finally { [Threading.Monitor]::Exit($state.SyncRoot) }
            Send-Text $stream 200 'application/json; charset=utf-8' $out
            return
        }
        if ($path -eq '/api/send') {
            if ($method -ne 'POST') { Send-Text $stream 405 'text/plain' 'POST only'; return }
            $msg = $body | ConvertFrom-Json
            $to = [string]$msg.to
            if (-not $to -or $to.Length -gt 64) { Send-Text $stream 400 'text/plain' 'bad to'; return }
            # Candidatos mDNS -> IP real vista por el servidor (evita fallos de resolucion .local en la red)
            $fixed = [regex]::Replace($body, '[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\.local', $remoteIp)
            [Threading.Monitor]::Enter($state.SyncRoot)
            try {
                if (-not $state.Boxes.ContainsKey($to)) { $state.Boxes[$to] = New-Object System.Collections.ArrayList }
                if ($state.Boxes[$to].Count -lt 500) { [void]$state.Boxes[$to].Add($fixed) }
            }
            finally { [Threading.Monitor]::Exit($state.SyncRoot) }
            if ($msg.type -ne 'candidate') { $state.Log.Enqueue("  $($msg.from) -> $to : $($msg.type)") }
            Send-Text $stream 200 'application/json' '{"ok":true}'
            return
        }
        if ($path -eq '/api/info') {
            $json = @{ ips = @($state.IPs); https = $state.HttpsPort; http = $state.HttpPort } | ConvertTo-Json -Compress
            Send-Text $stream 200 'application/json; charset=utf-8' $json
            return
        }

        # --- Ficheros estaticos ---
        if ($method -ne 'GET' -and $method -ne 'HEAD') { Send-Text $stream 405 'text/plain' 'method'; return }
        $rel = [Uri]::UnescapeDataString($path).TrimStart('/').Replace('/', '\')
        if (-not $rel) { $rel = 'index.html' }
        $full = $null
        try { $full = [IO.Path]::GetFullPath([IO.Path]::Combine($state.Root, $rel)) } catch { }
        if (-not $full -or -not $full.StartsWith($state.Root + '\', [StringComparison]::OrdinalIgnoreCase) -or -not [IO.File]::Exists($full)) {
            Send-Text $stream 404 'text/plain; charset=utf-8' 'No encontrado'
            return
        }
        $ct = $state.Types[[IO.Path]::GetExtension($full).ToLower()]
        if (-not $ct) { $ct = 'application/octet-stream' }
        Send-Bytes $stream 200 $ct ([IO.File]::ReadAllBytes($full))
    }
    catch {
        # conexiones cortadas o certificado rechazado en la primera visita: se ignoran
    }
    finally {
        if ($stream) { try { $stream.Dispose() } catch { } }
        try { $client.Close() } catch { }
    }
}

# --- Bucle principal ----------------------------------------------------------------------
$pool = [runspacefactory]::CreateRunspacePool(1, 32)
$pool.Open()
$listeners = @()
try {
    $l = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Any, $HttpsPort); $l.Start(); $listeners += , @($l, $true)
    $l = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Any, $HttpPort); $l.Start(); $listeners += , @($l, $false)
}
catch {
    Write-Host "No se pudo abrir el puerto ($($_.Exception.Message)). Prueba: .\start.cmd -HttpsPort 9443 -HttpPort 9080" -ForegroundColor Red
    exit 1
}

Write-Host ''
Write-Host '  Veyra Quest Stream' -ForegroundColor Cyan
Write-Host '  ------------------'
Write-Host "  PC  (emisor):   http://localhost:$HttpPort/sender.html" -ForegroundColor Green
foreach ($ip in $ips) { Write-Host "  Quest 3 (visor): https://${ip}:$HttpsPort/player.html" -ForegroundColor Yellow }
Write-Host "  Por cable (adb reverse tcp:$HttpPort tcp:$HttpPort): http://localhost:$HttpPort/player.html" -ForegroundColor DarkGray
Write-Host '  Ctrl+C para salir.'
Write-Host ''

$jobs = New-Object System.Collections.ArrayList
try {
    while ($true) {
        foreach ($pair in $listeners) {
            while ($pair[0].Pending()) {
                $c = $pair[0].AcceptTcpClient()
                $ps = [powershell]::Create()
                $ps.RunspacePool = $pool
                [void]$ps.AddScript($Handler).AddArgument($c).AddArgument($state).AddArgument($pair[1])
                [void]$jobs.Add(@{ ps = $ps; h = $ps.BeginInvoke() })
            }
        }
        for ($i = $jobs.Count - 1; $i -ge 0; $i--) {
            if ($jobs[$i].h.IsCompleted) {
                try { [void]$jobs[$i].ps.EndInvoke($jobs[$i].h) } catch { }
                $jobs[$i].ps.Dispose(); $jobs.RemoveAt($i)
            }
        }
        $m = $null
        while ($state.Log.TryDequeue([ref]$m)) { Write-Host ("  [{0:HH:mm:ss}] {1}" -f (Get-Date), $m) -ForegroundColor DarkGray }
        Start-Sleep -Milliseconds 4
    }
}
finally {
    foreach ($pair in $listeners) { $pair[0].Stop() }
    $pool.Close()
}
